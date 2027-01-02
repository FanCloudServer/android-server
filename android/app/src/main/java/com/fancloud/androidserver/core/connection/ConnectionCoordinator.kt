package com.fancloud.androidserver.core.connection

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

data class ConnectionStatus(
    val connected: Boolean = false,
    val detail: String = "未启动",
    val activeTopics: Set<String> = emptySet(),
    val reconnectCount: Int = 0,
)

data class ConnectionPlan(
    val wsBaseUrl: String,
    val authHeader: String?,
    val topics: Set<String>,
    val keepaliveSec: Long,
    val scopeFingerprint: String,
    val alertTopics: Set<String> = topics,
)

interface PushWebSocket {
    fun close(code: Int, reason: String)
    fun cancel()
}

interface PushWebSocketCallbacks {
    fun onOpen()
    fun onMessage(text: String)
    fun onClosed(code: Int, reason: String)
    fun onFailure(errorMessage: String, httpCode: Int? = null)
}

fun interface PushWebSocketFactory {
    fun open(
        url: String,
        authHeader: String?,
        keepaliveSec: Long,
        callbacks: PushWebSocketCallbacks,
    ): PushWebSocket
}

/**
 * Race-free WebSocket connection state machine & ordered FIFO message processor.
 *
 * Fixes P1 #07 (reconnect race conditions) & P1 #08 (premature checkpoint advancement):
 * - All lifecycle transitions are serialized under [stateMutex] and guarded by a monotonic
 *   [activeGeneration] counter so stale callbacks from closed sockets are always ignored.
 * - Frames are processed in arrival order. Only successfully handled alerts
 *   advance the replay timestamp. Clipboard events are never replay cursors.
 * - Tracks hardware monotonic [clockMs] activity so Doze/lock-screen watchdogs can detect
 *   half-open zombie sockets and resume frozen retry backoffs immediately.
 */
class ConnectionCoordinator(
    private val scope: CoroutineScope,
    private val wsFactory: PushWebSocketFactory,
    private val checkpointStore: CheckpointStore,
    private val planProvider: () -> ConnectionPlan?,
    private val messageHandler: suspend (NtfyMessage) -> Boolean,
    private val onStatusUpdated: (ConnectionStatus) -> Unit = {},
    private val initialBackoffMs: Long = 2_000L,
    private val maxBackoffMs: Long = 60_000L,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private data class QueuedFrame(
        val plan: ConnectionPlan,
        val generation: Long,
        val raw: String,
    )

    private val stateMutex = Mutex()
    private val messageChannel = Channel<QueuedFrame>(Channel.UNLIMITED)

    private val _status = MutableStateFlow(ConnectionStatus())
    val status: StateFlow<ConnectionStatus> = _status.asStateFlow()

    @Volatile
    private var activeGeneration: Long = 0L
    @Volatile
    private var lastActivityMs: Long = 0L
    private var activeKeepaliveSec: Long = 75L
    private var activeSocket: PushWebSocket? = null
    private var activeScopeFingerprint: String? = null
    private var isConnecting = false
    private var isConnected = false
    private var backoffMs = initialBackoffMs
    private var reconnectCount = 0
    private var retryJob: Job? = null

    private var networkTrackingStarted = false
    private val activeNetworks = mutableSetOf<Long>()

    private val workerJob: Job = scope.launch {
        var failedGeneration: Long? = null
        for ((plan, generation, raw) in messageChannel) {
            val key = plan.scopeFingerprint
            if (!stateMutex.withLock { activeScopeFingerprint == key }) continue
            val frame = runCatching { JSONObject(raw) }.getOrNull() ?: continue
            if (frame.optString("event") == "open" && plan.alertTopics.isNotEmpty()) {
                // Cover disconnects before the first alert, using server time rather than device time.
                val openedAt = frame.optLong("time")
                stateMutex.withLock {
                    if (openedAt > 0 && activeScopeFingerprint == key && checkpointStore.load(key) == null) {
                        checkpointStore.commit(key, AlertCheckpoint(openedAt))
                    }
                }
                continue
            }
            val message = NtfyMessage.parseOrNull(raw, frame) ?: continue
            val alert = message.topic in plan.alertTopics && message.id.isNotBlank()
            val saved = if (alert) checkpointStore.load(key) else null
            if (saved != null && message.id in saved.recentIds) continue

            val ok = try {
                messageHandler(message)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                false
            }
            if (alert) {
                // Do not move past a failed alert until the next replay. Later successful
                // deliveries still enter the deduplication set.
                if (!ok) failedGeneration = generation
                stateMutex.withLock {
                    if (activeScopeFingerprint == key) {
                        val cursor = saved ?: AlertCheckpoint(message.time)
                        val next = if (ok) cursor.after(message, failedGeneration != generation) else cursor
                        checkpointStore.commit(key, next)
                    }
                }
            }
            onStatusUpdated(_status.value)
        }
    }

    fun start() {
        scope.launch {
            stateMutex.withLock {
                if (isConnected || isConnecting) return@withLock
                connectLocked(resetBackoff = false)
            }
        }
    }

    fun reconnect() {
        scope.launch {
            stateMutex.withLock {
                retryJob?.cancel()
                retryJob = null
                activeGeneration++
                activeSocket?.close(1000, "Reconnect requested")
                activeSocket = null
                isConnecting = false
                isConnected = false
                connectLocked(resetBackoff = true)
            }
        }
    }

    /**
     * Called by the Doze AlarmManager watchdog, screen-on/Doze-exit receiver, or link change
     * observer. Uses monotonic [clockMs] to detect zombie sockets whose JVM timers were frozen
     * while the CPU slept, or to immediately resume a backoff timer paused during Doze.
     */
    fun verifyConnectionLiveness(reason: String = "watchdog") {
        scope.launch {
            stateMutex.withLock {
                if (networkTrackingStarted && activeNetworks.isEmpty()) return@withLock
                val now = clockMs()
                val idleMs = if (lastActivityMs > 0L) (now - lastActivityMs).coerceAtLeast(0L) else 0L

                when {
                    !isConnected && !isConnecting -> {
                        retryJob?.cancel()
                        retryJob = null
                        connectLocked(resetBackoff = false)
                    }

                    isConnecting && idleMs >= 30_000L -> {
                        retryJob?.cancel()
                        retryJob = null
                        activeGeneration++
                        activeSocket?.cancel()
                        activeSocket = null
                        isConnecting = false
                        isConnected = false
                        reconnectCount++
                        connectLocked(resetBackoff = false)
                    }

                    isConnected -> {
                        val staleThresholdMs = maxOf(activeKeepaliveSec * 2_500L, 120_000L)
                        if (idleMs >= staleThresholdMs) {
                            retryJob?.cancel()
                            retryJob = null
                            activeGeneration++
                            activeSocket?.cancel()
                            activeSocket = null
                            isConnecting = false
                            isConnected = false
                            reconnectCount++
                            updateStatusLocked(
                                connected = false,
                                detail = "心跳超时（$reason），正在重连...",
                            )
                            connectLocked(resetBackoff = true)
                        }
                    }
                }
            }
        }
    }

    fun onNetworkAvailable(networkId: Long) {
        scope.launch {
            stateMutex.withLock {
                networkTrackingStarted = true
                activeNetworks.add(networkId)
                if (!isConnected && !isConnecting) {
                    retryJob?.cancel()
                    retryJob = null
                    connectLocked(resetBackoff = true)
                }
            }
        }
    }

    fun onNetworkLost(networkId: Long) {
        scope.launch {
            stateMutex.withLock {
                networkTrackingStarted = true
                activeNetworks.remove(networkId)
                if (activeNetworks.isEmpty()) {
                    retryJob?.cancel()
                    retryJob = null
                    activeGeneration++
                    activeSocket?.cancel()
                    activeSocket = null
                    isConnecting = false
                    isConnected = false
                    updateStatusLocked(connected = false, detail = "等待网络恢复...")
                }
            }
        }
    }

    fun shutdown() {
        scope.launch {
            stateMutex.withLock {
                retryJob?.cancel()
                retryJob = null
                activeGeneration++
                activeSocket?.close(1000, "Service destroyed")
                activeSocket = null
                isConnecting = false
                isConnected = false
            }
            messageChannel.close()
            workerJob.cancel()
        }
    }

    private fun connectLocked(resetBackoff: Boolean) {
        val plan = planProvider()
        if (plan == null || plan.wsBaseUrl.isBlank() || plan.topics.isEmpty()) {
            activeScopeFingerprint = null
            updateStatusLocked(
                connected = false,
                detail = "请先在设置中配置 ntfy 地址与 Topics",
                topics = plan?.topics ?: emptySet(),
            )
            return
        }

        if (networkTrackingStarted && activeNetworks.isEmpty()) {
            activeScopeFingerprint = plan.scopeFingerprint
            updateStatusLocked(
                connected = false,
                detail = "等待网络恢复...",
                topics = plan.topics,
            )
            return
        }

        if (resetBackoff) {
            backoffMs = initialBackoffMs
        }

        val gen = ++activeGeneration
        activeScopeFingerprint = plan.scopeFingerprint
        activeKeepaliveSec = plan.keepaliveSec.coerceAtLeast(30L)
        lastActivityMs = clockMs()
        isConnecting = true
        isConnected = false

        val since = checkpointStore.load(plan.scopeFingerprint)?.since
        val topicsPath = plan.topics.sorted().joinToString(",")
        val sinceQuery = since?.let { "?since=$it" } ?: ""
        val url = "${plan.wsBaseUrl}/$topicsPath/ws$sinceQuery"

        updateStatusLocked(
            connected = false,
            detail = "正在连接 ${plan.topics.size} 个 Topic...",
            topics = plan.topics,
        )

        var createdSocket: PushWebSocket? = null
        val callbacks = object : PushWebSocketCallbacks {
            override fun onOpen() {
                scope.launch {
                    stateMutex.withLock {
                        if (gen != activeGeneration) {
                            createdSocket?.close(1000, "Stale generation")
                            return@withLock
                        }
                        lastActivityMs = clockMs()
                        isConnecting = false
                        isConnected = true
                        backoffMs = initialBackoffMs
                        updateStatusLocked(
                            connected = true,
                            detail = "已连接（单通道 · ${plan.topics.size} Topics）",
                            topics = plan.topics,
                        )
                    }
                }
            }

            override fun onMessage(text: String) {
                // OkHttp delivers frames serially. Launching a coroutine per frame can reorder them.
                if (gen != activeGeneration) return
                lastActivityMs = clockMs()
                messageChannel.trySend(QueuedFrame(plan, gen, text))
            }

            override fun onClosed(code: Int, reason: String) {
                handleDisconnectAsync(gen, "已关闭 ($code)")
            }

            override fun onFailure(errorMessage: String, httpCode: Int?) {
                val isAuthError = httpCode == 401 || httpCode == 403
                val detail = if (isAuthError) {
                    "鉴权失败 (HTTP $httpCode)，请检查 ntfy 账号/Token"
                } else {
                    "连接中断: $errorMessage"
                }
                handleDisconnectAsync(gen, detail, useMaxBackoff = isAuthError)
            }
        }

        createdSocket = wsFactory.open(url, plan.authHeader, plan.keepaliveSec, callbacks)
        activeSocket = createdSocket
    }

    private fun handleDisconnectAsync(
        gen: Long,
        reason: String,
        useMaxBackoff: Boolean = false,
    ) {
        scope.launch {
            stateMutex.withLock {
                if (gen != activeGeneration) return@withLock

                activeSocket = null
                isConnecting = false
                isConnected = false
                reconnectCount++

                if (networkTrackingStarted && activeNetworks.isEmpty()) {
                    updateStatusLocked(connected = false, detail = "等待网络恢复...")
                    return@withLock
                }

                val delayMs = if (useMaxBackoff) maxBackoffMs else backoffMs
                backoffMs = if (useMaxBackoff) maxBackoffMs else (backoffMs * 2).coerceAtMost(maxBackoffMs)
                updateStatusLocked(connected = false, detail = "$reason，${delayMs / 1000L}s 后重连")

                retryJob?.cancel()
                retryJob = scope.launch {
                    delay(delayMs)
                    stateMutex.withLock {
                        if (gen == activeGeneration && !isConnected && !isConnecting) {
                            connectLocked(resetBackoff = false)
                        }
                    }
                }
            }
        }
    }

    private fun updateStatusLocked(
        connected: Boolean,
        detail: String,
        topics: Set<String> = _status.value.activeTopics,
    ) {
        val next = ConnectionStatus(
            connected = connected,
            detail = detail,
            activeTopics = topics,
            reconnectCount = reconnectCount,
        )
        _status.value = next
        onStatusUpdated(next)
    }
}

package com.fancloud.androidserver.core.connection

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
)

interface PushWebSocket {
    fun close(code: Int, reason: String)
    fun cancel()
}

interface PushWebSocketCallbacks {
    fun onOpen()
    fun onMessage(text: String)
    fun onClosed(code: Int, reason: String)
    fun onFailure(errorMessage: String)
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
 * - Incoming messages are processed sequentially in arrival order; [checkpointStore.commit]
 *   is called ONLY AFTER [messageHandler] succeeds.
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
) {
    private data class QueuedMessage(
        val scopeFingerprint: String,
        val message: NtfyMessage,
    )

    private val stateMutex = Mutex()
    private val messageChannel = Channel<QueuedMessage>(Channel.UNLIMITED)

    private val _status = MutableStateFlow(ConnectionStatus())
    val status: StateFlow<ConnectionStatus> = _status.asStateFlow()

    private var activeGeneration: Long = 0L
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
        for (item in messageChannel) {
            val stillCurrentScope = stateMutex.withLock {
                activeScopeFingerprint == item.scopeFingerprint
            }
            if (!stillCurrentScope) continue

            val ok = runCatching { messageHandler(item.message) }.getOrDefault(false)
            if (ok && item.message.id.isNotBlank()) {
                checkpointStore.commit(item.scopeFingerprint, item.message.id)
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
        isConnecting = true
        isConnected = false

        val lastId = checkpointStore.load(plan.scopeFingerprint)
        val topicsPath = plan.topics.sorted().joinToString(",")
        val sinceQuery = lastId?.let { "?since=$it" } ?: ""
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
                val parsed = NtfyMessage.parseOrNull(text) ?: return
                scope.launch {
                    val isCurrent = stateMutex.withLock { gen == activeGeneration }
                    if (isCurrent) {
                        messageChannel.trySend(QueuedMessage(plan.scopeFingerprint, parsed))
                    }
                }
            }

            override fun onClosed(code: Int, reason: String) {
                handleDisconnectAsync(gen, "已关闭 ($code)")
            }

            override fun onFailure(errorMessage: String) {
                handleDisconnectAsync(gen, "连接中断: $errorMessage")
            }
        }

        createdSocket = wsFactory.open(url, plan.authHeader, plan.keepaliveSec, callbacks)
        activeSocket = createdSocket
    }

    private fun handleDisconnectAsync(gen: Long, reason: String) {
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

                val delayMs = backoffMs
                backoffMs = (backoffMs * 2).coerceAtMost(maxBackoffMs)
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

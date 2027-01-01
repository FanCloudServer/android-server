package com.fancloud.androidserver.core.connection

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.fancloud.androidserver.AndroidServerApp
import com.fancloud.androidserver.MainActivity
import com.fancloud.androidserver.core.runtime.AppRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class ConnectionStatus(
    val connected: Boolean = false,
    val detail: String = "未启动",
    val activeTopics: Set<String> = emptySet(),
    val reconnectCount: Int = 0,
)

class UnifiedPushService : Service() {

    companion object {
        const val ACTION_START = "com.fancloud.androidserver.action.START"
        const val ACTION_RECONNECT = "com.fancloud.androidserver.action.RECONNECT"
        const val ACTION_REFRESH_NOTIF = "com.fancloud.androidserver.action.REFRESH_NOTIF"

        private const val STATUS_CHANNEL_ID = "ch_unified_service_status"
        private const val STATUS_NOTIF_ID = 1001

        private val _status = MutableStateFlow(ConnectionStatus())
        val status: StateFlow<ConnectionStatus> = _status.asStateFlow()

        fun start(context: Context, reconnect: Boolean = false) {
            val intent = Intent(context, UnifiedPushService::class.java).apply {
                action = if (reconnect) ACTION_RECONNECT else ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun refreshNotification(context: Context) {
            val intent = Intent(context, UnifiedPushService::class.java).apply {
                action = ACTION_REFRESH_NOTIF
            }
            runCatching { context.startService(intent) }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val isConnecting = AtomicBoolean(false)

    private var wsClient: OkHttpClient? = null
    private var webSocket: WebSocket? = null
    private var retryJob: Job? = null
    private var backoffSec = 2L
    private var lastMessageId: String? = null
    private var reconnectCount = 0

    private lateinit var wakeLock: PowerManager.WakeLock
    private lateinit var connectivityManager: ConnectivityManager

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            backoffSec = 2L
            retryJob?.cancel()
            connectWebSocket()
        }

        override fun onLost(network: Network) {
            retryJob?.cancel()
            webSocket?.cancel()
            webSocket = null
            isConnecting.set(false)
            updateState(connected = false, detail = "等待网络恢复...")
        }
    }

    override fun onCreate() {
        super.onCreate()
        createStatusChannel()

        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AndroidServer::MsgLock").apply {
            setReferenceCounted(false)
        }

        connectivityManager = getSystemService(ConnectivityManager::class.java)
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        connectivityManager.registerNetworkCallback(req, networkCallback)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureForeground()

        when (intent?.action) {
            ACTION_REFRESH_NOTIF -> updateNotificationOnly()
            ACTION_RECONNECT -> {
                retryJob?.cancel()
                webSocket?.close(1000, "Config updated")
                webSocket = null
                isConnecting.set(false)
                backoffSec = 2L
                connectWebSocket()
            }
            else -> connectWebSocket()
        }
        return START_STICKY
    }

    private fun ensureForeground() {
        val notification = buildStatusNotification(_status.value.detail)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                STATUS_NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING,
            )
        } else {
            startForeground(STATUS_NOTIF_ID, notification)
        }
    }

    private fun connectWebSocket() {
        val app = application as AndroidServerApp
        val config = app.configStore.current
        val topics = app.pluginRegistry.allSubscribedTopics(config)

        if (!config.isNtfyConfigured() || topics.isEmpty()) {
            updateState(connected = false, detail = "请先在设置中配置 ntfy 地址与 Topics", topics = topics)
            return
        }

        if (webSocket != null || !isConnecting.compareAndSet(false, true)) return

        // Derive from shared OkHttpClient so Dispatcher and ConnectionPool are reused across reconnects
        val client = AppRuntime.httpClient.newBuilder()
            .pingInterval(config.keepaliveSec, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
        wsClient = client

        val wsBaseUrl = config.resolvedNtfyWsUrl()
        val topicsPath = topics.joinToString(",")
        val sinceQuery = lastMessageId?.let { "?since=$it" } ?: ""
        val url = "$wsBaseUrl/$topicsPath/ws$sinceQuery"

        val authHeader = config.ntfyAuthHeader()
        val request = Request.Builder()
            .url(url)
            .apply {
                if (!authHeader.isNullOrBlank()) {
                    header("Authorization", authHeader)
                }
            }
            .build()

        updateState(connected = false, detail = "正在连接 ${topics.size} 个 Topic...", topics = topics)

        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                isConnecting.set(false)
                backoffSec = 2L
                updateState(connected = true, detail = "已连接（单通道 · ${topics.size} Topics）", topics = topics)
            }

            override fun onMessage(ws: WebSocket, text: String) {
                val parsed = NtfyMessage.parseOrNull(text) ?: return
                if (parsed.id.isNotBlank()) {
                    lastMessageId = parsed.id
                }
                serviceScope.launch {
                    wakeLock.acquire(4_000L)
                    try {
                        app.pluginRegistry.dispatch(applicationContext, parsed, app.configStore.current)
                        updateNotificationOnly()
                    } finally {
                        if (wakeLock.isHeld) wakeLock.release()
                    }
                }
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                handleDisconnect("已关闭 ($code)")
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                handleDisconnect("连接中断: ${t.message ?: "unknown"}")
            }
        })
    }

    private fun handleDisconnect(reason: String) {
        isConnecting.set(false)
        webSocket = null
        reconnectCount++
        updateState(connected = false, detail = "$reason，${backoffSec}s 后重连")
        retryJob?.cancel()
        retryJob = serviceScope.launch {
            delay(backoffSec * 1_000L)
            backoffSec = (backoffSec * 2).coerceAtMost(60L)
            connectWebSocket()
        }
    }

    private fun updateState(
        connected: Boolean,
        detail: String,
        topics: Set<String> = _status.value.activeTopics,
    ) {
        _status.value = ConnectionStatus(
            connected = connected,
            detail = detail,
            activeTopics = topics,
            reconnectCount = reconnectCount,
        )
        updateNotificationOnly()
    }

    private fun updateNotificationOnly() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(STATUS_NOTIF_ID, buildStatusNotification(_status.value.detail))
    }

    private fun buildStatusNotification(baseStatus: String): Notification {
        val app = application as AndroidServerApp
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
        }
        val openAppPi = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val pluginSummary = app.pluginRegistry.plugins
            .mapNotNull { it.statusSummary() }
            .firstOrNull()

        val text = if (!pluginSummary.isNullOrBlank()) "$baseStatus | $pluginSummary" else baseStatus

        val builder = NotificationCompat.Builder(this, STATUS_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("Android Server 通道")
            .setContentText(text)
            .setContentIntent(openAppPi)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)

        // Collect quick actions contributed by plugins (Android displays up to 3 actions)
        app.pluginRegistry.plugins
            .flatMap { it.statusNotificationActions(this) }
            .take(3)
            .forEach { builder.addAction(it) }

        return builder.build()
    }

    private fun createStatusChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(
                STATUS_CHANNEL_ID,
                "后台长连接状态",
                NotificationManager.IMPORTANCE_MIN,
            ),
        )
    }

    override fun onDestroy() {
        connectivityManager.unregisterNetworkCallback(networkCallback)
        retryJob?.cancel()
        webSocket?.close(1000, "Service destroyed")
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

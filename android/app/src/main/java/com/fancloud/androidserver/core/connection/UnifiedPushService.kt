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
import com.fancloud.androidserver.R
import com.fancloud.androidserver.core.runtime.AppRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit

class UnifiedPushService : Service() {

    companion object {
        const val ACTION_START = "com.fancloud.androidserver.action.START"
        const val ACTION_RECONNECT = "com.fancloud.androidserver.action.RECONNECT"
        const val ACTION_REFRESH_NOTIF = "com.fancloud.androidserver.action.REFRESH_NOTIF"

        private const val STATUS_CHANNEL_ID = "ch_unified_service_status"
        private const val STATUS_NOTIF_ID = 1001
        private const val ACCENT_COLOR_TEAL = 0xFF00685F.toInt()

        private val _status = MutableStateFlow(ConnectionStatus())
        val status: StateFlow<ConnectionStatus> = _status.asStateFlow()

        fun start(context: Context, reconnect: Boolean = false) {
            val intent = Intent(context, UnifiedPushService::class.java).apply {
                action = if (reconnect) ACTION_RECONNECT else ACTION_START
            }
            context.startForegroundService(intent)
        }

        fun refreshNotification(context: Context) {
            val intent = Intent(context, UnifiedPushService::class.java).apply {
                action = ACTION_REFRESH_NOTIF
            }
            runCatching { context.startService(intent) }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var coordinator: ConnectionCoordinator
    private lateinit var wakeLock: PowerManager.WakeLock
    private lateinit var connectivityManager: ConnectivityManager

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            coordinator.onNetworkAvailable(network.networkHandle)
        }

        override fun onLost(network: Network) {
            coordinator.onNetworkLost(network.networkHandle)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createStatusChannel()

        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AndroidServer::MsgLock").apply {
            setReferenceCounted(false)
        }

        val app = application as AndroidServerApp
        coordinator = ConnectionCoordinator(
            scope = serviceScope,
            wsFactory = createOkHttpFactory(),
            checkpointStore = app.checkpointStore,
            planProvider = {
                val cfg = app.configStore.current
                val topics = app.pluginRegistry.allSubscribedTopics(cfg)
                if (!cfg.isNtfyConfigured() || topics.isEmpty()) {
                    null
                } else {
                    ConnectionPlan(
                        wsBaseUrl = cfg.resolvedNtfyWsUrl(),
                        authHeader = cfg.ntfyAuthHeader(),
                        topics = topics,
                        keepaliveSec = cfg.keepaliveSec,
                        scopeFingerprint = cfg.subscriptionScopeFingerprint(topics),
                        alertTopics = cfg.parsedAlertTopics() - cfg.clipTopic.trim(),
                    )
                }
            },
            messageHandler = { parsed ->
                wakeLock.acquire(4_000L)
                try {
                    app.pluginRegistry.dispatch(applicationContext, parsed, app.configStore.current)
                } finally {
                    if (wakeLock.isHeld) wakeLock.release()
                }
            },
            onStatusUpdated = { next ->
                _status.value = next
                updateNotificationOnly()
            },
        )

        connectivityManager = getSystemService(ConnectivityManager::class.java)
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        connectivityManager.registerNetworkCallback(req, networkCallback)
    }

    private fun createOkHttpFactory(): PushWebSocketFactory =
        PushWebSocketFactory { url, authHeader, keepaliveSec, callbacks ->
            val client = AppRuntime.httpClient.newBuilder()
                .pingInterval(keepaliveSec, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .build()

            val request = Request.Builder()
                .url(url)
                .apply {
                    if (!authHeader.isNullOrBlank()) {
                        header("Authorization", authHeader)
                    }
                }
                .build()

            val ws = client.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    callbacks.onOpen()
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    callbacks.onMessage(text)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    callbacks.onClosed(code, reason)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    callbacks.onFailure(t.message ?: "unknown")
                }
            })

            object : PushWebSocket {
                override fun close(code: Int, reason: String) {
                    ws.close(code, reason)
                }

                override fun cancel() {
                    ws.cancel()
                }
            }
        }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureForeground()

        when (intent?.action) {
            ACTION_REFRESH_NOTIF -> updateNotificationOnly()
            ACTION_RECONNECT -> coordinator.reconnect()
            else -> coordinator.start()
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
            .setSmallIcon(R.drawable.ic_stat_tunnel)
            .setColor(ACCENT_COLOR_TEAL)
            .setContentTitle("Android Server 通道")
            .setContentText(text)
            .setContentIntent(openAppPi)
            .setOngoing(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPriority(NotificationCompat.PRIORITY_MIN)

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
        runCatching { connectivityManager.unregisterNetworkCallback(networkCallback) }
        coordinator.shutdown()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

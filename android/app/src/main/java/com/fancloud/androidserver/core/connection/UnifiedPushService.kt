package com.fancloud.androidserver.core.connection

import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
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
        const val ACTION_WATCHDOG = "com.fancloud.androidserver.action.WATCHDOG"

        private const val STATUS_CHANNEL_ID = "ch_unified_service_status"
        private const val STATUS_NOTIF_ID = 1001
        private const val WATCHDOG_REQ_CODE = 1002
        private const val LINK_CHANGE_DEBOUNCE_MS = 5_000L
        private const val ACCENT_COLOR_PRIMARY = 0xFF2563EB.toInt()

        private val _status = MutableStateFlow(ConnectionStatus())
        val status: StateFlow<ConnectionStatus> = _status.asStateFlow()

        fun start(context: Context, reconnect: Boolean = false) {
            val intent = Intent(context, UnifiedPushService::class.java).apply {
                action = if (reconnect) ACTION_RECONNECT else ACTION_START
            }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            runCatching {
                context.stopService(Intent(context, UnifiedPushService::class.java))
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
    private lateinit var coordinator: ConnectionCoordinator
    private lateinit var powerManager: PowerManager
    private lateinit var keyguardManager: KeyguardManager
    private lateinit var lifecycleWakeLock: PowerManager.WakeLock
    private lateinit var messageWakeLock: PowerManager.WakeLock
    private lateinit var alarmManager: AlarmManager
    private lateinit var connectivityManager: ConnectivityManager

    @Volatile
    private var currentDefaultNetworkHandle: Long? = null
    @Volatile
    private var lastLinkSignature: String? = null
    @Volatile
    private var lastLinkReconnectElapsedMs: Long = 0L

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            currentDefaultNetworkHandle = network.networkHandle
            coordinator.onNetworkAvailable(network.networkHandle)
        }

        override fun onLost(network: Network) {
            if (currentDefaultNetworkHandle == network.networkHandle) {
                currentDefaultNetworkHandle = null
                lastLinkSignature = null
            }
            coordinator.onNetworkLost(network.networkHandle)
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            val activeHandle = currentDefaultNetworkHandle
            if (activeHandle != null && activeHandle != network.networkHandle) return
            val sig = "${network.networkHandle}|${linkProperties.interfaceName}|${linkProperties.dnsServers.joinToString(",")}"
            val prev = lastLinkSignature
            lastLinkSignature = sig
            if (prev != null && prev != sig) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastLinkReconnectElapsedMs >= LINK_CHANGE_DEBOUNCE_MS) {
                    lastLinkReconnectElapsedMs = now
                    acquireShortWakeLock(6_000L)
                    coordinator.reconnect()
                }
            }
        }
    }

    private val systemWakeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> {
                    if (!powerManager.isDeviceIdleMode) {
                        acquireShortWakeLock(6_000L)
                        coordinator.verifyConnectionLiveness("doze_exit")
                    }
                }

                Intent.ACTION_SCREEN_ON -> {
                    coordinator.verifyConnectionLiveness("screen_wake")
                    if (!keyguardManager.isKeyguardLocked) {
                        (application as AndroidServerApp).clipboardPlugin.onDeviceUnlocked(applicationContext)
                    }
                }

                Intent.ACTION_USER_PRESENT -> {
                    coordinator.verifyConnectionLiveness("screen_wake")
                    (application as AndroidServerApp).clipboardPlugin.onDeviceUnlocked(applicationContext)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createStatusChannel()

        powerManager = getSystemService(PowerManager::class.java)
        keyguardManager = getSystemService(KeyguardManager::class.java)
        alarmManager = getSystemService(AlarmManager::class.java)
        lifecycleWakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AndroidServer::LifecycleLock").apply {
            setReferenceCounted(false)
        }
        messageWakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AndroidServer::MsgLock").apply {
            setReferenceCounted(true)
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
                acquireMessageWakeLock(4_000L)
                try {
                    app.pluginRegistry.dispatch(applicationContext, parsed, app.configStore.current)
                } finally {
                    releaseMessageWakeLock()
                }
            },
            onStatusUpdated = { next ->
                _status.value = next
                updateNotificationOnly()
            },
            clockMs = { SystemClock.elapsedRealtime() },
        )

        connectivityManager = getSystemService(ConnectivityManager::class.java)
        connectivityManager.registerDefaultNetworkCallback(networkCallback)

        val wakeFilter = IntentFilter().apply {
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        ContextCompat.registerReceiver(this, systemWakeReceiver, wakeFilter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    private fun acquireShortWakeLock(timeoutMs: Long) {
        runCatching { lifecycleWakeLock.acquire(timeoutMs) }
    }

    private fun acquireMessageWakeLock(timeoutMs: Long) {
        runCatching { messageWakeLock.acquire(timeoutMs) }
    }

    private fun releaseMessageWakeLock() {
        runCatching {
            if (messageWakeLock.isHeld) messageWakeLock.release()
        }
    }

    private fun watchdogPendingIntent(): PendingIntent {
        val intent = Intent(this, UnifiedPushService::class.java).apply {
            action = ACTION_WATCHDOG
        }
        return PendingIntent.getForegroundService(
            this,
            WATCHDOG_REQ_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun scheduleNextWatchdog() {
        val app = application as AndroidServerApp
        val intervalMin = app.configStore.current.watchdogIntervalMin
        if (intervalMin <= 0) {
            cancelWatchdog()
            return
        }
        val triggerAt = SystemClock.elapsedRealtime() + intervalMin * 60_000L
        runCatching {
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                triggerAt,
                watchdogPendingIntent(),
            )
        }
    }

    private fun cancelWatchdog() {
        runCatching { alarmManager.cancel(watchdogPendingIntent()) }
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
                    acquireShortWakeLock(5_000L)
                    callbacks.onClosed(code, reason)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    acquireShortWakeLock(5_000L)
                    callbacks.onFailure(t.message ?: "unknown", response?.code)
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
        scheduleNextWatchdog()

        when (intent?.action) {
            ACTION_REFRESH_NOTIF -> updateNotificationOnly()
            ACTION_RECONNECT -> {
                acquireShortWakeLock(6_000L)
                coordinator.reconnect()
            }
            ACTION_WATCHDOG -> {
                acquireShortWakeLock(8_000L)
                coordinator.verifyConnectionLiveness("doze_watchdog")
            }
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
            .setColor(ACCENT_COLOR_PRIMARY)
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
        cancelWatchdog()
        runCatching { unregisterReceiver(systemWakeReceiver) }
        runCatching { connectivityManager.unregisterNetworkCallback(networkCallback) }
        if (lifecycleWakeLock.isHeld) runCatching { lifecycleWakeLock.release() }
        if (messageWakeLock.isHeld) runCatching { messageWakeLock.release() }
        coordinator.shutdown()
        _status.value = ConnectionStatus(connected = false, detail = "已停止")
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

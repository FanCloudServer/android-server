package com.fancloud.androidserver.core.config

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.Credentials
import java.security.MessageDigest

data class ConfigSaveDiff(
    val ntfyAccountChanged: Boolean,
    val clipboardAccountChanged: Boolean,
)

data class ServerConfig(
    val ntfyUrl: String = "",
    val ntfyUser: String = "",
    val ntfyPass: String = "",
    val ntfyToken: String = "",
    val alertTopicsCsv: String = "",
    val clipTopic: String = "sys-clip",
    val keepaliveSec: Long = 75L,
    val watchdogIntervalMin: Int = DEFAULT_WATCHDOG_INTERVAL_MIN,
    val syncClipboardUrl: String = "",
    val syncClipboardUser: String = "",
    val syncClipboardPass: String = "",
    val autoStartOnBoot: Boolean = true,
    val autoWriteClipboard: Boolean = false,
    val autoWriteMaxKb: Int = DEFAULT_AUTO_WRITE_MAX_KB,
    val autoWriteImage: Boolean = false,
    val autoWriteImageMaxMb: Int = DEFAULT_AUTO_WRITE_IMAGE_MAX_MB,
    val autoWriteOnlyWhenUnlocked: Boolean = false,
    val maskClipboardPreview: Boolean = true,
    val captureLocalOnForeground: Boolean = true,
) {
    fun parsedAlertTopics(): Set<String> =
        alertTopicsCsv.split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()

    fun normalizedNtfyUrl(): String = ntfyUrl.trim().trimEnd('/')

    fun normalizedSyncClipboardUrl(): String = syncClipboardUrl.trim().trimEnd('/')

    fun autoWriteLimitBytes(): Int = autoWriteMaxKb.coerceIn(MIN_AUTO_WRITE_KB, MAX_AUTO_WRITE_KB) * 1024

    fun autoWriteImageLimitBytes(): Long =
        autoWriteImageMaxMb.coerceIn(MIN_AUTO_WRITE_IMAGE_MB, MAX_AUTO_WRITE_IMAGE_MB).toLong() * 1024L * 1024L

    fun watchdogIntervalLabel(): String =
        if (watchdogIntervalMin <= 0) "已关闭" else "${watchdogIntervalMin} 分钟"

    /**
     * Automatically converts https:// -> wss:// and http:// -> ws:// so users can
     * enter standard ntfy server URLs just like the official ntfy client.
     */
    fun resolvedNtfyWsUrl(): String {
        val raw = normalizedNtfyUrl()
        return when {
            raw.startsWith("https://", ignoreCase = true) -> "wss://" + raw.substring(8)
            raw.startsWith("http://", ignoreCase = true) -> "ws://" + raw.substring(7)
            raw.startsWith("wss://", ignoreCase = true) -> "wss://" + raw.substring(6)
            raw.startsWith("ws://", ignoreCase = true) -> "ws://" + raw.substring(5)
            else -> ""
        }
    }

    fun isNtfyConfigured(): Boolean =
        ConfigValidator.isValidUri(normalizedNtfyUrl(), ConfigValidator.NTFY_SCHEMES)

    /**
     * Dual auth mode matching official ntfy:
     * 1. Access Token (Bearer) takes precedence when provided.
     * 2. Username + Password (Basic Auth) when username is provided.
     * 3. Anonymous (null) for public topics.
     */
    fun ntfyAuthHeader(): String? = when {
        ntfyToken.isNotBlank() -> "Bearer ${ntfyToken.trim()}"
        ntfyUser.isNotBlank() -> Credentials.basic(ntfyUser.trim(), ntfyPass, Charsets.UTF_8)
        else -> null
    }

    fun ntfyAuthModeLabel(): String = when {
        ntfyToken.isNotBlank() -> "Token (Bearer)"
        ntfyUser.isNotBlank() -> "账号密码 (Basic Auth)"
        else -> "无鉴权"
    }

    fun isSyncClipboardConfigured(): Boolean =
        ConfigValidator.isValidUri(normalizedSyncClipboardUrl(), ConfigValidator.HTTP_SCHEMES) &&
            syncClipboardUser.isNotBlank()

    fun ntfyAccountFingerprint(): String =
        sha256("${resolvedNtfyWsUrl()}|${ntfyUser.trim()}|${ntfyToken.trim()}")

    fun clipboardAccountFingerprint(): String =
        sha256("${normalizedSyncClipboardUrl()}|${syncClipboardUser.trim()}|${clipTopic.trim()}")

    fun subscriptionScopeFingerprint(topics: Set<String>): String =
        sha256("${ntfyAccountFingerprint()}|${topics.sorted().joinToString(",")}")

    companion object {
        const val MIN_AUTO_WRITE_KB = 1
        const val DEFAULT_AUTO_WRITE_MAX_KB = 256
        const val MAX_AUTO_WRITE_KB = 512

        const val MIN_AUTO_WRITE_IMAGE_MB = 1
        const val DEFAULT_AUTO_WRITE_IMAGE_MAX_MB = 10
        const val MAX_AUTO_WRITE_IMAGE_MB = 20

        const val WATCHDOG_DISABLED = 0
        const val MIN_WATCHDOG_INTERVAL_MIN = 3
        const val DEFAULT_WATCHDOG_INTERVAL_MIN = 5
        const val MAX_WATCHDOG_INTERVAL_MIN = 60

        fun normalizeWatchdogMinutes(minutes: Int): Int =
            if (minutes <= 0) WATCHDOG_DISABLED else minutes.coerceIn(MIN_WATCHDOG_INTERVAL_MIN, MAX_WATCHDOG_INTERVAL_MIN)

        private fun sha256(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(input.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}

class ServerConfigStore(
    context: Context,
    private val secretCipher: SecretCipher = AndroidKeystoreSecretCipher(),
) {
    private val prefs = context.getSharedPreferences("android_server_cfg", Context.MODE_PRIVATE)
    private val _credentialDecryptionFailed = MutableStateFlow(false)
    val credentialDecryptionFailed: StateFlow<Boolean> = _credentialDecryptionFailed.asStateFlow()

    private val _config = MutableStateFlow(load())
    val config: StateFlow<ServerConfig> = _config.asStateFlow()

    val current: ServerConfig
        get() = _config.value

    private fun load(): ServerConfig {
        val storedUrl = prefs.getString("ntfy_url", null)
            ?: prefs.getString("ntfy_ws_url", null)
            ?: ""

        val decNtfyPass = secretCipher.decrypt(prefs.getString("ntfy_pass", "") ?: "")
        val decNtfyToken = secretCipher.decrypt(prefs.getString("ntfy_token", "") ?: "")
        val decScPass = secretCipher.decrypt(prefs.getString("sc_pass", "") ?: "")

        _credentialDecryptionFailed.value =
            decNtfyPass.decryptionFailed || decNtfyToken.decryptionFailed || decScPass.decryptionFailed

        val loaded = ServerConfig(
            ntfyUrl = storedUrl,
            ntfyUser = prefs.getString("ntfy_user", "") ?: "",
            ntfyPass = decNtfyPass.value,
            ntfyToken = decNtfyToken.value,
            alertTopicsCsv = prefs.getString("alert_topics_csv", "") ?: "",
            clipTopic = prefs.getString("clip_topic", "sys-clip") ?: "sys-clip",
            keepaliveSec = prefs.getLong("keepalive_sec", 75L),
            watchdogIntervalMin = ServerConfig.normalizeWatchdogMinutes(
                prefs.getInt("watchdog_interval_min", ServerConfig.DEFAULT_WATCHDOG_INTERVAL_MIN),
            ),
            syncClipboardUrl = prefs.getString("sc_url", "") ?: "",
            syncClipboardUser = prefs.getString("sc_user", "") ?: "",
            syncClipboardPass = decScPass.value,
            autoStartOnBoot = prefs.getBoolean("auto_start_boot", true),
            autoWriteClipboard = prefs.getBoolean("clip_auto_write", false),
            autoWriteMaxKb = prefs.getInt(
                "clip_auto_write_max_kb",
                ServerConfig.DEFAULT_AUTO_WRITE_MAX_KB,
            ).coerceIn(ServerConfig.MIN_AUTO_WRITE_KB, ServerConfig.MAX_AUTO_WRITE_KB),
            autoWriteImage = prefs.getBoolean("clip_auto_write_image", false),
            autoWriteImageMaxMb = prefs.getInt(
                "clip_auto_write_image_max_mb",
                ServerConfig.DEFAULT_AUTO_WRITE_IMAGE_MAX_MB,
            ).coerceIn(ServerConfig.MIN_AUTO_WRITE_IMAGE_MB, ServerConfig.MAX_AUTO_WRITE_IMAGE_MB),
            autoWriteOnlyWhenUnlocked = prefs.getBoolean("clip_auto_write_only_unlocked", false),
            maskClipboardPreview = prefs.getBoolean("clip_mask_preview", true),
            captureLocalOnForeground = prefs.getBoolean("clip_capture_local", true),
        )

        // Immediately migrate any legacy plaintext credentials to Keystore-encrypted storage
        if (decNtfyPass.needsMigration || decNtfyToken.needsMigration || decScPass.needsMigration) {
            persistSecretsOnly(loaded)
        }
        return loaded
    }

    private fun persistSecretsOnly(cfg: ServerConfig) {
        prefs.edit()
            .putString("ntfy_pass", secretCipher.encrypt(cfg.ntfyPass))
            .putString("ntfy_token", secretCipher.encrypt(cfg.ntfyToken))
            .putString("sc_pass", secretCipher.encrypt(cfg.syncClipboardPass))
            .apply()
    }

    fun save(newConfig: ServerConfig): ConfigSaveDiff {
        val previous = _config.value
        val cleaned = newConfig.copy(
            ntfyUrl = newConfig.ntfyUrl.trim().trimEnd('/'),
            ntfyUser = newConfig.ntfyUser.trim(),
            ntfyToken = newConfig.ntfyToken.trim(),
            alertTopicsCsv = newConfig.parsedAlertTopics().joinToString(","),
            clipTopic = newConfig.clipTopic.trim(),
            keepaliveSec = newConfig.keepaliveSec.coerceIn(30L, 180L),
            watchdogIntervalMin = ServerConfig.normalizeWatchdogMinutes(newConfig.watchdogIntervalMin),
            syncClipboardUrl = newConfig.syncClipboardUrl.trim().trimEnd('/'),
            syncClipboardUser = newConfig.syncClipboardUser.trim(),
            autoWriteMaxKb = newConfig.autoWriteMaxKb.coerceIn(
                ServerConfig.MIN_AUTO_WRITE_KB,
                ServerConfig.MAX_AUTO_WRITE_KB,
            ),
            autoWriteImageMaxMb = newConfig.autoWriteImageMaxMb.coerceIn(
                ServerConfig.MIN_AUTO_WRITE_IMAGE_MB,
                ServerConfig.MAX_AUTO_WRITE_IMAGE_MB,
            ),
        )
        prefs.edit()
            .putString("ntfy_url", cleaned.ntfyUrl)
            .remove("ntfy_ws_url")
            .putString("ntfy_user", cleaned.ntfyUser)
            .putString("ntfy_pass", secretCipher.encrypt(cleaned.ntfyPass))
            .putString("ntfy_token", secretCipher.encrypt(cleaned.ntfyToken))
            .putString("alert_topics_csv", cleaned.alertTopicsCsv)
            .putString("clip_topic", cleaned.clipTopic)
            .putLong("keepalive_sec", cleaned.keepaliveSec)
            .putInt("watchdog_interval_min", cleaned.watchdogIntervalMin)
            .putString("sc_url", cleaned.syncClipboardUrl)
            .putString("sc_user", cleaned.syncClipboardUser)
            .putString("sc_pass", secretCipher.encrypt(cleaned.syncClipboardPass))
            .putBoolean("auto_start_boot", cleaned.autoStartOnBoot)
            .putBoolean("clip_auto_write", cleaned.autoWriteClipboard)
            .putInt("clip_auto_write_max_kb", cleaned.autoWriteMaxKb)
            .putBoolean("clip_auto_write_image", cleaned.autoWriteImage)
            .putInt("clip_auto_write_image_max_mb", cleaned.autoWriteImageMaxMb)
            .putBoolean("clip_auto_write_only_unlocked", cleaned.autoWriteOnlyWhenUnlocked)
            .putBoolean("clip_mask_preview", cleaned.maskClipboardPreview)
            .putBoolean("clip_capture_local", cleaned.captureLocalOnForeground)
            .apply()
        _config.value = cleaned
        _credentialDecryptionFailed.value = false

        return ConfigSaveDiff(
            ntfyAccountChanged = previous.ntfyAccountFingerprint() != cleaned.ntfyAccountFingerprint(),
            clipboardAccountChanged = previous.clipboardAccountFingerprint() != cleaned.clipboardAccountFingerprint(),
        )
    }
}

package com.fancloud.androidserver.core.config

import java.net.URI

data class ConfigValidationResult(
    val errors: List<String>,
) {
    val isValid: Boolean
        get() = errors.isEmpty()
}

object ConfigValidator {
    private val TOPIC_PATTERN = Regex("^[A-Za-z0-9_-]{1,64}$")
    val NTFY_SCHEMES = setOf("http", "https", "ws", "wss")
    val HTTP_SCHEMES = setOf("http", "https")

    fun isValidUri(raw: String, allowedSchemes: Set<String>): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) return false
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme !in allowedSchemes) return false
        if (uri.host.isNullOrBlank()) return false
        if (uri.rawQuery != null || uri.rawFragment != null) return false
        return true
    }

    fun isValidTopic(topic: String): Boolean = TOPIC_PATTERN.matches(topic.trim())

    fun validate(
        config: ServerConfig,
        pluginTopicConflicts: Map<String, List<String>> = emptyMap(),
    ): ConfigValidationResult {
        val errors = mutableListOf<String>()

        val ntfyUrl = config.normalizedNtfyUrl()
        if (ntfyUrl.isBlank()) {
            errors += "请填写 ntfy 服务器地址（如 https://ntfy.example.com）"
        } else if (!isValidUri(ntfyUrl, NTFY_SCHEMES)) {
            errors += "ntfy 服务器地址格式无效，请使用合法的 https:// 或 http:// 地址（不含空格或查询参数）"
        }

        if (config.ntfyToken.isBlank() && config.ntfyPass.isNotEmpty() && config.ntfyUser.isBlank()) {
            errors += "填写 ntfy 密码时必须同时填写用户名"
        }

        val alertTopics = config.parsedAlertTopics()
        val clipTopic = config.clipTopic.trim()

        val invalidAlertTopics = alertTopics.filterNot { isValidTopic(it) }
        if (invalidAlertTopics.isNotEmpty()) {
            errors += "告警 Topics 包含非法名称：${invalidAlertTopics.joinToString(", ")}（仅允许字母、数字、_、-）"
        }

        if (clipTopic.isNotEmpty() && !isValidTopic(clipTopic)) {
            errors += "剪贴板 Topic 格式无效：$clipTopic（仅允许字母、数字、_、-）"
        }

        if (alertTopics.isEmpty() && clipTopic.isEmpty()) {
            errors += "请至少配置一个告警 Topic 或剪贴板 Topic"
        }

        if (clipTopic.isNotEmpty() && clipTopic in alertTopics) {
            errors += "主题冲突：剪贴板专属 Topic「$clipTopic」不能同时出现在告警 Topics 中"
        }

        pluginTopicConflicts.forEach { (topic, names) ->
            if (topic != clipTopic || clipTopic !in alertTopics) {
                errors += "插件主题冲突：「$topic」被多个插件订阅（${names.joinToString("、")}）"
            }
        }

        if (config.keepaliveSec !in 30L..180L) {
            errors += "心跳间隔必须在 30 到 180 秒之间"
        }

        val scUrl = config.normalizedSyncClipboardUrl()
        if (scUrl.isNotEmpty()) {
            if (!isValidUri(scUrl, HTTP_SCHEMES)) {
                errors += "SyncClipboard 地址格式无效，请使用合法的 https:// 或 http:// 地址"
            }
            if (config.syncClipboardPass.isNotEmpty() && config.syncClipboardUser.isBlank()) {
                errors += "填写 SyncClipboard 密码时必须同时填写用户名"
            }
        }

        if (config.autoWriteMaxKb !in ServerConfig.MIN_AUTO_WRITE_KB..ServerConfig.MAX_AUTO_WRITE_KB) {
            errors += "自动写入体积上限必须在 ${ServerConfig.MIN_AUTO_WRITE_KB} 到 ${ServerConfig.MAX_AUTO_WRITE_KB} KB 之间"
        }

        if (config.autoWriteImageMaxMb !in ServerConfig.MIN_AUTO_WRITE_IMAGE_MB..ServerConfig.MAX_AUTO_WRITE_IMAGE_MB) {
            errors += "自动写入图片上限必须在 ${ServerConfig.MIN_AUTO_WRITE_IMAGE_MB} 到 ${ServerConfig.MAX_AUTO_WRITE_IMAGE_MB} MB 之间"
        }

        return ConfigValidationResult(errors)
    }

    /**
     * Section-level validation for the SyncClipboard settings sub-page so users can configure
     * SyncClipboard independently even before finishing ntfy setup.
     */
    fun validateSyncClipboardSection(
        config: ServerConfig,
        pluginTopicConflicts: Map<String, List<String>> = emptyMap(),
    ): ConfigValidationResult {
        val errors = mutableListOf<String>()
        val scUrl = config.normalizedSyncClipboardUrl()
        if (scUrl.isNotEmpty()) {
            if (!isValidUri(scUrl, HTTP_SCHEMES)) {
                errors += "SyncClipboard 地址格式无效，请使用合法的 https:// 或 http:// 地址"
            }
            if (config.syncClipboardPass.isNotEmpty() && config.syncClipboardUser.isBlank()) {
                errors += "填写 SyncClipboard 密码时必须同时填写用户名"
            }
        }
        val clipTopic = config.clipTopic.trim()
        if (clipTopic.isNotEmpty() && !isValidTopic(clipTopic)) {
            errors += "剪贴板 Topic 格式无效：$clipTopic（仅允许字母、数字、_、-）"
        }
        val alertTopics = config.parsedAlertTopics()
        if (clipTopic.isNotEmpty() && clipTopic in alertTopics) {
            errors += "主题冲突：剪贴板专属 Topic「$clipTopic」不能同时出现在告警 Topics 中"
        }
        pluginTopicConflicts.forEach { (topic, names) ->
            if (topic != clipTopic || clipTopic !in alertTopics) {
                errors += "插件主题冲突：「$topic」被多个插件订阅（${names.joinToString("、")}）"
            }
        }
        if (config.autoWriteMaxKb !in ServerConfig.MIN_AUTO_WRITE_KB..ServerConfig.MAX_AUTO_WRITE_KB) {
            errors += "自动写入体积上限必须在 ${ServerConfig.MIN_AUTO_WRITE_KB} 到 ${ServerConfig.MAX_AUTO_WRITE_KB} KB 之间"
        }
        if (config.autoWriteImageMaxMb !in ServerConfig.MIN_AUTO_WRITE_IMAGE_MB..ServerConfig.MAX_AUTO_WRITE_IMAGE_MB) {
            errors += "自动写入图片上限必须在 ${ServerConfig.MIN_AUTO_WRITE_IMAGE_MB} 到 ${ServerConfig.MAX_AUTO_WRITE_IMAGE_MB} MB 之间"
        }
        return ConfigValidationResult(errors)
    }

    /**
     * Section-level validation for the Alerts topics sub-page.
     */
    fun validateAlertsSection(
        config: ServerConfig,
        pluginTopicConflicts: Map<String, List<String>> = emptyMap(),
    ): ConfigValidationResult {
        val errors = mutableListOf<String>()
        val alertTopics = config.parsedAlertTopics()
        val clipTopic = config.clipTopic.trim()
        val invalid = alertTopics.filterNot { isValidTopic(it) }
        if (invalid.isNotEmpty()) {
            errors += "告警 Topics 包含非法名称：${invalid.joinToString(", ")}（仅允许字母、数字、_、-）"
        }
        if (clipTopic.isNotEmpty() && clipTopic in alertTopics) {
            errors += "主题冲突：剪贴板专属 Topic「$clipTopic」不能同时出现在告警 Topics 中"
        }
        pluginTopicConflicts.forEach { (topic, names) ->
            if (topic != clipTopic || clipTopic !in alertTopics) {
                errors += "插件主题冲突：「$topic」被多个插件订阅（${names.joinToString("、")}）"
            }
        }
        return ConfigValidationResult(errors)
    }
}

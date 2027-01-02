package com.fancloud.androidserver.plugins.clipboard

import com.fancloud.androidserver.core.config.ServerConfig
import com.fancloud.androidserver.core.runtime.AppRuntime
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Locale

data class ServerCapabilities(
    val historySync: Boolean = false,
    val historyTags: Boolean = false,
    val historyTitle: Boolean = false,
)

data class ServerConnectionReport(
    val version: String,
    val capabilities: ServerCapabilities,
    val latencyMs: Long,
    val snapshot: RemoteClipboardSnapshot?,
)

data class RemoteHistoryRecord(
    val profileId: String,
    val type: String,
    val hash: String,
    val text: String,
    val title: String?,
    val tags: List<String>,
    val createTimeMs: Long,
    val lastModifiedMs: Long,
    val lastAccessedMs: Long,
    val starred: Boolean,
    val pinned: Boolean,
    val size: Long,
    val hasData: Boolean,
    val isDeleted: Boolean,
)

data class UploadedMediaResult(
    val type: String,
    val fileName: String,
    val profileHash: String,
    val transferDataHash: String,
    val signalHash: String,
    val sizeBytes: Long,
)

data class DownloadedMediaResult(
    val file: File,
    val transferDataHash: String,
    val sizeBytes: Long,
    val contentType: String?,
)

object SyncClipboardClient {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val binaryMediaType = "application/octet-stream".toMediaType()
    private const val MAX_TRANSFER_BYTES = 20L * 1024 * 1024
    const val MAX_MEDIA_TRANSFER_BYTES = 100L * 1024 * 1024
    const val HEADER_TRANSFER_DATA_HASH = "X-SyncClipboard-Transfer-Data-Hash"

    private fun baseHttpUrl(config: ServerConfig): HttpUrl =
        config.normalizedSyncClipboardUrl().toHttpUrl()

    private fun authHeader(config: ServerConfig): String =
        Credentials.basic(config.syncClipboardUser, config.syncClipboardPass, Charsets.UTF_8)

    fun uploadText(config: ServerConfig, text: String): Result<String> {
        if (!config.isSyncClipboardConfigured()) {
            return Result.failure(IllegalStateException("SyncClipboard 未配置"))
        }

        val hash = ClipboardLoopGuard.computeHash("Text", text, "")
        // Reserve ticket before network call so fast echoes are caught; roll back immediately on failure
        val ticketId = ClipboardLoopGuard.beginLocalUpload(hash)

        return runCatching {
            val payload = SyncClipboardProfile.encodeText(text)
            val url = baseHttpUrl(config).newBuilder()
                .addPathSegment("SyncClipboard.json")
                .build()

            val req = Request.Builder()
                .url(url)
                .header("Authorization", authHeader(config))
                .put(payload.toRequestBody(jsonMediaType))
                .build()

            AppRuntime.httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                hash
            }
        }.onFailure {
            ClipboardLoopGuard.cancelLocalUpload(ticketId)
        }
    }

    /**
     * Uploads an Image or File to SyncClipboard 3.3.6+:
     * 1. PUT /file/{fileName} with raw file stream
     * 2. PUT /SyncClipboard.json with ProfileDto (Type, Hash, Text, DataName, HasData=true, TransferDataHash, Size)
     */
    fun uploadMedia(
        config: ServerConfig,
        type: String,
        fileName: String,
        file: File,
        mimeType: String? = null,
    ): Result<UploadedMediaResult> {
        if (!config.isSyncClipboardConfigured()) {
            return Result.failure(IllegalStateException("SyncClipboard 未配置"))
        }

        val normalizedType = SyncClipboardProfile.normalizeProfileType(type)
        if (normalizedType != "Image" && normalizedType != "File") {
            return Result.failure(IllegalArgumentException("不支持的媒体类型: $type"))
        }
        if (!file.exists() || !file.isFile) {
            return Result.failure(IllegalArgumentException("本地文件不存在"))
        }
        val sizeBytes = file.length()
        if (sizeBytes <= 0L) {
            return Result.failure(IllegalArgumentException("文件内容为空"))
        }
        if (sizeBytes > MAX_MEDIA_TRANSFER_BYTES) {
            return Result.failure(IllegalArgumentException("文件超过 100 MiB 上传限制"))
        }
        if (!SyncClipboardProfile.isValidTransferFileName(fileName)) {
            return Result.failure(IllegalArgumentException("文件名无效: $fileName"))
        }

        val transferDataHash = runCatching { SyncClipboardProfile.computeFileSha256Upper(file) }
            .getOrElse { return Result.failure(it) }
        val profileHash = SyncClipboardProfile.computeFileProfileHash(fileName, transferDataHash)
        // Matches Rust syncclipboard-bridge: SHA256("Type|text|file" + hash) for non-Text
        val signalHash = ClipboardLoopGuard.computeHash(normalizedType, fileName, fileName, profileHash)
        val ticketId = ClipboardLoopGuard.beginLocalUpload(signalHash)

        return runCatching {
            val auth = authHeader(config)
            val fileUrl = baseHttpUrl(config).newBuilder()
                .addPathSegment("file")
                .addPathSegment(fileName)
                .build()
            val mediaType = mimeType?.toMediaTypeOrNull() ?: binaryMediaType

            val putFileReq = Request.Builder()
                .url(fileUrl)
                .header("Authorization", auth)
                .put(file.asRequestBody(mediaType))
                .build()

            AppRuntime.mediaHttpClient.newCall(putFileReq).execute().use { resp ->
                if (!resp.isSuccessful) error("文件上传失败: HTTP ${resp.code}")
            }

            val payload = SyncClipboardProfile.encodeMedia(
                type = normalizedType,
                fileName = fileName,
                profileHash = profileHash,
                transferDataHash = transferDataHash,
                sizeBytes = sizeBytes,
            )
            val profileUrl = baseHttpUrl(config).newBuilder()
                .addPathSegment("SyncClipboard.json")
                .build()
            val putProfileReq = Request.Builder()
                .url(profileUrl)
                .header("Authorization", auth)
                .put(payload.toRequestBody(jsonMediaType))
                .build()

            AppRuntime.httpClient.newCall(putProfileReq).execute().use { resp ->
                if (!resp.isSuccessful) error("剪贴板元数据提交失败: HTTP ${resp.code}")
            }

            UploadedMediaResult(
                type = normalizedType,
                fileName = fileName,
                profileHash = profileHash,
                transferDataHash = transferDataHash,
                signalHash = signalHash,
                sizeBytes = sizeBytes,
            )
        }.onFailure {
            ClipboardLoopGuard.cancelLocalUpload(ticketId)
        }
    }

    /**
     * Streams a current remote Image/File from GET /file/{fileName} into destFile with
     * on-the-fly SHA-256 verification and 100 MiB size cap.
     */
    fun downloadCurrentMedia(
        config: ServerConfig,
        fileName: String,
        destFile: File,
        expectedTransferHash: String? = null,
        expectedProfileHash: String? = null,
        type: String = "File",
    ): Result<DownloadedMediaResult> = runCatching {
        require(config.isSyncClipboardConfigured()) { "SyncClipboard 未配置" }
        require(SyncClipboardProfile.isValidTransferFileName(fileName)) { "远端文件名无效" }

        val url = baseHttpUrl(config).newBuilder()
            .addPathSegment("file")
            .addPathSegment(fileName)
            .build()
        val req = Request.Builder()
            .url(url)
            .header("Authorization", authHeader(config))
            .get()
            .build()

        streamVerifiedDownload(
            request = req,
            destFile = destFile,
            fileName = fileName,
            type = type,
            expectedTransferHash = expectedTransferHash,
            expectedProfileHash = expectedProfileHash,
        )
    }

    /**
     * Streams a historical Image/File/Group archive from GET /api/history/{profileId}/data into
     * destFile with X-SyncClipboard-Transfer-Data-Hash and semantic hash verification.
     */
    fun downloadHistoryMedia(
        config: ServerConfig,
        profileId: String,
        fileName: String,
        destFile: File,
        expectedProfileHash: String? = null,
        type: String = "File",
    ): Result<DownloadedMediaResult> = runCatching {
        require(config.isSyncClipboardConfigured()) { "SyncClipboard 未配置" }
        require(profileId.isNotBlank()) { "profileId 不能为空" }

        val url = baseHttpUrl(config).newBuilder()
            .addPathSegment("api")
            .addPathSegment("history")
            .addPathSegment(profileId)
            .addPathSegment("data")
            .build()
        val req = Request.Builder()
            .url(url)
            .header("Authorization", authHeader(config))
            .get()
            .build()

        streamVerifiedDownload(
            request = req,
            destFile = destFile,
            fileName = fileName,
            type = type,
            expectedTransferHash = null,
            expectedProfileHash = expectedProfileHash,
        )
    }

    private fun streamVerifiedDownload(
        request: Request,
        destFile: File,
        fileName: String,
        type: String,
        expectedTransferHash: String?,
        expectedProfileHash: String?,
    ): DownloadedMediaResult {
        val parent = destFile.parentFile ?: error("目标目录无效")
        parent.mkdirs()
        val tmpFile = File(parent, ".tmp-${System.nanoTime()}-${destFile.name}")
        try {
            return AppRuntime.mediaHttpClient.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) error("媒体下载失败: HTTP ${resp.code}")
                val headerHash = resp.header(HEADER_TRANSFER_DATA_HASH)?.trim()?.takeIf { it.isNotEmpty() }
                val declaredTransferHash = headerHash ?: expectedTransferHash?.trim()?.takeIf { it.isNotEmpty() }
                val contentLength = resp.body?.contentLength() ?: -1L
                if (contentLength > MAX_MEDIA_TRANSFER_BYTES) {
                    error("文件超过 100 MiB 下载限制")
                }

                val input = resp.body?.byteStream() ?: error("媒体响应为空")
                val digest = MessageDigest.getInstance("SHA-256")
                var totalBytes = 0L

                tmpFile.outputStream().buffered().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        totalBytes += read
                        if (totalBytes > MAX_MEDIA_TRANSFER_BYTES) {
                            error("文件超过 100 MiB 下载限制")
                        }
                        digest.update(buffer, 0, read)
                        output.write(buffer, 0, read)
                    }
                }

                val actualSha256 = digest.digest().joinToString("") { "%02X".format(it) }
                if (declaredTransferHash != null) {
                    val normalizedDeclared = SyncClipboardProfile.normalizeSha256OrNull(declaredTransferHash)
                        ?: error("服务端返回的传输哈希格式无效")
                    require(actualSha256.equals(normalizedDeclared, ignoreCase = true)) {
                        "文件 SHA-256 校验失败，请重试"
                    }
                }

                val normalizedType = SyncClipboardProfile.normalizeProfileType(type)
                if (!expectedProfileHash.isNullOrBlank() && (normalizedType == "Image" || normalizedType == "File")) {
                    val semanticHash = if (fileName.isNotBlank()) {
                        SyncClipboardProfile.computeFileProfileHash(fileName, actualSha256)
                    } else {
                        ""
                    }
                    val matches = actualSha256.equals(expectedProfileHash, ignoreCase = true) ||
                        (semanticHash.isNotEmpty() && semanticHash.equals(expectedProfileHash, ignoreCase = true))
                    require(matches) { "文件哈希不匹配，内容可能已变更或损坏" }
                }

                if (destFile.exists()) {
                    destFile.delete()
                }
                if (!tmpFile.renameTo(destFile)) {
                    tmpFile.copyTo(destFile, overwrite = true)
                    tmpFile.delete()
                }

                DownloadedMediaResult(
                    file = destFile,
                    transferDataHash = actualSha256,
                    sizeBytes = totalBytes,
                    contentType = resp.header("Content-Type"),
                )
            }
        } catch (t: Throwable) {
            tmpFile.delete()
            throw t
        }
    }

    fun resumeHistoryAsCurrent(
        config: ServerConfig,
        type: String,
        contentHash: String,
        text: String,
        hasData: Boolean,
        size: Long,
    ): Result<Unit> = runCatching {
        require(config.isSyncClipboardConfigured()) { "SyncClipboard 未配置" }
        val payload = SyncClipboardProfile.encodeHistoryResume(type, contentHash, text, hasData, size)
        val url = baseHttpUrl(config).newBuilder()
            .addPathSegment("SyncClipboard.json")
            .build()

        val req = Request.Builder()
            .url(url)
            .header("Authorization", authHeader(config))
            .put(payload.toRequestBody(jsonMediaType))
            .build()

        AppRuntime.httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code}")
        }
    }

    fun fetchCurrentSnapshot(config: ServerConfig): Result<RemoteClipboardSnapshot> = runCatching {
        require(config.isSyncClipboardConfigured()) { "SyncClipboard 未配置" }
        val url = baseHttpUrl(config).newBuilder()
            .addPathSegment("SyncClipboard.json")
            .build()

        val req = Request.Builder()
            .url(url)
            .header("Authorization", authHeader(config))
            .get()
            .build()

        AppRuntime.httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code}")
            val body = resp.body?.string().orEmpty()
            SyncClipboardProfile.decodeSnapshot(body)
        }
    }

    fun fetchLatest(config: ServerConfig): Result<RemoteClipboardProfile> = runCatching {
        require(config.isSyncClipboardConfigured()) { "SyncClipboard 未配置" }
        val url = baseHttpUrl(config).newBuilder()
            .addPathSegment("SyncClipboard.json")
            .build()

        val req = Request.Builder()
            .url(url)
            .header("Authorization", authHeader(config))
            .get()
            .build()

        AppRuntime.httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code}")
            val body = resp.body?.string().orEmpty()
            SyncClipboardProfile.decode(body) { name ->
                val fileUrl = baseHttpUrl(config).newBuilder()
                    .addPathSegment("file")
                    .addPathSegment(name)
                    .build()
                val fileRequest = req.newBuilder().url(fileUrl).build()
                AppRuntime.mediaHttpClient.newCall(fileRequest).execute().use { file ->
                    if (!file.isSuccessful) error("长文本下载失败: HTTP ${file.code}")
                    val source = file.body?.source() ?: error("长文本响应为空")
                    require(!source.request(MAX_TRANSFER_BYTES + 1)) { "长文本超过 20 MiB" }
                    source.readByteArray()
                }
            }
        }
    }

    fun testConnection(config: ServerConfig): Result<ServerConnectionReport> = runCatching {
        require(config.isSyncClipboardConfigured()) { "请先填写 SyncClipboard 地址与用户名" }
        val auth = authHeader(config)
        val startNs = System.nanoTime()

        // 1. Check /api/version (or fall back to /SyncClipboard.json for WebDAV-only servers)
        val versionUrl = baseHttpUrl(config).newBuilder()
            .addPathSegment("api")
            .addPathSegment("version")
            .build()
        val versionReq = Request.Builder()
            .url(versionUrl)
            .header("Authorization", auth)
            .get()
            .build()

        val versionText = AppRuntime.httpClient.newCall(versionReq).execute().use { resp ->
            when {
                resp.isSuccessful -> resp.body?.string().orEmpty().trim().trim('"')
                resp.code == 401 || resp.code == 403 -> error("认证失败 (HTTP ${resp.code})，请检查用户名与密码")
                resp.code == 404 -> ""
                else -> error("服务器响应异常 (HTTP ${resp.code})")
            }
        }
        val latencyMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)

        // 2. Check /api/capabilities
        val capUrl = baseHttpUrl(config).newBuilder()
            .addPathSegment("api")
            .addPathSegment("capabilities")
            .build()
        val capReq = Request.Builder()
            .url(capUrl)
            .header("Authorization", auth)
            .get()
            .build()

        val capabilities = AppRuntime.httpClient.newCall(capReq).execute().use { resp ->
            when {
                resp.isSuccessful -> {
                    val obj = JSONObject(resp.body?.string().orEmpty().ifBlank { "{}" })
                    ServerCapabilities(
                        historySync = obj.optBoolean("historySync", obj.optBoolean("HistorySync", false)),
                        historyTags = obj.optBoolean("historyTags", obj.optBoolean("HistoryTags", false)),
                        historyTitle = obj.optBoolean("historyTitle", obj.optBoolean("HistoryTitle", false)),
                    )
                }
                resp.code == 404 -> ServerCapabilities(
                    historySync = isVersionAtLeast3(versionText),
                )
                else -> ServerCapabilities()
            }
        }

        // 3. Verify snapshot endpoint /SyncClipboard.json
        val snapshot = fetchCurrentSnapshot(config).getOrElse { err ->
            if (versionText.isBlank()) throw err
            null
        }

        ServerConnectionReport(
            version = versionText.ifBlank { "WebDAV / 兼容版" },
            capabilities = capabilities,
            latencyMs = latencyMs,
            snapshot = snapshot,
        )
    }

    /**
     * Queries server-side clipboard history via official SyncClipboard POST /api/history/query.
     * Server returns up to 50 records per page.
     */
    fun queryHistory(
        config: ServerConfig,
        page: Int = 1,
        types: String = "All",
        searchText: String = "",
        starred: Boolean? = null,
        sortByLastAccessed: Boolean = true,
    ): Result<List<RemoteHistoryRecord>> = runCatching {
        require(config.isSyncClipboardConfigured()) { "SyncClipboard 未配置" }
        val url = baseHttpUrl(config).newBuilder()
            .addPathSegment("api")
            .addPathSegment("history")
            .addPathSegment("query")
            .build()

        val form = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("Page", page.coerceAtLeast(1).toString())
            .addFormDataPart("Types", types)
            .addFormDataPart("SortByLastAccessed", sortByLastAccessed.toString())
            .apply {
                if (searchText.isNotBlank()) {
                    addFormDataPart("SearchText", searchText)
                }
                if (starred != null) {
                    addFormDataPart("Starred", starred.toString())
                }
            }
            .build()

        val req = Request.Builder()
            .url(url)
            .header("Authorization", authHeader(config))
            .post(form)
            .build()

        AppRuntime.httpClient.newCall(req).execute().use { resp ->
            when {
                resp.code == 404 -> error("服务端不支持 /api/history 历史同步接口")
                !resp.isSuccessful -> error("历史查询失败: HTTP ${resp.code}")
            }
            val body = resp.body?.string().orEmpty().ifBlank { "[]" }
            parseHistoryListJson(body)
        }
    }

    /**
     * Downloads the full transfer file for a specific historical record via
     * official GET /api/history/{profileId}/data with SHA-256 verification.
     */
    fun downloadHistoryText(
        config: ServerConfig,
        profileId: String,
        expectedContentHash: String? = null,
    ): Result<String> = runCatching {
        require(config.isSyncClipboardConfigured()) { "SyncClipboard 未配置" }
        require(profileId.isNotBlank()) { "profileId 不能为空" }

        val url = baseHttpUrl(config).newBuilder()
            .addPathSegment("api")
            .addPathSegment("history")
            .addPathSegment(profileId)
            .addPathSegment("data")
            .build()

        val req = Request.Builder()
            .url(url)
            .header("Authorization", authHeader(config))
            .get()
            .build()

        AppRuntime.mediaHttpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("历史内容下载失败: HTTP ${resp.code}")
            val headerHash = resp.header(HEADER_TRANSFER_DATA_HASH)?.trim()?.takeIf { it.isNotEmpty() }
            val source = resp.body?.source() ?: error("历史数据响应为空")
            require(!source.request(MAX_TRANSFER_BYTES + 1)) { "历史长文本超过 20 MiB" }
            val bytes = source.readByteArray()
            val actualHash = SyncClipboardProfile.computeBytesSha256Upper(bytes)

            if (headerHash != null) {
                require(actualHash.equals(headerHash, ignoreCase = true)) {
                    "传输文件 SHA-256 校验失败，请重试"
                }
            }
            val fullText = bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
            if (!expectedContentHash.isNullOrBlank()) {
                val utf8Hash = SyncClipboardProfile.computeContentHash(fullText)
                val legacyHash = SyncClipboardProfile.computeLegacyUtf16LeHash(fullText)
                val matches = actualHash.equals(expectedContentHash, ignoreCase = true) ||
                    utf8Hash.equals(expectedContentHash, ignoreCase = true) ||
                    legacyHash.equals(expectedContentHash, ignoreCase = true)
                require(matches) { "历史文本哈希不匹配，内容可能已损坏" }
            }
            fullText
        }
    }

    internal fun parseHistoryListJson(json: String): List<RemoteHistoryRecord> {
        val arr = JSONArray(json)
        val now = System.currentTimeMillis()
        val result = ArrayList<RemoteHistoryRecord>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val isDeleted = obj.optBoolean("isDeleted", obj.optBoolean("IsDeleted", false))
            if (isDeleted) continue

            val rawType = if (!obj.isNull("type")) obj.opt("type") else obj.opt("Type")
            val type = SyncClipboardProfile.normalizeProfileType(rawType)
            val hash = (obj.optString("hash").ifBlank { obj.optString("Hash") })
                .trim()
                .uppercase(Locale.US)
            if (hash.isEmpty()) continue

            val text = when {
                !obj.isNull("text") -> obj.optString("text")
                !obj.isNull("Text") -> obj.optString("Text")
                else -> ""
            }
            val title = when {
                !obj.isNull("title") -> obj.optString("title").takeIf { it.isNotBlank() }
                !obj.isNull("Title") -> obj.optString("Title").takeIf { it.isNotBlank() }
                else -> null
            }
            val tagsArr = obj.optJSONArray("tags") ?: obj.optJSONArray("Tags")
            val tags = buildList {
                if (tagsArr != null) {
                    for (t in 0 until tagsArr.length()) {
                        val tag = tagsArr.optString(t).trim()
                        if (tag.isNotEmpty()) add(tag)
                    }
                }
            }

            val createMs = SyncClipboardProfile.parseIsoTimestampMs(
                obj.optString("createTime").ifBlank { obj.optString("CreateTime") },
            ) ?: now
            val modifiedMs = SyncClipboardProfile.parseIsoTimestampMs(
                obj.optString("lastModified").ifBlank { obj.optString("LastModified") },
            ) ?: createMs
            val accessedMs = SyncClipboardProfile.parseIsoTimestampMs(
                obj.optString("lastAccessed").ifBlank { obj.optString("LastAccessed") },
            ) ?: createMs

            val starred = obj.optBoolean("starred", obj.optBoolean("Starred", obj.optBoolean("stared", false)))
            val pinned = obj.optBoolean("pinned", obj.optBoolean("Pinned", false))
            val hasData = obj.optBoolean("hasData", obj.optBoolean("HasData", false))
            val size = when {
                !obj.isNull("size") -> obj.optLong("size", text.length.toLong())
                !obj.isNull("Size") -> obj.optLong("Size", text.length.toLong())
                else -> text.length.toLong()
            }

            result += RemoteHistoryRecord(
                profileId = SyncClipboardProfile.profileId(type, hash),
                type = type,
                hash = hash,
                text = text,
                title = title,
                tags = tags,
                createTimeMs = createMs,
                lastModifiedMs = modifiedMs,
                lastAccessedMs = accessedMs,
                starred = starred,
                pinned = pinned,
                size = size,
                hasData = hasData,
                isDeleted = false,
            )
        }
        return result
    }

    internal fun isVersionAtLeast3(versionText: String): Boolean {
        val major = versionText.trim().removePrefix("v").removePrefix("V")
            .substringBefore('.')
            .toIntOrNull()
        return major != null && major >= 3
    }
}

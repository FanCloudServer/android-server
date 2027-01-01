package com.fancloud.androidserver.plugins.clipboard

import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Prevents upload -> bridge -> ntfy -> local echo loops.
 * Hash algorithm MUST stay identical to server/bridges/syncclipboard-bridge/bridge.py.
 */
object ClipboardLoopGuard {
    private val recentUploads = ConcurrentHashMap<String, Long>()
    private const val TTL_MS = 15_000L

    fun computeHash(type: String, clipboard: String, fileName: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$type|$clipboard|$fileName".toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun markLocalUpload(hash: String) {
        val now = System.currentTimeMillis()
        recentUploads[hash] = now
        recentUploads.entries.removeIf { now - it.value > TTL_MS }
    }

    fun consumeIfLocalEcho(hash: String): Boolean {
        val ts = recentUploads.remove(hash) ?: return false
        return System.currentTimeMillis() - ts <= TTL_MS
    }
}

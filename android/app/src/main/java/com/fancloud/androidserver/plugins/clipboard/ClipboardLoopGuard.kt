package com.fancloud.androidserver.plugins.clipboard

import java.security.MessageDigest

/**
 * Ticket-based echo filter that suppresses local-upload echoes while avoiding
 * false positives when an upload fails or when identical content is uploaded twice.
 */
class LoopGuardEngine(
    private val ttlMs: Long = 15_000L,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private data class UploadTicket(
        val id: Long,
        val hash: String,
        val createdAtMs: Long,
    )

    private val lock = Any()
    private val tickets = ArrayDeque<UploadTicket>()
    private var nextTicketId = 1L

    fun beginLocalUpload(hash: String): Long = synchronized(lock) {
        val now = clockMs()
        pruneExpiredLocked(now)
        val id = nextTicketId++
        tickets.addLast(UploadTicket(id = id, hash = hash, createdAtMs = now))
        id
    }

    fun cancelLocalUpload(ticketId: Long) = synchronized(lock) {
        tickets.removeAll { it.id == ticketId }
    }

    fun consumeIfLocalEcho(hash: String): Boolean = synchronized(lock) {
        val now = clockMs()
        pruneExpiredLocked(now)
        val iter = tickets.iterator()
        while (iter.hasNext()) {
            if (iter.next().hash == hash) {
                iter.remove()
                return@synchronized true
            }
        }
        false
    }

    fun clear() = synchronized(lock) {
        tickets.clear()
    }

    private fun pruneExpiredLocked(nowMs: Long) {
        while (tickets.isNotEmpty() && nowMs - tickets.first().createdAtMs > ttlMs) {
            tickets.removeFirst()
        }
    }
}

/**
 * Global loop guard singleton.
 * Hash algorithm matches server syncclipboard-bridge (Rust appends profile hash for non-Text).
 */
object ClipboardLoopGuard {
    private val engine = LoopGuardEngine()

    fun computeHash(
        type: String,
        clipboard: String,
        fileName: String,
        contentHash: String = "",
    ): String {
        val raw = buildString {
            append(type)
            append('|')
            append(clipboard)
            append('|')
            append(fileName)
            if (type != "Text" && contentHash.isNotBlank()) {
                append(contentHash)
            }
        }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun beginLocalUpload(hash: String): Long = engine.beginLocalUpload(hash)

    fun cancelLocalUpload(ticketId: Long) = engine.cancelLocalUpload(ticketId)

    fun consumeIfLocalEcho(hash: String): Boolean = engine.consumeIfLocalEcho(hash)

    fun clear() = engine.clear()
}

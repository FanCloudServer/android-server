package com.fancloud.androidserver.core.connection

import android.content.Context

interface CheckpointStore {
    fun load(scopeFingerprint: String): String?
    fun commit(scopeFingerprint: String, messageId: String)
    fun clear()
}

/**
 * Persists the last successfully processed ntfy message ID scoped to the current
 * (server + credentials + subscribed topics) fingerprint so process restarts or reboots
 * can reliably resume via ?since=<id> without leaking IDs across different servers.
 */
class SharedPrefsCheckpointStore(context: Context) : CheckpointStore {
    private val prefs = context.getSharedPreferences("android_server_checkpoint", Context.MODE_PRIVATE)
    private val lock = Any()

    override fun load(scopeFingerprint: String): String? = synchronized(lock) {
        val savedScope = prefs.getString("scope_fp", null) ?: return null
        if (savedScope != scopeFingerprint) return null
        prefs.getString("last_msg_id", null)?.takeIf { it.isNotBlank() }
    }

    override fun commit(scopeFingerprint: String, messageId: String) {
        if (messageId.isBlank()) return
        synchronized(lock) {
            prefs.edit()
                .putString("scope_fp", scopeFingerprint)
                .putString("last_msg_id", messageId)
                .apply()
        }
    }

    override fun clear() {
        synchronized(lock) {
            prefs.edit().clear().apply()
        }
    }
}

class InMemoryCheckpointStore : CheckpointStore {
    private val lock = Any()
    private var savedScope: String? = null
    private var savedId: String? = null

    override fun load(scopeFingerprint: String): String? = synchronized(lock) {
        if (savedScope == scopeFingerprint) savedId else null
    }

    override fun commit(scopeFingerprint: String, messageId: String) {
        if (messageId.isBlank()) return
        synchronized(lock) {
            savedScope = scopeFingerprint
            savedId = messageId
        }
    }

    override fun clear() {
        synchronized(lock) {
            savedScope = null
            savedId = null
        }
    }
}

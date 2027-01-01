package com.fancloud.androidserver.core.connection

import android.content.Context
import org.json.JSONArray

// ntfy includes the boundary second. Keep IDs so two alerts in that second both
// arrive once, even across process restarts. Never store message bodies here.
data class AlertCheckpoint(
    val since: Long,
    val recentIds: List<String> = emptyList(),
) {
    fun after(message: NtfyMessage, advance: Boolean): AlertCheckpoint =
        AlertCheckpoint(
            if (advance) maxOf(since, message.time) else since,
            (recentIds + message.id).takeLast(512),
        )

    companion object {
        fun restore(time: Long, ids: String?, legacyId: String?, now: Long): AlertCheckpoint? {
            if (time <= 0) {
                // Old cursors may refer to uncached clipboard signals. Never send one to ntfy.
                return if (legacyId.isNullOrBlank()) null else AlertCheckpoint(now - 300)
            }
            val recent = runCatching {
                val array = JSONArray(ids ?: "[]")
                List(array.length()) { array.getString(it) }
            }.getOrDefault(emptyList())
            return AlertCheckpoint(time, recent)
        }
    }
}

interface CheckpointStore {
    fun load(scopeFingerprint: String): AlertCheckpoint?
    fun commit(scopeFingerprint: String, checkpoint: AlertCheckpoint)
    fun clear()
}

class SharedPrefsCheckpointStore(context: Context) : CheckpointStore {
    private val prefs = context.getSharedPreferences("android_server_checkpoint", Context.MODE_PRIVATE)

    @Synchronized
    override fun load(scopeFingerprint: String): AlertCheckpoint? {
        if (prefs.getString("scope_fp", null) != scopeFingerprint) return null
        val legacy = prefs.getString("last_msg_id", null)
        val checkpoint = AlertCheckpoint.restore(
            prefs.getLong("since_sec", 0), prefs.getString("recent_ids", null),
            legacy, System.currentTimeMillis() / 1000L,
        )
        if (legacy != null && checkpoint != null) commit(scopeFingerprint, checkpoint)
        return checkpoint
    }

    @Synchronized
    override fun commit(scopeFingerprint: String, checkpoint: AlertCheckpoint) {
        prefs.edit()
            .putString("scope_fp", scopeFingerprint)
            .putLong("since_sec", checkpoint.since)
            .putString("recent_ids", JSONArray(checkpoint.recentIds).toString())
            .remove("last_msg_id")
            .apply()
    }

    @Synchronized
    override fun clear() {
        prefs.edit().clear().apply()
    }
}

class InMemoryCheckpointStore : CheckpointStore {
    private var saved: Pair<String, AlertCheckpoint>? = null

    @Synchronized
    override fun load(scopeFingerprint: String) = saved?.takeIf { it.first == scopeFingerprint }?.second

    @Synchronized
    override fun commit(scopeFingerprint: String, checkpoint: AlertCheckpoint) {
        saved = scopeFingerprint to checkpoint
    }

    @Synchronized
    override fun clear() {
        saved = null
    }
}

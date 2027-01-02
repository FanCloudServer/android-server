package com.fancloud.androidserver.plugins.alerts.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.fancloud.androidserver.plugins.alerts.AlertRecord
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import org.json.JSONArray

@Entity(
    tableName = "alert_history",
    indices = [
        Index(value = ["isRead"], name = "index_alert_history_isRead"),
        Index(value = ["receivedAtMs", "id"], name = "index_alert_history_order"),
    ],
)
data class AlertRecordEntity(
    @PrimaryKey val id: String,
    val topic: String,
    val title: String,
    val body: String,
    val priority: Int,
    val receivedAtMs: Long,
    val tagsJson: String = "[]",
    val isRead: Boolean = false,
) {
    fun toAlertRecord(): AlertRecord = AlertRecord(
        id = id,
        topic = topic,
        title = title,
        body = body,
        priority = priority,
        receivedAtMs = receivedAtMs,
        tags = decodeTags(tagsJson),
    )

    companion object {
        fun fromRecord(record: AlertRecord, isRead: Boolean = false): AlertRecordEntity =
            AlertRecordEntity(
                id = record.id,
                topic = record.topic,
                title = record.title,
                body = record.body,
                priority = record.priority,
                receivedAtMs = record.receivedAtMs,
                tagsJson = encodeTags(record.tags),
                isRead = isRead,
            )

        fun encodeTags(tags: List<String>): String = JSONArray(tags).toString()

        fun decodeTags(raw: String?): List<String> = runCatching {
            val arr = JSONArray(raw ?: "[]")
            List(arr.length()) { arr.optString(it) }.filter { it.isNotEmpty() }
        }.getOrDefault(emptyList())
    }
}

@Dao
interface AlertHistoryDao {
    @Query("SELECT * FROM alert_history ORDER BY receivedAtMs DESC, id DESC LIMIT :limit")
    fun observeAll(limit: Int = 500): Flow<List<AlertRecordEntity>>

    @Query("SELECT COUNT(*) FROM alert_history WHERE isRead = 0")
    fun observeUnreadCount(): Flow<Int>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(entity: AlertRecordEntity): Long

    @Query("UPDATE alert_history SET isRead = 1 WHERE isRead = 0")
    suspend fun markAllRead()

    @Query(
        """
        DELETE FROM alert_history
        WHERE id NOT IN (
            SELECT id FROM alert_history
            ORDER BY receivedAtMs DESC, id DESC
            LIMIT :maxRows
        )
        """,
    )
    suspend fun trimToMax(maxRows: Int = 500)

    @Query("DELETE FROM alert_history")
    suspend fun clearAll()
}

@Database(
    entities = [AlertRecordEntity::class],
    version = 2,
    exportSchema = false,
)
abstract class AlertsDatabase : RoomDatabase() {
    abstract fun alertHistoryDao(): AlertHistoryDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_alert_history_isRead` ON `alert_history` (`isRead`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_alert_history_order` ON `alert_history` (`receivedAtMs`, `id`)",
                )
            }
        }

        @Volatile
        private var instance: AlertsDatabase? = null

        fun getInstance(context: Context): AlertsDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    AlertsDatabase::class.java,
                    "alerts_history.db",
                )
                    .addMigrations(MIGRATION_1_2)
                    .fallbackToDestructiveMigration()
                    .build()
                    .also { instance = it }
            }
    }
}

interface AlertHistoryStorage {
    fun observeAll(): Flow<List<AlertRecord>>
    fun observeUnreadCount(): Flow<Int>
    suspend fun insertIfAbsent(record: AlertRecord, maxRows: Int = 500): Boolean
    suspend fun markAllRead()
    suspend fun clearAll()
}

class RoomAlertHistoryStorage(
    private val dao: AlertHistoryDao,
) : AlertHistoryStorage {
    override fun observeAll(): Flow<List<AlertRecord>> =
        dao.observeAll().map { list -> list.map { it.toAlertRecord() } }

    override fun observeUnreadCount(): Flow<Int> = dao.observeUnreadCount()

    override suspend fun insertIfAbsent(record: AlertRecord, maxRows: Int): Boolean {
        val inserted = dao.insertIgnore(AlertRecordEntity.fromRecord(record, isRead = false)) != -1L
        if (inserted) {
            dao.trimToMax(maxRows)
        }
        return inserted
    }

    override suspend fun markAllRead() = dao.markAllRead()

    override suspend fun clearAll() = dao.clearAll()
}

class InMemoryAlertHistoryStorage : AlertHistoryStorage {
    private val entries = MutableStateFlow<Map<String, AlertRecordEntity>>(emptyMap())

    override fun observeAll(): Flow<List<AlertRecord>> =
        entries.map { map ->
            map.values
                .sortedWith(
                    compareByDescending<AlertRecordEntity> { it.receivedAtMs }
                        .thenByDescending { it.id },
                )
                .map { it.toAlertRecord() }
        }

    override fun observeUnreadCount(): Flow<Int> =
        entries.map { map -> map.values.count { !it.isRead } }

    override suspend fun insertIfAbsent(record: AlertRecord, maxRows: Int): Boolean {
        var added = false
        entries.update { current ->
            if (record.id in current) {
                current
            } else {
                added = true
                val next = current + (record.id to AlertRecordEntity.fromRecord(record, isRead = false))
                if (next.size <= maxRows) {
                    next
                } else {
                    next.values
                        .sortedWith(
                            compareByDescending<AlertRecordEntity> { it.receivedAtMs }
                                .thenByDescending { it.id },
                        )
                        .take(maxRows)
                        .associateBy { it.id }
                }
            }
        }
        return added
    }

    override suspend fun markAllRead() {
        entries.update { current ->
            current.mapValues { (_, v) -> if (v.isRead) v else v.copy(isRead = true) }
        }
    }

    override suspend fun clearAll() {
        entries.value = emptyMap()
    }
}

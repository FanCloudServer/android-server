package com.fancloud.androidserver.plugins.clipboard.data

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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

enum class ClipboardSyncState {
    SYNCED,
    LOCAL_ONLY,
    SERVER_ONLY,
    UPLOADING,
    DOWNLOADING,
    SYNC_ERROR;

    companion object {
        fun fromStored(value: String?): ClipboardSyncState =
            entries.firstOrNull { it.name == value } ?: SERVER_ONLY
    }
}

@Entity(
    tableName = "clipboard_history",
    indices = [
        Index(value = ["signalHash"], name = "index_clipboard_history_signalHash"),
        Index(value = ["pinned", "lastAccessedMs", "createdAtMs"], name = "index_clipboard_history_order"),
    ],
)
data class ClipboardHistoryEntity(
    @PrimaryKey val profileId: String,
    val type: String,
    val contentHash: String,
    val signalHash: String = "",
    val title: String? = null,
    val previewText: String = "",
    val fullText: String? = null,
    val hasData: Boolean = false,
    val fileName: String = "",
    val size: Long = 0L,
    val localFilePath: String? = null,
    val transferDataHash: String? = null,
    val syncState: String = ClipboardSyncState.SERVER_ONLY.name,
    val lastError: String? = null,
    val starred: Boolean = false,
    val pinned: Boolean = false,
    val autoWritten: Boolean = false,
    val createdAtMs: Long = 0L,
    val lastModifiedMs: Long = 0L,
    val lastAccessedMs: Long = 0L,
    val remoteExpired: Boolean = false,
) {
    val stateEnum: ClipboardSyncState
        get() = ClipboardSyncState.fromStored(syncState)

    val isOfficialRecord: Boolean
        get() = !profileId.startsWith("signal-")

    val isLocalReady: Boolean
        get() = if (type == "Text") fullText != null else !localFilePath.isNullOrBlank()
}

@Dao
interface ClipboardHistoryDao {
    @Query(
        """
        SELECT * FROM clipboard_history
        ORDER BY pinned DESC, lastAccessedMs DESC, createdAtMs DESC
        LIMIT 200
        """,
    )
    fun observeAll(): Flow<List<ClipboardHistoryEntity>>

    @Query("SELECT * FROM clipboard_history ORDER BY pinned DESC, lastAccessedMs DESC, createdAtMs DESC")
    suspend fun getAllSnapshot(): List<ClipboardHistoryEntity>

    @Query("SELECT * FROM clipboard_history WHERE profileId = :profileId LIMIT 1")
    suspend fun getById(profileId: String): ClipboardHistoryEntity?

    @Query("SELECT * FROM clipboard_history WHERE signalHash = :signalHash LIMIT 1")
    suspend fun getBySignalHash(signalHash: String): ClipboardHistoryEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: ClipboardHistoryEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entities: List<ClipboardHistoryEntity>)

    @Query("DELETE FROM clipboard_history WHERE profileId = :profileId")
    suspend fun deleteById(profileId: String)

    @Query(
        """
        DELETE FROM clipboard_history
        WHERE pinned = 0 AND profileId NOT IN (
            SELECT profileId FROM clipboard_history
            ORDER BY pinned DESC, lastAccessedMs DESC, createdAtMs DESC
            LIMIT :maxRows
        )
        """,
    )
    suspend fun trimToMax(maxRows: Int = 500)

    @Query("DELETE FROM clipboard_history")
    suspend fun clearAll()
}

@Database(
    entities = [ClipboardHistoryEntity::class],
    version = 3,
    exportSchema = false,
)
abstract class ClipboardDatabase : RoomDatabase() {
    abstract fun clipboardHistoryDao(): ClipboardHistoryDao

    companion object {
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_clipboard_history_signalHash` ON `clipboard_history` (`signalHash`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_clipboard_history_order` ON `clipboard_history` (`pinned`, `lastAccessedMs`, `createdAtMs`)",
                )
            }
        }

        @Volatile
        private var instance: ClipboardDatabase? = null

        fun getInstance(context: Context): ClipboardDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    ClipboardDatabase::class.java,
                    "clipboard_history.db",
                )
                    .addMigrations(MIGRATION_2_3)
                    .fallbackToDestructiveMigration()
                    .build()
                    .also { instance = it }
            }
    }
}

interface ClipboardHistoryStorage {
    fun observeAll(): Flow<List<ClipboardHistoryEntity>>
    suspend fun getAllSnapshot(): List<ClipboardHistoryEntity>
    suspend fun getById(profileId: String): ClipboardHistoryEntity?
    suspend fun getBySignalHash(signalHash: String): ClipboardHistoryEntity?
    suspend fun upsert(entity: ClipboardHistoryEntity)
    suspend fun upsertAll(entities: List<ClipboardHistoryEntity>)
    suspend fun deleteById(profileId: String)
    suspend fun clearAll()
}

class RoomClipboardHistoryStorage(
    private val dao: ClipboardHistoryDao,
    private val maxStoredRows: Int = 500,
) : ClipboardHistoryStorage {
    override fun observeAll(): Flow<List<ClipboardHistoryEntity>> = dao.observeAll()
    override suspend fun getAllSnapshot(): List<ClipboardHistoryEntity> = dao.getAllSnapshot()
    override suspend fun getById(profileId: String): ClipboardHistoryEntity? = dao.getById(profileId)
    override suspend fun getBySignalHash(signalHash: String): ClipboardHistoryEntity? = dao.getBySignalHash(signalHash)
    override suspend fun upsert(entity: ClipboardHistoryEntity) {
        dao.upsert(entity)
        dao.trimToMax(maxStoredRows)
    }

    override suspend fun upsertAll(entities: List<ClipboardHistoryEntity>) {
        dao.upsertAll(entities)
        dao.trimToMax(maxStoredRows)
    }

    override suspend fun deleteById(profileId: String) = dao.deleteById(profileId)
    override suspend fun clearAll() = dao.clearAll()
}

class InMemoryClipboardHistoryStorage(
    private val maxStoredRows: Int = 500,
) : ClipboardHistoryStorage {
    private val map = MutableStateFlow<Map<String, ClipboardHistoryEntity>>(emptyMap())

    private fun trimLocked(entries: Map<String, ClipboardHistoryEntity>): Map<String, ClipboardHistoryEntity> {
        if (entries.size <= maxStoredRows) return entries
        val keptIds = entries.values
            .sortedWith(
                compareByDescending<ClipboardHistoryEntity> { it.pinned }
                    .thenByDescending { it.lastAccessedMs }
                    .thenByDescending { it.createdAtMs },
            )
            .take(maxStoredRows)
            .mapTo(HashSet()) { it.profileId }
        return entries.filter { (id, entity) -> entity.pinned || id in keptIds }
    }

    override fun observeAll(): Flow<List<ClipboardHistoryEntity>> =
        map.map { current ->
            current.values.sortedWith(
                compareByDescending<ClipboardHistoryEntity> { it.pinned }
                    .thenByDescending { it.lastAccessedMs }
                    .thenByDescending { it.createdAtMs },
            ).take(200)
        }

    override suspend fun getAllSnapshot(): List<ClipboardHistoryEntity> =
        map.value.values.sortedWith(
            compareByDescending<ClipboardHistoryEntity> { it.pinned }
                .thenByDescending { it.lastAccessedMs }
                .thenByDescending { it.createdAtMs },
        )

    override suspend fun getById(profileId: String): ClipboardHistoryEntity? =
        map.value[profileId]

    override suspend fun getBySignalHash(signalHash: String): ClipboardHistoryEntity? =
        map.value.values.firstOrNull { it.signalHash == signalHash }

    override suspend fun upsert(entity: ClipboardHistoryEntity) {
        map.update { trimLocked(it + (entity.profileId to entity)) }
    }

    override suspend fun upsertAll(entities: List<ClipboardHistoryEntity>) {
        map.update { current ->
            val mutable = current.toMutableMap()
            entities.forEach { mutable[it.profileId] = it }
            trimLocked(mutable)
        }
    }

    override suspend fun deleteById(profileId: String) {
        map.update { it - profileId }
    }

    override suspend fun clearAll() {
        map.value = emptyMap()
    }
}

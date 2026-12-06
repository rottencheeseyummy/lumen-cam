package com.littlekenzy.lumencam.feature.lutstudio.data.db

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Entity(
    tableName = "luts",
    indices = [Index(value = ["contentHash"], unique = true)],
)
data class LutEntity(
    @PrimaryKey val id: String,
    val title: String,
    val filePath: String,
    val thumbnailPath: String?,
    val format: String,
    val lutType: String,
    val cubeSize: Int,
    val inputSpace: String,
    val outputSpace: String,
    val author: String,
    val licence: String,
    val sourceUrl: String,
    val contentHash: String,
    val folder: String,
    val tagsCsv: String,
    val colourLabelHex: Long,
    val isFavourite: Boolean,
    val fileSizeBytes: Long,
    val importedAtMs: Long,
    val lastUsedMs: Long,
    val usageCount: Int,
)

@Entity(tableName = "templates")
data class TemplateEntity(
    @PrimaryKey val id: String,
    val name: String,
    val category: String,
    val isBuiltIn: Boolean,
    val isFavourite: Boolean,
    val isPinned: Boolean,
    val pinnedOrder: Int,
    val applyOnLaunch: Boolean,
    val colourLabelHex: Long,
    val tagsCsv: String,
    val payloadJson: String,
    val usageCount: Int,
    val lastUsedMs: Long,
    val createdAtMs: Long,
    val updatedAtMs: Long,
)

@Entity(
    tableName = "usage_events",
    indices = [Index(value = ["itemId"]), Index(value = ["timestampMs"])],
)
data class UsageEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val itemId: String,
    val itemKind: String, // "TEMPLATE" or "LUT"
    val eventKind: String, // "APPLY" or "CAPTURE"
    val timestampMs: Long,
)

@Entity(tableName = "community_repos")
data class CommunityRepoEntity(
    @PrimaryKey val id: String,
    val name: String,
    val fullName: String,
    val author: String,
    val description: String,
    val htmlUrl: String,
    val defaultBranch: String,
    val licence: String,
    val stars: Int,
    val lutCount: Int,
    val formatsCsv: String,
    val tagsCsv: String,
    val lutRootPath: String,
    val samplePathsJson: String,
    val isCurated: Boolean,
    val updatedAt: String,
    val cachedAtMs: Long,
)

@Dao
interface LutDao {
    @Query("SELECT * FROM luts ORDER BY isFavourite DESC, lastUsedMs DESC, importedAtMs DESC")
    fun observeAll(): Flow<List<LutEntity>>

    @Query("SELECT * FROM luts WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): LutEntity?

    @Query("SELECT * FROM luts WHERE contentHash = :hash LIMIT 1")
    suspend fun findByHash(hash: String): LutEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: LutEntity)

    @Query("DELETE FROM luts WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("SELECT * FROM luts WHERE lastUsedMs < :cutoffMs AND importedAtMs < :cutoffMs AND isFavourite = 0")
    suspend fun findUnusedSince(cutoffMs: Long): List<LutEntity>

    @Query("UPDATE luts SET usageCount = usageCount + 1, lastUsedMs = :nowMs WHERE id = :id")
    suspend fun incrementUsage(id: String, nowMs: Long)

    @Query("UPDATE luts SET isFavourite = :fav WHERE id = :id")
    suspend fun setFavourite(id: String, fav: Boolean)

    @Query("UPDATE luts SET title = :title, folder = :folder, tagsCsv = :tagsCsv, inputSpace = :inputSpace, colourLabelHex = :colourLabelHex WHERE id = :id")
    suspend fun updateMetadata(id: String, title: String, folder: String, tagsCsv: String, inputSpace: String, colourLabelHex: Long)
}

@Dao
interface TemplateDao {
    @Query("SELECT * FROM templates ORDER BY isPinned DESC, pinnedOrder ASC, usageCount DESC, name ASC")
    fun observeAll(): Flow<List<TemplateEntity>>

    @Query("SELECT * FROM templates WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): TemplateEntity?

    @Query("SELECT COUNT(*) FROM templates")
    suspend fun count(): Int

    @Query("SELECT * FROM templates WHERE applyOnLaunch = 1 LIMIT 1")
    suspend fun getApplyOnLaunch(): TemplateEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAllIgnore(items: List<TemplateEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: TemplateEntity)

    @Query("UPDATE templates SET applyOnLaunch = 0")
    suspend fun clearApplyOnLaunch()

    @Query("UPDATE templates SET applyOnLaunch = :enabled WHERE id = :id")
    suspend fun setApplyOnLaunch(id: String, enabled: Boolean)

    @Query("UPDATE templates SET isPinned = :pinned, pinnedOrder = :order WHERE id = :id")
    suspend fun setPinned(id: String, pinned: Boolean, order: Int)

    @Query("UPDATE templates SET isFavourite = :fav WHERE id = :id")
    suspend fun setFavourite(id: String, fav: Boolean)

    @Query("UPDATE templates SET usageCount = usageCount + 1, lastUsedMs = :nowMs WHERE id = :id")
    suspend fun incrementUsage(id: String, nowMs: Long)

    @Query("UPDATE templates SET usageCount = 0, lastUsedMs = 0")
    suspend fun resetAllUsageCounts()

    @Query("DELETE FROM templates WHERE id = :id AND isBuiltIn = 0")
    suspend fun deleteUserTemplate(id: String)
}

@Dao
interface UsageEventDao {
    @Insert
    suspend fun insert(event: UsageEventEntity)

    @Query("SELECT * FROM usage_events WHERE timestampMs >= :sinceMs ORDER BY timestampMs DESC")
    fun observeRecent(sinceMs: Long): Flow<List<UsageEventEntity>>

    @Query("SELECT * FROM usage_events WHERE timestampMs >= :sinceMs")
    suspend fun getRecent(sinceMs: Long): List<UsageEventEntity>

    @Query("DELETE FROM usage_events")
    suspend fun clearAll()
}

@Dao
interface CommunityRepoDao {
    @Query("SELECT * FROM community_repos ORDER BY isCurated DESC, stars DESC")
    fun observeAll(): Flow<List<CommunityRepoEntity>>

    @Query("SELECT * FROM community_repos WHERE isCurated = 1 ORDER BY stars DESC")
    suspend fun getCurated(): List<CommunityRepoEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<CommunityRepoEntity>)

    @Query("DELETE FROM community_repos WHERE isCurated = 0")
    suspend fun clearSearchResults()
}

@Database(
    entities = [
        LutEntity::class,
        TemplateEntity::class,
        UsageEventEntity::class,
        CommunityRepoEntity::class,
    ],
    version = 1,
    exportSchema = true,
)
abstract class LutStudioDatabase : RoomDatabase() {
    abstract fun lutDao(): LutDao
    abstract fun templateDao(): TemplateDao
    abstract fun usageEventDao(): UsageEventDao
    abstract fun communityRepoDao(): CommunityRepoDao

    companion object {
        const val DB_NAME = "lumencam_lutstudio.db"

        /** Forward migration scaffold (ready for future v1 -> v2 schema additions without destructive fallback). */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Schema v1 is initial production release; preserved for forward-compatible migrations.
            }
        }
    }
}

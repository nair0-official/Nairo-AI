package com.example.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.coroutines.flow.Flow

/**
 * Persistent long-term memory record stored locally in SQLite via Room.
 */
@Entity(tableName = "memories")
data class MemoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val fact: String,
    val category: String = "general",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

@Dao
interface MemoryDao {
    @Query("SELECT * FROM memories ORDER BY updatedAt DESC")
    fun observeAllMemories(): Flow<List<MemoryEntity>>

    @Query("SELECT * FROM memories ORDER BY updatedAt DESC LIMIT :limit")
    suspend fun getRecentMemories(limit: Int = 20): List<MemoryEntity>

    @Query(
        "SELECT * FROM memories WHERE fact LIKE '%' || :query || '%' OR category LIKE '%' || :query || '%' ORDER BY updatedAt DESC"
    )
    suspend fun searchMemories(query: String): List<MemoryEntity>

    @Query("SELECT * FROM memories WHERE LOWER(TRIM(fact)) = LOWER(TRIM(:fact)) LIMIT 1")
    suspend fun findByExactFact(fact: String): MemoryEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMemory(memory: MemoryEntity): Long

    @Query("DELETE FROM memories WHERE id = :id")
    suspend fun deleteMemoryById(id: Long)

    @Query("DELETE FROM memories")
    suspend fun deleteAllMemories()
}

@Database(entities = [MemoryEntity::class], version = 1, exportSchema = false)
abstract class MemoryDatabase : RoomDatabase() {
    abstract fun memoryDao(): MemoryDao

    companion object {
        @Volatile
        private var INSTANCE: MemoryDatabase? = null

        fun getInstance(context: Context): MemoryDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    MemoryDatabase::class.java,
                    "nairo_memory.db"
                ).build().also { INSTANCE = it }
            }
        }
    }
}

/**
 * Repository abstracting Room memory operations for Gemini tools and the UI.
 */
class MemoryRepository(private val memoryDao: MemoryDao) {
    val allMemories: Flow<List<MemoryEntity>> = memoryDao.observeAllMemories()

    suspend fun saveMemory(fact: String, category: String = "general"): MemoryEntity {
        val cleanedFact = fact.trim()
        val cleanedCategory = category.trim().ifEmpty { "general" }.lowercase()
        val existing = memoryDao.findByExactFact(cleanedFact)
        val now = System.currentTimeMillis()
        val entity = if (existing != null) {
            existing.copy(category = cleanedCategory, updatedAt = now)
        } else {
            MemoryEntity(
                fact = cleanedFact,
                category = cleanedCategory,
                createdAt = now,
                updatedAt = now
            )
        }
        val insertedId = memoryDao.insertMemory(entity)
        return entity.copy(id = if (entity.id == 0L) insertedId else entity.id)
    }

    suspend fun recallMemory(query: String): List<MemoryEntity> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            return memoryDao.getRecentMemories(20)
        }
        val directMatches = memoryDao.searchMemories(trimmed)
        if (directMatches.isNotEmpty()) {
            return directMatches
        }
        // Keyword fallback when full phrase doesn't match literally
        val keywords = trimmed.split(Regex("\\s+")).filter { it.length >= 3 }
        if (keywords.isEmpty()) return emptyList()
        val combined = linkedMapOf<Long, MemoryEntity>()
        for (keyword in keywords) {
            for (item in memoryDao.searchMemories(keyword)) {
                combined[item.id] = item
            }
        }
        return combined.values.toList()
    }

    suspend fun getPromptMemories(limit: Int = 20): List<MemoryEntity> {
        return memoryDao.getRecentMemories(limit)
    }

    suspend fun deleteMemory(id: Long) {
        memoryDao.deleteMemoryById(id)
    }

    suspend fun clearAll() {
        memoryDao.deleteAllMemories()
    }
}

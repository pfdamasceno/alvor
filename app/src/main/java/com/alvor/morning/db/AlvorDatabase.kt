package com.alvor.morning.db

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
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Entity(tableName = "margin_notes", primaryKeys = ["dateKey", "regionId"])
data class MarginNoteEntity(
    val dateKey: String,
    val regionId: String,
    val noteText: String,
    val updatedAt: Long
)

@Entity(tableName = "feedback_events")
data class FeedbackEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val dateKey: String,
    val regionId: String,
    val sectionTitle: String,
    val vote: String, // "up" | "down"
    val tagsJson: String,
    val reasonNote: String, // User's 1-sentence "why" rationale
    val createdAt: Long
)

@Entity(tableName = "edition_feedback")
data class EditionFeedbackEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val dateKey: String,
    val feedbackText: String,
    val appliedSummary: String,
    val createdAt: Long
)

@Entity(tableName = "chat_messages")
data class ChatMessageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val dateKey: String,
    val regionId: String,
    val role: String, // "user" | "assistant"
    val content: String,
    val selectedSnippet: String?,
    val sourcesJson: String = "[]",
    val timestamp: String,
    val isDistilled: Boolean = false,
    val isDiscarded: Boolean = false
)

@Entity(tableName = "ledger_entries")
data class LedgerEntryEntity(
    @PrimaryKey val ledgerId: String,
    val dateKey: String,
    val regionId: String,
    val originBadge: String,
    val selectedQuote: String?,
    val coreThesis: String,
    val distilledInsight: String,
    val linkedMarginNote: String?,
    val createdAt: String,
    val transcriptJson: String
)

@Entity(tableName = "feature_suggestions")
data class FeatureSuggestionEntity(
    @PrimaryKey val id: String,
    val title: String,
    val category: String,
    val details: String,
    val status: String, // "Open" | "Built"
    val dateKey: String?,
    val regionId: String?,
    val createdAt: String,
    val updatedAt: String
)

@Entity(tableName = "exposure_history")
data class ExposureHistoryEntity(
    @PrimaryKey val id: String,
    val kind: String, // "image" | "article" | "quote" | "book" | "subtopic"
    val canonicalKey: String,
    val titleOrPreview: String,
    val creatorOrSource: String,
    val dateKey: String,
    val createdAt: Long
)

@Entity(tableName = "spark_seeds")
data class SparkSeedEntity(
    @PrimaryKey val id: String,
    val kind: String, // "book" | "topic" | "colloquy"
    val title: String,
    val creatorOrContext: String,
    val sourceOrigin: String,
    val status: String, // "Active" | "Explored" | "Archived"
    val timesSparked: Int,
    val lastSparkedDate: String?,
    val createdAt: String
)

@Dao
interface AlvorDao {
    // Margin Notes
    @Query("SELECT * FROM margin_notes WHERE dateKey = :dateKey")
    fun getMarginNotesForDate(dateKey: String): List<MarginNoteEntity>

    @Query("SELECT * FROM margin_notes WHERE dateKey = :dateKey AND regionId = :regionId LIMIT 1")
    fun getMarginNote(dateKey: String, regionId: String): MarginNoteEntity?

    @Query("SELECT * FROM margin_notes")
    fun getAllMarginNotes(): List<MarginNoteEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsertMarginNote(entity: MarginNoteEntity)

    @Query("DELETE FROM margin_notes WHERE dateKey = :dateKey AND regionId = :regionId")
    fun deleteMarginNote(dateKey: String, regionId: String)

    // Section Thumbs Up / Down + 1-Sentence Why
    @Query("SELECT * FROM feedback_events WHERE dateKey = :dateKey ORDER BY createdAt ASC")
    fun getFeedbackForDate(dateKey: String): List<FeedbackEventEntity>

    @Query("SELECT * FROM feedback_events ORDER BY createdAt DESC")
    fun getAllFeedbackEventsDesc(): List<FeedbackEventEntity>

    @Query("DELETE FROM feedback_events WHERE dateKey = :dateKey AND regionId = :regionId")
    fun deleteFeedbackForRegion(dateKey: String, regionId: String)

    @Query("UPDATE feedback_events SET regionId = 'archived:' || :archiveStamp || ':' || regionId WHERE dateKey = :dateKey AND regionId NOT LIKE 'archived:%'")
    fun archiveActiveVotesForDate(dateKey: String, archiveStamp: Long)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertFeedbackEvent(entity: FeedbackEventEntity): Long

    // Whole-Newsletter Editorial Feedback
    @Query("SELECT * FROM edition_feedback WHERE dateKey = :dateKey ORDER BY createdAt DESC")
    fun getEditionFeedbackForDate(dateKey: String): List<EditionFeedbackEntity>

    @Query("SELECT * FROM edition_feedback ORDER BY createdAt DESC")
    fun getAllEditionFeedbackDesc(): List<EditionFeedbackEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertEditionFeedback(entity: EditionFeedbackEntity): Long

    // Region-Locked Chat Messages
    @Query("SELECT * FROM chat_messages WHERE dateKey = :dateKey AND regionId = :regionId AND isDiscarded = 0 ORDER BY id ASC")
    fun getActiveThread(dateKey: String, regionId: String): List<ChatMessageEntity>

    @Query("SELECT * FROM chat_messages WHERE dateKey = :dateKey AND isDiscarded = 0 AND isDistilled = 0 ORDER BY id ASC")
    fun getUndistilledMessagesForDate(dateKey: String): List<ChatMessageEntity>

    @Query("SELECT * FROM chat_messages ORDER BY id ASC")
    fun getAllChatMessages(): List<ChatMessageEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertChatMessage(entity: ChatMessageEntity): Long

    @Query("UPDATE chat_messages SET isDistilled = 1 WHERE dateKey = :dateKey AND regionId = :regionId AND isDiscarded = 0")
    fun markThreadDistilled(dateKey: String, regionId: String)

    @Query("UPDATE chat_messages SET isDiscarded = 1 WHERE dateKey = :dateKey AND regionId = :regionId")
    fun discardThread(dateKey: String, regionId: String)

    // Distilled Beyond-the-Page Ledger
    @Query("SELECT * FROM ledger_entries WHERE dateKey = :dateKey ORDER BY createdAt DESC")
    fun getLedgerEntriesForDate(dateKey: String): List<LedgerEntryEntity>

    @Query("SELECT * FROM ledger_entries ORDER BY createdAt DESC")
    fun getAllLedgerEntries(): List<LedgerEntryEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsertLedgerEntry(entity: LedgerEntryEntity)

    @Query("DELETE FROM ledger_entries WHERE ledgerId = :ledgerId")
    fun deleteLedgerEntry(ledgerId: String)

    @Query("DELETE FROM ledger_entries WHERE dateKey = :dateKey AND regionId = :regionId")
    fun deleteLedgerEntriesForRegion(dateKey: String, regionId: String)

    @Query("SELECT * FROM ledger_entries WHERE dateKey = :dateKey AND regionId = :regionId ORDER BY createdAt DESC LIMIT 1")
    fun getLatestLedgerEntryForRegion(dateKey: String, regionId: String): LedgerEntryEntity?

    // Feature Suggestions Backlog
    @Query("SELECT * FROM feature_suggestions ORDER BY createdAt DESC")
    fun getAllFeatureSuggestions(): List<FeatureSuggestionEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsertFeatureSuggestion(entity: FeatureSuggestionEntity)

    @Query("DELETE FROM feature_suggestions WHERE id = :id")
    fun deleteFeatureSuggestion(id: String)

    // Ledger 1: Anti-Repetition Exposure History
    @Query("SELECT * FROM exposure_history ORDER BY dateKey DESC, createdAt DESC")
    fun getAllExposureHistory(): List<ExposureHistoryEntity>

    @Query("SELECT * FROM exposure_history WHERE kind = :kind ORDER BY dateKey DESC, createdAt DESC")
    fun getExposureHistoryByKind(kind: String): List<ExposureHistoryEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsertExposureRecord(entity: ExposureHistoryEntity)

    @Query("DELETE FROM exposure_history WHERE dateKey = :dateKey")
    fun deleteExposureForDate(dateKey: String)

    // Ledger 2: Spark & Curiosity Seeds
    @Query("SELECT * FROM spark_seeds ORDER BY createdAt DESC")
    fun getAllSparkSeeds(): List<SparkSeedEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsertSparkSeed(entity: SparkSeedEntity)

    @Query("DELETE FROM spark_seeds WHERE id = :id")
    fun deleteSparkSeed(id: String)
}

@Database(
    entities = [
        MarginNoteEntity::class,
        FeedbackEventEntity::class,
        EditionFeedbackEntity::class,
        ChatMessageEntity::class,
        LedgerEntryEntity::class,
        FeatureSuggestionEntity::class,
        ExposureHistoryEntity::class,
        SparkSeedEntity::class
    ],
    version = 3,
    exportSchema = true
)
abstract class AlvorDatabase : RoomDatabase() {
    abstract fun dao(): AlvorDao

    companion object {
        @Volatile
        private var INSTANCE: AlvorDatabase? = null

        /**
         * Explicit non-destructive migration from Room v1 -> v2.
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `feature_suggestions` (
                        `id` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        `category` TEXT NOT NULL,
                        `details` TEXT NOT NULL,
                        `status` TEXT NOT NULL,
                        `dateKey` TEXT,
                        `regionId` TEXT,
                        `createdAt` TEXT NOT NULL,
                        `updatedAt` TEXT NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
            }
        }

        /**
         * Explicit non-destructive migration from Room v2 -> v3.
         * Adds Anti-Repetition Exposure Ledger (`exposure_history`) and Spark & Curiosity Ledger (`spark_seeds`)
         * while preserving 100% of existing user notes, feedback rationales, chat threads, and feature suggestions.
         */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `exposure_history` (
                        `id` TEXT NOT NULL,
                        `kind` TEXT NOT NULL,
                        `canonicalKey` TEXT NOT NULL,
                        `titleOrPreview` TEXT NOT NULL,
                        `creatorOrSource` TEXT NOT NULL,
                        `dateKey` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `spark_seeds` (
                        `id` TEXT NOT NULL,
                        `kind` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        `creatorOrContext` TEXT NOT NULL,
                        `sourceOrigin` TEXT NOT NULL,
                        `status` TEXT NOT NULL,
                        `timesSparked` INTEGER NOT NULL,
                        `lastSparkedDate` TEXT,
                        `createdAt` TEXT NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
            }
        }

        private val ALL_MIGRATIONS: Array<Migration> = arrayOf(MIGRATION_1_2, MIGRATION_2_3)

        fun getInstance(context: Context): AlvorDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    AlvorDatabase::class.java,
                    "alvor_morning.db"
                )
                    .addMigrations(*ALL_MIGRATIONS)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}

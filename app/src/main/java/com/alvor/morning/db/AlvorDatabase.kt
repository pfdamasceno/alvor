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
}

@Database(
    entities = [
        MarginNoteEntity::class,
        FeedbackEventEntity::class,
        EditionFeedbackEntity::class,
        ChatMessageEntity::class,
        LedgerEntryEntity::class
    ],
    version = 1,
    exportSchema = true
)
abstract class AlvorDatabase : RoomDatabase() {
    abstract fun dao(): AlvorDao

    companion object {
        @Volatile
        private var INSTANCE: AlvorDatabase? = null

        /**
         * Explicit non-destructive migrations list.
         * Never enable `fallbackToDestructiveMigration()` so user notes, votes, and threads
         * are strictly preserved across every app upgrade.
         * When bumping `@Database(version = ...)` in future releases, add either an
         * `@Database(autoMigrations = [AutoMigration(from = X, to = Y)])` entry or a `Migration(X, Y)` here.
         */
        private val ALL_MIGRATIONS: Array<Migration> = emptyArray()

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

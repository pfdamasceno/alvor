package com.alvor.morning.model

import kotlinx.serialization.Serializable

@Serializable
data class AlvorUserProfile(
    val isConfigured: Boolean = false,
    // 1. Art & Visuals
    val artStylePreset: String = "ink", // classical | ink | minimalist | comic | botanical | photography | custom
    val artPrompt: String = "Calm ink wash landscapes, woodblock prints, or architectural line studies with generous negative space",
    val artSourceMode: String = "auto", // museum | ai | auto
    // 2. Reading Streams & Exploration Balance
    val readingFormats: List<String> = listOf("papers", "book_reviews"), // papers | news | book_reviews | essays
    val readingTopicsPrompt: String = "Curious discoveries in cognitive science, ecology, design, and computing",
    val explorationMode: String = "balanced", // focused | balanced | adventurous
    // 3. Personal Bookshelf & Off-Shelf Discovery
    val bookshelfList: String = "",
    val bookshelfQuoteStyle: String = "section", // section | masthead_quote | both | off
    val reachOutsideBookshelf: Boolean = true,
    // 4. 5-Minute Body & Mind Practice
    val bodyPracticeTypes: List<String> = listOf("meditation", "yoga"), // meditation | yoga | calisthenics | breathwork
    val bodyPracticeNotes: String = "5 minutes in the morning, gentle mobility and clear attention, no equipment required",
    // 5. Quiet Masthead Weather (ZIP / Postal Code)
    val locationZip: String = "",
    val locationDisplayName: String = "",
    val locationLatitude: Double? = null,
    val locationLongitude: Double? = null,
    val tempUnit: String = "F" // "F" | "C"
)

@Serializable
data class WeatherSnapshot(
    val zipOrQuery: String,
    val locationLabel: String,
    val tempDisplay: String,
    val conditionLabel: String,
    val highLowDisplay: String,
    val sunriseDisplay: String = "",
    val fetchedAt: String
)

@Serializable
data class EditorialCharter(
    val mastheadSubheadMode: String = "summary", // summary | quote | hidden
    val sectionOrder: List<String> = listOf("plate", "reading", "bookshelf", "practice"),
    val structuralRules: List<String> = emptyList(),
    val selectionRules: List<String> = emptyList(),
    val updatedAt: String = ""
)

@Serializable
data class AlvorFolio(
    val dateKey: String,
    val displayDate: String,
    val editionLabel: String,
    val shortTabLabel: String? = null,
    val isWelcomeSample: Boolean = false,
    val weatherSummary: WeatherSnapshot? = null,
    val mastheadSubhead: MastheadSubhead = MastheadSubhead(),
    val sections: List<FolioSection> = emptyList(),
    val userState: FolioUserState = FolioUserState(),
    val beyondThePage: List<LedgerEntry> = emptyList()
)

@Serializable
data class MastheadSubhead(
    val visible: Boolean = true,
    val mode: String = "summary", // summary | quote
    val text: String = "",
    val attribution: String? = null
)

@Serializable
data class FolioSection(
    val sectionId: String,
    val kind: String, // plate | reading | bookshelf | practice | custom
    val eyebrow: String,
    val badge: String? = null,
    val title: String,
    val subtitle: String? = null,
    val overview: String,
    val quoteAttribution: String? = null,
    val imageUrl: String? = null,
    val dropdownLabel: String = "Read more",
    val metrics: List<MetricItem> = emptyList(),
    val detailParagraphs: List<String> = emptyList(),
    val detailBullets: List<String> = emptyList(),
    val calloutTitle: String? = null,
    val calloutBody: String? = null,
    val starterPrompts: List<String> = emptyList(),
    val topicTags: List<String> = emptyList(),
    val sourceUrl: String? = null,
    val isOffShelfDiscovery: Boolean = false
)

@Serializable
data class MetricItem(
    val label: String,
    val value: String
)

@Serializable
data class FolioUserState(
    val marginNotes: Map<String, String> = emptyMap(),
    val feedbackVotes: Map<String, VoteRecord> = emptyMap(),
    val editionNotes: List<EditionFeedbackItem> = emptyList(),
    val gratitudeNote: String = ""
)

@Serializable
data class VoteRecord(
    val vote: String, // up | down
    val reasonNote: String = "",
    val tags: List<String> = emptyList(),
    val sectionTitle: String = "",
    val timestamp: String = ""
)

@Serializable
data class EditionFeedbackItem(
    val id: Long = 0,
    val dateKey: String,
    val feedbackText: String,
    val appliedSummary: String = "",
    val createdAt: String
)

@Serializable
data class LedgerEntry(
    val ledgerId: String,
    val regionId: String,
    val originBadge: String,
    val selectedQuote: String? = null,
    val coreThesis: String,
    val distilledInsight: String,
    val keyPoints: List<String> = emptyList(),
    val turnCount: Int = 0,
    val linkedMarginNote: String? = null,
    val createdAt: String,
    val messages: List<LedgerMessage> = emptyList()
)

@Serializable
data class LedgerMessage(
    val role: String, // user | assistant
    val content: String,
    val selectedSnippet: String? = null,
    val groundingSources: List<GroundingSource> = emptyList(),
    val timestamp: String
)

@Serializable
data class GroundingSource(
    val title: String,
    val url: String
)

/**
 * Ledger 1: Anti-Repetition Exposure Ledger (Images, Articles, Quotes, Books, Upvoted Subtopics).
 */
@Serializable
data class ExposureRecord(
    val id: String,
    val kind: String, // "image" | "article" | "quote" | "book" | "subtopic"
    val canonicalKey: String,
    val titleOrPreview: String,
    val creatorOrSource: String = "",
    val dateKey: String,
    val createdAt: Long
)

/**
 * Ledger 2: Spark & Curiosity Ledger (Books of Interest, New Directions, & Colloquy Tangents).
 */
@Serializable
data class SparkSeed(
    val id: String,
    val kind: String = "book", // "book" | "topic" | "colloquy"
    val title: String,
    val creatorOrContext: String = "",
    val sourceOrigin: String = "manual", // "manual" | "discuss" | "discovery" | "shelf"
    val status: String = "Active", // "Active" | "Explored" | "Archived"
    val timesSparked: Int = 0,
    val lastSparkedDate: String? = null,
    val createdAt: String
)

@Serializable
data class PortableArchiveDump(
    val exportedAt: String,
    val appVersion: String = "0.4.1",
    val userProfile: AlvorUserProfile,
    val editorialCharter: EditorialCharter,
    val marginNotes: List<BackupMarginNote> = emptyList(),
    val feedbackEvents: List<BackupFeedbackEvent> = emptyList(),
    val editionFeedback: List<EditionFeedbackItem> = emptyList(),
    val chatMessages: List<BackupChatMessage> = emptyList(),
    val ledgerEntries: List<BackupLedgerEntry> = emptyList(),
    val featureSuggestions: List<FeatureSuggestion> = emptyList(),
    val exposureHistory: List<ExposureRecord> = emptyList(),
    val sparkSeeds: List<SparkSeed> = emptyList()
)

@Serializable
data class FeatureSuggestion(
    val id: String,
    val title: String,
    val category: String = "Reading & UI",
    val details: String = "",
    val status: String = "Open", // "Open" | "Built"
    val dateKey: String? = null,
    val regionId: String? = null,
    val createdAt: String,
    val updatedAt: String = createdAt
)

@Serializable
data class ApiErrorPayload(
    val code: Int,
    val status: String,
    val model: String,
    val fallbackModel: String = "gemini-3.5-flash-lite",
    val isRetryable: Boolean,
    val message: String
)

@Serializable
data class BackupMarginNote(
    val dateKey: String,
    val regionId: String,
    val noteText: String,
    val updatedAt: Long
)

@Serializable
data class BackupFeedbackEvent(
    val dateKey: String,
    val regionId: String,
    val sectionTitle: String,
    val vote: String,
    val tagsJson: String,
    val reasonNote: String,
    val createdAt: Long
)

@Serializable
data class BackupChatMessage(
    val dateKey: String,
    val regionId: String,
    val role: String,
    val content: String,
    val selectedSnippet: String? = null,
    val sourcesJson: String = "[]",
    val timestamp: String,
    val isDistilled: Boolean = false,
    val isDiscarded: Boolean = false
)

@Serializable
data class BackupLedgerEntry(
    val ledgerId: String,
    val dateKey: String,
    val regionId: String,
    val originBadge: String,
    val selectedQuote: String? = null,
    val coreThesis: String,
    val distilledInsight: String,
    val linkedMarginNote: String? = null,
    val createdAt: String,
    val transcriptJson: String
)

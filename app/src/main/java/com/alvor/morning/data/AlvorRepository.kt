package com.alvor.morning.data

import android.content.Context
import com.alvor.morning.db.AlvorDatabase
import com.alvor.morning.db.ChatMessageEntity
import com.alvor.morning.db.EditionFeedbackEntity
import com.alvor.morning.db.ExposureHistoryEntity
import com.alvor.morning.db.FeatureSuggestionEntity
import com.alvor.morning.db.FeedbackEventEntity
import com.alvor.morning.db.LedgerEntryEntity
import com.alvor.morning.db.MarginNoteEntity
import com.alvor.morning.db.SparkSeedEntity
import com.alvor.morning.generator.MorningDiscoveryService
import com.alvor.morning.model.AlvorFolio
import com.alvor.morning.model.AlvorUserProfile
import com.alvor.morning.model.BackupChatMessage
import com.alvor.morning.model.BackupFeedbackEvent
import com.alvor.morning.model.BackupLedgerEntry
import com.alvor.morning.model.BackupMarginNote
import com.alvor.morning.model.EditionFeedbackItem
import com.alvor.morning.model.EditorialCharter
import com.alvor.morning.model.ExposureRecord
import com.alvor.morning.model.FeatureSuggestion
import com.alvor.morning.model.FolioUserState
import com.alvor.morning.model.GroundingSource
import com.alvor.morning.model.LedgerEntry
import com.alvor.morning.model.LedgerMessage
import com.alvor.morning.model.PortableArchiveDump
import com.alvor.morning.model.SparkSeed
import com.alvor.morning.model.VoteRecord
import com.alvor.morning.model.WeatherSnapshot
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.tanh

class AlvorRepository(private val context: Context) {

    private val db = AlvorDatabase.getInstance(context)
    private val dao = db.dao()

    val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
        explicitNulls = true
    }

    val compactJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = true
    }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .build()

    val configDir: File
        get() = File(context.filesDir, "config").apply { mkdirs() }

    val foliosDir: File
        get() = File(context.filesDir, "folios").apply { mkdirs() }

    val platesCacheDir: File
        get() = File(context.filesDir, "http_cache/plates").apply { mkdirs() }

    private val httpCacheDir: File
        get() = File(context.filesDir, "http_cache").apply { mkdirs() }

    val backlogDir: File
        get() = File(context.filesDir, "backlog").apply { mkdirs() }

    val ledgersDir: File
        get() = File(context.filesDir, "ledgers").apply { mkdirs() }

    private val featureRequestsFile: File
        get() = File(backlogDir, "feature_requests.json")

    private val exposureLedgerFile: File
        get() = File(ledgersDir, "exposure_ledger.json")

    private val sparkLedgerFile: File
        get() = File(ledgersDir, "spark_ledger.json")

    private val backfillMarkerFile: File
        get() = File(ledgersDir, ".v023_backfilled")

    private val weatherCacheFile: File
        get() = File(httpCacheDir, "weather_cache.json")

    private val profileFile: File
        get() = File(configDir, "user_profile.json")

    private val charterFile: File
        get() = File(configDir, "editorial_charter.json")

    // --- User Profile (4-Step Tailoring + Quiet ZIP Weather + Exploration Mode) ---

    @Synchronized
    fun loadUserProfile(): AlvorUserProfile {
        if (!profileFile.exists()) return AlvorUserProfile()
        return runCatching {
            json.decodeFromString<AlvorUserProfile>(profileFile.readText())
        }.getOrDefault(AlvorUserProfile())
    }

    @Synchronized
    fun saveUserProfile(profile: AlvorUserProfile) {
        val prev = loadUserProfile()
        val zipChanged = prev.locationZip.trim() != profile.locationZip.trim()
        val normalizedProfile = if (zipChanged && profile.locationLatitude == prev.locationLatitude) {
            // Clear stale geocoded coords when the user edits their ZIP code so it re-geocodes cleanly
            profile.copy(
                locationZip = profile.locationZip.trim(),
                locationDisplayName = "",
                locationLatitude = null,
                locationLongitude = null
            )
        } else {
            profile.copy(locationZip = profile.locationZip.trim())
        }

        profileFile.writeText(json.encodeToString(normalizedProfile))

        val charter = loadEditorialCharter()
        val nextMode = when (normalizedProfile.bookshelfQuoteStyle) {
            "masthead_quote", "both" -> "quote"
            else -> charter.mastheadSubheadMode
        }
        if (nextMode != charter.mastheadSubheadMode) {
            saveEditorialCharter(charter.copy(mastheadSubheadMode = nextMode, updatedAt = Instant.now().toString()))
        }
    }

    // --- Quiet Masthead Weather Local Cache ---

    @Synchronized
    fun saveCachedWeather(unit: String, snapshot: WeatherSnapshot) {
        val key = "${snapshot.zipOrQuery.trim().lowercase()}_${unit.uppercase()}"
        val existing = runCatching {
            if (weatherCacheFile.exists()) {
                json.decodeFromString<Map<String, WeatherSnapshot>>(weatherCacheFile.readText())
            } else emptyMap()
        }.getOrDefault(emptyMap()).toMutableMap()
        existing[key] = snapshot
        weatherCacheFile.writeText(json.encodeToString(existing))
    }

    @Synchronized
    fun loadCachedWeather(zip: String, unit: String, allowStale: Boolean = false): WeatherSnapshot? {
        val key = "${zip.trim().lowercase()}_${unit.uppercase()}"
        if (!weatherCacheFile.exists()) return null
        val map = runCatching {
            json.decodeFromString<Map<String, WeatherSnapshot>>(weatherCacheFile.readText())
        }.getOrDefault(emptyMap())
        val snap = map[key] ?: return null
        if (allowStale) return snap
        val ageMinutes = runCatching {
            Duration.between(Instant.parse(snap.fetchedAt), Instant.now()).toMinutes()
        }.getOrDefault(999L)
        return if (ageMinutes <= 90) snap else null
    }

    // --- Living Editorial Charter ---

    @Synchronized
    fun loadEditorialCharter(): EditorialCharter {
        if (!charterFile.exists()) return EditorialCharter()
        return runCatching {
            json.decodeFromString<EditorialCharter>(charterFile.readText())
        }.getOrDefault(EditorialCharter())
    }

    @Synchronized
    fun saveEditorialCharter(charter: EditorialCharter) {
        charterFile.writeText(json.encodeToString(charter.copy(updatedAt = Instant.now().toString())))
    }

    // --- Folios & Welcome Sample ---

    @Synchronized
    fun ensureWelcomeSeedInstalled() {
        val welcomeTarget = File(foliosDir, "welcome.json")
        if (!welcomeTarget.exists()) {
            context.assets.open("seed_folios/welcome.json").use { input ->
                welcomeTarget.outputStream().use { out -> input.copyTo(out) }
            }
        }
        ensureExposureLedgerBackfilled()
    }

    fun listAvailableDates(): List<String> {
        ensureWelcomeSeedInstalled()
        val allNames = foliosDir.listFiles { f -> f.isFile && f.name.endsWith(".json") }
            ?.map { it.name.removeSuffix(".json") }
            .orEmpty()

        val dated = allNames.filter { Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(it) }.sortedDescending()
        val hasWelcome = "welcome" in allNames
        return if (hasWelcome) dated + listOf("welcome") else dated
    }

    @Synchronized
    fun loadFolio(dateKey: String): AlvorFolio? {
        ensureWelcomeSeedInstalled()
        val file = File(foliosDir, "$dateKey.json")
        if (!file.exists()) return null
        val raw = runCatching { json.decodeFromString<AlvorFolio>(file.readText()) }.getOrNull() ?: return null
        return syncFolioWithDatabase(raw, persistBack = true)
    }

    @Synchronized
    fun loadFolioJson(dateKey: String): String {
        val synced = loadFolio(dateKey) ?: return "{}"
        return json.encodeToString(synced)
    }

    /**
     * Detaches prior section votes when recreating today's brief (`forceRefresh = true`) so that:
     * 1. Historical "Why" vote rationales remain intact in `feedback_events` for taste learning.
     * 2. Newly generated sections on the recreated page NEVER come pre-populated with old upvotes/downvotes.
     */
    @Synchronized
    fun detachVotesForRegeneratedEdition(dateKey: String) {
        dao.archiveActiveVotesForDate(dateKey, System.currentTimeMillis())
        dao.deleteExposureForDate(dateKey)
        val existingFile = File(foliosDir, "$dateKey.json")
        if (existingFile.exists()) {
            runCatching {
                val f = json.decodeFromString<AlvorFolio>(existingFile.readText())
                existingFile.writeText(
                    json.encodeToString(f.copy(userState = f.userState.copy(feedbackVotes = emptyMap())))
                )
            }
        }
    }

    @Synchronized
    fun saveNewlyGeneratedFolio(folio: AlvorFolio): AlvorFolio {
        recordFolioExposures(folio)
        val cleanFolio = folio.copy(
            userState = folio.userState.copy(feedbackVotes = emptyMap())
        )
        return syncFolioWithDatabase(cleanFolio, persistBack = true)
    }

    @Synchronized
    fun saveFolio(folio: AlvorFolio): AlvorFolio {
        return syncFolioWithDatabase(folio, persistBack = true)
    }

    @Synchronized
    private fun syncFolioWithDatabase(folio: AlvorFolio, persistBack: Boolean): AlvorFolio {
        val dateKey = folio.dateKey
        val activeSectionsById = folio.sections.associateBy { it.sectionId }

        // 1. Margin Notes & Daily Reflection / Gratitude (stored cleanly under reserved regionId)
        val notesMap = folio.userState.marginNotes.toMutableMap()
        dao.getMarginNotesForDate(dateKey).forEach { n ->
            if (n.noteText.isBlank()) notesMap.remove(n.regionId)
            else notesMap[n.regionId] = n.noteText
        }
        val gratitudeText = notesMap.remove(DAILY_GRATITUDE_REGION_ID)
            ?: folio.userState.gratitudeNote.trim()

        // 2. Votes + 1-sentence Why (Strictly bound ONLY to non-archived active sections with matching title!)
        val votesMap = linkedMapOf<String, VoteRecord>()
        val byRegion = dao.getFeedbackForDate(dateKey)
            .filterNot { it.regionId.startsWith("archived:") }
            .groupBy { it.regionId }

        for ((regionId, evs) in byRegion) {
            val currentSec = activeSectionsById[regionId] ?: continue
            val latest = evs.maxByOrNull { it.createdAt } ?: continue
            // Guard: if the card was regenerated with a different title, do NOT pre-populate old vote!
            if (latest.sectionTitle.isNotBlank() &&
                !latest.sectionTitle.trim().equals(currentSec.title.trim(), ignoreCase = true)
            ) {
                continue
            }
            val tags = runCatching { json.decodeFromString<List<String>>(latest.tagsJson) }.getOrDefault(emptyList())
            votesMap[regionId] = VoteRecord(
                vote = latest.vote,
                reasonNote = latest.reasonNote,
                tags = tags,
                sectionTitle = latest.sectionTitle,
                timestamp = Instant.ofEpochMilli(latest.createdAt).toString()
            )
        }

        // 3. Whole-Edition Feedback Notes
        val editionNotes = dao.getEditionFeedbackForDate(dateKey).map {
            EditionFeedbackItem(
                id = it.id,
                dateKey = it.dateKey,
                feedbackText = it.feedbackText,
                appliedSummary = it.appliedSummary,
                createdAt = Instant.ofEpochMilli(it.createdAt).toString()
            )
        }

        // 4. Beyond the Page Ledger (Strictly deduplicated to 1 distilled entry per regionId!)
        val roomLedger = dao.getLedgerEntriesForDate(dateKey).map { ent ->
            val msgs = runCatching { json.decodeFromString<List<LedgerMessage>>(ent.transcriptJson) }.getOrDefault(emptyList())
            LedgerEntry(
                ledgerId = "btp-$dateKey-${ent.regionId}",
                regionId = ent.regionId,
                originBadge = ent.originBadge,
                selectedQuote = ent.selectedQuote,
                coreThesis = ent.coreThesis,
                distilledInsight = ent.distilledInsight,
                turnCount = msgs.size,
                linkedMarginNote = ent.linkedMarginNote,
                createdAt = ent.createdAt,
                messages = emptyList()
            )
        }
        val deduplicatedByRegion = linkedMapOf<String, LedgerEntry>()
        for (entry in roomLedger) {
            deduplicatedByRegion.putIfAbsent(entry.regionId, entry)
        }
        for (fileEntry in folio.beyondThePage) {
            deduplicatedByRegion.putIfAbsent(
                fileEntry.regionId,
                fileEntry.copy(
                    ledgerId = "btp-$dateKey-${fileEntry.regionId}",
                    turnCount = if (fileEntry.turnCount > 0) fileEntry.turnCount else fileEntry.messages.size,
                    messages = emptyList()
                )
            )
        }

        val synced = folio.copy(
            userState = FolioUserState(
                marginNotes = notesMap,
                feedbackVotes = votesMap,
                editionNotes = editionNotes,
                gratitudeNote = gratitudeText
            ),
            beyondThePage = deduplicatedByRegion.values.toList()
        )

        if (persistBack) {
            File(foliosDir, "$dateKey.json").writeText(json.encodeToString(synced))
        }
        return synced
    }

    // --- Annotations, Damped Thumbs Up/Down + Subtopic Cool-Down, & Whole-Edition Feedback ---

    @Synchronized
    fun saveMarginNote(dateKey: String, regionId: String, text: String) {
        if (text.trim().isEmpty()) {
            dao.deleteMarginNote(dateKey, regionId)
        } else {
            dao.upsertMarginNote(
                MarginNoteEntity(
                    dateKey = dateKey,
                    regionId = regionId,
                    noteText = text,
                    updatedAt = System.currentTimeMillis()
                )
            )
        }
        loadFolio(dateKey)
    }

    @Synchronized
    fun saveGratitudeNote(dateKey: String, text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) {
            dao.deleteMarginNote(dateKey, DAILY_GRATITUDE_REGION_ID)
        } else {
            dao.upsertMarginNote(
                MarginNoteEntity(
                    dateKey = dateKey,
                    regionId = DAILY_GRATITUDE_REGION_ID,
                    noteText = clean,
                    updatedAt = System.currentTimeMillis()
                )
            )
        }
        loadFolio(dateKey)
    }

    fun getMarginNoteText(dateKey: String, regionId: String): String {
        return dao.getMarginNote(dateKey, regionId)?.noteText.orEmpty()
    }

    @Synchronized
    fun recordVoteWithReason(
        dateKey: String,
        regionId: String,
        vote: String,
        tags: List<String>,
        reasonNote: String
    ) {
        val folio = File(foliosDir, "$dateKey.json").takeIf { it.exists() }?.let {
            runCatching { json.decodeFromString<AlvorFolio>(it.readText()) }.getOrNull()
        }
        val sec = folio?.sections?.firstOrNull { it.sectionId == regionId }
        val sectionTitle = sec?.title ?: regionId
        val allTags = (tags + (sec?.topicTags ?: emptyList())).map { it.trim() }.filter { it.isNotEmpty() }.distinct()

        dao.deleteFeedbackForRegion(dateKey, regionId)
        val norm = vote.lowercase()
        val nowMs = System.currentTimeMillis()
        if (norm == "up" || norm == "down") {
            dao.insertFeedbackEvent(
                FeedbackEventEntity(
                    dateKey = dateKey,
                    regionId = regionId,
                    sectionTitle = sectionTitle,
                    vote = norm,
                    tagsJson = compactJson.encodeToString(allTags),
                    reasonNote = reasonNote.trim(),
                    createdAt = nowMs
                )
            )
            // Crucial anti-overfitting rule: upvoting a piece puts its specific narrow subject on a
            // short cool-down so tomorrow explores adjacent territory instead of cloning today's topic!
            if (norm == "up" && dateKey != "welcome") {
                val subKey = MorningDiscoveryService.normalizeKey(sectionTitle)
                if (subKey.isNotBlank()) {
                    upsertExposure(
                        ExposureRecord(
                            id = "subtopic:$subKey",
                            kind = "subtopic",
                            canonicalKey = subKey,
                            titleOrPreview = sectionTitle.take(110),
                            creatorOrSource = allTags.take(3).joinToString(", "),
                            dateKey = dateKey,
                            createdAt = nowMs
                        )
                    )
                }
            }
        } else if (folio != null) {
            val cleanedVotes = folio.userState.feedbackVotes.toMutableMap().apply { remove(regionId) }
            File(foliosDir, "$dateKey.json").writeText(
                json.encodeToString(folio.copy(userState = folio.userState.copy(feedbackVotes = cleanedVotes)))
            )
        }
        loadFolio(dateKey)
    }

    fun recordEditionFeedback(dateKey: String, feedbackText: String, appliedSummary: String): EditionFeedbackItem {
        val nowMs = System.currentTimeMillis()
        val id = dao.insertEditionFeedback(
            EditionFeedbackEntity(
                dateKey = dateKey,
                feedbackText = feedbackText.trim(),
                appliedSummary = appliedSummary.trim(),
                createdAt = nowMs
            )
        )
        loadFolio(dateKey)
        return EditionFeedbackItem(
            id = id,
            dateKey = dateKey,
            feedbackText = feedbackText.trim(),
            appliedSummary = appliedSummary.trim(),
            createdAt = Instant.ofEpochMilli(nowMs).toString()
        )
    }

    /**
     * Exponentially time-decayed (14-day half-life), tanh-saturated topic affinities in [-3.0, +3.0].
     * Asymmetric weights: `👎` (-1.8) strongly filters out unwanted noise, while `👍` (+0.85) acts only
     * as a gentle compass so a few upvotes never hijack future editions.
     */
    fun computeDampedTopicAffinities(referenceDate: LocalDate = LocalDate.now()): Map<String, Double> {
        val rawScores = linkedMapOf<String, Double>()
        for (ev in dao.getAllFeedbackEventsDesc()) {
            val baseDelta = when (ev.vote) {
                "up" -> 0.85
                "down" -> -1.80
                else -> 0.0
            }
            if (baseDelta == 0.0) continue
            val evDate = runCatching { LocalDate.parse(ev.dateKey) }.getOrNull()
            val daysAgo = if (evDate != null) {
                ChronoUnit.DAYS.between(evDate, referenceDate).coerceAtLeast(0L).toDouble()
            } else {
                ((System.currentTimeMillis() - ev.createdAt).coerceAtLeast(0L) / 86_400_000.0)
            }
            val decay = 0.5.pow(daysAgo / 14.0)
            val tags = runCatching { json.decodeFromString<List<String>>(ev.tagsJson) }.getOrDefault(emptyList())
            for (tag in tags) {
                val cleanTag = tag.trim().lowercase()
                if (cleanTag.isNotEmpty()) {
                    rawScores[cleanTag] = (rawScores[cleanTag] ?: 0.0) + (baseDelta * decay)
                }
            }
        }
        return rawScores.mapValues { (_, sum) ->
            val saturated = 3.0 * tanh(sum / 3.0)
            (saturated * 100.0).roundToInt() / 100.0
        }.entries.sortedByDescending { it.value }.associate { it.key to it.value }
    }

    fun computeTopicWeights(): Map<String, Int> {
        return computeDampedTopicAffinities().mapValues { (_, v) -> (v * 10.0).roundToInt() }
    }

    fun getRecentVoteRationales(limit: Int = 20): List<FeedbackEventEntity> {
        return dao.getAllFeedbackEventsDesc().take(limit)
    }

    fun getRecentEditionFeedback(limit: Int = 12): List<EditionFeedbackEntity> {
        return dao.getAllEditionFeedbackDesc().take(limit)
    }

    // =========================================================================
    // LEDGER 1: ANTI-REPETITION EXPOSURE LEDGER (AUTO-BACKFILLED + ZERO-TOKEN FILTER)
    // =========================================================================

    @Synchronized
    fun ensureExposureLedgerBackfilled() {
        if (backfillMarkerFile.exists()) return
        runCatching {
            if (exposureLedgerFile.exists()) {
                val fileRecords = json.decodeFromString<List<ExposureRecord>>(exposureLedgerFile.readText())
                fileRecords.forEach { dao.upsertExposureRecord(it.toEntity()) }
            }
            val folioFiles = foliosDir.listFiles { f ->
                f.isFile && f.name.endsWith(".json") && f.name != "welcome.json"
            }.orEmpty().sortedBy { it.name }

            for (f in folioFiles) {
                val folio = runCatching { json.decodeFromString<AlvorFolio>(f.readText()) }.getOrNull() ?: continue
                recordFolioExposures(folio, syncJsonFile = false)
            }
            persistExposureJsonMirror()
            backfillMarkerFile.writeText(Instant.now().toString())
        }
    }

    @Synchronized
    fun recordFolioExposures(folio: AlvorFolio, syncJsonFile: Boolean = true) {
        if (folio.isWelcomeSample || folio.dateKey == "welcome") return
        val dk = folio.dateKey
        val nowMs = System.currentTimeMillis()
        dao.deleteExposureForDate(dk)

        // 1. Masthead quote (if in quote mode)
        if (folio.mastheadSubhead.visible &&
            folio.mastheadSubhead.mode == "quote" &&
            folio.mastheadSubhead.text.isNotBlank()
        ) {
            val qKey = MorningDiscoveryService.quoteFingerprintKey(folio.mastheadSubhead.text)
            dao.upsertExposureRecord(
                ExposureHistoryEntity(
                    id = "quote:$qKey",
                    kind = "quote",
                    canonicalKey = qKey,
                    titleOrPreview = folio.mastheadSubhead.text.replace(Regex("\\s+"), " ").take(110),
                    creatorOrSource = folio.mastheadSubhead.attribution.orEmpty().take(80),
                    dateKey = dk,
                    createdAt = nowMs
                )
            )
        }

        // 2. Sections (Images, Articles, Bookshelf Books & Quotes)
        for (sec in folio.sections) {
            when (sec.kind) {
                "plate" -> {
                    val imgSlug = sec.imageUrl?.substringAfterLast("/")?.substringBeforeLast(".")
                        ?.let { MorningDiscoveryService.normalizeKey(it) }
                        .orEmpty()
                    val titleKey = MorningDiscoveryService.normalizeKey(sec.title)
                    val canonical = imgSlug.ifBlank { titleKey }
                    if (canonical.isNotBlank()) {
                        dao.upsertExposureRecord(
                            ExposureHistoryEntity(
                                id = "image:$canonical",
                                kind = "image",
                                canonicalKey = canonical,
                                titleOrPreview = sec.title.take(110),
                                creatorOrSource = sec.subtitle.orEmpty().substringBefore("·").trim().take(80),
                                dateKey = dk,
                                createdAt = nowMs
                            )
                        )
                    }
                    if (titleKey.isNotBlank() && titleKey != canonical) {
                        dao.upsertExposureRecord(
                            ExposureHistoryEntity(
                                id = "image:$titleKey",
                                kind = "image",
                                canonicalKey = titleKey,
                                titleOrPreview = sec.title.take(110),
                                creatorOrSource = sec.subtitle.orEmpty().substringBefore("·").trim().take(80),
                                dateKey = dk,
                                createdAt = nowMs
                            )
                        )
                    }
                }
                "bookshelf" -> {
                    if (sec.overview.isNotBlank()) {
                        val qKey = MorningDiscoveryService.quoteFingerprintKey(sec.overview)
                        dao.upsertExposureRecord(
                            ExposureHistoryEntity(
                                id = "quote:$qKey",
                                kind = "quote",
                                canonicalKey = qKey,
                                titleOrPreview = sec.overview.replace(Regex("\\s+"), " ").take(110),
                                creatorOrSource = (sec.quoteAttribution ?: sec.subtitle ?: sec.title).take(80),
                                dateKey = dk,
                                createdAt = nowMs
                            )
                        )
                    }
                    val bookLabel = (sec.quoteAttribution ?: sec.title).trim()
                    val bKey = "book:" + MorningDiscoveryService.normalizeKey(bookLabel)
                    if (bookLabel.isNotBlank()) {
                        dao.upsertExposureRecord(
                            ExposureHistoryEntity(
                                id = bKey,
                                kind = "book",
                                canonicalKey = bKey,
                                titleOrPreview = sec.title.take(100),
                                creatorOrSource = bookLabel.take(90),
                                dateKey = dk,
                                createdAt = nowMs
                            )
                        )
                    }
                }
                "reading" -> {
                    val badgeText = "${sec.badge.orEmpty()} ${sec.subtitle.orEmpty()}"
                    val arxivMatch = Regex("arXiv[:\\s]+([0-9]{4}\\.[0-9]{4,5})", RegexOption.IGNORE_CASE).find(badgeText)
                    val pmidMatch = Regex("PMID[:\\s]+([0-9]{5,10})", RegexOption.IGNORE_CASE).find(badgeText)
                    val idKey = when {
                        arxivMatch != null -> "arxiv:${arxivMatch.groupValues[1]}"
                        pmidMatch != null -> "pmid:${pmidMatch.groupValues[1]}"
                        else -> "title:${MorningDiscoveryService.normalizeKey(sec.title)}"
                    }
                    dao.upsertExposureRecord(
                        ExposureHistoryEntity(
                            id = "article:$idKey",
                            kind = "article",
                            canonicalKey = idKey,
                            titleOrPreview = sec.title.take(120),
                            creatorOrSource = sec.topicTags.take(3).joinToString(", "),
                            dateKey = dk,
                            createdAt = nowMs
                        )
                    )
                }
            }
        }

        if (syncJsonFile) {
            persistExposureJsonMirror()
        }
    }

    @Synchronized
    fun upsertExposure(record: ExposureRecord) {
        dao.upsertExposureRecord(record.toEntity())
        persistExposureJsonMirror()
    }

    @Synchronized
    fun listExposureHistory(): List<ExposureRecord> {
        ensureExposureLedgerBackfilled()
        return dao.getAllExposureHistory().map { it.toModel() }
    }

    fun getSeenKeysForKind(kind: String): Set<String> {
        ensureExposureLedgerBackfilled()
        val records = dao.getExposureHistoryByKind(kind)
        val out = HashSet<String>(records.size * 2)
        for (r in records) {
            out.add(r.canonicalKey)
            val normTitle = MorningDiscoveryService.normalizeKey(r.titleOrPreview)
            if (normTitle.isNotBlank()) {
                out.add(normTitle)
                out.add("$kind:$normTitle")
            }
        }
        return out
    }

    fun getSeenNormalizedArticleTitles(): List<String> {
        ensureExposureLedgerBackfilled()
        return dao.getExposureHistoryByKind("article").map { it.titleOrPreview }.distinct()
    }

    fun getCreatorsOnCooldown(kind: String, recentLimit: Int): Set<String> {
        ensureExposureLedgerBackfilled()
        return dao.getExposureHistoryByKind(kind)
            .take(recentLimit)
            .flatMap { rec ->
                rec.creatorOrSource.split(Regex("[,—·()]"))
                    .map { MorningDiscoveryService.normalizeKey(it) }
                    .filter { it.length >= 4 }
            }
            .toSet()
    }

    /**
     * Compact (~250-350 token max) anti-repetition & cool-down digest injected into the daily prompt.
     */
    fun buildCompactPromptExposureDigest(excludeDateKey: String): String {
        ensureExposureLedgerBackfilled()
        val all = dao.getAllExposureHistory().filter { it.dateKey != excludeDateKey }
        if (all.isEmpty()) return "(No prior editions recorded yet.)"

        val recentArticles = all.filter { it.kind == "article" }.take(16)
        val recentBooks = all.filter { it.kind == "book" }.take(12)
        val recentQuotes = all.filter { it.kind == "quote" }.take(12)
        val cooledSubtopics = all.filter { it.kind == "subtopic" }.take(8)
        val recentImages = all.filter { it.kind == "image" }.take(10)

        return buildString {
            if (recentArticles.isNotEmpty()) {
                appendLine("Previously Covered Articles/Essays (DO NOT REPEAT TOPIC OR PAPER):")
                recentArticles.forEach { appendLine("  - [${it.dateKey}] ${it.titleOrPreview}") }
            }
            if (cooledSubtopics.isNotEmpty()) {
                appendLine("Recently Upvoted Narrow Subtopics on Cool-Down (DO NOT CLONE; explore adjacent ideas instead):")
                cooledSubtopics.forEach { appendLine("  - ${it.titleOrPreview}") }
            }
            if (recentBooks.isNotEmpty()) {
                appendLine("Recently Featured Books/Authors (DO NOT REPEAT):")
                recentBooks.forEach { appendLine("  - [${it.dateKey}] ${it.creatorOrSource.ifBlank { it.titleOrPreview }}") }
            }
            if (recentQuotes.isNotEmpty()) {
                appendLine("Recently Used Quotes (DO NOT REUSE):")
                recentQuotes.forEach { appendLine("  - \"${it.titleOrPreview.take(75)}...\" (${it.creatorOrSource})") }
            }
            if (recentImages.isNotEmpty()) {
                appendLine("Recent Visual Motifs/Artworks (VARY COMPOSITION & SUBJECT):")
                recentImages.forEach { appendLine("  - ${it.titleOrPreview} (${it.creatorOrSource})") }
            }
        }.trim()
    }

    private fun persistExposureJsonMirror() {
        runCatching {
            val all = dao.getAllExposureHistory().map { it.toModel() }
            exposureLedgerFile.writeText(json.encodeToString(all))
        }
    }

    // =========================================================================
    // LEDGER 2: SPARK & CURIOSITY LEDGER (BOOKS OF INTEREST, TOPICS, COLLOQUY SPARKS)
    // =========================================================================

    @Synchronized
    fun listSparkSeeds(): List<SparkSeed> {
        val byId = linkedMapOf<String, SparkSeed>()
        dao.getAllSparkSeeds().forEach { ent ->
            byId[ent.id] = ent.toModel()
        }
        if (sparkLedgerFile.exists()) {
            runCatching {
                val fileSeeds = json.decodeFromString<List<SparkSeed>>(sparkLedgerFile.readText())
                for (seed in fileSeeds) {
                    if (seed.id !in byId) {
                        byId[seed.id] = seed
                        dao.upsertSparkSeed(seed.toEntity())
                    }
                }
            }
        }
        val sorted = byId.values.sortedWith(
            compareBy<SparkSeed> { if (it.status == "Active") 0 else 1 }
                .thenBy { it.lastSparkedDate ?: "" }
                .thenByDescending { it.createdAt }
        )
        if (sorted.isNotEmpty() || sparkLedgerFile.exists()) {
            sparkLedgerFile.writeText(json.encodeToString(sorted))
        }
        return sorted
    }

    @Synchronized
    fun listSparkSeedsJson(): String = json.encodeToString(listSparkSeeds())

    @Synchronized
    fun saveSparkSeedFromJson(rawJson: String): String {
        val nowIso = Instant.now().toString()
        val parsed = runCatching {
            json.decodeFromString<SparkSeed>(rawJson)
        }.getOrElse {
            val obj = json.parseToJsonElement(rawJson) as? JsonObject
                ?: throw IllegalArgumentException("Invalid SparkSeed JSON")
            fun str(k: String): String? = (obj[k] as? JsonPrimitive)?.content?.takeIf { it != "null" }
            val titleVal = str("title")?.trim().orEmpty()
            val kindVal = str("kind")?.trim()?.lowercase()?.takeIf { it in setOf("book", "topic", "colloquy") } ?: "book"
            SparkSeed(
                id = str("id")?.ifBlank { null } ?: "spark-$kindVal-${MorningDiscoveryService.normalizeKey(titleVal).take(40)}",
                kind = kindVal,
                title = titleVal,
                creatorOrContext = str("creatorOrContext")?.trim().orEmpty(),
                sourceOrigin = str("sourceOrigin")?.trim()?.ifBlank { null } ?: "manual",
                status = str("status")?.takeIf { it in setOf("Active", "Explored", "Archived") } ?: "Active",
                timesSparked = 0,
                lastSparkedDate = str("lastSparkedDate")?.ifBlank { null },
                createdAt = str("createdAt")?.ifBlank { null } ?: nowIso
            )
        }

        if (parsed.title.isBlank()) return listSparkSeedsJson()
        val cleanKind = parsed.kind.lowercase().takeIf { it in setOf("book", "topic", "colloquy") } ?: "book"
        val detId = parsed.id.ifBlank {
            "spark-$cleanKind-${MorningDiscoveryService.normalizeKey(parsed.title).take(44)}"
        }
        val existing = dao.getAllSparkSeeds().firstOrNull { it.id == detId }
        val clean = parsed.copy(
            id = detId,
            kind = cleanKind,
            title = parsed.title.trim(),
            creatorOrContext = parsed.creatorOrContext.trim(),
            sourceOrigin = parsed.sourceOrigin.ifBlank { "manual" },
            status = parsed.status.ifBlank { "Active" },
            timesSparked = existing?.timesSparked ?: parsed.timesSparked,
            lastSparkedDate = existing?.lastSparkedDate ?: parsed.lastSparkedDate,
            createdAt = existing?.createdAt ?: parsed.createdAt.ifBlank { nowIso }
        )
        dao.upsertSparkSeed(clean.toEntity())
        val all = listSparkSeeds()
        sparkLedgerFile.writeText(json.encodeToString(all))
        return json.encodeToString(all)
    }

    @Synchronized
    fun deleteSparkSeed(id: String): String {
        dao.deleteSparkSeed(id)
        val remaining = dao.getAllSparkSeeds().map { it.toModel() }
        sparkLedgerFile.writeText(json.encodeToString(remaining))
        return json.encodeToString(remaining)
    }

    @Synchronized
    fun markSparkSeedUsed(id: String, dateKey: String) {
        val existing = dao.getAllSparkSeeds().firstOrNull { it.id == id } ?: return
        val updated = existing.copy(
            timesSparked = existing.timesSparked + 1,
            lastSparkedDate = dateKey
        )
        dao.upsertSparkSeed(updated)
        sparkLedgerFile.writeText(json.encodeToString(listSparkSeeds()))
    }

    /**
     * Picks the Least-Recently-Used book across (Spark Ledger `book` seeds U User's Bookshelf lines),
     * avoiding books on recent cool-down so the LLM never fixates on 1-2 famous titles.
     */
    @Synchronized
    fun pickLeastRecentlyUsedBookAnchor(
        dateKey: String,
        bookshelfList: String,
        recentBooksOnCooldown: Set<String>
    ): SparkSeed? {
        val sparkBooks = listSparkSeeds().filter { it.kind == "book" && it.status == "Active" }
        val shelfCandidates = bookshelfList.lines()
            .map { it.trim().trimStart('-', '*', '•').trim() }
            .filter { it.length >= 3 }
            .map { line ->
                val parts = line.split(Regex("\\s+[—\\-–by]+\\s+"), limit = 2)
                val title = parts[0].trim()
                val author = parts.getOrNull(1)?.trim().orEmpty()
                val sid = "spark-shelf-${MorningDiscoveryService.normalizeKey(title).take(44)}"
                SparkSeed(
                    id = sid,
                    kind = "book",
                    title = title,
                    creatorOrContext = author,
                    sourceOrigin = "shelf",
                    status = "Active",
                    timesSparked = 0,
                    lastSparkedDate = null,
                    createdAt = "shelf"
                )
            }

        // Merge shelf lines into spark pool (preferring stored SparkSeed usage metadata if present)
        val mergedById = linkedMapOf<String, SparkSeed>()
        sparkBooks.forEach { mergedById[it.id] = it }
        for (sc in shelfCandidates) {
            if (sc.id !in mergedById) {
                // Check if this book appeared in exposure_history so we respect its lastUsedDate!
                val lastSeenDate = dao.getExposureHistoryByKind("book").firstOrNull { exp ->
                    val normT = MorningDiscoveryService.normalizeKey(sc.title)
                    normT.length >= 4 && (exp.canonicalKey.contains(normT) || MorningDiscoveryService.normalizeKey(exp.creatorOrSource).contains(normT))
                }?.dateKey
                mergedById[sc.id] = sc.copy(lastSparkedDate = lastSeenDate)
            }
        }
        val pool = mergedById.values.toList()
        if (pool.isEmpty()) return null

        val notCooledDown = pool.filter { seed ->
            val normT = MorningDiscoveryService.normalizeKey(seed.title)
            val normA = MorningDiscoveryService.normalizeKey(seed.creatorOrContext)
            normT !in recentBooksOnCooldown && (normA.isBlank() || normA !in recentBooksOnCooldown)
        }
        val effectivePool = notCooledDown.ifEmpty { pool }

        return effectivePool.sortedWith(
            compareBy<SparkSeed> { it.lastSparkedDate ?: "0000-00-00" }
                .thenBy { it.timesSparked }
                .thenBy { Math.floorMod((it.id + dateKey).hashCode(), 997) }
        ).firstOrNull()
    }

    @Synchronized
    fun pickDailyCuriositySpark(dateKey: String): SparkSeed? {
        val pool = listSparkSeeds().filter { it.kind in setOf("topic", "colloquy") && it.status == "Active" }
        if (pool.isEmpty()) return null
        return pool.sortedWith(
            compareBy<SparkSeed> { it.lastSparkedDate ?: "0000-00-00" }
                .thenBy { it.timesSparked }
                .thenBy { Math.floorMod((it.id + dateKey).hashCode(), 997) }
        ).firstOrNull()
    }

    // --- Region-Bound Chat & Ledger ---

    fun loadThreadJson(dateKey: String, regionId: String): String {
        val msgs = dao.getActiveThread(dateKey, regionId).map {
            val sources = runCatching {
                json.decodeFromString<List<GroundingSource>>(it.sourcesJson)
            }.getOrDefault(emptyList())
            LedgerMessage(
                role = it.role,
                content = it.content,
                selectedSnippet = it.selectedSnippet,
                groundingSources = sources,
                timestamp = it.timestamp
            )
        }
        return compactJson.encodeToString(msgs)
    }

    fun getActiveThreadMessages(dateKey: String, regionId: String): List<ChatMessageEntity> {
        return dao.getActiveThread(dateKey, regionId)
    }

    fun appendChatMessage(
        dateKey: String,
        regionId: String,
        role: String,
        content: String,
        selectedSnippet: String? = null,
        sources: List<GroundingSource> = emptyList()
    ): ChatMessageEntity {
        val entity = ChatMessageEntity(
            dateKey = dateKey,
            regionId = regionId,
            role = role,
            content = content,
            selectedSnippet = selectedSnippet?.takeIf { it.isNotBlank() },
            sourcesJson = compactJson.encodeToString(sources),
            timestamp = Instant.now().toString()
        )
        val id = dao.insertChatMessage(entity)
        return entity.copy(id = id)
    }

    fun discardThread(dateKey: String, regionId: String) {
        dao.discardThread(dateKey, regionId)
    }

    @Synchronized
    fun hasUndistilledMessages(dateKey: String, regionId: String): Boolean {
        val active = dao.getActiveThread(dateKey, regionId)
        if (active.isEmpty()) return false
        if (dao.getLatestLedgerEntryForRegion(dateKey, regionId) == null) return true
        return active.any { !it.isDistilled }
    }

    @Synchronized
    fun getExistingLedgerEntryForRegion(dateKey: String, regionId: String): LedgerEntry? {
        val ent = dao.getLatestLedgerEntryForRegion(dateKey, regionId) ?: return null
        val msgs = runCatching { json.decodeFromString<List<LedgerMessage>>(ent.transcriptJson) }.getOrDefault(emptyList())
        return LedgerEntry(
            ledgerId = "btp-$dateKey-$regionId",
            regionId = ent.regionId,
            originBadge = ent.originBadge,
            selectedQuote = ent.selectedQuote,
            coreThesis = ent.coreThesis,
            distilledInsight = ent.distilledInsight,
            turnCount = msgs.size,
            linkedMarginNote = ent.linkedMarginNote,
            createdAt = ent.createdAt,
            messages = emptyList()
        )
    }

    @Synchronized
    fun saveLedgerEntry(dateKey: String, entry: LedgerEntry) {
        val canonicalId = "btp-$dateKey-${entry.regionId}"
        dao.deleteLedgerEntriesForRegion(dateKey, entry.regionId)
        dao.upsertLedgerEntry(
            LedgerEntryEntity(
                ledgerId = canonicalId,
                dateKey = dateKey,
                regionId = entry.regionId,
                originBadge = entry.originBadge,
                selectedQuote = entry.selectedQuote,
                coreThesis = entry.coreThesis.take(140),
                distilledInsight = entry.distilledInsight,
                linkedMarginNote = entry.linkedMarginNote,
                createdAt = entry.createdAt,
                transcriptJson = compactJson.encodeToString(entry.messages)
            )
        )
        dao.markThreadDistilled(dateKey, entry.regionId)
        val file = File(foliosDir, "$dateKey.json")
        if (file.exists()) {
            runCatching {
                val f = json.decodeFromString<AlvorFolio>(file.readText())
                val cleaned = f.beyondThePage.filterNot { it.regionId == entry.regionId || it.ledgerId == canonicalId }
                file.writeText(json.encodeToString(f.copy(beyondThePage = cleaned)))
            }
        }
        loadFolio(dateKey)
    }

    @Synchronized
    fun deleteLedgerEntry(dateKey: String, ledgerId: String) {
        dao.deleteLedgerEntry(ledgerId)
        val regionSuffix = ledgerId.removePrefix("btp-$dateKey-")
        if (regionSuffix.isNotBlank() && regionSuffix != ledgerId) {
            dao.deleteLedgerEntriesForRegion(dateKey, regionSuffix)
        }
        val file = File(foliosDir, "$dateKey.json")
        if (file.exists()) {
            runCatching {
                val f = json.decodeFromString<AlvorFolio>(file.readText())
                file.writeText(
                    json.encodeToString(
                        f.copy(
                            beyondThePage = f.beyondThePage.filterNot {
                                it.ledgerId == ledgerId || (regionSuffix != ledgerId && it.regionId == regionSuffix)
                            }
                        )
                    )
                )
            }
        }
    }

    fun getUndistilledThreadsWithAtLeastTwoTurns(dateKey: String): Map<String, List<ChatMessageEntity>> {
        return dao.getUndistilledMessagesForDate(dateKey)
            .groupBy { it.regionId }
            .filterValues { msgs ->
                msgs.size >= 2 && msgs.any { it.role == "user" } && msgs.any { it.role == "assistant" }
            }
    }

    // --- Plate Caching (Museum Downloads & AI Generated Plates) ---

    fun saveCachedPlateBytes(fileName: String, bytes: ByteArray): String {
        val dest = File(platesCacheDir, fileName)
        dest.writeBytes(bytes)
        return "https://appassets.androidplatform.net/cache/plates/$fileName"
    }

    fun downloadAndCachePlate(cacheKeySlug: String, remoteUrl: String): String? {
        if (!remoteUrl.startsWith("https://")) return null
        return try {
            val req = Request.Builder()
                .url(remoteUrl)
                .header("User-Agent", "AlvorMorningApp/0.2.3 (Android; MIT Open Source)")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val bytes = resp.body?.bytes() ?: return null
                if (bytes.size < 2048) return null
                saveCachedPlateBytes("$cacheKeySlug.jpg", bytes)
            }
        } catch (_: Exception) {
            null
        }
    }

    // --- Feature Suggestions Backlog (`filesDir/backlog/feature_requests.json` + Room mirror) ---

    @Synchronized
    fun listFeatureSuggestions(): List<FeatureSuggestion> {
        val byId = linkedMapOf<String, FeatureSuggestion>()
        dao.getAllFeatureSuggestions().forEach { ent ->
            byId[ent.id] = FeatureSuggestion(
                id = ent.id,
                title = ent.title,
                category = ent.category,
                details = ent.details,
                status = ent.status,
                dateKey = ent.dateKey,
                regionId = ent.regionId,
                createdAt = ent.createdAt,
                updatedAt = ent.updatedAt
            )
        }
        if (featureRequestsFile.exists()) {
            runCatching {
                val fileItems = json.decodeFromString<List<FeatureSuggestion>>(featureRequestsFile.readText())
                for (item in fileItems) {
                    val prev = byId[item.id]
                    if (prev == null || item.updatedAt >= prev.updatedAt) {
                        byId[item.id] = item
                        dao.upsertFeatureSuggestion(item.toEntity())
                    }
                }
            }
        }
        val sorted = byId.values.sortedByDescending { it.createdAt }
        if (sorted.isNotEmpty() || featureRequestsFile.exists()) {
            featureRequestsFile.writeText(json.encodeToString(sorted))
        }
        return sorted
    }

    @Synchronized
    fun listFeatureSuggestionsJson(): String = json.encodeToString(listFeatureSuggestions())

    @Synchronized
    fun saveFeatureSuggestionFromJson(rawJson: String): String {
        val nowIso = Instant.now().toString()
        val parsed = runCatching {
            json.decodeFromString<FeatureSuggestion>(rawJson)
        }.getOrElse {
            val obj = json.parseToJsonElement(rawJson) as? JsonObject
                ?: throw IllegalArgumentException("Invalid feature suggestion JSON")
            fun str(k: String): String? = (obj[k] as? JsonPrimitive)?.content?.takeIf { it != "null" }
            FeatureSuggestion(
                id = str("id")?.ifBlank { null } ?: "feat-${System.currentTimeMillis()}",
                title = str("title")?.trim().orEmpty(),
                category = str("category")?.trim()?.ifBlank { null } ?: "Reading & UI",
                details = str("details")?.trim().orEmpty(),
                status = str("status")?.takeIf { it in setOf("Open", "Built") } ?: "Open",
                dateKey = str("dateKey")?.ifBlank { null },
                regionId = str("regionId")?.ifBlank { null },
                createdAt = str("createdAt")?.ifBlank { null } ?: nowIso,
                updatedAt = nowIso
            )
        }

        val clean = parsed.copy(
            id = parsed.id.ifBlank { "feat-${System.currentTimeMillis()}" },
            title = parsed.title.trim(),
            category = parsed.category.trim().ifBlank { "Reading & UI" },
            details = parsed.details.trim(),
            status = if (parsed.status.equals("Built", ignoreCase = true)) "Built" else "Open",
            dateKey = parsed.dateKey?.takeIf { it.isNotBlank() },
            regionId = parsed.regionId?.takeIf { it.isNotBlank() },
            createdAt = parsed.createdAt.ifBlank { nowIso },
            updatedAt = nowIso
        )

        dao.upsertFeatureSuggestion(clean.toEntity())
        val updated = listFeatureSuggestions().toMutableList()
        val idx = updated.indexOfFirst { it.id == clean.id }
        if (idx >= 0) updated[idx] = clean else updated.add(0, clean)
        val ordered = updated.sortedByDescending { it.createdAt }
        featureRequestsFile.writeText(json.encodeToString(ordered))
        return json.encodeToString(ordered)
    }

    private fun FeatureSuggestion.toEntity() = FeatureSuggestionEntity(
        id = id,
        title = title,
        category = category,
        details = details,
        status = status,
        dateKey = dateKey,
        regionId = regionId,
        createdAt = createdAt,
        updatedAt = updatedAt
    )

    private fun ExposureHistoryEntity.toModel() = ExposureRecord(
        id = id,
        kind = kind,
        canonicalKey = canonicalKey,
        titleOrPreview = titleOrPreview,
        creatorOrSource = creatorOrSource,
        dateKey = dateKey,
        createdAt = createdAt
    )

    private fun ExposureRecord.toEntity() = ExposureHistoryEntity(
        id = id,
        kind = kind,
        canonicalKey = canonicalKey,
        titleOrPreview = titleOrPreview,
        creatorOrSource = creatorOrSource,
        dateKey = dateKey,
        createdAt = createdAt
    )

    private fun SparkSeedEntity.toModel() = SparkSeed(
        id = id,
        kind = kind,
        title = title,
        creatorOrContext = creatorOrContext,
        sourceOrigin = sourceOrigin,
        status = status,
        timesSparked = timesSparked,
        lastSparkedDate = lastSparkedDate,
        createdAt = createdAt
    )

    private fun SparkSeed.toEntity() = SparkSeedEntity(
        id = id,
        kind = kind,
        title = title,
        creatorOrContext = creatorOrContext,
        sourceOrigin = sourceOrigin,
        status = status,
        timesSparked = timesSparked,
        lastSparkedDate = lastSparkedDate,
        createdAt = createdAt
    )

    // --- Portable ZIP Backup & Restore (Strictly Excludes API Keys!) ---

    @Synchronized
    fun exportArchiveToZip(outputStream: OutputStream) {
        ensureWelcomeSeedInstalled()
        listAvailableDates().forEach { loadFolio(it) }
        val syncedSuggestions = listFeatureSuggestions()
        val syncedExposure = listExposureHistory()
        val syncedSparks = listSparkSeeds()

        ZipOutputStream(outputStream.buffered()).use { zos ->
            foliosDir.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.forEach { f ->
                zos.putNextEntry(ZipEntry("folios/${f.name}"))
                f.inputStream().use { it.copyTo(zos) }
                zos.closeEntry()
            }

            platesCacheDir.listFiles { f -> f.isFile }?.forEach { p ->
                zos.putNextEntry(ZipEntry("plates/${p.name}"))
                p.inputStream().use { it.copyTo(zos) }
                zos.closeEntry()
            }

            val dump = PortableArchiveDump(
                exportedAt = Instant.now().toString(),
                userProfile = loadUserProfile(),
                editorialCharter = loadEditorialCharter(),
                marginNotes = dao.getAllMarginNotes().map {
                    BackupMarginNote(it.dateKey, it.regionId, it.noteText, it.updatedAt)
                },
                feedbackEvents = dao.getAllFeedbackEventsDesc().map {
                    BackupFeedbackEvent(it.dateKey, it.regionId, it.sectionTitle, it.vote, it.tagsJson, it.reasonNote, it.createdAt)
                },
                editionFeedback = dao.getAllEditionFeedbackDesc().map {
                    EditionFeedbackItem(it.id, it.dateKey, it.feedbackText, it.appliedSummary, Instant.ofEpochMilli(it.createdAt).toString())
                },
                chatMessages = dao.getAllChatMessages().map {
                    BackupChatMessage(it.dateKey, it.regionId, it.role, it.content, it.selectedSnippet, it.sourcesJson, it.timestamp, it.isDistilled, it.isDiscarded)
                },
                ledgerEntries = dao.getAllLedgerEntries().map {
                    BackupLedgerEntry(it.ledgerId, it.dateKey, it.regionId, it.originBadge, it.selectedQuote, it.coreThesis, it.distilledInsight, it.linkedMarginNote, it.createdAt, it.transcriptJson)
                },
                featureSuggestions = syncedSuggestions,
                exposureHistory = syncedExposure,
                sparkSeeds = syncedSparks
            )

            zos.putNextEntry(ZipEntry("database/alvor_archive.json"))
            zos.write(json.encodeToString(dump).toByteArray(Charsets.UTF_8))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("backlog/feature_requests.json"))
            zos.write(json.encodeToString(syncedSuggestions).toByteArray(Charsets.UTF_8))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("ledgers/exposure_ledger.json"))
            zos.write(json.encodeToString(syncedExposure).toByteArray(Charsets.UTF_8))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("ledgers/spark_ledger.json"))
            zos.write(json.encodeToString(syncedSparks).toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
    }

    @Synchronized
    fun importArchiveFromZip(inputStream: InputStream): Int {
        var importedCount = 0
        ZipInputStream(inputStream.buffered()).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val name = entry.name
                    val bytes = readBytes(zis)
                    when {
                        name.startsWith("folios/") && name.endsWith(".json") -> {
                            val base = File(name).name
                            if (!base.contains("..")) {
                                File(foliosDir, base).writeBytes(bytes)
                                importedCount++
                            }
                        }
                        name.startsWith("plates/") -> {
                            val base = File(name).name
                            if (base.isNotEmpty() && !base.contains("..")) {
                                File(platesCacheDir, base).writeBytes(bytes)
                            }
                        }
                        name == "database/alvor_archive.json" -> {
                            runCatching {
                                val dump = json.decodeFromString<PortableArchiveDump>(bytes.toString(Charsets.UTF_8))
                                saveUserProfile(dump.userProfile)
                                saveEditorialCharter(dump.editorialCharter)
                                dump.marginNotes.forEach {
                                    dao.upsertMarginNote(MarginNoteEntity(it.dateKey, it.regionId, it.noteText, it.updatedAt))
                                }
                                dump.feedbackEvents.forEach {
                                    dao.deleteFeedbackForRegion(it.dateKey, it.regionId)
                                    dao.insertFeedbackEvent(
                                        FeedbackEventEntity(
                                            dateKey = it.dateKey,
                                            regionId = it.regionId,
                                            sectionTitle = it.sectionTitle,
                                            vote = it.vote,
                                            tagsJson = it.tagsJson,
                                            reasonNote = it.reasonNote,
                                            createdAt = it.createdAt
                                        )
                                    )
                                }
                                dump.editionFeedback.forEach {
                                    dao.insertEditionFeedback(
                                        EditionFeedbackEntity(
                                            dateKey = it.dateKey,
                                            feedbackText = it.feedbackText,
                                            appliedSummary = it.appliedSummary,
                                            createdAt = System.currentTimeMillis()
                                        )
                                    )
                                }
                                dump.ledgerEntries.forEach {
                                    dao.deleteLedgerEntriesForRegion(it.dateKey, it.regionId)
                                    dao.upsertLedgerEntry(
                                        LedgerEntryEntity(
                                            ledgerId = "btp-${it.dateKey}-${it.regionId}",
                                            dateKey = it.dateKey,
                                            regionId = it.regionId,
                                            originBadge = it.originBadge,
                                            selectedQuote = it.selectedQuote,
                                            coreThesis = it.coreThesis,
                                            distilledInsight = it.distilledInsight,
                                            linkedMarginNote = it.linkedMarginNote,
                                            createdAt = it.createdAt,
                                            transcriptJson = it.transcriptJson
                                        )
                                    )
                                }
                                dump.featureSuggestions.forEach { feat ->
                                    dao.upsertFeatureSuggestion(feat.toEntity())
                                }
                                dump.exposureHistory.forEach { exp ->
                                    dao.upsertExposureRecord(exp.toEntity())
                                }
                                dump.sparkSeeds.forEach { sp ->
                                    dao.upsertSparkSeed(sp.toEntity())
                                }
                            }
                        }
                        name == "backlog/feature_requests.json" -> {
                            runCatching {
                                val imported = json.decodeFromString<List<FeatureSuggestion>>(bytes.toString(Charsets.UTF_8))
                                val merged = listFeatureSuggestions().associateBy { it.id }.toMutableMap()
                                for (feat in imported) {
                                    val prev = merged[feat.id]
                                    if (prev == null || feat.updatedAt >= prev.updatedAt) {
                                        merged[feat.id] = feat
                                        dao.upsertFeatureSuggestion(feat.toEntity())
                                    }
                                }
                                featureRequestsFile.writeText(json.encodeToString(merged.values.sortedByDescending { it.createdAt }))
                            }
                        }
                        name == "ledgers/exposure_ledger.json" -> {
                            runCatching {
                                val imported = json.decodeFromString<List<ExposureRecord>>(bytes.toString(Charsets.UTF_8))
                                imported.forEach { dao.upsertExposureRecord(it.toEntity()) }
                            }
                        }
                        name == "ledgers/spark_ledger.json" -> {
                            runCatching {
                                val imported = json.decodeFromString<List<SparkSeed>>(bytes.toString(Charsets.UTF_8))
                                imported.forEach { dao.upsertSparkSeed(it.toEntity()) }
                            }
                        }
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        backfillMarkerFile.delete()
        ensureExposureLedgerBackfilled()
        listFeatureSuggestions()
        listSparkSeeds()
        listAvailableDates().forEach { loadFolio(it) }
        return importedCount
    }

    private fun readBytes(zis: ZipInputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var n: Int
        while (zis.read(buf).also { n = it } != -1) out.write(buf, 0, n)
        return out.toByteArray()
    }

    companion object {
        const val DAILY_GRATITUDE_REGION_ID = "__daily_gratitude__"
    }
}

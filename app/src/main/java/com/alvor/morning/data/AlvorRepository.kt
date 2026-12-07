package com.alvor.morning.data

import android.content.Context
import com.alvor.morning.db.AlvorDatabase
import com.alvor.morning.db.ChatMessageEntity
import com.alvor.morning.db.EditionFeedbackEntity
import com.alvor.morning.db.FeatureSuggestionEntity
import com.alvor.morning.db.FeedbackEventEntity
import com.alvor.morning.db.LedgerEntryEntity
import com.alvor.morning.db.MarginNoteEntity
import com.alvor.morning.model.AlvorFolio
import com.alvor.morning.model.AlvorUserProfile
import com.alvor.morning.model.BackupChatMessage
import com.alvor.morning.model.BackupFeedbackEvent
import com.alvor.morning.model.BackupLedgerEntry
import com.alvor.morning.model.BackupMarginNote
import com.alvor.morning.model.EditionFeedbackItem
import com.alvor.morning.model.EditorialCharter
import com.alvor.morning.model.FeatureSuggestion
import com.alvor.morning.model.FolioUserState
import com.alvor.morning.model.GroundingSource
import com.alvor.morning.model.LedgerEntry
import com.alvor.morning.model.LedgerMessage
import com.alvor.morning.model.PortableArchiveDump
import com.alvor.morning.model.VoteRecord
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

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

    val backlogDir: File
        get() = File(context.filesDir, "backlog").apply { mkdirs() }

    private val featureRequestsFile: File
        get() = File(backlogDir, "feature_requests.json")

    private val profileFile: File
        get() = File(configDir, "user_profile.json")

    private val charterFile: File
        get() = File(configDir, "editorial_charter.json")

    // --- User Profile (4-Step Tailoring) ---

    @Synchronized
    fun loadUserProfile(): AlvorUserProfile {
        if (!profileFile.exists()) return AlvorUserProfile()
        return runCatching {
            json.decodeFromString<AlvorUserProfile>(profileFile.readText())
        }.getOrDefault(AlvorUserProfile())
    }

    @Synchronized
    fun saveUserProfile(profile: AlvorUserProfile) {
        profileFile.writeText(json.encodeToString(profile))
        // Sync quote placement preference into Editorial Charter if explicitly chosen
        val charter = loadEditorialCharter()
        val nextMode = when (profile.bookshelfQuoteStyle) {
            "masthead_quote", "both" -> "quote"
            else -> charter.mastheadSubheadMode
        }
        if (nextMode != charter.mastheadSubheadMode) {
            saveEditorialCharter(charter.copy(mastheadSubheadMode = nextMode, updatedAt = Instant.now().toString()))
        }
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

    @Synchronized
    fun saveFolio(folio: AlvorFolio): AlvorFolio {
        return syncFolioWithDatabase(folio, persistBack = true)
    }

    @Synchronized
    private fun syncFolioWithDatabase(folio: AlvorFolio, persistBack: Boolean): AlvorFolio {
        val dateKey = folio.dateKey

        // 1. Margin Notes
        val notesMap = folio.userState.marginNotes.toMutableMap()
        dao.getMarginNotesForDate(dateKey).forEach { n ->
            if (n.noteText.isBlank()) notesMap.remove(n.regionId)
            else notesMap[n.regionId] = n.noteText
        }

        // 2. Votes + 1-sentence Why
        val votesMap = folio.userState.feedbackVotes.toMutableMap()
        val byRegion = dao.getFeedbackForDate(dateKey).groupBy { it.regionId }
        for ((regionId, evs) in byRegion) {
            val latest = evs.maxByOrNull { it.createdAt } ?: continue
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
                messages = emptyList() // Keep UI payload lean & summary-only
            )
        }
        val deduplicatedByRegion = linkedMapOf<String, LedgerEntry>()
        // roomLedger is ordered by createdAt DESC, so first entry per regionId is always the newest distillation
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
                editionNotes = editionNotes
            ),
            beyondThePage = deduplicatedByRegion.values.toList()
        )

        if (persistBack) {
            File(foliosDir, "$dateKey.json").writeText(json.encodeToString(synced))
        }
        return synced
    }

    // --- Annotations, Thumbs Up/Down + 1-Sentence Why, & Whole-Edition Feedback ---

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
        if (norm == "up" || norm == "down") {
            dao.insertFeedbackEvent(
                FeedbackEventEntity(
                    dateKey = dateKey,
                    regionId = regionId,
                    sectionTitle = sectionTitle,
                    vote = norm,
                    tagsJson = compactJson.encodeToString(allTags),
                    reasonNote = reasonNote.trim(),
                    createdAt = System.currentTimeMillis()
                )
            )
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

    fun computeTopicWeights(): Map<String, Int> {
        val weights = linkedMapOf<String, Int>()
        for (ev in dao.getAllFeedbackEventsDesc()) {
            val delta = when (ev.vote) {
                "up" -> 2
                "down" -> -2
                else -> 0
            }
            if (delta == 0) continue
            val tags = runCatching { json.decodeFromString<List<String>>(ev.tagsJson) }.getOrDefault(emptyList())
            for (tag in tags) {
                weights[tag] = (weights[tag] ?: 0) + delta
            }
        }
        return weights.entries.sortedByDescending { it.value }.associate { it.key to it.value }
    }

    fun getRecentVoteRationales(limit: Int = 20): List<FeedbackEventEntity> {
        return dao.getAllFeedbackEventsDesc().take(limit)
    }

    fun getRecentEditionFeedback(limit: Int = 12): List<EditionFeedbackEntity> {
        return dao.getAllEditionFeedbackDesc().take(limit)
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
        // Remove any prior entry for (dateKey, regionId) so re-distilling replaces in place rather than duplicating!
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

    fun downloadAndCachePlate(dateKey: String, remoteUrl: String): String? {
        if (!remoteUrl.startsWith("https://")) return null
        return try {
            val req = Request.Builder()
                .url(remoteUrl)
                .header("User-Agent", "AlvorMorningApp/1.0 (Android; MIT Open Source)")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val bytes = resp.body?.bytes() ?: return null
                if (bytes.size < 2048) return null
                saveCachedPlateBytes("$dateKey.jpg", bytes)
            }
        } catch (_: Exception) {
            null
        }
    }

    // --- Feature Suggestions Backlog (`filesDir/backlog/feature_requests.json` + Room v2 mirror) ---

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
            val obj = json.parseToJsonElement(rawJson) as? kotlinx.serialization.json.JsonObject
                ?: throw IllegalArgumentException("Invalid feature suggestion JSON")
            fun str(k: String): String? = (obj[k] as? kotlinx.serialization.json.JsonPrimitive)?.content?.takeIf { it != "null" }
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

    // --- Portable ZIP Backup & Restore (Strictly Excludes API Keys!) ---

    @Synchronized
    fun exportArchiveToZip(outputStream: OutputStream) {
        ensureWelcomeSeedInstalled()
        listAvailableDates().forEach { loadFolio(it) }
        val syncedSuggestions = listFeatureSuggestions()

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
                featureSuggestions = syncedSuggestions
            )

            zos.putNextEntry(ZipEntry("database/alvor_archive.json"))
            zos.write(json.encodeToString(dump).toByteArray(Charsets.UTF_8))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("backlog/feature_requests.json"))
            zos.write(json.encodeToString(syncedSuggestions).toByteArray(Charsets.UTF_8))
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
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        listFeatureSuggestions()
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
}

package com.alvor.morning.bridge

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebView
import com.alvor.morning.ai.AiService
import com.alvor.morning.data.AlvorRepository
import com.alvor.morning.generator.MorningGeneratorRepository
import com.alvor.morning.model.AlvorUserProfile
import com.alvor.morning.model.ApiErrorPayload
import com.alvor.morning.model.EditorialCharter
import com.alvor.morning.settings.SecureSettingsManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

class AlvorJsBridge(
    private val webView: WebView,
    private val scope: CoroutineScope,
    private val repo: AlvorRepository,
    private val generator: MorningGeneratorRepository,
    private val aiService: AiService,
    private val settings: SecureSettingsManager,
    private val onOpenSettings: () -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())

    @JavascriptInterface
    fun listAvailableDates(): String {
        return repo.compactJson.encodeToString(repo.listAvailableDates())
    }

    @JavascriptInterface
    fun loadFolio(dateKey: String): String {
        return repo.loadFolioJson(dateKey)
    }

    /**
     * Returns non-sensitive runtime status ONLY. Raw API keys are NEVER returned to JS.
     */
    @JavascriptInterface
    fun getRuntimeStatusJson(): String {
        val profile = repo.loadUserProfile()
        val openSuggestions = runCatching {
            repo.listFeatureSuggestions().count { it.status == "Open" }
        }.getOrDefault(0)
        val activeSparks = runCatching {
            repo.listSparkSeeds().count { it.status == "Active" }
        }.getOrDefault(0)
        return buildJsonObject {
            put("provider", settings.aiProvider)
            put("providerLabel", settings.providerDisplayName())
            put("hasApiKey", settings.hasApiKey())
            put("model", settings.activeModel)
            put("fallbackModel", settings.fallbackModelForProvider())
            put("allowWebSearch", settings.allowWebSearch)
            put("morningSchedule", settings.morningScheduleEnabled)
            put("eveningSchedule", settings.eveningRollupEnabled)
            put("isProfileConfigured", profile.isConfigured)
            put("artSourceMode", profile.artSourceMode)
            put("explorationMode", profile.explorationMode)
            put("reachOutsideBookshelf", profile.reachOutsideBookshelf)
            put("locationZip", profile.locationZip)
            put("locationDisplayName", profile.locationDisplayName)
            put("tempUnit", profile.tempUnit)
            put("openSuggestionCount", openSuggestions)
            put("activeSparkCount", activeSparks)
            putJsonObject("configuredProviders") {
                put("gemini", settings.hasApiKey(SecureSettingsManager.PROVIDER_GEMINI))
                put("anthropic", settings.hasApiKey(SecureSettingsManager.PROVIDER_ANTHROPIC))
                put("openai", settings.hasApiKey(SecureSettingsManager.PROVIDER_OPENAI))
                put("openrouter", settings.hasApiKey(SecureSettingsManager.PROVIDER_OPENROUTER))
            }
        }.toString()
    }

    /**
     * One-way write from onboarding wizard for a specific provider & API key.
     */
    @JavascriptInterface
    fun saveProviderAndKeyOneWay(provider: String, rawKey: String) {
        val cleanProvider = provider.trim().lowercase()
        val trimmedKey = rawKey.trim()
        if (cleanProvider in SecureSettingsManager.SUPPORTED_PROVIDERS) {
            settings.aiProvider = cleanProvider
            if (trimmedKey.isNotEmpty()) {
                settings.setApiKeyForProvider(cleanProvider, trimmedKey)
            }
        } else if (trimmedKey.isNotEmpty()) {
            saveApiKeyOneWay(trimmedKey)
        }
    }

    @JavascriptInterface
    fun saveApiKeyOneWay(rawKey: String) {
        val trimmed = rawKey.trim()
        if (trimmed.isNotEmpty()) {
            val detected = settings.inferProviderFromKeyPrefix(trimmed) ?: settings.aiProvider
            settings.aiProvider = detected
            settings.setApiKeyForProvider(detected, trimmed)
        }
    }

    @JavascriptInterface
    fun setAllowWebSearch(enabled: Boolean) {
        settings.allowWebSearch = enabled
    }

    // --- 4-Step User Profile + Exploration Settings ---

    @JavascriptInterface
    fun getUserProfileJson(): String {
        return repo.json.encodeToString(repo.loadUserProfile())
    }

    @JavascriptInterface
    fun saveUserProfileJson(profileJson: String): String {
        val parsed = runCatching {
            repo.json.decodeFromString<AlvorUserProfile>(profileJson)
        }.getOrElse { repo.loadUserProfile() }
        val configured = parsed.copy(isConfigured = true)
        repo.saveUserProfile(configured)
        return repo.json.encodeToString(repo.loadUserProfile())
    }

    @JavascriptInterface
    fun setExplorationSettings(mode: String, reachOutsideShelf: Boolean): String {
        val cleanMode = mode.trim().lowercase().takeIf { it in setOf("focused", "balanced", "adventurous") } ?: "balanced"
        val updated = repo.loadUserProfile().copy(
            explorationMode = cleanMode,
            reachOutsideBookshelf = reachOutsideShelf
        )
        repo.saveUserProfile(updated)
        return repo.json.encodeToString(repo.loadUserProfile())
    }

    // --- Quiet Masthead Weather (ZIP / Postal Code) ---

    @JavascriptInterface
    fun getCachedWeatherJson(): String {
        val profile = repo.loadUserProfile()
        if (profile.locationZip.isBlank()) return "{}"
        val cached = repo.loadCachedWeather(profile.locationZip, profile.tempUnit, allowStale = true)
            ?: return "{}"
        return repo.compactJson.encodeToString(cached)
    }

    @JavascriptInterface
    fun saveZipAndFetchWeather(zipCode: String, tempUnit: String, forceRefresh: Boolean) {
        val cleanZip = zipCode.trim()
        val cleanUnit = if (tempUnit.trim().equals("C", ignoreCase = true)) "C" else "F"
        val current = repo.loadUserProfile()
        val zipChanged = current.locationZip.trim() != cleanZip

        val updatedProfile = if (cleanZip.isEmpty()) {
            current.copy(
                locationZip = "",
                locationDisplayName = "",
                locationLatitude = null,
                locationLongitude = null,
                tempUnit = cleanUnit
            )
        } else if (zipChanged) {
            current.copy(
                locationZip = cleanZip,
                locationDisplayName = "",
                locationLatitude = null,
                locationLongitude = null,
                tempUnit = cleanUnit
            )
        } else {
            current.copy(tempUnit = cleanUnit)
        }
        repo.saveUserProfile(updatedProfile)

        if (cleanZip.isEmpty()) {
            emitWeatherUpdated(null, null)
            return
        }

        scope.launch(Dispatchers.IO) {
            val snap = generator.fetchCurrentWeather(forceRefresh = forceRefresh || zipChanged)
            if (snap != null) {
                emitWeatherUpdated(repo.compactJson.encodeToString(snap), null)
            } else {
                emitWeatherUpdated(null, "Could not resolve weather for \"$cleanZip\". Check ZIP code or network.")
            }
        }
    }

    // --- Spark & Exposure Ledgers ---

    @JavascriptInterface
    fun listSparkSeeds(): String {
        return repo.listSparkSeedsJson()
    }

    @JavascriptInterface
    fun saveSparkSeed(jsonString: String): String {
        return repo.saveSparkSeedFromJson(jsonString)
    }

    @JavascriptInterface
    fun deleteSparkSeed(id: String): String {
        return repo.deleteSparkSeed(id)
    }

    @JavascriptInterface
    fun getExposureSummaryJson(): String {
        val all = repo.listExposureHistory()
        return buildJsonObject {
            put("totalCount", all.size)
            put("imageCount", all.count { it.kind == "image" })
            put("articleCount", all.count { it.kind == "article" })
            put("quoteCount", all.count { it.kind == "quote" })
            put("bookCount", all.count { it.kind == "book" })
            putJsonArray("recent") {
                all.take(24).forEach { rec ->
                    addJsonObject {
                        put("kind", rec.kind)
                        put("title", rec.titleOrPreview)
                        put("source", rec.creatorOrSource)
                        put("dateKey", rec.dateKey)
                    }
                }
            }
        }.toString()
    }

    // --- Bookshelf Photo Spine Scanner ---

    @JavascriptInterface
    fun scanBookshelfPhoto(requestId: String, base64Image: String, mimeType: String) {
        scope.launch(Dispatchers.IO) {
            try {
                val booksText = aiService.extractBooksFromShelfImage(base64Image, mimeType)
                emitBookshelfScanResult(requestId, booksText, null)
            } catch (e: Exception) {
                emitBookshelfScanResult(requestId, "", aiService.sanitizeError(e.message ?: "Unable to read bookshelf photo."))
            }
        }
    }

    // --- Living Editorial Charter & Whole-Newsletter Feedback ---

    @JavascriptInterface
    fun getEditorialCharterJson(): String {
        return repo.json.encodeToString(repo.loadEditorialCharter())
    }

    @JavascriptInterface
    fun saveEditorialCharterJson(charterJson: String): String {
        val parsed = runCatching {
            repo.json.decodeFromString<EditorialCharter>(charterJson)
        }.getOrElse { repo.loadEditorialCharter() }
        repo.saveEditorialCharter(parsed)
        return repo.json.encodeToString(parsed)
    }

    @JavascriptInterface
    fun submitEditionFeedback(requestId: String, dateKey: String, feedbackText: String) {
        val clean = feedbackText.trim()
        if (clean.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            val currentCharter = repo.loadEditorialCharter()
            val (updatedCharter, summary) = aiService.evolveCharterFromFeedback(currentCharter, clean)
            repo.saveEditorialCharter(updatedCharter)
            repo.recordEditionFeedback(dateKey, clean, summary)
            val charterJson = repo.json.encodeToString(updatedCharter)
            emitCharterUpdated(requestId, charterJson, summary)
        }
    }

    // --- Section Margin Notes & Thumbs Up/Down + 1-Sentence Why ---

    @JavascriptInterface
    fun saveMarginNote(dateKey: String, regionId: String, text: String) {
        repo.saveMarginNote(dateKey, regionId, text)
    }

    @JavascriptInterface
    fun saveGratitudeNote(dateKey: String, text: String) {
        repo.saveGratitudeNote(dateKey, text)
    }

    @JavascriptInterface
    fun recordFeedback(dateKey: String, regionId: String, vote: String, tagsJson: String, reasonNote: String) {
        val tags = runCatching { repo.json.decodeFromString<List<String>>(tagsJson) }.getOrDefault(emptyList())
        repo.recordVoteWithReason(dateKey, regionId, vote, tags, reasonNote)
    }

    @JavascriptInterface
    fun getRecentVoteRationalesJson(): String {
        val items = repo.getRecentVoteRationales(20).map {
            buildJsonObject {
                put("dateKey", it.dateKey)
                put("regionId", it.regionId)
                put("sectionTitle", it.sectionTitle)
                put("vote", it.vote)
                put("reasonNote", it.reasonNote)
            }
        }
        return items.toString()
    }

    @JavascriptInterface
    fun getTopicWeightsJson(): String {
        return repo.compactJson.encodeToString(repo.computeTopicWeights())
    }

    // --- Feature Suggestion Capture (`💡 Suggest a Feature`) ---

    @JavascriptInterface
    fun saveFeatureSuggestion(jsonString: String): String {
        return repo.saveFeatureSuggestionFromJson(jsonString)
    }

    @JavascriptInterface
    fun listFeatureSuggestions(): String {
        return repo.listFeatureSuggestionsJson()
    }

    @JavascriptInterface
    fun copyToClipboard(text: String): Boolean {
        return try {
            val cm = webView.context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("Alvor Feature Backlog", text))
            cm != null
        } catch (_: Exception) {
            false
        }
    }

    // --- Region-Bound Chat, Retry / Fallback Recovery & Concise Deduplicated Distillation ---

    @JavascriptInterface
    fun loadThread(dateKey: String, regionId: String): String {
        return repo.loadThreadJson(dateKey, regionId)
    }

    @JavascriptInterface
    fun sendDiscussMessage(
        requestId: String,
        dateKey: String,
        regionId: String,
        contextPayloadJson: String,
        selectedText: String,
        userMessage: String
    ) {
        val clean = userMessage.trim()
        if (clean.isEmpty()) return

        scope.launch(Dispatchers.IO) {
            repo.appendChatMessage(
                dateKey = dateKey,
                regionId = regionId,
                role = "user",
                content = clean,
                selectedSnippet = selectedText.takeIf { it.isNotBlank() }
            )
            val history = repo.getActiveThreadMessages(dateKey, regionId)
            val marginNote = repo.getMarginNoteText(dateKey, regionId)

            aiService.streamRegionColloquy(
                dateKey = dateKey,
                regionId = regionId,
                contextPayloadJson = contextPayloadJson,
                liveMarginNote = marginNote,
                selectedText = selectedText,
                historyIncludingLatestUserTurn = history,
                modelOverride = null,
                onDelta = { delta ->
                    emitStreamChunk(requestId, delta, isDone = false, sourcesJson = "[]", errorPayload = null)
                },
                onComplete = { fullText, sources ->
                    repo.appendChatMessage(
                        dateKey = dateKey,
                        regionId = regionId,
                        role = "assistant",
                        content = fullText,
                        selectedSnippet = null,
                        sources = sources
                    )
                    val srcJson = repo.compactJson.encodeToString(sources)
                    emitStreamChunk(requestId, "", isDone = true, sourcesJson = srcJson, errorPayload = null)
                },
                onError = { errPayload ->
                    emitStreamChunk(requestId, "", isDone = true, sourcesJson = "[]", errorPayload = errPayload)
                }
            )
        }
    }

    @JavascriptInterface
    fun retryDiscussMessage(
        requestId: String,
        dateKey: String,
        regionId: String,
        contextPayloadJson: String,
        selectedText: String,
        fallbackUserMessage: String,
        modelOverride: String
    ) {
        scope.launch(Dispatchers.IO) {
            var history = repo.getActiveThreadMessages(dateKey, regionId)
            val cleanFallback = fallbackUserMessage.trim()
            if ((history.isEmpty() || history.last().role != "user") && cleanFallback.isNotEmpty()) {
                repo.appendChatMessage(
                    dateKey = dateKey,
                    regionId = regionId,
                    role = "user",
                    content = cleanFallback,
                    selectedSnippet = selectedText.takeIf { it.isNotBlank() }
                )
                history = repo.getActiveThreadMessages(dateKey, regionId)
            }
            if (history.isEmpty()) return@launch

            val marginNote = repo.getMarginNoteText(dateKey, regionId)
            val effectiveSnippet = selectedText.ifBlank { history.last().selectedSnippet.orEmpty() }
            val chosenOverride = modelOverride.trim().takeIf { it.isNotBlank() }

            aiService.streamRegionColloquy(
                dateKey = dateKey,
                regionId = regionId,
                contextPayloadJson = contextPayloadJson,
                liveMarginNote = marginNote,
                selectedText = effectiveSnippet,
                historyIncludingLatestUserTurn = history,
                modelOverride = chosenOverride,
                onDelta = { delta ->
                    emitStreamChunk(requestId, delta, isDone = false, sourcesJson = "[]", errorPayload = null)
                },
                onComplete = { fullText, sources ->
                    repo.appendChatMessage(
                        dateKey = dateKey,
                        regionId = regionId,
                        role = "assistant",
                        content = fullText,
                        selectedSnippet = null,
                        sources = sources
                    )
                    val srcJson = repo.compactJson.encodeToString(sources)
                    emitStreamChunk(requestId, "", isDone = true, sourcesJson = srcJson, errorPayload = null)
                },
                onError = { errPayload ->
                    emitStreamChunk(requestId, "", isDone = true, sourcesJson = "[]", errorPayload = errPayload)
                }
            )
        }
    }

    @JavascriptInterface
    fun hasUndistilledMessages(dateKey: String, regionId: String): Boolean {
        return repo.hasUndistilledMessages(dateKey, regionId)
    }

    @JavascriptInterface
    fun distillThreadToLedger(dateKey: String, regionId: String): String {
        val msgs = repo.getActiveThreadMessages(dateKey, regionId)
        if (msgs.isEmpty()) return "{}"

        if (!repo.hasUndistilledMessages(dateKey, regionId)) {
            repo.getExistingLedgerEntryForRegion(dateKey, regionId)?.let { existing ->
                return repo.json.encodeToString(existing)
            }
        }

        val folio = repo.loadFolio(dateKey)
        val sec = folio?.sections?.firstOrNull { it.sectionId == regionId }
        val note = repo.getMarginNoteText(dateKey, regionId)
        val entry = aiService.distillThreadToLedgerEntry(
            dateKey = dateKey,
            regionId = regionId,
            sectionTitle = sec?.title ?: regionId,
            defaultBadge = sec?.eyebrow ?: "Colloquy",
            marginNote = note,
            messages = msgs
        )
        repo.saveLedgerEntry(dateKey, entry)
        return repo.json.encodeToString(entry.copy(messages = emptyList()))
    }

    @JavascriptInterface
    fun discardThread(dateKey: String, regionId: String) {
        repo.discardThread(dateKey, regionId)
    }

    @JavascriptInterface
    fun deleteLedgerEntry(dateKey: String, ledgerId: String) {
        repo.deleteLedgerEntry(dateKey, ledgerId)
    }

    // --- Live Morning Edition Generator (with Retry / Fallback Model Support) ---

    @JavascriptInterface
    fun generateDailyFolio(dateKey: String, forceRefresh: Boolean, customDirective: String) {
        generateDailyFolioWithModel(dateKey, forceRefresh, customDirective, "")
    }

    @JavascriptInterface
    fun generateDailyFolioWithModel(
        dateKey: String,
        forceRefresh: Boolean,
        customDirective: String,
        modelOverride: String
    ) {
        val chosenOverride = modelOverride.trim().takeIf { it.isNotBlank() }
        val activeModel = chosenOverride ?: settings.activeModel
        scope.launch(Dispatchers.IO) {
            try {
                generator.generateDailyFolio(
                    requestedDateKey = dateKey,
                    forceRefresh = forceRefresh,
                    customDirective = customDirective,
                    modelOverride = chosenOverride
                ) { stage, message, completedJson ->
                    emitGenerationStatus(stage, message, completedJson, null)
                }
            } catch (e: Exception) {
                val classified = aiService.classifyException(e, activeModel)
                emitGenerationStatus("error", classified.message, null, classified)
            }
        }
    }

    @JavascriptInterface
    fun openNativeSettings() {
        mainHandler.post { onOpenSettings() }
    }

    // --- Main-Thread JS Event Dispatchers ---

    private fun emitStreamChunk(
        requestId: String,
        delta: String,
        isDone: Boolean,
        sourcesJson: String,
        errorPayload: ApiErrorPayload?
    ) {
        val errMsgArg = errJs(errorPayload?.message)
        val errObjArg = if (errorPayload == null) "null" else repo.compactJson.encodeToString(errorPayload)
        val script = "if(window.onAlvorStreamChunk){window.onAlvorStreamChunk(${js(requestId)},${js(delta)},$isDone,${js(sourcesJson)},$errMsgArg,$errObjArg);}"
        mainHandler.post { webView.evaluateJavascript(script, null) }
    }

    private fun emitGenerationStatus(
        stage: String,
        message: String,
        completedJson: String?,
        errorPayload: ApiErrorPayload?
    ) {
        val folioArg = if (completedJson == null) "null" else js(completedJson)
        val errObjArg = if (errorPayload == null) "null" else repo.compactJson.encodeToString(errorPayload)
        val script = "if(window.onAlvorGenerationStatus){window.onAlvorGenerationStatus(${js(stage)},${js(message)},$folioArg,$errObjArg);}"
        mainHandler.post { webView.evaluateJavascript(script, null) }
    }

    private fun emitWeatherUpdated(snapshotJson: String?, errorMsg: String?) {
        val snapArg = if (snapshotJson == null) "null" else js(snapshotJson)
        val script = "if(window.onAlvorWeatherUpdated){window.onAlvorWeatherUpdated($snapArg,${errJs(errorMsg)});}"
        mainHandler.post { webView.evaluateJavascript(script, null) }
    }

    private fun emitCharterUpdated(requestId: String, charterJson: String, summaryMsg: String) {
        val script = "if(window.onAlvorCharterUpdated){window.onAlvorCharterUpdated(${js(requestId)},${js(charterJson)},${js(summaryMsg)});}"
        mainHandler.post { webView.evaluateJavascript(script, null) }
    }

    private fun emitBookshelfScanResult(requestId: String, booksText: String, errorMsg: String?) {
        val script = "if(window.onAlvorBookshelfScanned){window.onAlvorBookshelfScanned(${js(requestId)},${js(booksText)},${errJs(errorMsg)});}"
        mainHandler.post { webView.evaluateJavascript(script, null) }
    }

    private fun js(v: String): String = repo.compactJson.encodeToString(JsonPrimitive(v))
    private fun errJs(v: String?): String = if (v == null) "null" else js(v)
}

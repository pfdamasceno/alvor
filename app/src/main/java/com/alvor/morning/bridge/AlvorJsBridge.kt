package com.alvor.morning.bridge

import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebView
import com.alvor.morning.ai.AiService
import com.alvor.morning.data.AlvorRepository
import com.alvor.morning.generator.MorningGeneratorRepository
import com.alvor.morning.model.AlvorUserProfile
import com.alvor.morning.model.EditorialCharter
import com.alvor.morning.settings.SecureSettingsManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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
        return buildJsonObject {
            put("provider", settings.aiProvider)
            put("providerLabel", settings.providerDisplayName())
            put("hasApiKey", settings.hasApiKey())
            put("model", settings.activeModel)
            put("allowWebSearch", settings.allowWebSearch)
            put("morningSchedule", settings.morningScheduleEnabled)
            put("eveningSchedule", settings.eveningRollupEnabled)
            put("isProfileConfigured", profile.isConfigured)
            put("artSourceMode", profile.artSourceMode)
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

    /**
     * Legacy/convenience one-way write: auto-detects provider from key prefix if recognizable.
     */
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

    // --- 4-Step User Profile ---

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
        return repo.json.encodeToString(configured)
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

    // --- Region-Bound Chat & Beyond-the-Page Distillation ---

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
                onDelta = { delta ->
                    emitStreamChunk(requestId, delta, isDone = false, sourcesJson = "[]", errorMsg = null)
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
                    emitStreamChunk(requestId, "", isDone = true, sourcesJson = srcJson, errorMsg = null)
                },
                onError = { err ->
                    emitStreamChunk(requestId, "", isDone = true, sourcesJson = "[]", errorMsg = err)
                }
            )
        }
    }

    @JavascriptInterface
    fun distillThreadToLedger(dateKey: String, regionId: String): String {
        val msgs = repo.getActiveThreadMessages(dateKey, regionId)
        if (msgs.isEmpty()) return "{}"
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
        return repo.json.encodeToString(entry)
    }

    @JavascriptInterface
    fun discardThread(dateKey: String, regionId: String) {
        repo.discardThread(dateKey, regionId)
    }

    @JavascriptInterface
    fun deleteLedgerEntry(dateKey: String, ledgerId: String) {
        repo.deleteLedgerEntry(dateKey, ledgerId)
    }

    // --- Live Morning Edition Generator ---

    @JavascriptInterface
    fun generateDailyFolio(dateKey: String, forceRefresh: Boolean, customDirective: String) {
        scope.launch(Dispatchers.IO) {
            try {
                generator.generateDailyFolio(
                    requestedDateKey = dateKey,
                    forceRefresh = forceRefresh,
                    customDirective = customDirective
                ) { stage, message, completedJson ->
                    emitGenerationStatus(stage, message, completedJson)
                }
            } catch (e: Exception) {
                emitGenerationStatus("error", aiService.sanitizeError(e.message ?: "Synthesis failed."), null)
            }
        }
    }

    @JavascriptInterface
    fun openNativeSettings() {
        mainHandler.post { onOpenSettings() }
    }

    // --- Main-Thread JS Event Dispatchers ---

    private fun emitStreamChunk(requestId: String, delta: String, isDone: Boolean, sourcesJson: String, errorMsg: String?) {
        val script = "if(window.onAlvorStreamChunk){window.onAlvorStreamChunk(${js(requestId)},${js(delta)},$isDone,${js(sourcesJson)},${errJs(errorMsg)});}"
        mainHandler.post { webView.evaluateJavascript(script, null) }
    }

    private fun emitGenerationStatus(stage: String, message: String, completedJson: String?) {
        val folioArg = if (completedJson == null) "null" else js(completedJson)
        val script = "if(window.onAlvorGenerationStatus){window.onAlvorGenerationStatus(${js(stage)},${js(message)},$folioArg);}"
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

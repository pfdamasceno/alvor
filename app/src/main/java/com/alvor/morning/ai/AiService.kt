package com.alvor.morning.ai

import android.util.Base64
import com.alvor.morning.db.ChatMessageEntity
import com.alvor.morning.model.ApiErrorPayload
import com.alvor.morning.model.EditorialCharter
import com.alvor.morning.model.GroundingSource
import com.alvor.morning.model.LedgerEntry
import com.alvor.morning.model.LedgerMessage
import com.alvor.morning.settings.SecureSettingsManager
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.SocketTimeoutException
import java.time.Instant
import java.util.concurrent.TimeUnit

class AiProviderException(val payload: ApiErrorPayload) : RuntimeException(payload.message)

/**
 * Unified Multi-Provider AI Client for Alvor v0.2.2.
 * Supports:
 * - Google Gemini (`generativelanguage.googleapis.com/v1beta`, header `x-goog-api-key`)
 * - Anthropic Claude (`api.anthropic.com/v1/messages`, header `x-api-key`)
 * - OpenAI (`api.openai.com/v1/chat/completions`, `/v1/responses`, `/v1/images/generations`, header `Authorization: Bearer`)
 * - OpenRouter / Custom OpenAI-Compatible (`<baseUrl>/chat/completions`, header `Authorization: Bearer`)
 */
class AiService(private val settings: SecureSettingsManager) {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(35, TimeUnit.SECONDS)
        .build()

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    /**
     * Scrubs any potential secret/token strings across all supported providers before surfacing errors to UI.
     */
    fun sanitizeError(raw: String): String {
        var safe = raw
        for (storedKey in settings.getAllStoredKeysForRedaction()) {
            safe = safe.replace(storedKey, "[REDACTED]")
        }
        safe = safe.replace(Regex("AIza[0-9A-Za-z_\\-]{20,}"), "[REDACTED]")
        safe = safe.replace(Regex("sk-ant-[0-9A-Za-z_\\-]{12,}"), "[REDACTED]")
        safe = safe.replace(Regex("sk-or-[0-9A-Za-z_\\-]{12,}"), "[REDACTED]")
        safe = safe.replace(Regex("sk-[0-9A-Za-z_\\-]{16,}"), "[REDACTED]")
        return safe.take(320)
    }

    fun classifyHttpError(
        providerTag: String,
        code: Int,
        model: String,
        rawBody: String,
        httpMessage: String
    ): ApiErrorPayload {
        val cleanModel = model.removePrefix("models/")
        val fallback = settings.fallbackModelForProvider(settings.aiProvider)
        var parsedStatus = ""
        var parsedMsg = ""

        runCatching {
            val root = json.parseToJsonElement(rawBody).jsonObject
            val errNode = root["error"]
            if (errNode is JsonObject) {
                parsedStatus = errNode["status"]?.jsonPrimitive?.contentOrNull
                    ?: errNode["type"]?.jsonPrimitive?.contentOrNull
                    ?: errNode["code"]?.jsonPrimitive?.contentOrNull.orEmpty()
                parsedMsg = errNode["message"]?.jsonPrimitive?.contentOrNull.orEmpty()
            }
        }

        val resolvedStatus = parsedStatus.ifBlank {
            when (code) {
                429 -> "RESOURCE_EXHAUSTED"
                503, 529 -> "UNAVAILABLE"
                504 -> "DEADLINE_EXCEEDED"
                500, 502 -> "INTERNAL"
                401, 403 -> "PERMISSION_DENIED"
                else -> "HTTP_$code"
            }
        }

        val isRetryable = code in setOf(429, 503, 529, 500, 502, 504, 408)
        val detail = sanitizeError(parsedMsg.ifBlank { rawBody.ifBlank { httpMessage } })
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(180)

        val friendly = when (code) {
            503, 529 -> "High demand ($code) on $cleanModel" +
                if (detail.isNotBlank()) " — $detail" else " — model temporarily overloaded."
            429 -> "Rate limit / capacity exhausted (429) on $cleanModel" +
                if (detail.isNotBlank()) " — $detail" else " — quota or burst capacity reached."
            502, 504 -> "Upstream gateway timeout ($code) on $cleanModel — tap Try Again."
            else -> "$providerTag HTTP $code on $cleanModel: ${detail.ifBlank { resolvedStatus }}"
        }

        return ApiErrorPayload(
            code = code,
            status = resolvedStatus,
            model = cleanModel,
            fallbackModel = fallback,
            isRetryable = isRetryable,
            message = friendly
        )
    }

    fun classifyException(e: Throwable, modelHint: String? = null): ApiErrorPayload {
        if (e is AiProviderException) return e.payload
        val cleanModel = (modelHint?.takeIf { it.isNotBlank() } ?: settings.activeModel).removePrefix("models/")
        val fallback = settings.fallbackModelForProvider(settings.aiProvider)
        val detail = sanitizeError(e.message ?: e.javaClass.simpleName)
        return when (e) {
            is SocketTimeoutException -> ApiErrorPayload(
                code = 504,
                status = "TIMEOUT",
                model = cleanModel,
                fallbackModel = fallback,
                isRetryable = true,
                message = "Request timed out on $cleanModel — tap Try Again or use fallback model."
            )
            is IOException -> ApiErrorPayload(
                code = 503,
                status = "NETWORK_TRANSIENT",
                model = cleanModel,
                fallbackModel = fallback,
                isRetryable = true,
                message = "Transient connection interruption on $cleanModel ($detail)."
            )
            else -> ApiErrorPayload(
                code = 0,
                status = "CLIENT_ERROR",
                model = cleanModel,
                fallbackModel = fallback,
                isRetryable = false,
                message = detail
            )
        }
    }

    fun buildRegionSystemInstruction(
        dateKey: String,
        regionId: String,
        contextPayloadJson: String,
        liveMarginNote: String,
        selectedText: String
    ): String {
        return buildString {
            appendLine(
                "Respond as a calm, rigorous, knowledgeable peer. Lead directly with clear substance. " +
                    "Zero flattery, zero introductory filler, zero motivational clichés. " +
                    "Anchor your analysis to the bound section context below."
            )
            if (settings.allowWebSearch) {
                appendLine("Live web search is enabled by user permission when external verification or current context is helpful.")
            } else {
                appendLine("Web search is disabled by user preference; rely strictly on the provided section context and established domain knowledge.")
            }
            appendLine()
            appendLine("=== BOUND SECTION CONTEXT ($dateKey / $regionId) ===")
            appendLine(contextPayloadJson.ifBlank { "{}" })
            appendLine("====================================================")
            if (liveMarginNote.isNotBlank()) {
                appendLine("\n=== USER'S MARGIN NOTE ===\n$liveMarginNote")
            }
            if (selectedText.isNotBlank()) {
                appendLine("\n=== SELECTED PASSAGE ===\n$selectedText")
            }
        }
    }

    // =========================================================================
    // 1. STREAMING REGION COLLOQUY (MULTI-PROVIDER SSE + STRUCTURED ERRORS)
    // =========================================================================

    fun streamRegionColloquy(
        dateKey: String,
        regionId: String,
        contextPayloadJson: String,
        liveMarginNote: String,
        selectedText: String,
        historyIncludingLatestUserTurn: List<ChatMessageEntity>,
        modelOverride: String? = null,
        onDelta: (String) -> Unit,
        onComplete: (String, List<GroundingSource>) -> Unit,
        onError: (ApiErrorPayload) -> Unit
    ) {
        val provider = settings.aiProvider
        val apiKey = settings.getApiKeyForProvider(provider)
        val providerLabel = settings.providerDisplayName(provider)
        val model = modelOverride?.trim()?.takeIf { it.isNotBlank() } ?: settings.getModelForProvider(provider)

        if (apiKey.isBlank()) {
            onError(
                ApiErrorPayload(
                    code = 401,
                    status = "MISSING_API_KEY",
                    model = model,
                    fallbackModel = settings.fallbackModelForProvider(provider),
                    isRetryable = false,
                    message = "No $providerLabel API key configured yet. Tap ⚙ Settings to add your key."
                )
            )
            return
        }

        val systemPrompt = buildRegionSystemInstruction(
            dateKey = dateKey,
            regionId = regionId,
            contextPayloadJson = contextPayloadJson,
            liveMarginNote = liveMarginNote,
            selectedText = selectedText
        )

        try {
            when (provider) {
                SecureSettingsManager.PROVIDER_ANTHROPIC ->
                    streamAnthropic(model, apiKey, systemPrompt, historyIncludingLatestUserTurn, settings.allowWebSearch, onDelta, onComplete, onError)
                SecureSettingsManager.PROVIDER_OPENAI ->
                    streamOpenAi(model, apiKey, systemPrompt, historyIncludingLatestUserTurn, settings.allowWebSearch, onDelta, onComplete, onError)
                SecureSettingsManager.PROVIDER_OPENROUTER ->
                    streamOpenAiCompatible(
                        baseUrl = settings.customOpenAiBaseUrl,
                        providerTag = "OpenRouter",
                        model = model,
                        apiKey = apiKey,
                        systemPrompt = systemPrompt,
                        history = historyIncludingLatestUserTurn,
                        useOnlineSuffix = settings.allowWebSearch && settings.customOpenAiBaseUrl.contains("openrouter.ai"),
                        onDelta = onDelta,
                        onComplete = onComplete,
                        onError = onError
                    )
                else ->
                    streamGemini(model, apiKey, systemPrompt, historyIncludingLatestUserTurn, settings.allowWebSearch, onDelta, onComplete, onError)
            }
        } catch (e: Exception) {
            onError(classifyException(e, model))
        }
    }

    private fun formatTurnContent(msg: ChatMessageEntity): String {
        return if (!msg.selectedSnippet.isNullOrBlank() && msg.role == "user") {
            "[Selected passage: \"${msg.selectedSnippet}\"]\n\n${msg.content}"
        } else {
            msg.content
        }
    }

    private fun coalesceAlternatingTurns(history: List<ChatMessageEntity>): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        for (msg in history) {
            val role = if (msg.role == "user") "user" else "assistant"
            val text = formatTurnContent(msg).trim()
            if (text.isEmpty()) continue
            if (out.isEmpty()) {
                if (role == "assistant") continue
                out.add(role to text)
            } else if (out.last().first == role) {
                val prev = out.removeAt(out.lastIndex)
                out.add(role to "${prev.second}\n\n$text")
            } else {
                out.add(role to text)
            }
        }
        return out
    }

    private fun streamGemini(
        model: String,
        apiKey: String,
        systemPrompt: String,
        history: List<ChatMessageEntity>,
        allowSearch: Boolean,
        onDelta: (String) -> Unit,
        onComplete: (String, List<GroundingSource>) -> Unit,
        onError: (ApiErrorPayload) -> Unit
    ) {
        val cleanModel = model.removePrefix("models/")
        val requestJson = buildJsonObject {
            putJsonObject("systemInstruction") {
                putJsonArray("parts") { addJsonObject { put("text", systemPrompt) } }
            }
            putJsonArray("contents") {
                history.forEach { msg ->
                    addJsonObject {
                        put("role", if (msg.role == "user") "user" else "model")
                        putJsonArray("parts") { addJsonObject { put("text", formatTurnContent(msg)) } }
                    }
                }
            }
            if (allowSearch) {
                putJsonArray("tools") {
                    addJsonObject { putJsonObject("googleSearch") {} }
                }
            }
        }

        val url = "https://generativelanguage.googleapis.com/v1beta/models/$cleanModel:streamGenerateContent?alt=sse"
        val req = Request.Builder()
            .url(url)
            .post(requestJson.toString().toRequestBody(jsonMediaType))
            .header("x-goog-api-key", apiKey)
            .header("Accept", "text/event-stream")
            .build()

        httpClient.newCall(req).execute().use { response ->
            if (!response.isSuccessful) {
                val errBody = response.body?.string().orEmpty()
                onError(classifyHttpError("Gemini", response.code, cleanModel, errBody, response.message))
                return
            }
            val stream = response.body?.byteStream() ?: run {
                onError(classifyHttpError("Gemini", 503, cleanModel, "Empty response stream", "Empty stream"))
                return
            }

            val fullText = StringBuilder()
            val collectedSources = linkedMapOf<String, GroundingSource>()

            BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val raw = line ?: continue
                    if (!raw.startsWith("data:")) continue
                    val payload = raw.removePrefix("data:").trim()
                    if (payload.isEmpty() || payload == "[DONE]") continue

                    val delta = extractTextFromGeminiJson(payload)
                    if (delta.isNotEmpty()) {
                        fullText.append(delta)
                        onDelta(delta)
                    }
                    extractGeminiGroundingSources(payload).forEach { src ->
                        collectedSources.putIfAbsent(src.url, src)
                    }
                }
            }

            val finalStr = fullText.toString().trim()
            if (finalStr.isEmpty()) {
                onError(
                    ApiErrorPayload(
                        code = 503,
                        status = "EMPTY_RESPONSE",
                        model = cleanModel,
                        fallbackModel = settings.fallbackModelForProvider(SecureSettingsManager.PROVIDER_GEMINI),
                        isRetryable = true,
                        message = "Empty response returned on $cleanModel — tap Try Again or use fallback model."
                    )
                )
            } else {
                onComplete(finalStr, collectedSources.values.take(5))
            }
        }
    }

    private fun streamAnthropic(
        model: String,
        apiKey: String,
        systemPrompt: String,
        history: List<ChatMessageEntity>,
        allowSearch: Boolean,
        onDelta: (String) -> Unit,
        onComplete: (String, List<GroundingSource>) -> Unit,
        onError: (ApiErrorPayload) -> Unit
    ) {
        val turns = coalesceAlternatingTurns(history)
        if (turns.isEmpty()) {
            onError(
                ApiErrorPayload(
                    code = 400,
                    status = "EMPTY_PROMPT",
                    model = model,
                    fallbackModel = settings.fallbackModelForProvider(SecureSettingsManager.PROVIDER_ANTHROPIC),
                    isRetryable = false,
                    message = "No user prompt to send."
                )
            )
            return
        }

        fun buildReq(includeSearchTool: Boolean): Request {
            val reqJson = buildJsonObject {
                put("model", model)
                put("max_tokens", 4096)
                put("stream", true)
                put("system", systemPrompt)
                putJsonArray("messages") {
                    turns.forEach { (role, content) ->
                        addJsonObject {
                            put("role", role)
                            put("content", content)
                        }
                    }
                }
                if (includeSearchTool) {
                    putJsonArray("tools") {
                        addJsonObject {
                            put("type", "web_search_20250305")
                            put("name", "web_search")
                            put("max_uses", 3)
                        }
                    }
                }
            }
            return Request.Builder()
                .url("https://api.anthropic.com/v1/messages")
                .post(reqJson.toString().toRequestBody(jsonMediaType))
                .header("x-api-key", apiKey)
                .header("anthropic-version", "2023-06-01")
                .header("Accept", "text/event-stream")
                .build()
        }

        var resp = httpClient.newCall(buildReq(allowSearch)).execute()
        if (!resp.isSuccessful && allowSearch && resp.code == 400) {
            resp.close()
            resp = httpClient.newCall(buildReq(includeSearchTool = false)).execute()
        }

        resp.use { response ->
            if (!response.isSuccessful) {
                val errBody = response.body?.string().orEmpty()
                onError(classifyHttpError("Claude", response.code, model, errBody, response.message))
                return
            }
            val stream = response.body?.byteStream() ?: run {
                onError(classifyHttpError("Claude", 503, model, "Empty stream", "Empty stream"))
                return
            }

            val fullText = StringBuilder()
            val collectedSources = linkedMapOf<String, GroundingSource>()

            BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val raw = line ?: continue
                    if (!raw.startsWith("data:")) continue
                    val payload = raw.removePrefix("data:").trim()
                    if (payload.isEmpty() || payload == "[DONE]") continue

                    runCatching {
                        val obj = json.parseToJsonElement(payload).jsonObject
                        when (obj["type"]?.jsonPrimitive?.contentOrNull) {
                            "content_block_delta" -> {
                                val deltaObj = obj["delta"]?.jsonObject
                                if (deltaObj?.get("type")?.jsonPrimitive?.contentOrNull == "text_delta") {
                                    val t = deltaObj["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                                    if (t.isNotEmpty()) {
                                        fullText.append(t)
                                        onDelta(t)
                                    }
                                }
                            }
                            "content_block_start" -> {
                                val cb = obj["content_block"]?.jsonObject
                                if (cb?.get("type")?.jsonPrimitive?.contentOrNull == "web_search_tool_result") {
                                    cb["content"]?.jsonArray?.forEach { item ->
                                        val io = item.jsonObject
                                        val url = io["url"]?.jsonPrimitive?.contentOrNull
                                        val title = io["title"]?.jsonPrimitive?.contentOrNull ?: url
                                        if (!url.isNullOrBlank()) {
                                            collectedSources.putIfAbsent(url, GroundingSource(title = title ?: url, url = url))
                                        }
                                    }
                                }
                            }
                            "error" -> {
                                val errObj = obj["error"]?.jsonObject
                                val errType = errObj?.get("type")?.jsonPrimitive?.contentOrNull.orEmpty()
                                val msg = errObj?.get("message")?.jsonPrimitive?.contentOrNull.orEmpty()
                                val codeGuess = if ("overload" in errType) 529 else if ("rate" in errType) 429 else 503
                                onError(classifyHttpError("Claude", codeGuess, model, msg, errType))
                                return
                            }
                        }
                    }
                }
            }

            val finalStr = fullText.toString().trim()
            if (finalStr.isEmpty()) {
                onError(classifyHttpError("Claude", 503, model, "Empty stream output", "Empty response"))
            } else {
                onComplete(finalStr, collectedSources.values.take(5))
            }
        }
    }

    private fun streamOpenAi(
        model: String,
        apiKey: String,
        systemPrompt: String,
        history: List<ChatMessageEntity>,
        allowSearch: Boolean,
        onDelta: (String) -> Unit,
        onComplete: (String, List<GroundingSource>) -> Unit,
        onError: (ApiErrorPayload) -> Unit
    ) {
        if (allowSearch) {
            val handledByResponses = tryStreamOpenAiResponsesWithSearch(
                model = model,
                apiKey = apiKey,
                systemPrompt = systemPrompt,
                history = history,
                onDelta = onDelta,
                onComplete = onComplete
            )
            if (handledByResponses) return
        }

        streamOpenAiCompatible(
            baseUrl = "https://api.openai.com/v1",
            providerTag = "OpenAI",
            model = model,
            apiKey = apiKey,
            systemPrompt = systemPrompt,
            history = history,
            useOnlineSuffix = false,
            onDelta = onDelta,
            onComplete = onComplete,
            onError = onError
        )
    }

    private fun tryStreamOpenAiResponsesWithSearch(
        model: String,
        apiKey: String,
        systemPrompt: String,
        history: List<ChatMessageEntity>,
        onDelta: (String) -> Unit,
        onComplete: (String, List<GroundingSource>) -> Unit
    ): Boolean {
        return try {
            val reqJson = buildJsonObject {
                put("model", model)
                put("stream", true)
                put("instructions", systemPrompt)
                putJsonArray("input") {
                    history.forEach { msg ->
                        addJsonObject {
                            put("role", if (msg.role == "user") "user" else "assistant")
                            put("content", formatTurnContent(msg))
                        }
                    }
                }
                putJsonArray("tools") {
                    addJsonObject { put("type", "web_search") }
                }
            }
            val req = Request.Builder()
                .url("https://api.openai.com/v1/responses")
                .post(reqJson.toString().toRequestBody(jsonMediaType))
                .header("Authorization", "Bearer $apiKey")
                .header("Accept", "text/event-stream")
                .build()

            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return false
                val stream = resp.body?.byteStream() ?: return false
                val fullText = StringBuilder()
                val sources = linkedMapOf<String, GroundingSource>()

                BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        val raw = line ?: continue
                        if (!raw.startsWith("data:")) continue
                        val payload = raw.removePrefix("data:").trim()
                        if (payload.isEmpty() || payload == "[DONE]") continue
                        runCatching {
                            val obj = json.parseToJsonElement(payload).jsonObject
                            when (obj["type"]?.jsonPrimitive?.contentOrNull) {
                                "response.output_text.delta" -> {
                                    val d = obj["delta"]?.jsonPrimitive?.contentOrNull.orEmpty()
                                    if (d.isNotEmpty()) {
                                        fullText.append(d)
                                        onDelta(d)
                                    }
                                }
                                "response.output_text.annotation.added" -> {
                                    val ann = obj["annotation"]?.jsonObject
                                    val url = ann?.get("url")?.jsonPrimitive?.contentOrNull
                                    val title = ann?.get("title")?.jsonPrimitive?.contentOrNull ?: url
                                    if (!url.isNullOrBlank()) {
                                        sources.putIfAbsent(url, GroundingSource(title = title ?: url, url = url))
                                    }
                                }
                            }
                        }
                    }
                }

                val finalStr = fullText.toString().trim()
                if (finalStr.isEmpty()) return false
                onComplete(finalStr, sources.values.take(5))
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun streamOpenAiCompatible(
        baseUrl: String,
        providerTag: String,
        model: String,
        apiKey: String,
        systemPrompt: String,
        history: List<ChatMessageEntity>,
        useOnlineSuffix: Boolean,
        onDelta: (String) -> Unit,
        onComplete: (String, List<GroundingSource>) -> Unit,
        onError: (ApiErrorPayload) -> Unit
    ) {
        fun buildReq(targetModel: String): Request {
            val reqJson = buildJsonObject {
                put("model", targetModel)
                put("stream", true)
                putJsonArray("messages") {
                    addJsonObject {
                        put("role", "system")
                        put("content", systemPrompt)
                    }
                    history.forEach { msg ->
                        addJsonObject {
                            put("role", if (msg.role == "user") "user" else "assistant")
                            put("content", formatTurnContent(msg))
                        }
                    }
                }
            }
            val cleanBase = baseUrl.trimEnd('/')
            val builder = Request.Builder()
                .url("$cleanBase/chat/completions")
                .post(reqJson.toString().toRequestBody(jsonMediaType))
                .header("Authorization", "Bearer $apiKey")
                .header("Accept", "text/event-stream")
            if (cleanBase.contains("openrouter.ai")) {
                builder.header("HTTP-Referer", "https://alvor.app")
                builder.header("X-Title", "Alvor")
            }
            return builder.build()
        }

        val initialModel = if (useOnlineSuffix && !model.endsWith(":online")) "$model:online" else model
        var resp = httpClient.newCall(buildReq(initialModel)).execute()
        if (!resp.isSuccessful && initialModel != model) {
            resp.close()
            resp = httpClient.newCall(buildReq(model)).execute()
        }

        resp.use { response ->
            if (!response.isSuccessful) {
                val errBody = response.body?.string().orEmpty()
                onError(classifyHttpError(providerTag, response.code, model, errBody, response.message))
                return
            }
            val stream = response.body?.byteStream() ?: run {
                onError(classifyHttpError(providerTag, 503, model, "Empty stream", "Empty stream"))
                return
            }

            val fullText = StringBuilder()
            val sources = linkedMapOf<String, GroundingSource>()

            BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val raw = line ?: continue
                    if (!raw.startsWith("data:")) continue
                    val payload = raw.removePrefix("data:").trim()
                    if (payload.isEmpty() || payload == "[DONE]") continue

                    runCatching {
                        val obj = json.parseToJsonElement(payload).jsonObject
                        val choice0 = obj["choices"]?.jsonArray?.firstOrNull()?.jsonObject
                        val deltaContent = choice0?.get("delta")?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull
                        if (!deltaContent.isNullOrEmpty()) {
                            fullText.append(deltaContent)
                            onDelta(deltaContent)
                        }
                        obj["citations"]?.jsonArray?.forEach { c ->
                            val u = c.jsonPrimitive.contentOrNull
                            if (!u.isNullOrBlank()) sources.putIfAbsent(u, GroundingSource(title = u, url = u))
                        }
                    }
                }
            }

            val finalStr = fullText.toString().trim()
            if (finalStr.isEmpty()) {
                onError(classifyHttpError(providerTag, 503, model, "Empty stream output", "Empty response"))
            } else {
                onComplete(finalStr, sources.values.take(5))
            }
        }
    }

    // =========================================================================
    // 2. UNIFIED TEXT & STRUCTURED JSON GENERATION ACROSS PROVIDERS
    // =========================================================================

    fun generateStructuredJson(
        systemPrompt: String,
        userPrompt: String,
        geminiResponseSchema: JsonObject,
        jsonContractDescription: String,
        modelOverride: String? = null
    ): JsonObject {
        val provider = settings.aiProvider
        val apiKey = settings.getApiKeyForProvider(provider)
        val providerLabel = settings.providerDisplayName(provider)
        val model = modelOverride?.trim()?.takeIf { it.isNotBlank() } ?: settings.getModelForProvider(provider)

        if (apiKey.isBlank()) {
            throw AiProviderException(
                ApiErrorPayload(
                    code = 401,
                    status = "MISSING_API_KEY",
                    model = model,
                    fallbackModel = settings.fallbackModelForProvider(provider),
                    isRetryable = false,
                    message = "Please add your $providerLabel API key in ⚙ Settings first."
                )
            )
        }

        val rawText = try {
            when (provider) {
                SecureSettingsManager.PROVIDER_ANTHROPIC -> {
                    val combinedSys = "$systemPrompt\n\nCRITICAL OUTPUT CONTRACT:\nReturn ONLY a single raw, valid JSON object matching this exact structure (no markdown code fences, no preamble, no trailing commentary):\n$jsonContractDescription"
                    callAnthropicText(model, apiKey, combinedSys, userPrompt, includeSearch = false)
                }
                SecureSettingsManager.PROVIDER_OPENAI -> {
                    val combinedSys = "$systemPrompt\n\nReturn strictly valid JSON matching this exact structure:\n$jsonContractDescription"
                    callOpenAiCompatibleText(
                        baseUrl = "https://api.openai.com/v1",
                        providerTag = "OpenAI",
                        model = model,
                        apiKey = apiKey,
                        systemPrompt = combinedSys,
                        userPrompt = userPrompt,
                        jsonObjectMode = true
                    )
                }
                SecureSettingsManager.PROVIDER_OPENROUTER -> {
                    val combinedSys = "$systemPrompt\n\nReturn ONLY a single valid JSON object matching this exact structure (no markdown code fences):\n$jsonContractDescription"
                    callOpenAiCompatibleText(
                        baseUrl = settings.customOpenAiBaseUrl,
                        providerTag = "OpenRouter",
                        model = model,
                        apiKey = apiKey,
                        systemPrompt = combinedSys,
                        userPrompt = userPrompt,
                        jsonObjectMode = true
                    )
                }
                else -> {
                    val body = buildJsonObject {
                        putJsonObject("systemInstruction") {
                            putJsonArray("parts") { addJsonObject { put("text", systemPrompt) } }
                        }
                        putJsonArray("contents") {
                            addJsonObject {
                                put("role", "user")
                                putJsonArray("parts") { addJsonObject { put("text", userPrompt) } }
                            }
                        }
                        putJsonObject("generationConfig") {
                            put("responseMimeType", "application/json")
                            put("responseSchema", geminiResponseSchema)
                        }
                    }
                    callGeminiGenerateContent(model, apiKey, body)
                }
            }
        } catch (e: AiProviderException) {
            throw e
        } catch (e: Exception) {
            throw AiProviderException(classifyException(e, model))
        }

        return parseJsonObjectResilient(rawText)
    }

    private fun parseJsonObjectResilient(raw: String): JsonObject {
        val trimmed = raw.trim()
            .removePrefix("```json")
            .removePrefix("```JSON")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()

        runCatching {
            return json.parseToJsonElement(trimmed).jsonObject
        }

        val firstBrace = trimmed.indexOf('{')
        val lastBrace = trimmed.lastIndexOf('}')
        if (firstBrace >= 0 && lastBrace > firstBrace) {
            val sub = trimmed.substring(firstBrace, lastBrace + 1)
            return json.parseToJsonElement(sub).jsonObject
        }
        throw IllegalStateException("Model response did not contain a valid JSON object.")
    }

    private fun callAnthropicText(
        model: String,
        apiKey: String,
        systemPrompt: String,
        userPrompt: String,
        includeSearch: Boolean
    ): String {
        fun buildReq(withSearch: Boolean): Request {
            val reqJson = buildJsonObject {
                put("model", model)
                put("max_tokens", 8192)
                if (systemPrompt.isNotBlank()) put("system", systemPrompt)
                putJsonArray("messages") {
                    addJsonObject {
                        put("role", "user")
                        put("content", userPrompt)
                    }
                }
                if (withSearch) {
                    putJsonArray("tools") {
                        addJsonObject {
                            put("type", "web_search_20250305")
                            put("name", "web_search")
                            put("max_uses", 4)
                        }
                    }
                }
            }
            return Request.Builder()
                .url("https://api.anthropic.com/v1/messages")
                .post(reqJson.toString().toRequestBody(jsonMediaType))
                .header("x-api-key", apiKey)
                .header("anthropic-version", "2023-06-01")
                .build()
        }

        var resp = httpClient.newCall(buildReq(includeSearch)).execute()
        if (!resp.isSuccessful && includeSearch && resp.code == 400) {
            resp.close()
            resp = httpClient.newCall(buildReq(false)).execute()
        }

        resp.use { response ->
            val raw = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw AiProviderException(classifyHttpError("Claude", response.code, model, raw, response.message))
            }
            val root = json.parseToJsonElement(raw).jsonObject
            val contentBlocks = root["content"]?.jsonArray.orEmpty()
            val text = buildString {
                for (b in contentBlocks) {
                    val bo = b.jsonObject
                    if (bo["type"]?.jsonPrimitive?.contentOrNull == "text") {
                        append(bo["text"]?.jsonPrimitive?.contentOrNull.orEmpty())
                    }
                }
            }.trim()
            if (text.isEmpty()) {
                throw AiProviderException(classifyHttpError("Claude", 503, model, "Empty text blocks", "Empty response"))
            }
            return text
        }
    }

    private fun callOpenAiCompatibleText(
        baseUrl: String,
        providerTag: String,
        model: String,
        apiKey: String,
        systemPrompt: String,
        userPrompt: String,
        jsonObjectMode: Boolean
    ): String {
        fun buildReq(useJsonFormat: Boolean): Request {
            val reqJson = buildJsonObject {
                put("model", model)
                if (useJsonFormat) {
                    putJsonObject("response_format") { put("type", "json_object") }
                }
                putJsonArray("messages") {
                    if (systemPrompt.isNotBlank()) {
                        addJsonObject {
                            put("role", "system")
                            put("content", systemPrompt)
                        }
                    }
                    addJsonObject {
                        put("role", "user")
                        put("content", userPrompt)
                    }
                }
            }
            val cleanBase = baseUrl.trimEnd('/')
            val builder = Request.Builder()
                .url("$cleanBase/chat/completions")
                .post(reqJson.toString().toRequestBody(jsonMediaType))
                .header("Authorization", "Bearer $apiKey")
            if (cleanBase.contains("openrouter.ai")) {
                builder.header("HTTP-Referer", "https://alvor.app")
                builder.header("X-Title", "Alvor")
            }
            return builder.build()
        }

        var resp = httpClient.newCall(buildReq(jsonObjectMode)).execute()
        if (!resp.isSuccessful && jsonObjectMode && resp.code == 400) {
            resp.close()
            resp = httpClient.newCall(buildReq(useJsonFormat = false)).execute()
        }

        resp.use { response ->
            val raw = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw AiProviderException(classifyHttpError(providerTag, response.code, model, raw, response.message))
            }
            val root = json.parseToJsonElement(raw).jsonObject
            val msgObj = root["choices"]?.jsonArray?.firstOrNull()?.jsonObject?.get("message")?.jsonObject
            val text = msgObj?.get("content")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (text.isEmpty()) {
                throw AiProviderException(classifyHttpError(providerTag, 503, model, "Empty message content", "Empty response"))
            }
            return text
        }
    }

    // =========================================================================
    // 3. MULTIMODAL BOOKSHELF SPINE SCANNER (GEMINI / CLAUDE / OPENAI / OPENROUTER)
    // =========================================================================

    fun extractBooksFromShelfImage(base64Image: String, mimeType: String): String {
        val provider = settings.aiProvider
        val apiKey = settings.getApiKeyForProvider(provider)
        val providerLabel = settings.providerDisplayName(provider)
        if (apiKey.isBlank()) {
            throw IllegalStateException("Please add your $providerLabel API key in ⚙ Settings first so Alvor can read the bookshelf photo.")
        }

        val cleanBase64 = base64Image.substringAfter("base64,", base64Image).trim()
        val safeMime = mimeType.ifBlank { "image/jpeg" }
        val model = settings.getModelForProvider(provider)
        val visionInstruction =
            "Read the visible book spines and covers in this bookshelf photo. " +
                "Return ONLY a clean newline-separated list formatted as 'Title — Author' (one book per line, no numbering, no commentary). " +
                "Skip unreadable spines rather than guessing wildly."

        val raw = when (provider) {
            SecureSettingsManager.PROVIDER_ANTHROPIC -> {
                val reqJson = buildJsonObject {
                    put("model", model)
                    put("max_tokens", 2048)
                    putJsonArray("messages") {
                        addJsonObject {
                            put("role", "user")
                            putJsonArray("content") {
                                addJsonObject {
                                    put("type", "image")
                                    putJsonObject("source") {
                                        put("type", "base64")
                                        put("media_type", safeMime)
                                        put("data", cleanBase64)
                                    }
                                }
                                addJsonObject {
                                    put("type", "text")
                                    put("text", visionInstruction)
                                }
                            }
                        }
                    }
                }
                val req = Request.Builder()
                    .url("https://api.anthropic.com/v1/messages")
                    .post(reqJson.toString().toRequestBody(jsonMediaType))
                    .header("x-api-key", apiKey)
                    .header("anthropic-version", "2023-06-01")
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    val bodyStr = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        throw IllegalStateException(sanitizeError("Claude vision HTTP ${resp.code}: ${bodyStr.take(240)}"))
                    }
                    val blocks = json.parseToJsonElement(bodyStr).jsonObject["content"]?.jsonArray.orEmpty()
                    blocks.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull }.joinToString("\n")
                }
            }
            SecureSettingsManager.PROVIDER_OPENAI, SecureSettingsManager.PROVIDER_OPENROUTER -> {
                val baseUrl = if (provider == SecureSettingsManager.PROVIDER_OPENAI) "https://api.openai.com/v1" else settings.customOpenAiBaseUrl
                val reqJson = buildJsonObject {
                    put("model", model)
                    putJsonArray("messages") {
                        addJsonObject {
                            put("role", "user")
                            putJsonArray("content") {
                                addJsonObject {
                                    put("type", "image_url")
                                    putJsonObject("image_url") {
                                        put("url", "data:$safeMime;base64,$cleanBase64")
                                    }
                                }
                                addJsonObject {
                                    put("type", "text")
                                    put("text", visionInstruction)
                                }
                            }
                        }
                    }
                }
                val builder = Request.Builder()
                    .url("${baseUrl.trimEnd('/')}/chat/completions")
                    .post(reqJson.toString().toRequestBody(jsonMediaType))
                    .header("Authorization", "Bearer $apiKey")
                if (baseUrl.contains("openrouter.ai")) {
                    builder.header("HTTP-Referer", "https://alvor.app")
                    builder.header("X-Title", "Alvor")
                }
                httpClient.newCall(builder.build()).execute().use { resp ->
                    val bodyStr = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        throw IllegalStateException(sanitizeError("$providerLabel vision HTTP ${resp.code}: ${bodyStr.take(240)}"))
                    }
                    json.parseToJsonElement(bodyStr).jsonObject["choices"]?.jsonArray?.firstOrNull()
                        ?.jsonObject?.get("message")?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull.orEmpty()
                }
            }
            else -> {
                val body = buildJsonObject {
                    putJsonArray("contents") {
                        addJsonObject {
                            put("role", "user")
                            putJsonArray("parts") {
                                addJsonObject {
                                    putJsonObject("inlineData") {
                                        put("mimeType", safeMime)
                                        put("data", cleanBase64)
                                    }
                                }
                                addJsonObject { put("text", visionInstruction) }
                            }
                        }
                    }
                }
                callGeminiGenerateContent(model, apiKey, body)
            }
        }

        return raw.lines()
            .map { it.trim().removePrefix("- ").removePrefix("* ").trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString("\n")
    }

    // =========================================================================
    // 4. AI MORNING ARTWORK GENERATION (GEMINI NANO BANANA / OPENAI IMAGE)
    // =========================================================================

    fun generateArtworkBytes(visualPrompt: String): ByteArray {
        val fullPrompt = "$visualPrompt. High-resolution composition optimized for crisp monochrome / tonal paper viewing, clean contrast, zero text watermarks."
        val activeProvider = settings.aiProvider

        if (activeProvider == SecureSettingsManager.PROVIDER_OPENAI && settings.hasApiKey(SecureSettingsManager.PROVIDER_OPENAI)) {
            return generateOpenAiArtworkBytes(settings.getApiKeyForProvider(SecureSettingsManager.PROVIDER_OPENAI), fullPrompt)
        }
        if (settings.hasApiKey(SecureSettingsManager.PROVIDER_GEMINI)) {
            return generateGeminiArtworkBytes(settings.getApiKeyForProvider(SecureSettingsManager.PROVIDER_GEMINI), fullPrompt)
        }
        if (settings.hasApiKey(SecureSettingsManager.PROVIDER_OPENAI)) {
            return generateOpenAiArtworkBytes(settings.getApiKeyForProvider(SecureSettingsManager.PROVIDER_OPENAI), fullPrompt)
        }
        throw IllegalStateException("AI image generation requires a Gemini or OpenAI key; falling back to real museum scans.")
    }

    private fun generateGeminiArtworkBytes(apiKey: String, fullPrompt: String): ByteArray {
        val interactionsBody = buildJsonObject {
            put("model", SecureSettingsManager.IMAGE_MODEL_NANO_BANANA)
            putJsonArray("input") {
                addJsonObject {
                    put("type", "text")
                    put("text", fullPrompt)
                }
            }
        }

        val interactionsReq = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/interactions")
            .header("x-goog-api-key", apiKey)
            .header("Api-Revision", "2026-05-20")
            .post(interactionsBody.toString().toRequestBody(jsonMediaType))
            .build()

        runCatching {
            httpClient.newCall(interactionsReq).execute().use { resp ->
                if (resp.isSuccessful) {
                    val raw = resp.body?.string().orEmpty()
                    val root = json.parseToJsonElement(raw).jsonObject
                    val steps = root["steps"]?.jsonArray.orEmpty()
                    for (step in steps.reversed()) {
                        val contentArr = step.jsonObject["content"]?.jsonArray.orEmpty()
                        for (item in contentArr.reversed()) {
                            val obj = item.jsonObject
                            if (obj["type"]?.jsonPrimitive?.contentOrNull == "image") {
                                val b64 = obj["data"]?.jsonPrimitive?.contentOrNull
                                if (!b64.isNullOrBlank()) {
                                    return Base64.decode(b64, Base64.DEFAULT)
                                }
                            }
                        }
                    }
                    val outImgB64 = root["output_image"]?.jsonObject?.get("data")?.jsonPrimitive?.contentOrNull
                    if (!outImgB64.isNullOrBlank()) {
                        return Base64.decode(outImgB64, Base64.DEFAULT)
                    }
                }
            }
        }

        val genBody = buildJsonObject {
            putJsonArray("contents") {
                addJsonObject {
                    put("role", "user")
                    putJsonArray("parts") { addJsonObject { put("text", fullPrompt) } }
                }
            }
        }
        val genReq = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models/${SecureSettingsManager.IMAGE_MODEL_NANO_BANANA}:generateContent")
            .header("x-goog-api-key", apiKey)
            .post(genBody.toString().toRequestBody(jsonMediaType))
            .build()

        httpClient.newCall(genReq).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException(sanitizeError("Gemini image HTTP ${resp.code}: ${raw.take(200)}"))
            }
            val root = json.parseToJsonElement(raw).jsonObject
            val parts = root["candidates"]?.jsonArray?.firstOrNull()
                ?.jsonObject?.get("content")?.jsonObject?.get("parts")?.jsonArray.orEmpty()
            for (p in parts) {
                val inline = p.jsonObject["inlineData"]?.jsonObject ?: p.jsonObject["inline_data"]?.jsonObject
                val b64 = inline?.get("data")?.jsonPrimitive?.contentOrNull
                if (!b64.isNullOrBlank()) {
                    return Base64.decode(b64, Base64.DEFAULT)
                }
            }
            throw IllegalStateException("No image payload returned by ${SecureSettingsManager.IMAGE_MODEL_NANO_BANANA}")
        }
    }

    private fun generateOpenAiArtworkBytes(apiKey: String, fullPrompt: String): ByteArray {
        val candidateModels = listOf(SecureSettingsManager.IMAGE_MODEL_OPENAI_FLARE, "gpt-image-1")
        for (imgModel in candidateModels) {
            runCatching {
                val body = buildJsonObject {
                    put("model", imgModel)
                    put("prompt", fullPrompt)
                    put("size", "1536x1024")
                }
                val req = Request.Builder()
                    .url("https://api.openai.com/v1/images/generations")
                    .header("Authorization", "Bearer $apiKey")
                    .post(body.toString().toRequestBody(jsonMediaType))
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val raw = resp.body?.string().orEmpty()
                        val data0 = json.parseToJsonElement(raw).jsonObject["data"]?.jsonArray?.firstOrNull()?.jsonObject
                        val b64 = data0?.get("b64_json")?.jsonPrimitive?.contentOrNull
                        if (!b64.isNullOrBlank()) {
                            return Base64.decode(b64, Base64.DEFAULT)
                        }
                        val imgUrl = data0?.get("url")?.jsonPrimitive?.contentOrNull
                        if (!imgUrl.isNullOrBlank()) {
                            httpClient.newCall(Request.Builder().url(imgUrl).build()).execute().use { dl ->
                                if (dl.isSuccessful) {
                                    dl.body?.bytes()?.takeIf { it.size > 1024 }?.let { return it }
                                }
                            }
                        }
                    }
                }
            }
        }
        throw IllegalStateException("OpenAI image generation unavailable for current account tier.")
    }

    // =========================================================================
    // 5. EDITORIAL CHARTER EVOLUTION & CONCISE THREAD DISTILLATION
    // =========================================================================

    fun evolveCharterFromFeedback(
        currentCharter: EditorialCharter,
        feedbackText: String
    ): Pair<EditorialCharter, String> {
        val cleanFeedback = feedbackText.trim()

        if (!settings.hasApiKey()) {
            val lower = cleanFeedback.lowercase()
            val newMode = when {
                ("quote" in lower || "epigraph" in lower) && ("date" in lower || "header" in lower || "under" in lower || "subhead" in lower) -> "quote"
                ("remove" in lower || "hide" in lower || "no " in lower || "useless" in lower) && ("header" in lower || "subhead" in lower || "tagline" in lower) && "quote" !in lower -> "hidden"
                else -> currentCharter.mastheadSubheadMode
            }
            val updatedRules = (currentCharter.structuralRules + cleanFeedback).distinct().takeLast(15)
            val nextCharter = currentCharter.copy(
                mastheadSubheadMode = newMode,
                structuralRules = updatedRules,
                updatedAt = Instant.now().toString()
            )
            return nextCharter to "Saved to your Editorial Charter for future editions (masthead mode: $newMode)."
        }

        return try {
            val prompt = buildString {
                appendLine("Update the user's persistent Morning Folio Editorial Charter based on their new feedback note.")
                appendLine("\nCURRENT EDITORIAL CHARTER (JSON):")
                appendLine(json.encodeToString(EditorialCharter.serializer(), currentCharter))
                appendLine("\nNEW USER FEEDBACK NOTE:")
                appendLine(cleanFeedback)
                appendLine(
                    """
                    Instructions:
                    1. mastheadSubheadMode: must be one of "summary", "quote", or "hidden".
                    2. sectionOrder: ordered list of section categories from ["plate", "reading", "bookshelf", "practice", "custom"] reflecting any ordering or removal requests.
                    3. structuralRules: concise, deduplicated list of formatting/layout/tone directives to obey in every future edition (max 12 rules).
                    4. selectionRules: concise, deduplicated list of content/topic preferences (max 12 rules).
                    5. appliedSummary: 1 calm sentence confirming to the user how future editions will reflect this feedback.
                    """.trimIndent()
                )
            }

            val geminiSchema = buildJsonObject {
                put("type", "OBJECT")
                putJsonObject("properties") {
                    putJsonObject("mastheadSubheadMode") { put("type", "STRING") }
                    putJsonObject("sectionOrder") {
                        put("type", "ARRAY")
                        putJsonObject("items") { put("type", "STRING") }
                    }
                    putJsonObject("structuralRules") {
                        put("type", "ARRAY")
                        putJsonObject("items") { put("type", "STRING") }
                    }
                    putJsonObject("selectionRules") {
                        put("type", "ARRAY")
                        putJsonObject("items") { put("type", "STRING") }
                    }
                    putJsonObject("appliedSummary") { put("type", "STRING") }
                }
                putJsonArray("required") {
                    listOf("mastheadSubheadMode", "sectionOrder", "structuralRules", "selectionRules", "appliedSummary")
                        .forEach { add(JsonPrimitive(it)) }
                }
            }

            val contractDesc = """
                {
                  "mastheadSubheadMode": "summary | quote | hidden",
                  "sectionOrder": ["plate", "reading", "bookshelf", "practice"],
                  "structuralRules": ["string"],
                  "selectionRules": ["string"],
                  "appliedSummary": "string"
                }
            """.trimIndent()

            val parsed = generateStructuredJson(
                systemPrompt = "You manage the editorial configuration of Alvor.",
                userPrompt = prompt,
                geminiResponseSchema = geminiSchema,
                jsonContractDescription = contractDesc
            )

            val mode = parsed["mastheadSubheadMode"]?.jsonPrimitive?.contentOrNull
                ?.takeIf { it in setOf("summary", "quote", "hidden") }
                ?: currentCharter.mastheadSubheadMode
            val order = parsed["sectionOrder"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }
                ?.takeIf { it.isNotEmpty() }
                ?: currentCharter.sectionOrder
            val structRules = parsed["structuralRules"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }
                ?: (currentCharter.structuralRules + cleanFeedback).distinct()
            val selectRules = parsed["selectionRules"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }
                ?: currentCharter.selectionRules
            val summary = parsed["appliedSummary"]?.jsonPrimitive?.contentOrNull
                ?: "Editorial Charter updated for tomorrow's edition."

            EditorialCharter(
                mastheadSubheadMode = mode,
                sectionOrder = order,
                structuralRules = structRules,
                selectionRules = selectRules,
                updatedAt = Instant.now().toString()
            ) to summary
        } catch (_: Exception) {
            val updatedRules = (currentCharter.structuralRules + cleanFeedback).distinct().takeLast(15)
            currentCharter.copy(structuralRules = updatedRules, updatedAt = Instant.now().toString()) to
                "Saved note to Editorial Charter for future editions."
        }
    }

    /**
     * Distills a region chat thread into a compact, single-entry Beyond-the-Page synthesis.
     * - Deterministic `ledgerId = "btp-$dateKey-$regionId"` prevents duplicate entries on repeated distillation.
     * - Produces a brief 2-3 sentence summary of what was explored and concluded (NOT the raw back-and-forth).
     */
    fun distillThreadToLedgerEntry(
        dateKey: String,
        regionId: String,
        sectionTitle: String,
        defaultBadge: String,
        marginNote: String,
        messages: List<ChatMessageEntity>
    ): LedgerEntry {
        val ledgerMsgs = messages.map {
            LedgerMessage(
                role = if (it.role == "user") "user" else "assistant",
                content = it.content,
                selectedSnippet = it.selectedSnippet,
                timestamp = it.timestamp
            )
        }
        val firstQuote = messages.firstOrNull { !it.selectedSnippet.isNullOrBlank() }?.selectedSnippet
        var badge = defaultBadge
        var thesis = sectionTitle.take(110).ifBlank { "Distilled Note" }

        // Concise 2-sentence fallback extraction if offline
        val rawLastReply = (messages.lastOrNull { it.role != "user" }?.content ?: messages.lastOrNull()?.content.orEmpty())
            .replace(Regex("\\s+"), " ")
            .trim()
        val firstTwoSentences = Regex("[^.!?]+[.!?]+").findAll(rawLastReply)
            .take(2)
            .joinToString(" ") { it.value.trim() }
            .ifBlank { rawLastReply }
        var insight = firstTwoSentences.take(240).let { if (it.length == 240) "$it…" else it }

        if (settings.hasApiKey() && messages.isNotEmpty()) {
            runCatching {
                val transcript = messages.joinToString("\n\n") { "${it.role.uppercase()}: ${it.content}" }
                val prompt = buildString {
                    appendLine("Synthesize this side-conversation on '$sectionTitle' into a compact evening ledger note.")
                    if (marginNote.isNotBlank()) appendLine("User's margin note: $marginNote")
                    appendLine("\nConversation:\n$transcript")
                    appendLine(
                        """

                        Requirements:
                        1. originBadge: 2-3 word topic tag.
                        2. coreThesis: crisp 1-line headline capturing the main takeaway (max 105 characters).
                        3. distilledInsight: a concise 2-3 sentence summary (max 65 words) synthesizing what was asked and the key conclusion. Do NOT reproduce the back-and-forth dialogue or speaker labels.
                        """.trimIndent()
                    )
                }
                val schema = buildJsonObject {
                    put("type", "OBJECT")
                    putJsonObject("properties") {
                        putJsonObject("originBadge") { put("type", "STRING") }
                        putJsonObject("coreThesis") { put("type", "STRING") }
                        putJsonObject("distilledInsight") { put("type", "STRING") }
                    }
                    putJsonArray("required") {
                        add(JsonPrimitive("originBadge"))
                        add(JsonPrimitive("coreThesis"))
                        add(JsonPrimitive("distilledInsight"))
                    }
                }
                val contractDesc = """{"originBadge": "string", "coreThesis": "string (<=105 chars)", "distilledInsight": "2-3 concise sentences (<=65 words)"}"""
                val obj = generateStructuredJson(
                    systemPrompt = "Distill discussions into compact, self-contained summaries with zero conversational filler.",
                    userPrompt = prompt,
                    geminiResponseSchema = schema,
                    jsonContractDescription = contractDesc
                )
                obj["originBadge"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { badge = it.take(36) }
                obj["coreThesis"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { thesis = it.take(120) }
                obj["distilledInsight"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { insight = it.trim() }
            }
        }

        return LedgerEntry(
            ledgerId = "btp-$dateKey-$regionId",
            regionId = regionId,
            originBadge = badge,
            selectedQuote = firstQuote,
            coreThesis = thesis,
            distilledInsight = insight,
            turnCount = ledgerMsgs.size,
            linkedMarginNote = marginNote.ifBlank { null },
            createdAt = Instant.now().toString(),
            messages = ledgerMsgs
        )
    }

    // =========================================================================
    // 6. OPTIONAL GROUNDED LIVE-WEB RESEARCH BRIEF (MULTI-PROVIDER)
    // =========================================================================

    fun gatherLiveWebContext(topicsPrompt: String, formats: List<String>): String {
        if (!settings.allowWebSearch || !settings.hasApiKey()) return ""
        val provider = settings.aiProvider
        val apiKey = settings.getApiKeyForProvider(provider)
        val model = settings.getModelForProvider(provider)

        return runCatching {
            val prompt = "Find 3 notable, concrete recent developments, newly published books, or substantive articles matching: " +
                "'$topicsPrompt' (formats requested: ${formats.joinToString(", ")}). " +
                "Provide exact titles, authors/sources, dates, and factual summaries."

            when (provider) {
                SecureSettingsManager.PROVIDER_ANTHROPIC ->
                    callAnthropicText(model, apiKey, "", prompt, includeSearch = true)
                SecureSettingsManager.PROVIDER_OPENAI -> {
                    val reqJson = buildJsonObject {
                        put("model", model)
                        put("input", prompt)
                        putJsonArray("tools") { addJsonObject { put("type", "web_search") } }
                    }
                    val req = Request.Builder()
                        .url("https://api.openai.com/v1/responses")
                        .post(reqJson.toString().toRequestBody(jsonMediaType))
                        .header("Authorization", "Bearer $apiKey")
                        .build()
                    httpClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@use ""
                        val root = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
                        root["output_text"]?.jsonPrimitive?.contentOrNull ?: buildString {
                            root["output"]?.jsonArray?.forEach { item ->
                                item.jsonObject["content"]?.jsonArray?.forEach { c ->
                                    val t = c.jsonObject["text"]?.jsonPrimitive?.contentOrNull
                                    if (!t.isNullOrBlank()) appendLine(t)
                                }
                            }
                        }.trim()
                    }
                }
                SecureSettingsManager.PROVIDER_OPENROUTER -> {
                    val searchModel = if (settings.customOpenAiBaseUrl.contains("openrouter.ai") && !model.endsWith(":online")) "$model:online" else model
                    callOpenAiCompatibleText(settings.customOpenAiBaseUrl, "OpenRouter", searchModel, apiKey, "", prompt, jsonObjectMode = false)
                }
                else -> {
                    val body = buildJsonObject {
                        putJsonArray("contents") {
                            addJsonObject {
                                put("role", "user")
                                putJsonArray("parts") { addJsonObject { put("text", prompt) } }
                            }
                        }
                        putJsonArray("tools") {
                            addJsonObject { putJsonObject("googleSearch") {} }
                        }
                    }
                    callGeminiGenerateContent(model, apiKey, body)
                }
            }
        }.getOrDefault("")
    }

    private fun callGeminiGenerateContent(model: String, apiKey: String, requestBody: JsonObject): String {
        val cleanModel = model.removePrefix("models/")
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$cleanModel:generateContent"
        val req = Request.Builder()
            .url(url)
            .header("x-goog-api-key", apiKey)
            .post(requestBody.toString().toRequestBody(jsonMediaType))
            .build()

        httpClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw AiProviderException(classifyHttpError("Gemini", resp.code, cleanModel, raw, resp.message))
            }
            val text = extractTextFromGeminiJson(raw)
            if (text.isBlank()) {
                throw AiProviderException(classifyHttpError("Gemini", 503, cleanModel, "Empty candidate", "Empty candidate"))
            }
            return text
        }
    }

    private fun extractTextFromGeminiJson(rawJson: String): String {
        return try {
            val root = json.parseToJsonElement(rawJson).jsonObject
            val candidates = root["candidates"]?.jsonArray ?: return ""
            if (candidates.isEmpty()) return ""
            val parts = candidates[0].jsonObject["content"]?.jsonObject?.get("parts")?.jsonArray ?: return ""
            buildString {
                for (p in parts) {
                    val obj = p.jsonObject
                    if (obj["thought"]?.jsonPrimitive?.booleanOrNull == true) continue
                    val t = obj["text"]?.jsonPrimitive?.contentOrNull
                    if (!t.isNullOrEmpty()) append(t)
                }
            }
        } catch (_: Exception) {
            ""
        }
    }

    private fun extractGeminiGroundingSources(rawJson: String): List<GroundingSource> {
        return try {
            val root = json.parseToJsonElement(rawJson).jsonObject
            val cand = root["candidates"]?.jsonArray?.firstOrNull()?.jsonObject ?: return emptyList()
            val chunks = cand["groundingMetadata"]?.jsonObject?.get("groundingChunks")?.jsonArray ?: return emptyList()
            chunks.mapNotNull { ch ->
                val web = ch.jsonObject["web"]?.jsonObject ?: return@mapNotNull null
                val uri = web["uri"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val title = web["title"]?.jsonPrimitive?.contentOrNull ?: uri
                GroundingSource(title = title, url = uri)
            }
        } catch (_: Exception) {
            emptyList()
        }
    }
}

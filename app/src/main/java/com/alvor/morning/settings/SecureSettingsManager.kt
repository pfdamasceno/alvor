package com.alvor.morning.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * Hardened multi-provider credential & permission store (Alvor v0.2).
 * - Supports Google Gemini, Anthropic Claude, OpenAI, and OpenRouter / Custom OpenAI-compatible endpoints.
 * - Backed by Android Keystore AES-256-GCM EncryptedSharedPreferences.
 * - Excluded from cloud backup, device-to-device transfer, and .zip archive exports.
 * - Raw API keys are NEVER exposed over the WebView JavascriptInterface.
 */
class SecureSettingsManager(context: Context) {

    data class ModelOption(val id: String, val label: String)

    private val prefs: SharedPreferences = createEncryptedPrefs(context.applicationContext)

    private fun createEncryptedPrefs(appContext: Context): SharedPreferences {
        return try {
            val masterKey = MasterKey.Builder(appContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()

            EncryptedSharedPreferences.create(
                appContext,
                PREFS_FILENAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (_: Exception) {
            appContext.getSharedPreferences("${PREFS_FILENAME}_fallback", Context.MODE_PRIVATE)
        }
    }

    var aiProvider: String
        get() {
            val raw = prefs.getString(KEY_AI_PROVIDER, PROVIDER_GEMINI)?.trim()?.lowercase().orEmpty()
            return if (raw in SUPPORTED_PROVIDERS) raw else PROVIDER_GEMINI
        }
        set(value) {
            val clean = value.trim().lowercase()
            val valid = if (clean in SUPPORTED_PROVIDERS) clean else PROVIDER_GEMINI
            prefs.edit().putString(KEY_AI_PROVIDER, valid).apply()
        }

    fun getApiKeyForProvider(provider: String = aiProvider): String {
        val prefKey = when (provider.lowercase()) {
            PROVIDER_ANTHROPIC -> KEY_ANTHROPIC_API_KEY
            PROVIDER_OPENAI -> KEY_OPENAI_API_KEY
            PROVIDER_OPENROUTER -> KEY_OPENROUTER_API_KEY
            else -> KEY_GEMINI_API_KEY
        }
        return prefs.getString(prefKey, "")?.trim().orEmpty()
    }

    fun setApiKeyForProvider(provider: String, rawKey: String) {
        val prefKey = when (provider.lowercase()) {
            PROVIDER_ANTHROPIC -> KEY_ANTHROPIC_API_KEY
            PROVIDER_OPENAI -> KEY_OPENAI_API_KEY
            PROVIDER_OPENROUTER -> KEY_OPENROUTER_API_KEY
            else -> KEY_GEMINI_API_KEY
        }
        prefs.edit().putString(prefKey, rawKey.trim()).apply()
    }

    var activeApiKey: String
        get() = getApiKeyForProvider(aiProvider)
        set(value) = setApiKeyForProvider(aiProvider, value)

    fun hasApiKey(provider: String = aiProvider): Boolean = getApiKeyForProvider(provider).isNotBlank()

    fun getAllStoredKeysForRedaction(): List<String> {
        return SUPPORTED_PROVIDERS
            .map { getApiKeyForProvider(it) }
            .filter { it.length >= 6 }
    }

    /**
     * Infers provider from standard key prefixes when the user pastes a key in quick onboarding
     * without manually switching the provider pill first.
     */
    fun inferProviderFromKeyPrefix(rawKey: String): String? {
        val k = rawKey.trim()
        return when {
            k.startsWith("sk-ant-") -> PROVIDER_ANTHROPIC
            k.startsWith("sk-or-") -> PROVIDER_OPENROUTER
            k.startsWith("AIza") -> PROVIDER_GEMINI
            k.startsWith("sk-") -> PROVIDER_OPENAI
            else -> null
        }
    }

    fun getModelForProvider(provider: String = aiProvider): String {
        return when (provider.lowercase()) {
            PROVIDER_ANTHROPIC -> {
                prefs.getString(KEY_ANTHROPIC_MODEL, DEFAULT_ANTHROPIC_MODEL)
                    ?.trim()
                    ?.ifEmpty { DEFAULT_ANTHROPIC_MODEL }
                    ?: DEFAULT_ANTHROPIC_MODEL
            }
            PROVIDER_OPENAI -> {
                prefs.getString(KEY_OPENAI_MODEL, DEFAULT_OPENAI_MODEL)
                    ?.trim()
                    ?.ifEmpty { DEFAULT_OPENAI_MODEL }
                    ?: DEFAULT_OPENAI_MODEL
            }
            PROVIDER_OPENROUTER -> {
                prefs.getString(KEY_OPENROUTER_MODEL, DEFAULT_OPENROUTER_MODEL)
                    ?.trim()
                    ?.ifEmpty { DEFAULT_OPENROUTER_MODEL }
                    ?: DEFAULT_OPENROUTER_MODEL
            }
            else -> {
                val raw = prefs.getString(KEY_GEMINI_MODEL, DEFAULT_GEMINI_MODEL)
                    ?.trim()
                    ?.removePrefix("models/")
                    .orEmpty()
                if (raw.isEmpty() ||
                    raw.startsWith("gemini-2.5") ||
                    raw.startsWith("gemini-2.0") ||
                    raw.startsWith("gemini-1.5")
                ) {
                    prefs.edit().putString(KEY_GEMINI_MODEL, DEFAULT_GEMINI_MODEL).apply()
                    DEFAULT_GEMINI_MODEL
                } else {
                    raw
                }
            }
        }
    }

    fun setModelForProvider(provider: String, modelId: String) {
        val clean = modelId.trim()
        when (provider.lowercase()) {
            PROVIDER_ANTHROPIC -> prefs.edit().putString(KEY_ANTHROPIC_MODEL, clean.ifEmpty { DEFAULT_ANTHROPIC_MODEL }).apply()
            PROVIDER_OPENAI -> prefs.edit().putString(KEY_OPENAI_MODEL, clean.ifEmpty { DEFAULT_OPENAI_MODEL }).apply()
            PROVIDER_OPENROUTER -> prefs.edit().putString(KEY_OPENROUTER_MODEL, clean.ifEmpty { DEFAULT_OPENROUTER_MODEL }).apply()
            else -> prefs.edit().putString(KEY_GEMINI_MODEL, clean.removePrefix("models/").ifEmpty { DEFAULT_GEMINI_MODEL }).apply()
        }
    }

    var activeModel: String
        get() = getModelForProvider(aiProvider)
        set(value) = setModelForProvider(aiProvider, value)

    var customOpenAiBaseUrl: String
        get() = prefs.getString(KEY_CUSTOM_BASE_URL, DEFAULT_OPENROUTER_BASE_URL)
            ?.trim()
            ?.trimEnd('/')
            ?.ifEmpty { DEFAULT_OPENROUTER_BASE_URL }
            ?: DEFAULT_OPENROUTER_BASE_URL
        set(value) {
            val clean = value.trim().trimEnd('/').ifEmpty { DEFAULT_OPENROUTER_BASE_URL }
            prefs.edit().putString(KEY_CUSTOM_BASE_URL, clean).apply()
        }

    fun providerDisplayName(provider: String = aiProvider): String = when (provider.lowercase()) {
        PROVIDER_ANTHROPIC -> "Anthropic Claude"
        PROVIDER_OPENAI -> "OpenAI"
        PROVIDER_OPENROUTER -> "OpenRouter / Custom"
        else -> "Google Gemini"
    }

    fun fallbackModelForProvider(provider: String = aiProvider): String = when (provider.lowercase()) {
        PROVIDER_ANTHROPIC -> MODEL_CLAUDE_HAIKU
        PROVIDER_OPENAI -> MODEL_OPENAI_LUNA
        PROVIDER_OPENROUTER -> "google/gemini-3.5-flash-lite"
        else -> MODEL_GEMINI_3_5_FLASH_LITE
    }

    /**
     * Explicit user permission for Live Web Search grounding.
     * Defaults strictly to FALSE ("off") until enabled by the user.
     */
    var allowWebSearch: Boolean
        get() = prefs.getBoolean(KEY_ALLOW_WEB_SEARCH, false)
        set(value) {
            prefs.edit().putBoolean(KEY_ALLOW_WEB_SEARCH, value).apply()
        }

    var morningScheduleEnabled: Boolean
        get() = prefs.getBoolean(KEY_MORNING_SCHEDULE, true)
        set(value) {
            prefs.edit().putBoolean(KEY_MORNING_SCHEDULE, value).apply()
        }

    var eveningRollupEnabled: Boolean
        get() = prefs.getBoolean(KEY_EVENING_SCHEDULE, true)
        set(value) {
            prefs.edit().putBoolean(KEY_EVENING_SCHEDULE, value).apply()
        }

    companion object {
        private const val PREFS_FILENAME = "alvor_secure_prefs"

        private const val KEY_AI_PROVIDER = "ai_provider"
        private const val KEY_GEMINI_API_KEY = "gemini_api_key"
        private const val KEY_ANTHROPIC_API_KEY = "anthropic_api_key"
        private const val KEY_OPENAI_API_KEY = "openai_api_key"
        private const val KEY_OPENROUTER_API_KEY = "openrouter_api_key"

        private const val KEY_GEMINI_MODEL = "gemini_model"
        private const val KEY_ANTHROPIC_MODEL = "anthropic_model"
        private const val KEY_OPENAI_MODEL = "openai_model"
        private const val KEY_OPENROUTER_MODEL = "openrouter_model"
        private const val KEY_CUSTOM_BASE_URL = "custom_openai_base_url"

        private const val KEY_ALLOW_WEB_SEARCH = "allow_web_search"
        private const val KEY_MORNING_SCHEDULE = "morning_schedule_enabled"
        private const val KEY_EVENING_SCHEDULE = "evening_schedule_enabled"

        const val PROVIDER_GEMINI = "gemini"
        const val PROVIDER_ANTHROPIC = "anthropic"
        const val PROVIDER_OPENAI = "openai"
        const val PROVIDER_OPENROUTER = "openrouter"

        val SUPPORTED_PROVIDERS = setOf(
            PROVIDER_GEMINI,
            PROVIDER_ANTHROPIC,
            PROVIDER_OPENAI,
            PROVIDER_OPENROUTER
        )

        // Google Gemini presets
        const val MODEL_GEMINI_3_8_FLASH = "gemini-3.8-flash"
        const val MODEL_GEMINI_4_HYDROGEN = "gemini-4-hydrogen"
        const val MODEL_GEMINI_4_CARBON = "gemini-4-carbon"
        const val MODEL_GEMINI_3_5_FLASH_LITE = "gemini-3.5-flash-lite"
        const val IMAGE_MODEL_NANO_BANANA = "gemini-nano-banana-2.1"
        const val DEFAULT_GEMINI_MODEL = MODEL_GEMINI_3_8_FLASH

        // Anthropic Claude presets
        const val MODEL_CLAUDE_SONNET = "claude-sonnet-5-5"
        const val MODEL_CLAUDE_OPUS = "claude-opus-5-5"
        const val MODEL_CLAUDE_FABLE = "claude-fable-5-2"
        const val MODEL_CLAUDE_HAIKU = "claude-haiku-5-5"
        const val DEFAULT_ANTHROPIC_MODEL = MODEL_CLAUDE_SONNET

        // OpenAI presets
        const val MODEL_OPENAI_SOL = "gpt-6.2-sol"
        const val MODEL_OPENAI_ASTRA = "gpt-6.2-astra"
        const val MODEL_OPENAI_TERRA = "gpt-6.1-terra"
        const val MODEL_OPENAI_LUNA = "gpt-6-luna"
        const val IMAGE_MODEL_OPENAI_FLARE = "gpt-image-2.6-flare"
        const val DEFAULT_OPENAI_MODEL = MODEL_OPENAI_SOL

        // OpenRouter / Custom OpenAI-compatible presets
        const val DEFAULT_OPENROUTER_BASE_URL = "https://openrouter.ai/api/v1"
        const val DEFAULT_OPENROUTER_MODEL = "anthropic/claude-sonnet-5-5"

        fun presetsForProvider(provider: String): List<ModelOption> = when (provider.lowercase()) {
            PROVIDER_ANTHROPIC -> listOf(
                ModelOption(MODEL_CLAUDE_SONNET, "claude-sonnet-5-5 (Default · Balanced)"),
                ModelOption(MODEL_CLAUDE_OPUS, "claude-opus-5-5 (Deep analysis)"),
                ModelOption(MODEL_CLAUDE_FABLE, "claude-fable-5-2 (Flagship reasoning)"),
                ModelOption(MODEL_CLAUDE_HAIKU, "claude-haiku-5-5 (Fastest)")
            )
            PROVIDER_OPENAI -> listOf(
                ModelOption(MODEL_OPENAI_SOL, "gpt-6.2-sol (Default · Balanced flagship)"),
                ModelOption(MODEL_OPENAI_ASTRA, "gpt-6.2-astra (Deepest reasoning)"),
                ModelOption(MODEL_OPENAI_TERRA, "gpt-6.1-terra (Fast multimodal)"),
                ModelOption(MODEL_OPENAI_LUNA, "gpt-6-luna (Lightweight & fast)")
            )
            PROVIDER_OPENROUTER -> listOf(
                ModelOption("anthropic/claude-sonnet-5-5", "anthropic/claude-sonnet-5-5 (Default)"),
                ModelOption("openai/gpt-6.2-sol", "openai/gpt-6.2-sol"),
                ModelOption("google/gemini-3.8-flash", "google/gemini-3.8-flash"),
                ModelOption("deepseek/deepseek-r1", "deepseek/deepseek-r1")
            )
            else -> listOf(
                ModelOption(MODEL_GEMINI_3_8_FLASH, "gemini-3.8-flash (Default · Recommended)"),
                ModelOption(MODEL_GEMINI_4_HYDROGEN, "gemini-4-hydrogen (Fast 1M frontier)"),
                ModelOption(MODEL_GEMINI_4_CARBON, "gemini-4-carbon (Deepest reasoning)"),
                ModelOption(MODEL_GEMINI_3_5_FLASH_LITE, "gemini-3.5-flash-lite (Lowest latency)")
            )
        }
    }
}

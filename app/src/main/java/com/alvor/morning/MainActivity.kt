package com.alvor.morning

import android.annotation.SuppressLint
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebViewAssetLoader
import com.alvor.morning.ai.AiService
import com.alvor.morning.bridge.AlvorJsBridge
import com.alvor.morning.data.AlvorRepository
import com.alvor.morning.generator.MorningGeneratorRepository
import com.alvor.morning.settings.SecureSettingsManager
import com.alvor.morning.work.AlvorWorkScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.time.LocalDate

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var settings: SecureSettingsManager
    private lateinit var repo: AlvorRepository
    private lateinit var aiService: AiService
    private lateinit var generator: MorningGeneratorRepository

    private var pendingFileCallback: ValueCallback<Array<Uri>>? = null

    private val pickImageLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        val cb = pendingFileCallback
        pendingFileCallback = null
        if (uri != null) {
            cb?.onReceiveValue(arrayOf(uri))
        } else {
            cb?.onReceiveValue(null)
        }
    }

    private val exportZipLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching {
                contentResolver.openOutputStream(uri)?.use { out ->
                    repo.exportArchiveToZip(out)
                } ?: error("Unable to open output stream")
            }.onSuccess {
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@MainActivity,
                        "Alvor archive exported (.zip · API keys excluded for safety)",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }.onFailure { e ->
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "Export failed: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private val importZipLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching {
                contentResolver.openInputStream(uri)?.use { input ->
                    repo.importArchiveFromZip(input)
                } ?: error("Unable to read archive")
            }.onSuccess { count ->
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "Restored $count edition(s) & profile", Toast.LENGTH_LONG).show()
                    webView.evaluateJavascript("if(window.app&&window.app.reloadFromNative){window.app.reloadFromNative();}", null)
                }
            }.onFailure { e ->
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "Import failed: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        WebView.setWebContentsDebuggingEnabled(false)

        settings = SecureSettingsManager(this)
        repo = AlvorRepository(this)
        aiService = AiService(settings)
        generator = MorningGeneratorRepository(this, repo, settings)

        lifecycleScope.launch(Dispatchers.IO) {
            repo.ensureWelcomeSeedInstalled()
            AlvorWorkScheduler.syncSchedules(this@MainActivity, settings, replaceExisting = false)
            AlvorWorkScheduler.enqueueCatchUpIfMissedToday(this@MainActivity, settings, repo)
        }

        val httpCacheDir = File(filesDir, "http_cache").apply { mkdirs() }
        val assetLoader = WebViewAssetLoader.Builder()
            .setDomain("appassets.androidplatform.net")
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler("/cache/", WebViewAssetLoader.InternalStoragePathHandler(this, httpCacheDir))
            .build()

        webView = WebView(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            overScrollMode = View.OVER_SCROLL_NEVER
            setBackgroundColor(Color.WHITE)

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                cacheMode = WebSettings.LOAD_DEFAULT
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                builtInZoomControls = false
                displayZoomControls = false
                textZoom = 100
            }

            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                ): Boolean {
                    pendingFileCallback?.onReceiveValue(null)
                    pendingFileCallback = filePathCallback
                    return try {
                        pickImageLauncher.launch("image/*")
                        true
                    } catch (_: Exception) {
                        pendingFileCallback = null
                        false
                    }
                }
            }

            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest
                ): WebResourceResponse? {
                    return assetLoader.shouldInterceptRequest(request.url)
                }
            }
        }

        val bridge = AlvorJsBridge(
            webView = webView,
            scope = lifecycleScope,
            repo = repo,
            generator = generator,
            aiService = aiService,
            settings = settings,
            onOpenSettings = { showNativeSettingsDialog() }
        )
        webView.addJavascriptInterface(bridge, "AlvorNative")
        setContentView(webView)

        webView.loadUrl("https://appassets.androidplatform.net/assets/web/index.html")

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                webView.evaluateJavascript(
                    "(function(){ return window.app && window.app.handleBackNavigation ? window.app.handleBackNavigation() : false; })()"
                ) { handled ->
                    if (handled != "true") {
                        if (webView.canGoBack()) {
                            webView.goBack()
                        } else {
                            isEnabled = false
                            onBackPressedDispatcher.onBackPressed()
                        }
                    }
                }
            }
        })
    }

    /**
     * Native High-Contrast Multi-Provider Settings & Permissions Dialog (v0.2 Beta):
     * - AI Provider Selector (Google Gemini, Anthropic Claude, OpenAI, OpenRouter / Custom)
     * - Per-provider encrypted API Key entry (masked; never exposed to WebView JS; never exported to ZIP)
     * - Dynamic per-provider Model presets + custom model ID override (+ custom Base URL for OpenRouter)
     * - Web Search Grounding Permission toggle (Default OFF)
     * - Morning Art Source Mode (Auto / Museum Archive / AI Generated Art)
     * - WorkManager schedules, ZIP Backup/Restore, and MIT License notice
     */
    private fun showNativeSettingsDialog() {
        val density = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val profile = repo.loadUserProfile()

        val rootScroll = ScrollView(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(18), dp(24), dp(12))
            setBackgroundColor(Color.WHITE)
        }
        rootScroll.addView(container)

        fun sectionHeader(title: String): TextView = TextView(this).apply {
            text = title
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.BLACK)
            setPadding(0, dp(14), 0, dp(6))
        }

        var dialogRef: AlertDialog? = null

        // Quick Button: Edit 4-Step Morning Profile Anytime
        val tailorBtn = Button(this).apply {
            text = "✦ Tailor Morning Profile (Art, Reading, Bookshelf & Body)"
            isAllCaps = false
            setBackgroundColor(Color.BLACK)
            setTextColor(Color.WHITE)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            setOnClickListener {
                dialogRef?.dismiss()
                webView.evaluateJavascript("if(window.app&&window.app.openOnboardingWizard){window.app.openOnboardingWizard();}", null)
            }
        }
        container.addView(tailorBtn)

        // 1. AI Provider Selector
        container.addView(sectionHeader("AI PROVIDER"))
        val providerGroup = RadioGroup(this).apply { orientation = LinearLayout.VERTICAL }

        fun makeProviderRadio(label: String): RadioButton = RadioButton(this).apply {
            id = View.generateViewId()
            text = label
            textSize = 13f
            setTextColor(Color.BLACK)
        }

        val geminiRadio = makeProviderRadio("Google Gemini (AI Studio or Google Cloud)" + if (settings.hasApiKey(SecureSettingsManager.PROVIDER_GEMINI)) " · ✓ Key saved" else "")
        val claudeRadio = makeProviderRadio("Anthropic Claude" + if (settings.hasApiKey(SecureSettingsManager.PROVIDER_ANTHROPIC)) " · ✓ Key saved" else "")
        val openaiRadio = makeProviderRadio("OpenAI" + if (settings.hasApiKey(SecureSettingsManager.PROVIDER_OPENAI)) " · ✓ Key saved" else "")
        val openrouterRadio = makeProviderRadio("OpenRouter / Custom OpenAI-Compatible" + if (settings.hasApiKey(SecureSettingsManager.PROVIDER_OPENROUTER)) " · ✓ Key saved" else "")

        providerGroup.addView(geminiRadio)
        providerGroup.addView(claudeRadio)
        providerGroup.addView(openaiRadio)
        providerGroup.addView(openrouterRadio)
        container.addView(providerGroup)

        // 2. Encrypted API Key for Selected Provider
        val apiKeySectionHeader = sectionHeader("API KEY (LOCAL AES-256 KEYSTORE)")
        container.addView(apiKeySectionHeader)

        val apiKeyInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            typeface = Typeface.MONOSPACE
            textSize = 13.5f
            setTextColor(Color.BLACK)
            setHintTextColor(Color.DKGRAY)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setBackgroundColor(Color.parseColor("#F4F4F4"))
        }
        container.addView(apiKeyInput)

        val clearKeyCheck = CheckBox(this).apply {
            textSize = 12f
            setTextColor(Color.DKGRAY)
        }
        container.addView(clearKeyCheck)

        // Optional Custom Base URL (shown for OpenRouter / Custom OpenAI-compatible)
        val baseUrlContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        baseUrlContainer.addView(sectionHeader("ENDPOINT BASE URL (OPENAI-COMPATIBLE)"))
        val baseUrlInput = EditText(this).apply {
            setText(settings.customOpenAiBaseUrl)
            hint = SecureSettingsManager.DEFAULT_OPENROUTER_BASE_URL
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            typeface = Typeface.MONOSPACE
            textSize = 12.5f
            setTextColor(Color.BLACK)
            setHintTextColor(Color.GRAY)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setBackgroundColor(Color.parseColor("#F4F4F4"))
        }
        baseUrlContainer.addView(baseUrlInput)
        container.addView(baseUrlContainer)

        // 3. Model Selector (dynamically updates per provider)
        val modelHeader = sectionHeader("MODEL")
        container.addView(modelHeader)

        val modelGroup = RadioGroup(this).apply { orientation = LinearLayout.VERTICAL }
        container.addView(modelGroup)

        val customModelInput = EditText(this).apply {
            hint = "Optional custom model ID override"
            inputType = InputType.TYPE_CLASS_TEXT
            typeface = Typeface.MONOSPACE
            textSize = 12.5f
            setTextColor(Color.BLACK)
            setHintTextColor(Color.GRAY)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setBackgroundColor(Color.parseColor("#F4F4F4"))
        }
        container.addView(customModelInput)

        var currentRadioModelMap = mutableMapOf<Int, String>()
        var isPopulatingModels = false

        modelGroup.setOnCheckedChangeListener { _, checkedId ->
            // Whenever the user explicitly taps a preset radio button, clear any stale custom override
            // so the selected preset is always honored on Save!
            if (!isPopulatingModels && checkedId != View.NO_ID) {
                customModelInput.setText("")
            }
        }

        fun selectedProviderCode(): String = when (providerGroup.checkedRadioButtonId) {
            claudeRadio.id -> SecureSettingsManager.PROVIDER_ANTHROPIC
            openaiRadio.id -> SecureSettingsManager.PROVIDER_OPENAI
            openrouterRadio.id -> SecureSettingsManager.PROVIDER_OPENROUTER
            else -> SecureSettingsManager.PROVIDER_GEMINI
        }

        fun refreshProviderDependentFields(prov: String) {
            val provName = settings.providerDisplayName(prov)
            val keyExists = settings.hasApiKey(prov)
            val keyHintPrefix = when (prov) {
                SecureSettingsManager.PROVIDER_ANTHROPIC -> "sk-ant-..."
                SecureSettingsManager.PROVIDER_OPENAI -> "sk-..."
                SecureSettingsManager.PROVIDER_OPENROUTER -> "sk-or-..."
                else -> "AIza..."
            }
            apiKeySectionHeader.text = "${provName.uppercase()} API KEY (LOCAL AES-256)"
            apiKeyInput.setText("")
            apiKeyInput.hint = if (keyExists) {
                "● Saved securely on device (type new key to replace)"
            } else {
                "Paste $provName key ($keyHintPrefix)"
            }

            clearKeyCheck.isChecked = false
            clearKeyCheck.text = "Clear stored $provName key from this device"
            clearKeyCheck.visibility = if (keyExists) View.VISIBLE else View.GONE

            baseUrlContainer.visibility = if (prov == SecureSettingsManager.PROVIDER_OPENROUTER) View.VISIBLE else View.GONE

            modelHeader.text = "${provName.uppercase()} MODEL"
            isPopulatingModels = true
            try {
                modelGroup.clearCheck()
                modelGroup.removeAllViews()
                currentRadioModelMap = mutableMapOf()
                val presets = SecureSettingsManager.presetsForProvider(prov)
                val savedModel = settings.getModelForProvider(prov)
                val presetIds = presets.map { it.id }.toSet()

                var matchedId: Int? = null
                presets.forEach { opt ->
                    val rb = RadioButton(this).apply {
                        id = View.generateViewId()
                        text = opt.label
                        textSize = 13f
                        setTextColor(Color.BLACK)
                    }
                    currentRadioModelMap[rb.id] = opt.id
                    modelGroup.addView(rb)
                    if (opt.id == savedModel) {
                        matchedId = rb.id
                    }
                }
                if (matchedId != null) {
                    modelGroup.check(matchedId!!)
                    customModelInput.setText("")
                } else {
                    // Saved model is a custom ID — leave preset radios unchecked so UI never lies!
                    customModelInput.setText(savedModel)
                }
            } finally {
                isPopulatingModels = false
            }
        }

        val initialProviderRadioId = when (settings.aiProvider) {
            SecureSettingsManager.PROVIDER_ANTHROPIC -> claudeRadio.id
            SecureSettingsManager.PROVIDER_OPENAI -> openaiRadio.id
            SecureSettingsManager.PROVIDER_OPENROUTER -> openrouterRadio.id
            else -> geminiRadio.id
        }
        providerGroup.check(initialProviderRadioId)
        refreshProviderDependentFields(settings.aiProvider)

        providerGroup.setOnCheckedChangeListener { _, _ ->
            refreshProviderDependentFields(selectedProviderCode())
        }

        // 4. Explicit Internet Search Permission (Default OFF)
        container.addView(sectionHeader("PRIVACY & PERMISSIONS"))
        val webSearchCheck = CheckBox(this).apply {
            text = "Allow Live Web Search Grounding"
            isChecked = settings.allowWebSearch
            textSize = 13.5f
            setTextColor(Color.BLACK)
        }
        val webSearchSub = TextView(this).apply {
            text = "Off by default. Enable to let your chosen AI provider search current news, newly published books, or live references."
            textSize = 11.5f
            setTextColor(Color.DKGRAY)
            setPadding(dp(28), 0, 0, dp(4))
        }
        container.addView(webSearchCheck)
        container.addView(webSearchSub)

        // 5. Morning Art Source (Configurable Anytime)
        container.addView(sectionHeader("MORNING ARTWORK SOURCE"))
        val artModeGroup = RadioGroup(this).apply { orientation = LinearLayout.VERTICAL }
        val artAutoRadio = RadioButton(this).apply {
            id = View.generateViewId()
            text = "Automatic (Museum scans for classical/ink; AI art for comic/minimalist)"
            textSize = 13f
            setTextColor(Color.BLACK)
        }
        val artMuseumRadio = RadioButton(this).apply {
            id = View.generateViewId()
            text = "Museum Archives Only (Public-domain paintings & engravings)"
            textSize = 13f
            setTextColor(Color.BLACK)
        }
        val artAiRadio = RadioButton(this).apply {
            id = View.generateViewId()
            text = "AI Generated Art (Gemini Nano Banana / OpenAI Image; museum fallback)"
            textSize = 13f
            setTextColor(Color.BLACK)
        }
        artModeGroup.addView(artAutoRadio)
        artModeGroup.addView(artMuseumRadio)
        artModeGroup.addView(artAiRadio)
        when (profile.artSourceMode) {
            "museum" -> artModeGroup.check(artMuseumRadio.id)
            "ai" -> artModeGroup.check(artAiRadio.id)
            else -> artModeGroup.check(artAutoRadio.id)
        }
        container.addView(artModeGroup)

        // 5b. Quiet Masthead Weather (ZIP / Postal Code)
        container.addView(sectionHeader("MORNING WEATHER (QUIET MASTHEAD)"))
        val weatherRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val zipInput = EditText(this).apply {
            setText(profile.locationZip)
            hint = "ZIP code (e.g. 94107)"
            inputType = InputType.TYPE_CLASS_TEXT
            typeface = Typeface.MONOSPACE
            textSize = 13f
            setTextColor(Color.BLACK)
            setHintTextColor(Color.GRAY)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setBackgroundColor(Color.parseColor("#F4F4F4"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(10)
            }
        }
        val unitGroup = RadioGroup(this).apply { orientation = LinearLayout.HORIZONTAL }
        val unitFRadio = RadioButton(this).apply {
            id = View.generateViewId()
            text = "°F"
            textSize = 13f
            setTextColor(Color.BLACK)
        }
        val unitCRadio = RadioButton(this).apply {
            id = View.generateViewId()
            text = "°C"
            textSize = 13f
            setTextColor(Color.BLACK)
        }
        unitGroup.addView(unitFRadio)
        unitGroup.addView(unitCRadio)
        if (profile.tempUnit.equals("C", ignoreCase = true)) {
            unitGroup.check(unitCRadio.id)
        } else {
            unitGroup.check(unitFRadio.id)
        }
        weatherRow.addView(zipInput)
        weatherRow.addView(unitGroup)
        container.addView(weatherRow)

        // 6. Daily Background Schedules
        container.addView(sectionHeader("AUTOMATED SCHEDULES"))
        val morningCheck = CheckBox(this).apply {
            text = "04:00 Morning edition synthesis (Daily + catch-up)"
            isChecked = settings.morningScheduleEnabled
            textSize = 13f
            setTextColor(Color.BLACK)
        }
        val eveningCheck = CheckBox(this).apply {
            text = "21:00 Evening colloquy distillation"
            isChecked = settings.eveningRollupEnabled
            textSize = 13f
            setTextColor(Color.BLACK)
        }
        container.addView(morningCheck)
        container.addView(eveningCheck)

        // 7. Portable ZIP Backup & MIT License
        container.addView(sectionHeader("PORTABLE BACKUP (EXCLUDES API KEYS)"))
        val backupRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(8))
        }
        val exportBtn = Button(this).apply {
            text = "↓ Export .zip"
            isAllCaps = false
            setBackgroundColor(Color.parseColor("#EAEAEA"))
            setTextColor(Color.BLACK)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
            setOnClickListener {
                dialogRef?.dismiss()
                exportZipLauncher.launch("alvor-archive-${LocalDate.now()}.zip")
            }
        }
        val importBtn = Button(this).apply {
            text = "↑ Import .zip"
            isAllCaps = false
            setBackgroundColor(Color.parseColor("#EAEAEA"))
            setTextColor(Color.BLACK)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                dialogRef?.dismiss()
                importZipLauncher.launch(arrayOf("application/zip", "application/octet-stream"))
            }
        }
        backupRow.addView(exportBtn)
        backupRow.addView(importBtn)
        container.addView(backupRow)

        val licenseFooter = TextView(this).apply {
            text = "Alvor v0.4.1 (Beta) · Open-Source Software released under the MIT License. All notes, preferences, and encrypted credentials stay strictly on your device."
            textSize = 11.5f
            setTextColor(Color.DKGRAY)
            setPadding(0, dp(8), 0, dp(4))
        }
        container.addView(licenseFooter)

        dialogRef = AlertDialog.Builder(this)
            .setTitle("Alvor v0.4.1 · Settings")
            .setView(rootScroll)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
                val chosenProv = selectedProviderCode()
                settings.aiProvider = chosenProv

                val typedKey = apiKeyInput.text?.toString()?.trim().orEmpty()
                when {
                    clearKeyCheck.isChecked -> settings.setApiKeyForProvider(chosenProv, "")
                    typedKey.isNotEmpty() -> settings.setApiKeyForProvider(chosenProv, typedKey)
                }

                if (chosenProv == SecureSettingsManager.PROVIDER_OPENROUTER) {
                    settings.customOpenAiBaseUrl = baseUrlInput.text?.toString().orEmpty()
                }

                val customOverride = customModelInput.text?.toString()?.trim().orEmpty()
                val chosenModel = if (customOverride.isNotEmpty()) {
                    customOverride
                } else {
                    currentRadioModelMap[modelGroup.checkedRadioButtonId]
                        ?: settings.getModelForProvider(chosenProv)
                }
                settings.setModelForProvider(chosenProv, chosenModel)

                settings.allowWebSearch = webSearchCheck.isChecked
                settings.morningScheduleEnabled = morningCheck.isChecked
                settings.eveningRollupEnabled = eveningCheck.isChecked

                val nextArtSource = when (artModeGroup.checkedRadioButtonId) {
                    artMuseumRadio.id -> "museum"
                    artAiRadio.id -> "ai"
                    else -> "auto"
                }
                val nextZip = zipInput.text?.toString()?.trim().orEmpty()
                val nextUnit = if (unitGroup.checkedRadioButtonId == unitCRadio.id) "C" else "F"

                lifecycleScope.launch(Dispatchers.IO) {
                    val latestProf = repo.loadUserProfile()
                    val zipChanged = latestProf.locationZip != nextZip || latestProf.tempUnit != nextUnit
                    repo.saveUserProfile(
                        latestProf.copy(
                            artSourceMode = nextArtSource,
                            locationZip = nextZip,
                            tempUnit = nextUnit
                        )
                    )
                    val weatherSnap = if (nextZip.isNotEmpty()) {
                        generator.fetchCurrentWeather(forceRefresh = zipChanged)
                    } else null
                    val weatherJsArg = if (weatherSnap != null) {
                        repo.compactJson.encodeToString(kotlinx.serialization.json.JsonPrimitive(repo.compactJson.encodeToString(weatherSnap)))
                    } else "null"

                    AlvorWorkScheduler.syncSchedules(this@MainActivity, settings, replaceExisting = true)
                    withContext(Dispatchers.Main) {
                        webView.evaluateJavascript(
                            "if(window.app&&window.app.refreshNativeStatus){window.app.refreshNativeStatus();}if(window.onAlvorWeatherUpdated){window.onAlvorWeatherUpdated($weatherJsArg,null);}",
                            null
                        )
                    }
                }

                Toast.makeText(this, "Saved: ${settings.providerDisplayName(chosenProv)} · $chosenModel", Toast.LENGTH_SHORT).show()
            }
            .create()

        dialogRef.show()
    }
}

# Alvor Architecture & Customization Reference

This document explains how **Alvor** is structured, how its adaptive **Living Editorial Charter** and morning synthesis pipeline work, and how security boundaries protect the user's Gemini API key.

---

## 1. Repository Layout

```text
alvor/
├── LICENSE                         # MIT License (covers source + compiled APK)
├── README.md                       # Project overview & quickstart
├── BUILDING.md                     # Full CLI & Android Studio build instructions
├── ARCHITECTURE.md                 # System design & security documentation
├── local.properties.example        # Template for local Android SDK path
├── settings.gradle.kts             # Gradle project & plugin repositories
├── build.gradle.kts                # Root Gradle plugins (AGP 8.7.2, Kotlin 2.0.21, KSP)
├── gradle.properties               # JVM & AndroidX configuration
├── gradlew / gradlew.bat           # Gradle 8.10.2 wrapper scripts
├── gradle/
│   ├── libs.versions.toml          # Centralized dependency version catalog
│   └── wrapper/                    # Gradle wrapper JAR & properties
└── app/
    ├── build.gradle.kts            # App module config (com.alvor.morning, SDK 29..34)
    ├── proguard-rules.pro          # Keep rules for @JavascriptInterface, Room, & @Serializable
    ├── schemas/                    # Exported Room SQLite schema JSON
    └── src/main/
        ├── AndroidManifest.xml     # Hardened manifest (allowBackup=false, HTTPS-only)
        ├── res/
        │   ├── drawable/           # Vector launcher icon (rising sun over horizon)
        │   ├── values/             # App name & monochrome light system bars theme
        │   └── xml/                # Cloud backup & device-transfer exclusion rules
        ├── assets/
        │   ├── web/
        │   │   ├── index.html      # Zen monograph UI, 4-step tailoring wizard, reader & notes
        │   │   └── tailwind.js     # Bundled offline Tailwind runtime (zero CDN requests)
        │   ├── plates/             # 6 bundled high-res public-domain museum plates (offline fallback)
        │   ├── styles/             # 6 visual style preview thumbnails for Step 1 of tailoring
        │   └── seed_folios/
        │       └── welcome.json    # Neutral sample edition loaded on first open
        └── java/com/alvor/morning/
            ├── MainActivity.kt     # Hardened WebView host, photo picker, & native Settings dialog
            ├── bridge/
            │   └── AlvorJsBridge.kt            # Safe @JavascriptInterface bridge (no key exposure)
            ├── settings/
            │   └── SecureSettingsManager.kt    # Android Keystore AES-256-GCM credential storage
            ├── model/
            │   └── AlvorModels.kt              # Serializable Folio, UserProfile, & EditorialCharter models
            ├── db/
            │   └── AlvorDatabase.kt            # Room SQLite entities & DAOs (folios, notes, feedback, plates)
            ├── data/
            │   └── AlvorRepository.kt          # Persistence, Editorial Charter evolution, & safe ZIP backup
            ├── ai/
            │   └── AiService.kt                # Multi-provider client (Gemini, Claude, OpenAI, OpenRouter)
            ├── generator/
            │   └── MorningGeneratorRepository.kt # Morning edition composer (Wikimedia, AI art, arXiv, PubMed)
            └── work/
                └── AlvorWorkers.kt             # WorkManager daily morning synthesis & evening rollup jobs
```

---

## 2. Hybrid Offline-First Display Layer

Alvor renders its monograph UI inside a locked-down Android `WebView` hosted by `MainActivity.kt` using `androidx.webkit.WebViewAssetLoader`:

- **Virtual Origin (`https://appassets.androidplatform.net`):**
  - `/assets/*` serves bundled offline HTML, JS, style thumbnails, and museum plates.
  - `/plates/*` serves cached Wikimedia museum scans or `gemini-nano-banana-2.1` AI plates stored in `filesDir/plates/`.
- **Zero External Browser Requests:** `shouldInterceptRequest` blocks all non-`appassets.androidplatform.net` HTTP/HTTPS requests from the WebView (`403 Blocked`). All external API traffic happens strictly in Kotlin over `OkHttp` with TLS.
- **Daylight DC-1 Optimization:** Uses warm paper contrast (`#FAF9F5` / `#141413`), calm `24px` serif date headers, single-column `740px` reading measure, concise 1–2 sentence morning overviews upfront, and zero-flicker expandable `<details>` dropdowns (`▾ Read more` / `▴ Fold details`).

---

## 3. Adaptive Personalization Without Rebuilding the APK

Alvor separates fixed native capabilities from a data-driven **Folio Layout & Editorial Charter**:

1. **4-Prompt User Profile (`AlvorUserProfile`):**
   - Stores art styles, custom art prompt, art source (`auto | museum | ai`), reading formats (`papers`, `news`, `book_reviews`, `essays`), custom reading prompt, bookshelf list, quote placement (`bookshelf_section | masthead_subhead | both | none`), 5-minute practice type, and personal body/mind notes.
   - Editable at any time from the top-bar `Tailor` button or `⚙ Settings`.
2. **Living Editorial Charter (`EditorialCharter`):**
   - When the user submits a **Note to the Editor** (whole-edition feedback), `AlvorRepository` records the note and uses `AiService` (plus deterministic offline heuristics when offline) to update `EditorialCharter`:
     - `mastheadSubheadMode`: `"summary"` | `"quote"` | `"hidden"`
     - `sectionOrder`: reorderable list of `"streams"`, `"bookshelf"`, `"practice"`
     - `bulletDirectives`: concise, user-editable rules carried into every future morning prompt (users can inspect and delete individual directives directly in the UI).
3. **`👍 / 👎` Rationales (`FeedbackEventEntity.reasonNote`):**
   - Each thumbs-up or thumbs-down vote optionally captures a 1-sentence reason (*"Too clinical, prefer mechanistic biology papers"*).
   - Recent positive and negative votes—along with their written reasons—are injected into `MorningGeneratorRepository` so future editions actively steer toward liked angles and away from disliked ones.

---

## 4. Multi-Provider AI & Content Pipeline (`AiService.kt` & `MorningGeneratorRepository.kt`)

- **Supported Providers (v0.2):**
  - **Google Gemini:** `gemini-3.8-flash` *(default)*, `gemini-4-hydrogen`, `gemini-4-carbon`, `gemini-3.5-flash-lite` (`generativelanguage.googleapis.com/v1beta`, `x-goog-api-key` header).
  - **Anthropic Claude:** `claude-sonnet-5-5` *(default)*, `claude-opus-5-5`, `claude-fable-5-2`, `claude-haiku-5-5` (`api.anthropic.com/v1/messages`, `x-api-key` + `anthropic-version: 2023-06-01` headers).
  - **OpenAI:** `gpt-6.2-sol` *(default)*, `gpt-6.2-astra`, `gpt-6.1-terra`, `gpt-6-luna` (`api.openai.com/v1/chat/completions`, `/v1/responses`, `/v1/images/generations`, `Authorization: Bearer` header).
  - **OpenRouter / Custom OpenAI-Compatible:** Defaults to `https://openrouter.ai/api/v1` (`anthropic/claude-sonnet-5-5`, `openai/gpt-6.2-sol`, `google/gemini-3.8-flash`, `deepseek/deepseek-r1`), with editable Base URL and custom model ID override in `⚙ Settings`.
- **Optional Live Web Search:** Disabled by default (`allowWebSearch = false`). When enabled in `⚙ Settings`, `AiService` attaches native web search (`googleSearch` on Gemini, `web_search_20250305` on Anthropic, `/v1/responses` `web_search` on OpenAI, or `:online` suffix on OpenRouter).
- **Research Feeds:** Queries public **arXiv** and **NCBI PubMed** APIs dynamically based on the user's configured topics when `papers` is enabled.
- **Morning Art Selection:**
  - **Museum Mode:** Queries **Wikimedia Commons** (`commons.wikimedia.org/w/api.php` with `iiurlwidth=1686`) for high-resolution public-domain paintings, engravings, woodblocks, or photographs matching the user's style prompt, falling back gracefully to the 6 bundled masterworks offline.
  - **AI Art Mode:** Uses **`gemini-nano-banana-2.1`** or OpenAI **`gpt-image-2.6-flare`** / `gpt-image-1` when a Gemini or OpenAI key is configured, falling back automatically to high-resolution museum scans when using a text-only provider key.
- **Bookshelf Spine Photo Scanner:** Uses Android's native photo picker (`ActivityResultContracts.GetContent("image/*")`), downscales the image in memory, sends base64 image data to the user's configured vision model (Gemini `inlineData`, Claude `image` block, or OpenAI/OpenRouter `image_url`), returns the text list to Step 3 of the wizard, and discards the image bytes immediately.

---

## 5. Security & Credential Isolation

Alvor is designed to be safely shared as an MIT-licensed open-source project and public APK:

- **No Embedded Keys:** Neither the repository nor the APK contains any API key.
- **Hardware-Backed Keystore Encryption:** `SecureSettingsManager.kt` stores the user's Gemini API key inside `EncryptedSharedPreferences` backed by an AES-256-GCM `MasterKey` in the Android Keystore.
- **Write-Only From UI:** `MainActivity` never pre-fills the stored API key into the Settings `EditText`, and `AlvorJsBridge.getRuntimeStatusJson()` exposes only `hasApiKey: Boolean`. Even if WebView JS inspects every bridge method, it cannot read the API key.
- **Header-Only Transport:** `AiService` sends credentials strictly via HTTPS headers (`x-goog-api-key`, `x-api-key`, or `Authorization: Bearer`)—never in URL query parameters (`?key=`), preventing leakage in network or exception logs.
- **No Cloud or Archive Leakage:**
  - `AndroidManifest.xml` enforces `android:allowBackup="false"`, `android:usesCleartextTraffic="false"`, and explicit `backup_rules.xml` / `data_extraction_rules.xml` exclusions.
  - `AlvorRepository.exportArchiveZip()` exports only SQLite editions, marginalia, profile JSON, editorial charter, and cached plates—never `EncryptedSharedPreferences`.

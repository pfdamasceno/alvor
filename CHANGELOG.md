# Changelog

All notable changes to **Alvor** (`com.alvor.morning`) are documented in this file.

## [0.4.1] — 2026-12-21
### Fixed
- **LLM Model Selection Persistence in Settings (`MainActivity.kt`):**
  - Fixed a bug where a previously entered custom model ID (such as `gemini-neon`) stayed populated in the custom model field and silently overrode whichever preset radio button was selected upon tapping Save—while also falsely checking radio index 0 (`gemini-3.8-flash`) when reopening Settings.
  - Selecting any preset radio button now clears the custom model override field; reopening Settings with a custom model saved leaves preset radios unchecked so the active model is always accurately displayed; Save confirmation toast now shows the exact saved provider and model (`versionCode = 8`, `versionName = "0.4.1"`).
- **Automated Morning Edition Schedule Moved to 4:00 AM + Catch-Up (`AlvorWorkers.kt`):**
  - Moved the daily morning synthesis schedule from `06:00` to **`04:00` AM** (retiring the legacy `alvor_morning_folio_0600` work ID).
  - Fixed `syncSchedules()` resetting the initial delay on every app launch (`ExistingPeriodicWorkPolicy.KEEP` on startup, `UPDATE` only when saving settings), relaxed the constraint from `UNMETERED` to `CONNECTED`, and added an automatic one-time catch-up run if the app is opened after 4:00 AM and today's edition hasn't been generated yet.

---

## [0.4.0] — 2026-12-20
### Changed
- **Minimalistic Single-Row Header (`≡` Menu):**
  - Collapsed `Tailor`, `💡 Suggest`, and `⚙ Settings & Keys` into a crisp monochrome **`≡`** menu, leaving only `Alvor · ← Prev [Date ▾] Next →` on the left and `☾/☀ · Archive · ✦ Compose · ≡` on the right (`versionCode = 7`, `versionName = "0.4.0"`).
- **Quieter Masthead & Better Morning Page Pacing:**
  - Removed technical model/search status text from the main morning masthead (now tucked quietly inside **`✦ Compose`** and **`✦ Discuss`**) so the page opens strictly with **Edition · Weather · Date · Quote · Art**.
  - Moved **Note to the Editor** (`Living Editorial Charter`) out of the bottom of the main scroll and into **`✦ Compose`**, so every morning edition finishes serenely on **Reflection of the Day (Gratitude)** and **Beyond the Page**.
  - Tightened morning reading synthesis instructions toward crisp 1–2 sentence hooks (<40 words) with scannable 3-bullet expanded details.

### Added
- **Subtle Swipe & Arrow-Key Day Navigation:**
  - Added gentle horizontal touch-swipe navigation (ignoring inputs, drawers, and the loupe) and `←`/`→` keyboard shortcuts to flip between `← Prev` and `Next →` editions like a notebook on the Daylight DC-1.

### Fixed
- **GitHub Actions Release Workflow (`.github/workflows/release.yml`):**
  - Removed an invalid step-level `if: ${{ secrets... }}` expression that caused GitHub Actions to reject the YAML file with "no jobs were run" emails on every push.

---

## [0.3.0] — 2026-12-20
### Added
- **Calendar Dropdown & Conditional Prev / Next Edition Navigation:**
  - Replaced the horizontally scrolling date tab strip with compact **`← Prev`** / **Calendar dropdown** / **`Next →`** navigation (`versionCode = 6`, `versionName = "0.3.0"`).
  - Adjacent day links appear only when a saved edition exists; the high-contrast monochrome month calendar marks saved editions in bold with an underline, supports `‹` / `›` month switching, and includes quick jumps to **Sample** and **Latest →** with zero horizontal scrollbar on mobile or DC-1.
- **Reflection of the Day (Single Sentence of Gratitude):**
  - Added a calm, distraction-free daily gratitude text box on each edition that auto-saves locally via the existing `margin_notes` table (zero Room schema change), round-trips in `.zip` backups, and is searchable in **Archive & Margin Search**.

### Changed
- **Single Light / Dark Toggle (`DC-1` ↔ `Amber`):**
  - Replaced the three-way `Paper` / `DC-1` / `Amber` selector with a single **`☾ Dark` / `☀ Light`** toggle button switching directly between `dc1` (Light) and `amber` (Dark).

---

## [0.2.3] — 2026-12-20
### Added
- **Anti-Repetition Exposure Ledger (`exposure_history` / Room v3 `MIGRATION_2_3`):**
  - Automatically backfills all previously saved editions on upgrade and records every image, paper/essay, book, quote, and upvoted narrow subtopic.
  - Performs zero-token all-time filtering in Kotlin across **3 public-domain art archives** (**Art Institute of Chicago IIIF 1686px**, **The Met Open Access**, and **40-wide offset Wikimedia Commons facets**) and **3 live scholarly/essay feeds** (**arXiv**, **PubMed**, and **OpenAlex**), plus artist/author cool-down windows and a compact rolling prompt block.
- **Spark & Curiosity Ledger (`spark_seeds`) + Off-Shelf Book Discovery:**
  - Added a persistent **Spark Ledger** for Books of Interest, curiosity topics, and 1-tap **`+ Spark`** captures from `Bookshelf` cards, `✦ Discuss`, and `Beyond the Page`, rotated via Least-Recently-Used (LRU) selection.
  - Added active **off-shelf book discovery** via **OpenLibrary** (configurable in `✦ Compose` alongside a **Focused / Balanced / Adventurous** exploration dial) so Alvor introduces fresh books and authors outside your listed shelf.
- **Quiet Location-Tailored Weather Masthead (ZIP / Postal Code):**
  - Added an understated monochrome morning weather line in the masthead (`City · Temp · Condition · High/Low · Dawn`) powered by zero-permission ZIP/postal geocoding and **Open-Meteo** (`°F` / `°C`), configurable inline from the masthead, in `Tailor`, or in `⚙ Settings`.

### Fixed
- **Damped Upvotes (No More "Upvote as Gospel" Next-Day Cloning):**
  - Replaced unbounded linear tag sums with 14-day exponentially decayed, `tanh`-saturated affinities (`[-3.0, +3.0]`), an immediate narrow-subtopic cool-down when upvoting, asymmetric `👎` exclusions vs. `👍` quality-compass framing, and an insulated daily Spark/Exploration slot.
- **Clean Vote State When Recreating Today's Brief:**
  - Regenerating an edition (`forceRefresh = true`) now archives prior active card vote bindings for that date (and verifies section title continuity) so recreated pages never come pre-populated with old `👍`/`👎` highlights while keeping your *"Why"* history intact.
- **Distinct Masthead Quote vs. Body Text:**
  - Enforced disjoint source allocation and a deterministic post-generation n-gram/author overlap guard (`ensureDistinctMastheadQuote`) so the quote beneath today's date never duplicates quotes or sources in the main sections.

---

## [0.2.2] — 2026-12-06
### Added
- **Transient API Error Recovery (`↻ Try Again` & `↻ Try Fallback Model`):**
  - Classified `HTTP 429` (rate limit / capacity exhausted), `HTTP 503`/`529` (high demand / overloaded), `502`/`504`, and socket timeouts across Gemini, Claude, OpenAI, and OpenRouter into structured `ApiErrorPayload` events.
  - Added inline LivePaper recovery cards in **`✦ Discuss`** (`↻ Try Again` without duplicating the user's message bubble in SQLite, plus `↻ Try Fallback Model` routing to `gemini-3.5-flash-lite`, `claude-haiku-5-5`, `gpt-6-luna`, or `google/gemini-3.5-flash-lite`) and persistent retry actions in the **Morning Edition Generator** status box.
- **Feature Suggestion Capture (`💡 Suggest a Feature`):**
  - Added a distraction-free DC-1 **`💡 Suggest`** modal accessible from both the top utility bar and the `✦ Discuss` drawer header, automatically binding the active `dateKey` and `regionId`.
  - Includes 5 categories, collapsible logged backlog with `○ Open` ↔ `✓ Built` toggles, one-tap **`📋 Copy All as Markdown`**, dual persistence (`filesDir/backlog/feature_requests.json` + Room `AlvorDatabase` v2 `feature_suggestions` via explicit non-destructive `MIGRATION_1_2`), and `.zip` archive export/import support.

### Changed
- **Concise, Deduplicated `Beyond the Page` Distillation (`✦ Distill to Ledger`):**
  - Eliminated duplicate ledger cards when distilling the same section multiple times: entries now key deterministically by `(dateKey, regionId)` (`btp-<dateKey>-<regionId>`), skip redundant LLM calls when no new turns were added, and update in place when follow-up turns are added.
  - Replaced full raw chat transcripts in `Beyond the Page` with a compact 2–3 sentence summary of the exchange (`coreThesis` + `distilledInsight`, plus optional selected passage and margin note).

---

## [0.2.1] — 2026-12-06
### Added
- **Permanent Release Signing Pipeline:** Configured `signingConfigs.release` in `app/build.gradle.kts` (`versionCode = 3`, `versionName = "0.2.1"`) reading environment variables or an untracked `keystore.properties` file outside the repository so every official APK release shares one consistent cryptographic signature for seamless in-place Android upgrades.
- **Automated GitHub Releases CI (`.github/workflows/release.yml`):** Pushing any `v*` tag automatically compiles `assembleRelease`, runs the binary zero-secret audit, and attaches `alvor-<tag>.apk` to a GitHub Release.
- **`CHANGELOG.md`:** Added structured version history for release tracking.

### Changed
- **Strictly Non-Destructive Room Upgrades:** Removed `.fallbackToDestructiveMigration()` from `AlvorDatabase.kt` in favor of explicit `Migration` / `AutoMigration` enforcement with exported Room schemas (`app/schemas/`), ensuring future SQLite schema additions never reset user margin notes, `👍/👎` rationales, or chat threads.

---

## [0.2.0] — 2026-12-06
### Added
- **Multi-Provider BYOK Support (`AiService.kt`):** Added full support for **Anthropic Claude** (`claude-sonnet-5-5`, `claude-opus-5-5`, `claude-fable-5-2`, `claude-haiku-5-5`), **OpenAI** (`gpt-6.2-sol`, `gpt-6.2-astra`, `gpt-6.1-terra`, `gpt-6-luna`), and **OpenRouter / Custom OpenAI-Compatible** endpoints alongside **Google Gemini** (`gemini-3.8-flash`, `gemini-4-hydrogen`, `gemini-4-carbon`, `gemini-3.5-flash-lite`).
- **Per-Provider Encrypted Keystore Vault:** Each provider stores its own AES-256-GCM encrypted API key on-device so users can switch providers in `⚙ Settings` without re-entering keys.
- **Automatic Key Prefix Detection:** Pasting `AIza...`, `sk-ant-...`, `sk-or-...`, or `sk-...` during onboarding automatically selects the matching provider.
- **Live Device Date on Sample Edition:** The welcome Sample edition now displays today's live calendar date in the masthead.

---

## [0.1.0] — 2026-12-05
### Added
- Initial MIT open-source release of **Alvor** for the **Daylight Computer (DC-1)** and Android 10+ devices.
- Neutral offline welcome edition + anytime 4-step tailoring wizard (Morning Art, Reading Streams, Personal Bookshelf with spine photo recognition, and 5-Minute Body & Mind practice).
- **Living Editorial Charter** ("Note to the Editor") and `👍/👎` votes with 1-sentence *"Why"* rationales stored locally in SQLite.
- Explicit **Live Web Search** permission toggle (OFF by default) and portable `.zip` archive export/import (excluding API keys).

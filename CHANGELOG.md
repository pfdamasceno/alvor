# Changelog

All notable changes to **Alvor** (`com.alvor.morning`) are documented in this file.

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

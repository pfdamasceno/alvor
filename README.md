# Alvor (v0.2.1 Beta)

**Alvor** (*Portuguese for "dawn" / "first light"*) is an open-source, minimalist morning monograph for the **Daylight Computer (DC-1)** and Android tablets, released under the **MIT License**.

Designed for calm, distraction-free e-paper and reflective monochrome displays, Alvor composes one quiet edition each morning—pairing visual art, curated reading streams, passages from your personal bookshelf, and a 5-minute physical & mental practice—while adapting its content and layout over time based on your written feedback.

---

## Key Features

- **Calm Neutral Start + 4-Prompt Tailoring (Editable Anytime)**
  - Opens immediately on an offline sample edition (*Hasegawa Tōhaku's Pine Trees*, c. 1595) with zero mandatory sign-up walls.
  - Tailor every part of your morning routine anytime in 4 short prompts (`Tailor` button in the top bar or `⚙ Settings`):
    1. **Morning Art:** Pick from 6 visual styles (*Classical Engravings*, *Ink Wash & Woodblock*, *Minimalist Geometric*, *Comic / Ligne Claire*, *Botanical Illustration*, *Monochrome Photography*), add a custom prompt, and choose between **Museum Archives** (authentic high-resolution Wikimedia Commons scans), **AI Generated** monochrome plates (Gemini Nano Banana / OpenAI Image with museum fallback), or **Auto**.
    2. **Reading Streams:** Select newly posted research papers (arXiv & PubMed), subject news, short book reviews, or deep-dive essays tailored to your topics.
    3. **Personal Bookshelf & Quotes:** List favorite books/authors, choose where daily quotes appear (*Bookshelf section*, *Under today's date*, *Both*, or *Off*), or tap **📷 Attach Photo of Bookshelf** to extract spine titles/authors automatically via multimodal vision across Gemini, Claude, OpenAI, or OpenRouter (the photo is discarded immediately after text extraction).
    4. **5-Minute Body & Mind Practice:** Daily guided practice (*Meditation*, *Yoga / Mobility*, *Calisthenics*, or *Breathwork*) adapted to your notes and equipment.

- **Living Editorial Charter ("Note to the Editor")**
  - Leave free-form notes about the whole edition (for example: *"The header underneath today's date is useless, I'd prefer a quote"* or *"Keep paper summaries under two sentences and put Bookshelf first"*).
  - Notes update a persistent, inspectable **Living Editorial Charter** stored locally in SQLite and drive a flexible layout schema (`mastheadSubhead` mode + reorderable `sections[]`) so tomorrow's edition adapts **without rebuilding the APK**.

- **`👍 / 👎` Votes with 1-Sentence *"Why"* Memory**
  - Tapping `👍` or `👎` on any item opens a short *"Why?"* input stored on-device and injected into future morning synthesis prompts so editorial curation sharpens every day.

- **Explicit Internet Search Permission (Default OFF)**
  - Live Google Search grounding (`googleSearch`) is **OFF by default** and can be toggled on or off anytime in `⚙ Settings`.

- **Multi-Provider Zero-Key-Leakage BYOK Security (New in v0.2)**
  - Bring your own API key from **Google Gemini** (`AIza...`), **Anthropic Claude** (`sk-ant-...`), **OpenAI** (`sk-...`), or **OpenRouter / Custom OpenAI-Compatible** endpoints (`sk-or-...`).
  - Keys are encrypted per-provider on-device with Android Keystore AES-256-GCM (`EncryptedSharedPreferences`), never readable by WebView JavaScript, never passed in URL query strings, excluded from Android cloud backups (`android:allowBackup="false"`), and excluded from `.zip` archive exports.

---

## Quick Build (`alvor.apk`)

Full step-by-step setup instructions for macOS, Linux, Windows, and Android Studio are in **[BUILDING.md](BUILDING.md)**.

If you already have **JDK 17** and the **Android SDK** (`ANDROID_HOME`) installed:

```bash
chmod +x ./gradlew
./gradlew assembleDebug
```

The installable APK is written to:

```text
app/build/outputs/apk/debug/app-debug.apk
```

Install onto a connected Daylight DC-1 or Android device via ADB:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

---

## Documentation Index

- **[BUILDING.md](BUILDING.md)** — Prerequisites, SDK installation, CLI & Android Studio build instructions, release signing, and security verification commands.
- **[ARCHITECTURE.md](ARCHITECTURE.md)** — System architecture, data schemas, Living Editorial Charter mechanics, Gemini API integration, and security boundaries.
- **[CHANGELOG.md](CHANGELOG.md)** — Release history and upgrade notes.
- **[LICENSE](LICENSE)** — MIT License covering the source code, assets configuration, and compiled APK.

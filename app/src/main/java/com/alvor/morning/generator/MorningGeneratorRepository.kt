package com.alvor.morning.generator

import android.content.Context
import android.util.Xml
import com.alvor.morning.ai.AiProviderException
import com.alvor.morning.ai.AiService
import com.alvor.morning.data.AlvorRepository
import com.alvor.morning.model.AlvorFolio
import com.alvor.morning.model.AlvorUserProfile
import com.alvor.morning.model.ApiErrorPayload
import com.alvor.morning.model.EditorialCharter
import com.alvor.morning.model.FolioSection
import com.alvor.morning.model.FolioUserState
import com.alvor.morning.model.MastheadSubhead
import com.alvor.morning.model.MetricItem
import com.alvor.morning.settings.SecureSettingsManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader
import java.net.URLEncoder
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit

data class ResolvedVisualPlate(
    val title: String,
    val subtitle: String,
    val imageUrl: String,
    val sourceBadge: String
)

class MorningGeneratorRepository(
    context: Context,
    private val repo: AlvorRepository,
    private val settings: SecureSettingsManager
) {
    private val aiService = AiService(settings)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .build()

    suspend fun generateDailyFolio(
        requestedDateKey: String,
        forceRefresh: Boolean,
        customDirective: String = "",
        modelOverride: String? = null,
        onStatus: (stage: String, message: String, completedFolioJson: String?) -> Unit
    ): AlvorFolio = withContext(Dispatchers.IO) {
        val dateKey = requestedDateKey.takeIf { Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(it) }
            ?: LocalDate.now().toString()

        if (!forceRefresh) {
            repo.loadFolio(dateKey)?.let { existing ->
                onStatus("complete", "Loaded edition for $dateKey.", repo.json.encodeToString(existing))
                return@withContext existing
            }
        }

        val activeModel = modelOverride?.trim()?.takeIf { it.isNotBlank() } ?: settings.activeModel
        if (!settings.hasApiKey()) {
            throw AiProviderException(
                ApiErrorPayload(
                    code = 401,
                    status = "MISSING_API_KEY",
                    model = activeModel,
                    fallbackModel = settings.fallbackModelForProvider(),
                    isRetryable = false,
                    message = "Please add your ${settings.providerDisplayName()} API key in ⚙ Settings first."
                )
            )
        }

        val profile = repo.loadUserProfile()
        val charter = repo.loadEditorialCharter()

        onStatus("gathering", "Gathering morning sources & artwork for your profile...", null)

        val (arxivItems, pubmedItems, liveWebNotes) = coroutineScope {
            val wantPapers = "papers" in profile.readingFormats || profile.readingFormats.isEmpty()
            val arxivDef = async { if (wantPapers) fetchArxivForTopics(profile.readingTopicsPrompt) else emptyList() }
            val pubmedDef = async { if (wantPapers && looksBiomedical(profile.readingTopicsPrompt)) fetchPubMedForTopics(profile.readingTopicsPrompt) else emptyList() }
            val webDef = async {
                if (settings.allowWebSearch && (profile.readingFormats.any { it in setOf("news", "book_reviews") } || !wantPapers)) {
                    aiService.gatherLiveWebContext(profile.readingTopicsPrompt, profile.readingFormats)
                } else ""
            }
            Triple(arxivDef.await(), pubmedDef.await(), webDef.await())
        }

        onStatus("artwork", "Preparing today's morning visual (${resolveEffectiveArtMode(profile)})...", null)
        val visualPlate = resolveMorningArtwork(dateKey, profile)

        onStatus("composing", "Composing your Alvor edition with ${settings.providerDisplayName()} ($activeModel)...", null)
        val folio = composeFolioWithAi(
            dateKey = dateKey,
            profile = profile,
            charter = charter,
            plate = visualPlate,
            arxivSnippets = arxivItems,
            pubmedSnippets = pubmedItems,
            liveWebNotes = liveWebNotes,
            customDirective = customDirective,
            modelOverride = activeModel
        )

        val saved = repo.saveFolio(folio)
        val outJson = repo.json.encodeToString(saved)
        onStatus("complete", "Edition $dateKey ready.", outJson)
        saved
    }

    private fun resolveEffectiveArtMode(profile: AlvorUserProfile): String {
        return when (profile.artSourceMode) {
            "ai" -> "ai"
            "museum" -> "museum"
            else -> if (profile.artStylePreset in setOf("minimalist", "comic", "custom")) "ai" else "museum"
        }
    }

    private fun resolveMorningArtwork(dateKey: String, profile: AlvorUserProfile): ResolvedVisualPlate {
        val mode = resolveEffectiveArtMode(profile)

        if (mode == "ai") {
            val styleHint = when (profile.artStylePreset) {
                "minimalist" -> "Minimalist Bauhaus & serene Japanese zen geometric composition, clean lines, balanced negative space"
                "comic" -> "Ligne claire / Moebius architectural graphic novel ink illustration, crisp pen-and-ink linework, dramatic morning shadows"
                "ink" -> "Sumi-e monochrome ink wash landscape on textured paper, misty horizon"
                "botanical" -> "Fine copperplate natural history botanical illustration, intricate linework"
                "photography" -> "Fine-art large-format silver gelatin monochrome landscape photograph"
                else -> "Fine art monochrome print illustration"
            }
            val fullVisualPrompt = "${profile.artPrompt.ifBlank { styleHint }} ($styleHint)"
            val generatedPlate = runCatching {
                val bytes = aiService.generateArtworkBytes(fullVisualPrompt)
                val cachedUrl = repo.saveCachedPlateBytes("$dateKey.png", bytes)
                ResolvedVisualPlate(
                    title = profile.artPrompt.take(64).ifBlank { "Morning Study" },
                    subtitle = "Bespoke AI Plate · ${profile.artStylePreset.replaceFirstChar { it.uppercase() }}",
                    imageUrl = cachedUrl,
                    sourceBadge = "AI Generated Plate"
                )
            }.getOrNull()

            if (generatedPlate != null) return generatedPlate
        }

        // Museum Archive Search via Wikimedia Commons (1686px high-res scans)
        val presetQuery = when (profile.artStylePreset) {
            "ink" -> "Hasegawa Tohaku OR Sesshu Toyo OR Hokusai woodblock"
            "botanical" -> "Ernst Haeckel Kunstformen OR Pierre-Joseph Redoute botanical"
            "photography" -> "Ansel Adams National Park monochrome photograph"
            "classical" -> "Albrecht Dürer engraving OR Caspar David Friedrich OR Karl Friedrich Schinkel"
            else -> profile.artPrompt.take(60).ifBlank { "Albrecht Dürer engraving" }
        }
        val queryToRun = if (profile.artPrompt.isNotBlank() && profile.artStylePreset == "custom") {
            profile.artPrompt.take(70)
        } else {
            presetQuery
        }

        runCatching {
            val enc = URLEncoder.encode("filetype:bitmap $queryToRun", "UTF-8")
            val url = "https://commons.wikimedia.org/w/api.php?action=query&generator=search" +
                "&gsrsearch=$enc&gsrnamespace=6&gsrlimit=8&prop=imageinfo&iiprop=url|size|extmetadata&iiurlwidth=1686&format=json"
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "AlvorMorningApp/1.0 (Android; MIT Open Source)")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val pages = json.parseToJsonElement(resp.body?.string().orEmpty())
                        .jsonObject["query"]?.jsonObject?.get("pages")?.jsonObject
                    if (pages != null) {
                        val entries = pages.entries.toList()
                        val startIdx = Math.floorMod(dateKey.hashCode(), entries.size.coerceAtLeast(1))
                        for (offset in entries.indices) {
                            val pageObj = entries[(startIdx + offset) % entries.size].value.jsonObject
                            val rawTitle = pageObj["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
                            val ii = pageObj["imageinfo"]?.jsonArray?.firstOrNull()?.jsonObject ?: continue
                            val w = ii["width"]?.jsonPrimitive?.intOrNull ?: 0
                            if (w < 1000) continue
                            val thumbUrl = ii["thumburl"]?.jsonPrimitive?.contentOrNull
                                ?: ii["url"]?.jsonPrimitive?.contentOrNull ?: continue
                            val ext = ii["extmetadata"]?.jsonObject
                            val cleanTitle = ext?.get("ObjectName")?.jsonObject?.get("value")?.jsonPrimitive?.contentOrNull
                                ?.replace(Regex("<[^>]+>"), "")?.trim()
                                ?.takeIf { it.isNotBlank() && it.length < 110 }
                                ?: rawTitle.removePrefix("File:").substringBeforeLast(".").replace("_", " ").trim()
                            val artistMeta = ext?.get("Artist")?.jsonObject?.get("value")?.jsonPrimitive?.contentOrNull
                                ?.replace(Regex("<[^>]+>"), "")?.replace(Regex("\\s+"), " ")?.trim()
                                ?.takeIf { it.isNotBlank() && it.length < 80 }
                                ?: "Museum Archive"

                            val cached = repo.downloadAndCachePlate(dateKey, thumbUrl) ?: thumbUrl
                            return ResolvedVisualPlate(
                                title = cleanTitle,
                                subtitle = artistMeta,
                                imageUrl = cached,
                                sourceBadge = "Museum Scan"
                            )
                        }
                    }
                }
            }
        }

        // Offline guaranteed bundled high-res museum masterworks
        val bundled = listOf(
            ResolvedVisualPlate(
                title = "Pine Trees (Shōrin-zu byōbu)",
                subtitle = "Hasegawa Tōhaku · c. 1595 · Ink on paper",
                imageUrl = "https://appassets.androidplatform.net/assets/plates/tohaku-pines-1595.jpg",
                sourceBadge = "Museum Scan"
            ),
            ResolvedVisualPlate(
                title = "Gothic Church Behind an Oak Grove with Tombs",
                subtitle = "Karl Friedrich Schinkel · 1810 · Lithograph",
                imageUrl = "https://appassets.androidplatform.net/assets/plates/schinkel-oaks-1810.jpg",
                sourceBadge = "Museum Scan"
            ),
            ResolvedVisualPlate(
                title = "Melencolia I",
                subtitle = "Albrecht Dürer · 1514 · Copperplate engraving",
                imageUrl = "https://appassets.androidplatform.net/assets/plates/durer-melencolia-1514.jpg",
                sourceBadge = "Museum Scan"
            ),
            ResolvedVisualPlate(
                title = "Woman with Spider's Web Between Bare Trees",
                subtitle = "Caspar David Friedrich · 1803 · Woodcut",
                imageUrl = "https://appassets.androidplatform.net/assets/plates/friedrich-spiderweb-1803.jpg",
                sourceBadge = "Museum Scan"
            )
        )
        return bundled[Math.floorMod(dateKey.hashCode(), bundled.size)]
    }

    private fun extractKeywords(raw: String): List<String> {
        val stop = setOf("about", "with", "from", "that", "this", "into", "over", "recent", "newly", "posted", "papers", "news", "reviews", "books", "and", "the", "for")
        return raw.split(Regex("[^A-Za-z0-9\\-]+"))
            .map { it.trim() }
            .filter { it.length >= 3 && it.lowercase() !in stop }
            .take(6)
    }

    private fun looksBiomedical(topics: String): Boolean {
        val lower = topics.lowercase()
        return listOf("med", "clin", "bio", "health", "disease", "neuro", "trial", "genom", "cell", "immun", "ibd", "colitis", "cancer", "longevity", "physiology")
            .any { it in lower }
    }

    private fun fetchArxivForTopics(topicsPrompt: String): List<String> {
        val kws = extractKeywords(topicsPrompt)
        if (kws.isEmpty()) return emptyList()
        val queryExpr = kws.joinToString(" OR ") { "all:\"$it\"" }
        val url = "https://export.arxiv.org/api/query?search_query=${URLEncoder.encode(queryExpr, "UTF-8")}&sortBy=submittedDate&sortOrder=descending&max_results=5"

        return try {
            httpClient.newCall(Request.Builder().url(url).header("User-Agent", "AlvorMorningApp/1.0").build()).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val parser = Xml.newPullParser()
                parser.setInput(StringReader(resp.body?.string() ?: return emptyList()))
                val out = mutableListOf<String>()
                var inEntry = false
                var tag = ""
                var title = ""
                var summary = ""
                var id = ""
                var ev = parser.eventType
                while (ev != XmlPullParser.END_DOCUMENT) {
                    when (ev) {
                        XmlPullParser.START_TAG -> {
                            tag = parser.name
                            if (tag == "entry") { inEntry = true; title = ""; summary = ""; id = "" }
                        }
                        XmlPullParser.TEXT -> if (inEntry) {
                            val t = parser.text?.trim().orEmpty()
                            if (t.isNotEmpty()) {
                                when (tag) {
                                    "id" -> if (id.isEmpty()) id = t
                                    "title" -> title += " $t"
                                    "summary" -> summary += " $t"
                                }
                            }
                        }
                        XmlPullParser.END_TAG -> {
                            if (parser.name == "entry" && inEntry) {
                                inEntry = false
                                out.add("[arXiv ${id.substringAfterLast("/abs/")}] ${title.trim()}\nAbstract: ${summary.trim().take(700)}")
                            }
                            tag = ""
                        }
                    }
                    ev = parser.next()
                }
                out
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun fetchPubMedForTopics(topicsPrompt: String): List<String> {
        val kws = extractKeywords(topicsPrompt)
        if (kws.isEmpty()) return emptyList()
        val term = kws.take(4).joinToString(" OR ") { "$it[Title/Abstract]" }
        val searchUrl = "https://eutils.ncbi.nlm.nih.gov/entrez/eutils/esearch.fcgi?db=pubmed&retmode=json&sort=pub+date&retmax=4&term=${URLEncoder.encode(term, "UTF-8")}"

        return try {
            val pmids = httpClient.newCall(Request.Builder().url(searchUrl).build()).execute().use { r ->
                if (!r.isSuccessful) return emptyList()
                json.parseToJsonElement(r.body?.string().orEmpty())
                    .jsonObject["esearchresult"]?.jsonObject?.get("idlist")?.jsonArray
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
            }
            if (pmids.isEmpty()) return emptyList()
            val fetchUrl = "https://eutils.ncbi.nlm.nih.gov/entrez/eutils/efetch.fcgi?db=pubmed&retmode=xml&id=${pmids.joinToString(",")}"
            httpClient.newCall(Request.Builder().url(fetchUrl).build()).execute().use { r ->
                if (!r.isSuccessful) return emptyList()
                val parser = Xml.newPullParser()
                parser.setInput(StringReader(r.body?.string() ?: return emptyList()))
                val out = mutableListOf<String>()
                var inArt = false
                var tag = ""
                var pmid = ""
                var title = ""
                val abs = mutableListOf<String>()
                var ev = parser.eventType
                while (ev != XmlPullParser.END_DOCUMENT) {
                    when (ev) {
                        XmlPullParser.START_TAG -> {
                            tag = parser.name
                            if (tag == "PubmedArticle") { inArt = true; pmid = ""; title = ""; abs.clear() }
                        }
                        XmlPullParser.TEXT -> if (inArt) {
                            val t = parser.text?.trim().orEmpty()
                            if (t.isNotEmpty()) {
                                when (tag) {
                                    "PMID" -> if (pmid.isEmpty()) pmid = t
                                    "ArticleTitle" -> title += " $t"
                                    "AbstractText" -> abs.add(t)
                                }
                            }
                        }
                        XmlPullParser.END_TAG -> {
                            if (parser.name == "PubmedArticle" && inArt) {
                                inArt = false
                                if (title.isNotBlank()) {
                                    out.add("[PMID:$pmid] ${title.trim()}\nAbstract: ${abs.joinToString(" ").take(700)}")
                                }
                            }
                            tag = ""
                        }
                    }
                    ev = parser.next()
                }
                out
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun composeFolioWithAi(
        dateKey: String,
        profile: AlvorUserProfile,
        charter: EditorialCharter,
        plate: ResolvedVisualPlate,
        arxivSnippets: List<String>,
        pubmedSnippets: List<String>,
        liveWebNotes: String,
        customDirective: String,
        modelOverride: String? = null
    ): AlvorFolio {
        val parsedDate = runCatching { LocalDate.parse(dateKey) }.getOrElse { LocalDate.now() }
        val displayDate = parsedDate.format(DateTimeFormatter.ofPattern("EEEE, MMMM d, yyyy", Locale.US))
        val shortTab = parsedDate.format(DateTimeFormatter.ofPattern("MMM d", Locale.US))

        val topicWeights = repo.computeTopicWeights()
        val recentRationales = repo.getRecentVoteRationales(20)
        val recentEditionNotes = repo.getRecentEditionFeedback(8)

        val rationalesText = if (recentRationales.isEmpty()) {
            "(No section votes recorded yet)"
        } else {
            recentRationales.joinToString("\n") { ev ->
                val icon = if (ev.vote == "up") "THUMBS_UP" else "THUMBS_DOWN"
                "- [$icon] \"${ev.sectionTitle}\" — User's Why: \"${ev.reasonNote.ifBlank { "(no reason text)" }}\""
            }
        }

        val editionNotesText = if (recentEditionNotes.isEmpty()) {
            "(None yet)"
        } else {
            recentEditionNotes.joinToString("\n") { "- [${it.dateKey}] ${it.feedbackText}" }
        }

        val prompt = buildString {
            appendLine("Compose today's calm, zen morning monograph 'Alvor' for $displayDate (dateKey: $dateKey).")
            appendLine("\n=== 1. USER PROFILE (TAILORED PREFERENCES) ===")
            appendLine("- Reading Formats: ${profile.readingFormats.joinToString(", ")}")
            appendLine("- Reading Topics / Interests: ${profile.readingTopicsPrompt}")
            appendLine("- User's Bookshelf: ${profile.bookshelfList.ifBlank { "Thoughtful classics across science, philosophy, craft, and literature" }}")
            appendLine("- Bookshelf Quote Preference: ${profile.bookshelfQuoteStyle}")
            appendLine("- 5-Minute Body & Mind Practice Types: ${profile.bodyPracticeTypes.joinToString(", ")}")
            appendLine("- Body/Practice Notes: ${profile.bodyPracticeNotes}")

            appendLine("\n=== 2. LIVING EDITORIAL CHARTER (OBEY STRICTLY!) ===")
            appendLine("- Masthead Subhead Mode under Date: ${charter.mastheadSubheadMode} ('summary' = calm 1-line preview; 'quote' = verbatim quote + attribution; 'hidden' = visible:false)")
            appendLine("- Preferred Section Order: ${charter.sectionOrder.joinToString(" -> ")}")
            if (charter.structuralRules.isNotEmpty()) {
                appendLine("- Structural & Formatting Rules:\n" + charter.structuralRules.joinToString("\n") { "  * $it" })
            }
            if (charter.selectionRules.isNotEmpty()) {
                appendLine("- Content Selection Rules:\n" + charter.selectionRules.joinToString("\n") { "  * $it" })
            }
            appendLine("- Recent Whole-Edition Feedback Notes:\n$editionNotesText")

            appendLine("\n=== 3. USER THUMBS-UP / THUMBS-DOWN + 'WHY' RATIONALES ===")
            appendLine("Weighted Tags: ${topicWeights.entries.take(15).joinToString(", ") { "${it.key}:${it.value}" }}")
            appendLine(rationalesText)

            if (customDirective.isNotBlank()) {
                appendLine("\n=== 4. SPECIAL FOCUS FOR TODAY ===\n$customDirective")
            }

            appendLine("\n=== 5. TODAY'S RESOLVED VISUAL ARTWORK (MUST MATCH PLATE SECTION!) ===")
            appendLine("Title: ${plate.title} | Credit: ${plate.subtitle} | Source: ${plate.sourceBadge}")

            if (arxivSnippets.isNotEmpty()) {
                appendLine("\n=== FETCHED ARXIV PREPRINTS ===\n${arxivSnippets.joinToString("\n\n")}")
            }
            if (pubmedSnippets.isNotEmpty()) {
                appendLine("\n=== FETCHED PUBMED STUDIES ===\n${pubmedSnippets.joinToString("\n\n")}")
            }
            if (liveWebNotes.isNotBlank()) {
                appendLine("\n=== LIVE GROUNDED WEB RESEARCH ===\n$liveWebNotes")
            }

            appendLine(
                """

                === OUTPUT INSTRUCTIONS ===
                1. Keep the tone serene, clear, unhurried, and intellectually substantive—pleasant to read first thing in the morning.
                2. Every section MUST have a crisp 1–2 sentence `overview` giving the main takeaway upfront so the reader can scan peacefully and choose whether to open the dropdown for `detailParagraphs`, `detailBullets`, and `metrics`.
                3. Include the `plate` section describing the exact resolved artwork ('${plate.title}' — '${plate.subtitle}').
                4. Include 1–2 `reading` sections tailored to the user's formats & topics, a `bookshelf` section (unless bookshelfQuoteStyle == 'off'), and a concrete 5-minute `practice` section (using `detailBullets` for step-by-step cues), ordered according to Preferred Section Order and obeying all Structural Rules in the Editorial Charter!
                """.trimIndent()
            )
        }

        val jsonContractDesc = """
            {
              "mastheadSubhead": {
                "visible": true,
                "mode": "summary | quote | hidden",
                "text": "string",
                "attribution": "optional string"
              },
              "sections": [
                {
                  "kind": "plate | reading | bookshelf | practice",
                  "eyebrow": "string (e.g., I · Morning Visual)",
                  "badge": "optional string",
                  "title": "string",
                  "subtitle": "optional string",
                  "overview": "1-2 sentence morning summary",
                  "quoteAttribution": "optional string",
                  "dropdownLabel": "string (e.g., Read full brief & metrics)",
                  "metrics": [{"label": "string", "value": "string"}],
                  "detailParagraphs": ["paragraph string"],
                  "detailBullets": ["step/bullet string"],
                  "calloutTitle": "optional string",
                  "calloutBody": "optional string",
                  "starterPrompts": ["follow-up question string"],
                  "topicTags": ["tag-string"]
                }
              ]
            }
        """.trimIndent()

        val root = aiService.generateStructuredJson(
            systemPrompt = "You are the calm, discerning morning editor of Alvor. Output strictly valid JSON matching the schema. Zero fluff, zero sycophancy.",
            userPrompt = prompt,
            geminiResponseSchema = buildFolioResponseSchema(),
            jsonContractDescription = jsonContractDesc,
            modelOverride = modelOverride
        )

        val subObj = root["mastheadSubhead"]?.jsonObject
        val masthead = if (charter.mastheadSubheadMode == "hidden") {
            MastheadSubhead(visible = false, mode = "hidden", text = "")
        } else {
            MastheadSubhead(
                visible = subObj?.get("visible")?.jsonPrimitive?.booleanOrNull ?: true,
                mode = subObj?.get("mode")?.jsonPrimitive?.contentOrNull ?: charter.mastheadSubheadMode,
                text = subObj?.get("text")?.jsonPrimitive?.contentOrNull.orEmpty(),
                attribution = subObj?.get("attribution")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            )
        }

        val rawSections = root["sections"]?.jsonArray.orEmpty()
        val builtSections = rawSections.mapIndexedNotNull { idx, el ->
            val o = el.jsonObject
            val kind = o["kind"]?.jsonPrimitive?.contentOrNull ?: "reading"
            val secId = when (kind) {
                "plate" -> "plate-main"
                "bookshelf" -> "bookshelf-main"
                "practice" -> "practice-main"
                else -> "${kind}-${idx + 1}"
            }
            val title = if (kind == "plate") plate.title else (o["title"]?.jsonPrimitive?.contentOrNull ?: return@mapIndexedNotNull null)
            val subtitle = if (kind == "plate") plate.subtitle else o["subtitle"]?.jsonPrimitive?.contentOrNull
            val overview = o["overview"]?.jsonPrimitive?.contentOrNull ?: ""

            FolioSection(
                sectionId = secId,
                kind = kind,
                eyebrow = o["eyebrow"]?.jsonPrimitive?.contentOrNull ?: kind.uppercase(),
                badge = if (kind == "plate") plate.sourceBadge else o["badge"]?.jsonPrimitive?.contentOrNull,
                title = title,
                subtitle = subtitle,
                overview = overview,
                quoteAttribution = o["quoteAttribution"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
                imageUrl = if (kind == "plate") plate.imageUrl else null,
                dropdownLabel = o["dropdownLabel"]?.jsonPrimitive?.contentOrNull?.ifBlank { "Read more" } ?: "Read more",
                metrics = o["metrics"]?.jsonArray?.mapNotNull { m ->
                    val mo = m.jsonObject
                    val l = mo["label"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                    val v = mo["value"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                    MetricItem(l, v)
                }.orEmpty(),
                detailParagraphs = o["detailParagraphs"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty(),
                detailBullets = o["detailBullets"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty(),
                calloutTitle = o["calloutTitle"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
                calloutBody = o["calloutBody"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
                starterPrompts = o["starterPrompts"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty(),
                topicTags = o["topicTags"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
            )
        }

        // Guarantee plate image attachment even if model omitted kind=="plate"
        val finalSections = if (builtSections.any { it.kind == "plate" }) {
            builtSections
        } else {
            listOf(
                FolioSection(
                    sectionId = "plate-main",
                    kind = "plate",
                    eyebrow = "Morning Visual",
                    badge = plate.sourceBadge,
                    title = plate.title,
                    subtitle = plate.subtitle,
                    overview = "Take a quiet moment with today's visual study before reading.",
                    imageUrl = plate.imageUrl,
                    dropdownLabel = "Open 1:1 loupe & notes"
                )
            ) + builtSections
        }

        return AlvorFolio(
            dateKey = dateKey,
            displayDate = displayDate,
            editionLabel = "Alvor · $shortTab",
            shortTabLabel = shortTab,
            isWelcomeSample = false,
            mastheadSubhead = masthead,
            sections = finalSections,
            userState = FolioUserState(),
            beyondThePage = emptyList()
        )
    }

    private fun buildFolioResponseSchema() = buildJsonObject {
        put("type", "OBJECT")
        putJsonObject("properties") {
            putJsonObject("mastheadSubhead") {
                put("type", "OBJECT")
                putJsonObject("properties") {
                    putJsonObject("visible") { put("type", "BOOLEAN") }
                    putJsonObject("mode") { put("type", "STRING") }
                    putJsonObject("text") { put("type", "STRING") }
                    putJsonObject("attribution") { put("type", "STRING") }
                }
                putJsonArray("required") {
                    listOf("visible", "mode", "text").forEach { add(JsonPrimitive(it)) }
                }
            }
            putJsonObject("sections") {
                put("type", "ARRAY")
                putJsonObject("items") {
                    put("type", "OBJECT")
                    putJsonObject("properties") {
                        putJsonObject("kind") { put("type", "STRING") }
                        putJsonObject("eyebrow") { put("type", "STRING") }
                        putJsonObject("badge") { put("type", "STRING") }
                        putJsonObject("title") { put("type", "STRING") }
                        putJsonObject("subtitle") { put("type", "STRING") }
                        putJsonObject("overview") { put("type", "STRING") }
                        putJsonObject("quoteAttribution") { put("type", "STRING") }
                        putJsonObject("dropdownLabel") { put("type", "STRING") }
                        putJsonObject("metrics") {
                            put("type", "ARRAY")
                            putJsonObject("items") {
                                put("type", "OBJECT")
                                putJsonObject("properties") {
                                    putJsonObject("label") { put("type", "STRING") }
                                    putJsonObject("value") { put("type", "STRING") }
                                }
                                putJsonArray("required") {
                                    add(JsonPrimitive("label"))
                                    add(JsonPrimitive("value"))
                                }
                            }
                        }
                        putJsonObject("detailParagraphs") {
                            put("type", "ARRAY")
                            putJsonObject("items") { put("type", "STRING") }
                        }
                        putJsonObject("detailBullets") {
                            put("type", "ARRAY")
                            putJsonObject("items") { put("type", "STRING") }
                        }
                        putJsonObject("calloutTitle") { put("type", "STRING") }
                        putJsonObject("calloutBody") { put("type", "STRING") }
                        putJsonObject("starterPrompts") {
                            put("type", "ARRAY")
                            putJsonObject("items") { put("type", "STRING") }
                        }
                        putJsonObject("topicTags") {
                            put("type", "ARRAY")
                            putJsonObject("items") { put("type", "STRING") }
                        }
                    }
                    putJsonArray("required") {
                        listOf("kind", "eyebrow", "title", "overview", "dropdownLabel", "detailParagraphs", "detailBullets", "starterPrompts", "topicTags")
                            .forEach { add(JsonPrimitive(it)) }
                    }
                }
            }
        }
        putJsonArray("required") {
            add(JsonPrimitive("mastheadSubhead"))
            add(JsonPrimitive("sections"))
        }
    }
}

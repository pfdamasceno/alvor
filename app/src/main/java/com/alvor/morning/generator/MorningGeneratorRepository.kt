package com.alvor.morning.generator

import android.content.Context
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
import com.alvor.morning.model.SparkSeed
import com.alvor.morning.model.WeatherSnapshot
import com.alvor.morning.settings.SecureSettingsManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

data class ResolvedVisualPlate(
    val title: String,
    val subtitle: String,
    val imageUrl: String,
    val sourceBadge: String,
    val canonicalKey: String = "",
    val artistName: String = ""
)

class MorningGeneratorRepository(
    context: Context,
    private val repo: AlvorRepository,
    private val settings: SecureSettingsManager
) {
    private val aiService = AiService(settings)
    private val discovery = MorningDiscoveryService(repo)

    fun fetchCurrentWeather(forceRefresh: Boolean = false): WeatherSnapshot? {
        val profile = repo.loadUserProfile()
        return discovery.fetchMorningWeather(profile, forceRefresh = forceRefresh)
    }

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

        repo.ensureWelcomeSeedInstalled()
        val profile = repo.loadUserProfile()
        val charter = repo.loadEditorialCharter()

        // Zero-token Kotlin filtering sets from Exposure Ledger (excludes all previously covered items!)
        val seenArticleKeys = repo.getSeenKeysForKind("article")
        val seenArticleTitles = repo.getSeenNormalizedArticleTitles()
        val seenBookKeys = repo.getSeenKeysForKind("book")
        val recentBookAuthorsCooldown = repo.getCreatorsOnCooldown("book", 10)
        val sparkTopicSeed = repo.pickDailyCuriositySpark(dateKey)
        val sparkTopicStrings = repo.listSparkSeeds()
            .filter { it.kind in setOf("topic", "colloquy") && it.status == "Active" }
            .map { "${it.title} ${it.creatorOrContext}".trim() }

        val clauses = discovery.splitIntoTopicClauses(profile.readingTopicsPrompt, sparkTopicStrings)
        // Include nanoTime jitter on forceRefresh so recreating today's brief pulls genuinely fresh items!
        val daySeed = Math.abs(
            (dateKey + ":" + (if (forceRefresh) System.nanoTime().toString().takeLast(4) else "0")).hashCode()
        )

        onStatus("gathering", "Discovering unseen papers, books, weather & visual archives...", null)

        data class GatheredSources(
            val arxiv: List<DiscoveredPaper>,
            val pubmed: List<DiscoveredPaper>,
            val openalex: List<DiscoveredPaper>,
            val offShelfBooks: List<OffShelfBookCandidate>,
            val liveWebNotes: String,
            val weather: WeatherSnapshot?
        )

        val gathered = coroutineScope {
            val wantPapers = "papers" in profile.readingFormats || profile.readingFormats.isEmpty()
            val arxivDef = async {
                if (wantPapers) discovery.fetchFreshArxivPapers(clauses, daySeed, seenArticleKeys, seenArticleTitles)
                else emptyList()
            }
            val pubmedDef = async {
                if (wantPapers && clauses.any { MorningDiscoveryService.looksBiomedical(it) }) {
                    discovery.fetchFreshPubMedPapers(clauses, daySeed, seenArticleKeys, seenArticleTitles)
                } else emptyList()
            }
            val openAlexDef = async {
                discovery.fetchFreshOpenAlexWorks(clauses, daySeed, seenArticleKeys, seenArticleTitles)
            }
            val offShelfDef = async {
                if (profile.reachOutsideBookshelf) {
                    discovery.discoverOffShelfBooks(clauses, profile.bookshelfList, daySeed, seenBookKeys, recentBookAuthorsCooldown)
                } else emptyList()
            }
            val webDef = async {
                if (settings.allowWebSearch && (profile.readingFormats.any { it in setOf("news", "book_reviews") } || !wantPapers)) {
                    aiService.gatherLiveWebContext(profile.readingTopicsPrompt, profile.readingFormats)
                } else ""
            }
            val weatherDef = async {
                discovery.fetchMorningWeather(profile, forceRefresh = false)
            }
            GatheredSources(
                arxiv = arxivDef.await(),
                pubmed = pubmedDef.await(),
                openalex = openAlexDef.await(),
                offShelfBooks = offShelfDef.await(),
                liveWebNotes = webDef.await(),
                weather = weatherDef.await()
            )
        }

        onStatus("artwork", "Selecting an unseen morning visual (${resolveEffectiveArtMode(profile)})...", null)
        val visualPlate = resolveMorningArtwork(dateKey, profile, daySeed)

        // Decide today's book anchor (LRU shelf/Spark book vs. reaching outside the user's shelf!)
        val lruBookAnchor = repo.pickLeastRecentlyUsedBookAnchor(dateKey, profile.bookshelfList, recentBookAuthorsCooldown)
        val shouldReachOffShelfToday = when {
            !profile.reachOutsideBookshelf && lruBookAnchor != null -> false
            lruBookAnchor == null -> true
            profile.explorationMode == "adventurous" -> (daySeed % 4 != 0) // ~75% off-shelf
            profile.explorationMode == "focused" -> (daySeed % 3 == 0)     // ~33% off-shelf
            else -> (daySeed % 2 == 0)                                     // ~50% off-shelf (balanced)
        }

        onStatus("composing", "Composing your Alvor edition with ${settings.providerDisplayName()} ($activeModel)...", null)
        val folio = composeFolioWithAi(
            dateKey = dateKey,
            daySeed = daySeed,
            profile = profile,
            charter = charter,
            plate = visualPlate,
            weather = gathered.weather,
            arxivPapers = gathered.arxiv,
            pubmedPapers = gathered.pubmed,
            openAlexPapers = gathered.openalex,
            offShelfCandidates = gathered.offShelfBooks,
            lruBookAnchor = lruBookAnchor,
            reachOffShelfToday = shouldReachOffShelfToday,
            sparkTopicSeed = sparkTopicSeed,
            liveWebNotes = gathered.liveWebNotes,
            customDirective = customDirective,
            modelOverride = activeModel
        )

        // Fix for "recreating the page keeps the upvotes": archive prior active votes for dateKey
        // BEFORE persisting the newly recreated folio so cards start clean while preserving "Why" history!
        if (forceRefresh) {
            repo.detachVotesForRegeneratedEdition(dateKey)
        }

        // Advance Spark Ledger LRU pointers for whichever seeds anchored today's edition
        if (!shouldReachOffShelfToday && lruBookAnchor != null && lruBookAnchor.sourceOrigin != "shelf") {
            repo.markSparkSeedUsed(lruBookAnchor.id, dateKey)
        }
        if (sparkTopicSeed != null) {
            repo.markSparkSeedUsed(sparkTopicSeed.id, dateKey)
        }

        val saved = repo.saveNewlyGeneratedFolio(folio)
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

    private fun resolveMorningArtwork(dateKey: String, profile: AlvorUserProfile, daySeed: Int): ResolvedVisualPlate {
        val mode = resolveEffectiveArtMode(profile)
        val seenImageKeys = repo.getSeenKeysForKind("image")
        val recentArtistsCooldown = repo.getCreatorsOnCooldown("image", 8)

        if (mode == "ai") {
            val compositionalLenses = listOf(
                "distant misty mountain & water horizon with wide quiet sky",
                "intimate architectural courtyard, colonnade & morning shadow geometry",
                "close natural-history study of leaves, seedpods, or coastal rock strata",
                "elevated topographic perspective over winding paths and timber structures",
                "quiet scholar's window overlooking bare winter branches in morning light",
                "balanced geometric forms, circles, and horizon lines in crisp chiaroscuro",
                "stone bridge, pine boughs, and rippling reflection in calm stillness",
                "observatory instruments, astrolabe geometry, and crisp burin hatching"
            )
            val chosenLens = compositionalLenses[daySeed % compositionalLenses.size]
            val recentAiSubjects = repo.listExposureHistory()
                .filter { it.kind == "image" && it.dateKey != dateKey }
                .take(8)
                .map { it.titleOrPreview }
                .filter { it.isNotBlank() }

            val styleHint = when (profile.artStylePreset) {
                "minimalist" -> "Minimalist Bauhaus & serene Japanese zen geometric composition, clean lines, balanced negative space"
                "comic" -> "Ligne claire / Moebius architectural graphic novel ink illustration, crisp pen-and-ink linework, dramatic morning shadows"
                "ink" -> "Sumi-e monochrome ink wash landscape on textured paper"
                "botanical" -> "Fine copperplate natural history botanical illustration, intricate linework"
                "photography" -> "Fine-art large-format silver gelatin monochrome photograph"
                else -> "Fine art monochrome print illustration"
            }
            val avoidClause = if (recentAiSubjects.isNotEmpty()) {
                " Avoid repeating these recent compositions: ${recentAiSubjects.joinToString("; ")}."
            } else ""
            val fullVisualPrompt = "${profile.artPrompt.ifBlank { styleHint }}. Today's compositional focus: $chosenLens. ($styleHint).$avoidClause"

            val generatedPlate = runCatching {
                val bytes = aiService.generateArtworkBytes(fullVisualPrompt)
                val cacheSlug = "$dateKey-ai-${daySeed % 10000}"
                val cachedUrl = repo.saveCachedPlateBytes("$cacheSlug.png", bytes)
                ResolvedVisualPlate(
                    title = chosenLens.replaceFirstChar { it.uppercase() }.take(68),
                    subtitle = "Bespoke AI Plate · ${profile.artStylePreset.replaceFirstChar { it.uppercase() }}",
                    imageUrl = cachedUrl,
                    sourceBadge = "AI Generated Plate",
                    canonicalKey = "ai:$cacheSlug",
                    artistName = "AI Plate"
                )
            }.getOrNull()

            if (generatedPlate != null) return generatedPlate
        }

        // Multi-Archive Live Museum Discovery (ArtIC IIIF + Met + Wikimedia x40 with Exposure Ledger filtering)
        discovery.discoverFreshMuseumPlate(dateKey, profile, seenImageKeys, recentArtistsCooldown)?.let {
            return it
        }

        // Offline guaranteed bundled high-res museum masterworks (preferring unseen plates first!)
        val bundled = listOf(
            ResolvedVisualPlate(
                title = "Pine Trees (Shōrin-zu byōbu)",
                subtitle = "Hasegawa Tōhaku · c. 1595 · Ink on paper",
                imageUrl = "https://appassets.androidplatform.net/assets/plates/tohaku-pines-1595.jpg",
                sourceBadge = "Museum Scan",
                canonicalKey = "bundled:tohaku-pines-1595",
                artistName = "Hasegawa Tōhaku"
            ),
            ResolvedVisualPlate(
                title = "Gothic Church Behind an Oak Grove with Tombs",
                subtitle = "Karl Friedrich Schinkel · 1810 · Lithograph",
                imageUrl = "https://appassets.androidplatform.net/assets/plates/schinkel-oaks-1810.jpg",
                sourceBadge = "Museum Scan",
                canonicalKey = "bundled:schinkel-oaks-1810",
                artistName = "Karl Friedrich Schinkel"
            ),
            ResolvedVisualPlate(
                title = "Melencolia I",
                subtitle = "Albrecht Dürer · 1514 · Copperplate engraving",
                imageUrl = "https://appassets.androidplatform.net/assets/plates/durer-melencolia-1514.jpg",
                sourceBadge = "Museum Scan",
                canonicalKey = "bundled:durer-melencolia-1514",
                artistName = "Albrecht Dürer"
            ),
            ResolvedVisualPlate(
                title = "Woman with Spider's Web Between Bare Trees",
                subtitle = "Caspar David Friedrich · 1803 · Woodcut",
                imageUrl = "https://appassets.androidplatform.net/assets/plates/friedrich-spiderweb-1803.jpg",
                sourceBadge = "Museum Scan",
                canonicalKey = "bundled:friedrich-spiderweb-1803",
                artistName = "Caspar David Friedrich"
            ),
            ResolvedVisualPlate(
                title = "The Abbey in the Oakwood",
                subtitle = "Caspar David Friedrich · 1809–1810 · Alte Nationalgalerie",
                imageUrl = "https://appassets.androidplatform.net/assets/plates/friedrich-abbey-1810.jpg",
                sourceBadge = "Museum Scan",
                canonicalKey = "bundled:friedrich-abbey-1810",
                artistName = "Caspar David Friedrich"
            )
        )
        val unseenBundled = bundled.filter {
            it.canonicalKey !in seenImageKeys && MorningDiscoveryService.normalizeKey(it.title) !in seenImageKeys
        }
        val pool = unseenBundled.ifEmpty { bundled }
        return pool[Math.floorMod(daySeed, pool.size)]
    }

    private fun composeFolioWithAi(
        dateKey: String,
        daySeed: Int,
        profile: AlvorUserProfile,
        charter: EditorialCharter,
        plate: ResolvedVisualPlate,
        weather: WeatherSnapshot?,
        arxivPapers: List<DiscoveredPaper>,
        pubmedPapers: List<DiscoveredPaper>,
        openAlexPapers: List<DiscoveredPaper>,
        offShelfCandidates: List<OffShelfBookCandidate>,
        lruBookAnchor: SparkSeed?,
        reachOffShelfToday: Boolean,
        sparkTopicSeed: SparkSeed?,
        liveWebNotes: String,
        customDirective: String,
        modelOverride: String? = null
    ): AlvorFolio {
        val parsedDate = runCatching { LocalDate.parse(dateKey) }.getOrElse { LocalDate.now() }
        val displayDate = parsedDate.format(DateTimeFormatter.ofPattern("EEEE, MMMM d, yyyy", Locale.US))
        val shortTab = parsedDate.format(DateTimeFormatter.ofPattern("MMM d", Locale.US))

        val dampedAffinities = repo.computeDampedTopicAffinities(parsedDate)
        val recentVotes = repo.getRecentVoteRationales(18)
        val recentEditionNotes = repo.getRecentEditionFeedback(8)
        val compactExposureDigest = repo.buildCompactPromptExposureDigest(excludeDateKey = dateKey)

        // Separate 👎 (hard quality/noise exclusions) from 👍 (editorial quality compass ONLY, stripped of titles so LLM doesn't clone topics!)
        val negativeExclusions = recentVotes.filter { it.vote == "down" }.take(10)
        val positiveQualityNotes = recentVotes.filter { it.vote == "up" && it.reasonNote.isNotBlank() }.take(8)

        val exclusionsText = if (negativeExclusions.isEmpty()) {
            "(No negative exclusions recorded yet)"
        } else {
            negativeExclusions.joinToString("\n") { ev ->
                "- AVOID: \"${ev.sectionTitle}\" — User's Why: \"${ev.reasonNote.ifBlank { "skip similar angle" }}\""
            }
        }

        val qualityCompassText = if (positiveQualityNotes.isEmpty()) {
            "(Default: concrete mechanisms, quantitative clarity, primary sources, zero hype)"
        } else {
            positiveQualityNotes.joinToString("\n") { ev ->
                "- Quality/style appreciated: \"${ev.reasonNote}\" (NOTE: apply this *caliber of explanation* to NEW subjects—do NOT repeat '${ev.sectionTitle}'!)"
            }
        }

        val editionNotesText = if (recentEditionNotes.isEmpty()) {
            "(None yet)"
        } else {
            recentEditionNotes.joinToString("\n") { "- [${it.dateKey}] ${it.feedbackText}" }
        }

        val bookDirectionBlock = if (reachOffShelfToday) {
            buildString {
                appendLine("MODE FOR TODAY'S BOOKSHELF SECTION: **REACH OUTSIDE THE USER'S SHELF (OFF-SHELF DISCOVERY)**")
                appendLine("- Do NOT pick a book from the user's existing bookshelf list today! Instead, introduce a real, substantive, lesser-repeated book & authentic passage from OUTSIDE their shelf that connects thoughtfully to their intellectual world.")
                appendLine("- Set `isOffShelfDiscovery: true` on the `bookshelf` section.")
                if (offShelfCandidates.isNotEmpty()) {
                    appendLine("- Live Unseen OpenLibrary Candidates (you may pick one of these or another real, verifiable off-shelf book not in the Exposure Ledger):")
                    offShelfCandidates.forEach { c ->
                        appendLine("  * ${c.title} — ${c.author}${if (c.year.isNotBlank()) " (${c.year})" else ""}${if (c.subjectHint.isNotBlank()) " [${c.subjectHint}]" else ""}")
                    }
                }
            }
        } else if (lruBookAnchor != null) {
            buildString {
                appendLine("MODE FOR TODAY'S BOOKSHELF SECTION: **LEAST-RECENTLY-VISITED BOOK ANCHOR**")
                appendLine("- Today's rotated book anchor: **${lruBookAnchor.title}**${if (lruBookAnchor.creatorOrContext.isNotBlank()) " (${lruBookAnchor.creatorOrContext})" else ""} [Origin: ${lruBookAnchor.sourceOrigin}]")
                appendLine("- Choose a specific, substantive mid-book passage or conceptual observation from this work (avoid the #1 most over-quoted cliché line), OR bridge it directly to a complementary idea outside the shelf.")
                appendLine("- Set `isOffShelfDiscovery: ${lruBookAnchor.sourceOrigin == "discovery"}` on the `bookshelf` section.")
            }
        } else {
            "Select a distinctive, non-cliché real book and accurate passage outside recently used works (`isOffShelfDiscovery: true`)."
        }

        val explorationInstruction = when (profile.explorationMode) {
            "adventurous" -> "ADVENTUROUS (High Serendipity): Include 1 reading section from a fresh facet of the user's topics and 1 bold interdisciplinary Spark reading section from an unexpected adjacent field."
            "focused" -> "FOCUSED (Rotated Depth): Keep reading sections tightly anchored to rotating, previously uncovered sub-clauses of the user's topics."
            else -> "BALANCED (Core + Spark Exploration): Include 1 Core reading section from an unseen paper/development in the user's profile AND 1 Spark / Exploration reading section that stretches into a fresh angle or Spark seed—explicitly insulated from past upvote weights."
        }

        val prompt = buildString {
            appendLine("Compose today's calm, zen morning monograph 'Alvor' for $displayDate (dateKey: $dateKey).")

            appendLine("\n=== 1. USER PROFILE & EXPLORATION DIAL ===")
            appendLine("- Reading Formats: ${profile.readingFormats.joinToString(", ")}")
            appendLine("- Reading Topics / Interests: ${profile.readingTopicsPrompt}")
            appendLine("- Exploration Mode: $explorationInstruction")
            if (sparkTopicSeed != null) {
                appendLine("- Today's Active Spark Seed (from Spark Ledger): \"${sparkTopicSeed.title}\"${if (sparkTopicSeed.creatorOrContext.isNotBlank()) " — ${sparkTopicSeed.creatorOrContext}" else ""}")
            }
            appendLine("- Bookshelf Quote Placement: ${profile.bookshelfQuoteStyle}")
            appendLine("- 5-Minute Body & Mind Practice Types: ${profile.bodyPracticeTypes.joinToString(", ")}")
            appendLine("- Body/Practice Notes: ${profile.bodyPracticeNotes}")

            appendLine("\n=== 2. TODAY'S BOOKSHELF & QUOTE SOURCE ALLOCATION (STRICT ANTI-DUPLICATION!) ===")
            appendLine(bookDirectionBlock.trim())
            appendLine("CRITICAL MASTHEAD QUOTE SEPARATION RULE:")
            appendLine("- If `mastheadSubhead.mode` is `'quote'`, the quote below today's date MUST come from a **COMPLETELY DIFFERENT author, DIFFERENT book/work, and DIFFERENT tradition** than the `bookshelf` section and all `reading` sections!")
            appendLine("- NEVER repeat or paraphrase the `mastheadSubhead` quote anywhere in `sections[]`.")

            appendLine("\n=== 3. EXPOSURE LEDGER — DO NOT REPEAT PAST IMAGES, QUOTES, BOOKS, OR ARTICLES ===")
            appendLine(compactExposureDigest)

            appendLine("\n=== 4. LIVING EDITORIAL CHARTER (OBEY STRICTLY) ===")
            appendLine("- Masthead Subhead Mode under Date: ${charter.mastheadSubheadMode} ('summary' = calm 1-line preview; 'quote' = verbatim quote + attribution from an independent source; 'hidden' = visible:false)")
            appendLine("- Preferred Section Order: ${charter.sectionOrder.joinToString(" -> ")}")
            if (charter.structuralRules.isNotEmpty()) {
                appendLine("- Structural & Formatting Rules:\n" + charter.structuralRules.joinToString("\n") { "  * $it" })
            }
            if (charter.selectionRules.isNotEmpty()) {
                appendLine("- Content Selection Rules:\n" + charter.selectionRules.joinToString("\n") { "  * $it" })
            }
            appendLine("- Recent Whole-Edition Feedback Notes:\n$editionNotesText")

            appendLine("\n=== 5. DAMPED TASTE PRIORS & QUALITY GUARDRAILS (DO NOT TREAT UPVOTES AS GOSPEL!) ===")
            appendLine("Decayed Tag Affinities [-3.0..+3.0]: ${dampedAffinities.entries.take(14).joinToString(", ") { "${it.key}:${it.value}" }}")
            appendLine("Hard Exclusions from 👎:\n$exclusionsText")
            appendLine("Editorial Quality Compass from 👍 (apply style/rigor to NEW topics, never clone old topics):\n$qualityCompassText")

            if (customDirective.isNotBlank()) {
                appendLine("\n=== 6. SPECIAL USER DIRECTIVE FOR TODAY ===\n$customDirective")
            }

            appendLine("\n=== 7. TODAY'S RESOLVED VISUAL ARTWORK (MUST MATCH PLATE SECTION) ===")
            appendLine("Title: ${plate.title} | Credit: ${plate.subtitle} | Source: ${plate.sourceBadge}")

            if (arxivPapers.isNotEmpty()) {
                appendLine("\n=== FRESH UNSEEN ARXIV PREPRINTS ===\n${arxivPapers.joinToString("\n\n") { it.snippet }}")
            }
            if (pubmedPapers.isNotEmpty()) {
                appendLine("\n=== FRESH UNSEEN PUBMED STUDIES ===\n${pubmedPapers.joinToString("\n\n") { it.snippet }}")
            }
            if (openAlexPapers.isNotEmpty()) {
                appendLine("\n=== FRESH UNSEEN INTERDISCIPLINARY SCHOLARSHIP (OPENALEX) ===\n${openAlexPapers.joinToString("\n\n") { it.snippet }}")
            }
            if (liveWebNotes.isNotBlank()) {
                appendLine("\n=== LIVE GROUNDED WEB RESEARCH ===\n$liveWebNotes")
            }

            appendLine(
                """

                === OUTPUT INSTRUCTIONS ===
                1. Keep the tone serene, clear, unhurried, and intellectually substantive—pleasant to read first thing in the morning.
                2. Keep every section crisp and unhurried: `overview` MUST be a tight 1–2 sentence hook (under 40 words) so the reader can scan peacefully and tap to expand `detailParagraphs`, `detailBullets` (3 concise scannable bullets), and `metrics` only when curiosity sparks.
                3. Include the `plate` section describing the exact resolved artwork ('${plate.title}' — '${plate.subtitle}').
                4. Include 2 distinct `reading` sections (1 Core unseen paper/brief + 1 Spark/Exploration piece covering a fresh angle), 1 `bookshelf` section (unless bookshelfQuoteStyle == 'off'), and 1 concrete 5-minute `practice` section (varying the specific physical/breath sequence from day to day), ordered according to Preferred Section Order.
                5. Verify zero overlap between `mastheadSubhead` and any quote, book, or author in `sections[]`.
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
                  "overview": "1-2 sentence morning summary (or verbatim quote for bookshelf)",
                  "quoteAttribution": "optional string",
                  "isOffShelfDiscovery": false,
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
            systemPrompt = "You are the calm, discerning morning editor of Alvor. Prioritize intellectual variety, genuine discovery, and zero repetition across days. Output strictly valid JSON matching the schema.",
            userPrompt = prompt,
            geminiResponseSchema = buildFolioResponseSchema(),
            jsonContractDescription = jsonContractDesc,
            modelOverride = modelOverride
        )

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
            val isOffShelf = if (kind == "bookshelf") {
                o["isOffShelfDiscovery"]?.jsonPrimitive?.booleanOrNull ?: reachOffShelfToday
            } else false
            val rawBadge = o["badge"]?.jsonPrimitive?.contentOrNull
            val effectiveBadge = when {
                kind == "plate" -> plate.sourceBadge
                kind == "bookshelf" && isOffShelf && rawBadge.isNullOrBlank() -> "Off-Shelf Discovery"
                else -> rawBadge
            }

            FolioSection(
                sectionId = secId,
                kind = kind,
                eyebrow = o["eyebrow"]?.jsonPrimitive?.contentOrNull ?: kind.uppercase(),
                badge = effectiveBadge,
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
                topicTags = o["topicTags"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty(),
                isOffShelfDiscovery = isOffShelf
            )
        }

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

        // Deterministic post-generation guard: ensure `mastheadSubhead` NEVER duplicates any quote,
        // passage, book, or author in `finalSections` OR in `exposure_history`!
        val subObj = root["mastheadSubhead"]?.jsonObject
        val rawMasthead = if (charter.mastheadSubheadMode == "hidden") {
            MastheadSubhead(visible = false, mode = "hidden", text = "")
        } else {
            MastheadSubhead(
                visible = subObj?.get("visible")?.jsonPrimitive?.booleanOrNull ?: true,
                mode = subObj?.get("mode")?.jsonPrimitive?.contentOrNull ?: charter.mastheadSubheadMode,
                text = subObj?.get("text")?.jsonPrimitive?.contentOrNull.orEmpty(),
                attribution = subObj?.get("attribution")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            )
        }

        val bodyCorpus = finalSections.joinToString("\n") { s ->
            listOfNotNull(
                s.title,
                s.subtitle,
                s.overview,
                s.quoteAttribution,
                s.calloutBody,
                s.detailParagraphs.joinToString(" "),
                s.detailBullets.joinToString(" ")
            ).joinToString(" ")
        }
        val bodyAuthorsAndBooks = finalSections.flatMap { s ->
            listOfNotNull(s.title, s.subtitle, s.quoteAttribution)
                .flatMap { it.split(Regex("[,—\\-·()]")) }
                .map { MorningDiscoveryService.normalizeKey(it) }
                .filter { it.length >= 5 }
        }.toSet()
        val seenQuoteKeys = repo.getSeenKeysForKind("quote")

        val verifiedMasthead = discovery.ensureDistinctMastheadQuote(
            candidate = rawMasthead,
            bodyTextCorpus = bodyCorpus,
            bodyAuthorsAndBooks = bodyAuthorsAndBooks,
            seenQuoteKeys = seenQuoteKeys,
            daySeed = daySeed
        )

        return AlvorFolio(
            dateKey = dateKey,
            displayDate = displayDate,
            editionLabel = "Alvor · $shortTab",
            shortTabLabel = shortTab,
            isWelcomeSample = false,
            weatherSummary = weather,
            mastheadSubhead = verifiedMasthead,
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
                        putJsonObject("isOffShelfDiscovery") { put("type", "BOOLEAN") }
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

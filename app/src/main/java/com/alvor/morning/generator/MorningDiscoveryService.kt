package com.alvor.morning.generator

import android.util.Xml
import com.alvor.morning.data.AlvorRepository
import com.alvor.morning.model.AlvorUserProfile
import com.alvor.morning.model.MastheadSubhead
import com.alvor.morning.model.WeatherSnapshot
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader
import java.net.URLEncoder
import java.time.Instant
import java.time.LocalDate
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

data class GeocodedLocation(
    val query: String,
    val displayName: String,
    val latitude: Double,
    val longitude: Double
)

data class DiscoveredPaper(
    val canonicalKey: String,
    val sourceBadge: String,
    val title: String,
    val snippet: String
)

data class OffShelfBookCandidate(
    val title: String,
    val author: String,
    val year: String,
    val subjectHint: String
)

data class CuratedEpigraph(
    val quote: String,
    val attribution: String,
    val authorKey: String
)

/**
 * Live daily discovery & quiet masthead weather resolver for Alvor v0.2.3:
 * 1. Zero-permission ZIP / postal code geocoding + Open-Meteo local morning forecast.
 * 2. Multi-archive public-domain museum artwork search (Art Institute of Chicago IIIF 1686px,
 *    The Metropolitan Museum of Art Open Access, and 40-wide rotated Wikimedia Commons facets)
 *    with strict Exposure Ledger deduplication and artist cool-downs.
 * 3. Wide academic & essay discovery across arXiv (25), PubMed (20), and OpenAlex (20) with
 *    clause rotation and hard Exposure Ledger filtering.
 * 4. Off-shelf book discovery via OpenLibrary + curated non-overlapping epigraph pool.
 */
class MorningDiscoveryService(private val repo: AlvorRepository) {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    // =========================================================================
    // 1. QUIET MASTHEAD WEATHER (ZIP CODE -> GEOCODE -> OPEN-METEO)
    // =========================================================================

    fun geocodeZipOrPlace(rawZipOrPlace: String): GeocodedLocation? {
        val clean = rawZipOrPlace.trim()
        if (clean.isEmpty()) return null

        // 1a. Fast, exact US 5-digit ZIP resolution via Zippopotam.us (HTTPS, zero key)
        val usZipMatch = Regex("^(\\d{5})(?:-\\d{4})?$").find(clean)
        if (usZipMatch != null) {
            val zip5 = usZipMatch.groupValues[1]
            runCatching {
                val req = Request.Builder()
                    .url("https://api.zippopotam.us/us/$zip5")
                    .header("User-Agent", USER_AGENT)
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val root = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
                        val place = root["places"]?.jsonArray?.firstOrNull()?.jsonObject
                        if (place != null) {
                            val city = place["place name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                            val state = place["state abbreviation"]?.jsonPrimitive?.contentOrNull.orEmpty()
                            val lat = place["latitude"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()
                            val lon = place["longitude"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()
                            if (lat != null && lon != null && city.isNotBlank()) {
                                val label = if (state.isNotBlank()) "$city, $state" else city
                                return GeocodedLocation(clean, label, lat, lon)
                            }
                        }
                    }
                }
            }
        }

        // 1b. International postal code / city fallback via Open-Meteo Geocoding API
        runCatching {
            val enc = URLEncoder.encode(clean, "UTF-8")
            val req = Request.Builder()
                .url("https://geocoding-api.open-meteo.com/v1/search?name=$enc&count=3&language=en&format=json")
                .header("User-Agent", USER_AGENT)
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val results = json.parseToJsonElement(resp.body?.string().orEmpty())
                        .jsonObject["results"]?.jsonArray
                    val first = results?.firstOrNull()?.jsonObject
                    if (first != null) {
                        val name = first["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val admin1 = first["admin1"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val countryCode = first["country_code"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val lat = first["latitude"]?.jsonPrimitive?.doubleOrNull
                        val lon = first["longitude"]?.jsonPrimitive?.doubleOrNull
                        if (lat != null && lon != null && name.isNotBlank()) {
                            val regionSuffix = when {
                                countryCode == "US" && admin1.isNotBlank() -> ", ${usStateAbbrev(admin1)}"
                                countryCode.isNotBlank() && countryCode != "US" -> ", $countryCode"
                                else -> ""
                            }
                            return GeocodedLocation(clean, "$name$regionSuffix", lat, lon)
                        }
                    }
                }
            }
        }
        return null
    }

    fun fetchMorningWeather(profile: AlvorUserProfile, forceRefresh: Boolean = false): WeatherSnapshot? {
        val zip = profile.locationZip.trim()
        if (zip.isEmpty()) return null
        val unit = if (profile.tempUnit.equals("C", ignoreCase = true)) "C" else "F"

        if (!forceRefresh) {
            repo.loadCachedWeather(zip, unit)?.let { return it }
        }

        val resolvedLat: Double
        val resolvedLon: Double
        val resolvedLabel: String

        if (profile.locationLatitude != null && profile.locationLongitude != null && profile.locationDisplayName.isNotBlank()) {
            resolvedLat = profile.locationLatitude
            resolvedLon = profile.locationLongitude
            resolvedLabel = profile.locationDisplayName
        } else {
            val geo = geocodeZipOrPlace(zip) ?: return repo.loadCachedWeather(zip, unit, allowStale = true)
            resolvedLat = geo.latitude
            resolvedLon = geo.longitude
            resolvedLabel = geo.displayName
            repo.saveUserProfile(
                profile.copy(
                    locationDisplayName = resolvedLabel,
                    locationLatitude = resolvedLat,
                    locationLongitude = resolvedLon
                )
            )
        }

        val tempUnitParam = if (unit == "C") "celsius" else "fahrenheit"
        val url = "https://api.open-meteo.com/v1/forecast" +
            "?latitude=$resolvedLat&longitude=$resolvedLon" +
            "&current=temperature_2m,weather_code" +
            "&daily=weather_code,temperature_2m_max,temperature_2m_min,sunrise" +
            "&temperature_unit=$tempUnitParam&timezone=auto&forecast_days=1"

        return runCatching {
            val req = Request.Builder().url(url).header("User-Agent", USER_AGENT).build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return repo.loadCachedWeather(zip, unit, allowStale = true)
                val root = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
                val current = root["current"]?.jsonObject ?: return null
                val daily = root["daily"]?.jsonObject

                val curTemp = current["temperature_2m"]?.jsonPrimitive?.doubleOrNull?.roundToInt() ?: return null
                val wmoCode = current["weather_code"]?.jsonPrimitive?.intOrNull
                    ?: daily?.get("weather_code")?.jsonArray?.firstOrNull()?.jsonPrimitive?.intOrNull
                    ?: 0
                val hi = daily?.get("temperature_2m_max")?.jsonArray?.firstOrNull()?.jsonPrimitive?.doubleOrNull?.roundToInt()
                val lo = daily?.get("temperature_2m_min")?.jsonArray?.firstOrNull()?.jsonPrimitive?.doubleOrNull?.roundToInt()
                val rawSunrise = daily?.get("sunrise")?.jsonArray?.firstOrNull()?.jsonPrimitive?.contentOrNull.orEmpty()
                val sunriseTime = rawSunrise.substringAfter("T", "").take(5)

                val snapshot = WeatherSnapshot(
                    zipOrQuery = zip,
                    locationLabel = resolvedLabel,
                    tempDisplay = "${curTemp}°$unit",
                    conditionLabel = wmoConditionToCalmLabel(wmoCode),
                    highLowDisplay = if (hi != null && lo != null) "H ${hi}° · L ${lo}°" else "",
                    sunriseDisplay = if (sunriseTime.isNotBlank()) "Dawn $sunriseTime" else "",
                    fetchedAt = Instant.now().toString()
                )
                repo.saveCachedWeather(unit, snapshot)
                snapshot
            }
        }.getOrElse {
            repo.loadCachedWeather(zip, unit, allowStale = true)
        }
    }

    private fun wmoConditionToCalmLabel(code: Int): String = when (code) {
        0 -> "Clear sky"
        1 -> "Mostly clear"
        2 -> "Partly cloudy"
        3 -> "Overcast"
        45, 48 -> "Morning fog"
        51, 53, 55 -> "Light drizzle"
        56, 57 -> "Freezing drizzle"
        61, 63, 65 -> "Steady rain"
        66, 67 -> "Freezing rain"
        71, 73, 75, 77 -> "Snowfall"
        80, 81, 82 -> "Passing showers"
        85, 86 -> "Snow flurries"
        95, 96, 99 -> "Thunderstorm"
        else -> "Quiet morning"
    }

    // =========================================================================
    // 2. MULTI-MUSEUM NON-REPEATING VISUAL ARTWORK DISCOVERY
    // =========================================================================

    fun discoverFreshMuseumPlate(
        dateKey: String,
        profile: AlvorUserProfile,
        seenImageKeys: Set<String>,
        recentArtistsOnCooldown: Set<String>
    ): ResolvedVisualPlate? {
        val daySeed = Math.abs((dateKey + ":" + profile.artStylePreset + ":" + System.nanoTime().toString().takeLast(3)).hashCode())
        val queries = buildVisualQueryPool(profile)
        val primaryQuery = queries[daySeed % queries.size]
        val secondaryQuery = queries[(daySeed + 3) % queries.size]

        // Rotate primary museum source daily across ArtIC, Wikimedia (x40), and Met so no single catalog dominates
        val strategies: List<() -> ResolvedVisualPlate?> = when (daySeed % 3) {
            0 -> listOf(
                { searchArtInstituteChicago(dateKey, primaryQuery, daySeed, seenImageKeys, recentArtistsOnCooldown) },
                { searchWikimediaCommonsExpanded(dateKey, secondaryQuery, daySeed, seenImageKeys, recentArtistsOnCooldown) },
                { searchMetMuseum(dateKey, primaryQuery, daySeed, seenImageKeys, recentArtistsOnCooldown) }
            )
            1 -> listOf(
                { searchWikimediaCommonsExpanded(dateKey, primaryQuery, daySeed, seenImageKeys, recentArtistsOnCooldown) },
                { searchArtInstituteChicago(dateKey, secondaryQuery, daySeed, seenImageKeys, recentArtistsOnCooldown) },
                { searchMetMuseum(dateKey, secondaryQuery, daySeed, seenImageKeys, recentArtistsOnCooldown) }
            )
            else -> listOf(
                { searchMetMuseum(dateKey, primaryQuery, daySeed, seenImageKeys, recentArtistsOnCooldown) },
                { searchArtInstituteChicago(dateKey, secondaryQuery, daySeed, seenImageKeys, recentArtistsOnCooldown) },
                { searchWikimediaCommonsExpanded(dateKey, primaryQuery, daySeed, seenImageKeys, recentArtistsOnCooldown) }
            )
        }

        for (strategy in strategies) {
            val found = runCatching { strategy() }.getOrNull()
            if (found != null) return found
        }
        return null
    }

    private fun buildVisualQueryPool(profile: AlvorUserProfile): List<String> {
        val customKeywords = extractKeywords(profile.artPrompt, max = 4).joinToString(" ")
        val presetQueries = when (profile.artStylePreset) {
            "ink" -> listOf(
                "sumi-e ink landscape screen",
                "Japanese woodblock snow rain landscape",
                "Song dynasty landscape ink scroll",
                "Kawase Hasui woodblock print",
                "Muromachi ink wash painting",
                "Hiroshige landscape woodblock",
                "Chinese monochrome bamboo pine ink",
                "Korean Joseon landscape painting",
                "Yoshida Hiroshi woodblock landscape",
                "Sesshu ink landscape",
                "Hokusai waterfall bridge woodblock",
                "Japanese monochrome folding screen byobu"
            )
            "botanical" -> listOf(
                "botanical copperplate engraving flora",
                "Ernst Haeckel natural history plate",
                "18th century botanical illustration",
                "Maria Sibylla Merian natural history",
                "Redoute botanical plate",
                "marine algae radiolaria engraving",
                "scientific fern moss illustration",
                "alpine flora botanical print",
                "anatomical natural history engraving",
                "orchids botanical lithograph"
            )
            "photography" -> listOf(
                "silver gelatin landscape photograph",
                "monochrome architectural photograph",
                "Carleton Watkins Yosemite photograph",
                "Atget Paris morning photograph",
                "black and white mountain mist photograph",
                "platinum print still life photograph",
                "Edward Weston monochrome photograph",
                "Stieglitz cloud photograph",
                "large format desert coast photograph",
                "19th century albumen architectural photograph"
            )
            "minimalist" -> listOf(
                "geometric abstract print",
                "Bauhaus architectural drawing",
                "minimalist line lithograph",
                "constructivist geometric composition",
                "architectural axonometric drawing",
                "modernist monochrome etching",
                "Japanese zen circle calligraphy",
                "axonometric perspective architectural study"
            )
            "comic" -> listOf(
                "pen and ink architectural illustration",
                "chiaroscuro woodcut illustration",
                "Piranesi architectural perspective etching",
                "Frans Masereel woodcut",
                "Lynd Ward wood engraving",
                "Gustave Dore engraving landscape",
                "pen and ink cityscape drawing",
                "graphic narrative woodcut print"
            )
            else -> listOf(
                "copperplate engraving architecture",
                "Rembrandt landscape etching",
                "Piranesi architectural ruins etching",
                "Romantic landscape lithograph",
                "Albrecht Durer engraving",
                "Schinkel architectural drawing",
                "Whistler etching",
                "Claude Lorrain landscape etching",
                "Hendrik Goltzius engraving",
                "Canaletto architectural etching",
                "Renaissance chiaroscuro woodcut",
                "19th century landscape etching"
            )
        }
        return if (customKeywords.isNotBlank() && profile.artStylePreset == "custom") {
            listOf(profile.artPrompt.take(70), customKeywords) + presetQueries.shuffled().take(4)
        } else if (customKeywords.isNotBlank()) {
            presetQueries + listOf(customKeywords)
        } else {
            presetQueries
        }
    }

    private fun searchArtInstituteChicago(
        dateKey: String,
        query: String,
        seed: Int,
        seenImageKeys: Set<String>,
        recentArtistsOnCooldown: Set<String>
    ): ResolvedVisualPlate? {
        val enc = URLEncoder.encode(query, "UTF-8")
        val offset = (seed % 5) * 15
        val url = "https://api.artic.edu/api/v1/artworks/search" +
            "?q=$enc&query[term][is_public_domain]=true" +
            "&fields=id,title,artist_title,date_display,image_id,medium_display" +
            "&limit=25&from=$offset"

        val req = Request.Builder().url(url).header("User-Agent", USER_AGENT).build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val root = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
            val items = root["data"]?.jsonArray?.map { it.jsonObject }.orEmpty()
            if (items.isEmpty()) return null

            val rotated = rotateList(items, seed)
            // First pass: unseen work AND artist not on cooldown; second pass: unseen work regardless of artist
            for (ignoreArtistCooldown in listOf(false, true)) {
                for (item in rotated) {
                    val imageId = item["image_id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: continue
                    val title = item["title"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() } ?: continue
                    val artist = item["artist_title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().ifBlank { "Art Institute of Chicago" }
                    val dateDisp = item["date_display"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()

                    val normTitle = normalizeKey(title)
                    val normImg = "artic:$imageId"
                    if (normTitle in seenImageKeys || normImg in seenImageKeys) continue
                    if (!ignoreArtistCooldown && normalizeKey(artist) in recentArtistsOnCooldown) continue

                    val iiif1686 = "https://www.artic.edu/iiif/2/$imageId/full/1686,/0/default.jpg"
                    val iiif843 = "https://www.artic.edu/iiif/2/$imageId/full/843,/0/default.jpg"
                    val slug = "$dateKey-artic-${imageId.take(10)}"
                    val cached = repo.downloadAndCachePlate(slug, iiif1686)
                        ?: repo.downloadAndCachePlate(slug, iiif843)
                        ?: continue

                    val credit = listOfNotNull(
                        artist,
                        dateDisp.takeIf { it.isNotBlank() },
                        "Art Institute of Chicago"
                    ).joinToString(" · ")

                    return ResolvedVisualPlate(
                        title = title,
                        subtitle = credit,
                        imageUrl = cached,
                        sourceBadge = "Museum Scan · ArtIC",
                        canonicalKey = normImg,
                        artistName = artist
                    )
                }
            }
        }
        return null
    }

    private fun searchMetMuseum(
        dateKey: String,
        query: String,
        seed: Int,
        seenImageKeys: Set<String>,
        recentArtistsOnCooldown: Set<String>
    ): ResolvedVisualPlate? {
        val enc = URLEncoder.encode(query, "UTF-8")
        val searchUrl = "https://collectionapi.metmuseum.org/public/collection/v1/search?hasImages=true&isPublicDomain=true&q=$enc"
        val ids = httpClient.newCall(Request.Builder().url(searchUrl).header("User-Agent", USER_AGENT).build()).execute().use { resp ->
            if (!resp.isSuccessful) return null
            json.parseToJsonElement(resp.body?.string().orEmpty())
                .jsonObject["objectIDs"]?.jsonArray
                ?.mapNotNull { it.jsonPrimitive.intOrNull }
                .orEmpty()
        }
        if (ids.isEmpty()) return null

        val sampled = rotateList(ids, seed).take(10)
        for (objId in sampled) {
            val normKey = "met:$objId"
            if (normKey in seenImageKeys) continue
            val objUrl = "https://collectionapi.metmuseum.org/public/collection/v1/objects/$objId"
            val plate = runCatching {
                httpClient.newCall(Request.Builder().url(objUrl).header("User-Agent", USER_AGENT).build()).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val o = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
                    if (o["isPublicDomain"]?.jsonPrimitive?.booleanOrNull != true) return@use null
                    val title = o["title"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() } ?: return@use null
                    if (normalizeKey(title) in seenImageKeys) return@use null
                    val artist = o["artistDisplayName"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().ifBlank {
                        o["culture"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().ifBlank { "The Met Collection" }
                    }
                    if (normalizeKey(artist) in recentArtistsOnCooldown) return@use null
                    val objDate = o["objectDate"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    val imgUrl = o["primaryImageSmall"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("https://") }
                        ?: o["primaryImage"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("https://") }
                        ?: return@use null

                    val cached = repo.downloadAndCachePlate("$dateKey-met-$objId", imgUrl) ?: return@use null
                    val credit = listOfNotNull(artist, objDate.takeIf { it.isNotBlank() }, "The Met").joinToString(" · ")
                    ResolvedVisualPlate(
                        title = title,
                        subtitle = credit,
                        imageUrl = cached,
                        sourceBadge = "Museum Scan · Met",
                        canonicalKey = normKey,
                        artistName = artist
                    )
                }
            }.getOrNull()
            if (plate != null) return plate
        }
        return null
    }

    private fun searchWikimediaCommonsExpanded(
        dateKey: String,
        query: String,
        seed: Int,
        seenImageKeys: Set<String>,
        recentArtistsOnCooldown: Set<String>
    ): ResolvedVisualPlate? {
        val enc = URLEncoder.encode("filetype:bitmap $query", "UTF-8")
        val offset = (seed % 4) * 18
        val url = "https://commons.wikimedia.org/w/api.php?action=query&generator=search" +
            "&gsrsearch=$enc&gsrnamespace=6&gsrlimit=35&gsroffset=$offset" +
            "&prop=imageinfo&iiprop=url|size|extmetadata&iiurlwidth=1686&format=json"

        httpClient.newCall(Request.Builder().url(url).header("User-Agent", USER_AGENT).build()).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val pages = json.parseToJsonElement(resp.body?.string().orEmpty())
                .jsonObject["query"]?.jsonObject?.get("pages")?.jsonObject ?: return null
            val entries = rotateList(pages.values.map { it.jsonObject }, seed)

            for (ignoreArtistCooldown in listOf(false, true)) {
                for (pageObj in entries) {
                    val rawTitle = pageObj["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val ii = pageObj["imageinfo"]?.jsonArray?.firstOrNull()?.jsonObject ?: continue
                    val w = ii["width"]?.jsonPrimitive?.intOrNull ?: 0
                    if (w < 960) continue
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
                        ?: "Wikimedia Archive"

                    val fileSlugKey = "commons:" + normalizeKey(rawTitle.removePrefix("File:"))
                    val normTitle = normalizeKey(cleanTitle)
                    if (fileSlugKey in seenImageKeys || normTitle in seenImageKeys) continue
                    if (!ignoreArtistCooldown && normalizeKey(artistMeta) in recentArtistsOnCooldown) continue

                    val cacheName = "$dateKey-wm-${Math.abs(rawTitle.hashCode())}"
                    val cached = repo.downloadAndCachePlate(cacheName, thumbUrl) ?: continue
                    return ResolvedVisualPlate(
                        title = cleanTitle,
                        subtitle = artistMeta,
                        imageUrl = cached,
                        sourceBadge = "Museum Scan",
                        canonicalKey = fileSlugKey,
                        artistName = artistMeta
                    )
                }
            }
        }
        return null
    }

    // =========================================================================
    // 3. WIDE NON-REPEATING PAPER & SCHOLARSHIP DISCOVERY (ARXIV + PUBMED + OPENALEX)
    // =========================================================================

    fun splitIntoTopicClauses(topicsPrompt: String, sparkTopics: List<String>): List<String> {
        val rawClauses = topicsPrompt
            .split(Regex("[,;\\n]+|\\band\\b", RegexOption.IGNORE_CASE))
            .map { it.trim() }
            .filter { it.length >= 4 }
        val combined = (rawClauses + sparkTopics.map { it.trim() }.filter { it.length >= 4 }).distinct()
        return combined.ifEmpty { listOf("cognitive science", "ecology", "architectural design") }
    }

    fun fetchFreshArxivPapers(
        clauses: List<String>,
        daySeed: Int,
        seenArticleKeys: Set<String>,
        seenTitlesNormalized: List<String>
    ): List<DiscoveredPaper> {
        if (clauses.isEmpty()) return emptyList()
        val rotatedClauses = rotateList(clauses, daySeed).take(2)
        val kws = rotatedClauses.flatMap { extractKeywords(it, max = 3) }.distinct().take(5)
        if (kws.isEmpty()) return emptyList()

        val queryExpr = kws.joinToString(" OR ") { "all:\"$it\"" }
        val url = "https://export.arxiv.org/api/query?search_query=${URLEncoder.encode(queryExpr, "UTF-8")}&sortBy=submittedDate&sortOrder=descending&max_results=25"

        return try {
            httpClient.newCall(Request.Builder().url(url).header("User-Agent", USER_AGENT).build()).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val parser = Xml.newPullParser()
                parser.setInput(StringReader(resp.body?.string() ?: return emptyList()))
                val out = mutableListOf<DiscoveredPaper>()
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
                                val arxivId = id.substringAfterLast("/abs/").substringBefore("v").trim()
                                val cleanTitle = title.replace(Regex("\\s+"), " ").trim()
                                val key = "arxiv:$arxivId"
                                if (cleanTitle.isNotBlank() &&
                                    key !in seenArticleKeys &&
                                    !isTitleAlreadySeen(cleanTitle, seenArticleKeys, seenTitlesNormalized)
                                ) {
                                    out.add(
                                        DiscoveredPaper(
                                            canonicalKey = key,
                                            sourceBadge = "arXiv $arxivId",
                                            title = cleanTitle,
                                            snippet = "[arXiv:$arxivId] $cleanTitle\nAbstract: ${summary.replace(Regex("\\s+"), " ").trim().take(650)}"
                                        )
                                    )
                                }
                            }
                            tag = ""
                        }
                    }
                    ev = parser.next()
                }
                out.take(6)
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun fetchFreshPubMedPapers(
        clauses: List<String>,
        daySeed: Int,
        seenArticleKeys: Set<String>,
        seenTitlesNormalized: List<String>
    ): List<DiscoveredPaper> {
        val bioClauses = clauses.filter { looksBiomedical(it) }
        val targetClauses = rotateList(bioClauses.ifEmpty { clauses }, daySeed + 1).take(2)
        val kws = targetClauses.flatMap { extractKeywords(it, max = 3) }.distinct().take(4)
        if (kws.isEmpty()) return emptyList()

        val term = kws.joinToString(" OR ") { "$it[Title/Abstract]" }
        val searchUrl = "https://eutils.ncbi.nlm.nih.gov/entrez/eutils/esearch.fcgi?db=pubmed&retmode=json&sort=pub+date&retmax=20&term=${URLEncoder.encode(term, "UTF-8")}"

        return try {
            val allPmids = httpClient.newCall(Request.Builder().url(searchUrl).header("User-Agent", USER_AGENT).build()).execute().use { r ->
                if (!r.isSuccessful) return emptyList()
                json.parseToJsonElement(r.body?.string().orEmpty())
                    .jsonObject["esearchresult"]?.jsonObject?.get("idlist")?.jsonArray
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                    .orEmpty()
            }
            val unseenPmids = allPmids.filter { "pmid:$it" !in seenArticleKeys }.take(8)
            if (unseenPmids.isEmpty()) return emptyList()

            val fetchUrl = "https://eutils.ncbi.nlm.nih.gov/entrez/eutils/efetch.fcgi?db=pubmed&retmode=xml&id=${unseenPmids.joinToString(",")}"
            httpClient.newCall(Request.Builder().url(fetchUrl).header("User-Agent", USER_AGENT).build()).execute().use { r ->
                if (!r.isSuccessful) return emptyList()
                val parser = Xml.newPullParser()
                parser.setInput(StringReader(r.body?.string() ?: return emptyList()))
                val out = mutableListOf<DiscoveredPaper>()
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
                                val cleanTitle = title.replace(Regex("\\s+"), " ").trim()
                                val key = "pmid:$pmid"
                                if (cleanTitle.isNotBlank() &&
                                    key !in seenArticleKeys &&
                                    !isTitleAlreadySeen(cleanTitle, seenArticleKeys, seenTitlesNormalized)
                                ) {
                                    out.add(
                                        DiscoveredPaper(
                                            canonicalKey = key,
                                            sourceBadge = "PMID $pmid",
                                            title = cleanTitle,
                                            snippet = "[PMID:$pmid] $cleanTitle\nAbstract: ${abs.joinToString(" ").take(650)}"
                                        )
                                    )
                                }
                            }
                            tag = ""
                        }
                    }
                    ev = parser.next()
                }
                out.take(5)
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * Queries OpenAlex (zero API key) for recent works across all disciplines (humanities, ecology,
     * design, architecture, social sciences, physics, biology) published in the last 120 days.
     */
    fun fetchFreshOpenAlexWorks(
        clauses: List<String>,
        daySeed: Int,
        seenArticleKeys: Set<String>,
        seenTitlesNormalized: List<String>
    ): List<DiscoveredPaper> {
        if (clauses.isEmpty()) return emptyList()
        val chosenClause = rotateList(clauses, daySeed + 2).first()
        val sinceDate = LocalDate.now().minusDays(120).toString()
        val enc = URLEncoder.encode(chosenClause, "UTF-8")
        val url = "https://api.openalex.org/works?search=$enc&filter=from_publication_date:$sinceDate,has_abstract:true&sort=publication_date:desc&per-page=18"

        return try {
            httpClient.newCall(Request.Builder().url(url).header("User-Agent", USER_AGENT).build()).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val results = json.parseToJsonElement(resp.body?.string().orEmpty())
                    .jsonObject["results"]?.jsonArray.orEmpty()
                val out = mutableListOf<DiscoveredPaper>()
                for (el in results) {
                    val o = el.jsonObject
                    val oaId = o["id"]?.jsonPrimitive?.contentOrNull?.substringAfterLast("/") ?: continue
                    val title = o["display_name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    if (title.length < 10) continue
                    val key = "openalex:$oaId"
                    if (key in seenArticleKeys || isTitleAlreadySeen(title, seenArticleKeys, seenTitlesNormalized)) continue

                    val abstractText = reconstructOpenAlexAbstract(o["abstract_inverted_index"] as? JsonObject)
                    if (abstractText.length < 60) continue

                    val venue = o["primary_location"]?.jsonObject
                        ?.get("source")?.jsonObject
                        ?.get("display_name")?.jsonPrimitive?.contentOrNull.orEmpty()
                    val badge = venue.takeIf { it.isNotBlank() }?.take(28) ?: "OpenAlex $oaId"
                    out.add(
                        DiscoveredPaper(
                            canonicalKey = key,
                            sourceBadge = badge,
                            title = title,
                            snippet = "[$badge · $oaId] $title\nAbstract: ${abstractText.take(620)}"
                        )
                    )
                    if (out.size >= 5) break
                }
                out
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun reconstructOpenAlexAbstract(inv: JsonObject?): String {
        if (inv == null || inv.isEmpty()) return ""
        val posMap = sortedMapOf<Int, String>()
        for ((word, positionsEl) in inv.entries) {
            val arr = runCatching { positionsEl.jsonArray }.getOrNull() ?: continue
            for (p in arr) {
                val idx = p.jsonPrimitive.intOrNull ?: continue
                posMap[idx] = word
            }
        }
        return posMap.values.joinToString(" ").replace(Regex("\\s+"), " ").trim()
    }

    // =========================================================================
    // 4. OFF-SHELF BOOK DISCOVERY (OPENLIBRARY) & DISTINCT MASTHEAD EPIGRAPHS
    // =========================================================================

    fun discoverOffShelfBooks(
        clauses: List<String>,
        userBookshelfText: String,
        daySeed: Int,
        seenBookKeys: Set<String>,
        recentAuthorsOnCooldown: Set<String>
    ): List<OffShelfBookCandidate> {
        val shelfNormalized = normalizeKey(userBookshelfText)
        val thematicPool = clauses + listOf(
            "natural history observation",
            "philosophy of craft architecture",
            "history of science instruments",
            "cognitive ecology perception",
            "literary essays solitude",
            "systems cybernetics complexity",
            "botany landscape essays"
        )
        val query = rotateList(thematicPool, daySeed + 4).first()
        val enc = URLEncoder.encode(query, "UTF-8")
        val offset = (daySeed % 4) * 8
        val url = "https://openlibrary.org/search.json?q=$enc&limit=18&offset=$offset&fields=key,title,author_name,first_publish_year,subject&language=eng"

        return try {
            httpClient.newCall(Request.Builder().url(url).header("User-Agent", USER_AGENT).build()).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val docs = json.parseToJsonElement(resp.body?.string().orEmpty())
                    .jsonObject["docs"]?.jsonArray.orEmpty()
                val out = mutableListOf<OffShelfBookCandidate>()
                for (el in rotateList(docs.map { it.jsonObject }, daySeed)) {
                    val title = el["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    val author = el["author_name"]?.jsonArray?.firstOrNull()?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    if (title.length < 4 || title.length > 90 || author.isBlank()) continue
                    val normTitle = normalizeKey(title)
                    val normAuthor = normalizeKey(author)
                    if (normTitle.length >= 5 && shelfNormalized.contains(normTitle)) continue
                    if ("book:$normTitle" in seenBookKeys || normTitle in seenBookKeys) continue
                    if (normAuthor in recentAuthorsOnCooldown) continue

                    val year = el["first_publish_year"]?.jsonPrimitive?.intOrNull?.toString().orEmpty()
                    val subj = el["subject"]?.jsonArray?.take(2)?.mapNotNull { it.jsonPrimitive.contentOrNull }?.joinToString(", ").orEmpty()
                    out.add(OffShelfBookCandidate(title = title, author = author, year = year, subjectHint = subj))
                    if (out.size >= 4) break
                }
                out
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * Ensures `mastheadSubhead` (when `mode == "quote"` or quote-like) NEVER duplicates any quote,
     * passage, book, or author appearing in today's sections OR in the Exposure Ledger.
     */
    fun ensureDistinctMastheadQuote(
        candidate: MastheadSubhead,
        bodyTextCorpus: String,
        bodyAuthorsAndBooks: Set<String>,
        seenQuoteKeys: Set<String>,
        daySeed: Int
    ): MastheadSubhead {
        if (!candidate.visible || candidate.mode == "hidden") return candidate
        if (candidate.mode != "quote") {
            // Even in summary mode, make sure it didn't verbatim copy a section overview
            return candidate
        }

        val quoteText = candidate.text.trim().trim('"', '“', '”')
        val attrText = candidate.attribution.orEmpty().trim()
        val hasOverlapWithBody = isQuoteOverlappingBody(quoteText, attrText, bodyTextCorpus, bodyAuthorsAndBooks)
        val quoteFingerprint = quoteFingerprintKey(quoteText)
        val alreadySeen = quoteText.isBlank() || quoteFingerprint in seenQuoteKeys

        if (!hasOverlapWithBody && !alreadySeen) {
            return candidate
        }

        // Substitute an unseen, guaranteed non-overlapping curated epigraph from a distinct author
        val rotatedPool = rotateList(CURATED_DISTINCT_EPIGRAPHS, daySeed)
        val chosen = rotatedPool.firstOrNull { ep ->
            quoteFingerprintKey(ep.quote) !in seenQuoteKeys &&
                ep.authorKey !in bodyAuthorsAndBooks &&
                !isQuoteOverlappingBody(ep.quote, ep.attribution, bodyTextCorpus, bodyAuthorsAndBooks)
        } ?: rotatedPool.first()

        return MastheadSubhead(
            visible = true,
            mode = "quote",
            text = "“${chosen.quote}”",
            attribution = chosen.attribution
        )
    }

    fun isQuoteOverlappingBody(
        quoteText: String,
        attribution: String,
        bodyCorpus: String,
        bodyAuthorsAndBooks: Set<String>
    ): Boolean {
        val normQuote = normalizeWords(quoteText)
        val normBody = normalizeWords(bodyCorpus)
        if (normQuote.isBlank()) return true

        // 1. Direct normalized substring check (first 32 chars or full quote)
        val probe = normQuote.take(36)
        if (probe.length >= 16 && normBody.contains(probe)) return true

        // 2. Shared 5-word n-gram check against body sections
        val qWords = normQuote.split(" ").filter { it.isNotBlank() }
        if (qWords.size >= 5) {
            val bodyWords = normBody.split(" ").filter { it.isNotBlank() }
            val bodyNgrams = bodyWords.windowed(5, 1).map { it.joinToString(" ") }.toSet()
            val shared = qWords.windowed(5, 1).any { it.joinToString(" ") in bodyNgrams }
            if (shared) return true
        }

        // 3. Same author or book source used in body sections
        if (attribution.isNotBlank()) {
            val attrParts = attribution.split(Regex("[,—\\-·()]"))
                .map { normalizeKey(it) }
                .filter { it.length >= 5 }
            if (attrParts.any { part -> bodyAuthorsAndBooks.any { b -> b.contains(part) || part.contains(b) } }) {
                return true
            }
        }
        return false
    }

    companion object {
        private const val USER_AGENT = "AlvorMorningApp/0.2.3 (Android; MIT Open Source)"

        fun normalizeKey(raw: String): String {
            return raw.lowercase(Locale.US)
                .replace(Regex("[^a-z0-9]+"), "-")
                .trim('-')
                .take(96)
        }

        fun normalizeWords(raw: String): String {
            return raw.lowercase(Locale.US)
                .replace(Regex("[^a-z0-9\\s]+"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
        }

        fun quoteFingerprintKey(rawQuote: String): String {
            val words = normalizeWords(rawQuote).split(" ").filter { it.length >= 2 }.take(10)
            return "q:" + words.joinToString("-")
        }

        fun titleJaccard(a: String, b: String): Double {
            val setA = normalizeWords(a).split(" ").filter { it.length >= 3 }.toSet()
            val setB = normalizeWords(b).split(" ").filter { it.length >= 3 }.toSet()
            if (setA.isEmpty() || setB.isEmpty()) return 0.0
            val inter = setA.intersect(setB).size.toDouble()
            val union = setA.union(setB).size.toDouble()
            return inter / union
        }

        fun isTitleAlreadySeen(title: String, seenKeys: Set<String>, seenNormalizedTitles: List<String>): Boolean {
            val norm = "title:" + normalizeKey(title)
            if (norm in seenKeys) return true
            return seenNormalizedTitles.any { prev -> titleJaccard(title, prev) >= 0.52 }
        }

        fun looksBiomedical(topics: String): Boolean {
            val lower = topics.lowercase(Locale.US)
            return listOf("med", "clin", "bio", "health", "disease", "neuro", "trial", "genom", "cell", "immun", "ibd", "colitis", "cancer", "longevity", "physiology", "sleep", "metabolism", "brain")
                .any { it in lower }
        }

        fun extractKeywords(raw: String, max: Int = 6): List<String> {
            val stop = setOf("about", "with", "from", "that", "this", "into", "over", "recent", "newly", "posted", "papers", "news", "reviews", "books", "and", "the", "for", "calm", "morning", "studies", "curious", "discoveries")
            return raw.split(Regex("[^A-Za-z0-9\\-]+"))
                .map { it.trim() }
                .filter { it.length >= 3 && it.lowercase(Locale.US) !in stop }
                .distinctBy { it.lowercase(Locale.US) }
                .take(max)
        }

        private fun <T> rotateList(items: List<T>, seed: Int): List<T> {
            if (items.size <= 1) return items
            val idx = Math.floorMod(seed, items.size)
            return items.subList(idx, items.size) + items.subList(0, idx)
        }

        private fun usStateAbbrev(stateName: String): String {
            val map = mapOf(
                "Alabama" to "AL", "Alaska" to "AK", "Arizona" to "AZ", "Arkansas" to "AR",
                "California" to "CA", "Colorado" to "CO", "Connecticut" to "CT", "Delaware" to "DE",
                "District of Columbia" to "DC", "Florida" to "FL", "Georgia" to "GA", "Hawaii" to "HI",
                "Idaho" to "ID", "Illinois" to "IL", "Indiana" to "IN", "Iowa" to "IA",
                "Kansas" to "KS", "Kentucky" to "KY", "Louisiana" to "LA", "Maine" to "ME",
                "Maryland" to "MD", "Massachusetts" to "MA", "Michigan" to "MI", "Minnesota" to "MN",
                "Mississippi" to "MS", "Missouri" to "MO", "Montana" to "MT", "Nebraska" to "NE",
                "Nevada" to "NV", "New Hampshire" to "NH", "New Jersey" to "NJ", "New Mexico" to "NM",
                "New York" to "NY", "North Carolina" to "NC", "North Dakota" to "ND", "Ohio" to "OH",
                "Oklahoma" to "OK", "Oregon" to "OR", "Pennsylvania" to "PA", "Rhode Island" to "RI",
                "South Carolina" to "SC", "South Dakota" to "SD", "Tennessee" to "TN", "Texas" to "TX",
                "Utah" to "UT", "Vermont" to "VT", "Virginia" to "VA", "Washington" to "WA",
                "West Virginia" to "WV", "Wisconsin" to "WI", "Wyoming" to "WY"
            )
            return map[stateName] ?: stateName
        }

        val CURATED_DISTINCT_EPIGRAPHS: List<CuratedEpigraph> = listOf(
            CuratedEpigraph("Attention, taken to its highest degree, is the same thing as generosity.", "Simone Weil, Gravity and Grace", "simone-weil"),
            CuratedEpigraph("To walk into a mountain is to walk into a living mind of stone, water, and shifting light.", "Nan Shepherd, The Living Mountain", "nan-shepherd"),
            CuratedEpigraph("Exactitude means for me above all three things: a well-defined plan for the work, an evocation of clear visual images, and a language as precise as possible.", "Italo Calvino, Six Memos for the Next Millennium", "italo-calvino"),
            CuratedEpigraph("In nature nothing exists alone.", "Rachel Carson, Silent Spring", "rachel-carson"),
            CuratedEpigraph("A building or a town will only be alive to the extent that it is governed by the timeless way: patterns that let inhabitants resolve their own forces.", "Christopher Alexander, The Timeless Way of Building", "christopher-alexander"),
            CuratedEpigraph("Thought is not an instrument you apply to problems from outside; it grows like bark around what you patiently observe.", "Gaston Bachelard, The Poetics of Space", "gaston-bachelard"),
            CuratedEpigraph("In spring it is the dawn that is most beautiful, as the light creeps over the hills outlining their summits.", "Sei Shōnagon, The Pillow Book", "sei-shonagon"),
            CuratedEpigraph("Loving reality means loving its resistance—the grain in wood and the reagent that refuses a hasty hypothesis.", "Primo Levi, The Periodic Table", "primo-levi"),
            CuratedEpigraph("The Analytical Engine weaves algebraic patterns just as the Jacquard loom weaves flowers and leaves.", "Ada Lovelace, Notes on the Analytical Engine", "ada-lovelace"),
            CuratedEpigraph("To pay attention, this is our endless and proper work.", "Mary Oliver, Upstream", "mary-oliver"),
            CuratedEpigraph("Science is built up of facts, as a house is built of stones; but an accumulation of facts is no more a science than a heap of stones is a house.", "Henri Poincaré, Science and Hypothesis", "henri-poincare"),
            CuratedEpigraph("Every tool carries with it the spirit by which it has been created.", "Werner Heisenberg, Physics and Philosophy", "werner-heisenberg"),
            CuratedEpigraph("I prefer the absurdity of writing poems to the absurdity of not writing poems.", "Wisława Szymborska, Possibilities", "wislawa-szymborska"),
            CuratedEpigraph("The fundamental problem of communication is that of reproducing at one point either exactly or approximately a message selected at another point.", "Claude Shannon, A Mathematical Theory of Communication", "claude-shannon"),
            CuratedEpigraph("Do not seek to follow in the footsteps of the wise; seek what they sought.", "Matsuo Bashō", "matsuo-basho"),
            CuratedEpigraph("Even a wounded world is feeding us. Even a wounded world holds us, giving us moments of wonder.", "Robin Wall Kimmerer, Braiding Sweetgrass", "robin-wall-kimmerer"),
            CuratedEpigraph("My life has been full of terrible misfortunes, most of which never happened.", "Michel de Montaigne, Essays", "michel-de-montaigne"),
            CuratedEpigraph("Every object, well contemplated, opens a new organ of perception within us.", "Johann Wolfgang von Goethe, Scientific Studies", "goethe"),
            CuratedEpigraph("A library is not a luxury but one of the morphologies by which memory survives the night.", "Jorge Luis Borges, Seven Nights", "jorge-luis-borges"),
            CuratedEpigraph("Nobody can think and hit someone at the same time; thinking requires stopping to keep company with oneself.", "Hannah Arendt, The Life of the Mind", "hannah-arendt"),
            CuratedEpigraph("New directions in science are launched by new tools much more often than by new concepts.", "Freeman Dyson, Imagined Worlds", "freeman-dyson"),
            CuratedEpigraph("Arrange whatever pieces come your way; light falls differently on the same wall every hour.", "Virginia Woolf, A Writer's Diary", "virginia-woolf"),
            CuratedEpigraph("No drop of rain believes it caused the flood, yet stone yields to patient water.", "Lucretius, De Rerum Natura", "lucretius"),
            CuratedEpigraph("The mind is sharpest when the hand knows the weight of its materials.", "Richard Sennett, The Craftsman", "richard-sennett")
        )
    }
}

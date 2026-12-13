package com.myl

import android.util.Base64
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap

/**
 * MYL — MyList. Karthi's own link list, served by a tiny server on
 * his Raspberry Pi at home and reached through its public
 * Tailscale Funnel address (mainUrl below), so the list works
 * from anywhere, not just home Wi-Fi: the Pi holds a plain
 * text list of addresses he pastes (HubCloud drive links or any
 * other video address) and this plugin shows them as a movie list.
 * Adding works from any browser at the Pi's address, and from the
 * "Add a link" card at the top of the list (MylUi posts to the Pi).
 *
 * The Pi's page sits behind a PIN lock for public visitors
 * (home-network and tailnet requests skip it). This plugin
 * carries an app token — a random secret stored on the Pi in
 * app_token.txt — and sends it as a header with every Pi
 * request, which is the plugin's way through the lock.
 *
 * List format (one entry per line): a bare address, or an address
 * and a title separated by a pipe character. Entries without a
 * stored title get one from the address itself — for HubCloud the
 * drive page's title is the full filename.
 *
 * Playback routing by address: HubCloud drive and video pages are
 * resolved in-plugin (drive page -> gamerxyt button page -> the
 * server buttons: FSL, S3, Mega, 10Gbps, BuzzServer, Pixel, Watch
 * Online — the flow ported from the 4KHUB plugin and verified live
 * on 2026-11-12); HubDrive pages hand over to their HubCloud drive
 * address; GoFile shares are resolved through a browser view
 * (MylGf) because GoFile's API refuses guest accounts while its
 * web page works; Pixeldrain and direct file addresses are emitted
 * as-is; anything else goes to the app's built-in extractors. When
 * a HubCloud page comes back as a Cloudflare check (possible on
 * flagged VPN addresses) resolution stops with diagnostics instead
 * of links — the diag lines say so.
 *
 * Posters: the Pi fetches each movie's poster (title + year
 * lookup against IMDb's keyless suggestion data, strict exact
 * match) when the link is added and stores it as the entry's
 * third field, so cards and detail pages use the stored poster.
 * Entries without one (added before posters existed, or no
 * match) fall back to the same lookup here in the plugin.
 * Entries whose stored title is a host's generic page title (a
 * GoFile share's, for instance) simply get no poster.
 *
 * Categories: each entry's fourth field (picked on the Pi page
 * when the link is added, changeable there later) sorts it into
 * one of the four home rows — Movies, Dubbed, Web Series,
 * English. Entries without the field are Movies.
 */
class MYLProvider : MainAPI() {
    override var mainUrl = "https://karthi.tail0ec816.ts.net:10000"
    override var name = "MyList"
    override val hasMainPage = true
    override var lang = "en"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie)

    override val mainPage = mainPageOf(
        "$mainUrl/cat/movie" to "Movies",
        "$mainUrl/cat/dubbed" to "Dubbed",
        "$mainUrl/cat/series" to "Web Series",
        "$mainUrl/cat/english" to "English"
    )

    private val addUrl = "$mainUrl/__add__"
    private val infoUrl = "$mainUrl/__info__"

    private data class Entry(
        val url: String,
        val storedTitle: String?,
        val poster: String? = null,
        val category: String = "movie"
    )

    companion object {
        private val CATEGORIES =
            setOf("movie", "dubbed", "series", "english")

        fun cleanCategory(raw: String?): String {
            val c = raw?.trim()?.lowercase().orEmpty()
            return if (c in CATEGORIES) c else "movie"
        }

        // The plugin's key through the Pi page's PIN lock,
        // sent with every Pi request. The same value lives in
        // the Pi's app_token.txt; rotating it there and here
        // (plus a rebuild) is the way to change it.
        const val APP_TOKEN = "b88edd43785f5d02f0481b304c82e9c6def3ad0091738b6b"

        val APP_HEADERS = mapOf("X-App-Token" to APP_TOKEN)
    }

    // ------------------------------------------------------------------
    // The Pi list
    // ------------------------------------------------------------------

    /** Null when the Pi cannot be reached (Pi down, no internet). */
    private suspend fun fetchEntries(): List<Entry>? {
        return try {
            app.get(
                "$mainUrl/list.txt", headers = APP_HEADERS
            ).text.lines()
                .map { it.trim() }
                .filter { it.isNotBlank() && !it.startsWith("#") }
                .map { line ->
                    val parts = line.split("|")
                    Entry(
                        parts[0].trim(),
                        parts.getOrNull(1)?.trim()
                            ?.takeIf { it.isNotBlank() },
                        parts.getOrNull(2)?.trim()
                            ?.takeIf { it.isNotBlank() },
                        cleanCategory(parts.getOrNull(3))
                    )
                }
                .filter { it.url.startsWith("http") }
        } catch (e: Exception) {
            null
        }
    }

    private fun tailTitle(url: String): String {
        val tail = url.substringBefore('?').trimEnd('/')
            .substringAfterLast('/')
        val decoded = try {
            URLDecoder.decode(tail, "UTF-8")
        } catch (e: Exception) {
            tail
        }
        return decoded.ifBlank { url }
    }

    private suspend fun titleFor(entry: Entry): String {
        entry.storedTitle?.let { return it }
        if (entry.url.contains("hubcloud", ignoreCase = true)) {
            try {
                val t = app.get(entry.url).document.title().trim()
                if (t.isNotBlank()) return t
            } catch (e: Exception) {
                // fall through to the address tail
            }
        }
        return tailTitle(entry.url)
    }

    private fun yearOf(title: String): Int? =
        Regex("""(?:19|20)\d{2}""").find(title)?.value?.toIntOrNull()

    private fun searchQualityOf(title: String): SearchQuality? = when {
        title.contains("2160") -> SearchQuality.UHD
        title.contains("1080") || title.contains("720") ->
            SearchQuality.HD
        else -> null
    }

    private fun qualityValueOf(title: String): Int = when {
        title.contains("2160") -> Qualities.P2160.value
        title.contains("1440") -> Qualities.P1440.value
        title.contains("1080") -> Qualities.P1080.value
        title.contains("720") -> Qualities.P720.value
        title.contains("480") -> Qualities.P480.value
        title.contains("360") -> Qualities.P360.value
        else -> Qualities.Unknown.value
    }

    private val jsonMapper = jacksonObjectMapper().apply {
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    }

    private val posterCache = ConcurrentHashMap<String, String>()

    private fun normTitle(s: String): String =
        s.lowercase().replace(Regex("""[^a-z0-9]+"""), " ")
            .replace(Regex("""\s+"""), " ").trim()

    /**
     * "Ranabaali.2026.2160p.NF.WEB-DL.DDP5.1..." -> "ranabaali":
     * the lookup form of a stored title. Words are kept until the
     * year or the first quality/codec/site token.
     */
    private fun lookupTitle(raw: String): String {
        var t = raw.replace(
            Regex("""\.(mkv|mp4|avi|mov|webm)$""", RegexOption.IGNORE_CASE),
            ""
        )
        t = t.replace(Regex("""[\[\(\{][^\]\)\}]*[\]\)\}]"""), " ")
            .replace(Regex("""[._\-]+"""), " ")
        val junk = setOf(
            "2160p", "1080p", "720p", "480p", "360p", "4k", "uhd",
            "bluray", "webdl", "webrip", "hdrip", "x264", "x265",
            "h264", "h265", "hevc", "aac", "ddp5", "atmos", "esub",
            "esubs", "nf", "amzn", "multi", "audio", "dubbed",
            "tamil", "telugu", "hindi", "malayalam", "kannada",
            "english", "com", "www", "xdmovies", "kmmovies"
        )
        val kept = mutableListOf<String>()
        for (w in t.split(Regex("""\s+"""))) {
            if (w.isBlank()) continue
            val lw = w.lowercase()
            if (Regex("""(?:19|20)\d{2}""").matches(lw)) break
            if (lw in junk) break
            kept.add(w)
        }
        return normTitle(kept.joinToString(" "))
    }

    /**
     * Poster for a title + year from IMDb's keyless suggestion
     * data (the endpoint the IMDb site search itself uses).
     * Strict: exact normalized title and, when both years are
     * known, the same year. Session-cached; failures return null.
     */
    private suspend fun posterFor(title: String, year: Int?): String? {
        val lookup = lookupTitle(title)
        if (lookup.length < 2) return null
        val key = lookup + "|" + (year ?: 0)
        posterCache[key]?.let { return it.ifBlank { null } }
        var found: String? = null
        try {
            val query = lookup.replace(" ", "%20")
            val resp: ImdbResponse = jsonMapper.readValue(
                app.get(
                    "https://v3.sg.media-imdb.com/suggestion/x/$query.json"
                ).text
            )
            found = resp.results?.firstOrNull { e ->
                e.image?.imageUrl != null &&
                    (e.qid == null || e.qid == "movie") &&
                    normTitle(e.title ?: "") == lookup &&
                    (year == null || e.year == null || e.year == year)
            }?.image?.imageUrl
        } catch (e: Exception) {
            found = null
        }
        posterCache[key] = found ?: ""
        return found
    }

    private fun cardOf(
        title: String,
        url: String,
        poster: String? = null
    ): SearchResponse {
        return newMovieSearchResponse(title, url, TvType.Movie) {
            this.posterUrl = poster
            this.year = yearOf(title)
            this.quality = searchQualityOf(title)
        }
    }

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        if (page > 1) {
            return newHomePageResponse(request, emptyList(), false)
        }
        val category = cleanCategory(request.data.substringAfterLast('/'))
        val cards = mutableListOf<SearchResponse>()
        val entries = fetchEntries()
        if (entries == null) {
            if (category == "movie") {
                cards.add(
                    cardOf(
                        "⚠ Pi not reachable — check the Pi is on",
                        infoUrl
                    )
                )
            }
            return newHomePageResponse(request, cards, hasNext = false)
        }
        if (category == "movie") {
            cards.add(cardOf("➕ Add a link", addUrl))
        }
        val inCategory = entries.filter { it.category == category }
        val titled = coroutineScope {
            inCategory.map { e ->
                async { Triple(titleFor(e), e.url, e.poster) }
            }.awaitAll()
        }
        val posters = coroutineScope {
            titled.map { (title, _, stored) ->
                async { stored ?: posterFor(title, yearOf(title)) }
            }.awaitAll()
        }
        for ((index, triple) in titled.withIndex()) {
            cards.add(
                cardOf(
                    triple.first, triple.second,
                    posters.getOrNull(index)
                )
            )
        }
        return newHomePageResponse(request, cards, hasNext = false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val tokens = query.lowercase().split(Regex("\\s+"))
            .filter { it.isNotBlank() }
        if (tokens.isEmpty()) return emptyList()
        val entries = fetchEntries() ?: return emptyList()
        val titled = coroutineScope {
            entries.map { e ->
                async { Triple(titleFor(e), e.url, e.poster) }
            }.awaitAll()
        }
        val matched = titled.filter { (title, _, _) ->
            tokens.all { title.lowercase().contains(it) }
        }
        val posters = coroutineScope {
            matched.map { (title, _, stored) ->
                async { stored ?: posterFor(title, yearOf(title)) }
            }.awaitAll()
        }
        return matched.mapIndexed { index, triple ->
            cardOf(triple.first, triple.second, posters.getOrNull(index))
        }
    }

    // ------------------------------------------------------------------
    // Detail pages
    // ------------------------------------------------------------------

    override suspend fun load(url: String): LoadResponse {
        if (url == addUrl) {
            MylUi.showAddDialog(mainUrl)
            return newMovieLoadResponse("Add a link", url, TvType.Movie, url) {
                this.plot = "A paste box should have popped up: paste a " +
                    "HubCloud (or any video) link and tap Add — it is " +
                    "saved to your Pi's list. Then go back and reopen " +
                    "MyList to see it. You can also add links from any " +
                    "browser at $mainUrl/ (the page asks for your PIN " +
                    "unless you are on your home Wi-Fi)."
            }
        }
        if (url == infoUrl) {
            return newMovieLoadResponse(
                "Pi not reachable", url, TvType.Movie, url
            ) {
                this.plot = "The plugin could not read the list from " +
                    "your Raspberry Pi at $mainUrl. Check that the Pi " +
                    "is switched on and this device has internet, " +
                    "then reopen MyList."
            }
        }
        val entry = fetchEntries()?.firstOrNull { it.url == url }
            ?: Entry(url, null)
        val title = titleFor(entry)
        val poster = entry.poster ?: posterFor(title, yearOf(title))
        return newMovieLoadResponse(title, url, TvType.Movie, url) {
            this.posterUrl = poster
            this.plot = "Your pasted link:\n$url"
            this.year = yearOf(title)
        }
    }

    // ------------------------------------------------------------------
    // HubCloud resolution (ported from the 4KHUB plugin)
    // ------------------------------------------------------------------

    // v9 (ported from 4KHUB v15): some file hosts put the raw
    // filename in the URL path, spaces and brackets included; the
    // player rejects those URLs outright. Percent-encode the unsafe
    // characters, leaving URL structure and existing escapes intact.
    private fun encodeUrl(u: String): String = buildString(u.length) {
        for (c in u) {
            when (c) {
                ' ' -> append("%20")
                '[' -> append("%5B")
                ']' -> append("%5D")
                '{' -> append("%7B")
                '}' -> append("%7D")
                '|' -> append("%7C")
                '^' -> append("%5E")
                '"' -> append("%22")
                '<' -> append("%3C")
                '>' -> append("%3E")
                else -> append(c)
            }
        }
    }

    // v9 (ported from 4KHUB v15): the 10Gbps button points at
    // pixel.hubcloud.mov, whose redirect chain ends on an HTML page
    // carrying the real file URL in its link parameter. Follow the
    // chain by hand (so a chain ending at the file itself never
    // downloads the file body) and unwrap that parameter; fall back
    // to the final URL, else the original href.
    private suspend fun unwrapPixel(href: String): String {
        var current = href
        repeat(6) {
            val inner = Regex("""[?&]link=([^&]+)""").find(current)
                ?.groupValues?.get(1)
                ?.let {
                    runCatching {
                        URLDecoder.decode(it, "UTF-8")
                    }.getOrNull()
                }
                ?.takeIf { it.startsWith("http") }
            if (inner != null) return inner
            val loc = try {
                app.get(current, allowRedirects = false)
                    .headers["Location"]?.takeIf { it.isNotBlank() }
            } catch (e: Exception) {
                null
            } ?: return if (current != href) current else href
            current = if (loc.startsWith("http")) loc else {
                val base = Regex("""^(https?://[^/]+)""").find(current)
                    ?.groupValues?.get(1).orEmpty()
                base + "/" + loc.trimStart('/')
            }
        }
        return current
    }

    private fun b64DecodeToString(s: String): String {
        var body = s.replace('-', '+').replace('_', '/')
        while (body.length % 4 != 0) body += "="
        val raw = Base64.decode(body, Base64.NO_WRAP)
        return String(raw, Charsets.UTF_8)
    }

    private suspend fun resolveHubCloud(
        driveUrl: String,
        fallbackQuality: Int,
        emit: (ExtractorLink) -> Unit,
        diag: MutableList<String>
    ): Int {
        var emitted = 0
        try {
            fun gamerOf(d: Document): String {
                var g = d.selectFirst("#download")?.attr("href").orEmpty()
                if (g.isNotBlank() && !g.startsWith("http")) {
                    val base = Regex("""^(https?://[^/]+)""")
                        .find(driveUrl)?.groupValues?.get(1).orEmpty()
                    g = base + "/" + g.trimStart('/')
                }
                return g
            }
            val driveDoc = app.get(driveUrl).document
            val gamerUrl = gamerOf(driveDoc)
            if (gamerUrl.isBlank()) {
                diag.add(
                    "hub: no download button on the drive page" +
                        " (title: " + driveDoc.title().take(40) + ")"
                )
                return 0
            }
            val page = app.get(gamerUrl).document
            var buttons: List<Element> = page.select("div.card-body h2 a.btn")
            if (buttons.isEmpty()) buttons = page.select("a.btn[href]")
            if (buttons.isEmpty()) {
                buttons = page.select("a[href]")
                    .filter {
                        it.text().contains("Download", ignoreCase = true) ||
                            it.text().contains("Watch", ignoreCase = true)
                    }
            }
            diag.add("hub: server buttons=" + buttons.size)
            val header = page.selectFirst("div.card-header")?.text()
                .orEmpty()
            val quality = Regex("""(\d{3,4})[pP]""").find(header)
                ?.groupValues?.get(1)?.toIntOrNull()
                ?.let { q ->
                    when (q) {
                        2160 -> Qualities.P2160.value
                        1440 -> Qualities.P1440.value
                        1080 -> Qualities.P1080.value
                        720 -> Qualities.P720.value
                        480 -> Qualities.P480.value
                        360 -> Qualities.P360.value
                        else -> fallbackQuality
                    }
                } ?: fallbackQuality

            val seen = mutableSetOf<String>()
            val direct: suspend (String, String) -> Unit = { rawUrl, server ->
                val u = encodeUrl(rawUrl)
                if (u.isNotBlank() && seen.add(u)) {
                    emitted++
                    diag.add("hub: $server link emitted")
                    emit(
                        newExtractorLink(
                            name,
                            "HubCloud [$server]",
                            u,
                            ExtractorLinkType.VIDEO
                        ) {
                            this.quality = quality
                            this.referer = gamerUrl
                        }
                    )
                }
            }

            for (el in buttons) {
                val href = el.attr("href")
                val text = el.text()
                if (href.isBlank()) continue
                when {
                    text.contains("BuzzServer", ignoreCase = true) -> {
                        try {
                            val resp = app.get(
                                "$href/download",
                                referer = href,
                                allowRedirects = false
                            )
                            val dlink = resp.headers["hx-redirect"]
                                .orEmpty()
                            if (dlink.isNotBlank()) {
                                direct(dlink, "BuzzServer")
                            }
                        } catch (e: Exception) {
                            // server may be down; others remain
                        }
                    }
                    text.contains("FSL", ignoreCase = true) ->
                        direct(href, "FSL Server")
                    text.contains("S3 Server", ignoreCase = true) ->
                        direct(href, "S3 Server")
                    text.contains("Mega Server", ignoreCase = true) ->
                        direct(href, "Mega Server")
                    text.contains("Download File", ignoreCase = true) ->
                        direct(href, "Download")
                    text.contains("pixel", ignoreCase = true) ||
                        text.contains("10Gbps", ignoreCase = true) ||
                        href.contains("pixel.", ignoreCase = true) ||
                        href.contains("gpdl.", ignoreCase = true) ->
                        direct(unwrapPixel(href), "10Gbps Server")
                    text.contains("T3 Server", ignoreCase = true) -> {
                        // t3dl.php redirects to the file itself.
                        try {
                            val loc = app.get(href, allowRedirects = false)
                                .headers["Location"]
                                ?.takeIf { it.isNotBlank() }
                            direct(loc ?: href, "T3 Server")
                        } catch (e: Exception) {
                            direct(href, "T3 Server")
                        }
                    }
                    text.contains("MGT", ignoreCase = true) ||
                        href.contains("transfer.it", ignoreCase = true) -> {
                        // MGT Server: transfer.it share, handled by
                        // the app's built-in extractor when present.
                        if (loadExtractor(href, gamerUrl, { }, emit)) {
                            emitted++
                            diag.add("hub: MGT Server link emitted")
                        } else {
                            diag.add(
                                "hub: MGT Server (transfer.it) " +
                                    "extractor found no link"
                            )
                        }
                    }
                    text.contains("Watch Online", ignoreCase = true) &&
                        href.contains("?u=") -> {
                        try {
                            val decoded = b64DecodeToString(
                                href.substringAfter("?u=")
                                    .substringBefore("&")
                            )
                            if (decoded.startsWith("http")) {
                                direct(decoded, "FSL Server")
                            }
                        } catch (e: Exception) {
                            // other buttons remain
                        }
                    }
                    else -> {
                        if (loadExtractor(href, gamerUrl, { }, emit)) {
                            emitted++
                        }
                    }
                }
            }
        } catch (e: Exception) {
            diag.add(
                "hub: " + e.javaClass.simpleName + ": " +
                    (e.message?.take(80) ?: "")
            )
        }
        diag.add("hub: emitted=" + emitted)
        return emitted
    }

    // ------------------------------------------------------------------
    // Playback routing
    // ------------------------------------------------------------------

    private suspend fun emitDiag(
        diag: List<String>,
        data: String,
        callback: (ExtractorLink) -> Unit
    ) {
        for (line in diag) {
            try {
                callback.invoke(
                    newExtractorLink(
                        name,
                        "MYL diag: $line",
                        data,
                        ExtractorLinkType.VIDEO
                    ) {
                        this.quality = Qualities.Unknown.value
                    }
                )
            } catch (e: Exception) {
                // Diagnostics must never break link loading.
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val diag = mutableListOf<String>()
        var emitted = 0
        val counting: (ExtractorLink) -> Unit = { link ->
            emitted++
            callback.invoke(link)
        }
        val clean = data.substringBefore('?').lowercase()
        try {
            when {
                data.contains("hubcloud", ignoreCase = true) &&
                    (data.contains("/drive/") ||
                        data.contains("/video/")) -> {
                    val title = titleFor(Entry(data, null))
                    resolveHubCloud(
                        data,
                        qualityValueOf(title),
                        counting,
                        diag
                    )
                    if (emitted == 0) {
                        loadExtractor(data, data, subtitleCallback, counting)
                    }
                }
                data.contains("gofile.io", ignoreCase = true) -> {
                    try {
                        val cap = MylGf.capture(data, diag)
                        if (cap != null) {
                            counting.invoke(
                                newExtractorLink(
                                    name,
                                    "GoFile" + if (cap.filename.isNotBlank()) {
                                        " · " + cap.filename
                                    } else {
                                        ""
                                    },
                                    cap.url,
                                    ExtractorLinkType.VIDEO
                                ) {
                                    this.quality = qualityValueOf(
                                        cap.filename.ifBlank { data }
                                    )
                                    this.referer = data
                                    if (cap.cookie.isNotBlank()) {
                                        this.headers = mapOf(
                                            "Cookie" to cap.cookie
                                        )
                                    }
                                }
                            )
                        } else {
                            loadExtractor(
                                data, data, subtitleCallback, counting
                            )
                        }
                    } finally {
                        MylGf.endSession()
                    }
                }
                data.contains("hubdrive", ignoreCase = true) -> {
                    val doc = app.get(data).document
                    val hub = doc.select("a[href]").firstOrNull {
                        it.attr("href").contains("hubcloud", true) &&
                            it.attr("href").contains("/drive/")
                    }?.attr("href")
                    if (hub != null) {
                        resolveHubCloud(
                            hub,
                            qualityValueOf(tailTitle(data)),
                            counting,
                            diag
                        )
                    } else {
                        diag.add("hubdrive: no HubCloud link on the page")
                        loadExtractor(data, data, subtitleCallback, counting)
                    }
                }
                data.contains("pixeldrain.com/u/", ignoreCase = true) -> {
                    val id = data.substringAfter("/u/")
                        .substringBefore('/').substringBefore('?')
                    counting.invoke(
                        newExtractorLink(
                            name,
                            "Pixeldrain",
                            "https://pixeldrain.com/api/file/$id",
                            ExtractorLinkType.VIDEO
                        ) {
                            this.quality = Qualities.Unknown.value
                        }
                    )
                }
                clean.endsWith(".mkv") || clean.endsWith(".mp4") -> {
                    counting.invoke(
                        newExtractorLink(
                            name,
                            "Direct file",
                            data,
                            ExtractorLinkType.VIDEO
                        ) {
                            this.quality = qualityValueOf(data)
                        }
                    )
                }
                clean.endsWith(".m3u8") -> {
                    counting.invoke(
                        newExtractorLink(
                            name,
                            "Stream",
                            data,
                            ExtractorLinkType.M3U8
                        ) {
                            this.quality = Qualities.Unknown.value
                        }
                    )
                }
                else -> {
                    loadExtractor(data, data, subtitleCallback, counting)
                    if (emitted == 0) {
                        // Last resort for player pages (e.g. the
                        // vcdnlare page): open the page in the
                        // browser view and capture the stream its
                        // own player requests (MylPlay).
                        try {
                            val cap = MylPlay.capture(data, diag)
                            if (cap != null) {
                                counting.invoke(
                                    newExtractorLink(
                                        name,
                                        "Stream page",
                                        cap.url,
                                        if (cap.isHls) {
                                            ExtractorLinkType.M3U8
                                        } else if (cap.isDash) {
                                            ExtractorLinkType.DASH
                                        } else {
                                            ExtractorLinkType.VIDEO
                                        }
                                    ) {
                                        this.quality =
                                            Qualities.Unknown.value
                                        this.referer = data
                                        if (cap.cookie.isNotBlank()) {
                                            this.headers = mapOf(
                                                "Cookie" to cap.cookie
                                            )
                                        }
                                    }
                                )
                            }
                        } finally {
                            MylPlay.endSession()
                        }
                    }
                    if (emitted == 0) {
                        diag.add(
                            "no extractor handled this address and " +
                                "the page view captured no stream"
                        )
                    }
                }
            }
        } catch (e: Exception) {
            diag.add(
                "route: " + e.javaClass.simpleName + ": " +
                    (e.message?.take(80) ?: "")
            )
        }
        if (emitted == 0) {
            emitDiag(diag, data, callback)
            return false
        }
        return true
    }
}

private data class ImdbImage(
    @JsonProperty("imageUrl") val imageUrl: String? = null
)

private data class ImdbEntry(
    @JsonProperty("l") val title: String? = null,
    @JsonProperty("y") val year: Int? = null,
    @JsonProperty("qid") val qid: String? = null,
    @JsonProperty("i") val image: ImdbImage? = null
)

private data class ImdbResponse(
    @JsonProperty("d") val results: List<ImdbEntry>? = null
)

package com.tbs

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.jsoup.Jsoup
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder

/**
 * TBS — TamilBlasters (tamilblasters.store since the
 * 1tamilblasters.shop domain moved there, verified live
 * 2026-12-30), a WordPress movie site verified 2026-12-11. The catalog comes from the
 * site's own WordPress REST API (posts, categories, search,
 * featured-media posters), which is far steadier than scraping
 * its HTML. Sections are category slugs resolved to ids at
 * runtime; the site's Adult category is excluded everywhere.
 *
 * Each post offers two playback routes, both verified live:
 * a watch-online player embed (luplaylu.com, a LuluStream host)
 * whose Dean Edwards packed script unpacks to a signed HLS
 * master, and 480p/720p/1080p download buttons (x264 and HEVC
 * copies) on a file host whose three plain page hops end at a
 * signed direct file URL that streams with range requests.
 * The file host's domain is read from the buttons themselves,
 * never hardcoded, because those domains rotate.
 *
 * 2026-12-30: the luplaylu/lplaygo embed hosts and both file
 * hosts went down (Cloudflare 521) and series posts carry no
 * Player-02 link, so series had no playable route at all.
 * Every resolved link is therefore validated as media before
 * it is returned, and a zero-link result returns false with
 * no pseudo-links: handing the player a diagnostic page URL
 * as VIDEO only produced a container-unsupported error.
 */
class TBSProvider : MainAPI() {
    override var mainUrl = "https://www.tamilblasters.store"
    override var name = "TBS"
    override val hasMainPage = true
    override var lang = "ta"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "latest" to "Latest",
        "tamil-movies-2026" to "Tamil Movies 2026",
        "tamil-dubbed-movies" to "Tamil Dubbed",
        "tamil-movies-2025" to "Tamil Movies 2025",
        "malayalam-movies-2026" to "Malayalam 2026",
        "english-movies-2026" to "English 2026"
    )

    private val jsonMapper = jacksonObjectMapper().apply {
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    }

    private val yearRegex = Regex("""(?:19|20)\d{2}""")

    // Series posts are titled like "Name (2026) S02 EP (01-08)"
    // or "Name (2026) S01 EP03"; movies never carry that marker.
    private val seriesTitleRegex = Regex(
        """\bS\d{1,3}\s*EP\b|\bEP\s*\(?\d+\s*[-\u2013]\s*\d+""",
        RegexOption.IGNORE_CASE
    )

    private fun isSeriesTitle(title: String): Boolean =
        seriesTitleRegex.containsMatchIn(title)

    // ------------------------------------------------------------------
    // WordPress REST catalog
    // ------------------------------------------------------------------

    @Volatile
    private var categoryIds: Map<String, Int>? = null

    private suspend fun categories(): Map<String, Int> {
        categoryIds?.let { return it }
        val map = try {
            val cats: List<WpCategory> = jsonMapper.readValue(
                app.get(
                    "$mainUrl/wp-json/wp/v2/categories" +
                        "?per_page=100&_fields=id,slug"
                ).text
            )
            cats.mapNotNull { c ->
                val id = c.id
                val slug = c.slug
                if (id != null && slug != null) slug to id else null
            }.toMap()
        } catch (e: Exception) {
            emptyMap()
        }
        if (map.isNotEmpty()) categoryIds = map
        return map
    }

    private suspend fun adultCategoryId(): Int =
        categories()["adult18"] ?: 72

    private suspend fun fetchPosts(params: String): List<WpPost> {
        // Slim fields, but _links must stay listed: without it
        // this site drops the embedded featured media and every
        // card loses its poster. Unfiltered, a page is ~2 MB
        // and home rows time out empty.
        val url = "$mainUrl/wp-json/wp/v2/posts?per_page=24" +
            "&_fields=title,link,categories,_links" +
            ",_embedded.wp:featuredmedia" +
            "&_embed=wp:featuredmedia&" + params
        val posts: List<WpPost> = jsonMapper.readValue(app.get(url).text)
        return posts
    }

    private fun cleanText(rendered: String?): String =
        rendered?.let { Jsoup.parse(it).text().trim() } ?: ""

    private fun WpPost.poster(): String? =
        embedded?.media?.firstOrNull()?.sourceUrl
            ?.takeIf { it.isNotBlank() }

    private fun WpPost.toCard(adultId: Int): SearchResponse? {
        val href = link?.takeIf { it.isNotBlank() } ?: return null
        if (categories?.contains(adultId) == true) return null
        val title = cleanText(title?.rendered)
            .takeIf { it.isNotBlank() } ?: return null
        if (isSeriesTitle(title)) {
            return newTvSeriesSearchResponse(
                title, href, TvType.TvSeries
            ) {
                this.posterUrl = poster()
                this.year = yearRegex.find(title)?.value?.toIntOrNull()
            }
        }
        return newMovieSearchResponse(title, href, TvType.Movie) {
            this.posterUrl = poster()
            this.year = yearRegex.find(title)?.value?.toIntOrNull()
        }
    }

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        val adultId = adultCategoryId()
        val params = if (request.data == "latest") {
            "page=$page&categories_exclude=$adultId"
        } else {
            val id = categories()[request.data]
                ?: return newHomePageResponse(
                    request, emptyList(), hasNext = false
                )
            "page=$page&categories=$id"
        }
        val posts = try {
            fetchPosts(params)
        } catch (e: Exception) {
            emptyList()
        }
        val items = posts.mapNotNull { it.toCard(adultId) }
        return newHomePageResponse(
            request, items, hasNext = posts.size >= 24
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val adultId = adultCategoryId()
        val params = "search=" + URLEncoder.encode(query, "UTF-8") +
            "&categories_exclude=$adultId"
        val posts = try {
            fetchPosts(params)
        } catch (e: Exception) {
            emptyList()
        }
        return posts.mapNotNull { it.toCard(adultId) }
    }

    // ------------------------------------------------------------------
    // Detail page
    // ------------------------------------------------------------------

    private fun slugOf(url: String): String =
        url.substringBefore('#').trimEnd('/').substringAfterLast('/')

    private suspend fun fetchPost(slug: String): WpPost? {
        val url = "$mainUrl/wp-json/wp/v2/posts?slug=" +
            URLEncoder.encode(slug, "UTF-8") +
            "&_fields=title,content,excerpt,_links" +
            ",_embedded.wp:featuredmedia" +
            "&_embed=wp:featuredmedia"
        val posts: List<WpPost> = jsonMapper.readValue(app.get(url).text)
        return posts.firstOrNull()
    }

    override suspend fun load(url: String): LoadResponse {
        val post = try {
            fetchPost(slugOf(url))
        } catch (e: Exception) {
            null
        }
        val title = cleanText(post?.title?.rendered)
            .takeIf { it.isNotBlank() }
            ?: slugOf(url).replace('-', ' ')
        val poster = post?.poster()
        val plot = cleanText(post?.excerpt?.rendered)
            .takeIf { it.isNotBlank() }
        val content = post?.content?.rendered ?: ""
        val episodesByNumber = if (content.isNotBlank()) {
            parseEpisodes(content, title)
        } else {
            emptyMap()
        }
        val realEpisodes = episodesByNumber.keys.count { it > 0 }
        if (isSeriesTitle(title) || realEpisodes >= 2) {
            val season = seasonOf(title)
            val episodes = if (episodesByNumber.isEmpty()) {
                // Series title but nothing split out: one honest
                // pack entry carrying every link in the post.
                listOf(
                    newEpisode(url) {
                        this.season = season
                        this.episode = 1
                        this.name = "All episodes (pack)"
                        this.posterUrl = poster
                    }
                )
            } else {
                episodesByNumber.values
                    .sortedWith(
                        compareBy<EpisodeData> { it.number == 0 }
                            .thenBy { it.number }
                    )
                    .map { ep ->
                        newEpisode(url + "#ep=" + ep.number) {
                            this.season = season
                            if (ep.number > 0) {
                                this.episode = ep.number
                                this.name = ep.name
                                    ?: ("Episode " + ep.number)
                            } else {
                                this.name = "Pack / extras"
                            }
                            this.posterUrl = poster
                        }
                    }
            }
            return newTvSeriesLoadResponse(
                title, url, TvType.TvSeries, episodes
            ) {
                this.posterUrl = poster
                this.backgroundPosterUrl = poster
                this.year = yearRegex.find(title)?.value?.toIntOrNull()
                this.plot = plot
            }
        }
        return newMovieLoadResponse(title, url, TvType.Movie, url) {
            this.posterUrl = poster
            this.backgroundPosterUrl = poster
            this.year = yearRegex.find(title)?.value?.toIntOrNull()
            this.plot = plot
        }
    }


    // ------------------------------------------------------------------
    // Web series episodes
    //
    // Verified live 2026-12-17 on Call Me Bae S02 EP01-08,
    // Kireedam S01 EP01-05, Raathiri S01 EP03, Signal S01
    // EP01-16 and Heart Beat S03 EP01-84: one post holds every
    // episode. Most posts repeat a heading "Episode - NN name"
    // followed by that episode's watch-online iframe, newest
    // episode first; download buttons either sit inside each
    // episode section or in a trailing block ordered by the
    // episode number inside each file name (S02E01, EP03).
    // Signal has no headings at all: its iframes run EP01
    // upward in the same order as its file buttons (checked:
    // first embed page carries S01E01, second S01E02).
    // Raathiri's EP02 section holds files still named EP01, so
    // a section whose buttons all carry one other episode
    // number belongs to the section, not the file name.
    // ------------------------------------------------------------------

    private data class EpisodeData(
        val number: Int,
        var name: String? = null,
        val embeds: MutableList<String> = mutableListOf(),
        val fileHrefs: MutableList<String> = mutableListOf(),
        val fileTexts: MutableMap<String, String> = mutableMapOf()
    )

    private data class FileEvent(
        val href: String,
        val text: String,
        val fileEp: Int?,
        val sectionEp: Int?,
        val segment: Int
    )

    private val episodeHeadingRegex = Regex(
        """^Episode\s*[-\u2013\u2014:]\s*0*(\d{1,3})(?!\d)\s*(.*)$""",
        RegexOption.IGNORE_CASE
    )
    private val fileEpisodeRegex = Regex(
        """(?:S\d{1,3}[ _-]?E|EP)[ _-]?0*(\d{1,3})(?!\d)""",
        RegexOption.IGNORE_CASE
    )
    private val seasonRegex = Regex(
        """\bS0*(\d{1,2})\s*EP\b""", RegexOption.IGNORE_CASE
    )
    private val episodeRangeRegex = Regex(
        """\bEP\s*\(?0*(\d{1,3})\s*[-\u2013]\s*0*(\d{1,3})""",
        RegexOption.IGNORE_CASE
    )

    private fun seasonOf(title: String): Int =
        seasonRegex.find(title)?.groupValues?.get(1)?.toIntOrNull() ?: 1

    /**
     * Split one post's content into episodes keyed by episode
     * number. Episode 0 collects pack or extra links that carry
     * no episode marker. Episodes with no links at all (the
     * site sometimes lists a heading before uploading) drop out.
     */
    private fun parseEpisodes(
        content: String,
        title: String
    ): Map<Int, EpisodeData> {
        val doc = Jsoup.parse(content, mainUrl)
        val episodes = LinkedHashMap<Int, EpisodeData>()
        fun episode(n: Int): EpisodeData =
            episodes.getOrPut(n) { EpisodeData(n) }

        val fileEvents = mutableListOf<FileEvent>()
        val orphanEmbeds = mutableListOf<String>()
        var currentEp: Int? = null
        var segment = 0
        var sawHeading = false

        for (el in doc.select("p, h1, h2, h3, h4, iframe[src], a[href]")) {
            when {
                el.tagName() == "iframe" -> {
                    val src = el.attr("src").trim()
                    if (src.startsWith("http") &&
                        !src.contains("youtube")
                    ) {
                        val ep = currentEp
                        if (ep != null) {
                            if (src !in episode(ep).embeds) {
                                episode(ep).embeds.add(src)
                            }
                        } else if (src !in orphanEmbeds) {
                            orphanEmbeds.add(src)
                        }
                    }
                }
                el.tagName() == "a" -> {
                    val href = el.attr("href").trim()
                    if (href.contains("streamcash.to/watch/")) {
                        // Player-02 watch link: treat like an embed.
                        val ep = currentEp
                        if (ep != null) {
                            if (href !in episode(ep).embeds) {
                                episode(ep).embeds.add(href)
                            }
                        } else if (href !in orphanEmbeds) {
                            orphanEmbeds.add(href)
                        }
                    } else if (href.contains("/files/")) {
                        val fileName = href.substringAfterLast('/')
                        val fileEp = fileEpisodeRegex.find(fileName)
                            ?.groupValues?.get(1)?.toIntOrNull()
                        fileEvents.add(
                            FileEvent(
                                href, el.text(), fileEp, currentEp, segment
                            )
                        )
                    }
                }
                else -> {
                    // Heading candidate: a text block with no
                    // player or download button inside it.
                    if (el.select("iframe, a[href]").isNotEmpty()) continue
                    val m = episodeHeadingRegex.find(el.text().trim())
                        ?: continue
                    val n = m.groupValues[1].toIntOrNull() ?: continue
                    currentEp = n
                    segment++
                    sawHeading = true
                    val epName = m.groupValues[2].trim()
                    if (epName.isNotBlank() && episode(n).name == null) {
                        episode(n).name = epName
                    }
                }
            }
        }

        // Assign download buttons. The file name episode wins,
        // except a closed section (another heading follows it)
        // whose buttons all carry one different episode number:
        // that section's heading is the truth (Raathiri EP02).
        val lastSegment = segment
        for ((seg, events) in fileEvents.groupBy { it.segment }) {
            val sectionEp = events.firstOrNull()?.sectionEp
            val fileEps = events.mapNotNull { it.fileEp }.distinct()
            val sectionWins = sawHeading && seg < lastSegment &&
                sectionEp != null && fileEps.size == 1 &&
                fileEps.first() != sectionEp &&
                events.all { it.fileEp != null }
            for (event in events) {
                val n = if (sectionWins) {
                    sectionEp ?: 0
                } else {
                    event.fileEp ?: event.sectionEp ?: 0
                }
                val ep = episode(n)
                if (event.href !in ep.fileHrefs) {
                    ep.fileHrefs.add(event.href)
                    ep.fileTexts[event.href] = event.text
                }
            }
        }

        // Embeds before any heading (or in heading-free posts)
        // run in ascending episode order, matching the file
        // buttons; fall back to the title's EP range.
        if (orphanEmbeds.isNotEmpty()) {
            var targets = episodes.keys.filter { it > 0 }.sorted()
            if (targets.isEmpty()) {
                val range = episodeRangeRegex.find(title)
                if (range != null) {
                    val from = range.groupValues[1].toIntOrNull() ?: 1
                    val to = range.groupValues[2].toIntOrNull() ?: from
                    targets = (from..to).toList()
                }
            }
            orphanEmbeds.forEachIndexed { i, src ->
                val n = targets.getOrNull(i) ?: 0
                if (src !in episode(n).embeds) episode(n).embeds.add(src)
            }
        }

        return episodes.filterValues {
            it.embeds.isNotEmpty() || it.fileHrefs.isNotEmpty()
        }
    }

    // ------------------------------------------------------------------
    // Playback
    // ------------------------------------------------------------------

    private val packedRegex = Regex(
        """eval\(function\(p,a,c,k,e,d\)\{.*?\}\('(.*?)',(\d+),(\d+),'(.*?)'\.split\('\|'\)""",
        RegexOption.DOT_MATCHES_ALL
    )
    private val m3u8Regex = Regex("""https?://[^\s"'\\]+\.m3u8[^\s"'\\]*""")

    /** Decode one Dean Edwards packed script, or return null. */
    private fun unpackPacked(text: String): String? {
        val m = packedRegex.find(text) ?: return null
        val payload = m.groupValues[1].replace("\\'", "'")
        val radix = m.groupValues[2].toIntOrNull() ?: return null
        val count = m.groupValues[3].toIntOrNull() ?: return null
        val keywords = m.groupValues[4].split("|")
        val chars =
            "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
        if (radix < 2 || radix > chars.length) return null
        fun encode(n0: Int): String {
            var n = n0
            var s = ""
            while (n >= radix) {
                s = chars[n % radix] + s
                n /= radix
            }
            return chars[n].toString() + s
        }
        val dict = HashMap<String, String>()
        for (i in count - 1 downTo 0) {
            if (i < keywords.size && keywords[i].isNotEmpty()) {
                dict[encode(i)] = keywords[i]
            }
        }
        return Regex("""\b\w+\b""").replace(payload) {
            dict[it.value] ?: it.value
        }
    }

    /** All m3u8 URLs in a player page, packed or plain. */
    private fun extractM3u8(text: String): List<String> {
        val direct = m3u8Regex.findAll(text).map { it.value }.toList()
        if (direct.isNotEmpty()) return direct
        val unpacked = unpackPacked(text) ?: return emptyList()
        return m3u8Regex.findAll(unpacked).map { it.value }.toList()
    }

    /** True when the URL answers as an HLS playlist. */
    private suspend fun isPlayablePlaylist(
        url: String,
        referer: String
    ): Boolean {
        return try {
            val resp = app.get(
                url, headers = mapOf("Referer" to referer)
            )
            resp.code in 200..299 &&
                resp.text.contains("#EXTM3U")
        } catch (e: Exception) {
            false
        }
    }

    /**
     * True when a HEAD request answers as media. A 405 (HEAD
     * unsupported) is inconclusive and keeps the link; an
     * error status or an HTML/plain error page drops it.
     */
    private fun isPlayableFile(url: String, referer: String): Boolean {
        return try {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.requestMethod = "HEAD"
            conn.connectTimeout = 10000
            conn.readTimeout = 10000
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", "Mozilla/5.0")
            conn.setRequestProperty("Referer", referer)
            val code = conn.responseCode
            val type = conn.contentType?.lowercase() ?: ""
            conn.disconnect()
            when {
                code == 405 -> true
                code !in 200..299 -> false
                type.contains("text/html") -> false
                type.contains("text/plain") -> false
                else -> true
            }
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Resolve a Player-02 streamcash watch page. Verified live
     * 2026-12-30: the page carries a base64 JSON blob
     * (window.__PCr) whose src field is the HLS master on
     * cdn.streamcash.to; the CDN path pattern is the fallback.
     */
    private suspend fun resolveStreamcash(
        watchUrl: String,
        diag: MutableList<String>
    ): List<ExtractorLink> {
        var m3u8: String? = null
        try {
            val page = app.get(
                watchUrl, headers = mapOf("Referer" to "$mainUrl/")
            ).text
            val blob = Regex("""window\.__PCr='([^']+)'""")
                .find(page)?.groupValues?.get(1)
            if (blob != null) {
                val decoded = String(
                    android.util.Base64.decode(
                        blob, android.util.Base64.DEFAULT
                    )
                )
                m3u8 = m3u8Regex.find(decoded)?.value
            }
        } catch (e: Exception) {
            diag.add("player2 fetch failed: " + hostOf(watchUrl))
        }
        if (m3u8 == null) {
            val id = watchUrl.substringAfter("/watch/")
                .substringBefore('?').substringBefore('/')
            if (id.isNotBlank()) {
                m3u8 = "https://cdn.streamcash.to/videos/" +
                    id + "/index.m3u8"
            }
        }
        val link = m3u8 ?: run {
            diag.add("player2 gave no stream: " + hostOf(watchUrl))
            return emptyList()
        }
        if (!isPlayablePlaylist(link, watchUrl)) {
            diag.add("player2 stream not playable: " + hostOf(link))
            return emptyList()
        }
        return listOf(
            newExtractorLink(
                name, "Watch Online (Player 2)", link,
                ExtractorLinkType.M3U8
            ) {
                this.referer = watchUrl
                this.headers = mapOf("Referer" to watchUrl)
                this.quality = Qualities.Unknown.value
            }
        )
    }

    /** Resolve one watch-online embed to HLS links. */
    private suspend fun resolveEmbed(
        embedUrl: String,
        diag: MutableList<String>
    ): List<ExtractorLink> {
        if (embedUrl.contains("streamcash.to/watch/")) {
            return resolveStreamcash(embedUrl, diag)
        }
        val resp = try {
            app.get(embedUrl, headers = mapOf("Referer" to "$mainUrl/"))
        } catch (e: Exception) {
            diag.add("embed fetch failed: " + hostOf(embedUrl))
            return emptyList()
        }
        if (resp.code !in 200..299) {
            diag.add(
                "embed host down (HTTP " + resp.code + "): " +
                    hostOf(embedUrl)
            )
            return emptyList()
        }
        val links = extractM3u8(resp.text)
        if (links.isEmpty()) {
            diag.add("embed gave no stream: " + hostOf(embedUrl))
            return emptyList()
        }
        val seen = mutableSetOf<String>()
        val out = mutableListOf<ExtractorLink>()
        for (link in links) {
            if (!seen.add(link.substringBefore("?"))) continue
            if (!isPlayablePlaylist(link, resp.url)) {
                diag.add("embed stream not playable: " + hostOf(link))
                continue
            }
            out.add(
                newExtractorLink(
                    name, "Watch Online", link, ExtractorLinkType.M3U8
                ) {
                    this.referer = resp.url
                    this.headers = mapOf("Referer" to resp.url)
                    this.quality = Qualities.Unknown.value
                }
            )
        }
        return out
    }

    private data class FileButton(
        val filesUrl: String,
        val quality: Int,
        val hevc: Boolean,
        val sizeLabel: String,
        val sizeBytes: Long
    )

    private fun hostOf(url: String): String =
        runCatching { URI(url).host }.getOrNull() ?: url

    private fun qualityValue(q: Int): Int = when (q) {
        2160 -> Qualities.P2160.value
        1440 -> Qualities.P1440.value
        1080 -> Qualities.P1080.value
        720 -> Qualities.P720.value
        480 -> Qualities.P480.value
        360 -> Qualities.P360.value
        else -> Qualities.Unknown.value
    }

    /**
     * Walk one download button's three page hops on its file
     * host and return the signed direct file link, or null.
     */
    private suspend fun resolveFile(
        button: FileButton,
        diag: MutableList<String>
    ): ExtractorLink? {
        return try {
            val resp1 = app.get(button.filesUrl)
            if (resp1.code !in 200..299) {
                diag.add(
                    "file host down (HTTP " + resp1.code + "): " +
                        hostOf(button.filesUrl)
                )
                return null
            }
            val page1 = resp1.text
            val hop2 = findHop(page1, button.filesUrl, "/download/")
                ?: run {
                    diag.add(
                        "file " + button.quality +
                            "p: no download hop on " +
                            hostOf(button.filesUrl)
                    )
                    return null
                }
            val page2 = app.get(hop2).text
            val finalUrl = findHop(page2, hop2, "/download-now/")
                ?: run {
                    diag.add(
                        "file " + button.quality +
                            "p: no final hop on " +
                            hostOf(button.filesUrl)
                    )
                    return null
                }
            if (!isPlayableFile(finalUrl, hop2)) {
                diag.add(
                    "file " + button.quality +
                        "p final link not playable: " +
                        hostOf(finalUrl)
                )
                return null
            }
            val label = button.quality.toString() + "p " +
                (if (button.hevc) "HEVC" else "x264") +
                (if (button.sizeLabel.isNotBlank()) {
                    " · " + button.sizeLabel
                } else {
                    ""
                })
            newExtractorLink(
                name, label, finalUrl, ExtractorLinkType.VIDEO
            ) {
                this.referer = hop2
                this.quality = qualityValue(button.quality)
            }
        } catch (e: Exception) {
            diag.add(
                "file " + button.quality + "p failed: " +
                    (e.message ?: "error")
            )
            null
        }
    }

    /** First anchor href containing marker, resolved absolute. */
    private fun findHop(
        html: String,
        baseUrl: String,
        marker: String
    ): String? {
        val doc = Jsoup.parse(html, baseUrl)
        for (a in doc.select("a[href]")) {
            val href = a.attr("href")
            if (href.contains(marker)) {
                return runCatching {
                    URI(baseUrl).resolve(href).toString()
                }.getOrNull() ?: href
            }
        }
        return null
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // Resolvers run concurrently and append stage notes.
        val diag: MutableList<String> =
            java.util.Collections.synchronizedList(mutableListOf())
        val post = try {
            fetchPost(slugOf(data))
        } catch (e: Exception) {
            null
        }
        val content = post?.content?.rendered ?: try {
            diag.add("post content via page HTML (REST missed)")
            app.get(data.substringBefore('#')).text
        } catch (e: Exception) {
            diag.add("post fetch failed")
            ""
        }
        val postTitle = cleanText(post?.title?.rendered)
        val doc = Jsoup.parse(content, mainUrl)

        // Episode data carries the post URL plus an ep marker;
        // only that episode's embeds and buttons resolve.
        val episodeFilter = data.substringAfter("#ep=", "")
            .toIntOrNull()
        val episodesByNumber = if (episodeFilter != null) {
            parseEpisodes(content, postTitle)
        } else {
            emptyMap()
        }
        val episodeData = episodeFilter?.let { episodesByNumber[it] }
        if (episodeFilter != null && episodeData == null) {
            diag.add(
                "episode " + episodeFilter + " not found in post (" +
                    episodesByNumber.size + " episode(s) parsed)"
            )
        }

        val embeds = LinkedHashSet<String>()
        if (episodeFilter != null) {
            episodeData?.embeds?.let { embeds.addAll(it) }
        } else {
            for (f in doc.select("iframe[src]")) {
                val src = f.attr("src").trim()
                if (src.startsWith("http") && !src.contains("youtube")) {
                    embeds.add(src)
                }
            }
            for (a in doc.select("a[href]")) {
                val href = a.attr("href").trim()
                if (href.contains("streamcash.to/watch/")) {
                    embeds.add(href)
                }
            }
        }

        val anchorTexts = mutableMapOf<String, String>()
        val fileHrefs = mutableListOf<String>()
        if (episodeFilter != null) {
            episodeData?.let {
                fileHrefs.addAll(it.fileHrefs)
                anchorTexts.putAll(it.fileTexts)
            }
        } else {
            for (a in doc.select("a[href]")) {
                val href = a.attr("href").trim()
                if (href.contains("/files/")) {
                    fileHrefs.add(href)
                    anchorTexts[href] = a.text()
                }
            }
        }

        val buttonsByUrl = LinkedHashMap<String, FileButton>()
        for (rawHref in fileHrefs) {
            val href = rawHref
                .replace(" ", "%20")
                .replace("[", "%5B")
                .replace("]", "%5D")
            val anchorText = anchorTexts[rawHref] ?: ""
            val fileName = rawHref.substringAfterLast('/')
            val quality = Regex("""(\d{3,4})p""")
                .find(anchorText)?.groupValues?.get(1)?.toIntOrNull()
                ?: Regex("""(\d{3,4})p""")
                    .find(fileName)?.groupValues?.get(1)?.toIntOrNull()
                ?: continue
            val hevc = fileName.contains("HEVC", true) ||
                fileName.contains("x265", true) ||
                fileName.contains("H.265", true)
            val sizeMatch = Regex(
                """_(\d+(?:\.\d+)?)(GB|MB)_""", RegexOption.IGNORE_CASE
            ).find(fileName)
            val sizeLabel = sizeMatch?.let {
                it.groupValues[1] + it.groupValues[2].uppercase()
            } ?: ""
            val sizeBytes = sizeMatch?.let {
                val n = it.groupValues[1].toDoubleOrNull() ?: 0.0
                val mult =
                    if (it.groupValues[2].equals("GB", true)) {
                        1_000_000_000.0
                    } else {
                        1_000_000.0
                    }
                (n * mult).toLong()
            } ?: 0L
            if (!buttonsByUrl.containsKey(href)) {
                buttonsByUrl[href] =
                    FileButton(href, quality, hevc, sizeLabel, sizeBytes)
            }
        }
        // Best first: quality, then HEVC (better compression at
        // the same quality), then larger file.
        val buttons = buttonsByUrl.values.sortedWith(
            compareByDescending<FileButton> { it.quality }
                .thenByDescending { it.hevc }
                .thenByDescending { it.sizeBytes }
        )

        diag.add(
            "post parsed" + (episodeFilter?.let { " ep " + it } ?: "") +
                ": " + embeds.size + " embed(s), " +
                buttons.size + " file button(s)"
        )

        val fileLinks = coroutineScope {
            buttons.map { b ->
                async { resolveFile(b, diag) }
            }.awaitAll()
        }.filterNotNull()

        val embedLinks = coroutineScope {
            embeds.map { e ->
                async { resolveEmbed(e, diag) }
            }.awaitAll()
        }.flatten()

        val all = fileLinks + embedLinks
        if (all.isEmpty()) {
            // Honest zero-link result. Diagnostic notes stay in
            // diag only: returning them as playable VIDEO links
            // made the player try to parse the post page and
            // fail with a container-unsupported error instead
            // of a plain no-links message.
            return false
        }
        for (link in all) callback.invoke(link)
        return true
    }
}

// WordPress REST DTOs (only the fields TBS reads).

data class WpCategory(
    @JsonProperty("id") val id: Int? = null,
    @JsonProperty("slug") val slug: String? = null
)

data class WpRendered(
    @JsonProperty("rendered") val rendered: String? = null
)

data class WpMedia(
    @JsonProperty("source_url") val sourceUrl: String? = null
)

data class WpEmbedded(
    @JsonProperty("wp:featuredmedia") val media: List<WpMedia>? = null
)

data class WpPost(
    @JsonProperty("title") val title: WpRendered? = null,
    @JsonProperty("link") val link: String? = null,
    @JsonProperty("categories") val categories: List<Int>? = null,
    @JsonProperty("content") val content: WpRendered? = null,
    @JsonProperty("excerpt") val excerpt: WpRendered? = null,
    @JsonProperty("_embedded") val embedded: WpEmbedded? = null
)

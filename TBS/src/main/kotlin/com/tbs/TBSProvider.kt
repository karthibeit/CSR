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
import java.net.URI
import java.net.URLEncoder

/**
 * TBS — TamilBlasters (1tamilblasters.shop), a WordPress movie
 * site verified live on 2026-12-11. The catalog comes from the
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
 */
class TBSProvider : MainAPI() {
    override var mainUrl = "https://www.1tamilblasters.shop"
    override var name = "TBS"
    override val hasMainPage = true
    override var lang = "ta"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie)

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
        url.trimEnd('/').substringAfterLast('/')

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
        return newMovieLoadResponse(title, url, TvType.Movie, url) {
            this.posterUrl = poster
            this.backgroundPosterUrl = poster
            this.year = yearRegex.find(title)?.value?.toIntOrNull()
            this.plot = plot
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

    /** Resolve one watch-online embed to HLS links. */
    private suspend fun resolveEmbed(
        embedUrl: String,
        diag: MutableList<String>
    ): List<ExtractorLink> {
        val resp = try {
            app.get(embedUrl, headers = mapOf("Referer" to "$mainUrl/"))
        } catch (e: Exception) {
            diag.add("embed fetch failed: " + hostOf(embedUrl))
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
            val page1 = app.get(button.filesUrl).text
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
        val content = try {
            fetchPost(slugOf(data))?.content?.rendered
        } catch (e: Exception) {
            null
        } ?: try {
            diag.add("post content via page HTML (REST missed)")
            app.get(data).text
        } catch (e: Exception) {
            diag.add("post fetch failed")
            ""
        }
        val doc = Jsoup.parse(content, mainUrl)

        val embeds = LinkedHashSet<String>()
        for (f in doc.select("iframe[src]")) {
            val src = f.attr("src").trim()
            if (src.startsWith("http") && !src.contains("youtube")) {
                embeds.add(src)
            }
        }

        val buttonsByUrl = LinkedHashMap<String, FileButton>()
        for (a in doc.select("a[href]")) {
            val href = a.attr("href").trim()
            if (!href.contains("/files/")) continue
            val fileName = href.substringAfterLast('/')
            val quality = Regex("""(\d{3,4})p""")
                .find(a.text())?.groupValues?.get(1)?.toIntOrNull()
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
            "post parsed: " + embeds.size + " embed(s), " +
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
            // Surface the stage notes as link names so a silent
            // zero-link result cannot reach the user unexplained.
            for (line in diag) {
                callback.invoke(
                    newExtractorLink(
                        name, "TBS diag: $line", data,
                        ExtractorLinkType.VIDEO
                    ) {
                        this.quality = Qualities.Unknown.value
                    }
                )
            }
            return diag.isNotEmpty()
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

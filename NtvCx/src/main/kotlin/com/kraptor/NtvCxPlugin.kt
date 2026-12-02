package com.kraptor

import android.content.Context
import android.util.Base64
import android.util.Log
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.*
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

@CloudstreamPlugin
class NtvCxPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(NtvCx())
    }
}

class NtvCx : MainAPI() {
    override var mainUrl = "https://ntv.cx"
    override var name = "NTVStream"
    override val hasMainPage = true
    override var lang = "en"
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Live)
    override val vpnStatus = VPNStatus.MightBeNeeded

    private val servers = listOf("raptor", "falcon", "phoenix", "titan")
    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:161.0) Gecko/20100101 Firefox/161.0"

    override val mainPage = mainPageOf(
        "live"                to "Live Now",
        "channels"            to "Live TV Channels (24/7)",
        "24/7 Streams"        to "24/7 Streams",
        "Football"            to "Football",
        "Basketball"          to "Basketball",
        "American Football"   to "American Football",
        "Ice Hockey"          to "Ice Hockey",
        "Wrestling"           to "Wrestling",
        "Cricket"             to "Cricket",
        "Tennis"              to "Tennis",
        "Rugby"               to "Rugby",
        "Australian Football" to "Australian Football",
        "Miscellaneous"       to "Miscellaneous / PPV"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val mapper = jacksonObjectMapper().registerKotlinModule()

        if (request.data == "channels") {
            val limit = 50
            val offset = (page - 1) * limit
            if (offset > 1300) {
                return newHomePageResponse(HomePageList(request.name, emptyList(), true), hasNext = false)
            }

            val txt = app.get(
                "$mainUrl/api/get-channels?limit=$limit&offset=$offset",
                headers = mapOf("User-Agent" to userAgent, "Referer" to "$mainUrl/channels")
            ).text
            val channelsRes = mapper.readValue<ChannelsResponse>(txt)

            val items = channelsRes.channels.orEmpty().mapNotNull { ch ->
                val title = ch.channelName?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val cid = ch.channelId ?: return@mapNotNull null
                val srv = ch.server ?: "cdnlive"
                val encodedUrl = URLEncoder.encode(ch.channelUrl ?: "", "UTF-8")
                val encodedTitle = URLEncoder.encode(title, "UTF-8")

                val href = "$mainUrl/watch-channel/$srv/$cid?title=$encodedTitle&url=$encodedUrl"
                val poster = ch.channelImage?.takeIf { it.isNotBlank() }?.let { fixUrlNull(it) }

                newLiveSearchResponse(title, href, TvType.Live) {
                    this.posterUrl = poster
                    this.posterHeaders = mapOf("User-Agent" to userAgent)
                }
            }

            return newHomePageResponse(
                list = HomePageList(
                    name = request.name,
                    list = items,
                    isHorizontalImages = true
                ),
                hasNext = (channelsRes.hasMore == true) && (offset + limit <= 1300)
            )
        }

        if (page > 1) {
            return newHomePageResponse(HomePageList(request.name, emptyList(), true), hasNext = false)
        }

        val txt = app.get(
            "$mainUrl/api/get-matches?server=raptor&type=both",
            headers = mapOf("User-Agent" to userAgent, "Referer" to "$mainUrl/matches/raptor")
        ).text
        val matchesRes = mapper.readValue<MatchesResponse>(txt)

        val rawMatches = when (request.data) {
            "live" -> matchesRes.live.orEmpty()
            else -> matchesRes.all.orEmpty().filter {
                it.category.equals(request.data, ignoreCase = true)
            }
        }

        val items = rawMatches
            .filter { !it.sources.isNullOrEmpty() }
            .mapNotNull { match ->
                val title = match.title ?: return@mapNotNull null
                val matchId = match.id ?: match.sources?.firstOrNull()?.id ?: return@mapNotNull null
                val displayTitle = if (!match.tournament.isNullOrBlank() && match.tournament != "24/7 channel") {
                    "[${match.tournament}] $title"
                } else {
                    title
                }
                val href = "$mainUrl/watch/raptor/$matchId"
                val posterUrl = fixUrlNull(match.poster)

                newLiveSearchResponse(displayTitle, href, TvType.Live) {
                    this.posterUrl = posterUrl
                    this.posterHeaders = mapOf("User-Agent" to userAgent)
                }
            }

        return newHomePageResponse(
            list = HomePageList(
                name = request.name,
                list = items,
                isHorizontalImages = true
            ),
            hasNext = false
        )
    }

    override suspend fun search(query: String): List<SearchResponse> = coroutineScope {
        val mapper = jacksonObjectMapper().registerKotlinModule()
        val q = query.lowercase().trim()
        val normalizedQuery = normalizeTurkish(q)

        val matchesDeferred = async(Dispatchers.IO) {
            try {
                val txt = app.get("$mainUrl/api/get-matches?server=raptor&type=both").text
                val res = mapper.readValue<MatchesResponse>(txt)
                (res.live.orEmpty() + res.all.orEmpty()).distinctBy { it.id ?: it.title }
            } catch (e: Exception) {
                emptyList()
            }
        }

        val channelsDeferred = async(Dispatchers.IO) {
            (0..250 step 50).map { offset ->
                async {
                    try {
                        val txt = app.get("$mainUrl/api/get-channels?limit=50&offset=$offset").text
                        mapper.readValue<ChannelsResponse>(txt).channels.orEmpty()
                    } catch (e: Exception) {
                        emptyList()
                    }
                }
            }.awaitAll().flatten()
        }

        val results = mutableListOf<SearchResponse>()

        val matches = matchesDeferred.await()
        val sortedMatches = matches.sortedWith(
            compareByDescending<Matches> {
                val t = it.title?.lowercase() ?: ""
                when {
                    t.startsWith(q) -> 2
                    t.contains(q) -> 1
                    else -> 0
                }
            }.thenBy { it.title ?: "" }
        ).filter { match ->
            val titleNorm = normalizeTurkish(match.title ?: "")
            val tourNorm = normalizeTurkish(match.tournament ?: "")
            val catNorm = normalizeTurkish(match.category ?: "")
            val srcMatch = match.sources?.any { src ->
                normalizeTurkish(src.id ?: "").contains(normalizedQuery)
            } ?: false
            titleNorm.contains(normalizedQuery) || tourNorm.contains(normalizedQuery) || catNorm.contains(normalizedQuery) || srcMatch
        }

        sortedMatches.forEach { match ->
            val title = match.title ?: return@forEach
            val matchId = match.id ?: match.sources?.firstOrNull()?.id ?: return@forEach
            val href = "$mainUrl/watch/raptor/$matchId"
            results.add(
                newLiveSearchResponse(title, href, TvType.Live) {
                    this.posterUrl = fixUrlNull(match.poster)
                    this.posterHeaders = mapOf("User-Agent" to userAgent)
                }
            )
        }

        channelsDeferred.await()
            .filter { ch -> normalizeTurkish(ch.channelName ?: "").contains(normalizedQuery) }
            .forEach { ch ->
                val title = ch.channelName ?: return@forEach
                val cid = ch.channelId ?: return@forEach
                val srv = ch.server ?: "cdnlive"
                val encodedUrl = URLEncoder.encode(ch.channelUrl ?: "", "UTF-8")
                val encodedTitle = URLEncoder.encode(title, "UTF-8")
                val href = "$mainUrl/watch-channel/$srv/$cid?title=$encodedTitle&url=$encodedUrl"
                results.add(
                    newLiveSearchResponse(title, href, TvType.Live) {
                        this.posterUrl = ch.channelImage?.takeIf { it.isNotBlank() }?.let { fixUrlNull(it) }
                    }
                )
            }

        results.distinctBy { it.url }
    }

    private fun normalizeTurkish(s: String): String {
        var res = s.lowercase()
        val map = mapOf(
            'ç' to 'c', 'ğ' to 'g', 'ı' to 'i', 'ö' to 'o', 'ş' to 's', 'ü' to 'u', 'İ' to 'i'
        )
        map.forEach { (k, v) -> res = res.replace(k.toString(), v.toString()) }
        res = java.text.Normalizer.normalize(res, java.text.Normalizer.Form.NFD)
            .replace("\\p{InCombiningDiacriticalMarks}+".toRegex(), "")
        return res.replace("[^a-z0-9 ]".toRegex(), "").trim()
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun load(url: String): LoadResponse? {
        if (url.contains("/watch-channel/")) {
            val uri = URI(url)
            val params = uri.rawQuery?.split("&")?.associate {
                val parts = it.split("=", limit = 2)
                parts[0] to URLDecoder.decode(parts.getOrElse(1) { "" }, "UTF-8")
            }.orEmpty()
            val title = params["title"]?.takeIf { it.isNotBlank() } ?: "Live Channel"

            return newMovieLoadResponse(title, url, TvType.Live, url) {
                this.plot = "24/7 Live TV Channel"
                this.tags = listOf("Live TV")
            }
        }

        val matchId = url.substringAfterLast("/")
        val mapper = jacksonObjectMapper().registerKotlinModule()
        val txt = app.get("$mainUrl/api/get-matches?server=raptor&type=both").text
        val matchesRes = mapper.readValue<MatchesResponse>(txt)
        val allMatches = (matchesRes.live.orEmpty() + matchesRes.all.orEmpty()).distinctBy { it.id }

        val match = allMatches.find { m ->
            m.id == matchId || m.sources?.any { it.id == matchId } == true
        } ?: return null

        val title = match.title ?: "Unknown Match"
        val posterUrl = fixUrlNull(match.poster)

        val description = match.date?.let { dateTimestamp ->
            if (dateTimestamp <= 0L || match.live == true) {
                "Stream is currently LIVE."
            } else {
                val currentTime = System.currentTimeMillis()
                val matchTime = if (dateTimestamp > 1000000000000L) dateTimestamp else dateTimestamp * 1000

                when {
                    matchTime > currentTime -> {
                        val remainingMinutes = (matchTime - currentTime) / (1000 * 60)
                        val hours = remainingMinutes / 60
                        val minutes = remainingMinutes % 60
                        when {
                            hours > 24 -> "Starts in: ${hours / 24} days ${hours % 24} hours"
                            hours > 0 -> "Starts in: $hours hours $minutes minutes"
                            minutes > 0 -> "Starts in: $minutes minutes"
                            else -> "Match starting soon"
                        }
                    }
                    else -> "Match is currently live or completed."
                }
            }
        } ?: "Live Stream"

        val tags = listOfNotNull(match.category, match.tournament).distinct()
        val sourcesCount = match.sources?.size ?: 0
        val finalDescription = if (sourcesCount > 1) {
            "$description\n\nAvailable streams on primary server: $sourcesCount"
        } else {
            description
        }

        return newMovieLoadResponse(title, url, TvType.Live, url) {
            this.posterUrl = posterUrl
            this.posterHeaders = mapOf("User-Agent" to userAgent)
            this.plot = finalDescription
            this.tags = tags
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        val mapper = jacksonObjectMapper().registerKotlinModule()
        var found = false

        val linkCallback: (ExtractorLink) -> Unit = { link ->
            found = true
            callback.invoke(link)
        }

        if (data.contains("/watch-channel/")) {
            val pathParts = data.substringAfter("/watch-channel/").substringBefore("?").split("/")
            val server = pathParts.getOrNull(0) ?: "cdnlive"
            val channelId = pathParts.getOrNull(1) ?: ""

            val uri = URI(data)
            val params = uri.rawQuery?.split("&")?.associate {
                val parts = it.split("=", limit = 2)
                parts[0] to URLDecoder.decode(parts.getOrElse(1) { "" }, "UTF-8")
            }.orEmpty()
            val directChannelUrl = params["url"].orEmpty()

            if (directChannelUrl.isNotBlank()) {
                NtvEmbedExtractor.extract(
                    url = directChannelUrl,
                    referer = "$mainUrl/",
                    sourceLabel = "${server.uppercase()} Direct",
                    subtitleCallback = subtitleCallback,
                    callback = linkCallback
                )
            }

            val ntvWatchUrl = "$mainUrl/watch/$server/$channelId"
            NtvEmbedExtractor.extract(
                url = ntvWatchUrl,
                referer = "$mainUrl/channels",
                sourceLabel = "${server.uppercase()} Embed",
                subtitleCallback = subtitleCallback,
                callback = linkCallback
            )

            return@withContext found
        }

        val matchId = data.substringAfterLast("/")
        Log.d("NtvCx", "Resolving links for matchId: $matchId")

        val serverSources = servers.map { srv ->
            async {
                try {
                    val apiUrl = "$mainUrl/api/get-matches?server=$srv&type=both"
                    val txt = app.get(apiUrl, headers = mapOf("User-Agent" to userAgent)).text
                    val res = mapper.readValue<MatchesResponse>(txt)
                    val combined = (res.live.orEmpty() + res.all.orEmpty())
                    val match = combined.find { m ->
                        m.id == matchId || m.sources?.any { it.id == matchId } == true
                    }
                    match?.sources.orEmpty().map { src -> srv to src }
                } catch (e: Exception) {
                    emptyList()
                }
            }
        }.awaitAll().flatten()

        val processedEmbeds = mutableSetOf<String>()

        for ((srvName, src) in serverSources) {
            val embedUrl = src.url?.trim().orEmpty()
            if (embedUrl.isNotEmpty() && processedEmbeds.add(embedUrl)) {
                val is540p = embedUrl.contains("540p", ignoreCase = true)
                val qualityTag = if (is540p) "540p" else "1080p"
                val feedTag = when {
                    embedUrl.contains("/away") -> "Away"
                    embedUrl.contains("/home") -> "Home"
                    embedUrl.contains("skycast", ignoreCase = true) -> "SkyCast"
                    else -> src.source ?: "Main"
                }
                val label = "${srvName.replaceFirstChar { it.uppercase() }} - $feedTag ($qualityTag)"

                NtvEmbedExtractor.extract(
                    url = embedUrl,
                    referer = "$mainUrl/",
                    sourceLabel = label,
                    subtitleCallback = subtitleCallback,
                    callback = linkCallback
                )
            }
        }

        return@withContext found
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class MatchesResponse(
        @JsonProperty("success") val success: Boolean?,
        @JsonProperty("live") val live: List<Matches>?,
        @JsonProperty("all") val all: List<Matches>?,
        @JsonProperty("nonLive") val nonLive: List<Matches>?,
        @JsonProperty("categories") val categories: List<String>?
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Matches(
        @JsonProperty("id") val id: String?,
        @JsonProperty("title") val title: String?,
        @JsonProperty("category") val category: String?,
        @JsonProperty("tournament") val tournament: String?,
        @JsonProperty("date") val date: Long?,
        @JsonProperty("ends") val ends: Long?,
        @JsonProperty("popular") val popular: Boolean?,
        @JsonProperty("live") val live: Boolean?,
        @JsonProperty("status") val status: String?,
        @JsonProperty("sources") val sources: List<Sources>?,
        @JsonProperty("poster") val poster: String?
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Sources(
        @JsonProperty("id") val id: String?,
        @JsonProperty("source") val source: String?,
        @JsonProperty("url") val url: String?
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class ChannelsResponse(
        @JsonProperty("success") val success: Boolean?,
        @JsonProperty("channels") val channels: List<Channel>?,
        @JsonProperty("count") val count: Int?,
        @JsonProperty("total") val total: Int?,
        @JsonProperty("offset") val offset: Int?,
        @JsonProperty("limit") val limit: Int?,
        @JsonProperty("has_more") val hasMore: Boolean?
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Channel(
        @JsonProperty("channel_id") val channelId: String?,
        @JsonProperty("channel_name") val channelName: String?,
        @JsonProperty("channel_code") val channelCode: String?,
        @JsonProperty("channel_url") val channelUrl: String?,
        @JsonProperty("channel_image") val channelImage: String?,
        @JsonProperty("viewers") val viewers: Int?,
        @JsonProperty("server") val server: String?,
        @JsonProperty("has_icon") val hasIcon: Boolean?
    )
}

object NtvEmbedExtractor {
    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:161.0) Gecko/20100101 Firefox/161.0"

    suspend fun extract(
        url: String,
        referer: String,
        sourceLabel: String,
        depth: Int = 0,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        if (depth > 3) return

        try {
            val hostOrigin = URI(url).let { "${it.scheme}://${it.host}" }

            if (url.contains("/embed/")) {
                val m3u8Resolver = WebViewResolver(
                    interceptUrl = Regex("""\.m3u8(\?.*)?$"""),
                    additionalUrls = listOf(Regex("""/secure/.*\.m3u8""")),
                    useOkhttp = false,
                    timeout = 18_000L
                )

                val intercepted = app.get(
                    url = url,
                    referer = referer,
                    headers = mapOf("User-Agent" to USER_AGENT),
                    interceptor = m3u8Resolver
                )

                val finalM3u8Url = intercepted.url
                if (finalM3u8Url.contains(".m3u8")) {
                    Log.d("NtvCxExtractor", "Intercepted WASM stream: $finalM3u8Url")
                    callback.invoke(
                        newExtractorLink(
                            source = "NTVStream",
                            name = sourceLabel,
                            url = finalM3u8Url,
                            type = ExtractorLinkType.M3U8
                        ) {
                            this.referer = ""
                            this.quality = if (url.contains("540p")) Qualities.P480.value else Qualities.P1080.value
                            this.headers = mapOf(
                                "User-Agent" to USER_AGENT,
                                "Accept" to "*/*",
                                "Origin" to hostOrigin
                            )
                        }
                    )
                    return
                }
            }

            val response = app.get(
                url,
                referer = referer,
                headers = mapOf(
                    "User-Agent" to USER_AGENT,
                    "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
                )
            )

            val rawHtml = response.text
            val unpackedHtml = if (getPacked(rawHtml).isNullOrEmpty()) {
                rawHtml
            } else {
                rawHtml + "\n" + getAndUnpack(rawHtml)
            }

            val m3u8Urls = mutableSetOf<String>()

            val directM3u8Regex = Regex("""["'](https?://[^"'\s<>]+\.m3u8[^"'\s<>]*)["']""")
            directM3u8Regex.findAll(unpackedHtml).forEach { match ->
                m3u8Urls.add(match.groupValues[1].replace("\\/", "/"))
            }

            val atobRegex = Regex("""atob\(\s*["']([A-Za-z0-9+/=]+)["']\s*\)""")
            atobRegex.findAll(unpackedHtml).forEach { match ->
                try {
                    val decoded = String(Base64.decode(match.groupValues[1], Base64.DEFAULT))
                    if (decoded.contains(".m3u8")) {
                        val innerUrl = Regex("""https?://[^\s"'<>]+\.m3u8[^\s"'<>]*""")
                            .find(decoded)?.value ?: decoded.trim()
                        if (innerUrl.startsWith("http")) {
                            m3u8Urls.add(innerUrl)
                        }
                    }
                } catch (_: Exception) {}
            }

            if (m3u8Urls.isNotEmpty()) {
                m3u8Urls.forEach { streamUrl ->
                    callback.invoke(
                        newExtractorLink(
                            source = "NTVStream",
                            name = sourceLabel,
                            url = streamUrl,
                            type = ExtractorLinkType.M3U8
                        ) {
                            this.referer = "$hostOrigin/"
                            this.quality = if (url.contains("540p")) Qualities.P480.value else Qualities.P1080.value
                            this.headers = mapOf(
                                "User-Agent" to USER_AGENT,
                                "Origin" to hostOrigin,
                                "Referer" to "$hostOrigin/"
                            )
                        }
                    )
                }
                return
            }

            val iframeSrc = response.document.select("iframe[src]")
                .mapNotNull { it.attr("src").trim().takeIf { s -> s.isNotEmpty() && !s.contains("chat") } }
                .firstOrNull()

            if (iframeSrc != null) {
                val resolvedIframe = when {
                    iframeSrc.startsWith("//") -> "https:$iframeSrc"
                    iframeSrc.startsWith("/") -> "$hostOrigin$iframeSrc"
                    else -> iframeSrc
                }
                extract(
                    url = resolvedIframe,
                    referer = url,
                    sourceLabel = sourceLabel,
                    depth = depth + 1,
                    subtitleCallback = subtitleCallback,
                    callback = callback
                )
            }
        } catch (e: Exception) {
            Log.e("NtvCxExtractor", "Failed extracting $url: ${e.message}")
        }
    }
}

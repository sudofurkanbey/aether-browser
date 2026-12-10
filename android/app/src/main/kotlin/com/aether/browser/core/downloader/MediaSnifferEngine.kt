package com.aether.browser.core.downloader

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * Precision Main-Video Sniffer, Ad-Filter, Size (MB) Prober & Cinema Mode Controller.
 * Strictly ignores ads, pre-rolls, Discord stickers/avatars, muted background loops, and audio FX.
 */
class MediaSnifferEngine {

    enum class StreamFormat(val badge: String, val mimeDefault: String, val isManifest: Boolean) {
        MP4("MP4 Video", "video/mp4", false),
        WEBM("WebM Video", "video/webm", false),
        HLS_M3U8("HLS Stream (m3u8)", "application/x-mpegURL", true),
        DASH_MPD("DASH Stream (mpd)", "application/dash+xml", true),
        AUDIO_M4A("M4A Audio", "audio/mp4", false),
        AUDIO_MP3("MP3 Audio", "audio/mpeg", false)
    }

    data class StreamVariant(
        val id: String,
        val label: String,
        val resolution: String,
        val url: String,
        val estimatedMb: Double,
        val maxBytesLimit: Long = 0L
    )

    data class DetectedMediaStream(
        val id: String,
        val url: String,
        val title: String,
        val sourceHost: String,
        val format: StreamFormat,
        val qualityHint: String,
        val durationSec: Double = 0.0,
        val currentTimeSec: Double = 0.0,
        val isPaused: Boolean = false,
        val isMuted: Boolean = false,
        val playbackRate: Double = 1.0,
        val width: Int = 0,
        val height: Int = 0,
        val exactSizeMb: Double = 0.0,
        val variants: List<StreamVariant> = emptyList(),
        val fallbackDirectUrl: String? = null,
        val detectedAtMs: Long = System.currentTimeMillis()
    )

    private val seenUrls = ConcurrentHashMap<String, DetectedMediaStream>()
    private val recentManifestStreams = CopyOnWriteArrayList<String>()
    private val recentDirectVideoStreams = CopyOnWriteArrayList<String>()
    private val explicitPlayerStreams = CopyOnWriteArrayList<StreamVariant>()
    val recentTsSegments = CopyOnWriteArrayList<String>()
    val lastCapturedHeaders = ConcurrentHashMap<String, String>()
    private val headersByUrl = ConcurrentHashMap<String, Map<String, String>>()
    private val headersByHost = ConcurrentHashMap<String, Map<String, String>>()
    private val probedUrls = ConcurrentHashMap<String, Double>()
    private val rejectedShortAdUrls = ConcurrentHashMap.newKeySet<String>()
    private val probeExecutor = Executors.newCachedThreadPool()

    @Volatile
    var activePlayingVideo: DetectedMediaStream? = null
        private set

    @Volatile
    var localProxyPort: Int = 0

    @Volatile
    var currentPageUrl: String = ""

    private val EXCLUDED_DOMAINS = listOf(
        "doubleclick.net", "googleads", "googlesyndication", "adservice.google",
        "adnxs.com", "taboola.com", "outbrain.com", "criteo.com", "hotjar.com",
        "scorecardresearch", "facebook.com/tr", "amazon-adsystem", "rubiconproject",
        "pubmatic.com", "adroll.com", "moatads.com", "yandex.ru/ads", "adcolony",
        "applovin", "unity3d.com/ads", "vungle", "inmobi", "chartboost",
        "analytics", "telemetry", "clarity.ms", "segment.io", "mixpanel",
        "branch.io", "appsflyer", "adservice", "serving-sys", "imasdk.googleapis.com",
        "pemsrv.com", "bxcdn.net", "exoclick", "exosrv", "realsrv",
        "tsyndicate", "trafficjunky", "juicyads", "ero-advertising",
        "popads", "popcash", "propellerads", "adsterra", "hilltopads",
        "clickadu", "admaven", "magsrv.com", "aucdn.net", "spotxchange",
        "springserve", "teads.tv", "innovid", "jwpltx.com",
        "discord.com/assets", "discordapp.com/assets", "cdn.discordapp.com/emojis",
        "cdn.discordapp.com/stickers", "media.tenor.com", "giphy.com"
    )

    private val EXCLUDED_KEYWORDS = listOf(
        "click", "pop", "beep", "ping", "ding", "notification",
        "silent", "blank", "empty", "pixel", "tracker", "beacon",
        "ad_break", "ad-break", "preroll", "midroll", "postroll",
        "soundboard", "ringtone", "typing", "soundpack", "sticker", "avatar",
        "google_ads", "adserver", "vast", "outstream", "bumper", "sponsor",
        "vregister.php", "click.php", "idzone=", "is_vast=", "ad-provider",
        "videoads", "promo_video", "trailer_thumb", "hover_preview",
        "mediabook", "videopreview", "/thumbs", "thumb_", "_thumb",
        "_preview", "preview_", "/preview/", "mouseover", "hover",
        "teaser", "sprite", "180p_", "240p_preview"
    )

    fun isLikelyAdOrTrackerUrl(rawUrl: String, refererUrl: String? = null): Boolean {
        val urlLower = rawUrl.trim().lowercase()
        if (urlLower.isEmpty()) return true
        val refLower = refererUrl?.trim()?.lowercase() ?: ""
        val urlHost = try {
            URI(rawUrl).host?.lowercase() ?: ""
        } catch (_: Exception) {
            ""
        }
        val refHost = if (refLower.isNotEmpty()) {
            try {
                URI(refererUrl!!).host?.lowercase() ?: ""
            } catch (_: Exception) {
                ""
            }
        } else ""

        if (EXCLUDED_DOMAINS.any { urlLower.contains(it) || urlHost.contains(it) || refHost.contains(it) || refLower.contains(it) }) {
            return true
        }
        val pathAndQuery = urlLower.substringAfter("://").substringAfter("/", "")
        if (EXCLUDED_KEYWORDS.any { pathAndQuery.contains(it) || refLower.contains(it) }) {
            return true
        }
        return rejectedShortAdUrls.contains(normalizeStreamUrl(rawUrl)) || rejectedShortAdUrls.contains(rawUrl)
    }

    fun registerExplicitPlayerSource(rawUrl: String, label: String?, qualityHint: String?) {
        val clean = rawUrl.trim()
        if (!clean.startsWith("http://") && !clean.startsWith("https://")) return
        if (isLikelyAdOrTrackerUrl(clean, currentPageUrl)) return
        val normalized = normalizeStreamUrl(clean)
        val lower = normalized.lowercase()
        val isHls = lower.contains(".m3u8") || lower.contains("mpegurl") || lower.contains("/hls/")
        if (isHls) {
            recentManifestStreams.remove(normalized)
            if (lower.contains("master") || lower.contains("hls.m3u8") || !lower.contains("hls-")) {
                recentManifestStreams.add(0, normalized)
            } else {
                recentManifestStreams.add(normalized)
            }
            while (recentManifestStreams.size > 12) recentManifestStreams.removeAt(recentManifestStreams.size - 1)
        } else {
            recentDirectVideoStreams.remove(normalized)
            if ((qualityHint ?: label ?: "").contains("high", ignoreCase = true) || lower.contains("1080") || lower.contains("720")) {
                recentDirectVideoStreams.add(0, normalized)
            } else {
                recentDirectVideoStreams.add(normalized)
            }
            while (recentDirectVideoStreams.size > 12) recentDirectVideoStreams.removeAt(recentDirectVideoStreams.size - 1)
        }

        val qLabel = qualityHint?.takeIf { it.isNotBlank() } ?: (label?.takeIf { it.isNotBlank() } ?: (if (isHls) "HLS Master" else "Orijinal MP4"))
        if (explicitPlayerStreams.none { it.url == normalized }) {
            explicitPlayerStreams.add(
                StreamVariant(
                    id = "exp_${normalized.hashCode().toUInt().toString(16)}",
                    label = qLabel,
                    resolution = qLabel,
                    url = normalized,
                    estimatedMb = 0.0,
                    maxBytesLimit = 0L
                )
            )
        }

        val current = activePlayingVideo
        if (current != null && (isHls || current.url.startsWith("blob:") || current.url.startsWith("hls-segments://") || !current.url.startsWith("http"))) {
            val bestUrl = if (isHls) normalized else (recentManifestStreams.firstOrNull() ?: normalized)
            val bestFallback = recentDirectVideoStreams.firstOrNull { !it.contains(".m3u8", ignoreCase = true) }
            val upgraded = current.copy(
                url = bestUrl,
                sourceHost = extractHost(bestUrl),
                format = if (bestUrl.contains(".m3u8", ignoreCase = true) || bestUrl.contains("/hls/")) StreamFormat.HLS_M3U8 else StreamFormat.MP4,
                fallbackDirectUrl = bestFallback ?: current.fallbackDirectUrl
            )
            activePlayingVideo = upgraded
            seenUrls[upgraded.id] = upgraded
            if (!probedUrls.containsKey(bestUrl)) {
                probedUrls[bestUrl] = upgraded.exactSizeMb
                probeStreamSizeAndVariantsAsync(upgraded)
            }
        }
    }

    /**
     * Called from DOM when the #1 verified main video is actively playing or updates state.
     */
    fun onRealVideoPlaybackStarted(
        rawUrl: String,
        title: String,
        durationSec: Double,
        width: Int,
        height: Int,
        currentTimeSec: Double = 0.0,
        isPaused: Boolean = false,
        isMuted: Boolean = false,
        playbackRate: Double = 1.0
    ) {
        if (width < 220 || height < 125) return
        if (durationSec > 0.0 && durationSec < 8.0) return

        val cleanTitle = cleanUpTitle(title)
        val prevActive = activePlayingVideo
        val minRealisticForNew = minRealisticSizeMb(if (durationSec > 1.0) durationSec else 120.0)

        val explicitHls = explicitPlayerStreams.firstOrNull { it.url.contains(".m3u8", ignoreCase = true) || it.url.contains("/hls/") }?.url
        val explicitDirect = explicitPlayerStreams.firstOrNull()?.url
        val realisticDirect = recentDirectVideoStreams.firstOrNull { u ->
            val p = probedUrls[u]
            !rejectedShortAdUrls.contains(u) && (p == null || p <= 0.0 || p >= minRealisticForNew)
        }
        val canReusePrev = prevActive != null &&
            (prevActive.url.startsWith("http://") || prevActive.url.startsWith("https://")) &&
            !rejectedShortAdUrls.contains(prevActive.url) &&
            !(durationSec >= 40.0 && prevActive.durationSec in 1.0..35.0) &&
            !(prevActive.exactSizeMb > 0.2 && prevActive.exactSizeMb < minRealisticForNew)

        // Resolve blob: or empty src prioritizing verified manifest / player sources (never short pre-roll ads)
        val resolvedUrl = when {
            (rawUrl.startsWith("http://") || rawUrl.startsWith("https://")) && !isLikelyAdOrTrackerUrl(rawUrl, currentPageUrl) ->
                normalizeStreamUrl(rawUrl)
            explicitHls != null -> explicitHls
            recentManifestStreams.isNotEmpty() -> recentManifestStreams.first()
            explicitDirect != null -> explicitDirect
            realisticDirect != null -> realisticDirect
            canReusePrev -> prevActive.url
            recentTsSegments.isNotEmpty() -> "hls-segments://${recentTsSegments.first().hashCode().toUInt().toString(16)}"
            else -> rawUrl
        }

        if (isLikelyAdOrTrackerUrl(resolvedUrl, currentPageUrl) && !resolvedUrl.startsWith("hls-segments://")) return
        val lowerUrl = resolvedUrl.lowercase()

        val format = when {
            lowerUrl.startsWith("hls-segments://") || lowerUrl.contains(".m3u8") || lowerUrl.contains("mpegurl") || lowerUrl.contains("/hls/") -> StreamFormat.HLS_M3U8
            lowerUrl.contains(".mpd") || lowerUrl.contains("dash") -> StreamFormat.DASH_MPD
            lowerUrl.contains(".webm") -> StreamFormat.WEBM
            else -> StreamFormat.MP4
        }

        val quality = when {
            height >= 2160 -> "4K (2160p)"
            height >= 1440 -> "2K (1440p)"
            height >= 1080 -> "1080p Full HD"
            height >= 720 -> "720p HD"
            height >= 480 -> "480p SD"
            else -> "360p SD"
        }

        val host = extractHost(resolvedUrl)
        val id = "$cleanTitle-$height".hashCode().toUInt().toString(16)

        val existing = seenUrls[id] ?: prevActive?.takeIf { it.id == id }
        val effDuration = if (durationSec > 1.0) durationSec else (existing?.durationSec ?: 180.0)
        val minRealisticMb = minRealisticSizeMb(effDuration)
        val durationChangedSignificantly = existing != null && kotlin.math.abs(effDuration - existing.durationSec) > 3.0

        val knownMb = if (!durationChangedSignificantly && existing != null && existing.exactSizeMb >= minRealisticMb) {
            existing.exactSizeMb
        } else {
            probedUrls[resolvedUrl]?.takeIf { it >= minRealisticMb }
                ?: estimateSizeMb(effDuration, height)
        }

        val variants = if (!durationChangedSignificantly &&
            existing != null &&
            existing.variants.isNotEmpty() &&
            existing.url == resolvedUrl &&
            existing.exactSizeMb >= minRealisticMb
        ) {
            existing.variants
        } else {
            buildStandardQualityVariants(id, resolvedUrl, width, height, effDuration, knownMb)
        }

        val fallbackDirect = realisticDirect?.takeIf { it != resolvedUrl }
            ?: explicitPlayerStreams.firstOrNull { !it.url.contains(".m3u8", ignoreCase = true) && it.url != resolvedUrl }?.url

        val item = DetectedMediaStream(
            id = id,
            url = resolvedUrl,
            title = cleanTitle,
            sourceHost = host,
            format = format,
            qualityHint = quality,
            durationSec = effDuration,
            currentTimeSec = currentTimeSec,
            isPaused = isPaused,
            isMuted = isMuted,
            playbackRate = playbackRate,
            width = width,
            height = height,
            exactSizeMb = knownMb,
            variants = variants,
            fallbackDirectUrl = fallbackDirect
        )

        activePlayingVideo = item
        seenUrls[item.id] = item

        if (resolvedUrl.startsWith("http") && (!probedUrls.containsKey(resolvedUrl) || durationChangedSignificantly)) {
            probedUrls[resolvedUrl] = knownMb
            probeStreamSizeAndVariantsAsync(item)
        }
    }

    /**
     * Called when no main video is playing on the page anymore.
     */
    fun onMainVideoCleared() {
        activePlayingVideo = null
    }

    private fun normalizeStreamUrl(url: String): String {
        if (!url.contains("?")) return url
        val lower = url.lowercase()

        // Only adjust unsigned/non-sabr range= URLs when gir=yes allows range=0-clen
        if (lower.contains("clen=") && !lower.contains("sparams=")) {
            val clenMatch = Regex("[?&]clen=(\\d+)").find(url)
            val clen = clenMatch?.groupValues?.get(1)?.toLongOrNull()
            var cleaned = url
                .replace(Regex("([?&])(ump|srfvp|rn|rbuf)=[^&]+"), "$1")
            if (clen != null && clen > 1000L && cleaned.contains("range=")) {
                cleaned = cleaned.replace(Regex("range=\\d+-\\d+"), "range=0-${clen - 1}")
            }
            return cleaned
                .replace("?&", "?")
                .replace("&&", "&")
                .trimEnd('?', '&')
        }

        // Do not strip query params if URL carries a cryptographic query signature
        if (lower.contains("sparams=") || lower.contains("signature=") || lower.contains("sig=") || lower.contains("policy=")) {
            return url
        }

        return url
            .replace(Regex("([?&])(bytestart|byteend)=[^&]+"), "$1")
            .replace("?&", "?")
            .replace("&&", "&")
            .trimEnd('?', '&')
    }

    /**
     * Passively records genuine video stream URLs in the background so MSE (blob:) videos resolve their real HTTP URL.
     */
    fun inspectNetworkStream(
        rawUrl: String,
        requestHeaders: Map<String, String>? = null,
        pageUrl: String? = null
    ) {
        if (!pageUrl.isNullOrBlank()) {
            currentPageUrl = pageUrl
        }
        val url = rawUrl.trim()
        if (!url.startsWith("https://") && !url.startsWith("http://")) return

        val cleanPath = url.substringBefore("?").substringBefore("#").lowercase()
        val queryLower = url.substringAfter("?", "").lowercase()
        val hostLower = try {
            URI(url).host?.lowercase() ?: ""
        } catch (_: Exception) {
            ""
        }

        val reqReferer = requestHeaders?.get("Referer") ?: requestHeaders?.get("referer")
        if (isLikelyAdOrTrackerUrl(url, reqReferer ?: pageUrl)) return

        // Reject static assets & tiny MSE initialization headers UNLESS disguised HLS manifest URL
        val looksLikeDisguisedManifest = queryLower.contains(".m3u8") || queryLower.contains("m3u8") ||
            cleanPath.contains("/hls/") || cleanPath.contains("playlist") ||
            cleanPath.contains("manifest") || cleanPath.contains("master")
        if (!looksLikeDisguisedManifest && (cleanPath.endsWith(".js") || cleanPath.endsWith(".css") || cleanPath.endsWith(".png") ||
            cleanPath.endsWith(".jpg") || cleanPath.endsWith(".jpeg") || cleanPath.endsWith(".webp") ||
            cleanPath.endsWith(".svg") || cleanPath.endsWith(".woff2") || cleanPath.endsWith(".ico") ||
            cleanPath.endsWith(".gif") || cleanPath.endsWith(".html") || cleanPath.endsWith(".htm") ||
            cleanPath.endsWith(".vtt") || cleanPath.endsWith(".srt") ||
            cleanPath.endsWith("init.mp4") || cleanPath.endsWith("init.m4s"))
        ) return

        // Check if it's an HLS .ts / .m4s video segment
        if (cleanPath.endsWith(".ts") || cleanPath.endsWith(".m4s") || queryLower.contains(".ts") ||
            cleanPath.contains("/seg-") || cleanPath.contains("/segment") || cleanPath.contains("/chunk")
        ) {
            recordMediaHeaders(url, hostLower, requestHeaders)
            if (!recentTsSegments.contains(url)) {
                recentTsSegments.add(url)
                if (recentTsSegments.size > 240) {
                    recentTsSegments.removeAt(0)
                }
            }
            return
        }

        val isYouTubeVideo = hostLower.contains("googlevideo.com") &&
                (cleanPath.contains("videoplayback") || queryLower.contains("videoplayback"))

        // Reject POST-only YouTube SABR/UMP binary chunks or audio-only DASH tracks that return 0 bytes on GET
        if (isYouTubeVideo) {
            if (queryLower.contains("mime=audio") || queryLower.contains("sabr=1") || queryLower.contains("ump=1")) {
                return
            }
        }

        val acceptHdr = (requestHeaders?.get("Accept") ?: requestHeaders?.get("accept") ?: "").lowercase()
        val isManifest = cleanPath.endsWith(".m3u8") || cleanPath.endsWith(".mpd") ||
                queryLower.contains(".m3u8") || queryLower.contains("mpegurl") ||
                acceptHdr.contains("mpegurl") || acceptHdr.contains("dash+xml") ||
                (cleanPath.contains("/hls/") && (cleanPath.endsWith(".txt") || cleanPath.contains("master") || cleanPath.contains("playlist") || cleanPath.contains("index"))) ||
                cleanPath.endsWith("/master.txt") || cleanPath.endsWith("/playlist.m3u8")

        val isDirectVideo = cleanPath.endsWith(".mp4") || cleanPath.endsWith(".webm") ||
                cleanPath.endsWith(".m4v") || cleanPath.endsWith(".mov") || cleanPath.endsWith(".mkv") ||
                queryLower.contains("mime=video") || queryLower.contains("content-type=video") ||
                cleanPath.contains("/get_file/") || cleanPath.contains("/videoplayback") ||
                cleanPath.contains("/stream/") || cleanPath.contains("/download/") ||
                (cleanPath.contains("/media/") && (queryLower.contains("mp4") || queryLower.contains("s=")))

        if (!isYouTubeVideo && !isManifest && !isDirectVideo) return

        val normalizedStreamUrl = normalizeStreamUrl(url)
        recordMediaHeaders(url, hostLower, requestHeaders)
        if (normalizedStreamUrl != url) {
            recordMediaHeaders(normalizedStreamUrl, hostLower, requestHeaders)
        }

        if (isManifest) {
            recentManifestStreams.remove(normalizedStreamUrl)
            // Keep master/hls playlists above resolution-specific sub-playlists
            if (cleanPath.contains("master") || !cleanPath.contains("hls-")) {
                recentManifestStreams.add(0, normalizedStreamUrl)
            } else {
                recentManifestStreams.add(normalizedStreamUrl)
            }
            while (recentManifestStreams.size > 12) {
                recentManifestStreams.removeAt(recentManifestStreams.size - 1)
            }
        } else {
            recentDirectVideoStreams.remove(normalizedStreamUrl)
            recentDirectVideoStreams.add(0, normalizedStreamUrl)
            while (recentDirectVideoStreams.size > 12) {
                recentDirectVideoStreams.removeAt(recentDirectVideoStreams.size - 1)
            }
        }

        val streamFormat = when {
            isManifest && cleanPath.endsWith(".mpd") -> StreamFormat.DASH_MPD
            isManifest -> StreamFormat.HLS_M3U8
            cleanPath.endsWith(".webm") -> StreamFormat.WEBM
            else -> StreamFormat.MP4
        }
        val netStreamId = normalizedStreamUrl.hashCode().toUInt().toString(16)
        if (!seenUrls.containsKey(netStreamId)) {
            val hostTitle = try {
                val pHost = pageUrl?.takeIf { it.isNotBlank() }?.let { URI(it).host?.removePrefix("www.") }
                pHost?.ifBlank { null }
            } catch (_: Exception) {
                null
            }
            val fileTitle = cleanPath.substringAfterLast("/").substringBeforeLast(".").take(48)
            val synthetic = DetectedMediaStream(
                id = netStreamId,
                url = normalizedStreamUrl,
                title = cleanUpTitle(fileTitle.takeIf { it.length >= 4 } ?: (hostTitle ?: extractHost(normalizedStreamUrl))),
                sourceHost = extractHost(normalizedStreamUrl),
                format = streamFormat,
                qualityHint = "Otomatik"
            )
            // Only expose manifest URLs immediately; direct MP4/WebM requests must pass size verification (>= 3.5 MB)
            // inside probeStreamSizeAndVariantsAsync so short hover-preview GIF clips are never listed
            if (isManifest) {
                seenUrls[synthetic.id] = synthetic
                if (activePlayingVideo == null) {
                    activePlayingVideo = synthetic
                }
            }
            if (!probedUrls.containsKey(normalizedStreamUrl)) {
                probedUrls[normalizedStreamUrl] = 0.0
                probeStreamSizeAndVariantsAsync(synthetic)
            }
        }

        // Upgrade activePlayingVideo when stuck on blob:/hls-segments:, OR upgrade an unverified MP4 to a true HLS manifest!
        val current = activePlayingVideo
        if (current != null) {
            val needsHttpUpgrade = current.url.isEmpty() || current.url.startsWith("blob:") || current.url.startsWith("hls-segments://")
            val shouldUpgradeToManifest = isManifest && !current.url.contains(".m3u8", ignoreCase = true)
            if (needsHttpUpgrade || shouldUpgradeToManifest) {
                val chosenUrl = if (isManifest) normalizedStreamUrl else (recentManifestStreams.firstOrNull() ?: normalizedStreamUrl)
                val chosenFormat = if (chosenUrl.contains(".m3u8", ignoreCase = true) || chosenUrl.contains("/hls/")) StreamFormat.HLS_M3U8 else streamFormat
                val newVariants = buildStandardQualityVariants(
                    current.id,
                    chosenUrl,
                    current.width,
                    current.height,
                    current.durationSec,
                    current.exactSizeMb
                )
                val upgraded = current.copy(
                    url = chosenUrl,
                    sourceHost = extractHost(chosenUrl),
                    format = chosenFormat,
                    variants = newVariants,
                    fallbackDirectUrl = if (!isManifest) normalizedStreamUrl else current.fallbackDirectUrl
                )
                activePlayingVideo = upgraded
                seenUrls[upgraded.id] = upgraded
                if (!probedUrls.containsKey(chosenUrl)) {
                    probedUrls[chosenUrl] = upgraded.exactSizeMb
                    probeStreamSizeAndVariantsAsync(upgraded)
                }
            }
        }
    }

    /**
     * Direct inspection helper for demo test scene.
     */
    fun inspectUrl(rawUrl: String, titleHint: String? = null) {
        inspectNetworkStream(rawUrl)
        onRealVideoPlaybackStarted(
            rawUrl = rawUrl,
            title = titleHint ?: extractHost(rawUrl),
            durationSec = 120.0,
            width = 1920,
            height = 1080
        )
    }

    /**
     * Minimum physically realistic size (MB) for a given duration so single 2-4 MB MSE chunks
     * are never mistaken for the full size of a 10-15 minute video.
     */
    private fun minRealisticSizeMb(durationSec: Double): Double {
        if (durationSec <= 15.0) return 0.5
        return ((durationSec * 0.045) * 10.0).roundToInt() / 10.0
    }

    private fun estimateSizeMb(durationSec: Double, height: Int): Double {
        val dur = if (durationSec > 5.0) durationSec else 180.0
        val mbPerSec = when {
            height >= 2160 -> 0.85
            height >= 1440 -> 0.48
            height >= 1080 -> 0.25
            height >= 720 -> 0.14
            height >= 480 -> 0.08
            else -> 0.05
        }
        return (((dur * mbPerSec) * 10.0).roundToInt() / 10.0).coerceAtLeast(1.2)
    }

    /**
     * If a direct MP4 URL contains a resolution token (e.g. 360p.mp4, _720.mp4), derives the target resolution URL.
     */
    private fun deriveResolutionUrlIfPossible(url: String, targetRes: Int): String {
        if (!url.startsWith("http")) return url
        val pattern = Regex("([/_\\-.])(1080|720|480|360)(p?)([/_\\-.?])", RegexOption.IGNORE_CASE)
        val match = pattern.find(url) ?: return url
        val prefix = match.groupValues[1]
        val pSuffix = match.groupValues[3]
        val suffix = match.groupValues[4]
        return url.replaceRange(match.range, "$prefix$targetRes$pSuffix$suffix")
    }

    /**
     * Always builds all 4 clear, standard resolution options (1080p, 720p, 480p, 360p) with their MB sizes,
     * even if the mobile player initially opened at 360p.
     */
    private fun buildStandardQualityVariants(
        baseId: String,
        url: String,
        width: Int,
        height: Int,
        durationSec: Double,
        fullSizeMb: Double
    ): List<StreamVariant> {
        val refHeight = if (height >= 360) height else 720
        val refWidth = if (width >= 480) width else (refHeight * 16 / 9)
        val minMb = minRealisticSizeMb(durationSec)
        val safeBaseMb = if (fullSizeMb >= minMb) fullSizeMb else estimateSizeMb(durationSec, refHeight)

        // Do not fabricate fake multi-resolution options unless the URL actually carries a substitutable token
        val canDerive1080 = deriveResolutionUrlIfPossible(url, 1080) != url
        val canDerive720 = deriveResolutionUrlIfPossible(url, 720) != url
        if (!canDerive1080 && !canDerive720) {
            val qualityLabel = when {
                refHeight >= 2160 -> "4K (2160p)"
                refHeight >= 1440 -> "2K (1440p)"
                refHeight >= 1080 -> "1080p Full HD"
                refHeight >= 720 -> "720p HD"
                refHeight >= 480 -> "480p SD"
                else -> "360p SD"
            }
            return listOf(
                StreamVariant(
                    id = "${baseId}_orig",
                    label = "$qualityLabel (Orijinal)",
                    resolution = "${refWidth}x$refHeight",
                    url = url,
                    estimatedMb = ((safeBaseMb * 10.0).roundToInt() / 10.0).coerceAtLeast(0.6),
                    maxBytesLimit = 0L
                )
            )
        }

        // Normalize to 720p equivalent so 1080p / 720p / 480p / 360p scale naturally
        val mb720Base = when {
            refHeight >= 1080 -> safeBaseMb * 0.58
            refHeight >= 720 -> safeBaseMb
            refHeight >= 480 -> safeBaseMb * 1.55
            else -> safeBaseMb * 2.35
        }

        val mb1080 = (((mb720Base * 1.72) * 10.0).roundToInt() / 10.0).coerceAtLeast(2.4)
        val mb720 = (((mb720Base * 1.00) * 10.0).roundToInt() / 10.0).coerceAtLeast(1.5)
        val mb480 = (((mb720Base * 0.62) * 10.0).roundToInt() / 10.0).coerceAtLeast(1.0)
        val mb360 = (((mb720Base * 0.40) * 10.0).roundToInt() / 10.0).coerceAtLeast(0.6)

        return listOf(
            StreamVariant(
                id = "${baseId}_1080p",
                label = "1080p Full HD",
                resolution = "1920x1080",
                url = deriveResolutionUrlIfPossible(url, 1080),
                estimatedMb = mb1080,
                maxBytesLimit = 0L
            ),
            StreamVariant(
                id = "${baseId}_720p",
                label = "720p HD",
                resolution = "1280x720",
                url = deriveResolutionUrlIfPossible(url, 720),
                estimatedMb = mb720,
                maxBytesLimit = 0L
            ),
            StreamVariant(
                id = "${baseId}_480p",
                label = "480p SD",
                resolution = "854x480",
                url = deriveResolutionUrlIfPossible(url, 480),
                estimatedMb = mb480,
                maxBytesLimit = 0L
            ),
            StreamVariant(
                id = "${baseId}_360p",
                label = "360p Low",
                resolution = "640x360",
                url = deriveResolutionUrlIfPossible(url, 360),
                estimatedMb = mb360,
                maxBytesLimit = 0L
            )
        )
    }

    private fun probeTotalByteSize(targetUrl: String): Long {
        for (useProxy in listOf(true, false)) {
            if (useProxy && localProxyPort <= 0) continue
            val conn = try {
                openConnection(targetUrl, useProxy)
            } catch (_: Exception) {
                null
            }
            if (conn != null) {
                try {
                    conn.requestMethod = "GET"
                    conn.setRequestProperty("Range", "bytes=0-1")
                    conn.connectTimeout = 5000
                    conn.readTimeout = 5000

                    val code = conn.responseCode
                    if (code in 200..299) {
                        val contentRange = conn.getHeaderField("Content-Range")
                        if (contentRange != null && contentRange.contains("/")) {
                            val parsed = contentRange.substringAfter("/").trim().toLongOrNull()
                            if (parsed != null && parsed > 0L) return parsed
                        }
                        if (code == 200 && conn.contentLengthLong > 0L) {
                            return conn.contentLengthLong
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    conn.disconnect()
                }
            }

            val headConn = try {
                openConnection(targetUrl, useProxy)
            } catch (_: Exception) {
                null
            }
            if (headConn != null) {
                try {
                    headConn.requestMethod = "HEAD"
                    headConn.connectTimeout = 5000
                    headConn.readTimeout = 5000
                    if (headConn.responseCode in 200..299 && headConn.contentLengthLong > 0L) {
                        return headConn.contentLengthLong
                    }
                } catch (_: Exception) {
                } finally {
                    headConn.disconnect()
                }
            }
        }
        return -1L
    }

    private fun probeStreamSizeAndVariantsAsync(stream: DetectedMediaStream) {
        probeExecutor.execute {
            try {
                val targetUrl = stream.url
                if (!targetUrl.startsWith("http")) return@execute

                if (stream.format == StreamFormat.HLS_M3U8 || targetUrl.contains(".m3u8") || targetUrl.contains("/hls/")) {
                    val hlsVariants = fetchAndParseHlsVariants(stream)
                    if (hlsVariants.isNotEmpty()) {
                        val bestMb = hlsVariants.first().estimatedMb
                        probedUrls[targetUrl] = bestMb
                        val latest = activePlayingVideo?.takeIf { it.id == stream.id } ?: stream
                        val updated = latest.copy(
                            exactSizeMb = bestMb,
                            variants = hlsVariants
                        )
                        seenUrls[updated.id] = updated
                        if (activePlayingVideo?.id == updated.id) {
                            activePlayingVideo = updated
                        }
                        return@execute
                    }
                }

                // Direct stream: Probe via Range: bytes=0-1 or HEAD fallback
                val totalBytes = probeTotalByteSize(targetUrl)
                val clenQueryBytes = Regex("[?&]clen=(\\d+)").find(targetUrl)?.groupValues?.get(1)?.toLongOrNull() ?: -1L
                val resolvedBytes = maxOf(totalBytes, clenQueryBytes)

                // Purge tiny VAST pre-roll / GIF hover-preview clips (< 3.5 MB for unlinked synthetic MP4s, < 1.8 MB for >=25s videos)
                val isShortHoverPreview = resolvedBytes in 1L..3_500_000L && stream.durationSec == 0.0
                val isShortVideoAd = resolvedBytes in 1L..1_800_000L && (stream.durationSec >= 25.0 || resolvedBytes < 450_000L)
                if (isShortHoverPreview || isShortVideoAd) {
                    rejectedShortAdUrls.add(targetUrl)
                    recentDirectVideoStreams.remove(targetUrl)
                    if (stream.durationSec == 0.0 || activePlayingVideo?.url == targetUrl) {
                        seenUrls.remove(stream.id)
                        if (activePlayingVideo?.url == targetUrl) {
                            val fallbackUrl = recentManifestStreams.firstOrNull()
                            if (fallbackUrl != null) {
                                activePlayingVideo = activePlayingVideo?.copy(
                                    url = fallbackUrl,
                                    sourceHost = extractHost(fallbackUrl),
                                    format = StreamFormat.HLS_M3U8
                                )
                            }
                        }
                    }
                    return@execute
                }

                // Do not register unverified synthetic MP4 streams unless confirmed >= 3.5 MB
                if (stream.durationSec == 0.0 && resolvedBytes < 3_500_000L && !seenUrls.containsKey(stream.id)) {
                    return@execute
                }

                if (resolvedBytes > 250_000L) {
                    val probedMb = ((resolvedBytes.toDouble() / (1024.0 * 1024.0)) * 10.0).roundToInt() / 10.0
                    val activeDur = activePlayingVideo?.takeIf { it.id == stream.id }?.durationSec ?: stream.durationSec
                    val minMb = minRealisticSizeMb(activeDur)
                    // Reject partial chunk probes (e.g. a 3 MB MSE chunk of a 15-minute video)
                    val effectiveMb = if (probedMb >= minMb) {
                        probedMb
                    } else {
                        estimateSizeMb(activeDur, stream.height.coerceAtLeast(720))
                    }
                    probedUrls[targetUrl] = effectiveMb
                    val latest = activePlayingVideo?.takeIf { it.id == stream.id } ?: stream
                    val newVariants = buildStandardQualityVariants(
                        latest.id,
                        targetUrl,
                        latest.width,
                        latest.height,
                        activeDur,
                        effectiveMb
                    )
                    val updated = latest.copy(
                        exactSizeMb = effectiveMb,
                        variants = newVariants
                    )
                    seenUrls[updated.id] = updated
                    if (activePlayingVideo?.id == updated.id) {
                        activePlayingVideo = updated
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun parseHlsDurationSeconds(lines: List<String>): Double {
        var total = 0.0
        for (line in lines) {
            if (line.startsWith("#EXTINF:")) {
                val durStr = line.substringAfter("#EXTINF:").substringBefore(",").trim()
                total += durStr.toDoubleOrNull() ?: 0.0
            }
        }
        return total
    }

    private fun fetchPlaylistLinesWithFallback(urlStr: String): Pair<List<String>, String>? {
        for (useProxy in listOf(true, false)) {
            if (useProxy && localProxyPort <= 0) continue
            var conn: HttpURLConnection? = null
            try {
                conn = openConnection(urlStr, useProxy)
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                if (conn.responseCode in 200..299) {
                    val lines = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readLines() }
                    val finalUrl = conn.url?.toString() ?: urlStr
                    if (lines.any { it.trim().startsWith("#EXTM3U") }) {
                        return Pair(lines, finalUrl)
                    }
                }
            } catch (_: Exception) {
            } finally {
                conn?.disconnect()
            }
        }
        return null
    }

    private fun fetchAndParseHlsVariants(stream: DetectedMediaStream): List<StreamVariant> {
        val result = mutableListOf<StreamVariant>()
        try {
            val fetched = fetchPlaylistLinesWithFallback(stream.url) ?: return buildStandardQualityVariants(
                stream.id, stream.url, stream.width, stream.height, stream.durationSec, stream.exactSizeMb
            )
            val lines = fetched.first
            val finalUrl = fetched.second

            val baseUri = URI(finalUrl)
            var pendingBandwidth = 0L
            var pendingResolution = ""
            var expectingStreamInfUri = false

            data class RawHlsEntry(val bw: Long, val res: String, val url: String)
            val rawEntries = mutableListOf<RawHlsEntry>()

            for (rawLine in lines) {
                val line = rawLine.trim()
                if (line.startsWith("#EXT-X-STREAM-INF:")) {
                    val bwMatch = Regex("BANDWIDTH=(\\d+)").find(line)
                    pendingBandwidth = bwMatch?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                    val resMatch = Regex("RESOLUTION=(\\d+x\\d+)").find(line)
                    pendingResolution = resMatch?.groupValues?.get(1) ?: ""
                    expectingStreamInfUri = true
                } else if (line.isNotEmpty() && !line.startsWith("#") && (expectingStreamInfUri || pendingBandwidth > 0L)) {
                    val variantUrl = try {
                        if (line.startsWith("http")) line else baseUri.resolve(line).toString()
                    } catch (_: Exception) {
                        finalUrl
                    }
                    rawEntries.add(
                        RawHlsEntry(
                            bw = if (pendingBandwidth > 0L) pendingBandwidth else 1_500_000L,
                            res = pendingResolution,
                            url = variantUrl
                        )
                    )
                    pendingBandwidth = 0L
                    pendingResolution = ""
                    expectingStreamInfUri = false
                }
            }

            if (rawEntries.isNotEmpty()) {
                var effectiveDur = stream.durationSec
                if (effectiveDur <= 5.0) {
                    val subFetched = fetchPlaylistLinesWithFallback(rawEntries.first().url)
                    if (subFetched != null) {
                        val parsedSubDur = parseHlsDurationSeconds(subFetched.first)
                        if (parsedSubDur > 5.0) effectiveDur = parsedSubDur
                    }
                }
                val dur = if (effectiveDur > 5.0) effectiveDur else 180.0
                for (entry in rawEntries) {
                    val mb = (((entry.bw.toDouble() * dur) / (8.0 * 1024.0 * 1024.0)) * 10.0).roundToInt() / 10.0
                    val heightPart = entry.res.substringAfter("x", "").toIntOrNull() ?: 0
                    val qualityName = when {
                        heightPart >= 2160 -> "4K UHD (2160p)"
                        heightPart >= 1440 -> "2K QHD (1440p)"
                        heightPart >= 1080 -> "1080p Full HD"
                        heightPart >= 720 -> "720p HD"
                        heightPart >= 480 -> "480p SD"
                        heightPart >= 360 -> "360p Low"
                        heightPart >= 240 -> "240p Low"
                        entry.res.isNotEmpty() -> entry.res
                        else -> "${(entry.bw / 1000)} kbps"
                    }
                    result.add(
                        StreamVariant(
                            id = "${stream.id}_${result.size}",
                            label = qualityName,
                            resolution = entry.res.ifEmpty { qualityName },
                            url = entry.url,
                            estimatedMb = mb.coerceAtLeast(1.0),
                            maxBytesLimit = 0L
                        )
                    )
                }
            } else {
                // Single Media Playlist (no #EXT-X-STREAM-INF): sample one middle segment to estimate real MB size
                val trimmedLines = lines.map { it.trim() }.filter { it.isNotEmpty() }
                val segUrls = trimmedLines.filter { !it.startsWith("#") }.mapNotNull { seg ->
                    try {
                        if (seg.startsWith("http")) seg else baseUri.resolve(seg).toString()
                    } catch (_: Exception) {
                        null
                    }
                }
                if (segUrls.isNotEmpty()) {
                    val playlistDur = parseHlsDurationSeconds(trimmedLines)
                    val dur = if (playlistDur > 5.0) playlistDur else stream.durationSec
                    val sampleUrl = segUrls[segUrls.size / 2]
                    val sampleBytes = probeTotalByteSize(sampleUrl)
                    val estimatedMb = if (sampleBytes > 4096L) {
                        val total = sampleBytes.toDouble() * segUrls.size.toDouble()
                        ((total / (1024.0 * 1024.0)) * 10.0).roundToInt() / 10.0
                    } else {
                        estimateSizeMb(dur, stream.height.coerceAtLeast(720))
                    }
                    val refHeight = if (stream.height >= 360) stream.height else 720
                    val refWidth = if (stream.width >= 480) stream.width else (refHeight * 16 / 9)
                    return listOf(
                        StreamVariant(
                            id = "${stream.id}_hls_orig",
                            label = "${stream.qualityHint} (HLS)",
                            resolution = "${refWidth}x$refHeight",
                            url = finalUrl,
                            estimatedMb = estimatedMb.coerceAtLeast(1.0),
                            maxBytesLimit = 0L
                        )
                    )
                }
            }
        } catch (_: Exception) {
        }
        val deduped = result.sortedByDescending { it.estimatedMb }.distinctBy { it.label }
        if (deduped.isNotEmpty()) return deduped
        return buildStandardQualityVariants(
            stream.id,
            stream.url,
            stream.width,
            stream.height,
            stream.durationSec,
            stream.exactSizeMb
        )
    }

    private fun recordMediaHeaders(
        url: String,
        hostLower: String,
        requestHeaders: Map<String, String>?
    ) {
        if (requestHeaders == null || requestHeaders.isEmpty()) return
        val extracted = HashMap<String, String>()
        requestHeaders["Referer"]?.takeIf { it.isNotBlank() }?.let {
            extracted["Referer"] = it
            lastCapturedHeaders["Referer"] = it
        }
        requestHeaders["Origin"]?.takeIf { it.isNotBlank() }?.let {
            extracted["Origin"] = it
            lastCapturedHeaders["Origin"] = it
        }
        requestHeaders["User-Agent"]?.takeIf { it.isNotBlank() }?.let {
            extracted["User-Agent"] = it
            lastCapturedHeaders["User-Agent"] = it
        }
        requestHeaders["Authorization"]?.takeIf { it.isNotBlank() }?.let {
            extracted["Authorization"] = it
        }
        if (extracted.isNotEmpty()) {
            if (headersByUrl.size > 64) {
                headersByUrl.clear()
            }
            headersByUrl[url] = extracted
            if (hostLower.isNotBlank()) {
                if (headersByHost.size > 32) {
                    headersByHost.clear()
                }
                headersByHost[hostLower] = extracted
            }
        }
    }

    fun getHeadersForUrl(url: String): Map<String, String> {
        val merged = HashMap<String, String>()
        merged.putAll(lastCapturedHeaders.filterKeys { !it.equals("Authorization", true) })
        val hostLower = try {
            URI(url).host?.lowercase() ?: ""
        } catch (_: Exception) {
            ""
        }
        if (hostLower.isNotBlank()) {
            headersByHost[hostLower]?.let { headers ->
                merged.putAll(headers.filterKeys { !it.equals("Authorization", true) })
            }
        }
        headersByUrl[url]?.let { merged.putAll(it) }
        return merged
    }

    private fun openConnection(urlStr: String, useProxy: Boolean = true): HttpURLConnection {
        val url = URL(urlStr)
        val port = if (useProxy) localProxyPort else 0
        if (port <= 0) throw java.io.IOException("Media probe proxy unavailable")
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", port))
        val conn = url.openConnection(proxy) as HttpURLConnection
        conn.instanceFollowRedirects = false
        val urlHeaders = getHeadersForUrl(urlStr)
        conn.setRequestProperty(
            "User-Agent",
            urlHeaders["User-Agent"]
                ?: "Mozilla/5.0 (Linux; Android 14; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36"
        )
        conn.setRequestProperty("Accept", "*/*")
        conn.setRequestProperty("Accept-Encoding", "identity")
        val ref = urlHeaders["Referer"] ?: currentPageUrl
        if (ref.isNotBlank()) {
            val origin = try {
                val uri = URI(ref)
                if (uri.host != null && uri.scheme in listOf("http", "https") &&
                    !(uri.scheme == "https" && url.protocol == "http")) {
                    URI(uri.scheme, null, uri.host, uri.port, "/", null, null).toString()
                } else ""
            } catch (_: Exception) { "" }
            if (origin.isNotEmpty()) conn.setRequestProperty("Referer", origin)
        }
        val origin = urlHeaders["Origin"]
        if (!origin.isNullOrBlank()) {
            conn.setRequestProperty("Origin", origin)
        }
        return conn
    }

    fun getDetectedStreams(): List<DetectedMediaStream> =
        seenUrls.values.sortedByDescending { it.detectedAtMs }

    fun findStreamById(id: String): DetectedMediaStream? =
        seenUrls.values.firstOrNull { it.id == id } ?: activePlayingVideo?.takeIf { it.id == id }

    fun getBestFallbackHttpUrl(): String? =
        recentManifestStreams.firstOrNull()
            ?: recentDirectVideoStreams.firstOrNull { !rejectedShortAdUrls.contains(it) }

    fun getAllCandidateHttpUrls(): List<String> =
        (recentManifestStreams + recentDirectVideoStreams).filterNot { rejectedShortAdUrls.contains(it) }

    fun getCandidateUrlsForStream(stream: DetectedMediaStream): List<String> {
        val out = LinkedHashSet<String>()
        fun addIfHttp(u: String?) {
            val s = u?.trim() ?: return
            if ((s.startsWith("https://") || s.startsWith("http://")) &&
                !rejectedShortAdUrls.contains(s) &&
                !isLikelyAdOrTrackerUrl(s, currentPageUrl)
            ) {
                out.add(s)
            }
        }
        addIfHttp(stream.url)
        addIfHttp(stream.fallbackDirectUrl)
        explicitPlayerStreams.forEach { addIfHttp(it.url) }
        recentManifestStreams.forEach { addIfHttp(it) }
        recentDirectVideoStreams.forEach { addIfHttp(it) }
        return out.toList()
    }

    fun shouldClearForUrlChange(oldUrl: String, newUrl: String): Boolean {
        if (oldUrl.isBlank() || newUrl.isBlank()) return false
        return try {
            val u1 = URI(oldUrl)
            val u2 = URI(newUrl)
            val h1 = u1.host?.lowercase() ?: ""
            val h2 = u2.host?.lowercase() ?: ""
            if (h1 != h2) return true
            val p1 = (u1.path ?: "/").trimEnd('/')
            val p2 = (u2.path ?: "/").trimEnd('/')
            p1 != p2
        } catch (_: Exception) {
            oldUrl.substringBefore("#") != newUrl.substringBefore("#")
        }
    }

    fun clearForNewPage() {
        activePlayingVideo = null
        seenUrls.clear()
        recentManifestStreams.clear()
        recentDirectVideoStreams.clear()
        explicitPlayerStreams.clear()
        recentTsSegments.clear()
        headersByUrl.clear()
        headersByHost.clear()
        probedUrls.clear()
    }

    private fun extractHost(url: String): String {
        return try {
            URI(url).host?.removePrefix("www.")?.ifEmpty { "web" } ?: "web"
        } catch (_: Exception) {
            "web"
        }
    }

    private fun cleanUpTitle(title: String): String {
        val trimmed = title.trim()
        if (trimmed.isEmpty() || trimmed.equals("Video", ignoreCase = true) || trimmed.equals("Web Video", ignoreCase = true)) {
            return "Playing Video"
        }
        return trimmed.take(68)
    }

    /**
     * Precision DOM Video Detector + XHR/Fetch Manifest Hook + Safe Cinema Mode Engine.
     */
    fun getDomVideoSnifferScript(bridgeToken: String = ""): String {
        val quotedToken = org.json.JSONObject.quote(bridgeToken)
        return """
        (function() {
            const __aetherBridgeTok = $quotedToken;
            if (window.__aetherMediaEngineV3Installed) return;
            window.__aetherMediaEngineV3Installed = true;

            window.__aetherCinemaActive = false;
            window.__aetherFocusedVideo = null;
            window.__aetherDetectedUrls = [];

            const AD_URL_PATTERNS = [
                'doubleclick', 'googlesyndication', 'imasdk', 'adserver',
                'preroll', 'midroll', 'vast', 'googleads', 'adsystem',
                'pemsrv', 'bxcdn.net', 'exoclick', 'realsrv', 'tsyndicate',
                'trafficjunky', 'juicyads', 'magsrv', 'vregister.php', 'click.php',
                'idzone=', 'is_vast=', 'ad-provider', 'videoads',
                'mediabook', 'videopreview', '/thumbs', '_preview', '/preview/', 'mouseover',
                'discord.com/assets', 'discordapp.com/assets', 'tenor.com', 'giphy.com'
            ];

            window.__aetherFetchedJsonUrls = window.__aetherFetchedJsonUrls || {};
            function resolveJsonMediaEndpoint(urlStr) {
                try {
                    if (!urlStr || window.__aetherFetchedJsonUrls[urlStr]) return;
                    window.__aetherFetchedJsonUrls[urlStr] = true;
                    fetch(urlStr, { credentials: 'include' }).then(function(r) {
                        if (!r || !r.ok) return null;
                        return r.json();
                    }).then(function(list) {
                        if (!Array.isArray(list)) return;
                        const bridge = window.AetherMediaBridge;
                        if (!bridge || !bridge.onExplicitPlayerSource) return;
                        for (let i = 0; i < list.length; i++) {
                            const entry = list[i];
                            if (entry && typeof entry.videoUrl === 'string' && entry.videoUrl.indexOf('http') === 0) {
                                bridge.onExplicitPlayerSource(__aetherBridgeTok, entry.videoUrl, entry.format || 'mp4', String(entry.quality || '720'));
                            }
                        }
                    }).catch(function(){});
                } catch (e) {}
            }

            function extractKnownPlayerSources() {
                try {
                    const bridge = window.AetherMediaBridge;
                    if (!bridge || !bridge.onExplicitPlayerSource) return;
                    if (window.html5player) {
                        if (typeof window.html5player.url_hls === 'string') {
                            bridge.onExplicitPlayerSource(__aetherBridgeTok, window.html5player.url_hls, 'HLS Master', 'HLS');
                        }
                        if (typeof window.html5player.url_high === 'string') {
                            bridge.onExplicitPlayerSource(__aetherBridgeTok, window.html5player.url_high, 'Yüksek Kalite MP4', 'high');
                        }
                        if (typeof window.html5player.url_low === 'string') {
                            bridge.onExplicitPlayerSource(__aetherBridgeTok, window.html5player.url_low, 'Standart MP4', 'low');
                        }
                    }
                    const keys = Object.keys(window);
                    for (let i = 0; i < keys.length; i++) {
                        const k = keys[i];
                        if (k.indexOf('flashvars_') === 0 && window[k] && Array.isArray(window[k].mediaDefinitions)) {
                            const defs = window[k].mediaDefinitions;
                            for (let j = 0; j < defs.length; j++) {
                                const d = defs[j];
                                if (d && typeof d.videoUrl === 'string' && d.videoUrl.indexOf('http') === 0) {
                                    const pathOnly = d.videoUrl.split('?')[0].toLowerCase();
                                    const isDirectOrHls = pathOnly.endsWith('.mp4') || pathOnly.endsWith('.m3u8') || pathOnly.endsWith('.webm');
                                    if (!isDirectOrHls && (d.videoUrl.indexOf('/media/') !== -1 || d.videoUrl.indexOf('get_media') !== -1 || d.remote === true)) {
                                        resolveJsonMediaEndpoint(d.videoUrl);
                                    } else {
                                        bridge.onExplicitPlayerSource(__aetherBridgeTok, d.videoUrl, d.format || 'Video', String(d.quality || ''));
                                    }
                                }
                            }
                        }
                    }
                    if (typeof window.jwplayer === 'function') {
                        try {
                            const pl = window.jwplayer().getPlaylist && window.jwplayer().getPlaylist();
                            if (Array.isArray(pl) && pl[0] && Array.isArray(pl[0].sources)) {
                                for (let s = 0; s < pl[0].sources.length; s++) {
                                    const srcObj = pl[0].sources[s];
                                    if (srcObj && typeof srcObj.file === 'string') {
                                        bridge.onExplicitPlayerSource(__aetherBridgeTok, srcObj.file, srcObj.label || 'JW', srcObj.label || '');
                                    }
                                }
                            }
                        } catch (e2) {}
                    }
                    if (window.videojs && window.videojs.players) {
                        try {
                            const pKeys = Object.keys(window.videojs.players);
                            for (let k = 0; k < pKeys.length; k++) {
                                const p = window.videojs.players[pKeys[k]];
                                const src = p && typeof p.currentSrc === 'function' ? p.currentSrc() : '';
                                if (typeof src === 'string' && src.indexOf('http') === 0) {
                                    bridge.onExplicitPlayerSource(__aetherBridgeTok, src, 'VideoJS', '720');
                                }
                            }
                        } catch (_) {}
                    }
                    const vidNodes = document.querySelectorAll('video, video source');
                    for (let i = 0; i < vidNodes.length; i++) {
                        const s = vidNodes[i].currentSrc || vidNodes[i].getAttribute('src') || '';
                        if (typeof s === 'string' && s.indexOf('http') === 0) {
                            bridge.onNetworkMediaCandidate && bridge.onNetworkMediaCandidate(__aetherBridgeTok, s);
                        }
                    }
                    const ogNodes = document.querySelectorAll('meta[property="og:video"], meta[property="og:video:secure_url"], meta[property="og:video:url"]');
                    for (let i = 0; i < ogNodes.length; i++) {
                        const content = ogNodes[i].getAttribute('content') || '';
                        if (content.indexOf('http') === 0) {
                            bridge.onNetworkMediaCandidate && bridge.onNetworkMediaCandidate(__aetherBridgeTok, content);
                        }
                    }
                    const ldNodes = document.querySelectorAll('script[type="application/ld+json"]');
                    for (let i = 0; i < ldNodes.length; i++) {
                        try {
                            const data = JSON.parse(ldNodes[i].textContent || '{}');
                            const items = Array.isArray(data) ? data : [data];
                            for (let m = 0; m < items.length; m++) {
                                const cu = items[m] && (items[m].contentUrl || items[m].embedUrl);
                                if (typeof cu === 'string' && cu.indexOf('http') === 0 &&
                                    (cu.indexOf('.mp4') !== -1 || cu.indexOf('.m3u8') !== -1 || cu.indexOf('.webm') !== -1)) {
                                    bridge.onNetworkMediaCandidate && bridge.onNetworkMediaCandidate(__aetherBridgeTok, cu);
                                }
                            }
                        } catch (_) {}
                    }
                    if (window.performance && typeof window.performance.getEntriesByType === 'function') {
                        const resEntries = window.performance.getEntriesByType('resource') || [];
                        for (let i = 0; i < resEntries.length; i++) {
                            const rName = resEntries[i] && resEntries[i].name;
                            if (typeof rName === 'string' && rName.indexOf('http') === 0) {
                                const low = rName.toLowerCase();
                                if (low.indexOf('.m3u8') !== -1 || low.indexOf('.mp4') !== -1 ||
                                    low.indexOf('.webm') !== -1 || low.indexOf('/hls/') !== -1 ||
                                    low.indexOf('videoplayback') !== -1 || low.indexOf('mime=video') !== -1) {
                                    bridge.onNetworkMediaCandidate && bridge.onNetworkMediaCandidate(__aetherBridgeTok, rName);
                                }
                            }
                        }
                    }
                } catch (e) {}
            }
            extractKnownPlayerSources();
            setTimeout(extractKnownPlayerSources, 1200);
            setTimeout(extractKnownPlayerSources, 3000);

            // =========================================================================
            // SITE FULLSCREEN BRIDGE: Hijack native fullscreen button -> Aether Cinema Mode
            // =========================================================================
            (function hookSiteFullscreen() {
                try {
                    try {
                        Object.defineProperty(document, 'fullscreenEnabled', { get: function(){ return true; }, configurable: true });
                        Object.defineProperty(document, 'webkitFullscreenEnabled', { get: function(){ return true; }, configurable: true });
                    } catch (e1) {}

                    function activateAetherCinemaForEl(el) {
                        try {
                            let v = null;
                            if (el && el.tagName === 'VIDEO') {
                                v = el;
                            } else if (el && el.querySelector) {
                                v = el.querySelector('video');
                            }
                            if (!v) {
                                const playerRoot = el && el.closest ? el.closest('#movie_player, .html5-video-player, .video-js, [class*="player"]') : null;
                                if (playerRoot) v = playerRoot.querySelector('video');
                            }
                            if (!v) v = findDominantPlayingVideo() || document.querySelector('video');
                            if (v) {
                                window.__aetherFocusedVideo = v;
                                reportVideoState(v);
                            }
                            if (window.__aetherEnterCinemaMode) window.__aetherEnterCinemaMode();
                            if (window.AetherMediaBridge && window.AetherMediaBridge.onSiteRequestedCinemaMode) {
                                window.AetherMediaBridge.onSiteRequestedCinemaMode(__aetherBridgeTok);
                            }
                        } catch (err) {}
                        return Promise.resolve();
                    }

                    const origReqFs = Element.prototype.requestFullscreen;
                    Element.prototype.requestFullscreen = function() {
                        if (this.tagName === 'VIDEO' || (this.querySelector && this.querySelector('video')) || findDominantPlayingVideo()) {
                            return activateAetherCinemaForEl(this);
                        }
                        return origReqFs ? origReqFs.apply(this, arguments) : Promise.resolve();
                    };
                    Element.prototype.webkitRequestFullscreen = Element.prototype.requestFullscreen;
                    Element.prototype.webkitRequestFullScreen = Element.prototype.requestFullscreen;

                    if (window.HTMLVideoElement && HTMLVideoElement.prototype) {
                        HTMLVideoElement.prototype.webkitEnterFullscreen = function() {
                            return activateAetherCinemaForEl(this);
                        };
                        HTMLVideoElement.prototype.webkitEnterFullScreen = HTMLVideoElement.prototype.webkitEnterFullscreen;
                        try {
                            Object.defineProperty(HTMLVideoElement.prototype, 'webkitSupportsFullscreen', {
                                get: function() { return true; },
                                configurable: true
                            });
                        } catch (e2) {}
                    }

                    document.addEventListener('click', function(e) {
                        try {
                            const target = e.target;
                            if (!target || !target.closest) return;
                            const fsBtn = target.closest(
                                '.ytp-fullscreen-button, .vjs-fullscreen-control, [data-action="fullscreen"], ' +
                                '[class*="fullscreen" i], [id*="fullscreen" i], [aria-label*="fullscreen" i], ' +
                                '[aria-label*="tam ekran" i], [title*="fullscreen" i], [title*="tam ekran" i]'
                            );
                            if (fsBtn) {
                                const root = fsBtn.closest('#movie_player, .html5-video-player, .video-js, [class*="player"], [id*="player"]') || document;
                                const vid = root.querySelector('video') || findDominantPlayingVideo();
                                if (vid) {
                                    e.preventDefault();
                                    e.stopImmediatePropagation();
                                    activateAetherCinemaForEl(vid);
                                }
                            }
                        } catch (e3) {}
                    }, true);
                } catch (e) {}
            })();

            function recordCandidateStreamUrl(u) {
                try {
                    if (!u || typeof u !== 'string') return;
                    if (u.indexOf('blob:') === 0 || u.indexOf('data:') === 0) return;
                    const a = document.createElement('a');
                    a.href = u;
                    const abs = a.href;
                    if (!abs || abs.indexOf('http') !== 0) return;
                    const low = abs.toLowerCase();
                    for (let i = 0; i < AD_URL_PATTERNS.length; i++) {
                        if (low.indexOf(AD_URL_PATTERNS[i]) !== -1) return;
                    }
                    if (low.indexOf('ump=1') !== -1 || low.indexOf('sabr=1') !== -1 || low.indexOf('mime=audio') !== -1) return;
                    if (low.indexOf('.m3u8') !== -1 || low.indexOf('.mp4') !== -1 ||
                        low.indexOf('.webm') !== -1 || low.indexOf('.mpd') !== -1 ||
                        low.indexOf('.ts') !== -1 || low.indexOf('.m4s') !== -1 ||
                        low.indexOf('videoplayback') !== -1 || low.indexOf('mime=video') !== -1 ||
                        low.indexOf('/hls/') !== -1 || low.indexOf('/get_file/') !== -1 ||
                        low.indexOf('master.txt') !== -1) {
                        if (low.indexOf('.ts') === -1 && low.indexOf('.m4s') === -1) {
                            if (window.__aetherDetectedUrls.indexOf(abs) === -1) {
                                if (low.indexOf('.m3u8') !== -1 || low.indexOf('/hls/') !== -1) {
                                    window.__aetherDetectedUrls.unshift(abs);
                                } else {
                                    window.__aetherDetectedUrls.push(abs);
                                }
                                if (window.__aetherDetectedUrls.length > 8) window.__aetherDetectedUrls.pop();
                            }
                        }
                        if (window.AetherMediaBridge && window.AetherMediaBridge.onNetworkMediaCandidate) {
                            window.AetherMediaBridge.onNetworkMediaCandidate(__aetherBridgeTok, abs);
                        }
                    }
                } catch (e) {}
            }

            // Inspect YouTube progressive formats (carry full video+audio MP4 URLs instead of DASH SABR chunks)
            try {
                if (location.hostname.indexOf('youtube.com') !== -1 &&
                    window.ytInitialPlayerResponse &&
                    window.ytInitialPlayerResponse.streamingData &&
                    Array.isArray(window.ytInitialPlayerResponse.streamingData.formats)
                ) {
                    const fmts = window.ytInitialPlayerResponse.streamingData.formats;
                    for (let i = fmts.length - 1; i >= 0; i--) {
                        if (fmts[i] && fmts[i].url) {
                            recordCandidateStreamUrl(fmts[i].url);
                        }
                    }
                }
            } catch (e) {}

            // Scan existing PerformanceResourceTiming entries for manifests/streams loaded before script injection
            try {
                const resources = window.performance.getEntriesByType('resource') || [];
                for (let i = 0; i < resources.length; i++) {
                    recordCandidateStreamUrl(resources[i].name);
                }
                if (window.PerformanceObserver) {
                    const obs = new PerformanceObserver(function(list) {
                        const entries = list.getEntries();
                        for (let i = 0; i < entries.length; i++) {
                            recordCandidateStreamUrl(entries[i].name);
                        }
                    });
                    obs.observe({ entryTypes: ['resource'] });
                }
            } catch (e) {}

            // Hook XMLHttpRequest & fetch (GET only) to catch dynamically loaded .m3u8 / .mp4 streams
            try {
                const origOpen = XMLHttpRequest.prototype.open;
                XMLHttpRequest.prototype.open = function(method, url) {
                    if (!method || String(method).toUpperCase() === 'GET') {
                        recordCandidateStreamUrl(url);
                    }
                    return origOpen.apply(this, arguments);
                };
                if (window.fetch) {
                    const origFetch = window.fetch;
                    window.fetch = function(input, init) {
                        const reqMethod = (init && init.method) ? init.method : (input && input.method ? input.method : 'GET');
                        if (String(reqMethod).toUpperCase() === 'GET') {
                            const url = (typeof input === 'string') ? input : (input && input.url ? input.url : '');
                            recordCandidateStreamUrl(url);
                        }
                        return origFetch.apply(this, arguments);
                    };
                }
            } catch (e) {}

            function isInsideAdOrPlayingAd(v) {
                try {
                    const src = (v.currentSrc || v.src || '').toLowerCase();
                    for (let i = 0; i < AD_URL_PATTERNS.length; i++) {
                        if (src.indexOf(AD_URL_PATTERNS[i]) !== -1) return true;
                    }
                    const playerRoot = v.closest('#movie_player, .html5-video-player, .video-js, [class*="player"]');
                    if (playerRoot) {
                        if (playerRoot.classList.contains('ad-showing') ||
                            playerRoot.classList.contains('ad-interrupting') ||
                            playerRoot.classList.contains('vjs-ad-playing')) {
                            return true;
                        }
                        const adOverlay = playerRoot.querySelector('.ytp-ad-player-overlay, .ima-ad-container, .video-ads, #player-advertising, [class*="vast"], [id*="vast"], [class*="skip-ad"]');
                        if (adOverlay && adOverlay.offsetParent !== null) {
                            return true;
                        }
                    }
                    let el = v;
                    let depth = 0;
                    while (el && el !== document.body && depth < 8) {
                        const cls = (typeof el.className === 'string' ? el.className : '').toLowerCase();
                        const id = (el.id || '').toLowerCase();
                        if (id.indexOf('google_ads') !== -1 || id.indexOf('ima_') !== -1 ||
                            cls.indexOf('ad-container') !== -1 || cls.indexOf('outstream') !== -1 ||
                            cls.indexOf('preroll') !== -1 || cls.indexOf('sponsor') !== -1) {
                            return true;
                        }
                        el = el.parentElement;
                        depth++;
                    }
                } catch (e) {}
                return false;
            }

            function isGenuineMainVideo(v) {
                if (!v || v.tagName !== 'VIDEO') return false;
                if (!document.body.contains(v)) return false;

                if (window.__aetherCinemaActive && window.__aetherFocusedVideo === v) {
                    return true;
                }

                const vw = v.videoWidth || 0;
                const vh = v.videoHeight || 0;
                if (vw < 220 || vh < 125) return false;

                const rect = v.getBoundingClientRect();
                if (rect.width < 200 || rect.height < 110) return false;
                if (rect.bottom < 40 || rect.top > window.innerHeight - 40) return false;

                const style = window.getComputedStyle(v);
                if (style.display === 'none' || style.visibility === 'hidden' || parseFloat(style.opacity || '1') < 0.15) {
                    return false;
                }

                if (v.loop && v.muted && !v.controls) return false;

                if (v.duration && isFinite(v.duration) && v.duration > 0 && v.duration < 8.0) {
                    return false;
                }

                if (isInsideAdOrPlayingAd(v)) return false;

                return true;
            }

            function getBestTitle(v) {
                try {
                    if (v.title && v.title.trim().length > 3) return v.title.trim();
                    if (v.getAttribute('aria-label') && v.getAttribute('aria-label').trim().length > 3) {
                        const lbl = v.getAttribute('aria-label').trim();
                        if (lbl.toLowerCase() !== 'video player') return lbl;
                    }
                    const og = document.querySelector('meta[property="og:title"]');
                    if (og && og.content && og.content.trim().length > 3) {
                        return og.content.trim();
                    }
                    const h1 = document.querySelector('h1');
                    if (h1 && h1.innerText && h1.innerText.trim().length > 3) {
                        return h1.innerText.trim();
                    }
                    if (document.title && document.title.trim().length > 3) {
                        return document.title.trim();
                    }
                } catch (e) {}
                return 'Oynatılan Ana Video';
            }

            function resolveBestSrc(v) {
                const sources = v.querySelectorAll('source');
                for (let i = 0; i < sources.length; i++) {
                    if (sources[i].src && sources[i].src.indexOf('http') === 0) {
                        recordCandidateStreamUrl(sources[i].src);
                    }
                }

                let src = v.currentSrc || v.src || '';
                if (src && src.indexOf('http') === 0) return src;

                for (let i = 0; i < sources.length; i++) {
                    if (sources[i].src && sources[i].src.indexOf('http') === 0) {
                        return sources[i].src;
                    }
                }
                const dataSrc = v.getAttribute('data-src') || v.getAttribute('data-video') || v.getAttribute('data-mp4');
                if (dataSrc && dataSrc.indexOf('http') === 0) return dataSrc;

                if (window.__aetherDetectedUrls && window.__aetherDetectedUrls.length > 0) {
                    return window.__aetherDetectedUrls[0];
                }
                return src;
            }

            function findDominantPlayingVideo() {
                if (window.__aetherCinemaActive && window.__aetherFocusedVideo && document.body.contains(window.__aetherFocusedVideo)) {
                    return window.__aetherFocusedVideo;
                }

                const vids = document.querySelectorAll('video');
                let bestVideo = null;
                let bestScore = -1;

                for (let i = 0; i < vids.length; i++) {
                    const v = vids[i];
                    const isPlaying = !v.paused && !v.ended && v.readyState >= 2 && v.currentTime > 0.2;
                    if (!isPlaying) continue;
                    if (!isGenuineMainVideo(v)) continue;

                    const rect = v.getBoundingClientRect();
                    let score = rect.width * rect.height;
                    if (!v.muted) score *= 1.5;
                    if (score > bestScore) {
                        bestScore = score;
                        bestVideo = v;
                    }
                }
                return bestVideo;
            }

            function reportVideoState(v) {
                if (!v) {
                    if (!window.__aetherCinemaActive && window.AetherMediaBridge && window.AetherMediaBridge.onMainVideoCleared) {
                        window.AetherMediaBridge.onMainVideoCleared(__aetherBridgeTok);
                    }
                    return;
                }

                window.__aetherFocusedVideo = v;
                const src = resolveBestSrc(v);
                const title = getBestTitle(v);
                const durationSec = (v.duration && !isNaN(v.duration) && isFinite(v.duration)) ? v.duration : 0.0;
                const currentTimeSec = (v.currentTime && !isNaN(v.currentTime)) ? v.currentTime : 0.0;
                const width = v.videoWidth || Math.round(v.clientWidth) || 640;
                const height = v.videoHeight || Math.round(v.clientHeight) || 360;
                const isPaused = !!v.paused;
                const isMuted = !!v.muted;
                const rate = v.playbackRate || 1.0;

                if (window.AetherMediaBridge && window.AetherMediaBridge.onRealVideoPlayback) {
                    window.AetherMediaBridge.onRealVideoPlayback(
                        __aetherBridgeTok, src, title, durationSec, width, height, currentTimeSec, isPaused, isMuted, rate
                    );
                }
            }

            document.addEventListener('playing', function(e) {
                if (e.target && e.target.tagName === 'VIDEO') {
                    setTimeout(function() {
                        const mainVid = findDominantPlayingVideo();
                        if (mainVid) reportVideoState(mainVid);
                    }, 150);
                }
            }, true);

            document.addEventListener('timeupdate', function(e) {
                if (e.target && e.target.tagName === 'VIDEO') {
                    if (window.__aetherFocusedVideo === e.target || !window.__aetherFocusedVideo) {
                        const mainVid = findDominantPlayingVideo();
                        if (mainVid === e.target || window.__aetherCinemaActive) {
                            reportVideoState(e.target);
                        }
                    }
                }
            }, true);

            setInterval(function() {
                try {
                    const mainVid = findDominantPlayingVideo();
                    if (window.__aetherCinemaActive) {
                        const fv = window.__aetherFocusedVideo;
                        const urlChanged = window.__aetherCinemaUrl && location.href !== window.__aetherCinemaUrl;
                        if (!fv || !document.body.contains(fv) || fv.ended || urlChanged) {
                            window.__aetherExitCinemaMode();
                            if (window.AetherMediaBridge && window.AetherMediaBridge.onCinemaAutoExited) {
                                window.AetherMediaBridge.onCinemaAutoExited(__aetherBridgeTok);
                            }
                            return;
                        }
                    }
                    if (mainVid) {
                        reportVideoState(mainVid);
                    } else if (!window.__aetherCinemaActive) {
                        const fv = window.__aetherFocusedVideo;
                        if (!fv || !document.body.contains(fv) || fv.ended || isInsideAdOrPlayingAd(fv)) {
                            window.__aetherFocusedVideo = null;
                            if (window.AetherMediaBridge && window.AetherMediaBridge.onMainVideoCleared) {
                                window.AetherMediaBridge.onMainVideoCleared(__aetherBridgeTok);
                            }
                        }
                    }
                } catch (e) {}
            }, 900);

            window.addEventListener('popstate', function() {
                if (window.__aetherCinemaActive) {
                    window.__aetherExitCinemaMode();
                    if (window.AetherMediaBridge && window.AetherMediaBridge.onCinemaAutoExited) {
                        window.AetherMediaBridge.onCinemaAutoExited(__aetherBridgeTok);
                    }
                }
            });

            // =========================================================================
            // AETHER ISOLATED CINEMA MODE CONTROLLER (NO GLOBAL ZOOM / NO STUCK OVERLAY)
            // =========================================================================
            window.__aetherEnterCinemaMode = function() {
                try {
                    const v = window.__aetherFocusedVideo || findDominantPlayingVideo() || document.querySelector('video');
                    if (!v) return false;
                    window.__aetherFocusedVideo = v;
                    window.__aetherCinemaActive = true;
                    window.__aetherCinemaUrl = location.href;
                    window.__aetherSavedScroll = { x: window.scrollX || 0, y: window.scrollY || 0 };

                    let backdrop = document.getElementById('__aether_cinema_backdrop');
                    if (!backdrop) {
                        backdrop = document.createElement('div');
                        backdrop.id = '__aether_cinema_backdrop';
                        backdrop.style.cssText = 'position:fixed;inset:0;width:100%;height:100%;background:#000000;z-index:2147483645;pointer-events:none;';
                        document.body.appendChild(backdrop);
                    }

                    let styleEl = document.getElementById('__aether_cinema_style');
                    if (!styleEl) {
                        styleEl = document.createElement('style');
                        styleEl.id = '__aether_cinema_style';
                        styleEl.innerHTML =
                            '.aether-cinema-parent { overflow: visible !important; contain: none !important; clip-path: none !important; z-index: 2147483646 !important; } ' +
                            'video.aether-cinema-video { position: fixed !important; inset: 0 !important; width: 100% !important; height: 100% !important; max-width: none !important; max-height: none !important; z-index: 2147483647 !important; background: #000000 !important; object-fit: contain !important; margin: 0 !important; padding: 0 !important; border: none !important; transform: none !important; visibility: visible !important; opacity: 1 !important; } ' +
                            'video.aether-cinema-video.aether-fit-cover { object-fit: cover !important; }';
                        document.head.appendChild(styleEl);
                    }

                    v.classList.add('aether-cinema-video');
                    let p = v.parentElement;
                    while (p && p !== document.documentElement) {
                        p.classList.add('aether-cinema-parent');
                        p = p.parentElement;
                    }

                    if (v.paused) {
                        v.play().catch(function(){});
                    }
                    reportVideoState(v);
                    return true;
                } catch (e) {
                    return false;
                }
            };

            window.__aetherExitCinemaMode = function() {
                try {
                    window.__aetherCinemaActive = false;
                    const backdrop = document.getElementById('__aether_cinema_backdrop');
                    if (backdrop && backdrop.parentNode) {
                        backdrop.parentNode.removeChild(backdrop);
                    }
                    const styleEl = document.getElementById('__aether_cinema_style');
                    if (styleEl && styleEl.parentNode) {
                        styleEl.parentNode.removeChild(styleEl);
                    }
                    const parents = document.querySelectorAll('.aether-cinema-parent');
                    for (let i = 0; i < parents.length; i++) {
                        parents[i].classList.remove('aether-cinema-parent');
                    }
                    const vids = document.querySelectorAll('.aether-cinema-video');
                    for (let i = 0; i < vids.length; i++) {
                        vids[i].classList.remove('aether-cinema-video', 'aether-fit-cover');
                    }
                    if (window.__aetherSavedScroll) {
                        window.scrollTo(window.__aetherSavedScroll.x, window.__aetherSavedScroll.y);
                        window.__aetherSavedScroll = null;
                    }
                    const v = window.__aetherFocusedVideo;
                    if (v) reportVideoState(v);
                } catch (e) {}
            };

            window.__aetherPlayerCommand = function(cmd, val) {
                try {
                    const v = window.__aetherFocusedVideo || findDominantPlayingVideo();
                    if (!v) return;
                    switch (cmd) {
                        case 'togglePlay':
                            if (v.paused) v.play(); else v.pause();
                            break;
                        case 'seekTo':
                            v.currentTime = parseFloat(val);
                            break;
                        case 'seekBy':
                        case 'seekRelative':
                            v.currentTime = Math.max(0, (v.currentTime || 0) + parseFloat(val));
                            break;
                        case 'setSpeed':
                            v.playbackRate = parseFloat(val);
                            break;
                        case 'toggleMute':
                            v.muted = !v.muted;
                            break;
                        case 'toggleFit':
                            v.classList.toggle('aether-fit-cover');
                            break;
                        case 'setFit':
                            if (val === 'cover') v.classList.add('aether-fit-cover');
                            else v.classList.remove('aether-fit-cover');
                            break;
                    }
                    reportVideoState(v);
                } catch (e) {}
            };
        })();
    """.trimIndent()
    }
}

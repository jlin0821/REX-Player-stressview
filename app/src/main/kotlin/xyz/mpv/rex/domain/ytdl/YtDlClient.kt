package xyz.mpv.rex.domain.ytdl

import android.content.Context
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.playlist.PlaylistInfo
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import xyz.mpv.rex.domain.ytdl.model.AudioTrack
import xyz.mpv.rex.domain.ytdl.model.ResolvedPlaylist
import xyz.mpv.rex.domain.ytdl.model.ResolvedPlaylistEntry
import xyz.mpv.rex.domain.ytdl.model.ResolvedStream
import xyz.mpv.rex.domain.ytdl.model.StreamExtractionOptions
import xyz.mpv.rex.domain.ytdl.model.VideoQuality
import xyz.mpv.rex.domain.ytdl.model.YtdlpStatus
import xyz.mpv.rex.preferences.YtdlPreferences
import xyz.mpv.rex.utils.media.HttpUtils
import java.util.concurrent.TimeUnit

class YtDlClient(
    private val context: Context,
    private val preferences: YtdlPreferences? = null,
) {
    fun isAddonInstalled(): Boolean = true
    fun isAddonAuthentic(): Boolean = true

    fun isKnownWebPlatform(url: String): Boolean {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        val host = uri.host?.lowercase() ?: return false

        if (KNOWN_WEB_PLATFORMS.any { platform ->
                host == platform || host.endsWith(".$platform")
            }
        ) {
            return true
        }

        val custom = preferences?.getParsedCustomDomains().orEmpty()
        return custom.any { domain ->
            host == domain || host.endsWith(".$domain")
        }
    }

    fun requiresYtdl(url: String): Boolean {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme != "http" && scheme != "https") return false

        val host = uri.host?.lowercase() ?: ""
        if (host == "localhost" || host == "127.0.0.1" || host.startsWith("192.168.") || host.startsWith("10.")) {
            return false
        }

        if (HttpUtils.isDirectMediaUrl(uri)) {
            return false
        }

        return isKnownWebPlatform(url)
    }

    suspend fun isEngineReady(): Boolean = true

    suspend fun getStatus(): YtdlpStatus = YtdlpStatus(
        isInstalled = true,
        version = "Built-in NewPipe + Invidious",
        channel = "StressView Native",
        origin = "In-Process JVM",
        variant = if (forceInvidiousMode) "Invidious Forced" else "Auto (NewPipe -> Invidious)",
    )

    suspend fun resolveStream(
        url: String,
        options: StreamExtractionOptions = StreamExtractionOptions(),
    ): ResolvedStream = withContext(Dispatchers.IO) {
        val videoId = extractVideoId(url)
        val useInvidiousOnly = forceInvidiousMode ||
            (options.extractorArgs?.contains("invidious", ignoreCase = true) == true)

        if (!useInvidiousOnly) {
            try {
                return@withContext resolveViaNewPipe(url)
            } catch (e: Exception) {
                Log.w(TAG, "NewPipe extraction failed, falling back to Invidious: ${e.message}")
                if (videoId == null) {
                    return@withContext ResolvedStream.failure("Extraction error: ${e.message}")
                }
            }
        }

        if (videoId != null) {
            return@withContext resolveViaInvidious(videoId)
        }

        ResolvedStream.failure("Could not extract video ID from $url")
    }

        private fun resolveViaNewPipe(url: String): ResolvedStream {
        ensureNewPipeInit()
        val info = StreamInfo.getInfo(ServiceList.YouTube, url)

        val audioTracks = info.audioStreams.map { audio ->
            AudioTrack(
                url = audio.content,
                lang = audio.audioLocale?.language,
                codec = audio.codec,
                bitrate = (audio.averageBitrate * 1000).toLong(),
                label = "${audio.audioTrackName ?: audio.audioLocale?.displayLanguage ?: "Audio"} (${audio.averageBitrate}kbps)"
            )
        }
        val bestAudioUrl = info.audioStreams.maxByOrNull { it.averageBitrate }?.content

        val qualities = mutableListOf<VideoQuality>()

        // Video-only adaptive streams (720p, 1080p, 1440p, 4K) paired with best audio
        info.videoOnlyStreams
            .sortedByDescending { it.height }
            .forEach { v ->
                qualities.add(
                    VideoQuality(
                        id = "dash_${v.height}_${v.fps}",
                        label = "${v.height}p${if (v.fps > 30) v.fps else ""}",
                        height = v.height,
                        width = v.width,
                        fps = v.fps,
                        codec = v.codec,
                        bitrate = v.bitrate.toLong(),
                        videoUrl = v.content,
                        audioUrl = bestAudioUrl,
                        isDASH = true,
                        isAudioOnly = false,
                    )
                )
            }

        // Progressive muxed streams fallback
        info.videoStreams
            .sortedByDescending { it.height }
            .forEach { v ->
                qualities.add(
                    VideoQuality(
                        id = "mux_${v.height}_${v.fps}",
                        label = "${v.height}p (Muxed)",
                        height = v.height,
                        width = v.width,
                        fps = v.fps,
                        codec = v.codec,
                        bitrate = v.bitrate.toLong(),
                        videoUrl = v.content,
                        audioUrl = null,
                        isDASH = false,
                        isAudioOnly = false,
                    )
                )
            }

        val selected = qualities.firstOrNull { it.height <= 1080 } ?: qualities.firstOrNull()
            ?: return ResolvedStream.failure("No playable video streams returned")

        val subtitleMap = info.subtitles.associate { sub ->
            (sub.displayLanguageName ?: sub.languageTag ?: "sub") to sub.content
        }

        // Cache related videos in memory for our upcoming Related Videos drawer
        lastRelatedItems = info.relatedItems.filterIsInstance<StreamInfoItem>()

        return ResolvedStream(
            isSuccess = true,
            videoUrl = selected.videoUrl,
            audioUrl = selected.audioUrl,
            audioTracks = audioTracks,
            title = info.name,
            durationSeconds = info.duration.toInt(),
            thumbnailUrl = info.thumbnails.maxByOrNull { it.width }?.url,
            uploader = info.uploaderName,
            subtitles = subtitleMap,
            availableQualities = qualities,
        )
    }

    private fun resolveViaInvidious(videoId: String): ResolvedStream {
        var lastErr = "All Invidious instances failed"
        for (base in invidiousInstances) {
            try {
                val req = okhttp3.Request.Builder()
                    .url("${base.trimEnd('/')}/api/v1/videos/$videoId")
                    .build()

                httpClient.newCall(req).execute().use { res ->
                    if (!res.isSuccessful) {
                        lastErr = "$base returned HTTP ${res.code}"
                        return@use
                    }
                    val bodyStr = res.body?.string() ?: return@use
                    val json = JSONObject(bodyStr)
                    val title = json.optString("title", videoId)
                    val uploader = json.optString("author", "")
                    val duration = json.optInt("lengthSeconds", 0)

                    val audioTracks = mutableListOf<AudioTrack>()
                    val qualities = mutableListOf<VideoQuality>()

                    val adaptive = json.optJSONArray("adaptiveFormats")
                    if (adaptive != null) {
                        for (i in 0 until adaptive.length()) {
                            val item = adaptive.getJSONObject(i)
                            val type = item.optString("type")
                            val streamUrl = item.optString("url")
                            val bitrate = item.optLong("bitrate", 0L)
                            if (type.startsWith("audio/") && streamUrl.isNotEmpty()) {
                                audioTracks.add(
                                    AudioTrack(
                                        url = streamUrl,
                                        codec = type,
                                        bitrate = bitrate,
                                        label = "Audio (${bitrate / 1000}kbps)"
                                    )
                                )
                            }
                        }

                        val bestAudio = audioTracks.maxByOrNull { it.bitrate }?.url
                        for (i in 0 until adaptive.length()) {
                            val item = adaptive.getJSONObject(i)
                            val type = item.optString("type")
                            val streamUrl = item.optString("url")
                            val label = item.optString("qualityLabel", "")
                            val height = label.substringBefore("p").toIntOrNull() ?: 0
                            val fps = item.optInt("fps", 30)
                            if (type.startsWith("video/") && streamUrl.isNotEmpty() && height > 0) {
                                qualities.add(
                                    VideoQuality(
                                        id = "inv_${height}_$fps",
                                        label = "$label (Invidious)",
                                        height = height,
                                        fps = fps,
                                        codec = type,
                                        bitrate = item.optLong("bitrate", 0L),
                                        videoUrl = streamUrl,
                                        audioUrl = bestAudio,
                                        isDASH = bestAudio != null,
                                    )
                                )
                            }
                        }
                    }

                    // Fallback to progressive muxed streams if adaptive formats were empty
                    if (qualities.isEmpty()) {
                        val muxed = json.optJSONArray("formatStreams")
                        if (muxed != null) {
                            for (i in 0 until muxed.length()) {
                                val item = muxed.getJSONObject(i)
                                val streamUrl = item.optString("url")
                                val label = item.optString("qualityLabel", "Muxed")
                                val height = label.substringBefore("p").toIntOrNull() ?: 360
                                if (streamUrl.isNotEmpty()) {
                                    qualities.add(
                                        VideoQuality(
                                            id = "inv_mux_$height",
                                            label = "$label (Invidious Muxed)",
                                            height = height,
                                            videoUrl = streamUrl,
                                            audioUrl = null,
                                            isDASH = false,
                                        )
                                    )
                                }
                            }
                        }
                    }

                    val sortedQualities = qualities.sortedByDescending { it.height }
                    val selected = sortedQualities.firstOrNull { it.height <= 1080 }
                        ?: sortedQualities.firstOrNull()

                    if (selected != null) {
                        activeInvidiousHost = base
                        return ResolvedStream(
                            isSuccess = true,
                            videoUrl = selected.videoUrl,
                            audioUrl = selected.audioUrl,
                            audioTracks = audioTracks,
                            title = "$title [Invidious]",
                            durationSeconds = duration,
                            thumbnailUrl = "https://ytimg.com",
                            uploader = uploader,
                            availableQualities = sortedQualities,
                        )
                    }
                }
            } catch (e: Exception) {
                lastErr = e.message ?: "Network error"
            }
        }
        return ResolvedStream.failure("Invidious fallback failed: $lastErr")
    }
    suspend fun extractPlaylist(
        url: String,
        options: StreamExtractionOptions = StreamExtractionOptions(),
    ): ResolvedPlaylist = withContext(Dispatchers.IO) {
        try {
            ensureNewPipeInit()
            val playlist = PlaylistInfo.getInfo(ServiceList.YouTube, url)
            val entries = playlist.relatedItems
                .filterIsInstance<StreamInfoItem>()
                .map { item ->
                    ResolvedPlaylistEntry(
                        id = extractVideoId(item.url),
                        url = item.url,
                        title = item.name ?: "Untitled",
                        artist = item.uploaderName,
                        thumbnailUrl = item.thumbnails.maxByOrNull { it.width }?.url,
                        durationSeconds = item.duration.toInt(),
                    )
                }
            ResolvedPlaylist(
                isSuccess = true,
                sourceUrl = url,
                title = playlist.name,
                entries = entries,
            )
        } catch (e: Exception) {
            ResolvedPlaylist.failure(url, "Playlist error: ${e.message}")
        }
    }

    suspend fun runInstall(onLog: (String) -> Unit): Boolean {
        onLog("Built-in NewPipeExtractor + Invidious engine is already active.")
        return true
    }

    suspend fun runUpdate(nightly: Boolean, onLog: (String) -> Unit): Boolean {
        onLog("Extractor is compiled natively inside APK.")
        return true
    }

    fun unbind() {
        // No external IPC service bound
    }

    companion object {
        private const val TAG = "YtDlClient"
        const val ADDON_PACKAGE = "xyz.mpv.rex.addon.ytdl"
        const val ACTION_BIND = "xyz.mpv.rex.addon.ytdl.BIND_SERVICE"

        @Volatile
        var forceInvidiousMode: Boolean = false

        @Volatile
        var activeInvidiousHost: String = "https://nadeko.net"

        @Volatile
        var lastRelatedItems: List<StreamInfoItem> = emptyList()

        var invidiousInstances = listOf(
            "https://nadeko.net",
            "https://nerdvpn.de",
            "https://yewtu.be",
        )

        @Volatile
        private var isNewPipeInitialized = false

        private val httpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .build()
        }

        @Synchronized
        private fun ensureNewPipeInit() {
            if (isNewPipeInitialized) return
            NewPipe.init(object : Downloader() {
                override fun execute(request: Request): Response {
                    val reqBuilder = okhttp3.Request.Builder()
                        .url(request.url())
                        .method(request.httpMethod(), request.dataToSend()?.toRequestBody())

                    request.headers().forEach { (key, values) ->
                        values.forEach { value -> reqBuilder.addHeader(key, value) }
                    }

                    httpClient.newCall(reqBuilder.build()).execute().use { res ->
                        return Response(
                            res.code,
                            res.message,
                            res.headers.toMultimap(),
                            res.body?.string(),
                            res.request.url.toString(),
                        )
                    }
                }
            })
            isNewPipeInitialized = true
        }

        fun extractVideoId(url: String): String? {
            val regex = Regex("(?:v=|youtu\\.be/|shorts/|embed/|live/)([A-Za-z0-9_-]{11})")
            return regex.find(url)?.groupValues?.get(1)
        }

        val KNOWN_WEB_PLATFORMS = setOf(
            "youtube.com",
            "youtu.be",
            "yt.be",
            "youtube-nocookie.com",
        )
    }
}

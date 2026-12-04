package xyz.mpv.rex.extractor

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
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import java.util.concurrent.TimeUnit

data class RelatedVideoItem(
    val videoId: String,
    val title: String,
    val uploader: String,
    val durationSec: Long,
    val thumbnailUrl: String
)

data class ResolvedPlayback(
    val videoId: String,
    val title: String,
    val videoUrl: String,
    val audioUrl: String?,
    val sourceLabel: String, // "NewPipe" or "Invidious"
    val relatedVideos: List<RelatedVideoItem>
)

object StressStreamResolver {

@Volatile
private var initialized = false

@Synchronized
private fun ensureInit() {
    if (initialized) return
    val client = OkHttpClient.Builder()
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    NewPipe.init(object : Downloader() {
        override fun execute(request: Request): Response {
            val httpMethod = request.httpMethod()
            val url = request.url()
            val headers = request.headers()
            val dataToSend = request.dataToSend()

            val requestBody = dataToSend?.toRequestBody(null)
            val okHttpRequestBuilder = okhttp3.Request.Builder()
                .method(httpMethod, requestBody)
                .url(url)
                .addHeader("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:128.0) Gecko/20100101 Firefox/128.0")

            headers.forEach { (headerName, headerValueList) ->
                if (headerValueList.size > 1) {
                    okHttpRequestBuilder.removeHeader(headerName)
                    headerValueList.forEach { okHttpRequestBuilder.addHeader(headerName, it) }
                } else if (headerValueList.size == 1) {
                    okHttpRequestBuilder.header(headerName, headerValueList[0])
                }
            }

            client.newCall(okHttpRequestBuilder.build()).execute().use { response ->
                val responseBodyToReturn = response.body?.string()
                val latestUrl = response.request.url.toString()
                return Response(
                    response.code,
                    response.message,
                    response.headers.toMultimap(),
                    responseBodyToReturn,
                    latestUrl
                )
            }
        }
    })
    initialized = true
}

    fun isYouTubeUrl(input: String): Boolean {
        val lower = input.lowercase()
        return lower.contains("://youtube.com") ||
            lower.contains("youtu.be/") ||
            lower.contains("music.://youtube.com")
    }

fun extractVideoId(input: String): String {
    val trimmed = input.trim()

    val regex = Regex(
        """(?:v=|youtu\.be/|shorts/|embed/|live/)([A-Za-z0-9_-]{11})"""
    )

    return regex.find(trimmed)?.groupValues?.get(1)
        ?: trimmed
}

    suspend fun resolve(
        urlOrId: String,
        forceInvidious: Boolean = false
    ): ResolvedPlayback = withContext(Dispatchers.IO) {
        val videoId = extractVideoId(urlOrId)
        val watchUrl = "https://www.youtube.comwatch?v=$videoId"

        if (!forceInvidious) {
            try {
                return@withContext resolveViaNewPipe(videoId, watchUrl)
            } catch (_: Exception) {
                // Auto-fallback to Invidious if NewPipe fails
            }
        }
        return@withContext resolveViaInvidious(videoId)
    }

    private fun resolveViaNewPipe(videoId: String, watchUrl: String): ResolvedPlayback {
        ensureInit()
        val info = StreamInfo.getInfo(ServiceList.YouTube, watchUrl)

        val videoStream = info.videoOnlyStreams
            .filter { it.height <= 1080 }
            .maxByOrNull { it.height }
            ?: info.videoStreams.maxByOrNull { it.height }
            ?: throw IllegalStateException("No video stream found via NewPipe")

        val audioStream = if (videoStream.isVideoOnly) {
            info.audioStreams.maxByOrNull { it.averageBitrate }
        } else null

        val related = info.relatedItems
            .filterIsInstance<StreamInfoItem>()
            .map { item ->
                RelatedVideoItem(
                    videoId = extractVideoId(item.url),
                    title = item.name ?: "",
                    uploader = item.uploaderName ?: "",
                    durationSec = item.duration,
                    thumbnailUrl = item.thumbnails.maxByOrNull { it.width }?.url ?: ""
                )
            }

        return ResolvedPlayback(
            videoId = videoId,
            title = info.name ?: videoId,
            videoUrl = videoStream.content,
            audioUrl = audioStream?.content,
            sourceLabel = "NewPipe",
            relatedVideos = related
        )
    }

    private fun resolveViaInvidious(videoId: String): ResolvedPlayback {
        var lastError: Exception? = null
        for (base in invidiousInstances) {
            try {
                val req = okhttp3.Request.Builder()
                    .url("${base.trimEnd('/')}/api/v1/videos/$videoId")
                    .build()

                client.newCall(req).execute().use { res ->
                    if (!res.isSuccessful) throw IllegalStateException("HTTP ${res.code}")
                    val json = JSONObject(res.body!!.string())
                    val title = json.optString("title", videoId)

                    var videoUrl: String? = null
                    var audioUrl: String? = null

                    val adaptive = json.optJSONArray("adaptiveFormats")
                    if (adaptive != null) {
                        for (i in 0 until adaptive.length()) {
                            val fmt = adaptive.getJSONObject(i)
                            val type = fmt.optString("type")
                            if (type.startsWith("video/mp4") && videoUrl == null) {
                                videoUrl = fmt.getString("url")
                            } else if (type.startsWith("audio/") && audioUrl == null) {
                                audioUrl = fmt.getString("url")
                            }
                        }
                    }

                    // Fallback to muxed formatStreams if adaptive failed
                    if (videoUrl == null) {
                        val muxed = json.optJSONArray("formatStreams")
                        if (muxed != null && muxed.length() > 0) {
                            videoUrl = muxed.getJSONObject(muxed.length() - 1).getString("url")
                        }
                    }

                    if (videoUrl == null) throw IllegalStateException("No streams in JSON")

                    val relatedList = mutableListOf<RelatedVideoItem>()
                    val recArray = json.optJSONArray("recommendedVideos")
                    if (recArray != null) {
                        for (i in 0 until recArray.length()) {
                            val r = recArray.getJSONObject(i)
                            val rId = r.optString("videoId")
                            if (rId.isNotEmpty()) {
                                relatedList.add(
                                    RelatedVideoItem(
                                        videoId = rId,
                                        title = r.optString("title"),
                                        uploader = r.optString("author"),
                                        durationSec = r.optLong("lengthSeconds", 0L),
                                        thumbnailUrl = "https://i.ytimg.com/vi/$rId/hqdefault.jpg"
                                    )
                                )
                            }
                        }
                    }

                    return ResolvedPlayback(
                        videoId = videoId,
                        title = title,
                        videoUrl = videoUrl,
                        audioUrl = audioUrl,
                        sourceLabel = "Invidious",
                        relatedVideos = relatedList
                    )
                }
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: IllegalStateException("All Invidious instances failed")
    }
}

/*
 * ServerSink.kt - sends each window to the classifier server (POST /window) and reports the results
 * per video. Based on ScrollSense's ServerSink, with two differences:
 *
 *  - session = the VIDEO id, so the server's per-session memory starts fresh for every video and one
 *    video's scores don't leak into the next;
 *  - windows are never dropped (every window of a rated video should be in the data). Bitmaps are
 *    turned into small JPEGs immediately, so a backlog costs little memory.
 */
package com.example.scrollsensetester

import android.graphics.Bitmap
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** What is kept of an analysed window (no bitmaps). */
class AnalysedWindow(
    val index: Int,             // 1-based within its video
    val startMs: Long,
    val endMs: Long,
    val ocrText: String,
    val appPackage: String?,
    val archiveJpeg: ByteArray?,
    val result: JSONObject?,    // null if the server failed for this window
    val error: String? = null,
)

class ServerSink(
    baseUrl: String,
    private val apiKey: String,
    private val idTokenProvider: suspend () -> String? = { null },
    private val onWindowDone: (videoId: String, w: AnalysedWindow) -> Unit,
    /** All windows of the video were processed (called after its last [onWindowDone]). */
    private val onVideoComplete: (videoId: String) -> Unit,
) : VideoWindowSink {

    companion object {
        private const val TAG = "ScreenCat"
        private const val MAX_SIDE = 640
        private const val JPEG_QUALITY = 75
        private const val ARCHIVE_MAX_SIDE = 480
        private const val ARCHIVE_QUALITY = 40
        private val RETRY_DELAYS_MS = listOf(3_000L, 10_000L)   // e.g. 503 while a new server instance loads models
    }

    private sealed interface Item
    private class Encoded(
        val videoId: String,
        val startMs: Long,
        val endMs: Long,
        val screenText: String,
        val appPackage: String?,
        val jpeg: ByteArray?,
        val archive: ByteArray?,
        val audio: FloatArray,
    ) : Item
    private class End(val videoId: String) : Item

    private val endpoint = run {
        val trimmed = baseUrl.trim()
        require(trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            "Invalid server base URL: '$baseUrl'"
        }
        trimmed.trimEnd('/') + "/window"
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = Channel<Item>(Channel.UNLIMITED)
    private val windowCounts = HashMap<String, Int>()   // worker coroutine only

    init {
        scope.launch {
            for (item in queue) {
                when (item) {
                    is End -> {
                        windowCounts.remove(item.videoId)
                        runCatching { onVideoComplete(item.videoId) }
                            .onFailure { Log.w(TAG, "onVideoComplete failed", it) }
                    }
                    is Encoded -> {
                        val index = (windowCounts[item.videoId] ?: 0) + 1
                        windowCounts[item.videoId] = index
                        val analysed = try {
                            val result = postWithRetry(item)
                            AnalysedWindow(index, item.startMs, item.endMs, item.screenText, item.appPackage, item.archive, result)
                        } catch (e: Exception) {
                            Log.e(TAG, "window upload failed: ${e.message}")
                            AnalysedWindow(index, item.startMs, item.endMs, item.screenText, item.appPackage, item.archive,
                                null, e.message ?: e.javaClass.simpleName)
                        }
                        runCatching { onWindowDone(item.videoId, analysed) }
                            .onFailure { Log.w(TAG, "onWindowDone failed", it) }
                    }
                }
            }
        }
    }

    override suspend fun onWindow(w: Window) {
        val frame = w.frames.lastOrNull()?.takeIf { !it.isRecycled }
        val encoded = Encoded(
            videoId = w.videoId,
            startMs = w.startMs,
            endMs = w.endMs,
            screenText = w.screenText,
            appPackage = w.appPackage,
            jpeg = frame?.let { jpegBytes(it, MAX_SIDE, JPEG_QUALITY) },
            archive = frame?.let { jpegBytes(it, ARCHIVE_MAX_SIDE, ARCHIVE_QUALITY) },
            audio = w.audio,
        )
        w.frames.forEach { if (!it.isRecycled) it.recycle() }
        queue.trySend(encoded)
    }

    override fun onVideoEnd(videoId: String) {
        queue.trySend(End(videoId))
    }

    fun close() {
        queue.close()
        scope.cancel()
    }

    private suspend fun postWithRetry(item: Encoded): JSONObject {
        var last: Exception? = null
        for (attempt in 0..RETRY_DELAYS_MS.size) {
            try {
                return post(item)
            } catch (e: Exception) {
                last = e
                if (attempt < RETRY_DELAYS_MS.size) delay(RETRY_DELAYS_MS[attempt])
            }
        }
        throw last ?: IllegalStateException("upload failed")
    }

    private suspend fun post(item: Encoded): JSONObject {
        val idToken = runCatching { idTokenProvider() }.getOrNull()
        val frames = JSONArray()
        val times = JSONArray()
        if (item.jpeg != null) {
            frames.put(Base64.encodeToString(item.jpeg, Base64.NO_WRAP))
            times.put(item.endMs)
        }
        val body = JSONObject()
            .put("session", item.videoId)
            .put("start_ms", item.startMs)
            .put("end_ms", item.endMs)
            .put("screen_text", item.screenText)
            .put("frame_t_ms", times)
            .put("frames_jpeg_b64", frames)
            .put("audio_pcm16_b64", pcm16Base64(item.audio))

        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 30_000
            readTimeout = 120_000
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("X-API-Key", apiKey)
            if (idToken != null) setRequestProperty("Authorization", "Bearer $idToken")
        }
        try {
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) error("server returned $code: ${text.take(200)}")
            return JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }

    private fun jpegBytes(src: Bitmap, maxSide: Int, quality: Int): ByteArray {
        val scale = maxSide.toFloat() / maxOf(src.width, src.height)
        val bmp = if (scale < 1f)
            Bitmap.createScaledBitmap(src, (src.width * scale).toInt(), (src.height * scale).toInt(), true)
        else src
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)
        if (bmp !== src) bmp.recycle()
        return out.toByteArray()
    }

    private fun pcm16Base64(audio: FloatArray): String {
        if (audio.isEmpty()) return ""
        val buf = ByteBuffer.allocate(audio.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (x in audio) buf.putShort((x.coerceIn(-1f, 1f) * 32767f).toInt().toShort())
        return Base64.encodeToString(buf.array(), Base64.NO_WRAP)
    }
}

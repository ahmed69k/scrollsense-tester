/*
 * ScreenCaptureService.kt - based on ScrollSense's capture service, but windows belong to a VIDEO:
 *
 *   StartVideo(id) -> every 5 s a window (frames + audio + on-device OCR) tagged with that video id
 *   Cut(id, atMs)  -> the swipe: the unfinished window is closed early with only what was captured
 *                     BEFORE the swipe started, then capture pauses (rating popup is showing)
 *   EndVideo(id)   -> tells the sink that no more windows will come for that video
 *
 * Commands go through one ordered queue, processed by the window loop, so a video's last window is
 * always handed to the sink before its EndVideo.
 */
package com.example.scrollsensetester

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.util.concurrent.ConcurrentLinkedQueue

/** One slice of a video: the content crop of the latest frame + the audio + the on-screen text. */
class Window(
    val videoId: String,
    val startMs: Long,
    val endMs: Long,
    val frames: List<Bitmap>,
    val audio: FloatArray,       // 16 kHz mono, -1..1
    val screenText: String,
    val appPackage: String?,
)

/** Receives windows in order, then the end-of-video marker. */
interface VideoWindowSink {
    suspend fun onWindow(w: Window)
    fun onVideoEnd(videoId: String)
}

class ScreenCaptureService : Service() {

    companion object {
        private const val TAG = "ScreenCat"
        const val WINDOW_MS = 5_000L           // = Config.window_sec
        const val FRAME_EVERY_MS = 1_000L      // = Config.frame_every_sec
        const val SAMPLE_RATE = 16_000
        private const val TICK_MS = 200L
        /** How often the foreground app is checked (only the 4 study apps are recorded). */
        private const val APP_CHECK_MS = 500L
        /** Don't close a regular window while the feed is moving: it may be a swipe in progress. */
        private const val SCROLL_QUIET_MS = 900L
        private const val CHANNEL_ID = "screen_analysis"

        const val ACTION_SHUTDOWN = "com.example.scrollsensetester.action.SHUTDOWN"

        @Volatile var sink: VideoWindowSink? = null

        /** True while we hold a live MediaProjection (kept between sessions: consent is asked once). */
        @Volatile var projectionAlive = false
            private set

        /** Main thread callback when screen sharing ends (stopped from the system UI / notification). */
        @Volatile var onShutdown: (() -> Unit)? = null

        /** Last time the feed scrolled (set by [VideoSwipeService]). */
        @Volatile var lastScrollMs = 0L

        private sealed interface Cmd
        private data class StartVideo(val id: String) : Cmd
        private data class Cut(val id: String, val atMs: Long) : Cmd
        private data class EndVideo(val id: String) : Cmd
        private data object Pause : Cmd

        // Static, so commands sent while the service is still starting are not lost.
        private val commands = Channel<Cmd>(Channel.UNLIMITED)

        fun startVideo(id: String) { commands.trySend(StartVideo(id)) }
        /** Closes [id]'s current window with what was captured before [atMs], then pauses capture. */
        fun cut(id: String, atMs: Long) { commands.trySend(Cut(id, atMs)) }
        fun endVideo(id: String) { commands.trySend(EndVideo(id)) }
        fun pause() { commands.trySend(Pause) }

        fun shutdown(context: Context) {
            runCatching {
                context.startService(Intent(context, ScreenCaptureService::class.java).setAction(ACTION_SHUTDOWN))
            }
        }
    }

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var audioRecord: AudioRecord? = null
    private val textRecognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }
    private val foregroundApp by lazy { ForegroundAppDetector(this) }

    private val bgThread = HandlerThread("capture").apply { start() }
    private val bgHandler by lazy { Handler(bgThread.looper) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** (capture time, bitmap) and (capture time, pcm) so a window can be cut at the swipe. */
    private val frames = ConcurrentLinkedQueue<Pair<Long, Bitmap>>()
    private val audioChunks = ConcurrentLinkedQueue<Pair<Long, ShortArray>>()
    @Volatile private var lastFrameMs = 0L
    @Volatile private var running = false
    @Volatile private var capturing = false
    private var currentVideo: String? = null   // window loop only

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_SHUTDOWN) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (projection != null) return START_NOT_STICKY   // already running

        val code = intent?.getIntExtra("code", 0) ?: return START_NOT_STICKY
        @Suppress("DEPRECATION")
        val data = intent.getParcelableExtra<Intent>("data") ?: return START_NOT_STICKY

        startForeground(1, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val proj = mpm.getMediaProjection(code, data)
        if (proj == null) {
            Log.w(TAG, "getMediaProjection returned null - consent token invalid or expired")
            stopSelf()
            return START_NOT_STICKY
        }
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                projectionAlive = false
                stopSelf()
            }
        }, bgHandler)
        projection = proj
        projectionAlive = true
        running = true
        startScreen()
        runCatching { startAudio() }.onFailure { Log.w(TAG, "Audio capture unavailable, visual-only", it) }
        startWindowLoop()
        return START_NOT_STICKY
    }

    private fun drainQueues() {
        generateSequence { frames.poll() }.forEach { (_, b) -> if (!b.isRecycled) b.recycle() }
        audioChunks.clear()
    }

    private fun startScreen() {
        ContentRegion.configure(this)
        val dm = resources.displayMetrics
        val w = dm.widthPixels
        val h = dm.heightPixels
        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        r.setOnImageAvailableListener({ rd ->
            val img = rd.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                if (!capturing) return@setOnImageAvailableListener
                val now = System.currentTimeMillis()
                if (now - lastFrameMs < FRAME_EVERY_MS) return@setOnImageAvailableListener
                lastFrameMs = now
                val p = img.planes[0]
                val padded = Bitmap.createBitmap(p.rowStride / p.pixelStride, h, Bitmap.Config.ARGB_8888)
                padded.copyPixelsFromBuffer(p.buffer)
                val cropped = Bitmap.createBitmap(padded, 0, 0, w, h)
                if (cropped !== padded) padded.recycle()
                frames.add(now to cropped)
            } finally {
                img.close()
            }
        }, bgHandler)
        reader = r
        display = projection!!.createVirtualDisplay(
            "scrollsense-tester", w, h, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, bgHandler
        )
    }

    @SuppressLint("MissingPermission")
    private fun startAudio() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "RECORD_AUDIO not granted - skipping audio capture")
            return
        }
        val capture = AudioPlaybackCaptureConfiguration.Builder(projection!!)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()
        val rec = AudioRecord.Builder()
            .setAudioFormat(format)
            .setAudioPlaybackCaptureConfig(capture)
            .setBufferSizeInBytes(SAMPLE_RATE * 2)
            .build()
        audioRecord = rec
        rec.startRecording()
        scope.launch(Dispatchers.IO) {
            val buf = ShortArray(SAMPLE_RATE / 10)   // 100 ms reads
            while (running) {
                val n = rec.read(buf, 0, buf.size)
                if (n > 0 && capturing) audioChunks.add(System.currentTimeMillis() to buf.copyOf(n))
            }
        }
    }

    // ---- window loop: commands first, then a regular window every WINDOW_MS ------------------------
    private fun startWindowLoop() {
        scope.launch {
            var windowStart = System.currentTimeMillis()
            var lastAppCheckMs = 0L
            while (isActive && running) {
                while (true) {
                    val cmd = commands.tryReceive().getOrNull() ?: break
                    when (cmd) {
                        is StartVideo -> {
                            drainQueues()
                            currentVideo = cmd.id
                            windowStart = System.currentTimeMillis()
                            capturing = true
                            updateNotification()
                        }
                        is Cut -> {
                            capturing = false
                            if (currentVideo == cmd.id) emitWindow(cmd.id, windowStart, cmd.atMs)
                            drainQueues()
                            currentVideo = null
                        }
                        is EndVideo -> sink?.onVideoEnd(cmd.id)
                        Pause -> {
                            capturing = false
                            drainQueues()
                            currentVideo = null
                            updateNotification()
                        }
                    }
                }
                val now = System.currentTimeMillis()
                val video = currentVideo
                // Only TikTok / Instagram / YouTube / Facebook are recorded: whatever was captured while
                // another app (or the home screen) was open is thrown away, and the window restarts.
                if (capturing && now - lastAppCheckMs >= APP_CHECK_MS) {
                    lastAppCheckMs = now
                    if (!foregroundApp.isContentApp(foregroundApp.current())) {
                        drainQueues()
                        windowStart = now
                    }
                }
                if (capturing && video != null && now - windowStart >= WINDOW_MS &&
                    now - lastScrollMs > SCROLL_QUIET_MS
                ) {
                    emitWindow(video, windowStart, now)
                    windowStart = now
                }
                delay(TICK_MS)
            }
        }
    }

    /** Builds one window from what was captured before [end] and hands it to the sink. */
    private suspend fun emitWindow(videoId: String, start: Long, end: Long) {
        val allFrames = generateSequence { frames.poll() }.toList()
        val (keepFrames, lateFrames) = allFrames.partition { it.first < end }
        lateFrames.forEach { (_, b) -> if (!b.isRecycled) b.recycle() }
        val pcm = generateSequence { audioChunks.poll() }.filter { it.first < end }.map { it.second }.toList()

        val bitmaps = keepFrames.map { it.second }
        val audio = FloatArray(pcm.sumOf { it.size })
        var i = 0
        for (chunk in pcm) for (s in chunk) audio[i++] = s / 32768f

        // Nothing usable (e.g. a video skipped within a second): no window.
        if (bitmaps.isEmpty() && audio.size < SAMPLE_RATE) {
            bitmaps.forEach { if (!it.isRecycled) it.recycle() }
            return
        }

        val fgApp = foregroundApp.current()
        if (!foregroundApp.isContentApp(fgApp)) {
            bitmaps.forEach { if (!it.isRecycled) it.recycle() }
            return
        }

        val latest = bitmaps.lastOrNull { !it.isRecycled }
        val content = latest?.let { src ->
            val r = ContentRegion.detect(bitmaps) ?: ContentRegion.barsCropped(src.width, src.height)
            Bitmap.createBitmap(src, r.left, r.top, r.width(), r.height())
        }
        bitmaps.forEach { if (it !== content && !it.isRecycled) it.recycle() }

        val screenText = if (content != null) {
            try {
                val result = textRecognizer.process(InputImage.fromBitmap(content, 0)).await()
                result.textBlocks.mapNotNull { block ->
                    block.lines.map { it.text }.filterNot { ContentRegion.isUiLabel(it) }
                        .joinToString("\n").takeIf { it.isNotBlank() }
                }.joinToString("\n")
            } catch (e: Exception) {
                Log.w(TAG, "On-device OCR failed", e)
                ""
            }
        } else ""

        val s = sink
        if (s == null) {
            content?.recycle()
        } else {
            s.onWindow(Window(videoId, start, end, listOfNotNull(content), audio, screenText, fgApp))
        }
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Screen analysis", NotificationManager.IMPORTANCE_LOW)
        )
        val openApp = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val turnOff = PendingIntent.getService(
            this, 1,
            Intent(this, ScreenCaptureService::class.java).setAction(ACTION_SHUTDOWN),
            PendingIntent.FLAG_IMMUTABLE
        )
        val active = TesterController.sessionActive.value
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(if (active) "ScrollSense Tester is recording" else "ScrollSense Tester is ready")
            .setContentText(if (active) "Session in progress" else "Not recording. Start a session from the app.")
            .setSmallIcon(R.drawable.ic_eye)
            .setContentIntent(openApp)
            .addAction(0, "Stop screen sharing", turnOff)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification() {
        getSystemService(NotificationManager::class.java).notify(1, buildNotification())
    }

    override fun onDestroy() {
        running = false
        capturing = false
        projectionAlive = false
        onShutdown?.let { cb -> android.os.Handler(mainLooper).post(cb) }
        scope.cancel()
        runCatching { textRecognizer.close() }
        runCatching { audioRecord?.stop() }
        audioRecord?.release()
        display?.release()
        reader?.close()
        projection?.stop()
        bgThread.quitSafely()
        drainQueues()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

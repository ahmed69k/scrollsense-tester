package com.example.scrollsensetester

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Runs a tester session:
 *
 *   start -> video 1 recording (windows go to the server with session = video id)
 *   swipe -> video 1's window is cut at the swipe, capture pauses, the rating popup opens
 *   answer -> video 1 ends (EndVideo), video 2 starts recording
 *   ...
 *   video 1's last window analysed -> video 1 (windows + classifier results + answer) is uploaded
 *
 * Everything except the ServerSink callbacks runs on the main thread.
 */
object TesterController {
    private const val TAG = "Tester"

    /** Shorter views get no popup (stored as not rated, "too_short"). */
    const val MIN_WATCH_MS = 1_500L

    /**
     * The rating popup appears for every PROMPT_EVERY-th watched video (not for each one, so sessions can be
     * longer without becoming tedious). The videos in between are still recorded and uploaded, without a
     * rating (skipReason "not_asked"). Too-short views don't count.
     */
    const val PROMPT_EVERY = 3

    /** One video being recorded / waiting for its last results. */
    class VideoDraft(
        val id: String,
        val sessionId: String,
        val order: Int,
        /** ms since the session started (no clock time is stored). */
        val offsetInSessionMs: Long,
        val startMs: Long,
    ) {
        var endMs = 0L
        var swipeApp: String? = null
        var swipeDirection: String? = null
        var detection: String? = null
        /** Times the participant said "I didn't change video" for this video. */
        var falseSwipes = 0
        var answer: UserAnswer? = null
        val windows: MutableList<AnalysedWindow> = java.util.Collections.synchronizedList(mutableListOf())
    }

    data class Stats(
        val rated: Int = 0,
        val skipped: Int = 0,
        val notAsked: Int = 0,
        val tooShort: Int = 0,
        val falseSwipes: Int = 0,
        val uploaded: Int = 0,
        val waiting: Int = 0,
        val lastSwipe: String = "",
    )

    private val _sessionActive = MutableStateFlow(false)
    val sessionActive: StateFlow<Boolean> = _sessionActive.asStateFlow()

    private val _stats = MutableStateFlow(Stats())
    val stats: StateFlow<Stats> = _stats.asStateFlow()

    /** Read by [VideoSwipeService] to ignore scrolling while the popup is open. */
    @Volatile var popupOpen = false
        private set

    private val main = Handler(Looper.getMainLooper())
    private lateinit var appContext: Context
    private var sink: ServerSink? = null
    private var overlay: RatingOverlay? = null

    private val drafts = ConcurrentHashMap<String, VideoDraft>()
    private var current: VideoDraft? = null
    private var awaitingAnswer: VideoDraft? = null
    private var sessionId = ""
    private var sessionStartMs = 0L
    private var order = 0
    /** Watched videos since the last popup. */
    private var videosSincePrompt = 0

    /** Call after screen capture was granted (the service may still be starting). */
    fun startSession(context: Context, serverUrl: String, apiKey: String) {
        if (_sessionActive.value) return
        appContext = context.applicationContext
        if (sink == null) {
            // One sink for the app's lifetime: videos of an earlier session may still be in its queue.
            sink = ServerSink(
                baseUrl = serverUrl,
                apiKey = apiKey,
                idTokenProvider = { AuthManager.idToken() },
                onWindowDone = { videoId, w -> drafts[videoId]?.windows?.add(w) },
                onVideoComplete = { videoId -> main.post { onVideoComplete(videoId) } },
            )
        }
        ScreenCaptureService.sink = sink
        overlay = RatingOverlay(appContext)
        sessionId = UUID.randomUUID().toString()
        sessionStartMs = System.currentTimeMillis()
        order = 0
        videosSincePrompt = 0
        _stats.value = Stats(uploaded = 0, waiting = drafts.size)
        _sessionActive.value = true
        startNewVideo()
        Log.d(TAG, "session $sessionId started")
    }

    fun stopSession() {
        if (!_sessionActive.value) return
        val now = System.currentTimeMillis()
        if (overlay?.isShowing == true) VideoSwipeService.resumeFeed()
        overlay?.dismiss()
        popupOpen = false
        awaitingAnswer?.let { endVideo(it, UserAnswer.notRated("session_ended")) }
        awaitingAnswer = null
        current?.let { d ->
            d.endMs = now
            ScreenCaptureService.cut(d.id, now)
            endVideo(d, UserAnswer.notRated("session_ended"))
        }
        current = null
        ScreenCaptureService.pause()
        _sessionActive.value = false
        Log.d(TAG, "session $sessionId stopped")
    }

    private fun startNewVideo() {
        val now = System.currentTimeMillis()
        val d = VideoDraft(UUID.randomUUID().toString(), sessionId, ++order, now - sessionStartMs, now)
        drafts[d.id] = d
        current = d
        ScreenCaptureService.startVideo(d.id)
        refreshWaiting()
    }

    /**
     * From [VideoSwipeService] (main thread): the feed moved to another video.
     * [inStudyApp] = one of the 4 study apps is still on screen (else no popup is shown now).
     */
    fun onSwipe(pkg: String, atMs: Long, direction: String, method: String, inStudyApp: Boolean) {
        if (!_sessionActive.value || popupOpen) return
        // Swipes outside TikTok / Instagram / YouTube / Facebook never count (the service filters them too).
        if (!ForegroundAppDetector.isRecordedApp(pkg)) return
        // The 5-day study is over: stop at the first swipe after the deadline (the app may be in the background).
        if (StudyPeriod.isOver(atMs)) {
            stopSession()
            return
        }
        val d = current ?: return
        d.endMs = atMs
        d.swipeApp = pkg
        d.swipeDirection = direction
        d.detection = method
        ScreenCaptureService.cut(d.id, atMs)
        current = null

        val watched = atMs - d.startMs
        val appName = ForegroundAppDetector.appName(appContext, pkg)
        _stats.update { it.copy(lastSwipe = "$appName · $direction · ${watched / 1000}s · by $method") }

        if (watched < MIN_WATCH_MS) {
            endVideo(d, UserAnswer.notRated("too_short"))
            startNewVideo()
            return
        }

        videosSincePrompt++
        Log.d(TAG, "video ${d.order} watched ${watched}ms: $videosSincePrompt/$PROMPT_EVERY since last popup")
        if (videosSincePrompt < PROMPT_EVERY) {
            // Recorded and uploaded like any other video, just without asking.
            endVideo(d, UserAnswer.notRated("not_asked"))
            startNewVideo()
            return
        }
        if (!inStudyApp) {
            // It's this video's turn, but the participant already left the app: no popup over another
            // app or the home screen. The popup comes at the next swipe in one of the 4 apps instead.
            Log.d(TAG, "popup due, but a study app is no longer on screen: postponed")
            videosSincePrompt = PROMPT_EVERY - 1
            endVideo(d, UserAnswer.notRated("not_asked"))
            startNewVideo()
            return
        }
        videosSincePrompt = 0

        popupOpen = true
        awaitingAnswer = d
        val o = overlay ?: RatingOverlay(appContext).also { overlay = it }
        // Pause the video first (a tap on it), then open the popup: the popup window would catch the tap.
        VideoSwipeService.pauseFeed(pkg) { paused ->
            // The session ended while the tap was running: undo the pause, no popup.
            if (!_sessionActive.value || awaitingAnswer !== d) {
                VideoSwipeService.resumeFeed()
                return@pauseFeed
            }
            o.show(
                watchedMs = watched,
                appName = appName,
                feedPaused = paused,
                onAnswer = { answer ->
                    Log.d(TAG, "popup answered (skipped=${answer.skipped})")
                    VideoSwipeService.resumeFeed()
                    popupOpen = false
                    awaitingAnswer = null
                    endVideo(d, answer)
                    if (_sessionActive.value) startNewVideo()
                },
                onNotNewVideo = {
                    // False alarm: keep recording the same video (same id, the server keeps its state).
                    // Counting starts again from 0, so the next popup comes after another PROMPT_EVERY swipes
                    // (not at the next swipe, which made the popup appear on every swipe).
                    Log.d(TAG, "popup: 'I didn't change video'")
                    VideoSwipeService.resumeFeed()
                    popupOpen = false
                    awaitingAnswer = null
                    d.endMs = 0
                    d.swipeDirection = null
                    d.detection = null
                    d.falseSwipes++
                    _stats.update { it.copy(falseSwipes = it.falseSwipes + 1) }
                    if (_sessionActive.value) {
                        current = d
                        ScreenCaptureService.startVideo(d.id)
                    } else {
                        endVideo(d, UserAnswer.notRated("session_ended"))
                    }
                },
            )
        }
    }

    private fun endVideo(d: VideoDraft, answer: UserAnswer) {
        d.answer = answer
        _stats.update {
            when {
                !answer.skipped -> it.copy(rated = it.rated + 1)
                answer.skipReason == "too_short" -> it.copy(tooShort = it.tooShort + 1)
                answer.skipReason == "skipped" -> it.copy(skipped = it.skipped + 1)
                answer.skipReason == "not_asked" -> it.copy(notAsked = it.notAsked + 1)
                else -> it
            }
        }
        // Queued behind the video's last window, so the sink reports completion after it.
        ScreenCaptureService.endVideo(d.id)
    }

    /** All windows of the video are analysed: upload video + windows + answer together. */
    private fun onVideoComplete(videoId: String) {
        val d = drafts.remove(videoId) ?: return
        refreshWaiting()
        val answer = d.answer ?: UserAnswer.notRated("session_ended")
        // A video that was never really watched and has no data isn't worth storing.
        if (d.windows.isEmpty() && answer.skipReason == "too_short") return
        CloudSync.uploadVideo(appContext, d, answer) { ok ->
            if (ok) main.post { _stats.update { it.copy(uploaded = it.uploaded + 1) } }
        }
    }

    /** If screen sharing is lost while a session runs, the session ends. */
    fun onCaptureStopped() {
        if (_sessionActive.value) stopSession()
        // The service is gone: nothing will complete the queued videos any more.
        drafts.keys.toList().forEach { id -> sink?.onVideoEnd(id) }
    }

    private fun refreshWaiting() {
        val n = drafts.size - (if (current != null) 1 else 0)
        _stats.update { it.copy(waiting = n.coerceAtLeast(0)) }
    }
}

package com.example.scrollsensetester

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * Silences the feed while the rating popup is open, and gives it back afterwards.
 *
 * The video itself is paused with a tap by [VideoSwipeService.pauseFeed]; this class is the fallback.
 * 1. Audio focus: taken transiently. Apps that follow Android's rules pause on that and resume when
 *    the focus is given back. (TikTok ignores it.)
 * 2. Mute (only if the tap pause failed): the media stream is muted. This doesn't rely on
 *    AudioManager.isMusicActive, which reports false while TikTok plays on some Samsung phones. Some
 *    phones silently ignore an app's mute request, so the result is checked:
 * 3. Volume 0: if the stream still isn't muted, the media volume is set to 0 and the previous volume is
 *    restored afterwards (only if nobody changed the volume in between). The volume to restore is also
 *    saved, so it comes back when the next session starts if the app was killed with the popup open.
 *
 * A volume the user muted / set to 0 themselves is never touched. Main thread only.
 */
class FeedAudioHold(context: Context) {

    private companion object {
        const val TAG = "FeedAudio"
        /** Time the feed app gets to pause before we fall back to muting. */
        const val PAUSE_GRACE_MS = 800L
        /** Time for the mute request to take effect before checking it. */
        const val MUTE_CHECK_MS = 250L
        const val KEY_RESTORE_VOLUME = "restoreVolume"
        const val STREAM = AudioManager.STREAM_MUSIC
    }

    private val am = context.getSystemService(AudioManager::class.java)
    private val prefs = context.applicationContext.getSharedPreferences("feed_audio", Context.MODE_PRIVATE)
    private val handler = Handler(Looper.getMainLooper())
    private var request: AudioFocusRequest? = null
    private var mutedByUs = false
    /** Volume before we set it to 0 (-1 = we didn't). */
    private var savedVolume = -1

    init {
        // The app was killed while the feed was turned down: give the volume back.
        val pending = prefs.getInt(KEY_RESTORE_VOLUME, -1)
        if (pending >= 0) {
            if (am.getStreamVolume(STREAM) == 0) am.setStreamVolume(STREAM, pending, 0)
            prefs.edit().remove(KEY_RESTORE_VOLUME).apply()
        }
    }

    private fun silent() = am.isStreamMute(STREAM) || am.getStreamVolume(STREAM) == 0

    private val muteIfStillPlaying = Runnable {
        if (request == null) return@Runnable
        if (silent()) {
            Log.d(TAG, "media volume already silent")
            return@Runnable
        }
        runCatching { am.adjustStreamVolume(STREAM, AudioManager.ADJUST_MUTE, 0) }
        handler.postDelayed(checkMuted, MUTE_CHECK_MS)
    }

    private val checkMuted = Runnable {
        if (request == null) return@Runnable
        if (am.isStreamMute(STREAM)) {
            mutedByUs = true
            Log.d(TAG, "feed kept playing: media muted")
            return@Runnable
        }
        // The mute request was ignored: turn the media volume down to 0 instead.
        val volume = am.getStreamVolume(STREAM)
        runCatching { am.setStreamVolume(STREAM, 0, 0) }
        if (am.getStreamVolume(STREAM) == 0) {
            savedVolume = volume
            prefs.edit().putInt(KEY_RESTORE_VOLUME, volume).apply()
            Log.d(TAG, "feed kept playing, mute ignored: media volume $volume -> 0")
        } else {
            Log.w(TAG, "feed kept playing: could not mute or lower the volume")
        }
    }

    /** [mute] = also mute the media stream (when the video couldn't be paused). */
    fun hold(mute: Boolean = true) {
        if (request != null) return
        val r = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_UNKNOWN)
                    .build()
            )
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener({ }, handler)
            .build()
        request = r
        val granted = runCatching { am.requestAudioFocus(r) }.getOrNull() == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        Log.d(TAG, "audio focus ${if (granted) "granted" else "denied"}, mute fallback: $mute")
        if (mute) handler.postDelayed(muteIfStillPlaying, if (granted) PAUSE_GRACE_MS else 0L)
    }

    fun release() {
        handler.removeCallbacks(muteIfStillPlaying)
        handler.removeCallbacks(checkMuted)
        if (mutedByUs) {
            runCatching { am.adjustStreamVolume(STREAM, AudioManager.ADJUST_UNMUTE, 0) }
            mutedByUs = false
        }
        if (savedVolume >= 0) {
            // Only if the user didn't change the volume meanwhile.
            if (am.getStreamVolume(STREAM) == 0) runCatching { am.setStreamVolume(STREAM, savedVolume, 0) }
            savedVolume = -1
            prefs.edit().remove(KEY_RESTORE_VOLUME).apply()
        }
        // Giving the focus back lets apps that paused resume playing.
        request?.let { runCatching { am.abandonAudioFocusRequest(it) } }
        request = null
    }
}

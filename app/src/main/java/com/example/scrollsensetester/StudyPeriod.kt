package com.example.scrollsensetester

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The 5-day study: starts with the first "Start" and ends [DURATION_MS] later. Saved per Prolific ID on the
 * device, so it survives app restarts and screen sharing stopping (e.g. when the phone locks; recording
 * then has to be resumed, but the countdown keeps going).
 */
object StudyPeriod {
    const val DURATION_MS = 5L * 24 * 60 * 60 * 1000

    private var prefs: SharedPreferences? = null
    private var uid: String? = null

    private val _startMs = MutableStateFlow(0L)
    /** 0 = no study started. */
    val startMs: StateFlow<Long> = _startMs.asStateFlow()

    /** Call when the participant (Prolific ID) changes. */
    fun load(context: Context, participantId: String?) {
        val p = prefs ?: context.applicationContext.getSharedPreferences("study", Context.MODE_PRIVATE).also { prefs = it }
        this.uid = participantId
        _startMs.value = participantId?.let { p.getLong(key(it), 0L) } ?: 0L
    }

    /** Starts the study now, unless one was already started. */
    fun begin(now: Long = System.currentTimeMillis()) {
        if (_startMs.value == 0L) save(now)
    }

    /** Dev reset: forget the study (a new one starts with the next "Start"). */
    fun reset() = save(0L)

    fun endMs(start: Long = _startMs.value) = start + DURATION_MS

    fun isRunning(now: Long = System.currentTimeMillis()) = _startMs.value > 0 && now < endMs()

    fun isOver(now: Long = System.currentTimeMillis()) = _startMs.value > 0 && now >= endMs()

    private fun save(value: Long) {
        _startMs.value = value
        val id = uid ?: return
        prefs?.edit()?.putLong(key(id), value)?.apply()
    }

    private fun key(uid: String) = "startMs_$uid"
}

package com.example.scrollsensetester

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import android.util.Log
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.database.DataSnapshot
import com.google.firebase.database.DatabaseError
import com.google.firebase.database.FirebaseDatabase
import com.google.firebase.database.ServerValue
import com.google.firebase.database.ValueEventListener
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject

/**
 * Firebase Realtime Database for the tester (same database as ScrollSense, separate nodes):
 *
 * ```
 * tester_users/{uid}/consent          { version, acceptedAt }       uid = the app's anonymous Firebase user
 * tester_users/{uid}/prolificId       which participant this install belongs to
 * tester/participants/{prolificId}/lastSeq                  number of the participant's last video
 * tester/participants/{prolificId}/videos/{key}             one watched video: the participant's
 *                                     answer, the classifier summary and every 5-second window
 * tester/participants/{prolificId}/videos/{key}/windows/{001}   screenshot, OCR, transcript, results
 * ```
 *
 * Videos are grouped by participant. Their key is "{9999999 - seq}_{videoId}" (seq = 1, 2, 3, … per
 * participant), so the database lists them newest first without storing any clock time (only offsets
 * within the session / video). Disk persistence is on, so videos recorded offline are uploaded when the
 * connection comes back, even after the app was closed.
 */
object CloudSync {
    private const val TAG = "CloudSync"

    /** Same EU instance as ScrollSense. */
    const val DATABASE_URL =
        "https://realtime-content-detection-default-rtdb.europe-west1.firebasedatabase.app/"

    private val db: FirebaseDatabase by lazy {
        FirebaseDatabase.getInstance(DATABASE_URL).apply { setPersistenceEnabled(true) }
    }

    fun uid(): String? = FirebaseAuth.getInstance().currentUser?.uid

    private var connectedListenerAttached = false
    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        if (connectedListenerAttached) return
        connectedListenerAttached = true
        prefs = context.applicationContext.getSharedPreferences("cloud_sync", Context.MODE_PRIVATE)
        db.getReference(".info/connected").addValueEventListener(object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                if (snapshot.getValue(Boolean::class.java) == true) {
                    recordPendingConsent()
                    if (!_consentLoaded.value) refreshConsent()
                }
            }
            override fun onCancelled(error: DatabaseError) = Unit
        })
    }

    // ---------------------------------------------------------------- participant

    private fun participantRef(prolificId: String) =
        db.getReference("tester").child("participants").child(prolificId)

    /**
     * Links this install's anonymous user to the Prolific ID (the rules only let it write under that ID)
     * and, on a fresh install, continues the participant's video numbering from the database.
     */
    fun linkParticipant(prolificId: String) {
        val uid = uid() ?: return
        db.getReference("tester_users").child(uid).child("prolificId").setValue(prolificId)
            .addOnFailureListener { Log.w(TAG, "Participant link failed: ${it.message}") }
        if (prefs?.contains(seqKey(prolificId)) == true) return
        participantRef(prolificId).child("lastSeq").get().addOnSuccessListener { snap ->
            val remote = snap.getValue(Long::class.java) ?: 0L
            val p = prefs ?: return@addOnSuccessListener
            if (remote > p.getLong(seqKey(prolificId), 0L)) p.edit().putLong(seqKey(prolificId), remote).apply()
        }
    }

    private fun seqKey(prolificId: String) = "seq_$prolificId"

    /** 1, 2, 3, … per participant, in upload order. */
    @Synchronized
    private fun nextSeq(prolificId: String): Long {
        val p = prefs ?: return 1L
        val seq = p.getLong(seqKey(prolificId), 0L) + 1
        p.edit().putLong(seqKey(prolificId), seq).apply()
        participantRef(prolificId).child("lastSeq").setValue(seq)
        return seq
    }

    /** Newest first in the database: a higher seq gives a smaller key. The video id keeps keys unique. */
    private fun videoKey(seq: Long, videoId: String) = "%07d_%s".format(java.util.Locale.US, 9_999_999 - seq, videoId)

    // ---------------------------------------------------------------- videos

    fun uploadVideo(
        context: Context,
        d: TesterController.VideoDraft,
        answer: UserAnswer,
        onDone: (Boolean) -> Unit,
    ) {
        val uid = uid() ?: return onDone(false)
        val prolificId = AuthManager.prolificId.value ?: return onDone(false)
        if (_consentVersion.value != PrivacyNotice.VERSION) {
            Log.w(TAG, "Video ${d.id} not uploaded: current notice not accepted")
            return onDone(false)
        }
        val windows = d.windows.toList().sortedBy { it.index }
        val app = d.swipeApp ?: windows.mapNotNull { it.appPackage }.groupingBy { it }.eachCount()
            .maxByOrNull { it.value }?.key

        val windowMap = windows.associate { w ->
            "%03d".format(w.index) to windowRecord(w, d.startMs)
        }
        val record = mutableMapOf<String, Any?>(
            "prolificId" to prolificId,
            "videoId" to d.id,
            "uid" to uid,     // the install's anonymous Firebase user; rules require the writer's own
            "sessionId" to d.sessionId,
            "order" to d.order,
            "offsetInSessionMs" to d.offsetInSessionMs,
            "durationMs" to ((if (d.endMs > 0) d.endMs else System.currentTimeMillis()) - d.startMs).coerceAtLeast(0),
            "app" to (app ?: ""),
            "appName" to ForegroundAppDetector.appName(context, app),
            "swipeDirection" to (d.swipeDirection ?: ""),
            "detection" to (d.detection ?: ""),
            "falseSwipes" to d.falseSwipes,
            "windowCount" to windows.size,
            "user" to mapOf(
                // null (= not stored) when the popup wasn't shown for this video
                // SAM, as shown on screen: valence 1 = very positive … 9 = very negative,
                // arousal 1 = very excited/activated … 9 = very calm/relaxed.
                "valence" to answer.valence,
                "arousal" to answer.arousal,
                "categories" to answer.categories.joinToString(","),
                "mainCategory" to (answer.categories.firstOrNull() ?: ""),
                "ageRestricted" to answer.ageRestricted,
                "skipped" to answer.skipped,
                "skipReason" to (answer.skipReason ?: ""),
                "note" to answer.note,
                "answerMs" to answer.answerMs,
            ),
            "classifier" to classifierSummary(windows),
            "windows" to windowMap,
        )
        participantRef(prolificId).child("videos").child(videoKey(nextSeq(prolificId), d.id)).setValue(record)
            .addOnSuccessListener { onDone(true) }
            .addOnFailureListener {
                Log.w(TAG, "Video upload failed: ${it.message}")
                onDone(false)
            }
    }

    private fun windowRecord(w: AnalysedWindow, videoStartMs: Long): Map<String, Any?> {
        val r = w.result
        val m = mutableMapOf<String, Any?>(
            "index" to w.index,
            "offsetStartMs" to (w.startMs - videoStartMs).coerceAtLeast(0),
            "offsetEndMs" to (w.endMs - videoStartMs).coerceAtLeast(0),
            "ocrText" to w.ocrText.take(20_000),
            "transcript" to (r?.optString("speech_text", "") ?: "").take(5_000),
            "speechLang" to (r?.optString("speech_lang", "") ?: "").take(16),
            "screenshotJpegBase64" to w.archiveJpeg?.let {
                "data:image/jpeg;base64," + Base64.encodeToString(it, Base64.NO_WRAP)
            },
            "error" to w.error?.take(300),
        )
        if (r != null) {
            listOf("label", "confidence", "fused", "fused_all", "visual", "ocr", "speech", "harm", "timing", "wall_sec")
                .forEach { k -> if (r.has(k)) m["result_$k"] = jsonValue(r.get(k)) }
        }
        return m
    }

    /** Per-video summary of the window results (same idea as batch_evaluate.py). */
    private fun classifierSummary(windows: List<AnalysedWindow>): Map<String, Any?> {
        val results = windows.mapNotNull { it.result }
        if (results.isEmpty()) return mapOf("analysedWindows" to 0)

        val mean = Labels.ALL.associate { (key, _) ->
            key to results.map { it.optJSONObject("fused_all")?.optDouble(key, 0.0) ?: 0.0 }.average()
        }
        val top3 = mean.entries.sortedByDescending { it.value }.take(3)
        val majority = results.map { it.optString("label") }.filter { it.isNotBlank() }
            .groupingBy { it }.eachCount().maxByOrNull { it.value }?.key ?: ""
        val harm = results.mapNotNull { it.optJSONObject("harm") }
        val maxHarm = harm.flatMap { h ->
            val s = h.optJSONObject("scores") ?: return@flatMap emptyList()
            s.keys().asSequence().map { it to s.optDouble(it, 0.0) }.toList()
        }.groupBy({ it.first }, { it.second }).mapValues { (_, v) -> round3(v.max()) }
        val flagged = harm.count { it.optBoolean("flag") }

        return mapOf(
            "analysedWindows" to results.size,
            "meanLabel" to top3.first().key,
            "top3" to top3.joinToString(",") { "${it.key}:${"%.3f".format(java.util.Locale.US, it.value)}" },
            "majorityLabel" to majority,
            "meanScores" to mean.mapValues { round3(it.value) },
            "ageRestricted" to (flagged > 0),
            "flaggedWindows" to flagged,
            "maxHarm" to maxHarm,
        )
    }

    private fun round3(v: Double) = Math.round(v * 1000) / 1000.0

    // ---------------------------------------------------------------- consent

    @Volatile var pendingConsentVersion: String? = null

    private val _consentVersion = MutableStateFlow<String?>(null)
    val consentVersion: StateFlow<String?> = _consentVersion.asStateFlow()

    private val _consentLoaded = MutableStateFlow(false)
    val consentLoaded: StateFlow<Boolean> = _consentLoaded.asStateFlow()

    private fun consentRef(uid: String) = db.getReference("tester_users").child(uid).child("consent")

    fun resetConsentState() {
        _consentVersion.value = null
        _consentLoaded.value = false
    }

    /** Reads this install's accepted notice version (after entering the ID / app start). */
    fun refreshConsent() {
        val uid = uid() ?: return
        consentRef(uid).child("version").get().addOnSuccessListener { snap ->
            if (uid() != uid) return@addOnSuccessListener
            snap.getValue(String::class.java)?.let { _consentVersion.value = it }
            _consentLoaded.value = true
        }
    }

    suspend fun acceptCurrentConsent() {
        val uid = uid() ?: error("Not signed in")
        withTimeout(15_000) {
            consentRef(uid).setValue(
                mapOf("version" to PrivacyNotice.VERSION, "acceptedAt" to ServerValue.TIMESTAMP)
            ).await()
        }
        _consentVersion.value = PrivacyNotice.VERSION
        _consentLoaded.value = true
    }

    fun recordPendingConsent() {
        val uid = uid() ?: return
        val version = pendingConsentVersion ?: return
        pendingConsentVersion = null
        _consentVersion.value = version
        _consentLoaded.value = true
        consentRef(uid).setValue(mapOf("version" to version, "acceptedAt" to ServerValue.TIMESTAMP))
            .addOnFailureListener { Log.w(TAG, "Consent record failed: ${it.message}") }
    }

    // ---------------------------------------------------------------- JSON -> RTDB

    private fun jsonValue(v: Any?): Any? = when (v) {
        is JSONObject -> v.keys().asSequence().associateWith { k -> jsonValue(v.get(k)) }
        is JSONArray -> (0 until v.length()).map { jsonValue(v.get(it)) }
        JSONObject.NULL -> null
        else -> v
    }
}

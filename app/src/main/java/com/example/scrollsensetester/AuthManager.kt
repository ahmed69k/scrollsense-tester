package com.example.scrollsensetester

import android.content.Context
import android.content.SharedPreferences
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthException
import com.google.firebase.auth.FirebaseUser
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.tasks.await

/**
 * Participants identify themselves only with their Prolific ID (no account, no password).
 *
 * Under the hood the app signs in to Firebase anonymously, invisibly: the database rules and the
 * classifier server need a Firebase user (auth.uid / ID token), and it keeps anyone without the app from
 * writing to the database. The Prolific ID is saved on the device and stored with every video.
 */
object AuthManager {

    private val auth: FirebaseAuth by lazy { FirebaseAuth.getInstance() }
    private var prefs: SharedPreferences? = null

    private val _user = MutableStateFlow<FirebaseUser?>(null)
    val user: StateFlow<FirebaseUser?> = _user.asStateFlow()

    private val _prolificId = MutableStateFlow<String?>(null)
    /** The participant's Prolific ID; null = not entered yet (show the ID screen). */
    val prolificId: StateFlow<String?> = _prolificId.asStateFlow()

    private var listenerAttached = false

    /** Prolific IDs are 24 letters/digits. */
    private val PROLIFIC_ID_REGEX = Regex("^[A-Za-z0-9]{24}$")

    fun init(context: Context) {
        if (listenerAttached) return
        listenerAttached = true
        val p = context.applicationContext.getSharedPreferences("participant", Context.MODE_PRIVATE)
        prefs = p
        _prolificId.value = p.getString(KEY_PROLIFIC_ID, null)
        _user.value = auth.currentUser
        auth.addAuthStateListener { _user.value = it.currentUser }
    }

    fun normalize(id: String): String = id.trim()

    fun validateProlificId(id: String): String? {
        val v = normalize(id)
        return when {
            v.isEmpty() -> "Please enter your Prolific ID."
            !PROLIFIC_ID_REGEX.matches(v) -> "A Prolific ID is 24 letters and numbers. Please check it."
            else -> null
        }
    }

    /** Signs in anonymously (if needed), saves the ID and records the accepted notice. */
    suspend fun enter(prolificId: String) {
        val id = normalize(prolificId)
        CloudSync.pendingConsentVersion = PrivacyNotice.VERSION
        try {
            // Old username accounts from earlier builds are replaced by an anonymous user.
            if (auth.currentUser?.isAnonymous != true) {
                auth.signOut()
                auth.signInAnonymously().await()
            }
        } catch (e: Exception) {
            CloudSync.pendingConsentVersion = null
            throw e
        }
        prefs?.edit()?.putString(KEY_PROLIFIC_ID, id)?.apply()
        _prolificId.value = id
        CloudSync.linkParticipant(id)
        CloudSync.recordPendingConsent()
    }

    /** Forgets the ID on this device (the anonymous Firebase user is dropped too). */
    fun logout() {
        prefs?.edit()?.remove(KEY_PROLIFIC_ID)?.apply()
        _prolificId.value = null
        auth.signOut()
    }

    suspend fun idToken(): String? = auth.currentUser?.getIdToken(false)?.await()?.token

    fun friendlyError(e: Throwable): String = when ((e as? FirebaseAuthException)?.errorCode) {
        "ERROR_OPERATION_NOT_ALLOWED", "ERROR_ADMIN_RESTRICTED_OPERATION" ->
            "Sign-in is not available right now. Please contact the researchers."
        "ERROR_TOO_MANY_REQUESTS" -> "Too many attempts. Please try again later."
        "ERROR_NETWORK_REQUEST_FAILED" -> "No connection. Please check your internet and try again."
        else -> e.message ?: "Something went wrong. Please try again."
    }

    private const val KEY_PROLIFIC_ID = "prolificId"
}

package com.example.scrollsensetester

import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthException
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.userProfileChangeRequest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.tasks.await

/**
 * Username + password login (no email), same scheme as ScrollSense: the username is mapped to a
 * synthetic `name@users.scrollsense.invalid` identifier. Both apps use the same Firebase project, so
 * a ScrollSense account also works here (and the other way round).
 */
object AuthManager {

    private val auth: FirebaseAuth by lazy { FirebaseAuth.getInstance() }

    private val _user = MutableStateFlow<FirebaseUser?>(null)
    val user: StateFlow<FirebaseUser?> = _user.asStateFlow()

    private val _username = MutableStateFlow<String?>(null)
    val username: StateFlow<String?> = _username.asStateFlow()

    private var listenerAttached = false

    fun init() {
        if (listenerAttached) return
        listenerAttached = true
        publish(auth.currentUser)
        auth.addAuthStateListener { publish(it.currentUser) }
    }

    private fun publish(u: FirebaseUser?) {
        _user.value = u
        _username.value = if (u == null) null else usernameOf(u) ?: _username.value
    }

    private const val USERNAME_DOMAIN = "users.scrollsense.invalid"
    private val USERNAME_REGEX = Regex("^[a-z0-9._]{3,20}$")

    fun normalizeUsername(username: String): String = username.trim().lowercase()

    fun validateUsername(username: String): String? {
        val u = normalizeUsername(username)
        return when {
            u.isEmpty() -> "Please enter a username."
            u.length < 3 -> "Username must be at least 3 characters."
            u.length > 20 -> "Username must be at most 20 characters."
            !USERNAME_REGEX.matches(u) -> "Use only letters, numbers, dots and underscores."
            else -> null
        }
    }

    private fun toSyntheticId(username: String) = "${normalizeUsername(username)}@$USERNAME_DOMAIN"

    private fun usernameOf(user: FirebaseUser): String? =
        user.displayName?.takeIf { it.isNotBlank() }
            ?: user.email?.takeIf { it.endsWith("@$USERNAME_DOMAIN") }?.substringBefore('@')

    suspend fun register(username: String, password: String): FirebaseUser {
        val name = normalizeUsername(username)
        CloudSync.pendingConsentVersion = PrivacyNotice.VERSION
        val user = try {
            auth.createUserWithEmailAndPassword(toSyntheticId(name), password).await().user
                ?: error("Registration failed")
        } catch (e: Exception) {
            CloudSync.pendingConsentVersion = null
            throw e
        }
        CloudSync.recordPendingConsent()
        _username.value = name
        user.updateProfile(userProfileChangeRequest { displayName = name }).await()
        return user
    }

    suspend fun login(username: String, password: String): FirebaseUser =
        auth.signInWithEmailAndPassword(toSyntheticId(username), password).await().user
            ?: error("Login failed")

    fun logout() = auth.signOut()

    suspend fun idToken(): String? = auth.currentUser?.getIdToken(false)?.await()?.token

    fun friendlyError(e: Throwable): String = when ((e as? FirebaseAuthException)?.errorCode) {
        "ERROR_INVALID_EMAIL" -> "That username is not valid."
        "ERROR_EMAIL_ALREADY_IN_USE" -> "That username is already taken."
        "ERROR_WEAK_PASSWORD" -> "Password is too weak (use at least 6 characters)."
        "ERROR_WRONG_PASSWORD", "ERROR_INVALID_CREDENTIAL", "ERROR_USER_NOT_FOUND" ->
            "Incorrect username or password."
        "ERROR_USER_DISABLED" -> "This account has been disabled."
        "ERROR_TOO_MANY_REQUESTS" -> "Too many attempts. Please try again later."
        else -> e.message ?: "Something went wrong. Please try again."
    }
}

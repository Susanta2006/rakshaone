package com.example.data.auth

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.util.Log
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.NoCredentialException
import com.example.R
import com.example.util.FirebaseSafeProvider
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential.Companion.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthException
import com.google.firebase.auth.FirebaseAuthInvalidCredentialsException
import com.google.firebase.auth.FirebaseAuthInvalidUserException
import com.google.firebase.auth.FirebaseAuthUserCollisionException
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.GoogleAuthProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

sealed class AuthState {
    object Idle : AuthState()
    object Loading : AuthState()
    data class Authenticated(val user: FirebaseUser) : AuthState()
    data class Error(val message: String) : AuthState()
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

class AuthManager(private val context: Context) {
    private val tag = "Auth"
    private val appContext = context.applicationContext
    private val credentialManager: CredentialManager by lazy { CredentialManager.create(appContext) }

    @Volatile
    private var authListenerAttached = false

    private val _currentUser = MutableStateFlow<FirebaseUser?>(null)
    val currentUser: StateFlow<FirebaseUser?> = _currentUser.asStateFlow()

    private val _authState = MutableStateFlow<AuthState>(AuthState.Idle)
    val authState: StateFlow<AuthState> = _authState.asStateFlow()

    private val authListener = FirebaseAuth.AuthStateListener { firebaseAuth ->
        val user = firebaseAuth.currentUser
        _currentUser.value = user
        _authState.value = if (user != null) {
            AuthState.Authenticated(user)
        } else if (_authState.value !is AuthState.Error) {
            AuthState.Idle
        } else {
            _authState.value
        }
    }

    private fun getAuthOrNull(): FirebaseAuth? = FirebaseSafeProvider.getAuthOrNull(appContext)

    fun isFirebaseConfigured(): Boolean {
        val ready = FirebaseSafeProvider.ensureFirebaseInitialized(appContext)
        if (ready) {
            ensureAuthListenerAttached()
        }
        return ready
    }

    @Synchronized
    private fun ensureAuthListenerAttached() {
        if (authListenerAttached) return
        val firebaseAuth = getAuthOrNull() ?: return
        try {
            val existingUser = firebaseAuth.currentUser
            _currentUser.value = existingUser
            if (existingUser != null) {
                _authState.value = AuthState.Authenticated(existingUser)
            }
            firebaseAuth.addAuthStateListener(authListener)
            authListenerAttached = true
        } catch (t: Throwable) {
            Log.w(tag, "Failed to attach FirebaseAuth listener: ${t.message}")
        }
    }

    init {
        if (FirebaseSafeProvider.ensureFirebaseInitialized(appContext)) {
            ensureAuthListenerAttached()
        }
    }

    private fun resolveWebClientId(targetContext: Context = context): String? {
        return try {
            val resId = R.string.default_web_client_id
            if (resId == 0) {
                Log.w(tag, "default_web_client_id resource ID is 0; Google Sign-In disabled.")
                return null
            }
            // Verify resource exists in target/app Resources before reading string value
            targetContext.resources.getResourceName(resId)
            targetContext.getString(R.string.default_web_client_id)
                .trim()
                .takeIf { it.isNotEmpty() && !it.startsWith("YOUR_", ignoreCase = true) }
        } catch (e: Resources.NotFoundException) {
            Log.w(tag, "default_web_client_id resource not found: ${e.message}")
            null
        } catch (t: Throwable) {
            Log.w(tag, "Unable to read default_web_client_id: ${t.message}")
            null
        }
    }

    /**
     * Silent auto-sign-in attempt on startup using GetGoogleIdOption (single credential option).
     */
    suspend fun attemptAutoSignIn(activityContext: Context): Boolean = withContext(Dispatchers.IO) {
        if (!isFirebaseConfigured()) return@withContext false
        val firebaseAuth = getAuthOrNull() ?: return@withContext false
        val existing = firebaseAuth.currentUser
        if (existing != null) {
            _currentUser.value = existing
            _authState.value = AuthState.Authenticated(existing)
            return@withContext true
        }
        val hostContext = activityContext.findActivity() ?: activityContext
        val clientId = resolveWebClientId(hostContext) ?: resolveWebClientId(appContext) ?: return@withContext false
        return@withContext try {
            val googleIdOption = GetGoogleIdOption.Builder()
                .setFilterByAuthorizedAccounts(true)
                .setServerClientId(clientId)
                .setAutoSelectEnabled(true)
                .build()
            val request = GetCredentialRequest.Builder()
                .addCredentialOption(googleIdOption)
                .build()
            val result = credentialManager.getCredential(hostContext, request)
            val cred = result.credential
            if (cred is CustomCredential && cred.type == TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
                val token = GoogleIdTokenCredential.createFrom(cred.data).idToken
                val authResult = firebaseAuth.signInWithCredential(GoogleAuthProvider.getCredential(token, null)).await()
                val signedInUser = authResult.user
                _currentUser.value = signedInUser
                if (signedInUser != null) {
                    _authState.value = AuthState.Authenticated(signedInUser)
                    true
                } else {
                    false
                }
            } else {
                false
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Interactive Google Sign-In / Registration using GetSignInWithGoogleOption (single credential option).
     */
    suspend fun signInWithGoogle(activityContext: Context): Result<FirebaseUser> = withContext(Dispatchers.IO) {
        if (!isFirebaseConfigured()) {
            val msg = "Firebase Authentication is not configured; Guest Offline Vault remains active."
            _authState.value = AuthState.Error(msg)
            return@withContext Result.failure(IllegalStateException(msg))
        }
        val firebaseAuth = getAuthOrNull()
        if (firebaseAuth == null) {
            val msg = "Firebase Authentication client unavailable on this device."
            _authState.value = AuthState.Error(msg)
            return@withContext Result.failure(IllegalStateException(msg))
        }
        val hostContext = activityContext.findActivity() ?: activityContext
        val clientId = resolveWebClientId(hostContext) ?: resolveWebClientId(appContext)
        if (clientId == null) {
            val msg = "Google Sign-In configuration missing: default_web_client_id not found."
            _authState.value = AuthState.Error(msg)
            return@withContext Result.failure(IllegalStateException(msg))
        }
        _authState.value = AuthState.Loading
        try {
            val signInOption = GetSignInWithGoogleOption.Builder(serverClientId = clientId).build()
            val request = GetCredentialRequest.Builder()
                .addCredentialOption(signInOption)
                .build()

            val response = credentialManager.getCredential(
                context = hostContext,
                request = request
            )

            val cred = response.credential
            if (cred is CustomCredential && cred.type == TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
                val idToken = GoogleIdTokenCredential.createFrom(cred.data).idToken
                val authCredential = GoogleAuthProvider.getCredential(idToken, null)
                val authResult = firebaseAuth.signInWithCredential(authCredential).await()
                val user = authResult.user ?: throw IllegalStateException("Google sign-in returned null user")
                _currentUser.value = user
                _authState.value = AuthState.Authenticated(user)
                Result.success(user)
            } else {
                val msg = "Unexpected credential type returned by Google Sign-In."
                _authState.value = AuthState.Error(msg)
                Result.failure(IllegalStateException(msg))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: GetCredentialCancellationException) {
            Log.w(tag, "Google Sign-In cancelled or dismissed: ${e.message}", e)
            _authState.value = AuthState.Idle
            Result.failure(e)
        } catch (e: NoCredentialException) {
            Log.w(tag, "No Google credential available on device: ${e.message}", e)
            val msg = "No Google account found on this device. Add a Google account in Android Settings or update Google Play Services."
            _authState.value = AuthState.Error(msg)
            Result.failure(e)
        } catch (e: GetCredentialException) {
            Log.e(tag, "Credential Manager sign-in failed", e)
            val raw = e.localizedMessage.orEmpty()
            val msg = when {
                raw.contains("16") || raw.contains("DEVELOPER_ERROR", ignoreCase = true) ->
                    "Google Sign-In configuration mismatch (SHA-1 / Play Services). Verify Play Services & retry."
                raw.isNotBlank() -> raw
                else -> "Google Sign-In could not complete."
            }
            _authState.value = AuthState.Error(msg)
            Result.failure(e)
        } catch (e: Exception) {
            Log.e(tag, "Firebase Google sign-in failed", e)
            val msg = e.localizedMessage ?: "Google Sign-In failed."
            _authState.value = AuthState.Error(msg)
            Result.failure(e)
        }
    }

    /**
     * Sign in with Email ID and Password via Firebase Authentication.
     */
    suspend fun signInWithEmail(email: String, password: String): Result<FirebaseUser> = withContext(Dispatchers.IO) {
        if (!isFirebaseConfigured()) {
            val msg = "Firebase Authentication is not configured; Guest Offline Vault remains active."
            _authState.value = AuthState.Error(msg)
            return@withContext Result.failure(IllegalStateException(msg))
        }
        val firebaseAuth = getAuthOrNull()
        if (firebaseAuth == null) {
            val msg = "Firebase Authentication client unavailable on this device."
            _authState.value = AuthState.Error(msg)
            return@withContext Result.failure(IllegalStateException(msg))
        }
        val cleanEmail = email.trim()
        if (cleanEmail.isEmpty() || !cleanEmail.contains("@")) {
            val msg = "Please enter a valid email address."
            _authState.value = AuthState.Error(msg)
            return@withContext Result.failure(IllegalArgumentException(msg))
        }
        if (password.length < 6) {
            val msg = "Password must be at least 6 characters."
            _authState.value = AuthState.Error(msg)
            return@withContext Result.failure(IllegalArgumentException(msg))
        }

        _authState.value = AuthState.Loading
        try {
            val authResult = firebaseAuth.signInWithEmailAndPassword(cleanEmail, password).await()
            val user = authResult.user ?: throw IllegalStateException("Email sign-in returned null user")
            _currentUser.value = user
            _authState.value = AuthState.Authenticated(user)
            Result.success(user)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(tag, "Email sign-in failed", e)
            val errorCode = (e as? FirebaseAuthException)?.errorCode.orEmpty()
            val raw = e.localizedMessage.orEmpty()
            val msg = when {
                e is FirebaseAuthInvalidUserException ||
                errorCode == "ERROR_USER_NOT_FOUND" ||
                raw.contains("user-not-found", ignoreCase = true) ||
                raw.contains("no user record", ignoreCase = true) ->
                    "No account found with this email. Please switch to Register."
                e is FirebaseAuthInvalidCredentialsException ||
                errorCode == "ERROR_WRONG_PASSWORD" ||
                errorCode == "ERROR_INVALID_CREDENTIAL" ||
                errorCode == "ERROR_INVALID_EMAIL" ||
                raw.contains("wrong-password", ignoreCase = true) ||
                raw.contains("password is invalid", ignoreCase = true) ->
                    "Incorrect email or password. Please verify and try again, or reset password."
                errorCode == "ERROR_OPERATION_NOT_ALLOWED" ||
                raw.contains("OPERATION_NOT_ALLOWED", ignoreCase = true) ||
                raw.contains("operation-not-allowed", ignoreCase = true) ||
                raw.contains("sign-in provider is disabled", ignoreCase = true) ->
                    "Email/Password sign-in provider is not enabled in Firebase Console (Authentication > Sign-in method). Use Google Sign-In or enable Email/Password."
                raw.isNotBlank() -> raw
                else -> "Email sign-in failed. Please verify credentials and network connection."
            }
            _authState.value = AuthState.Error(msg)
            Result.failure(e)
        }
    }

    /**
     * Register a new user account with Email ID and Password via Firebase Authentication.
     */
    suspend fun registerWithEmail(
        email: String,
        password: String,
        displayName: String = ""
    ): Result<FirebaseUser> = withContext(Dispatchers.IO) {
        if (!isFirebaseConfigured()) {
            val msg = "Firebase Authentication is not configured; Guest Offline Vault remains active."
            _authState.value = AuthState.Error(msg)
            return@withContext Result.failure(IllegalStateException(msg))
        }
        val firebaseAuth = getAuthOrNull()
        if (firebaseAuth == null) {
            val msg = "Firebase Authentication client unavailable on this device."
            _authState.value = AuthState.Error(msg)
            return@withContext Result.failure(IllegalStateException(msg))
        }
        val cleanEmail = email.trim()
        if (cleanEmail.isEmpty() || !cleanEmail.contains("@")) {
            val msg = "Please enter a valid email address."
            _authState.value = AuthState.Error(msg)
            return@withContext Result.failure(IllegalArgumentException(msg))
        }
        if (password.length < 6) {
            val msg = "Password must be at least 6 characters."
            _authState.value = AuthState.Error(msg)
            return@withContext Result.failure(IllegalArgumentException(msg))
        }

        _authState.value = AuthState.Loading
        try {
            val authResult = firebaseAuth.createUserWithEmailAndPassword(cleanEmail, password).await()
            val user = authResult.user ?: throw IllegalStateException("Registration returned null user")
            val cleanName = displayName.trim()
            if (cleanName.isNotEmpty()) {
                try {
                    val profileUpdates = com.google.firebase.auth.UserProfileChangeRequest.Builder()
                        .setDisplayName(cleanName)
                        .build()
                    user.updateProfile(profileUpdates).await()
                } catch (pe: Exception) {
                    Log.w(tag, "Failed to set display name on new user: ${pe.message}")
                }
            }
            _currentUser.value = user
            _authState.value = AuthState.Authenticated(user)
            Result.success(user)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(tag, "Email registration failed", e)
            val errorCode = (e as? FirebaseAuthException)?.errorCode.orEmpty()
            val raw = e.localizedMessage.orEmpty()
            val msg = when {
                e is FirebaseAuthUserCollisionException ||
                errorCode == "ERROR_EMAIL_ALREADY_IN_USE" ||
                raw.contains("email-already-in-use", ignoreCase = true) ||
                raw.contains("email address is already in use", ignoreCase = true) ->
                    "This email is already registered. Please switch to Sign In."
                errorCode == "ERROR_WEAK_PASSWORD" ->
                    "Password is too weak. Please use at least 6 characters."
                errorCode == "ERROR_INVALID_EMAIL" ->
                    "Please enter a valid email address."
                errorCode == "ERROR_OPERATION_NOT_ALLOWED" ||
                raw.contains("OPERATION_NOT_ALLOWED", ignoreCase = true) ||
                raw.contains("operation-not-allowed", ignoreCase = true) ||
                raw.contains("sign-in provider is disabled", ignoreCase = true) ->
                    "Email/Password sign-in provider is not enabled in Firebase Console (Authentication > Sign-in method). Use Google Sign-In or enable Email/Password."
                raw.isNotBlank() -> raw
                else -> "Registration failed. Please check your network connection and try again."
            }
            _authState.value = AuthState.Error(msg)
            Result.failure(e)
        }
    }

    /**
     * Sends a password reset email via Firebase Authentication.
     */
    suspend fun sendPasswordReset(email: String): Result<Unit> = withContext(Dispatchers.IO) {
        val cleanEmail = email.trim()
        if (cleanEmail.isEmpty() || !cleanEmail.contains("@")) {
            return@withContext Result.failure(IllegalArgumentException("Please enter a valid email address."))
        }
        val firebaseAuth = getAuthOrNull()
            ?: return@withContext Result.failure(IllegalStateException("Firebase unavailable on this device."))
        try {
            firebaseAuth.sendPasswordResetEmail(cleanEmail).await()
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(tag, "Password reset failed for $cleanEmail: ${e.message}")
            Result.failure(e)
        }
    }

    fun clearAuthError() {
        if (_authState.value is AuthState.Error) {
            _authState.value = if (_currentUser.value != null) {
                AuthState.Authenticated(_currentUser.value!!)
            } else {
                AuthState.Idle
            }
        }
    }

    suspend fun signOut() {
        withContext(NonCancellable + Dispatchers.IO) {
            try {
                credentialManager.clearCredentialState(ClearCredentialStateRequest())
            } catch (e: Exception) {
                Log.w(tag, "Failed to clear credential state: ${e.message}")
            }
            try {
                if (isFirebaseConfigured()) {
                    getAuthOrNull()?.signOut()
                }
            } catch (e: Exception) {
                Log.w(tag, "Firebase signOut error: ${e.message}")
            }
            _currentUser.value = null
            _authState.value = AuthState.Idle
        }
    }
}

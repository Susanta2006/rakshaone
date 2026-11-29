package com.example.util

import android.content.Context
import android.util.Log
import com.example.R
import com.google.firebase.Firebase
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.database.DatabaseReference
import com.google.firebase.database.database
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.firestore

/**
 * Fault-tolerant Firebase initialization & accessor helper.
 * Ensures missing Google Services config, delayed FirebaseInitProvider, or Play Services hiccups
 * never throw uncaught IllegalStateException / RuntimeException / Error during cold startup
 * or initial Jetpack Compose composition.
 */
object FirebaseSafeProvider {
    private const val TAG = "FirebaseSafeProvider"

    @Volatile
    private var initializationAttempted = false

    @Volatile
    var lastInitError: String? = null
        private set

    fun ensureFirebaseInitialized(context: Context): Boolean {
        val appContext = context.applicationContext
        return try {
            val existing = FirebaseApp.getApps(appContext)
            if (existing.isNotEmpty()) {
                lastInitError = null
                true
            } else {
                initializationAttempted = true
                val initialized = FirebaseApp.initializeApp(appContext)
                val ready = initialized != null || FirebaseApp.getApps(appContext).isNotEmpty()
                if (!ready) {
                    lastInitError = "Google Services options unavailable; running in offline-first vault mode."
                    Log.w(TAG, lastInitError!!)
                } else {
                    lastInitError = null
                }
                ready
            }
        } catch (t: Throwable) {
            lastInitError = t.localizedMessage ?: t.javaClass.simpleName
            Log.w(TAG, "Firebase initialization fallback: $lastInitError", t)
            false
        }
    }

    fun getFirestoreOrNull(context: Context): FirebaseFirestore? {
        val appContext = context.applicationContext
        if (!ensureFirebaseInitialized(appContext)) return null
        return try {
            val dbId = runCatching {
                appContext.getString(R.string.firestore_database_id).trim()
            }.getOrDefault("")
            if (dbId.isNotEmpty()) {
                FirebaseFirestore.getInstance(dbId)
            } else {
                Firebase.firestore
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Firestore instance unavailable: ${t.message}")
            try {
                Firebase.firestore
            } catch (_: Throwable) {
                null
            }
        }
    }

    fun getAuthOrNull(context: Context? = null): FirebaseAuth? {
        if (context != null && !ensureFirebaseInitialized(context)) return null
        return try {
            if (context == null && FirebaseApp.getApps(FirebaseApp.getInstance().applicationContext).isEmpty()) {
                return null
            }
            Firebase.auth
        } catch (t: Throwable) {
            Log.w(TAG, "FirebaseAuth unavailable: ${t.message}")
            null
        }
    }

    fun getDatabaseRefOrNull(context: Context, url: String? = null): DatabaseReference? {
        if (!ensureFirebaseInitialized(context)) return null
        return try {
            if (!url.isNullOrBlank()) {
                Firebase.database(url).reference
            } else {
                Firebase.database.reference
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Realtime Database unavailable: ${t.message}")
            null
        }
    }
}

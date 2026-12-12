package com.example.firebase

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import com.example.BuildConfig
import com.google.firebase.FirebaseApp
import com.google.firebase.appcheck.FirebaseAppCheck
import com.google.firebase.appcheck.debug.DebugAppCheckProviderFactory
import com.google.firebase.appcheck.recaptcha.RecaptchaAppCheckProviderFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val TAG = "AppCheckInit"
private const val DEBUG_TOKEN_EXTRA = "FIREBASE_APPCHECK_DEBUG_TOKEN"
private const val DEBUG_STORE_PREFIX = "com.google.firebase.appcheck.debug.store."
private const val DEBUG_SECRET_KEY = "com.google.firebase.appcheck.debug.DEBUG_SECRET"
private const val RECAPTCHA_SITE_KEY_RES = "recaptcha_site_key"

private val appCheckInstalled = AtomicBoolean(false)

sealed interface AppCheckProbeResult {
    data class Ready(val elapsedMs: Long) : AppCheckProbeResult
    data class Failed(val message: String, val elapsedMs: Long) : AppCheckProbeResult
    data class TimedOut(val elapsedMs: Long) : AppCheckProbeResult
}

fun configureAppCheck(context: Context, intent: Intent?) {
    try {
        if (FirebaseApp.getApps(context).isEmpty()) {
            FirebaseApp.initializeApp(context)
        }

        val debugToken = if (BuildConfig.DEBUG) intent?.getStringExtra(DEBUG_TOKEN_EXTRA) else null
        val alreadyInstalled = appCheckInstalled.get()
        if (alreadyInstalled && debugToken.isNullOrEmpty()) {
            prewarmAppCheckToken()
            return
        }

        if (BuildConfig.DEBUG) {
            if (!debugToken.isNullOrEmpty()) {
                val persistenceKey = FirebaseApp.getInstance().persistenceKey
                val prefs = context.getSharedPreferences(
                    "$DEBUG_STORE_PREFIX$persistenceKey",
                    Context.MODE_PRIVATE
                )
                // Synchronous commit() is required before DebugAppCheckProviderFactory reads the secret.
                prefs.edit()
                    .putString(DEBUG_SECRET_KEY, debugToken)
                    .commit()
                Log.d(TAG, "App Check debug secret configured successfully.")
            } else {
                Log.w(TAG, "No debug token found in Intent extra.")
            }

            FirebaseAppCheck.getInstance().installAppCheckProviderFactory(
                DebugAppCheckProviderFactory.getInstance()
            )
            appCheckInstalled.set(true)
            Log.d(TAG, "DebugAppCheckProviderFactory installed.")
            prewarmAppCheckToken()
        } else {
            val resId = context.resources.getIdentifier(
                RECAPTCHA_SITE_KEY_RES,
                "string",
                context.packageName
            )
            if (resId != 0) {
                val siteKey = context.getString(resId)
                if (siteKey.isNotBlank()) {
                    FirebaseAppCheck.getInstance().installAppCheckProviderFactory(
                        RecaptchaAppCheckProviderFactory.getInstance(siteKey)
                    )
                    appCheckInstalled.set(true)
                    Log.d(TAG, "RecaptchaAppCheckProviderFactory installed.")
                    prewarmAppCheckToken()
                } else {
                    Log.e(TAG, "recaptcha_site_key resource string is blank.")
                }
            } else {
                Log.e(TAG, "recaptcha_site_key string resource not found in package.")
            }
        }
    } catch (e: Exception) {
        Log.e(TAG, "Failed to initialize Firebase App Check", e)
    }
}

/**
 * Ensures App Check is configured when a hands-free glasses trigger starts in the background
 * before MainActivity.onCreate() has executed in this process.
 */
fun ensureAppCheckConfigured(context: Context) {
    if (!appCheckInstalled.get()) {
        configureAppCheck(context.applicationContext, intent = null)
    }
}

private fun prewarmAppCheckToken() {
    runCatching {
        FirebaseAppCheck.getInstance()
            .getAppCheckToken(false)
            .addOnSuccessListener {
                Log.d(TAG, "App Check token pre-warmed.")
            }
            .addOnFailureListener { error ->
                Log.w(TAG, "App Check token pre-warm failed: ${error.localizedMessage}")
            }
    }
}

/**
 * Awaits a cached or fresh App Check token ahead of Gemini inference so cold reCAPTCHA
 * initialization does not consume the primary model's inference timeout window.
 */
suspend fun awaitAppCheckReadiness(timeoutMs: Long = 12_000L): AppCheckProbeResult {
    val startMs = SystemClock.elapsedRealtime()
    return try {
        withTimeout(timeoutMs) {
            suspendCancellableCoroutine<Unit> { cont ->
                val task = FirebaseAppCheck.getInstance().getAppCheckToken(false)
                task.addOnSuccessListener {
                    if (cont.isActive) cont.resume(Unit)
                }.addOnFailureListener { error ->
                    if (cont.isActive) cont.resumeWithException(error)
                }.addOnCanceledListener {
                    if (cont.isActive) {
                        cont.resumeWithException(IllegalStateException("App Check token task canceled."))
                    }
                }
            }
        }
        AppCheckProbeResult.Ready(elapsedMs = SystemClock.elapsedRealtime() - startMs)
    } catch (_: TimeoutCancellationException) {
        AppCheckProbeResult.TimedOut(elapsedMs = SystemClock.elapsedRealtime() - startMs)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        AppCheckProbeResult.Failed(
            message = e.localizedMessage ?: e.javaClass.simpleName,
            elapsedMs = SystemClock.elapsedRealtime() - startMs
        )
    }
}

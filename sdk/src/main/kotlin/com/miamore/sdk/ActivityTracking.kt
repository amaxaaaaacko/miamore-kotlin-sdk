package com.miamore.sdk

import android.content.Context
import android.util.Log
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

// Named ActivityTracking.kt (not Activity.kt) to avoid colliding with android.app.Activity, which
// Purchases.kt imports directly.

/**
 * `POST /v1/sdk/appOpen`. Mirrors `Activity.swift`.
 *
 * Note: the SDK also auto-tracks this (once per ~30 minutes) after [MiaMoreSDK.configure] --
 * see [MiaMoreAppOpenAutoTracker].
 */
suspend fun MiaMoreSDK.trackAppOpen() {
    val cfg = configuration ?: throw MiaMoreSDK.SDKError.NotConfigured

    val now = Instant.now()
    val tzOffsetMin = ZoneId.systemDefault().rules.getOffset(now).totalSeconds / 60

    val body = buildJsonObject {
        put("bundleId", cfg.bundleId)
        put("customerUserId", cfg.customerUserId)
        put("openedAt", DateTimeFormatter.ISO_INSTANT.format(now))
        put("tzOffsetMin", tzOffsetMin)
    }

    val result = MiaMoreHttp.post(cfg, "/v1/sdk/appOpen", body.toString())
    MiaMoreHttp.throwIfError(result)
}

/**
 * Auto-tracks app opens, throttled to one event per ~30 minutes, persisted across process
 * restarts via [android.content.SharedPreferences]. Mirrors `MiaMoreAppOpenAutoTracker` in the
 * Swift SDK.
 *
 * The Swift SDK listens to `UIApplication.didBecomeActiveNotification`, which fires per-Activity in
 * Android terms. The Android equivalent of "the app came to the foreground" (not "an Activity came
 * to the foreground") is `ProcessLifecycleOwner`'s [DefaultLifecycleObserver.onStart], which fires
 * once per app-wide background -> foreground transition regardless of how many Activities the app
 * has.
 */
internal object MiaMoreAppOpenAutoTracker : DefaultLifecycleObserver {
    private const val PREFS_NAME = "com.miamore.sdk.prefs"
    private const val MIN_INTERVAL_MS = 30L * 60L * 1000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var started = false

    fun startIfNeeded() {
        if (started) return
        started = true

        // ProcessLifecycleOwner must be touched from the main thread; MiaMoreSDK.configure() is
        // expected to run on the app's main thread (see MiaMoreSDK.kt), same expectation as the
        // Swift SDK's @MainActor configure().
        ProcessLifecycleOwner.get().lifecycle.addObserver(this)

        // Fire once on start, mirroring the Swift tracker's behavior at configure()-time.
        sendIfNeededAsync()
    }

    override fun onStart(owner: LifecycleOwner) {
        sendIfNeededAsync()
    }

    private fun sendIfNeededAsync() {
        val cfg = MiaMoreSDK.configuration ?: return
        scope.launch { sendIfNeeded(cfg) }
    }

    private fun prefsKey(bundleId: String) = "lastAppOpenSentAtMillis.$bundleId"

    private suspend fun sendIfNeeded(cfg: MiaMoreSDK.Configuration) {
        val prefs = cfg.context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val key = prefsKey(cfg.bundleId)
        val now = System.currentTimeMillis()

        val last = prefs.getLong(key, -1L)
        if (last >= 0 && now - last < MIN_INTERVAL_MS) return

        // Mark before the network call to avoid duplicate bursts, mirroring the Swift tracker.
        prefs.edit().putLong(key, now).apply()

        try {
            MiaMoreSDK.trackAppOpen()
        } catch (e: Exception) {
            // If it fails, allow retry on the next foreground transition by rolling back the
            // timestamp. Conservative: we prefer not losing the event over avoiding a retry.
            prefs.edit().remove(key).apply()

            if (cfg.logLevel == LogLevel.DEBUG) {
                Log.d("MiaMore", "appOpen tracking failed", e)
            }
        }
    }
}

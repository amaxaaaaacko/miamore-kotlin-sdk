package com.miamore.sdk

import android.content.Intent
import android.os.Build
import android.util.Log
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Locale

/**
 * Push notifications for MiaMore campaigns. Mirrors `Push.swift`.
 *
 * The app owns Firebase Cloud Messaging (the `FirebaseMessagingService`, the notification
 * permission); the SDK only tells the backend where to send pushes and which ones were opened.
 */

/** Key of the MiaMore message id in a push's data payload. */
const val MIAMORE_PUSH_MESSAGE_ID_KEY = "tomasso_message_id"

/**
 * `POST /v1/sdk/pushToken`: register this device's FCM token so MiaMore campaigns can send it pushes.
 *
 * Call it on every launch with `FirebaseMessaging.getInstance().token`, and from
 * `FirebaseMessagingService.onNewToken`: tokens change, and the backend keeps the latest one.
 *
 * @param enabled Pass `false` when the user turned notifications off
 *   (`NotificationManagerCompat.from(context).areNotificationsEnabled()`); the device then gets none.
 */
suspend fun MiaMoreSDK.setPushToken(token: String, enabled: Boolean = true) {
    val cfg = configuration ?: throw MiaMoreSDK.SDKError.NotConfigured

    val body = pushTokenBody(
        bundleId = cfg.bundleId,
        customerUserId = cfg.customerUserId,
        token = token,
        enabled = enabled,
        appVersion = appVersionName(cfg),
        locale = Locale.getDefault().toLanguageTag(),
    )
    try {
        MiaMoreHttp.throwIfError(MiaMoreHttp.post(cfg, "/v1/sdk/pushToken", body.toString()))
    } catch (e: Exception) {
        Log.w("MiaMore", "Push token not saved", e)
        throw e
    }
}

/**
 * `POST /v1/sdk/pushOpened`: report that the user opened a MiaMore push, for the campaign's
 * "opened" stats.
 *
 * A tap on a push shown by the system (app in the background) opens your launcher activity with
 * the push data as intent extras: call this from that activity's `onCreate` / `onNewIntent`.
 * Pushes from other senders are ignored.
 *
 * @return `true` when the push was a MiaMore one and the open was recorded.
 */
suspend fun MiaMoreSDK.trackPushOpened(intent: Intent?): Boolean {
    val messageId = intent?.extras?.getString(MIAMORE_PUSH_MESSAGE_ID_KEY)
    if (messageId.isNullOrEmpty()) return false
    trackPushOpened(messageId)
    return true
}

/**
 * Same as [trackPushOpened] for a push's data map, e.g. `RemoteMessage.data` when the app shows
 * the notification itself and the user taps it.
 */
suspend fun MiaMoreSDK.trackPushOpened(data: Map<String, String?>): Boolean {
    val messageId = pushMessageId(data) ?: return false
    trackPushOpened(messageId)
    return true
}

/** Report an opened MiaMore push by its `tomasso_message_id`. */
suspend fun MiaMoreSDK.trackPushOpened(messageId: String) {
    val cfg = configuration ?: throw MiaMoreSDK.SDKError.NotConfigured
    val body = buildJsonObject {
        put("bundleId", cfg.bundleId)
        put("messageId", messageId)
    }
    try {
        MiaMoreHttp.throwIfError(MiaMoreHttp.post(cfg, "/v1/sdk/pushOpened", body.toString()))
    } catch (e: Exception) {
        Log.w("MiaMore", "Push open not recorded", e)
        throw e
    }
}

internal fun pushMessageId(data: Map<String, String?>): String? =
    data[MIAMORE_PUSH_MESSAGE_ID_KEY]?.takeIf { it.isNotEmpty() }

internal fun pushTokenBody(
    bundleId: String,
    customerUserId: String,
    token: String,
    enabled: Boolean,
    appVersion: String?,
    locale: String?,
): JsonObject = buildJsonObject {
    put("bundleId", bundleId)
    put("customerUserId", customerUserId)
    put("token", token)
    put("platform", "android")
    put("provider", "fcm")
    // FCM has no sandbox/production split; the backend field is for APNs.
    put("environment", "production")
    put("enabled", enabled)
    appVersion?.let { put("appVersion", it) }
    locale?.takeIf { it.isNotEmpty() }?.let { put("locale", it) }
}

private fun appVersionName(cfg: MiaMoreSDK.Configuration): String? = runCatching {
    val pm = cfg.context.packageManager
    val name = cfg.context.packageName
    @Suppress("DEPRECATION")
    if (Build.VERSION.SDK_INT >= 33) {
        pm.getPackageInfo(name, android.content.pm.PackageManager.PackageInfoFlags.of(0)).versionName
    } else {
        pm.getPackageInfo(name, 0).versionName
    }
}.getOrNull()

package com.miamore.sdk

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * `POST /v1/sdk/attribution`. Mirrors `Attribution.swift`.
 *
 * The Swift SDK exposes two `setIntegrationIdentifier(appsflyerId:)` /
 * `setIntegrationIdentifier(firebaseAppInstanceId:)` overloads that Swift can distinguish by
 * argument label alone. The JVM cannot: two `suspend fun` overloads that both take a single
 * `String` erase to the same signature, so they get distinct names here instead:
 * [setAppsflyerIntegrationIdentifier] and [setFirebaseIntegrationIdentifier].
 */

/** Store an AppsFlyer id, if you want it tracked separately from [MiaMoreSDK.Configuration.customerUserId]. */
suspend fun MiaMoreSDK.setAppsflyerIntegrationIdentifier(appsflyerId: String) {
    updateAttribution(appsflyerId = appsflyerId)
}

/**
 * Store the Firebase Analytics App Instance ID for Firebase / Google Analytics server-side events.
 *
 * Call this once on every app launch after Firebase has been configured and [MiaMoreSDK.configure]
 * has run. The app should obtain the value from Firebase Analytics, e.g.
 * `FirebaseAnalytics.getInstance(context).appInstanceId` (as a listenable `Task<String>`).
 */
suspend fun MiaMoreSDK.setFirebaseIntegrationIdentifier(firebaseAppInstanceId: String) {
    updateAttribution(firebaseAppInstanceId = firebaseAppInstanceId)
}

/** Send an attribution payload to the MiaMore backend. */
suspend fun MiaMoreSDK.updateAttribution(
    appsflyerId: String? = null,
    firebaseAppInstanceId: String? = null,
    payload: JsonObject? = null,
) {
    val cfg = configuration ?: throw MiaMoreSDK.SDKError.NotConfigured

    val body = buildJsonObject {
        put("bundleId", cfg.bundleId)
        put("customerUserId", cfg.customerUserId)
        appsflyerId?.let { put("appsflyerId", it) }
        firebaseAppInstanceId?.let { put("firebaseAppInstanceId", it) }
        payload?.let { put("payload", it) }
    }

    val result = MiaMoreHttp.post(cfg, "/v1/sdk/attribution", body.toString())
    MiaMoreHttp.throwIfError(result)
}

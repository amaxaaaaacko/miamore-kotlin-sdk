package com.miamore.sdk

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Serializable
private data class NotLinkedErrorResponse(val error: String? = null)

/** Body of `POST /v1/sdk/webClaim`: `{ ok, found, is_active }`. Only [found] is used; status comes from a fresh fetch. */
@Serializable
internal data class WebClaimResponse(val found: Boolean = false)

/**
 * `GET /v1/sdk/subscriptionStatus` and `POST /v1/sdk/link`. Mirrors `Subscription.swift`.
 */

/**
 * Fetch subscription status from the MiaMore backend.
 *
 * Requires that the user has already been linked via [link] (or via an automatic best-effort link
 * from [purchase]/[restore]). If the backend responds `404 {"error":"not_linked"}`, this returns an
 * inactive [SubscriptionStatus] rather than throwing -- exactly like the Swift SDK.
 */
suspend fun MiaMoreSDK.getSubscriptionStatus(): SubscriptionStatus {
    val cfg = configuration ?: throw MiaMoreSDK.SDKError.NotConfigured

    val query = mapOf(
        "bundleId" to cfg.bundleId,
        "customerUserId" to cfg.customerUserId,
    )

    val result = MiaMoreHttp.get(cfg, "/v1/sdk/subscriptionStatus", query)

    if (result.statusCode == 404) {
        val notLinked = runCatching {
            MiaMoreHttp.json.decodeFromString(NotLinkedErrorResponse.serializer(), result.body)
        }.getOrNull()

        if (notLinked?.error == "not_linked") {
            return SubscriptionStatus(
                isActive = false,
                expiresAt = null,
                environment = cfg.environment,
                originalTransactionId = "",
            )
        }
    }

    MiaMoreHttp.throwIfError(result)
    return MiaMoreHttp.json.decodeFromString(SubscriptionStatus.serializer(), result.body)
}

/**
 * Link [MiaMoreSDK.Configuration.customerUserId] to a Play Billing purchase so
 * [getSubscriptionStatus] can resolve it later.
 *
 * This is the Android analog of the Swift SDK's `link(originalTransactionId:environment:)`: same
 * endpoint, same fire-and-forget-able semantics, but keyed by a Play purchase token + product id
 * instead of an Apple original transaction id, since that is what Play Billing gives us. [purchase]
 * and [restore] already call this best-effort after a successful/observed purchase; call it
 * yourself only if you need to (re)link explicitly.
 *
 * Note: at the time of writing, the backend's Android-shaped `/v1/sdk/link` variant (accepting
 * `obfuscatedAccountId` / `purchaseToken` / `productId`) is still being rolled out server-side. This
 * method sends the request in that shape regardless; until the backend deploys it, calls may fail
 * with a 404/400 from the server. That is expected and does not affect the rest of the SDK.
 */
suspend fun MiaMoreSDK.link(
    purchaseToken: String,
    productId: String,
    environment: Environment? = null,
) {
    val cfg = configuration ?: throw MiaMoreSDK.SDKError.NotConfigured

    val payload = buildJsonObject {
        put("bundleId", cfg.bundleId)
        put("customerUserId", cfg.customerUserId)
        put("obfuscatedAccountId", cfg.obfuscatedAccountId.toString())
        put("environment", (environment ?: cfg.environment).name)
        put("purchaseToken", purchaseToken)
        put("productId", productId)
    }

    val result = MiaMoreHttp.post(cfg, "/v1/sdk/link", payload.toString())
    MiaMoreHttp.throwIfError(result)
}

/**
 * Restore a web purchase by the payer's email (lost deep link, reinstall, another device). Mirrors
 * `claimWebPurchase(email:)` in the Swift SDK.
 *
 * Calls `POST /v1/sdk/webClaim`, then fetches [getSubscriptionStatus]. The email is saved on this
 * `customerUserId`'s profile even if nothing matches yet, so a web purchase whose webhook arrives later
 * still unlocks on the next [getSubscriptionStatus]. The email is not verified by design. A malformed
 * email throws [MiaMoreSDK.SDKError.HttpError] with status 400 (`invalid_email`).
 */
suspend fun MiaMoreSDK.claimWebPurchase(email: String): WebClaimResult {
    val cfg = configuration ?: throw MiaMoreSDK.SDKError.NotConfigured

    val payload = buildJsonObject {
        put("bundleId", cfg.bundleId)
        put("customerUserId", cfg.customerUserId)
        put("email", email)
    }

    val result = MiaMoreHttp.post(cfg, "/v1/sdk/webClaim", payload.toString())
    MiaMoreHttp.throwIfError(result)
    val claim = MiaMoreHttp.json.decodeFromString(WebClaimResponse.serializer(), result.body)
    return WebClaimResult(found = claim.found, status = getSubscriptionStatus())
}

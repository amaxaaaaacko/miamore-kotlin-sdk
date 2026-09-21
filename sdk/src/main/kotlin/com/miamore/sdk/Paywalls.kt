package com.miamore.sdk

/**
 * `GET /v1/sdk/paywall` wrappers. Mirrors the two `getPaywall` overloads in the Swift SDK.
 */

/** Fetch a paywall by placement (recommended). */
suspend fun MiaMoreSDK.getPaywall(placement: String): PaywallResponse =
    getPaywall(placement = placement, paywallId = null, experimentId = null)

/** Advanced: fetch a paywall directly by id or by experiment id instead of by placement. */
suspend fun MiaMoreSDK.getPaywall(
    placement: String? = null,
    paywallId: String? = null,
    experimentId: String? = null,
): PaywallResponse {
    val cfg = configuration ?: throw MiaMoreSDK.SDKError.NotConfigured

    val query = mapOf(
        "bundleId" to cfg.bundleId,
        "customerUserId" to cfg.customerUserId,
        "placement" to placement,
        "paywallId" to paywallId,
        "experimentId" to experimentId,
    )

    val result = MiaMoreHttp.get(cfg, "/v1/sdk/paywall", query)
    MiaMoreHttp.throwIfError(result)
    return MiaMoreHttp.json.decodeFromString(PaywallResponse.serializer(), result.body)
}

package com.miamore.sdk

import android.app.Activity
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.ProductDetails
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.util.UUID

/** A store product a funnel plan is sold as. */
@Serializable
internal data class FunnelProduct(
    val planId: String,
    val productId: String,
    val basePlanId: String? = null,
    val kind: String = SUBSCRIPTION,
) {
    companion object {
        const val SUBSCRIPTION = "subscription"
    }
}

internal enum class FunnelPurchaseStatus { PURCHASED, CANCELLED, PENDING }

/** What a funnel needs from the store. Tests replace it. */
internal interface FunnelStore {
    /** Products by plan id, as the funnel page reads them. What the store does not sell is left out. */
    suspend fun products(items: List<FunnelProduct>): Map<String, JsonObject>
    suspend fun purchase(item: FunnelProduct): FunnelPurchaseStatus

    /** Whether there was something to restore. */
    suspend fun restore(): Boolean
}

/**
 * Google Play through the SDK's own purchase code, so purchases are acknowledged and linked as usual.
 * Subscriptions only: the backend cannot check one-time purchases of Google Play.
 */
internal class PlayFunnelStore(private val activity: () -> Activity?) : FunnelStore {

    override suspend fun products(items: List<FunnelProduct>): Map<String, JsonObject> {
        val sold = items.filter { it.kind == FunnelProduct.SUBSCRIPTION }
        if (sold.isEmpty()) return emptyMap()

        val byId = MiaMorePurchases.subscriptions(sold.map { it.productId }.distinct())
            .associateBy { it.productId }
        return sold.mapNotNull { item ->
            byId[item.productId]?.let { describe(it, item.basePlanId) }?.let { item.planId to it }
        }.toMap()
    }

    override suspend fun purchase(item: FunnelProduct): FunnelPurchaseStatus {
        val cfg = MiaMoreSDK.configuration ?: throw MiaMoreSDK.SDKError.NotConfigured
        if (item.kind != FunnelProduct.SUBSCRIPTION) throw PurchaseError.ProductNotFound
        val activity = activity() ?: throw IllegalStateException("no_activity")

        val outcome = try {
            MiaMorePurchases.purchase(activity, cfg, item.productId) { offerOf(it, item.basePlanId)?.offerToken }
        } catch (e: PurchaseError.BillingClientError) {
            if (e.responseCode == BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED && restore()) {
                return FunnelPurchaseStatus.PURCHASED
            }
            throw e
        }
        return when (outcome) {
            is PurchaseOutcome.Success -> FunnelPurchaseStatus.PURCHASED
            PurchaseOutcome.Pending -> FunnelPurchaseStatus.PENDING
            PurchaseOutcome.UserCancelled -> FunnelPurchaseStatus.CANCELLED
        }
    }

    override suspend fun restore(): Boolean = MiaMorePurchases.restore().any { it is PurchaseOutcome.Success }

    companion object {
        /** Play returns only offers this user can have: a free trial first, then any discount. */
        fun offerOf(product: ProductDetails, basePlanId: String?): ProductDetails.SubscriptionOfferDetails? {
            val offers = product.subscriptionOfferDetails.orEmpty()
                .filter { basePlanId == null || it.basePlanId == basePlanId }
            val withIntro = offers.filter { it.pricingPhases.pricingPhaseList.size > 1 }
            return withIntro.firstOrNull { it.pricingPhases.pricingPhaseList.first().isFree }
                ?: withIntro.firstOrNull()
                ?: offers.firstOrNull()
        }

        fun describe(product: ProductDetails, basePlanId: String?): JsonObject? {
            val phases = offerOf(product, basePlanId)?.pricingPhases?.pricingPhaseList.orEmpty()
            val main = phases.firstOrNull { it.recurrenceMode == ProductDetails.RecurrenceMode.INFINITE_RECURRING }
                ?: phases.lastOrNull()
                ?: return null
            val first = phases.first().takeIf { it !== main }

            return buildJsonObject {
                put("displayPrice", main.formattedPrice)
                put("price", main.priceAmountMicros / 1_000_000.0)
                put("currency", main.priceCurrencyCode)
                funnelPeriod(main.billingPeriod)?.let { put("period", it) }

                val introPeriod = first?.let { funnelPeriod(it.billingPeriod) }
                if (first != null && introPeriod != null) {
                    putJsonObject("intro") {
                        put(
                            "kind",
                            when {
                                first.isFree -> "free_trial"
                                first.billingCycleCount > 1 -> "pay_as_you_go"
                                else -> "pay_up_front"
                            },
                        )
                        put("period", introPeriod)
                        put("displayPrice", first.formattedPrice)
                        put("cycles", first.billingCycleCount.coerceAtLeast(1))
                    }
                }
            }
        }

        private val ProductDetails.PricingPhase.isFree get() = priceAmountMicros == 0L
    }
}

private val ISO_PERIOD = Regex("""P(?:(\d+)Y)?(?:(\d+)M)?(?:(\d+)W)?(?:(\d+)D)?""")

/** ISO 8601 period of Google Play (`P1M`, `P7D`, `P1W2D`) as the funnel page reads it. */
internal fun funnelPeriod(iso: String): JsonObject? {
    val match = ISO_PERIOD.matchEntire(iso) ?: return null
    val (years, months, weeks, days) = match.groupValues.drop(1).map { it.toIntOrNull() ?: 0 }
    val (unit, value) = when {
        days > 0 -> "day" to days + weeks * 7
        weeks > 0 -> "week" to weeks
        months > 0 -> "month" to months + years * 12
        years > 0 -> "year" to years
        else -> return null
    }
    return buildJsonObject {
        put("unit", unit)
        put("value", value)
    }
}

/**
 * Random-looking id of this install for funnel statistics and A/B tests. The Swift and React Native
 * SDKs make the same one, so they must not drift apart (all have a test with the same id).
 */
internal fun funnelVisitor(accountId: UUID): String {
    val text = accountId.toString()
    val hex = (0 until 4).joinToString("") { part ->
        // FNV-1a with a different start for each part, then a final mix.
        var h = 0x811c9dc5u xor ((part + 1).toUInt() * 0x9e3779b1u)
        for (char in text) h = (h xor char.code.toUInt()) * 0x01000193u
        h = (h xor (h shr 16)) * 0x85ebca6bu
        h = (h xor (h shr 13)) * 0xc2b2ae35u
        (h xor (h shr 16)).toString(16).padStart(8, '0')
    }
    return listOf(
        hex.substring(0, 8),
        hex.substring(8, 12),
        "4" + hex.substring(13, 16),
        "8" + hex.substring(17, 20),
        hex.substring(20),
    ).joinToString("-")
}

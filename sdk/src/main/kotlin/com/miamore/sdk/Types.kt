package com.miamore.sdk

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import java.time.Instant

/**
 * PROD / SANDBOX, mirrors `MiaMoreEnvironment` in the Swift SDK.
 *
 * The wire values are upper-case and match the enum names exactly, so the default
 * kotlinx.serialization enum (de)serialization is used with no custom [SerialName]s needed.
 */
@Serializable
enum class Environment {
    PROD,
    SANDBOX,
    UNKNOWN,
}

/**
 * Where the active entitlement came from. Mirrors `MiaMoreSubscriptionSource` in the Swift SDK.
 *
 * `null` on [SubscriptionStatus.source] means an older backend response that predates this field.
 * Like the Swift SDK, an unrecognized wire value is a decode error rather than silently mapping to
 * [UNKNOWN] -- unlike [PaymentProvider], this enum does not use a lenient custom serializer.
 */
@Serializable
enum class SubscriptionSource {
    @SerialName("app_store") APP_STORE,
    @SerialName("web") WEB,
    /** A Google Play entitlement, linked via this SDK's own [link] call. */
    @SerialName("android") ANDROID,
    @SerialName("unknown") UNKNOWN,
}

/**
 * Web payment provider, present when [SubscriptionStatus.source] is [SubscriptionSource.WEB].
 * Mirrors `MiaMorePaymentProvider` in the Swift SDK, including its lenient decoding: an
 * unrecognized or oddly-cased wire value decodes to [UNKNOWN] instead of failing.
 */
@Serializable(with = PaymentProviderSerializer::class)
enum class PaymentProvider(internal val wireValue: String) {
    STRIPE("stripe"),
    SOLIDGATE("solidgate"),
    PADDLE("paddle"),
    UNKNOWN("unknown"),
}

internal object PaymentProviderSerializer : KSerializer<PaymentProvider> {
    override val descriptor = PrimitiveSerialDescriptor("PaymentProvider", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: PaymentProvider) {
        encoder.encodeString(value.wireValue)
    }

    override fun deserialize(decoder: Decoder): PaymentProvider {
        val raw = decoder.decodeString().trim().lowercase()
        return when (raw) {
            "stripe" -> PaymentProvider.STRIPE
            "solidgate" -> PaymentProvider.SOLIDGATE
            "paddle" -> PaymentProvider.PADDLE
            else -> PaymentProvider.UNKNOWN
        }
    }
}

/** Mirrors `MiaMoreLogLevel` in the Swift SDK. Controls how chatty the SDK's own logging is. */
@Serializable
enum class LogLevel {
    DEBUG,
    INFO,
    WARN,
    ERROR,
    NONE,
}

/**
 * A product reference inside a [Paywall], as returned by `GET /v1/sdk/paywall`.
 *
 * Unlike the Swift SDK's `ProductRef`, there is no `billingPlanType` here: Google Play Billing has
 * no equivalent concept (see [offerToken]'s doc and the README's "Differences from the iOS SDK"
 * section). [offerToken] is a new backend field; if the backend has not started returning it yet,
 * it simply decodes as `null` and callers fall back to the product's default subscription offer.
 */
@Serializable
data class ProductRef(
    @SerialName("product_id") val productId: String,
    val sort: Int? = null,
    /**
     * Google Play Billing's base-plan + offer selector, as returned by
     * `ProductDetails.subscriptionOfferDetails[].offerToken`. Analogous in spirit to Apple's
     * `billing_plan_type`, but it identifies a concrete offer rather than a fixed enum of two
     * billing styles. Pass this straight into [purchase]. `null` means "use the product's default
     * offer" -- [purchase] falls back to the first available [android.billingclient.api.ProductDetails.subscriptionOfferDetails]
     * entry in that case.
     */
    @SerialName("offer_token") val offerToken: String? = null,
)

/** Mirrors `MiaMoreSDK.Paywall` in the Swift SDK. */
@Serializable
data class Paywall(
    @SerialName("paywall_id") val paywallId: String,
    val name: String,
    val products: List<ProductRef> = emptyList(),
)

/** A/B test assignment for the requested placement, if any. Mirrors `MiaMoreSDK.Assignment`. */
@Serializable
data class Assignment(
    @SerialName("experiment_id") val experimentId: String,
    @SerialName("variant_id") val variantId: String,
    val bucket: Int,
)

/** Response body of `GET /v1/sdk/paywall`. Mirrors `MiaMoreSDK.PaywallResponse`. */
@Serializable
data class PaywallResponse(
    @SerialName("app_bundle_id") val appBundleId: String,
    @SerialName("customer_user_id") val customerUserId: String,
    val placement: String? = null,
    val assignment: Assignment? = null,
    val paywall: Paywall,
)

/**
 * Response body of `GET /v1/sdk/subscriptionStatus`. Mirrors `MiaMoreSubscriptionStatus` in the
 * Swift SDK field-for-field, including fields that are Apple-specific ([originalTransactionId],
 * [billingPlanType]) or web-specific ([provider], [providerAccountId], ...): a given app only ever
 * populates the subset relevant to how the active user paid, and the rest stay `null`.
 *
 * [billingPlanType] is intentionally a raw [String] here (not a typed enum): on Android there is no
 * Play Billing equivalent to Apple's up_front/monthly billing-plan concept (see [ProductRef.offerToken]),
 * so this field only ever reflects an Apple-side entitlement and is passed through unparsed.
 */
@Serializable
data class SubscriptionStatus(
    @SerialName("is_active") val isActive: Boolean,
    @SerialName("expires_at") @Serializable(with = InstantIso8601Serializer::class) val expiresAt: Instant? = null,
    val environment: Environment,
    /** Present for App Store subscriptions. Empty string for web-only or Play-only subscriptions. */
    @SerialName("original_transaction_id") val originalTransactionId: String = "",
    /** Entitlement source selected by the backend. `null` means an older backend response. */
    val source: SubscriptionSource? = null,
    /** Web payment provider when [source] is [SubscriptionSource.WEB]. */
    val provider: PaymentProvider? = null,
    @SerialName("provider_account_id") val providerAccountId: String? = null,
    @SerialName("provider_channel_id") val providerChannelId: String? = null,
    @SerialName("provider_customer_id") val providerCustomerId: String? = null,
    @SerialName("provider_subscription_id") val providerSubscriptionId: String? = null,
    @SerialName("current_subscription_status") val currentSubscriptionStatus: String? = null,
    @SerialName("product_id") val productId: String? = null,
    @SerialName("price_id") val priceId: String? = null,
    @SerialName("entitlement_id") val entitlementId: String? = null,
    @SerialName("trial_type") val trialType: String? = null,
    @SerialName("billing_plan_type") val billingPlanType: String? = null,
    val commitment: Commitment? = null,
    @SerialName("updated_at") @Serializable(with = InstantIso8601Serializer::class) val updatedAt: Instant? = null,
    /**
     * Payer email: from the web purchase (Stripe/Solidgate/Paddle), else the email the user restored a
     * purchase with. `null` when unknown or on older backend responses. Kept last so positional callers don't break.
     */
    @SerialName("customer_email") val customerEmail: String? = null,
) {
    /** Apple monthly-with-12-month-commitment metadata. Display-only; never use it for access decisions. */
    @Serializable
    data class Commitment(
        @SerialName("expiration_date") @Serializable(with = InstantIso8601Serializer::class) val expirationDate: Instant? = null,
        @SerialName("billing_period_number") val billingPeriodNumber: Int? = null,
        @SerialName("total_billing_periods") val totalBillingPeriods: Int? = null,
        @SerialName("total_price") val totalPrice: String? = null,
        @SerialName("auto_renew_status") val autoRenewStatus: String? = null,
    )
}

/** Result of [claimWebPurchase]. Mirrors `MiaMoreWebClaimResult` in the Swift SDK. */
data class WebClaimResult(
    /** Whether any web purchase with this email exists for the app (active or not). */
    val found: Boolean,
    /** Subscription status fetched right after the claim. Unlock from [SubscriptionStatus.isActive]. */
    val status: SubscriptionStatus,
)

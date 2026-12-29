package com.miamore.sdk

import android.app.Activity
import android.content.Context
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import com.android.billingclient.api.acknowledgePurchase
import com.android.billingclient.api.queryProductDetails
import com.android.billingclient.api.queryPurchasesAsync
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * `BillingClient` wrapper. Mirrors the purchase/restore surface of `Purchases.swift`, adapted to
 * Google Play Billing (see the README's "Differences from the iOS SDK" section for why [purchase]
 * needs an [Activity], why there is no `billingPlanType` here, and how `appAccountToken` maps to
 * [MiaMoreSDK.Configuration.obfuscatedAccountId]).
 */

/** Outcome of [purchase] / one entry of [restore]. Mirrors `MiaMorePurchaseOutcome` in the Swift SDK. */
sealed class PurchaseOutcome {
    data class Success(
        val purchaseToken: String,
        val orderId: String?,
        val productId: String,
    ) : PurchaseOutcome()

    /** The purchase requires action outside the app (e.g. a pending cash payment) before it settles. */
    object Pending : PurchaseOutcome()

    object UserCancelled : PurchaseOutcome()
}

/** Mirrors `MiaMorePurchaseError` in the Swift SDK, adapted to Play Billing's error shape. */
sealed class PurchaseError(message: String, cause: Throwable? = null) : Exception(message, cause) {
    object ProductNotFound :
        PurchaseError("No SUBS product found in the Play Billing catalog for the given product id.")

    object BillingUnavailable :
        PurchaseError("Play Billing is not available (SDK not configured, or the connection could not be established).")

    /** No [offerToken] was passed to [purchase] and the product has no offer to fall back to. */
    object NoOfferAvailable :
        PurchaseError("No subscription offer available for this product; pass an explicit offerToken.")

    /** A purchase is already in flight; wait for it to complete before starting another. */
    object PurchaseAlreadyInProgress : PurchaseError("A purchase is already in progress.")

    data class BillingClientError(val responseCode: Int, val debugMessage: String?) :
        PurchaseError("Play Billing error $responseCode" + (debugMessage?.let { ": $it" } ?: ""))
}

/**
 * Purchase a subscription via Google Play Billing.
 *
 * @param activity Required by Play Billing's `launchBillingFlow`, which needs an Activity to attach
 *   its UI to. This is the one shape difference from the iOS SDK's context-free
 *   `purchase(productId:)` -- see the README.
 * @param productId The Play Billing product id (matches [ProductRef.productId]).
 * @param offerToken Selects a base plan + offer, Play Billing's analog of Apple's up_front/monthly
 *   billing-plan selector (see [ProductRef.offerToken]). Pass `null` to use the product's first
 *   available subscription offer.
 */
suspend fun MiaMoreSDK.purchase(
    activity: Activity,
    productId: String,
    offerToken: String? = null,
): PurchaseOutcome {
    val cfg = configuration ?: throw MiaMoreSDK.SDKError.NotConfigured
    MiaMorePurchases.startConnectionIfNeeded(cfg.context)
    return MiaMorePurchases.purchase(activity, cfg, productId) {
        offerToken ?: it.subscriptionOfferDetails?.firstOrNull()?.offerToken
    }
}

/**
 * Restore purchases via Play Billing's `queryPurchasesAsync`. This is the closest idiomatic
 * equivalent of the Swift SDK's `restore()` (`AppStore.sync()` + `Transaction.currentEntitlements`):
 * it re-syncs local purchase state with Play, acknowledges anything left unacknowledged, and
 * best-effort re-links each purchase.
 */
suspend fun MiaMoreSDK.restore(): List<PurchaseOutcome> {
    val cfg = configuration ?: throw MiaMoreSDK.SDKError.NotConfigured
    MiaMorePurchases.startConnectionIfNeeded(cfg.context)
    return MiaMorePurchases.restore()
}

/**
 * Internal Play Billing wrapper. Mirrors the responsibilities split across `Purchases.swift`'s
 * `Transaction.updates` listener and its `purchase`/`restore` functions:
 *  - a single [com.android.billingclient.api.BillingClient] connection + [PurchasesUpdatedListener]
 *    started from [MiaMoreSDK.configure] (the closest idiomatic equivalent of
 *    `startTransactionUpdatesListenerIfNeeded`, since Play Billing has no bare "stream of
 *    transaction updates" API -- purchases completed via the flow arrive through this listener, and
 *    purchases that settle out-of-band are picked up by [reconcileExistingPurchases] / [restore]),
 *  - acknowledging every valid purchase (Play Billing has no StoreKit equivalent of this step --
 *    unacknowledged purchases are auto-refunded within 3 days),
 *  - best-effort linking every observed purchase via [MiaMoreSDK.link].
 */
internal object MiaMorePurchases : PurchasesUpdatedListener {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val purchaseMutex = Mutex()

    @Volatile
    private var billingClient: BillingClient? = null

    private var connecting: CompletableDeferred<BillingResult>? = null

    @Volatile
    private var pendingPurchase: CompletableDeferred<PurchaseOutcome>? = null

    fun startConnectionIfNeeded(context: Context) {
        if (billingClient != null) return

        val client = BillingClient.newBuilder(context.applicationContext)
            .setListener(this)
            .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
            .build()
        billingClient = client

        val attempt = connect(client)
        scope.launch {
            // Reconcile purchases made/finalized while the app was not running -- the
            // reason the Swift SDK starts its Transaction.updates listener from configure().
            if (attempt.await().responseCode == BillingClient.BillingResponseCode.OK) reconcileExistingPurchases()
        }
    }

    /**
     * Play Billing answers a second `startConnection` during the first one with an error, so whoever
     * needs the store right after [MiaMoreSDK.configure] waits for the same attempt. A lost connection
     * is re-established by the next [ensureConnected].
     */
    @Synchronized
    private fun connect(client: BillingClient): Deferred<BillingResult> {
        connecting?.takeIf { it.isActive }?.let { return it }

        val attempt = CompletableDeferred<BillingResult>()
        connecting = attempt
        client.startConnection(object : BillingClientStateListener {
            override fun onBillingSetupFinished(result: BillingResult) {
                attempt.complete(result)
            }

            override fun onBillingServiceDisconnected() {
                attempt.complete(
                    BillingResult.newBuilder()
                        .setResponseCode(BillingClient.BillingResponseCode.SERVICE_DISCONNECTED)
                        .build()
                )
            }
        })
        return attempt
    }

    private suspend fun ensureConnected(): BillingClient {
        val client = billingClient ?: throw PurchaseError.BillingUnavailable
        if (client.isReady) return client

        val result = connect(client).await()
        if (result.responseCode != BillingClient.BillingResponseCode.OK) {
            throw PurchaseError.BillingClientError(result.responseCode, result.debugMessage)
        }
        return client
    }

    /** What Play sells of these subscriptions; unknown ids are left out. */
    suspend fun subscriptions(productIds: List<String>): List<ProductDetails> {
        val client = ensureConnected()
        val products = productIds.map {
            QueryProductDetailsParams.Product.newBuilder()
                .setProductId(it)
                .setProductType(BillingClient.ProductType.SUBS)
                .build()
        }
        val result = client.queryProductDetails(
            QueryProductDetailsParams.newBuilder().setProductList(products).build()
        )
        if (result.billingResult.responseCode != BillingClient.BillingResponseCode.OK) {
            throw PurchaseError.BillingClientError(
                result.billingResult.responseCode,
                result.billingResult.debugMessage,
            )
        }
        return result.productDetailsList.orEmpty()
    }

    suspend fun purchase(
        activity: Activity,
        cfg: MiaMoreSDK.Configuration,
        productId: String,
        offerToken: (ProductDetails) -> String?,
    ): PurchaseOutcome {
        if (purchaseMutex.isLocked) throw PurchaseError.PurchaseAlreadyInProgress

        return purchaseMutex.withLock {
            val client = ensureConnected()

            val productDetails = subscriptions(listOf(productId)).firstOrNull()
                ?: throw PurchaseError.ProductNotFound
            val resolvedOfferToken = offerToken(productDetails) ?: throw PurchaseError.NoOfferAvailable

            val productDetailsParamsList = listOf(
                BillingFlowParams.ProductDetailsParams.newBuilder()
                    .setProductDetails(productDetails)
                    .setOfferToken(resolvedOfferToken)
                    .build()
            )

            val billingFlowParams = BillingFlowParams.newBuilder()
                .setProductDetailsParamsList(productDetailsParamsList)
                .setObfuscatedAccountId(cfg.obfuscatedAccountId.toString())
                .build()

            val deferred = CompletableDeferred<PurchaseOutcome>()
            pendingPurchase = deferred

            val launchResult = client.launchBillingFlow(activity, billingFlowParams)
            if (launchResult.responseCode != BillingClient.BillingResponseCode.OK) {
                pendingPurchase = null
                if (launchResult.responseCode == BillingClient.BillingResponseCode.USER_CANCELED) {
                    return@withLock PurchaseOutcome.UserCancelled
                }
                throw PurchaseError.BillingClientError(launchResult.responseCode, launchResult.debugMessage)
            }

            // The actual result (success / pending / cancelled from the flow's own UI) arrives
            // asynchronously via onPurchasesUpdated below.
            deferred.await()
        }
    }

    suspend fun restore(): List<PurchaseOutcome> {
        val client = ensureConnected()
        val params = QueryPurchasesParams.newBuilder().setProductType(BillingClient.ProductType.SUBS).build()
        val result = client.queryPurchasesAsync(params)

        if (result.billingResult.responseCode != BillingClient.BillingResponseCode.OK) {
            throw PurchaseError.BillingClientError(
                result.billingResult.responseCode,
                result.billingResult.debugMessage,
            )
        }

        val outcomes = mutableListOf<PurchaseOutcome>()
        for (purchase in result.purchasesList) {
            handleObservedPurchase(purchase)
            outcomes.add(outcomeFor(purchase))
        }
        return outcomes
    }

    private suspend fun reconcileExistingPurchases() {
        val client = billingClient ?: return
        if (!client.isReady) return

        try {
            val params = QueryPurchasesParams.newBuilder().setProductType(BillingClient.ProductType.SUBS).build()
            val result = client.queryPurchasesAsync(params)
            for (purchase in result.purchasesList) {
                handleObservedPurchase(purchase)
            }
        } catch (_: Exception) {
            // Best-effort background reconciliation; a foreground restore()/purchase() call will
            // surface any real error to the caller instead.
        }
    }

    override fun onPurchasesUpdated(billingResult: BillingResult, purchases: MutableList<Purchase>?) {
        val deferred = pendingPurchase
        pendingPurchase = null

        when (billingResult.responseCode) {
            BillingClient.BillingResponseCode.OK -> {
                val purchase = purchases?.firstOrNull()
                if (purchase == null) {
                    deferred?.complete(PurchaseOutcome.Pending)
                    return
                }
                scope.launch {
                    handleObservedPurchase(purchase)
                    deferred?.complete(outcomeFor(purchase))
                }
            }

            BillingClient.BillingResponseCode.USER_CANCELED -> {
                deferred?.complete(PurchaseOutcome.UserCancelled)
            }

            else -> {
                deferred?.completeExceptionally(
                    PurchaseError.BillingClientError(billingResult.responseCode, billingResult.debugMessage)
                )
            }
        }
    }

    /**
     * Acknowledges the purchase if needed -- required within 3 days or Play auto-refunds it, the
     * one step with no StoreKit equivalent -- then best-effort links it to the current
     * `customerUserId` via [MiaMoreSDK.link].
     */
    private suspend fun handleObservedPurchase(purchase: Purchase) {
        if (purchase.purchaseState != Purchase.PurchaseState.PURCHASED) return

        val client = billingClient
        if (client != null && !purchase.isAcknowledged) {
            val ackParams = AcknowledgePurchaseParams.newBuilder()
                .setPurchaseToken(purchase.purchaseToken)
                .build()
            runCatching { client.acknowledgePurchase(ackParams) }
        }

        val productId = purchase.products.firstOrNull() ?: return
        runCatching {
            MiaMoreSDK.link(purchaseToken = purchase.purchaseToken, productId = productId)
        }
    }

    private fun outcomeFor(purchase: Purchase): PurchaseOutcome = when (purchase.purchaseState) {
        Purchase.PurchaseState.PURCHASED -> PurchaseOutcome.Success(
            purchaseToken = purchase.purchaseToken,
            orderId = purchase.orderId,
            productId = purchase.products.firstOrNull().orEmpty(),
        )
        Purchase.PurchaseState.PENDING -> PurchaseOutcome.Pending
        else -> PurchaseOutcome.Pending
    }
}

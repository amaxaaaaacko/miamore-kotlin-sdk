package com.miamore.sdk

import android.content.Context
import java.util.UUID

private const val PREFS_NAME = "com.miamore.sdk.prefs"
private const val OBFUSCATED_ACCOUNT_ID_KEY = "obfuscatedAccountId"

private fun loadOrCreateObfuscatedAccountId(context: Context): UUID {
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val raw = prefs.getString(OBFUSCATED_ACCOUNT_ID_KEY, null)
    if (raw != null) {
        runCatching { UUID.fromString(raw) }.getOrNull()?.let { return it }
    }
    val uuid = UUID.randomUUID()
    prefs.edit().putString(OBFUSCATED_ACCOUNT_ID_KEY, uuid.toString()).apply()
    return uuid
}

/**
 * Entry point of the MiaMore Android SDK. Mirrors `MiaMoreSDK` in the Swift SDK: a single
 * process-wide [configure] call at app launch, after which the rest of the API (in
 * Paywalls.kt, SubscriptionStatus.kt, Attribution.kt, ActivityTracking.kt, Purchases.kt) is
 * available as extension functions on this object.
 *
 * Where the Swift SDK is annotated `@MainActor` to make configuration UI-safe, this object has no
 * such constraint enforced by the compiler, but [configure] should still be called once from your
 * application's main thread (e.g. `Application.onCreate()`) before any other SDK call, exactly
 * like the Swift SDK's `configure()` is expected to run on the main actor.
 */
object MiaMoreSDK {
    const val VERSION = "0.1.0"

    /** Immutable snapshot of the SDK's configuration, mirrors `MiaMoreSDK.Configuration` in Swift. */
    data class Configuration(
        val context: Context,
        val baseUrl: String,
        val bundleId: String,
        val apiKey: String,
        val customerUserId: String,
        /**
         * Stable UUID attached to Play Billing purchases as `obfuscatedAccountId`. This is the
         * Android analog of the Swift SDK's `appAccountToken` (same purpose: a stable per-install
         * id used to link a purchase back to [customerUserId]), just named to match Play Billing's
         * `BillingFlowParams` / `SubscriptionUpdateParams` builder API.
         */
        val obfuscatedAccountId: UUID,
        val environment: Environment,
        val logLevel: LogLevel,
    )

    /** Mirrors `MiaMoreSDK.SDKError` in the Swift SDK. */
    sealed class SDKError(message: String, cause: Throwable? = null) : Exception(message, cause) {
        object NotConfigured : SDKError("MiaMoreSDK.configure(...) has not been called yet.")
        object InvalidBaseUrl : SDKError("The configured baseUrl could not be parsed into a valid URL.")
        object InvalidResponse : SDKError("The server returned a response that could not be understood.")
        data class HttpError(val status: Int, val body: String?) :
            SDKError("MiaMore backend returned HTTP $status" + (body?.let { ": $it" } ?: ""))
    }

    @Volatile
    private var config: Configuration? = null

    /** The active configuration, or `null` if [configure] has not been called yet. */
    val configuration: Configuration?
        get() = config

    /**
     * Configure the SDK once at app launch (e.g. in `Application.onCreate()`).
     *
     * @param context Any [Context]; only [Context.getApplicationContext] is retained.
     * @param baseUrl SDK config API base URL, e.g. `https://appstore-sdk-....a.run.app`.
     * @param bundleId Your app's package name / bundle id (used as the app key in the backend), e.g. `com.my.app`.
     * @param apiKey Per-app SDK API key (from AdminJS). Do not hard-code or commit it.
     * @param customerUserId AppsFlyer-generated user id, passed in from the app.
     * @param obfuscatedAccountId Stable UUID attached to Play Billing purchases. If omitted, the SDK
     *   creates and persists one in [android.content.SharedPreferences] on first use.
     * @param environment PROD / SANDBOX (default: PROD).
     * @param logLevel How chatty the SDK's own logging is (default: INFO).
     */
    fun configure(
        context: Context,
        baseUrl: String,
        bundleId: String,
        apiKey: String,
        customerUserId: String,
        obfuscatedAccountId: UUID? = null,
        environment: Environment = Environment.PROD,
        logLevel: LogLevel = LogLevel.INFO,
    ) {
        val appContext = context.applicationContext
        val resolvedConfig = Configuration(
            context = appContext,
            baseUrl = baseUrl.trimEnd('/'),
            bundleId = bundleId,
            apiKey = apiKey,
            customerUserId = customerUserId,
            obfuscatedAccountId = obfuscatedAccountId ?: loadOrCreateObfuscatedAccountId(appContext),
            environment = environment,
            logLevel = logLevel,
        )
        config = resolvedConfig

        // Auto-track basic activity for refund-saver heuristics (mirrors MiaMoreAppOpenAutoTracker).
        MiaMoreAppOpenAutoTracker.startIfNeeded()

        // Play Billing recommends establishing the connection (and a PurchasesUpdatedListener) as
        // early as possible so purchases completed while the app was in the background, or delayed
        // Play Store acknowledgements, are still observed. Analogous to starting the StoreKit
        // Transaction.updates listener from configure() in the Swift SDK.
        MiaMorePurchases.startConnectionIfNeeded(appContext)
    }
}

# MiaMore Kotlin SDK

Internal Kotlin/Android SDK, the Android sibling of [`miamore-swift-sdk`](https://github.com/amaxaaaaacko/miamore-swift-sdk). It fetches **paywalls + products**, supports **purchases/restore** (Google Play Billing), and fetches **subscription status** from the same backend the iOS SDK talks to.

This is a plain JVM/Android library -- no Kotlin Multiplatform, no shared native code with the iOS SDK. Method names, parameter names, and JSON field mappings are kept consistent with the Swift SDK wherever the underlying platform allows it; see [Differences from the iOS SDK](#differences-from-the-ios-sdk) for the handful of places where Android's own APIs force a different shape.

## Documentation

- [Installation](#installation)
- [Initialization](#initialization)
- [Paywalls / Products](#paywalls--products)
- [Purchases](#purchases)
- [Funnels](#funnels)
- [Profile / Subscription Status](#profile--subscription-status)
- [Attribution](#attribution)
- [Push notifications](#push-notifications)
- [Callbacks / Errors](#callbacks--errors)
- [Threads / Concurrency](#threads--concurrency)
- [Differences from the iOS SDK](#differences-from-the-ios-sdk)

> The SDK is **one library** shared across projects. You do **not** hardcode bundle ids per build. Each app uses its own `bundleId` and `apiKey` configured in AdminJS.

---

## Installation

### Gradle (via JitPack)

**Root `settings.gradle.kts`:**

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven { url = uri("https://jitpack.io") }
    }
}
```

**Module `build.gradle.kts`:**

```kotlin
dependencies {
    implementation("com.github.amaxaaaaacko:miamore-kotlin-sdk:<tag>")
}
```

Replace `<tag>` with a released Git tag (e.g. `0.1.0`) once one exists; JitPack builds it on demand the first time it's requested.

### Package / namespace

- Gradle coordinate: `com.github.amaxaaaaacko:miamore-kotlin-sdk`
- Kotlin package: `com.miamore.sdk`

```kotlin
import com.miamore.sdk.MiaMoreSDK
```

### Manifest / permissions

The library's own `AndroidManifest.xml` declares `android.permission.INTERNET`. Since `INTERNET` is a normal (not dangerous) permission, Android's manifest merger adds it to your app automatically -- **your app does not need to declare it itself** just for this SDK.

---

## Initialization

Call once at app launch, from your main thread (e.g. `Application.onCreate()`):

```kotlin
import com.miamore.sdk.Environment
import com.miamore.sdk.LogLevel
import com.miamore.sdk.MiaMoreSDK

class MyApplication : Application() {
    override fun onCreate() {
        super.onCreate()

        MiaMoreSDK.configure(
            context = this,
            baseUrl = "https://<your-sdk-service>",
            bundleId = packageName,
            apiKey = "<sdk_api_key from AdminJS>",
            customerUserId = appsFlyerCustomerUserId,
            environment = Environment.PROD,
            logLevel = LogLevel.INFO,
        )
    }
}
```

### Required parameters

- `context` -- any `Context`; only `applicationContext` is retained.
- `baseUrl` -- your SDK service base URL.
- `bundleId` -- your app's package name (must match `apps/{bundleId}` in the backend).
- `apiKey` -- per-app SDK API key (generated in AdminJS). **Do not hard-code or commit it.**
- `customerUserId` -- AppsFlyer-generated id (passed in from the app).

### Environment (PROD/SANDBOX)

Pass `environment` explicitly (default `Environment.PROD`); Play Billing sandbox/test purchases (license testers, internal testing tracks) still hit the same backend endpoint, so this is informational for now, same as the iOS SDK.

### Log level

`logLevel` (default `LogLevel.INFO`) currently only gates the SDK's own `Log.d` output around app-open auto-tracking failures; it is not yet wired into every code path.

---

## Paywalls / Products

### Get paywall by placement (recommended)

```kotlin
import com.miamore.sdk.getPaywall

val res = MiaMoreSDK.getPaywall(placement = "main")
val paywall = res.paywall

for (p in paywall.products) {
    println(p.productId)
    println(p.offerToken ?: "default offer")
}
```

### Get paywall by id / experiment id

```kotlin
val res = MiaMoreSDK.getPaywall(placement = null, paywallId = "main_paywall_v1", experimentId = null)
```

### Get products for a paywall

The SDK returns `paywall.products` as an ordered list of product references. Use Play Billing's `queryProductDetails` to fetch the matching `ProductDetails` objects:

```kotlin
import com.android.billingclient.api.*

val productIds = paywall.products.map { it.productId }.distinct()
val params = QueryProductDetailsParams.newBuilder()
    .setProductList(productIds.map {
        QueryProductDetailsParams.Product.newBuilder()
            .setProductId(it)
            .setProductType(BillingClient.ProductType.SUBS)
            .build()
    })
    .build()
```

For a subscription that exposes more than one base plan / offer under the same product id, the backend can return the same `product_id` more than once with different `offer_token` values:

```json
[
  { "product_id": "com.example.pro.yearly", "offer_token": "annual-offer", "sort": 1 },
  { "product_id": "com.example.pro.yearly", "offer_token": "monthly-offer", "sort": 2 }
]
```

Render each `ProductRef` as its own paywall row, look up the shared `ProductDetails` by `productId`, and pass the row's `offerToken` into [`purchase`](#purchases).

---

## Purchases

Google Play Billing Library (`com.android.billingclient:billing-ktx`) APIs, wrapped as coroutines:

- `suspend fun MiaMoreSDK.purchase(activity: Activity, productId: String, offerToken: String? = null): PurchaseOutcome`
- `suspend fun MiaMoreSDK.restore(): List<PurchaseOutcome>`

The SDK establishes a single `BillingClient` connection (with its `PurchasesUpdatedListener`) from `configure()`, so purchases that complete or get acknowledged while the app is briefly backgrounded are still observed and linked. Apps should call `configure()` once at launch before opening any paywall.

Standard purchase:

```kotlin
import com.miamore.sdk.PurchaseOutcome
import com.miamore.sdk.purchase

val outcome = MiaMoreSDK.purchase(activity = this, productId = "com.example.pro.yearly")

when (outcome) {
    is PurchaseOutcome.Success -> {
        // unlock, then refresh getSubscriptionStatus()
    }
    PurchaseOutcome.Pending -> { /* e.g. pending cash payment */ }
    PurchaseOutcome.UserCancelled -> { /* no-op */ }
}
```

Purchasing a specific base plan / offer:

```kotlin
val outcome = MiaMoreSDK.purchase(
    activity = this,
    productId = ref.productId,
    offerToken = ref.offerToken,
)
```

Restoring purchases (e.g. on app start, or from a "Restore purchases" button):

```kotlin
import com.miamore.sdk.restore

val restored = MiaMoreSDK.restore()
```

### Acknowledgement

Play Billing requires every purchase to be acknowledged within 3 days or Google auto-refunds it. The SDK acknowledges every valid (`PURCHASED`) purchase it observes, whether from `purchase()`, `restore()`, or the background `PurchasesUpdatedListener` -- you do not need to call `BillingClient.acknowledgePurchase` yourself.

### Linking

After every purchase the SDK observes, it best-effort calls `link(purchaseToken, productId)` so the backend can resolve `getSubscriptionStatus()` by `customerUserId` later (see [Profile / Subscription Status](#profile--subscription-status)). You do not need to call `link` yourself in the common case.

---

## Funnels

Onboarding and paywalls made in the Grandioso Mafioso admin. Screens, texts, Google Play products and
A/B tests change there without an app release. Call `configure()` first, then show the view in an
`Activity`. Set the callbacks before `open`:

```kotlin
import com.miamore.sdk.MiaMoreFunnelView

setContentView(
    MiaMoreFunnelView(this).apply {
        fallback = { context -> YourPaywallView(context) }
        onClose = { result -> close(result.purchased) }
        open(url = "<address from the funnel's «Подключение» tab>", code = "<funnel code>")
    }
)
```

In Compose (the SDK itself does not depend on it):

```kotlin
@Composable
fun Funnel(url: String, code: String, onClose: (FunnelResult) -> Unit, fallback: @Composable () -> Unit) {
    var unavailable by remember { mutableStateOf(false) }
    if (unavailable) return fallback()

    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { context ->
            MiaMoreFunnelView(context).apply {
                this.onClose = onClose
                onUnavailable = { unavailable = true }
                open(url, code)
            }
        },
    )
}
```

- `fallback` is the app's own paywall. It is shown when the page or any Google Play price did not load
  within `timeoutMillis` (8 seconds by default), so the user never sees wrong prices or an empty screen.
  `onUnavailable` tells why.
- `result.purchased` says whether anything was bought or restored. Do not judge by `result.reason`:
  closing an extra offer after a purchase is `dismissed`.
- **Subscriptions only.** The backend cannot check one-time purchases of Google Play yet, so the SDK does
  not sell them. A funnel that can show a one-time product on Android gives way to `fallback` as a whole.
- Purchases go through the same code as `MiaMoreSDK.purchase`, so they are acknowledged and linked as
  usual. Of the offers of a base plan the user gets the free trial, or else the discount, they are
  eligible for.
- `onEvent` gets every step for the app's own analytics. The funnel already sends the Mixpanel events
  set in the admin, under the configured `customerUserId`.
- `requestPush` asks for push permission when a funnel screen offers it.
- The funnel opens only with the `apiKey` of the application it belongs to. Otherwise `fallback` is shown
  and `onUnavailable` gets `http_401`.
- The back button goes one screen back in the funnel; on the first screen it closes the funnel.
- The view keeps the page clear of the system bars and the keyboard, so do not add such padding around
  it. Its background is seen behind the bars.
- A view that leaves the window stops its funnel. If the `Activity` is recreated, e.g. on rotation, the
  funnel starts again: handle the change in `android:configChanges` or lock the orientation.

---

## Profile / Subscription Status

### Fetch subscription status from our backend (fast)

This is designed to be independent from any client-side purchase library.

Server endpoint: `GET /v1/sdk/subscriptionStatus`.

> Requires that the user is linked to a Play purchase (or, for Apple/web users on a shared account, to their respective identity).

SDK method:

```kotlin
import com.miamore.sdk.getSubscriptionStatus

val status = MiaMoreSDK.getSubscriptionStatus()
```

Returns `expiresAt`, `isActive`, `source`, `provider`, `currentSubscriptionStatus`, `customerEmail` (the payer email, or the email the user restored a purchase with; `null` when unknown), and (when the active entitlement happens to be an Apple one on a cross-platform account) `billingPlanType` / `commitment`.

**Current backend logic:** `isActive = expires_at > now`, except terminal/problem statuses such as billing retry, refund, or expiration are treated as inactive.

### Restoring a web purchase by email

A web-funnel buyer normally unlocks through the deep link that carries the provider customer id (`ctm_…`, `cus_…`)
used as `customerUserId`. If the deep link is lost (reinstall, another device), ask for the email they paid with:

```kotlin
val result = MiaMoreSDK.claimWebPurchase(email)
if (result.status.isActive) {
    // unlock premium
} else if (!result.found) {
    // "No purchase found for this email"
}
```

Server endpoint: `POST /v1/sdk/webClaim`. The email is saved on the profile even when nothing matches yet, so a purchase
whose webhook arrives later unlocks on the next `getSubscriptionStatus()`. It is not verified by design. A malformed
email throws `SDKError.HttpError(400, …invalid_email…)`.

### Linking user to a Play purchase

To resolve subscription status by `customerUserId`, the backend needs a mapping: `customerUserId -> Play purchase token`.

Server endpoint: `POST /v1/sdk/link`.

SDK helper method:

```kotlin
import com.miamore.sdk.link

MiaMoreSDK.link(purchaseToken = purchase.purchaseToken, productId = purchase.products.first())
```

`purchase()` and `restore()` already call this for you; call it directly only if you need to (re)link explicitly.

> **Backend note:** the Android-shaped `/v1/sdk/link` (accepting `obfuscatedAccountId` / `purchaseToken` / `productId`) is a new endpoint variant being rolled out alongside this SDK. Until it's live, `link()` calls may fail server-side (404/400) -- that failure is swallowed when triggered automatically from `purchase()`/`restore()`, and `getSubscriptionStatus()` simply keeps returning `not_linked` until the backend is ready.

---

## Attribution

Use attribution helpers to send third-party installation identifiers to the backend.

### AppsFlyer

```kotlin
import com.miamore.sdk.setAppsflyerIntegrationIdentifier

MiaMoreSDK.setAppsflyerIntegrationIdentifier(appsFlyerCustomerUserId)
```

### Firebase / Google Analytics

If the app uses Firebase Analytics, send the Firebase App Instance ID once on every app launch after:

1. Firebase has initialized (the default `FirebaseApp` is ready).
2. `MiaMoreSDK.configure(...)` has run.

Do this before any purchase flow, otherwise server-side subscription events cannot be attached to the Firebase installation.

```kotlin
import com.google.firebase.analytics.FirebaseAnalytics
import com.miamore.sdk.setFirebaseIntegrationIdentifier
import kotlinx.coroutines.tasks.await

val firebaseAppInstanceId = FirebaseAnalytics.getInstance(context).appInstanceId.await()
if (firebaseAppInstanceId != null) {
    MiaMoreSDK.setFirebaseIntegrationIdentifier(firebaseAppInstanceId)
}
```

The SDK intentionally does not depend on Firebase. The host app owns Firebase setup and passes the resulting App Instance ID into MiaMore.

- `setAppsflyerIntegrationIdentifier(appsflyerId)`
- `setFirebaseIntegrationIdentifier(firebaseAppInstanceId)`
- `updateAttribution(appsflyerId, firebaseAppInstanceId, payload)`

(Kotlin/JVM cannot overload two `suspend fun` taking a single `String` by argument label the way Swift can -- see [Differences from the iOS SDK](#differences-from-the-ios-sdk).)

---

## App opens

The SDK auto-tracks app opens (once per ~30 minutes) via `androidx.lifecycle:lifecycle-process`'s `ProcessLifecycleOwner`, starting from `configure()`. You normally don't need to call anything yourself, but a manual hook is available:

```kotlin
import com.miamore.sdk.trackAppOpen

MiaMoreSDK.trackAppOpen()
```

---

## Push notifications

MiaMore campaigns can send pushes to your users. The app owns Firebase Cloud Messaging (its
`FirebaseMessagingService` and the notification permission); the SDK only tells the backend where to
send pushes and which ones were opened. The Firebase service-account key of the app is set in the
MiaMore admin.

### Send the FCM token

On every launch, and whenever FCM issues a new token:

```kotlin
// After MiaMoreSDK.configure(...)
val token = FirebaseMessaging.getInstance().token.await()
val enabled = NotificationManagerCompat.from(context).areNotificationsEnabled()
MiaMoreSDK.setPushToken(token, enabled = enabled)

class MyMessagingService : FirebaseMessagingService() {
    override fun onNewToken(token: String) {
        scope.launch { runCatching { MiaMoreSDK.setPushToken(token) } }
    }
}
```

`enabled = false` tells the backend not to send pushes to this device.

### Report opened pushes

A tap on a push shown by the system opens your launcher activity with the push data as intent
extras:

```kotlin
override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    lifecycleScope.launch { runCatching { MiaMoreSDK.trackPushOpened(intent) } }
}

override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    lifecycleScope.launch { runCatching { MiaMoreSDK.trackPushOpened(intent) } }
}
```

If the app builds the notification itself from `RemoteMessage.data`, call
`MiaMoreSDK.trackPushOpened(data)` with that map when it is tapped. Pushes from other senders are
ignored (the call returns `false`). MiaMore pushes may also carry a `deeplink` string in the data.

- `setPushToken(token, enabled)`
- `trackPushOpened(intent)` / `trackPushOpened(data)` / `trackPushOpened(messageId)`

---

## Callbacks / Errors

The SDK uses Kotlin coroutines (`suspend fun`).

Errors are thrown as `MiaMoreSDK.SDKError`:

- `NotConfigured`
- `InvalidBaseUrl`
- `InvalidResponse`
- `HttpError(status, body)`

Purchase-specific errors are thrown as `PurchaseError`:

- `ProductNotFound`
- `BillingUnavailable`
- `NoOfferAvailable`
- `PurchaseAlreadyInProgress`
- `BillingClientError(responseCode, debugMessage)`

---

## Threads / Concurrency

`MiaMoreSDK.configure(...)` should be called once from your app's main thread (mirrors the Swift SDK's `@MainActor` requirement on `configure()`), since it touches `ProcessLifecycleOwner` and starts the Play Billing connection.

All other SDK entry points are `suspend fun` and safe to call from any coroutine context; they do their networking / Play Billing work off the main thread internally.

---

## Differences from the iOS SDK

These are intentional, not gaps to "catch up" later:

1. **Purchases require an `Activity`.** Play Billing's `launchBillingFlow` needs an `Activity` to attach its UI to, so `purchase()` is `purchase(activity, productId, offerToken)` instead of the iOS SDK's context-free `purchase(productId:)`. This is the one unavoidable shape difference between the two SDKs.

2. **No `billingPlanType` (up_front / monthly commitment) concept.** Apple's up-front-vs-12-month-commitment selector has no Play Billing equivalent. Play Billing's analog is an **offer token** identifying a base plan + offer (`ProductDetails.subscriptionOfferDetails[].offerToken`). `ProductRef.offerToken` (from the new `offer_token` JSON field) and `purchase(..., offerToken)` carry this instead of a typed enum -- if the backend hasn't started returning `offer_token` yet, it just decodes as `null` and `purchase()` falls back to the product's first available offer.

3. **`appAccountToken` -> `obfuscatedAccountId`.** Same purpose (a stable per-install UUID attached to purchases for linking), different Play Billing parameter name (`BillingFlowParams`'s `setObfuscatedAccountId(String)`, which takes `UUID.toString()`). Persisted in `SharedPreferences`, loaded-or-created-once, exactly like the iOS SDK persists `appAccountToken` in `UserDefaults`.

4. **Two-argument-label overloads become two names.** Swift's `setIntegrationIdentifier(appsflyerId:)` / `setIntegrationIdentifier(firebaseAppInstanceId:)` both erase to `(String) -> Unit` on the JVM and can't coexist as overloads, so they're `setAppsflyerIntegrationIdentifier` / `setFirebaseIntegrationIdentifier` here.

5. **Acknowledgement.** Play Billing purchases must be acknowledged within 3 days or they're auto-refunded; StoreKit has no equivalent step. The SDK handles this for you (see [Purchases](#purchases)).

---

## Code Examples

### Full example

```kotlin
import com.miamore.sdk.Environment
import com.miamore.sdk.MiaMoreSDK
import com.miamore.sdk.getPaywall

suspend fun boot(context: Context, customerUserId: String) {
    MiaMoreSDK.configure(
        context = context,
        baseUrl = "https://<your-sdk-service>",
        bundleId = context.packageName,
        apiKey = "<sdk_api_key>",
        customerUserId = customerUserId,
        environment = Environment.PROD,
    )

    try {
        val res = MiaMoreSDK.getPaywall(placement = "main")
        println("Paywall: ${res.paywall.paywallId}")
    } catch (e: Exception) {
        println("SDK error: $e")
    }
}
```

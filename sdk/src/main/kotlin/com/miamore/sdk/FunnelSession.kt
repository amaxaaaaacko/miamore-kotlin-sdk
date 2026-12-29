package com.miamore.sdk

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URLEncoder
import java.util.UUID

/** How a funnel ended. Mirrors `MiaMoreFunnelResult` in the Swift SDK. */
data class FunnelResult(
    /**
     * The user bought or restored something in this funnel. Not the same as [reason]: after a purchase
     * the funnel may show one more offer, and closing that one is `dismissed`.
     */
    val purchased: Boolean,
    /** `purchased`, `restored`, `dismissed`, `completed` or a reason named in the funnel. */
    val reason: String,
    /** Quiz answers by question id. A single choice is a list of one. */
    val answers: Map<String, List<String>>,
)

/** Something the user did in the funnel, for the app's own analytics. Mirrors `MiaMoreFunnelEvent`. */
data class FunnelEvent(
    /** `started`, `screen`, `answer`, `outcome`, `failed` or `closed`. */
    val type: String,
    /** The rest of the event, e.g. `screen`, `outcome`, `planId`. Several values are joined by commas. */
    val properties: Map<String, String>,
)

/**
 * One opened funnel without its web view: the app's side of the bridge and what the page may do.
 * Main thread only.
 *
 *   page -> app: `{ id, method, params }` as JSON text
 *   app -> page: `window.grandioso.reply(id, { ok, result | error })`
 */
internal class FunnelSession(
    private val page: HttpUrl,
    private val locale: String?,
    private val store: FunnelStore,
    private val app: App,
    private val scope: CoroutineScope,
) {
    enum class Phase { LOADING, READY, UNAVAILABLE, CLOSED }

    /** The view and the app behind it. */
    interface App {
        val canRequestPush: Boolean
        suspend fun requestPush(): Boolean
        fun runScript(script: String)
        fun openOutside(url: String)
        fun phaseChanged(phase: Phase)
        fun closed(result: FunnelResult)
        fun event(event: FunnelEvent)
        fun unavailable(reason: String)
    }

    private class BridgeError(message: String) : Exception(message)

    var phase = Phase.LOADING
        private set
    private var purchased = false
    private var selling = false
    private var crashedWhileSelling = false
    private var timer: Job? = null

    /** What the web view allows to use the bridge. */
    val origin: String = page.newBuilder().encodedPath("/").build().toString().trimEnd('/')

    fun startTimer(timeoutMillis: Long) {
        timer = scope.launch {
            delay(timeoutMillis)
            if (phase == Phase.LOADING) unavailable("timeout")
        }
    }

    /** Ids are only after the `#`: that part never leaves the phone. */
    fun address(accountId: UUID, customerUserId: String): String {
        val visitor = funnelVisitor(accountId)
        val about = listOfNotNull(
            "visitor" to visitor,
            "user" to customerUserId,
            locale?.let { "lang" to it },
            if (app.canRequestPush) "push" to "1" else null,
        ).joinToString("&") { (key, value) -> "$key=${encode(value)}" }
        val url = page.newBuilder()
            .addQueryParameter("platform", "android")
            .addQueryParameter("v", visitor.take(4))
            .build()
        return "$url#$about"
    }

    // Bridge

    fun received(text: String) {
        val call = runCatching { json.parseToJsonElement(text) as JsonObject }.getOrNull() ?: return
        val id = call.string("id") ?: return
        val method = call.string("method") ?: return
        val params = call["params"] as? JsonObject ?: JsonObject(emptyMap())

        scope.launch {
            val reply = try {
                val result = answer(method, params)
                buildJsonObject {
                    put("ok", true)
                    put("result", result)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val reason = e.message ?: e.javaClass.simpleName
                warn("funnel: $method failed ($reason)")
                buildJsonObject {
                    put("ok", false)
                    put("error", reason)
                }
            }
            app.runScript("window.grandioso && window.grandioso.reply(${JsonPrimitive(id)}, $reply);")
        }
    }

    private suspend fun answer(method: String, params: JsonObject): JsonElement {
        when (method) {
            "products" -> return JsonObject(store.products(decode(params["items"])))
            "purchase" -> {
                val status = sell { store.purchase(decode(params)) }
                return buildJsonObject { put("status", status.name.lowercase()) }
            }
            "restore" -> {
                val restored = store.restore()
                if (restored) purchased = true
                return buildJsonObject { put("restored", restored) }
            }
            "requestPush" -> {
                val granted = app.canRequestPush && app.requestPush()
                return buildJsonObject { put("granted", granted) }
            }
            "openUrl" -> {
                val url = params.string("url")?.takeIf(::isExternal) ?: throw BridgeError("unsupported_url")
                app.openOutside(url)
            }
            "ready" -> if (phase == Phase.LOADING) {
                timer?.cancel()
                move(Phase.READY)
            }
            "failed" -> unavailable(params.string("reason") ?: "failed")
            "close" -> close(
                reason = params.string("reason") ?: "dismissed",
                answers = (params["answers"] as? JsonObject).orEmpty().mapValues { strings(it.value) },
            )
            "event" -> app.event(
                FunnelEvent(
                    type = params.string("type").orEmpty(),
                    properties = (params - "type").mapValues { strings(it.value).joinToString(",") },
                )
            )
            // The page is newer than this SDK.
            else -> throw BridgeError("unsupported_method")
        }
        return JsonNull
    }

    private suspend fun sell(buy: suspend () -> FunnelPurchaseStatus): FunnelPurchaseStatus {
        selling = true
        try {
            return buy().also { if (it == FunnelPurchaseStatus.PURCHASED) purchased = true }
        } finally {
            selling = false
            if (crashedWhileSelling) crashed()
        }
    }

    private fun close(reason: String, answers: Map<String, List<String>>) {
        if (phase == Phase.UNAVAILABLE || phase == Phase.CLOSED) return
        timer?.cancel()
        move(Phase.CLOSED)
        app.closed(FunnelResult(purchased, reason, answers))
    }

    fun back() = app.runScript("window.grandioso && window.grandioso.back();")

    // What happens to the page

    fun unavailable(reason: String) {
        if (phase == Phase.UNAVAILABLE || phase == Phase.CLOSED) return
        warn("funnel is unavailable ($reason), showing the app's own screen")
        timer?.cancel()
        move(Phase.UNAVAILABLE)
        app.unavailable(reason)
    }

    fun loadFailed() {
        if (phase == Phase.LOADING) unavailable("network")
    }

    /** Whoever has just paid must not see a paywall again. */
    fun crashed() {
        when {
            // The system may take the page's memory while the Play sheet is open.
            selling -> crashedWhileSelling = true
            purchased -> close("purchased", emptyMap())
            else -> unavailable("crashed")
        }
    }

    /** Whether the web view itself goes there; other pages open outside the app. */
    fun navigates(url: String, isMainFrame: Boolean): Boolean {
        if (!isMainFrame || isPage(url)) return true
        if (isExternal(url)) app.openOutside(url)
        return false
    }

    fun isPage(url: String?): Boolean {
        val other = url?.toHttpUrlOrNull() ?: return false
        return other.scheme == page.scheme && other.host == page.host && other.port == page.port &&
            other.encodedPath == page.encodedPath
    }

    private fun move(to: Phase) {
        phase = to
        app.phaseChanged(to)
    }

    private fun warn(message: String) {
        val level = MiaMoreSDK.configuration?.logLevel ?: LogLevel.WARN
        if (level <= LogLevel.WARN) Log.w("MiaMore", message)
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }
        private val external = Regex("^(https?|mailto):.*", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

        /** Address of a funnel's page; `null` when [url] is not an http(s) address. */
        fun pageOf(url: String, code: String): HttpUrl? =
            url.toHttpUrlOrNull()?.newBuilder()?.query(null)?.fragment(null)
                ?.addPathSegment("a")?.addPathSegment(code)?.build()

        private fun isExternal(url: String) = external.matches(url)

        private fun encode(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

        private inline fun <reified T> decode(value: JsonElement?): T = try {
            json.decodeFromJsonElement<T>(value ?: JsonNull)
        } catch (_: IllegalArgumentException) {
            throw BridgeError("bad_request")
        }

        private fun JsonObject.string(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull

        private fun strings(value: JsonElement): List<String> =
            (value as? JsonArray ?: listOf(value)).map { (it as? JsonPrimitive)?.content ?: it.toString() }
    }
}

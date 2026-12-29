package com.miamore.sdk

import com.android.billingclient.api.ProductDetails
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class FunnelTest {

    private class FakeStore : FunnelStore {
        val bought = mutableListOf<FunnelProduct>()
        var status = CompletableDeferred(FunnelPurchaseStatus.PURCHASED)
        var error: Exception? = null

        override suspend fun products(items: List<FunnelProduct>) =
            items.associate { it.planId to buildJsonObject { put("displayPrice", "$4.99 \"wk\"") } }

        override suspend fun purchase(item: FunnelProduct): FunnelPurchaseStatus {
            error?.let { throw it }
            bought += item
            return status.await()
        }

        override suspend fun restore() = false
    }

    /** Everything a funnel told the app. */
    private class Heard(var push: Boolean? = null) : FunnelSession.App {
        val scripts = mutableListOf<String>()
        val results = mutableListOf<FunnelResult>()
        val events = mutableListOf<FunnelEvent>()
        val unavailable = mutableListOf<String>()
        val opened = mutableListOf<String>()

        override val canRequestPush get() = push != null
        override suspend fun requestPush() = push!!
        override fun runScript(script: String) { scripts += script }
        override fun openOutside(url: String) { opened += url }
        override fun phaseChanged(phase: FunnelSession.Phase) = Unit
        override fun closed(result: FunnelResult) { results += result }
        override fun event(event: FunnelEvent) { events += event }
        override fun unavailable(reason: String) { unavailable += reason }
    }

    private val store = FakeStore()
    private val heard = Heard()
    private val accountId = UUID.fromString("6F1C2D3E-4B5A-4678-9ABC-DEF012345678")
    private val weekly = """{"planId":"weekly","productId":"app.pro","basePlanId":"weekly","kind":"subscription"}"""

    private fun TestScope.session(locale: String? = null) = FunnelSession(
        FunnelSession.pageOf("https://edge.test/", "main")!!, locale, store, heard, backgroundScope,
    )

    private fun test(body: suspend TestScope.() -> Unit) = runTest(UnconfinedTestDispatcher(), testBody = body)

    /** Calls the app as the page does and returns the answer. */
    private fun FunnelSession.ask(method: String, params: String = "{}"): String {
        received("""{"id":"g1","method":"$method","params":$params}""")
        return heard.scripts.last()
            .removePrefix("window.grandioso && window.grandioso.reply(\"g1\", ").removeSuffix(");")
    }

    @Test
    fun `the visitor id is the same as in the other SDKs`() {
        assertEquals("9ed0e5b1-03e8-40c8-8d73-3a568a0dd32a", funnelVisitor(accountId))
    }

    @Test
    fun `ids of the person are only after the hash`() = test {
        assertEquals(
            "https://edge.test/a/main?platform=android&v=9ed0" +
                "#visitor=9ed0e5b1-03e8-40c8-8d73-3a568a0dd32a&user=user%201%26x%3D2&lang=de",
            session("de").address(accountId, "user 1&x=2"),
        )
        heard.push = true
        assertTrue(session().address(accountId, "u").endsWith("&user=u&push=1"))
    }

    @Test
    fun `answers the page and tells how it ended`() = test {
        val session = session()

        assertEquals(
            """{"ok":true,"result":{"weekly":{"displayPrice":"$4.99 \"wk\""}}}""",
            session.ask("products", """{"items":[$weekly]}"""),
        )
        assertEquals("""{"ok":true,"result":null}""", session.ask("ready", """{"protocol":1}"""))
        assertEquals(FunnelSession.Phase.READY, session.phase)
        assertEquals("""{"ok":true,"result":{"status":"purchased"}}""", session.ask("purchase", weekly))
        assertEquals(listOf(FunnelProduct("weekly", "app.pro", "weekly", "subscription")), store.bought)
        assertEquals("""{"ok":true,"result":{"restored":false}}""", session.ask("restore"))
        assertEquals("""{"ok":false,"error":"unsupported_method"}""", session.ask("from_the_future"))
        assertEquals("""{"ok":false,"error":"bad_request"}""", session.ask("purchase"))

        session.ask("event", """{"type":"answer","key":"goals","value":["a","b"]}""")
        assertEquals(listOf(FunnelEvent("answer", mapOf("key" to "goals", "value" to "a,b"))), heard.events)

        session.ask("close", """{"reason":"dismissed","answers":{"goal":"x","many":["a","b"]}}""")
        assertEquals(
            listOf(FunnelResult(true, "dismissed", mapOf("goal" to listOf("x"), "many" to listOf("a", "b")))),
            heard.results,
        )
    }

    @Test
    fun `what is not a call is ignored`() = test {
        val session = session()
        listOf("", "nope", "[]", "{}", """{"id":"g1"}""", """{"id":{},"method":"close"}""").forEach(session::received)
        assertTrue(heard.scripts.isEmpty())
    }

    @Test
    fun `cancelled, pending and failed purchases are not purchases`() = test {
        val session = session()
        store.status = CompletableDeferred(FunnelPurchaseStatus.CANCELLED)
        assertEquals("""{"ok":true,"result":{"status":"cancelled"}}""", session.ask("purchase", weekly))
        store.status = CompletableDeferred(FunnelPurchaseStatus.PENDING)
        assertEquals("""{"ok":true,"result":{"status":"pending"}}""", session.ask("purchase", weekly))
        store.error = PurchaseError.BillingClientError(6, null)
        assertEquals("""{"ok":false,"error":"Play Billing error 6"}""", session.ask("purchase", weekly))

        session.ask("close", """{"reason":"dismissed","answers":{}}""")
        assertFalse(heard.results.single().purchased)
    }

    @Test
    fun `push permission is asked only when the app can`() = test {
        assertEquals("""{"ok":true,"result":{"granted":false}}""", session().ask("requestPush"))
        heard.push = true
        assertEquals("""{"ok":true,"result":{"granted":true}}""", session().ask("requestPush"))
    }

    @Test
    fun `a crash after a purchase does not bring the paywall back`() = test {
        val session = session()
        session.ask("purchase", weekly)
        session.crashed()
        assertEquals(listOf(FunnelResult(true, "purchased", emptyMap())), heard.results)
        assertTrue(heard.unavailable.isEmpty())
    }

    @Test
    fun `a crash during a purchase waits for how it ends`() = test {
        for (status in listOf(FunnelPurchaseStatus.PURCHASED, FunnelPurchaseStatus.CANCELLED)) {
            store.status = CompletableDeferred()
            val session = session()
            session.received("""{"id":"g1","method":"purchase","params":$weekly}""")
            session.crashed()
            assertEquals(FunnelSession.Phase.LOADING, session.phase)
            store.status.complete(status)
        }
        assertEquals(listOf(true), heard.results.map { it.purchased })
        assertEquals(listOf("crashed"), heard.unavailable)
    }

    @Test
    fun `other addresses open outside the app`() = test {
        val session = session()

        assertTrue(session.navigates("https://edge.test/a/main?platform=android#x", isMainFrame = true))
        assertTrue(session.navigates("https://video.test/embed", isMainFrame = false))
        assertTrue(heard.opened.isEmpty())

        val outside = listOf("https://example.com/away", "https://edge.test/a/other", "mailto:a@b.test")
        outside.forEach { assertFalse(session.navigates(it, isMainFrame = true)) }
        assertEquals(outside, heard.opened)

        val never = listOf("intent://x#Intent;end", "file:///data/x", "javascript:alert(1)", "tel:911", "content://x")
        never.forEach { assertFalse(session.navigates(it, isMainFrame = true)) }
        assertEquals("""{"ok":false,"error":"unsupported_url"}""", session.ask("openUrl", """{"url":"tel:911"}"""))
        assertEquals(outside, heard.opened)

        session.ask("openUrl", """{"url":"https://example.com/terms"}""")
        assertEquals("https://example.com/terms", heard.opened.last())
    }

    @Test
    fun `only the funnel's own page is the page`() = test {
        val session = session()
        assertEquals("https://edge.test", session.origin)
        assertTrue(session.isPage("https://edge.test/a/main?v=1#user=u"))
        listOf(
            null, "about:blank", "http://edge.test/a/main", "https://edge.test:444/a/main",
            "https://edge.test.evil.test/a/main", "https://edge.test@evil.test/a/main", "https://edge.test/a/main/x",
        ).forEach { assertFalse("$it", session.isPage(it)) }
        assertNull(FunnelSession.pageOf("edge.test", "main"))
    }

    @Test
    fun `a page without prices gives way to the app's own screen`() = test {
        val session = session()
        session.ask("failed", """{"reason":"no_products: weekly"}""")
        session.unavailable("timeout")
        session.ask("close", """{"reason":"dismissed","answers":{}}""")
        assertEquals(listOf("no_products: weekly"), heard.unavailable)
        assertTrue(heard.results.isEmpty())
    }

    @Test
    fun `a page that is not ready in time gives way to the app's own screen`() = test {
        val slow = session().also { it.startTimer(500) }
        advanceTimeBy(501)
        assertEquals(FunnelSession.Phase.UNAVAILABLE, slow.phase)
        assertEquals(listOf("timeout"), heard.unavailable)

        val ready = session().also { it.startTimer(500) }
        ready.ask("ready")
        advanceTimeBy(501)
        ready.loadFailed()
        assertEquals(FunnelSession.Phase.READY, ready.phase)
    }

    // Google Play products

    private fun phase(price: String, micros: Long, period: String, cycles: Int, mode: Int) =
        """{"formattedPrice":"$price","priceAmountMicros":$micros,"priceCurrencyCode":"USD",
           "billingPeriod":"$period","billingCycleCount":$cycles,"recurrenceMode":$mode}"""

    private fun offer(basePlan: String, id: String?, vararg phases: String) =
        """{"basePlanId":"$basePlan",${id?.let { "\"offerId\":\"$it\"," }.orEmpty()}"offerIdToken":"$basePlan/$id",
           "pricingPhases":[${phases.joinToString()}],"offerTags":[]}"""

    /** As Play itself sends it: the class has no public constructor. */
    private fun product(vararg offers: String): ProductDetails =
        ProductDetails::class.java.getDeclaredConstructor(String::class.java).apply { isAccessible = true }.newInstance(
            """{"productId":"app.pro","type":"subs","title":"Pro","name":"Pro","description":"",
               "skuDetailsToken":"t","subscriptionOfferDetails":[${offers.joinToString()}]}"""
        )

    private val pro = product(
        offer("weekly", null, phase("$4.99", 4_990_000, "P1W", 0, 1)),
        offer("yearly", "half", phase("$19.99", 19_990_000, "P1Y", 1, 2), phase("$39.99", 39_990_000, "P1Y", 0, 1)),
        offer("yearly", "trial", phase("Free", 0, "P1W", 1, 2), phase("$39.99", 39_990_000, "P1Y", 0, 1)),
        offer("yearly", null, phase("$39.99", 39_990_000, "P1Y", 0, 1)),
        offer("monthly", "intro", phase("$0.99", 990_000, "P1M", 3, 2), phase("$9.99", 9_990_000, "P1M", 0, 1)),
    )

    private fun described(basePlan: String?): String = PlayFunnelStore.describe(pro, basePlan).toString()

    @Test
    fun `the page gets the price of its base plan and the best offer`() {
        assertEquals(
            """{"displayPrice":"$4.99","price":4.99,"currency":"USD","period":{"unit":"week","value":1}}""",
            described("weekly"),
        )
        assertEquals(
            """{"displayPrice":"$39.99","price":39.99,"currency":"USD","period":{"unit":"year","value":1},""" +
                """"intro":{"kind":"free_trial","period":{"unit":"week","value":1},"displayPrice":"Free","cycles":1}}""",
            described("yearly"),
        )
        assertTrue(
            described("monthly").endsWith(
                """"intro":{"kind":"pay_as_you_go","period":{"unit":"month","value":1},"displayPrice":"$0.99","cycles":3}}"""
            )
        )
        assertNull(PlayFunnelStore.describe(pro, "gone"))
        assertEquals("yearly/trial", PlayFunnelStore.offerOf(pro, "yearly")?.offerToken)
        assertNull(PlayFunnelStore.offerOf(pro, "gone"))
    }

    @Test
    fun `one-time products are not sold`() = test {
        val coins = FunnelProduct("coins", "app.coins", kind = "consumable")
        assertEquals(emptyMap<String, JsonObject>(), PlayFunnelStore { null }.products(listOf(coins)))
    }

    @Test
    fun `periods of Google Play`() {
        assertEquals("""{"unit":"day","value":9}""", funnelPeriod("P1W2D").toString())
        assertEquals("""{"unit":"month","value":14}""", funnelPeriod("P1Y2M").toString())
        assertNull(funnelPeriod("P0D"))
        assertNull(funnelPeriod("P"))
        assertNull(funnelPeriod("PT1H"))
    }
}

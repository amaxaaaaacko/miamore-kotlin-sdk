package com.miamore.sdk

import android.app.Activity
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class FunnelTestActivity : Activity() {
    lateinit var funnel: MiaMoreFunnelView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        funnel = MiaMoreFunnelView(this)
        setContentView(funnel)
    }
}

/** The real WebView with a page served on the device and a fake store. */
@RunWith(AndroidJUnit4::class)
class FunnelViewTest {

    private class FakeStore : FunnelStore {
        val bought = mutableListOf<FunnelProduct>()
        override suspend fun products(items: List<FunnelProduct>) =
            items.associate { it.planId to buildJsonObject { put("displayPrice", "$4.99 \"wk\"\u2028") } }

        override suspend fun purchase(item: FunnelProduct): FunnelPurchaseStatus {
            bought += item
            return FunnelPurchaseStatus.PURCHASED
        }

        override suspend fun restore() = false
    }

    /** The same bridge as the real page has: `ask` puts the app's answer into `window.answer`. */
    private val bridge = """
        <script>
        const waiting = {}; let last = 0; window.backs = 0;
        window.grandioso = { reply: (id, r) => waiting[id](r), back: () => { window.backs++; } };
        window.ask = (method, params = {}) => {
          const id = 'g' + ++last; window.answer = null;
          waiting[id] = (r) => { window.answer = JSON.stringify(r); };
          GrandiosoAndroid.postMessage(JSON.stringify({ id, method, params }));
        };
        </script>
    """

    private val server = MockWebServer()
    private val other = MockWebServer()
    private val store = FakeStore()
    private val results = mutableListOf<FunnelResult>()
    private val events = mutableListOf<FunnelEvent>()
    private val unavailable = mutableListOf<String>()
    private val opened = mutableListOf<String>()
    private lateinit var activity: ActivityScenario<FunnelTestActivity>

    @Before
    fun setUp() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            MiaMoreSDK.configure(
                context = InstrumentationRegistry.getInstrumentation().targetContext,
                baseUrl = "http://localhost:9",
                bundleId = "b",
                apiKey = "k",
                customerUserId = "user 1",
            )
        }
        activity = ActivityScenario.launch(FunnelTestActivity::class.java)
    }

    @After
    fun tearDown() {
        activity.close()
        server.shutdown()
        other.shutdown()
    }

    private fun MockWebServer.serve(html: String, status: Int = 200) {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) =
                MockResponse().setResponseCode(status).setHeader("Content-Type", "text/html").setBody(html)
        }
    }

    private fun open(url: String = server.url("/").toString(), timeoutMillis: Long = 20_000) = onView {
        it.store = store
        it.openOutside = { url -> opened += url }
        it.onClose = { result -> results += result }
        it.onEvent = { event -> events += event }
        it.onUnavailable = { reason -> unavailable += reason }
        it.fallback = { context -> TextView(context).apply { text = "own paywall" } }
        it.open(url, "main", timeoutMillis = timeoutMillis)
    }

    private fun <T> onView(block: (MiaMoreFunnelView) -> T): T {
        var out: Result<T>? = null
        activity.onActivity { out = runCatching { block(it.funnel) } }
        return out!!.getOrThrow()
    }

    private fun js(script: String): String {
        val done = CountDownLatch(1)
        var out = "null"
        onView { it.webView!!.evaluateJavascript(script) { value -> out = value; done.countDown() } }
        assertTrue("no answer to $script", done.await(10, TimeUnit.SECONDS))
        return out
    }

    private fun wait(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!condition()) {
            assertTrue("timed out: $what", System.currentTimeMillis() < deadline)
            Thread.sleep(20)
        }
    }

    /** A real tap: a script may not open windows by itself. */
    private fun tapTheMiddle() {
        val (x, y) = onView {
            val at = IntArray(2).also(it::getLocationOnScreen)
            at[0] + it.width / 2f to at[1] + it.height / 2f
        }
        // The new page content needs a frame to become touchable.
        Thread.sleep(500)
        val down = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
            InstrumentationRegistry.getInstrumentation().sendPointerSync(event)
            event.recycle()
        }
    }

    private fun waitForPage() = wait("page") { js("typeof window.ask") == "\"function\"" }

    private fun ask(call: String): String {
        js("window.ask($call)")
        wait("answer to $call") { js("window.answer") != "null" }
        return js("window.answer").trim('"').replace("\\\"", "\"").replace("\\\\", "\\")
    }

    @Test
    fun opensThePageSellsAndCloses() {
        server.serve(bridge)
        open()
        waitForPage()

        val request = server.takeRequest()
        assertEquals("Bearer k", request.getHeader("Authorization"))
        val path = request.path!!
        assertTrue(path, Regex("/a/main\\?platform=android&v=[0-9a-f]{4}").matches(path))
        assertTrue(js("location.hash").contains("&user=user%201"))

        val item = "{ planId: 'weekly', productId: 'app.pro', basePlanId: 'weekly', kind: 'subscription' }"
        assertTrue(ask("'products', { items: [$item] }").contains("displayPrice"))
        ask("'ready', { protocol: 1 }")
        assertEquals(FunnelSession.Phase.READY, onView { it.session!!.phase })
        assertEquals("the spinner is gone", 1, onView { it.childCount })
        assertEquals("""{"ok":true,"result":{"status":"purchased"}}""", ask("'purchase', $item"))
        assertEquals(listOf(FunnelProduct("weekly", "app.pro", "weekly", "subscription")), store.bought)
        ask("'event', { type: 'screen', screen: 'hello' }")
        assertEquals(listOf(FunnelEvent("screen", mapOf("screen" to "hello"))), events)
        ask("'close', { reason: 'dismissed', answers: { goal: 'x' } }")
        assertEquals(listOf(FunnelResult(true, "dismissed", mapOf("goal" to listOf("x")))), results)
    }

    @Test
    fun theBackButtonGoesToTheFunnel() {
        server.serve(bridge)
        open()
        waitForPage()
        ask("'ready'")

        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        wait("back") { js("window.backs") == "1" }
    }

    @Test
    fun otherPagesOpenOutsideAndGetNoBridge() {
        other.serve("<script>parent.postMessage(typeof GrandiosoAndroid, '*')</script>")
        // A frame of our own origin has the object, and still may not sell.
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setHeader("Content-Type", "text/html").setBody(
                if (request.path!!.startsWith("/a/main")) {
                    bridge + "<script>window.frames_ = []; onmessage = (e) => frames_.push(e.data)</script>" +
                        "<iframe src='${other.url("/frame")}'></iframe><iframe src='/same'></iframe>"
                } else {
                    "<script>GrandiosoAndroid.postMessage(JSON.stringify({ id: 'x', method: 'purchase', params: " +
                        "{ planId: 'p', productId: 'p' } })); parent.postMessage('asked', '*')</script>"
                }
            )
        }
        open()
        waitForPage()
        wait("both frames") { js("frames_.length") == "2" }
        assertEquals("\"asked,undefined\"", js("frames_.sort().join()"))

        js("location.href = 'https://example.com/away'")
        wait("link") { opened.size == 1 }
        js("document.body.innerHTML = '<a href=/privacy target=_blank style=\"position:fixed;inset:0;background:red\">x</a>'")
        tapTheMiddle()
        wait("own link") { opened.size == 2 }
        assertEquals(listOf("https://example.com/away", server.url("/privacy").toString()), opened)
        assertTrue(onView { it.webView!!.url!! }.contains("/a/main?"))
        assertTrue(store.bought.isEmpty())
    }

    @Test
    fun thePageIsNotUnderTheSystemBars() {
        server.serve(bridge)
        open()
        waitForPage()
        wait("insets") {
            onView {
                val at = IntArray(2).also(it.webView!!::getLocationOnScreen)
                val bars = WindowInsetsCompat.toWindowInsetsCompat(it.rootWindowInsets).getInsets(WindowInsetsCompat.Type.systemBars())
                bars.top > 0 && at[1] >= bars.top && at[1] + it.webView!!.height <= it.rootView.height - bars.bottom
            }
        }
    }

    @Test
    fun filesOfThePhoneAreClosed() {
        server.serve(bridge)
        open()
        waitForPage()
        onView {
            val settings = it.webView!!.settings
            assertFalse(settings.allowFileAccess)
            assertFalse(settings.allowContentAccess)
        }
    }

    private fun assertFallback(reason: String) {
        wait(reason) { unavailable.isNotEmpty() }
        assertEquals(listOf(reason), unavailable)
        onView {
            assertNull(it.webView)
            assertEquals("own paywall", (it.getChildAt(0) as TextView).text)
            assertEquals(View.VISIBLE, it.getChildAt(0).visibility)
        }
        assertTrue(results.isEmpty())
    }

    @Test
    fun aMissingFunnelGivesWayToTheAppsOwnScreen() {
        server.serve("{}", status = 404)
        open()
        assertFallback("http_404")
    }

    @Test
    fun aPageWithoutPricesGivesWayToTheAppsOwnScreen() {
        server.serve(bridge)
        open()
        waitForPage()
        js("window.ask('failed', { reason: 'no_products: weekly' })")
        assertFallback("no_products: weekly")
    }

    @Test
    fun aPageThatNeverGetsReadyGivesWayToTheAppsOwnScreen() {
        server.serve("<p>stuck</p>")
        open(timeoutMillis = 500)
        assertFallback("timeout")
    }

    @Test
    fun noConnectionGivesWayToTheAppsOwnScreen() {
        open(url = "http://localhost:9")
        assertFallback("network")
    }

    @Test
    fun aCrashGivesWayToTheAppsOwnScreen() {
        server.serve(bridge)
        open()
        waitForPage()
        onView { it.webView!!.loadUrl("chrome://crash") }
        assertFallback("crashed")
    }

    @Test
    fun aCrashAfterAPurchaseDoesNotBringThePaywallBack() {
        server.serve(bridge)
        open()
        waitForPage()
        ask("'purchase', { planId: 'weekly', productId: 'app.pro' }")
        onView { it.webView!!.loadUrl("chrome://crash") }
        wait("close") { results.isNotEmpty() }
        assertEquals(listOf(FunnelResult(true, "purchased", emptyMap())), results)
        assertTrue(unavailable.isEmpty())
    }

    @Test
    fun leavingTheWindowStopsTheFunnel() {
        server.serve(bridge)
        open()
        waitForPage()
        activity.onActivity {
            val funnel = it.funnel
            it.setContentView(View(it))
            assertNull(funnel.webView)
            assertNull(funnel.session)
        }
    }
}

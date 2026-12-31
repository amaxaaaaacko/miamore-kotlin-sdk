package com.miamore.sdk

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.AndroidRuntimeException
import android.util.AttributeSet
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.annotation.RequiresApi
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/**
 * A funnel from the Grandioso Mafioso admin. Screens, texts, products and tests change there without
 * an app release. Call [MiaMoreSDK.configure] first, set the callbacks, then [open].
 *
 * Mirrors `MiaMoreFunnelView` in the Swift SDK. Must live in an [Activity]: Play Billing needs one.
 * A view shows one funnel and stops for good when it leaves the window.
 */
class MiaMoreFunnelView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    /** The funnel is over; close the screen. */
    var onClose: (FunnelResult) -> Unit = {}

    /** Every step of the user, for the app's own analytics. */
    var onEvent: (FunnelEvent) -> Unit = {}

    /** The funnel or a store price did not load in time, and why. [fallback] is shown by then. */
    var onUnavailable: (String) -> Unit = {}

    /** Asks for push permission. Without it, push screens go on without asking. */
    var requestPush: (suspend () -> Boolean)? = null

    /** The app's own paywall, shown in this view instead of a funnel that is not available. */
    var fallback: ((Context) -> View)? = null

    internal var store: FunnelStore = PlayFunnelStore { activityOf(context) }
    internal var openOutside: (String) -> Unit = ::openInOtherApp
    internal var session: FunnelSession? = null
        private set
    internal var webView: WebView? = null
        private set

    private var scope: CoroutineScope? = null
    private var backGesture: BackGesture? = null

    /**
     * @param url Funnel service address from the funnel's "Подключение" tab.
     * @param code Funnel code from the same tab.
     * @param locale Preferred language, e.g. `de`. Default: the phone's.
     * @param timeoutMillis How long to wait for the first screen before [fallback].
     */
    @JvmOverloads
    fun open(url: String, code: String, locale: String? = null, timeoutMillis: Long = 8_000) {
        stop()
        removeAllViews()

        val page = FunnelSession.pageOf(url, code) ?: return showFallback("invalid_url")
        val cfg = MiaMoreSDK.configuration ?: return showFallback("not_configured")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { scope = it }
        val session = FunnelSession(page, locale, store, Host(), scope).also { session = it }
        val web = try {
            webViewFor(session)
        } catch (_: AndroidRuntimeException) {
            // The phone has no WebView, or it is being updated right now.
            null
        } ?: return session.unavailable("no_webview")

        webView = web
        requestApplyInsets()
        addView(web, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(
            ProgressBar(context),
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER),
        )
        session.startTimer(timeoutMillis)
        // The service gives a funnel only to builds with an SDK key of the same application.
        web.loadUrl(
            session.address(cfg.obfuscatedAccountId, cfg.customerUserId),
            mapOf("Authorization" to "Bearer ${cfg.apiKey}"),
        )
    }

    /** `null` when this WebView cannot tell the funnel's own page from others (Chrome before 2020). */
    @SuppressLint("SetJavaScriptEnabled")
    private fun webViewFor(session: FunnelSession): WebView? {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return null

        val web = WebView(context)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            textZoom = 100
            allowFileAccess = false
            allowContentAccess = false
            setNeedInitialFocus(false)
        }
        // The page paints its own background.
        web.setBackgroundColor(Color.TRANSPARENT)
        web.overScrollMode = OVER_SCROLL_NEVER
        web.webViewClient = Client(session)
        // Only our own page may ask to buy something: not a frame in it, not another site.
        WebViewCompat.addWebMessageListener(web, "GrandiosoAndroid", setOf(session.origin)) { view, message, _, isMainFrame, _ ->
            if (isMainFrame && session.isPage(view.url)) message.data?.let(session::received)
        }
        return web
    }

    private fun showFallback(reason: String) {
        dropWebView()
        requestApplyInsets()
        fallback?.let {
            addView(it(context), LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }
        onUnavailable(reason)
    }

    private fun dropWebView() {
        removeAllViews()
        val web = webView ?: return
        webView = null
        web.stopLoading()
        // Not right here: this may be a call from the web view itself.
        Handler(Looper.getMainLooper()).post(web::destroy)
    }

    private fun stop() {
        updateBackGesture(false)
        scope?.cancel()
        scope = null
        session = null
        if (webView != null) dropWebView()
    }

    /**
     * Android 15 draws apps under the system bars, and most WebViews do not tell the page about them or
     * about the keyboard. A fallback gets the insets as they are.
     */
    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        if (webView == null) {
            setPadding(0, 0, 0, 0)
            return super.onApplyWindowInsets(insets)
        }
        val taken = WindowInsetsCompat.toWindowInsetsCompat(insets, this).getInsets(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or
                WindowInsetsCompat.Type.ime()
        )
        setPadding(taken.left, taken.top, taken.right, taken.bottom)
        return WindowInsetsCompat.CONSUMED.toWindowInsets() ?: insets
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateBackGesture(session?.phase == FunnelSession.Phase.READY)
    }

    override fun onDetachedFromWindow() {
        stop()
        super.onDetachedFromWindow()
    }

    // The phone's back button is one screen back in the funnel; on the first one the funnel closes.

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val session = session
        if (event.keyCode != KeyEvent.KEYCODE_BACK || session?.phase != FunnelSession.Phase.READY) {
            return super.dispatchKeyEvent(event)
        }
        if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) session.back()
        return true
    }

    private fun updateBackGesture(on: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        backGesture?.remove()
        backGesture = if (on) findOnBackInvokedDispatcher()?.let { BackGesture(it) { session?.back() } } else null
    }

    /** Apps with `enableOnBackInvokedCallback` get no back key. */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private class BackGesture(private val dispatcher: OnBackInvokedDispatcher, onBack: () -> Unit) {
        private val callback = OnBackInvokedCallback(onBack)

        init {
            dispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
        }

        fun remove() = dispatcher.unregisterOnBackInvokedCallback(callback)
    }

    private inner class Host : FunnelSession.App {
        override val canRequestPush get() = requestPush != null
        override suspend fun requestPush() = this@MiaMoreFunnelView.requestPush?.invoke() ?: false
        override fun runScript(script: String) {
            webView?.evaluateJavascript(script, null)
        }

        override fun openOutside(url: String) = this@MiaMoreFunnelView.openOutside(url)
        override fun phaseChanged(phase: FunnelSession.Phase) {
            val ready = phase == FunnelSession.Phase.READY
            if (ready) {
                // The spinner goes; the back key comes only to a view in focus.
                webView?.let { web ->
                    (childCount - 1 downTo 0).map(::getChildAt).filter { it !== web }.forEach(::removeView)
                    web.requestFocus()
                }
            }
            updateBackGesture(ready)
        }

        override fun closed(result: FunnelResult) = onClose(result)
        override fun event(event: FunnelEvent) = onEvent(event)
        override fun unavailable(reason: String) = showFallback(reason)
    }

    private inner class Client(private val session: FunnelSession) : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
            !session.navigates(request.url.toString(), request.isForMainFrame)

        // Android 5 and 6 know only this one.
        @Deprecated("Deprecated in Java")
        override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean =
            !session.navigates(url, isMainFrame = true)

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
            if (request.isForMainFrame) session.unavailable("http_${response.statusCode}")
        }

        // The newer variant calls this one, only for the page itself.
        @Deprecated("Deprecated in Java")
        override fun onReceivedError(view: WebView, code: Int, description: String?, url: String?) =
            session.loadFailed()

        @RequiresApi(Build.VERSION_CODES.O)
        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            if (view === webView) dropWebView()
            session.crashed()
            return true
        }
    }

    private fun openInOtherApp(url: String) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            // Nothing on this phone opens it.
        }
    }

    private companion object {
        fun activityOf(context: Context): Activity? =
            generateSequence(context) { (it as? ContextWrapper)?.baseContext }
                .firstNotNullOfOrNull { it as? Activity }
    }
}

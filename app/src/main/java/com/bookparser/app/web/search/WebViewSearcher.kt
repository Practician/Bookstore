package com.bookparser.app.web.search

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.bookparser.app.AppLogger
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import kotlin.coroutines.resume

class WebViewSearcher(private val context: Context) {

    // Храним сессии раздельно по хосту, чтобы параллельный поиск на Anna's/Librain
    // не уничтожал пройденную антибот-сессию Z-Library.
    private val retainedWebViews = LinkedHashMap<String, WebView>()

    companion object {
        private const val TAG = "WV_FETCH"
        private const val MAX_RETAINED_SESSIONS = 3
        private var INSTANCE: WebViewSearcher? = null

        fun browserUserAgent(context: Context): String =
            WebSettings.getDefaultUserAgent(context)
                .replace("; wv", "")
                .replace("Version/4.0 ", "")

        fun init(context: Context) {
            if (INSTANCE == null) {
                INSTANCE = WebViewSearcher(context.applicationContext)
            }
        }

        fun get(): WebViewSearcher = INSTANCE
            ?: throw IllegalStateException("WebViewSearcher not initialized. Call init(context) first.")
    }

    fun takeSessionWebView(url: String): WebView? {
        check(Looper.myLooper() == Looper.getMainLooper())
        val requestedHost = android.net.Uri.parse(url).host ?: return null
        val wv = retainedWebViews.remove(requestedHost) ?: return null
        (wv.parent as? android.view.ViewGroup)?.removeView(wv)
        AppLogger.i(TAG, "Reusing search WebView for $url")
        return wv
    }

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun fetchHtml(
        url: String,
        waitForStableMs: Long = 5000,
        timeoutMs: Long = 30000
    ): String? {
        AppLogger.i(TAG, "Fetching: $url")
        val targetHost = android.net.Uri.parse(url).host.orEmpty()
        val isZLibrary = targetHost.contains("z-lib") || targetHost.contains("z-library")

        return suspendCancellableCoroutine { cont ->
            val mainHandler = Handler(Looper.getMainLooper())
            var webView: WebView? = null
            var stableTimer: Runnable? = null
            var domPoll: Runnable? = null
            var extractionStarted = false
            val startTime = System.currentTimeMillis()
            var timeoutRunnable: Runnable? = null

            fun cleanup() {
                timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                stableTimer?.let { mainHandler.removeCallbacks(it) }
                domPoll?.let { mainHandler.removeCallbacks(it) }
                try { webView?.destroy() } catch (_: Exception) {}
                webView = null
            }

            fun retainForViewer(wv: WebView, loadedUrl: String?) {
                timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                stableTimer?.let { mainHandler.removeCallbacks(it) }
                domPoll?.let { mainHandler.removeCallbacks(it) }

                val host = loadedUrl?.let { android.net.Uri.parse(it).host } ?: targetHost
                if (isZLibrary && host.isNotBlank()) {
                    retainedWebViews.remove(host)?.let { old ->
                        if (old !== wv) try { old.destroy() } catch (_: Exception) {}
                    }
                    while (retainedWebViews.size >= MAX_RETAINED_SESSIONS) {
                        val oldestKey = retainedWebViews.keys.firstOrNull() ?: break
                        retainedWebViews.remove(oldestKey)?.let { old ->
                            try { old.destroy() } catch (_: Exception) {}
                        }
                    }
                    retainedWebViews[host] = wv
                    webView = null
                    AppLogger.i(TAG, "Retained WebView session for $host")
                } else {
                    try { wv.destroy() } catch (_: Exception) {}
                    webView = null
                }
            }

            timeoutRunnable = Runnable {
                AppLogger.w(TAG, "Timeout after ${timeoutMs}ms for $url")
                cleanup()
                if (cont.isActive) cont.resume(null)
            }
            mainHandler.postDelayed(timeoutRunnable!!, timeoutMs)

            fun extractHtml(wv: WebView, loadedUrl: String?) {
                if (extractionStarted || !cont.isActive) return
                extractionStarted = true
                val elapsed = System.currentTimeMillis() - startTime
                AppLogger.i(TAG, "Extracting HTML after ${elapsed}ms from $loadedUrl")
                wv.evaluateJavascript(
                    "(function(){ return document.documentElement ? document.documentElement.outerHTML : ''; })()"
                ) { raw ->
                    val html = decodeJsString(raw)
                    AppLogger.i(TAG, "Got ${html?.length ?: 0} chars from $loadedUrl")
                    android.webkit.CookieManager.getInstance().flush()
                    retainForViewer(wv, loadedUrl)
                    if (cont.isActive) cont.resume(html)
                }
            }

            fun scheduleExtract(wv: WebView, loadedUrl: String?) {
                stableTimer?.let { mainHandler.removeCallbacks(it) }
                stableTimer = Runnable {
                    if (cont.isActive) extractHtml(wv, loadedUrl)
                }
                mainHandler.postDelayed(stableTimer!!, waitForStableMs)
            }

            mainHandler.post {
                val wv = WebView(context).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.allowFileAccess = false
                    settings.userAgentString = browserUserAgent(context)
                    settings.loadWithOverviewMode = true
                    settings.useWideViewPort = true
                }
                android.webkit.CookieManager.getInstance().setAcceptCookie(true)
                android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)
                webView = wv

                // Опрос z-bookcard нужен только для Z-Library
                if (isZLibrary) {
                    domPoll = object : Runnable {
                        override fun run() {
                            if (!cont.isActive || extractionStarted) return
                            wv.evaluateJavascript(
                                "(function(){return document.querySelectorAll('z-bookcard').length;})()"
                            ) { rawCount ->
                                val count = rawCount?.trim('"')?.toIntOrNull() ?: 0
                                if (count > 0 && cont.isActive && !extractionStarted) {
                                    AppLogger.i(TAG, "DOM poll found $count z-bookcard elements")
                                    extractHtml(wv, wv.url)
                                } else if (cont.isActive && !extractionStarted) {
                                    mainHandler.postDelayed(this, 1000)
                                }
                            }
                        }
                    }
                    mainHandler.postDelayed(domPoll!!, 1500)
                }

                wv.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, loadedUrl: String?) {
                        AppLogger.i(TAG, "onPageFinished: $loadedUrl")
                        if (cont.isActive && view != null) {
                            scheduleExtract(view, loadedUrl)
                        }
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: WebResourceError?
                    ) {
                        if (request?.isForMainFrame == true) {
                            AppLogger.e(TAG, "Error loading ${request.url}: ${error?.description}")
                            cleanup()
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                }

                wv.loadUrl(url)
            }

            cont.invokeOnCancellation { mainHandler.post { cleanup() } }
        }
    }

    private fun decodeJsString(raw: String?): String? {
        if (raw.isNullOrBlank() || raw == "null") return null
        return try {
            JSONArray("[$raw]").optString(0, "").ifEmpty { null }
        } catch (_: Exception) {
            raw.removeSurrounding("\"")
                .replace("\\u003C", "<")
                .replace("\\u003E", ">")
                .replace("\\u0026", "&")
                .replace("\\\"", "\"")
                .replace("\\n", "\n")
                .replace("\\r", "")
                .replace("\\t", "\t")
                .replace("\\/", "/")
                .replace("\\\\", "\\")
        }
    }
}

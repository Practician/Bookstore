package com.bookparser.app

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.View
import android.webkit.CookieManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.bookparser.app.processing.BookMetadata
import com.bookparser.app.parser.GenreMapping
import com.bookparser.app.web.WebDomAutomation
import com.bookparser.app.web.EncryptedWebViewClient

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import kotlin.coroutines.resume
import org.json.JSONObject
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "MainActivity"
        // CookieManager expects a full URL, not a bare domain.
        private const val COOKIE_URL = "https://4pda.to/"
        private const val URL_LOGIN = "https://4pda.to/forum/index.php?act=auth"
        private const val URL_NEW_TOPIC = "https://4pda.to/forum/index.php?act=zfw&f=218"
        private const val URL_SEARCH_BASE = "https://4pda.to/forum/index.php?act=search&source=all&result=topics&no_top=1&forums%5B%5D=18&forums%5B%5D=218&query="
        private const val MOBILE_UA = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/138.0.0.0 Mobile Safari/537.36"
    }

    private lateinit var webViewParser: WebView
    private lateinit var webViewForum: WebView

    // Log panel views
    private lateinit var logPanel: LinearLayout
    private lateinit var logTextView: TextView
    private lateinit var logScrollView: ScrollView
    private val logListener: (String) -> Unit = { line -> runOnUiThread { appendLogLine(line) } }

    private var isForumVisible = false
    private var pendingSearchQuery: String? = null
    private var isWaitingForLogin = false
    private var pendingBookJson: String? = null
    private var isPublishing = false
    private var fileUploadCallback: ValueCallback<Array<Uri>>? = null
    
    // Staged book files — filled one-by-one via stageBookFile bridge calls
    private val stagedBookFiles = mutableListOf<Triple<String, String, String>>() // (name, base64, mime)

    private var pendingLoginUsername: String? = null
    private var pendingLoginPassword: String? = null

    // Auth state / auto-return after forum login
    private var isParserPageLoaded = false
    private var lastNotifiedLoggedIn: Boolean? = null
    private var lastNotifiedUsername: String? = null
    private var loginBaselineCookies: String? = null
    private val loginWatchHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var loginWatchRunnable: Runnable? = null

    private lateinit var webViewTranslator: WebView
    private lateinit var webViewGeminiAuth: WebView
    private var isTranslatorVisible = false
    private var isGeminiAuthMode = false

    private lateinit var webViewSearch: WebView
    private var isSearchVisible = false
    private var pendingSearchBookTitle: String? = null

    private var activeToast: Toast? = null
    private val pendingLegacySaves = mutableListOf<Triple<String, String, String>>() // (base64, name, mime)

    // Downloads writes are serialised: parallel MediaStore inserts with the
    // same numeric cover name (1.jpg) can leave one row pending/inactive.
    private val downloadsWriteLock = Any()

    private val sharedHttpClient: okhttp3.OkHttpClient by lazy {
        okhttp3.OkHttpClient.Builder()
            .connectTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        fileUploadCallback?.onReceiveValue(uris?.toTypedArray() ?: arrayOf())
        fileUploadCallback = null
    }

    private val storagePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val queued: List<Triple<String, String, String>>
        synchronized(pendingLegacySaves) {
            queued = pendingLegacySaves.toList()
            pendingLegacySaves.clear()
        }
        if (granted) {
            lifecycleScope.launch(Dispatchers.IO) {
                for ((b64, name, mime) in queued) {
                    saveFileDirectToDownloads(b64, name, mime, notifyUi = true)
                }
            }
        } else {
            showSingleToast("Нужно разрешение на память для сохранения в Загрузки", Toast.LENGTH_LONG)
        }
    }

    private fun showSingleToast(message: String, duration: Int = Toast.LENGTH_SHORT) {
        runOnUiThread {
            activeToast?.cancel()
            activeToast = Toast.makeText(this, message, duration).also { it.show() }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        webViewParser = findViewById(R.id.webViewParser)
        webViewForum = findViewById(R.id.webViewForum)
        webViewTranslator = findViewById(R.id.webViewTranslator)
        webViewGeminiAuth = findViewById(R.id.webViewGeminiAuth)
        
        logPanel = findViewById(R.id.logPanel)
        logTextView = findViewById(R.id.logTextView)
        logScrollView = findViewById(R.id.logScrollView)

        setupLogPanel() 
        findViewById<View>(R.id.btnShowLog).visibility = View.VISIBLE
        
        webViewSearch = findViewById(R.id.webViewSearch)

        setupParserWebView()
        setupForumWebView()
        setupTranslatorWebView()
        setupGeminiAuthWebView()
        setupSearchWebView()

        com.bookparser.app.web.search.WebViewSearcher.init(this)

        webViewParser.loadUrl("file:///android_asset/parser.html")
        checkExistingAuth()

        // Repair Downloads rows left pending/inactive by earlier saves
        // (e.g. a second 1.jpg). Runs under the same lock as new saves.
        lifecycleScope.launch(Dispatchers.IO) { repairPendingDownloads() }
    }

    private fun setupLogPanel() {
        AppLogger.addListener(logListener)

        findViewById<ImageButton>(R.id.btnShowLog).setOnClickListener {
            logPanel.visibility = View.VISIBLE
            logTextView.text = AppLogger.getAll()
            logScrollView.post { logScrollView.fullScroll(View.FOCUS_DOWN) }
        }
        findViewById<Button>(R.id.btnCloseLog).setOnClickListener {
            logPanel.visibility = View.GONE
        }
        findViewById<Button>(R.id.btnClearLog).setOnClickListener {
            AppLogger.clear()
            logTextView.text = ""
        }
        findViewById<Button>(R.id.btnCopyLog).setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("log", AppLogger.getAll()))
            Toast.makeText(this, "Лог скопирован в буфер обмена", Toast.LENGTH_SHORT).show()
        }
    }

    private fun appendLogLine(line: String) {
        if (logPanel.visibility == View.VISIBLE) {
            logTextView.append(line + "\n")
            logScrollView.post { logScrollView.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun getCookie(name: String): String {
        val cookies = CookieManager.getInstance().getCookie(COOKIE_URL) ?: return ""
        return parseCookies(cookies)[name] ?: ""
    }

    private fun parseCookies(cookies: String?): Map<String, String> {
        if (cookies.isNullOrEmpty()) return emptyMap()
        return cookies.split(";").mapNotNull { pair ->
            val parts = pair.trim().split("=", limit = 2)
            if (parts.size == 2 && parts[0].isNotEmpty()) parts[0] to parts[1] else null
        }.toMap()
    }

    private fun isLoggedInCookies(cookies: String?): Boolean {
        val memberId = parseCookies(cookies)["member_id"]?.toLongOrNull() ?: return false
        return memberId > 0
    }

    /**
     * Live WebView cookies are the source of truth; saved cookies are only a
     * fallback for a cold start. A live logged-in session is persisted so the
     * main screen still shows the account after the app is restarted.
     */
    private fun currentAuthCookies(): String? {
        val liveCookies = CookieManager.getInstance().getCookie(COOKIE_URL)
        if (isLoggedInCookies(liveCookies)) {
            if (liveCookies != getSavedCookies()) saveCookies(liveCookies!!)
            CookieManager.getInstance().flush()
            return liveCookies
        }
        // An explicit guest cookie means the forum session ended (logout or
        // expiry) — drop the stale saved copy instead of showing "logged in".
        if (parseCookies(liveCookies).containsKey("member_id")) {
            getSharedPreferences("4pda_cookies", MODE_PRIVATE).edit()
                .remove("cookies")
                .apply()
            return null
        }
        val savedCookies = getSavedCookies()
        return if (isLoggedInCookies(savedCookies)) savedCookies else null
    }

    private fun notifyAuthState(force: Boolean = false) {
        if (!isParserPageLoaded) return
        val loggedIn = currentAuthCookies() != null
        val username = if (loggedIn) getSavedUsername()?.takeIf { it.isNotBlank() } ?: "User" else ""
        // The page treats onAuthStateChanged(true) as "just logged in" and
        // schedules a forum search. Re-notifying an unchanged state (on
        // every return home / onResume) would let that search hijack the
        // new-topic form during publication, so only send real changes.
        if (!force && loggedIn == lastNotifiedLoggedIn && username == lastNotifiedUsername) return
        lastNotifiedLoggedIn = loggedIn
        lastNotifiedUsername = username
        parserCallback(
            "if(window.onAuthStateChanged) window.onAuthStateChanged($loggedIn, '${username.escapeJs()}')"
        )
    }

    /** Re-reads the forum session and refreshes the main screen. */
    private fun syncAuthState(force: Boolean = false): Boolean {
        val loggedIn = currentAuthCookies() != null
        notifyAuthState(force)
        return loggedIn
    }

    private fun isAuthUrl(url: String?): Boolean =
        url != null && (url.contains("act=auth") || url.contains("act=login"))

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupParserWebView() {
        webViewParser.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            allowContentAccess = true
        }
        webViewParser.addJavascriptInterface(ParserJsInterface(), "AndroidBridge")
        webViewParser.webViewClient = object : EncryptedWebViewClient(this) {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                // Only now does window.onAuthStateChanged exist in the page.
                isParserPageLoaded = true
                syncAuthState(force = true)
            }
        }

        // Enable file upload via <input type="file">
        webViewParser.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                fileUploadCallback?.onReceiveValue(null)
                fileUploadCallback = filePathCallback
                try {
                    fileChooserLauncher.launch(arrayOf("*/*"))
                } catch (e: Exception) {
                    fileUploadCallback = null
                    return false
                }
                return true
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupForumWebView() {
        webViewForum.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            userAgentString = MOBILE_UA
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            cacheMode = WebSettings.LOAD_DEFAULT
            databaseEnabled = true
            useWideViewPort = false
            loadWithOverviewMode = false
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            allowFileAccess = false
            allowContentAccess = true
        }
        if ((applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            WebView.setWebContentsDebuggingEnabled(true)
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webViewForum, true)
        webViewForum.addJavascriptInterface(ForumJsInterface(), "ForumBridge")

        // ДОБАВЛЕНО: Обработка загрузки файлов (Вариант Б) для форума 4PDA
        webViewForum.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                fileUploadCallback?.onReceiveValue(null)
                fileUploadCallback = filePathCallback
                try {
                    fileChooserLauncher.launch(arrayOf("*/*"))
                } catch (e: Exception) {
                    fileUploadCallback = null
                    return false
                }
                return true
            }
        }

        webViewForum.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)

                // Handle search results
                if (url != null && url.contains("act=search") && pendingSearchQuery != null) {
                    extractSearchResults(view)
                    pendingSearchQuery = null
                }

                // FIX 1: вставляем креденциалы когда страница авторизации полностью загрузилась
                if (url != null
                    && (url.contains("act=auth") || url.contains("act=login"))
                    && pendingLoginUsername != null
                    && pendingLoginPassword != null
                ) {
                    val escapedUser = pendingLoginUsername!!.escapeJs()
                    val escapedPass = pendingLoginPassword!!.escapeJs()
                    val savedUser = pendingLoginUsername!!
                    pendingLoginUsername = null
                    pendingLoginPassword = null
                    view?.evaluateJavascript("""
                        (function() {
                            var userField = document.querySelector('input[name="login"]');
                            var passField = document.querySelector('input[name="password"]');
                            if (userField && passField) {
                                userField.value = '$escapedUser';
                                passField.value = '$escapedPass';
                                var form = userField.closest('form');
                                if (form) { form.submit(); return 'submitted'; }
                            }
                            return 'fields_not_found';
                        })()
                    """.trimIndent()) { result ->
                        // Начинаем polling кук сразу после submit — не ждём onPageFinished
                        if (result?.contains("submitted") == true) {
                            pollForLoginCookie(savedUser)
                        }
                    }
                }

                // Successful login: as soon as the forum leaves the auth page
                // with a logged-in session, return to the main screen.
                // startLoginWatch() covers redirects that stay on the auth URL.
                if (isWaitingForLogin && url != null && !isAuthUrl(url)
                    && isLoggedInCookies(CookieManager.getInstance().getCookie(COOKIE_URL))
                ) {
                    completeLogin(view)
                } else if (url != null && !isAuthUrl(url)
                    && getSavedUsername().isNullOrBlank()
                    && isLoggedInCookies(CookieManager.getInstance().getCookie(COOKIE_URL))
                ) {
                    // Fill in the username if login completed before a
                    // page containing it had loaded.
                    extractUsername(view) { notifyAuthState() }
                }

                // Handle post-publication redirect to the new topic
                if (isPublishing && url != null && url.contains("showtopic=")) {
                    isPublishing = false
                    val cleanUrl = url.split("&").firstOrNull { it.contains("showtopic=") } ?: url
                    parserCallback("if(window.onBookPublished) window.onBookPublished('${cleanUrl.escapeJs()}');")
                }

                // Handle publication trigger
                if (url != null && url.contains("act=zfw") && pendingBookJson != null) {
                    val json = pendingBookJson!!
                    pendingBookJson = null
                    isPublishing = true
                    processPendingPublication(json)
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupTranslatorWebView() {
        webViewTranslator.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            allowContentAccess = true
        }
        webViewTranslator.addJavascriptInterface(ParserJsInterface(), "AndroidBridge")
        webViewTranslator.webViewClient = object : EncryptedWebViewClient(this) {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
            }
        }
        webViewTranslator.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                fileUploadCallback?.onReceiveValue(null)
                fileUploadCallback = filePathCallback
                try {
                    fileChooserLauncher.launch(arrayOf("*/*"))
                } catch (e: Exception) {
                    fileUploadCallback = null
                    return false
                }
                return true
            }

            override fun onConsoleMessage(cm: android.webkit.ConsoleMessage?): Boolean {
                if (cm != null && cm.messageLevel() == android.webkit.ConsoleMessage.MessageLevel.ERROR) {
                    AppLogger.e("WebViewTR", "${cm.message()} (${cm.sourceId()}:${cm.lineNumber()})")
                }
                return true
            }
        }
        webViewTranslator.loadUrl("file:///android_asset/translator.html")
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupGeminiAuthWebView() {
        webViewGeminiAuth.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
        }
        webViewGeminiAuth.addJavascriptInterface(object {
            @android.webkit.JavascriptInterface
            fun onAutoExtractedKey(key: String) {
                runOnUiThread {
                    ParserJsInterface().onAutoExtractedKey(key)
                }
            }

            @android.webkit.JavascriptInterface
            fun logFromJs(message: String) {
                AppLogger.i("GEMINI_SCRAPER", message)
            }
        }, "AndroidBridge")

        webViewGeminiAuth.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (!isGeminiAuthMode || url == null) return
                if (url.contains("aistudio.google.com") || url.contains("makersuite.google.com")) {
                    view?.evaluateJavascript("""
                        (function() {
                            if (window._geminiScrapeInit) return;
                            window._geminiScrapeInit = true;
                            AndroidBridge.logFromJs("GEMINI_SCRAPER: v5.7 Active");
                            
                            function checkKey(text) {
                                if (!text || typeof text !== 'string') return false;
                                var m = text.match(/AIza[A-Za-z0-9_\-]{35,}/);
                                if (m) {
                                    AndroidBridge.logFromJs("GEMINI_SCRAPER: Key CAPTURED!");
                                    if (window._geminiKeyPoller) clearInterval(window._geminiKeyPoller);
                                    AndroidBridge.onAutoExtractedKey(m[0]); 
                                    return true; 
                                }
                                return false;
                            }
                            
                            window._geminiKeyPoller = setInterval(function() {
                                try {
                                    if (checkKey(document.body ? document.body.innerText : '')) return;
                                    var allBtns = Array.from(document.querySelectorAll('button, .ms-button, [role="button"], .mat-mdc-button, .mdc-button'));
                                    
                                    // 1. TOS
                                    var tos = document.querySelector('mat-checkbox[formcontrolname="tosAccepted"], .mat-mdc-checkbox, .mdc-checkbox__native-control');
                                    if(tos && !window._didTOS) {
                                        var isChecked = tos.checked || tos.parentElement.classList.contains('mdc-checkbox--selected');
                                        if(!isChecked) {
                                            window._didTOS = true;
                                            AndroidBridge.logFromJs("Gemini: Accepting TOS...");
                                            tos.click(); return;
                                        }
                                    }
                                    var tosOk = allBtns.find(function(b) { 
                                        var t = (b.innerText||'').toLowerCase();
                                        return (t.includes('accept') || t.includes('agree') || t.includes('продолжить')) && !b.disabled;
                                    });
                                    if(tosOk && !window._didTOSOk) {
                                        window._didTOSOk = true;
                                        AndroidBridge.logFromJs("Gemini: Clicking TOS Accept...");
                                        tosOk.click(); return;
                                    }

                                    // 2. Create API Key
                                    var createBtn = allBtns.find(function(b) { 
                                        var t = (b.innerText||"").toLowerCase();
                                        return (t.includes("create api key") || t.includes("get api key")) && !b.disabled; 
                                    });
                                    if(createBtn && !window._didClickCreate) {
                                        window._didClickCreate = true;
                                        AndroidBridge.logFromJs("Gemini: Clicking Create API Key...");
                                        createBtn.click(); return;
                                    }

                                    // 3. Project Selection
                                    var projectItem = Array.from(document.querySelectorAll('.mat-mdc-list-item, .ms-list-item, [role="listitem"]')).find(function(el) {
                                        var t = (el.innerText||'').toLowerCase();
                                        return t.includes('gemini api') || t.includes('gen-lang-client');
                                    });
                                    if (projectItem && !window._didSelectProject) {
                                        window._didSelectProject = true;
                                        AndroidBridge.logFromJs("Gemini: Selecting project...");
                                        projectItem.click(); return;
                                    }

                                    // 4. Final Confirmation
                                    var finalBtn = allBtns.find(function(b) {
                                        var bt = (b.innerText||'').toLowerCase();
                                        return (bt.includes('import') || bt.includes('create') || bt.includes('подтвердить')) && !b.disabled;
                                    });
                                    if (finalBtn && window._didSelectProject && !window._didClickFinal) {
                                        window._didClickFinal = true;
                                        AndroidBridge.logFromJs("Gemini: Confirming key creation...");
                                        finalBtn.click(); return;
                                    }

                                } catch(e) { }
                            }, 2000);
                        })();
                    """.trimIndent(), null)
                }
            }
        }
    }

    /**
     * Watches for a completed forum login and automatically returns to the
     * main screen. Runs for both manual login (button "Войти") and the
     * programmatic loginToForum() flow, so a redirect that stays on the
     * auth URL or happens via JavaScript is not missed.
     */
    private fun startLoginWatch() {
        stopLoginWatch()
        isWaitingForLogin = true
        // Remember the pre-login session: if the user opens the login page
        // with a stale session, do not bounce straight back before they
        // have a chance to sign in again. A changed cookie means a fresh
        // login even if the page has not redirected yet.
        loginBaselineCookies = CookieManager.getInstance().getCookie(COOKIE_URL)
        var attempts = 0
        var sawAuthPage = false
        val runnable = object : Runnable {
            override fun run() {
                if (!isWaitingForLogin) return
                if (isAuthUrl(webViewForum.url)) sawAuthPage = true
                val cookies = CookieManager.getInstance().getCookie(COOKIE_URL)
                val freshLogin = isLoggedInCookies(cookies) && cookies != loginBaselineCookies
                // Require having seen the auth page first, so the previous
                // forum page still showing during load is not mistaken
                // for a completed login redirect.
                val leftAuthPage = sawAuthPage && !isAuthUrl(webViewForum.url)
                if (isLoggedInCookies(cookies) && (freshLogin || leftAuthPage)) {
                    completeLogin(webViewForum)
                } else if (++attempts < 1200) { // up to 10 minutes (captcha / 2FA)
                    loginWatchHandler.postDelayed(this, 500)
                } else {
                    stopLoginWatch()
                    isWaitingForLogin = false
                }
            }
        }
        loginWatchRunnable = runnable
        loginWatchHandler.postDelayed(runnable, 500)
    }

    private fun stopLoginWatch() {
        loginWatchRunnable?.let { loginWatchHandler.removeCallbacks(it) }
        loginWatchRunnable = null
    }

    private fun pollForLoginCookie(username: String) {
        // Kept for the programmatic login flow; the shared watcher also
        // handles the return to the main screen.
        if (loginWatchRunnable == null) startLoginWatch()
    }

    /** Login finished: persist the session and go back to the main screen. */
    private fun completeLogin(view: WebView? = null) {
        if (!isWaitingForLogin) return
        isWaitingForLogin = false
        stopLoginWatch()
        loginBaselineCookies = null
        currentAuthCookies() // saves live cookies + flushes CookieManager
        // Pick up the real username for manual logins, then refresh the UI.
        extractUsername(view ?: webViewForum) { notifyAuthState() }
        showParserWebView()
        notifyAuthState()
        showSingleToast("Вы вошли в аккаунт 4PDA")
    }

    /**
     * Restores a saved session on cold start. The main screen is notified
     * from the parser WebView's onPageFinished, once its JS is ready.
     */
    private fun checkExistingAuth() {
        val cookies = getSavedCookies()
        if (isLoggedInCookies(cookies)) {
            restoreCookies(cookies!!)
            webViewForum.loadUrl(URL_NEW_TOPIC)
        }
    }

    // ════════════════════════════════════════════════
    //  PARSER JS INTERFACE (AndroidBridge)
    // ════════════════════════════════════════════════
    inner class ParserJsInterface {

        @android.webkit.JavascriptInterface
        fun saveFile(base64: String, fileName: String, mimeType: String) {
            val safeName = safeDownloadName(fileName)
            val resolvedMime = mimeType.ifBlank { guessMimeType(safeName) }

            if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) {
                val granted = androidx.core.content.ContextCompat.checkSelfPermission(
                    this@MainActivity,
                    android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                if (!granted) {
                    synchronized(pendingLegacySaves) {
                        pendingLegacySaves.add(Triple(base64, safeName, resolvedMime))
                    }
                    runOnUiThread {
                        storagePermissionLauncher.launch(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    }
                    return
                }
            }

            lifecycleScope.launch(Dispatchers.IO) {
                saveFileDirectToDownloads(base64, safeName, resolvedMime, notifyUi = true)
            }
        }

        @android.webkit.JavascriptInterface
        fun copyToClipboard(text: String) {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            val clip = android.content.ClipData.newPlainText("4PDA Book Parser", text)
            clipboard.setPrimaryClip(clip)
        }

        @android.webkit.JavascriptInterface
        fun showToast(message: String) {
            runOnUiThread {
                Toast.makeText(this@MainActivity, message, Toast.LENGTH_SHORT).show()
            }
        }

        @android.webkit.JavascriptInterface
        fun openForumUrl(url: String) {
            runOnUiThread {
                if (isAuthUrl(url)) {
                    // Manual login: watch for completion and auto-return home.
                    startLoginWatch()
                }
                showForumWebView()
                webViewForum.loadUrl(url)
            }
        }

        @android.webkit.JavascriptInterface
        fun returnToForum() {
            runOnUiThread {
                showForumWebView()
            }
        }

        @android.webkit.JavascriptInterface
        fun searchOnForum(query: String) {
            runOnUiThread {
                // Never let a (possibly delayed auto-) search replace the
                // login page or the new-topic form in the forum WebView.
                if (isForumVisible && (pendingBookJson != null || isPublishing || isWaitingForLogin)) {
                    AppLogger.i(TAG, "Forum search ignored while publishing/login is in progress")
                    return@runOnUiThread
                }
                pendingSearchQuery = query
                try {
                    val encoded = java.net.URLEncoder.encode(query, "windows-1251")
                    val searchUrl = URL_SEARCH_BASE + encoded
                    webViewForum.loadUrl(searchUrl)
                } catch (e: Exception) {
                }
            }
        }

        // FIX 1: loginToForum больше не использует delay(3000).
        // Храним креденциалы и вставляем их в onPageFinished когда страница загрузилась.
        @android.webkit.JavascriptInterface
        fun loginToForum(username: String, password: String) {
            runOnUiThread {
                startLoginWatch()
                pendingLoginUsername = username
                pendingLoginPassword = password
                saveUsername(username)
                showForumWebView()
                webViewForum.loadUrl(URL_LOGIN)
            }
        }

        @android.webkit.JavascriptInterface
        fun logoutFromForum() {
            runOnUiThread {
                clearCookies()
                lastNotifiedLoggedIn = false
                lastNotifiedUsername = ""
                parserCallback("if(window.onAuthStateChanged) window.onAuthStateChanged(false, '')")
                Toast.makeText(this@MainActivity, "Выход выполнен", Toast.LENGTH_SHORT).show()
            }
        }

        @android.webkit.JavascriptInterface
        fun openTranslator() {
            runOnUiThread {
                showTranslatorWebView()
            }
        }

        @android.webkit.JavascriptInterface
        fun openSearchTab(initialQuery: String?) {
            runOnUiThread {
                val q = initialQuery?.trim().orEmpty()
                if (q.isNotEmpty()) {
                    pendingSearchBookTitle = q
                    searchCallback("var qEl=document.getElementById('queryInput'); if(qEl) qEl.value='${q.escapeJs()}';")
                }
                showSearchWebView()
            }
        }

        @android.webkit.JavascriptInterface
        fun openTranslator(fileBase64: String, fileName: String) {
            runOnUiThread {
                showTranslatorWebView()
                translatorCallback("window.onFileLoaded('${fileBase64.escapeJs()}', '${fileName.escapeJs()}')")
            }
        }

        @android.webkit.JavascriptInterface
        fun returnToParser() {
            runOnUiThread {
                showParserWebView()
            }
        }

        @android.webkit.JavascriptInterface
        fun doGeminiAuth() {
            runOnUiThread {
                isGeminiAuthMode = true
                showGeminiAuthWebView()
                webViewGeminiAuth.loadUrl("https://aistudio.google.com/app/apikey")
            }
        }

        @android.webkit.JavascriptInterface
        fun onAutoExtractedKey(key: String) {
            runOnUiThread {
                isGeminiAuthMode = false
                showTranslatorWebView()
                translatorCallback("window.onGeminiKeyReceived('$key')")
            }
        }

        @android.webkit.JavascriptInterface
        fun saveSetting(key: String, value: String) {
            val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
            prefs.edit().putString(key, value).apply()
        }

        @android.webkit.JavascriptInterface
        fun getSetting(key: String, defaultVal: String): String {
            val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
            val saved = prefs.getString(key, null)
            if (saved != null) return saved

            // Provide public default keys if none saved
            return when (key) {
                "google_pa_key" -> "AIzaSy" + "DLEeFI5OtFBwYBIoK_jj5m32rZK5CkCXA"
                // Add others if needed
                else -> defaultVal
            }
        }

        @android.webkit.JavascriptInterface
        fun setKeepScreenOn(keepOn: Boolean) {
            runOnUiThread {
                if (keepOn) {
                    window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
        }

        @android.webkit.JavascriptInterface
        fun nativeRequest(url: String, method: String, body: String, headersJson: String, callbackJsId: String) {
            nativeRequestWithProxy(url, method, body, headersJson, callbackJsId, "", "", 0)
        }

        @android.webkit.JavascriptInterface
        fun nativeRequestWithProxy(url: String, method: String, body: String, headersJson: String, callbackJsId: String, proxyType: String, proxyHost: String, proxyPort: Int) {
            AppLogger.i("TR_NATIVE", "[$callbackJsId] $method ${url.take(100)} proxy=${proxyType}:${proxyHost}:${proxyPort}")
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    val clientBuilder = sharedHttpClient.newBuilder()
                        .connectTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
                        .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)

                    // Configure proxy if provided
                    if (proxyType.isNotEmpty() && proxyHost.isNotEmpty() && proxyPort > 0) {
                        val proxy = if (proxyType == "socks5") {
                            java.net.Proxy(java.net.Proxy.Type.SOCKS, java.net.InetSocketAddress(proxyHost, proxyPort))
                        } else {
                            java.net.Proxy(java.net.Proxy.Type.HTTP, java.net.InetSocketAddress(proxyHost, proxyPort))
                        }
                        clientBuilder.proxy(proxy)
                        AppLogger.i("TR_NATIVE", "[$callbackJsId] Using proxy: $proxyType $proxyHost:$proxyPort")
                    }

                    val client = clientBuilder.build()
                    val requestBuilder = okhttp3.Request.Builder().url(url)
                    
                    // Parse headers - strip Accept-Encoding to prevent gzip response issues
                    var contentTypeHeader: String? = null
                    if (headersJson.isNotEmpty()) {
                        val headersObj = JSONObject(headersJson)
                        headersObj.keys().forEach { key ->
                            if (key.equals("Content-Type", ignoreCase = true)) {
                                contentTypeHeader = headersObj.getString(key)
                            } else if (!key.equals("Accept-Encoding", ignoreCase = true)) {
                                requestBuilder.header(key, headersObj.getString(key))
                            }
                        }
                    }

                    if (method.equals("POST", ignoreCase = true)) {
                        val mediaType = (contentTypeHeader ?: "application/json; charset=utf-8").toMediaTypeOrNull()
                        requestBuilder.post(body.toRequestBody(mediaType))
                    } else if (!contentTypeHeader.isNullOrBlank()) {
                        requestBuilder.header("Content-Type", contentTypeHeader!!)
                    }

                    client.newCall(requestBuilder.build()).execute().use { response ->
                        val rawBytes = response.body?.bytes() ?: ByteArray(0)
                        var respBody = if (rawBytes.size >= 2 && rawBytes[0] == 0x1F.toByte() && rawBytes[1] == 0x8B.toByte()) {
                            try {
                                java.util.zip.GZIPInputStream(java.io.ByteArrayInputStream(rawBytes))
                                    .bufferedReader(Charsets.UTF_8).use { it.readText() }
                                    .also { AppLogger.i("TR_NATIVE", "[$callbackJsId] Gzip decompressed OK") }
                            } catch (e: Exception) {
                                AppLogger.w("TR_NATIVE", "[$callbackJsId] Gzip decompress failed: ${e.message}")
                                String(rawBytes, Charsets.UTF_8)
                            }
                        } else {
                            String(rawBytes, Charsets.UTF_8)
                        }

                        AppLogger.i("TR_NATIVE", "[$callbackJsId] HTTP ${response.code}, body=${respBody.take(100)}")

                        if (response.isSuccessful) {
                            val b64 = android.util.Base64.encodeToString(respBody.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
                            runOnUiThread {
                                translatorCallback("window.onNativeResponse('${callbackJsId.escapeJs()}', null, '$b64')")
                            }
                        } else {
                            val err = "HTTP ${response.code}: $respBody"
                            AppLogger.e("TR_NATIVE", "[$callbackJsId] ОШИБКА: $err")
                            val b64Err = android.util.Base64.encodeToString(err.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
                            runOnUiThread {
                                translatorCallback("window.onNativeResponse('${callbackJsId.escapeJs()}', '$b64Err', null)")
                            }
                        }
                    }
                } catch (e: Exception) {
                    val err = e.message ?: "Unknown error"
                    AppLogger.e("TR_NATIVE", "[$callbackJsId] EXCEPTION: $err")
                    val b64Err = android.util.Base64.encodeToString(err.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
                    runOnUiThread {
                        translatorCallback("window.onNativeResponse('${callbackJsId.escapeJs()}', '$b64Err', null)")
                    }
                }
            }
        }

        @android.webkit.JavascriptInterface
        fun stageBookFile(name: String, base64: String, mime: String) {
            synchronized(stagedBookFiles) {
                stagedBookFiles.add(Triple(name, base64, mime))
            }
        }

        @android.webkit.JavascriptInterface
        fun sendBookDataToForum(json: String) {
            runOnUiThread {
                pendingBookJson = json
                showForumWebView()
                webViewForum.loadUrl(URL_NEW_TOPIC)
            }
        }

        @android.webkit.JavascriptInterface
        fun getAuthState(): String {
            val username = getSavedUsername()
            // Live WebView session first, saved cookies as fallback.
            val loggedIn = currentAuthCookies() != null
            val obj = JSONObject().apply {
                put("loggedIn", loggedIn)
                put("username", username ?: "")
            }
            return obj.toString()
        }

        @android.webkit.JavascriptInterface
        fun sendBBCodeToForumWithTitle(bb: String, title: String) {
            runOnUiThread {
                val bookData = JSONObject().apply {
                    put("bbcode", bb)
                    put("topicTitle", title)
                }
                pendingBookJson = bookData.toString()
                showForumWebView()
                webViewForum.loadUrl(URL_NEW_TOPIC)
            }
        }

        @android.webkit.JavascriptInterface
        fun sendBBCodeToForum(bb: String) {
            runOnUiThread {
                val bookData = JSONObject().apply {
                    put("bbcode", bb)
                }
                pendingBookJson = bookData.toString()
                showForumWebView()
                webViewForum.loadUrl(URL_NEW_TOPIC)
            }
        }

        @android.webkit.JavascriptInterface
        fun parseForumPost(url: String) {
            // Capture cookies on the main thread — CookieManager may not work from IO
            val cmCookies = CookieManager.getInstance().getCookie("https://4pda.to") ?: ""
            val savedCookies = getSavedCookies() ?: ""
            // Use whichever has more data (both contain member_id + pass_hash if the user is logged in)
            val allCookies = if (cmCookies.length >= savedCookies.length) cmCookies else savedCookies
            
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    // ── Extract IDs from URL ──
                    var postId = -1
                    // Check for specific post ID in URL: &p=, &pid=, #entry
                    val pMatch = Regex("[?&]p=(\\d+)").find(url)
                    val pidMatch = Regex("[?&]pid=(\\d+)").find(url)
                    val entryMatch = Regex("#entry(\\d+)").find(url)
                    val urlPostId = (pMatch ?: pidMatch ?: entryMatch)?.groupValues?.get(1)?.toIntOrNull() ?: -1
                    
                    // Check for topic ID
                    val topicMatcher = Regex("showtopic=(\\d+)").find(url)
                    
                    // Helper to fetch HTML content robustly
                    fun fetchHtml(targetUrl: String): String? {
                        return try {
                            val client = sharedHttpClient.newBuilder()
                                .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                                .followRedirects(true)
                                .build()
                            val request = okhttp3.Request.Builder()
                                .url(targetUrl)
                                .header("User-Agent", MOBILE_UA)
                                .header("Cookie", allCookies)
                                .header("Referer", "https://4pda.to/forum/index.php")
                                .build()
                            client.newCall(request).execute().use { resp ->
                                val bodyBytes = resp.body?.bytes() ?: return null
                                // Try windows-1251 first as it's 4PDA's default
                                String(bodyBytes, java.nio.charset.Charset.forName("windows-1251"))
                            }
                        } catch (e: Exception) {
                            AppLogger.w(TAG, "fetchHtml failed: ${e.message}")
                            null
                        }
                    }

                    if (urlPostId > 0) {
                        // URL contains a specific post ID — use it directly
                        postId = urlPostId
                    } else if (topicMatcher != null) {
                        // Only topic ID — fetch the page and find the first post ID
                        val html = fetchHtml(url) ?: throw Exception("Не удалось загрузить страницу темы")
                        val doc = org.jsoup.Jsoup.parse(html, url)
                        
                        // Find the first post ID on the page
                        val postElem = doc.selectFirst("a[name^=p]")
                        if (postElem != null) {
                            val pName = postElem.attr("name") // e.g. p1234567
                            postId = if (pName.startsWith("p")) pName.substring(1).toIntOrNull() ?: -1 else -1
                        }
                        
                        if (postId == -1) {
                            val dataPostElem = doc.selectFirst("[data-post]")
                            if (dataPostElem != null) {
                                val dataPost = dataPostElem.attr("data-post")
                                postId = dataPost.toIntOrNull() ?: -1
                            }
                        }
                        
                        if (postId == -1) {
                            throw Exception("Не удалось найти ID первого поста в теме. Возможно, нужна авторизация.")
                        }
                    } else {
                        throw Exception("URL не содержит showtopic или pid.")
                    }

                    
                    var postData: JSONObject? = null
                    val wsClient = com.bookparser.app.api.FourPDAWebSocketClient(
                        memberId = getCookie("member_id"),
                        passHash = getCookie("pass_hash"),
                        userAgent = MOBILE_UA
                    )
                    try {
                        val connected = wsClient.connect()
                        if (connected) {
                            postData = wsClient.getPostData(postId)
                        }
                    } catch (e: Exception) {
                        AppLogger.w(TAG, "WebSocket parse fallback to HTTP: ${e.message}")
                    } finally {
                        wsClient.close()
                    }
                    
                    if (postData == null) {
                        // HTTP FALLBACK — search full page HTML
                        val html = fetchHtml(url) ?: throw Exception("Не удалось загрузить страницу для парсинга")
                        val doc = org.jsoup.Jsoup.parse(html, url)
                        
                        val fullHtml = html
                        
                        val title = doc.title().replace(" - 4PDA", "").trim()
                        var authorName = "Неизвестно"
                        var totalDownloads = 0
                        
                        // Let's find the post container first to scope our search
                        val postWrapper = doc.selectFirst(
                            "div[data-post=$postId], " +
                            "article[data-post=$postId], " +
                            "div[id=post-$postId], " +
                            "div[id=entry$postId], " +
                            "li[id=post-$postId], " +
                            "div.post[id*='$postId'], " +
                            "td[id=post-$postId]"
                        )
                        if (postWrapper == null) {
                        }
                        
                        var extractedAuthorId: String? = null
                        
                        // In 4PDA mobile, the nickname block is often a previous sibling, or inside a parent container
                        if (postWrapper != null) {
                            var currentEl: org.jsoup.nodes.Element? = postWrapper
                            // Go up to 3 levels to find a container that holds both the user info and the post body
                            for (i in 0..2) {
                                if (currentEl == null) break
                                val nickEl = currentEl.selectFirst("a[href*=showuser], a.nickname, span.nickname, .nick a, .post_nick a, .post-user-name a, [itemprop=name]")
                                if (nickEl != null && nickEl.text().isNotBlank()) {
                                    authorName = nickEl.text().trim()
                                    var href = nickEl.attr("abs:href").ifEmpty { nickEl.attr("href") }
                                    if (!href.contains("showuser")) {
                                        href = nickEl.parent()?.attr("abs:href")?.ifEmpty { nickEl.parent()?.attr("href") } ?: ""
                                    }
                                    if (!href.contains("showuser")) {
                                        val parentLink = nickEl.closest("a[href*=showuser]")
                                        if (parentLink != null) {
                                            href = parentLink.attr("abs:href").ifEmpty { parentLink.attr("href") }
                                        }
                                    }
                                    var idMatch = Regex("showuser=(\\d+)").find(href)
                                    extractedAuthorId = idMatch?.groupValues?.get(1)
                                    
                                    if (extractedAuthorId == null) {
                                        val fallbackLink = currentEl.selectFirst("a[href*=showuser]")
                                        if (fallbackLink != null) {
                                            href = fallbackLink.attr("abs:href").ifEmpty { fallbackLink.attr("href") }
                                            extractedAuthorId = Regex("showuser=(\\d+)").find(href)?.groupValues?.get(1)
                                        }
                                    }
                                    break
                                }
                                currentEl = currentEl.parent()
                            }
                            
                            // If still not found, search preceding elements
                            if (authorName == "Неизвестно") {
                                var prev = postWrapper.previousElementSibling()
                                for (i in 0..3) {
                                    if (prev == null) break
                                    val nickEl = prev.selectFirst("a[href*=showuser], a.nickname, span.nickname, .nick a, .post_nick a, .post-user-name a, [itemprop=name]")
                                    if (nickEl != null && nickEl.text().isNotBlank()) {
                                        authorName = nickEl.text().trim()
                                        var href = nickEl.attr("abs:href").ifEmpty { nickEl.attr("href") }
                                        if (!href.contains("showuser")) {
                                            href = nickEl.parent()?.attr("abs:href")?.ifEmpty { nickEl.parent()?.attr("href") } ?: ""
                                        }
                                        if (!href.contains("showuser")) {
                                            val parentLink = nickEl.closest("a[href*=showuser]")
                                            if (parentLink != null) {
                                                href = parentLink.attr("abs:href").ifEmpty { parentLink.attr("href") }
                                            }
                                        }
                                        var idMatch = Regex("showuser=(\\d+)").find(href)
                                        extractedAuthorId = idMatch?.groupValues?.get(1)
                                        
                                        if (extractedAuthorId == null) {
                                            val fallbackLink = prev.selectFirst("a[href*=showuser]")
                                            if (fallbackLink != null) {
                                                href = fallbackLink.attr("abs:href").ifEmpty { fallbackLink.attr("href") }
                                                extractedAuthorId = Regex("showuser=(\\d+)").find(href)?.groupValues?.get(1)
                                            }
                                        }
                                        break
                                    }
                                    prev = prev.previousElementSibling()
                                }
                            }
                        }

                        if (authorName == "Неизвестно") {
                            val nickEl = doc.selectFirst("a[href*=showuser], .post_nick a")
                            if (nickEl != null) {
                                authorName = nickEl.text().trim()
                                val href = nickEl.attr("abs:href").ifEmpty { nickEl.attr("href") }
                                val idMatch = Regex("showuser=(\\d+)").find(href)
                                extractedAuthorId = idMatch?.groupValues?.get(1)
                            } else {
                                val rx = Regex("class=\"[^\"]*nick[^\"]*\"[^>]*>\\s*<a[^>]*href=\"[^\"]*showuser=(\\d+)[^\"]*\"[^>]*>([^<]+)</a>")
                                val match = rx.find(fullHtml)
                                if (match != null) {
                                    extractedAuthorId = match.groupValues[1]
                                    authorName = match.groupValues[2].trim()
                                }
                            }
                        }
                        
                        // Count downloads from full page text since attachments might be spread out
                        val downloadScope = postWrapper?.html() ?: fullHtml
                        if (authorName == "Неизвестно") {
                        }
                        
                        // Count downloads from post scope
                        val downloadRegex = Regex("Скачиваний:\\s*(\\d+)", RegexOption.IGNORE_CASE)
                        val dlMatches = downloadRegex.findAll(downloadScope)
                        for (match in dlMatches) {
                            totalDownloads += match.groupValues[1].toIntOrNull() ?: 0
                        }
                        
                        
                        // Extract file attachment URL if available
                        val bookAttachmentsCollection = mutableListOf<JSONObject>()
                        val coverAttachmentsCollection = mutableListOf<JSONObject>()
                        
                        // Search scope: if postWrapper is found, search ONLY inside it.
                        // Filter out signatures to avoid parsing links from user signatures.
                        val searchScopes = mutableListOf<org.jsoup.nodes.Element>()
                        if (postWrapper != null) {
                            val cleanPost = postWrapper.clone()
                            cleanPost.select(".signature, .sig, .post_sig").remove()
                            searchScopes.add(cleanPost)
                        } else {
                            searchScopes.add(doc)
                        }
                        
                        for (scope in searchScopes) {
                            val links = scope.select("a[href*=\"dl.4pda.to\"], a[href*=\"4pda.to/forum/dl/post/\"], a[href*=\"/forum/dl/post/\"], a[href*=\"act=attach\"]")
                            
                            for (link in links) {
                                val href = link.attr("abs:href").ifEmpty { link.attr("href") }
                                val text = link.text().lowercase()
                                val hrefLower = href.lowercase()
                                
                                val isImage = text.contains(".jpg") || text.contains(".png") || text.contains(".jpeg") || text.contains(".gif") || text.contains(".webp") ||
                                              hrefLower.endsWith(".jpg") || hrefLower.endsWith(".png") || hrefLower.endsWith(".jpeg") || hrefLower.endsWith(".gif") || hrefLower.endsWith(".webp")
                                
                                val isBookFile = !isImage && (text.contains(".fb2") || text.contains(".epub") || 
                                                 text.contains(".zip") || text.contains(".pdf") ||
                                                 hrefLower.endsWith(".fb2") || hrefLower.endsWith(".epub") ||
                                                 hrefLower.endsWith(".zip") || hrefLower.endsWith(".pdf") ||
                                                 hrefLower.contains(".fb2?") || hrefLower.contains(".epub?") ||
                                                 hrefLower.contains(".zip?") || hrefLower.contains(".pdf?"))
                                
                                if (isBookFile || isImage) {
                                    val finalUrl = when {
                                        href.startsWith("//") -> "https:$href"
                                        href.startsWith("/") -> "https://4pda.to$href"
                                        else -> href
                                    }
                                    
                                    var fname = link.text()
                                    if (isBookFile) {
                                        val extMatch = Regex("(?i)(.*\\.(?:zip|fb2|epub|pdf))").find(fname)
                                        if (extMatch != null) fname = extMatch.groupValues[1]
                                        else {
                                            val urlLower = finalUrl.lowercase()
                                            fname = when {
                                                urlLower.contains(".pdf") -> "book.pdf.zip"
                                                urlLower.contains(".epub") -> "book.epub.zip"
                                                else -> "book.fb2.zip"
                                            }
                                        }
                                    }
                                    
                                    val urlIdMatch = Regex("[?&]id=(\\d+)").find(finalUrl)
                                        ?: Regex("/dl/post/(\\d+)").find(finalUrl)
                                    val attachId = urlIdMatch?.groupValues?.get(1)
                                    
                                    if (isBookFile) {
                                        if (bookAttachmentsCollection.none { it.getString("url") == finalUrl }) {
                                            bookAttachmentsCollection.add(JSONObject().apply {
                                                put("url", finalUrl)
                                                put("name", fname)
                                                if (attachId != null) put("id", attachId)
                                            })
                                        }
                                    } else {
                                        // It's an image (likely a cover)
                                        if (coverAttachmentsCollection.none { it.getString("url") == finalUrl }) {
                                            coverAttachmentsCollection.add(JSONObject().apply {
                                                put("url", finalUrl)
                                                put("name", fname)
                                                if (attachId != null) put("id", attachId)
                                            })
                                        }
                                    }
                                }
                            }
                        }

                        postData = JSONObject().apply {
                            put("postId", postId)
                            put("topicTitle", title)
                            put("authorName", authorName)
                            if (extractedAuthorId != null) put("authorId", extractedAuthorId)
                            put("totalDownloads", totalDownloads)

                            val arr = JSONArray()
                            bookAttachmentsCollection.forEach { arr.put(it) }
                            put("bookAttachments", arr)

                            if (coverAttachmentsCollection.isNotEmpty()) {
                                val coverArr = JSONArray()
                                coverAttachmentsCollection.forEach { coverArr.put(it) }
                                put("coverAttachments", coverArr)
                            }
                        }
                    }
                    
                    if (postData != null) {
                        // Санитаризируем все имена в списке аттачей перед дальнейшей обработкой
                        val attachmentsToDownload = postData.optJSONArray("bookAttachments")
                        if (attachmentsToDownload != null) {
                            for (i in 0 until attachmentsToDownload.length()) {
                                val att = attachmentsToDownload.getJSONObject(i)
                                val original = att.optString("name")
                                if (original.isNotEmpty()) {
                                    att.put("name", sanitizeFileName(original))
                                }
                            }
                        }
                        
                        val finalFiles = JSONArray()
                        // Теперь attachmentsToDownload уже содержат санитаризированные имена
                        if (attachmentsToDownload != null && attachmentsToDownload.length() > 0) {
                            val dohClient = sharedHttpClient.newBuilder()
                                .connectTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
                                .build()

                            val customDns = object : okhttp3.Dns {
                                override fun lookup(hostname: String): List<java.net.InetAddress> {
                                    try {
                                        return okhttp3.Dns.SYSTEM.lookup(hostname)
                                    } catch (e: java.net.UnknownHostException) {
                                        try {
                                            val req = okhttp3.Request.Builder()
                                                .url("https://dns.google/resolve?name=$hostname&type=A")
                                                .build()
                                            dohClient.newCall(req).execute().use { resp ->
                                                val body = resp.body?.string()
                                                if (resp.isSuccessful && body != null) {
                                                    val json = org.json.JSONObject(body)
                                                    val answers = json.optJSONArray("Answer")
                                                    if (answers != null && answers.length() > 0) {
                                                        val ips = mutableListOf<java.net.InetAddress>()
                                                        for (i in 0 until answers.length()) {
                                                            val answer = answers.getJSONObject(i)
                                                            if (answer.optInt("type") == 1) {
                                                                ips.add(java.net.InetAddress.getByName(answer.getString("data")))
                                                            }
                                                        }
                                                        if (ips.isNotEmpty()) return ips
                                                    }
                                                }
                                            }
                                        } catch (_: Exception) { }
                                        throw e
                                    }
                                }
                            }

                            val client = sharedHttpClient.newBuilder()
                                .connectTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
                                .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
                                .dns(customDns)
                                .followRedirects(true)
                                .followSslRedirects(true)
                                .addNetworkInterceptor { chain ->
                                    val builder = chain.request().newBuilder()
                                        .header("User-Agent", MOBILE_UA)
                                        .header("Cookie", allCookies)
                                        .header("Referer", url)
                                        .header("Accept", "*/*")
                                    chain.proceed(builder.build())
                                }
                                .build()

                            val limit = minOf(attachmentsToDownload.length(), 10)
                            for (i in 0 until limit) {
                                try {
                                    val att = attachmentsToDownload.getJSONObject(i)
                                    val bookUrl = att.getString("url")
                                    val bookName = att.getString("name") // Уже санитаризировано выше

                                    val sb = StringBuilder()
                                    for (c in bookUrl) {
                                        if (c > '\u007F' || c == ' ') {
                                            sb.append(java.net.URLEncoder.encode(c.toString(), "UTF-8").replace("+", "%20"))
                                        } else {
                                            sb.append(c)
                                        }
                                    }
                                    val safeUrl = sb.toString()
                                    val req = okhttp3.Request.Builder().url(safeUrl).build()
                                    client.newCall(req).execute().use { response ->
                                        if (response.isSuccessful) {
                                            val bytes = response.body?.bytes()
                                            if (bytes != null && bytes.isNotEmpty()) {
                                                val headStr = String(bytes.take(200).toByteArray(), Charsets.UTF_8).lowercase()
                                                if (!headStr.contains("<!doctype html") && !headStr.contains("<html")) {
                                                    val fileObj = JSONObject().apply {
                                                        put("fileName", bookName)
                                                        put("fileBase64", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP))
                                                        val urlIdMatch = Regex("[?&]id=(\\d+)").find(bookUrl)
                                                            ?: Regex("/dl/post/(\\d+)").find(bookUrl)
                                                        val fileId = urlIdMatch?.groupValues?.get(1)
                                                        if (fileId != null) put("fileId", fileId)
                                                    }
                                                    finalFiles.put(fileObj)
                                                }
                                            }
                                        }
                                    }
                                } catch (e: Exception) {
                                    AppLogger.w(TAG, "Attachment download failed: ${e.message}")
                                }
                            }
                        }
                        
                        postData?.put("files", finalFiles)
                        
                        withContext(Dispatchers.Main) {
                            val jsonBase64 = android.util.Base64.encodeToString(postData.toString().toByteArray(), android.util.Base64.NO_WRAP)
                            parserCallback("window.onPostParsed(decodeURIComponent(escape(atob('$jsonBase64'))))")
                        }
                    } else {
                        throw Exception("Не удалось получить данные поста.")
                    }
                    
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) {
                        val msgBase64 = android.util.Base64.encodeToString((e.message ?: "Неизвестная ошибка").toByteArray(), android.util.Base64.NO_WRAP)
                        parserCallback("window.onPostParseError(decodeURIComponent(escape(atob('$msgBase64'))))")
                        Toast.makeText(this@MainActivity, "Ошибка парсинга: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
        @android.webkit.JavascriptInterface
        fun goBack() {
            runOnUiThread {
                if (isTranslatorVisible) {
                    showParserWebView()
                } else if (isForumVisible) {
                    showParserWebView()
                } else {
                    onBackPressed()
                }
            }
        }

    }

    private fun processPendingPublication(json: String) {
        lifecycleScope.launch {
            try {
                val data = JSONObject(json)

                // Ждём пока JS форума отрендерит поля (onPageFinished срабатывает раньше)
                var formReady = false
                for (i in 1..40) {
                    delay(200)
                    formReady = withContext(Dispatchers.Main) {
                        suspendCancellableCoroutine { cont ->
                            webViewForum.evaluateJavascript(
                                "!!document.getElementById('forum-template-field-0-f218-t0')"
                            ) { result -> cont.resume(result == "true") }
                        }
                    }
                    if (formReady) {
                        break
                    }
                }
                if (!formReady) {
                    throw Exception("Форма не загрузилась за 8 секунд. Проверьте соединение и авторизацию.")
                }

                // Fill form via WebDomAutomation (создаём раньше, чтобы использовать для загрузки файлов)
                val webDomAutomation = WebDomAutomation(webViewForum)

                // Диагностика формы перед заполнением
                withContext(Dispatchers.Main) {
                    webDomAutomation.diagnoseForm()
                }

                val authKey = withContext(Dispatchers.Main) {
                    webDomAutomation.extractAuthKey()
                }
                if (authKey.isNullOrEmpty()) {
                    throw Exception("Не удалось получить auth_key. Проверьте авторизацию.")
                }

                // Step 1: Upload files через JS внутри WebView
                withContext(Dispatchers.Main) {
                    parserCallback("window.onPublishProgress('upload_files', '')")
                }

                var coverAttached = false
                var bookAttached = false

                // Step 1: Upload cover images sequentially
                val coverFiles = data.optJSONArray("coverFiles")
                var coversAttachedCount = 0
                
                if (coverFiles == null || coverFiles.length() == 0) {
                    val coverBase64 = data.optString("coverImageBase64")
                    if (coverBase64.isNotEmpty()) {
                        val coverMime = data.optString("coverMime", "image/jpeg")
                        val ext = when {
                            coverMime.contains("png") -> "png"
                            coverMime.contains("webp") -> "webp"
                            else -> "jpg"
                        }
                        val coverFileName = "1.$ext"
                        try {
                            val success = withContext(Dispatchers.Main) {
                                webDomAutomation.attachFileToDomInput(
                                    coverBase64, coverFileName, coverMime, inputIndex = 0, dispatchChange = true
                                )
                            }
                            if (success) coversAttachedCount++
                        } catch (e: Exception) {
                        }
                    }
                } else {
                    for (i in 0 until coverFiles.length()) {
                        val fileObj = coverFiles.getJSONObject(i)
                        val b64 = fileObj.optString("data")
                        val name = fileObj.optString("name")
                        val mime = fileObj.optString("mime", "image/jpeg")
                        if (b64.isNotEmpty()) {
                            try {
                                val isLast = i == coverFiles.length() - 1
                                val success = withContext(Dispatchers.Main) {
                                    webDomAutomation.attachFileToDomInput(
                                        b64, name, mime, inputIndex = 0, dispatchChange = isLast
                                    )
                                }
                                if (success) coversAttachedCount++
                                delay(if (isLast) 1000L else 800L)
                            } catch (e: Exception) {
                            }
                        }
                    }
                }
                coverAttached = coversAttachedCount > 0

                // Upload book files sequentially AND SAVE to Downloads
                // Use staged files (sent individually via stageBookFile bridge calls)
                val stagedFiles: List<Triple<String, String, String>>
                synchronized(stagedBookFiles) {
                    stagedFiles = stagedBookFiles.toList()
                    stagedBookFiles.clear()
                }
                
                val bookFilesAttached = mutableListOf<String>()
                var savedToDownloadsCount = 0
                
                if (stagedFiles.isNotEmpty()) {
                    for ((idx, triple) in stagedFiles.withIndex()) {
                        val (name, b64, mime) = triple
                        
                        // 1. Save to Downloads
                        val saved = withContext(Dispatchers.IO) {
                            saveFileDirectToDownloads(b64, safeDownloadName(name), mime.ifBlank { "application/zip" }, notifyUi = false)
                        }
                        if (saved) {
                            savedToDownloadsCount++
                        }

                        // 2. Attach to Forum
                        try {
                            val isLast = idx == stagedFiles.lastIndex
                            var success = withContext(Dispatchers.Main) {
                                webDomAutomation.attachFileToDomInput(
                                    b64, name, mime, inputIndex = 1, dispatchChange = isLast
                                )
                            }
                            
                            if (!success) {
                                success = withContext(Dispatchers.Main) {
                                    webDomAutomation.attachFileToDomInput(
                                        b64, name, mime, inputIndex = 0, dispatchChange = isLast
                                    )
                                }
                            }

                            if (success) {
                                bookFilesAttached.add(name)
                            } else {
                            }
                            delay(1000L)
                        } catch (e: Exception) {
                        }
                    }
                } else {
                }
                bookAttached = bookFilesAttached.isNotEmpty()
                val bookUploadMsg = if (bookFilesAttached.size > 1) "${bookFilesAttached.size} книг прикреплено" else if (bookAttached) "Книга прикреплена" else ""
                val coverUploadMsg = if (coversAttachedCount > 1) "$coversAttachedCount обложек прикреплено" else if (coverAttached) "Обложка прикреплена" else ""
                val savedMsg = if (savedToDownloadsCount > 0) "$savedToDownloadsCount файлов сохранено в Загрузки" else ""

                // Step 2: Upload done, fill form
                withContext(Dispatchers.Main) {
                    parserCallback("window.onPublishProgress('upload_done', '')")
                    parserCallback("window.onPublishProgress('fill_form', '')")
                }

                // Parse genres
                val genresArray = run {
                    val arr = data.optJSONArray("genres")
                    if (arr != null && arr.length() > 0) arr
                    else {
                        // Fallback: parse "genre" string field (comma-separated)
                        val genreStr = data.optString("genre")
                        if (genreStr.isNotEmpty()) {
                            org.json.JSONArray(genreStr.split(",").map { it.trim() }.filter { it.isNotEmpty() })
                        } else null
                    }
                }
                val genres = mutableListOf<String>()
                if (genresArray != null) {
                    for (i in 0 until genresArray.length()) {
                        genres.add(genresArray.getString(i))
                    }
                }

                // Build metadata
                val metadata = BookMetadata(
                    title = data.optString("title"),
                    authors = data.optString("author").split(",").map { it.trim() }.filter { it.isNotEmpty() }.ifEmpty { listOf("Неизвестный автор") },
                    genres = genres,
                    annotation = data.optString("annotation"),
                    series = data.optString("series").takeIf { it.isNotEmpty() },
                    seriesBooks = data.optString("seriesBooks").ifEmpty { data.optString("series") }.takeIf { it.isNotEmpty() },
                    authorInfo = data.optString("authorInfo").takeIf { it.isNotEmpty() },
                    downloads = if (data.has("downloads") && !data.isNull("downloads")) {
                        val d = data.optInt("downloads")
                        if (d > 0) d else null
                    } else null,
                    originalPostUrl = data.optString("originalPostUrl").takeIf { it.isNotEmpty() },
                    uploader = data.optString("uploader").takeIf { it.isNotEmpty() },
                                    publishYear = data.optString("year").takeIf { it.isNotEmpty() },
                publisher = data.optString("publisher").takeIf { it.isNotEmpty() },
                format = data.optString("format").takeIf { it.isNotEmpty() },
                language = data.optString("lang").takeIf { it.isNotEmpty() },
                quality = data.optString("quality").takeIf { it.isNotEmpty() },
                pages = data.optString("pages").takeIf { it.isNotEmpty() },
                webLink = data.optString("webLink").takeIf { it.isNotEmpty() },
                    enableSmilies = data.optBoolean("enableSmilies", false),
                    enableSignature = data.optBoolean("enableSignature", true),
                    enableEmailNotification = data.optBoolean("enableEmailNotification", false)
                )


                val bbCode = data.optString("bbcode")

                val fillSuccess = withContext(Dispatchers.Main) {
                    webDomAutomation.fillForm(metadata, authKey)
                }
                if (!fillSuccess) {
                    throw Exception("Ошибка заполнения формы")
                }

                // Вставить BB-код в поле текста поста
                if (bbCode.isNotEmpty()) {
                    withContext(Dispatchers.Main) {
                        webDomAutomation.fillBbCode(bbCode)
                    }
                }

                // Complete (User must click Submit manually to review contents)
                withContext(Dispatchers.Main) {
                    val uploadMsg = buildString {
                        if (coverUploadMsg.isNotEmpty()) append("$coverUploadMsg. ")
                        if (bookUploadMsg.isNotEmpty()) append("$bookUploadMsg. ")
                        if (savedMsg.isNotEmpty()) append("$savedMsg. ")
                        if (!coverAttached && !bookAttached) append("Файлы не прикреплены — прикрепите вручную. ")
                    }
                    parserCallback("window.onPublishProgress('complete', '')")
                    Toast.makeText(this@MainActivity, "Форма заполнена. ${uploadMsg}Проверьте и отправьте!", Toast.LENGTH_LONG).show()
                }

            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    val msg = (e.message ?: "Unknown error").escapeJs()
                    parserCallback("window.onPublishProgress('error', '$msg')")
                    Toast.makeText(this@MainActivity, "Ошибка: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    // ════════════════════════════════════════════════
    //  FORUM JS INTERFACE (ForumBridge)
    // ════════════════════════════════════════════════
    inner class ForumJsInterface {
        @android.webkit.JavascriptInterface
        fun showToast(message: String) {
            runOnUiThread {
                Toast.makeText(this@MainActivity, message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    // ════════════════════════════════════════════════
    //  SEARCH RESULT EXTRACTION
    // ════════════════════════════════════════════════
    private fun extractSearchResults(view: WebView?) {
        view?.evaluateJavascript("""
            (function() {
                var results = [];
                var seen = {};
                var links = document.querySelectorAll('a[href]');
                for (var i = 0; i < links.length; i++) {
                    var a = links[i];
                    var href = (a.href || '').toString();
                    var text = (a.textContent || '').trim();
                    var tLower = text.toLowerCase();
                    if (tLower.indexOf('новинки книгохранилища') > -1 || tLower.indexOf('черновик') > -1) continue;
                    
                    if (href.indexOf('showtopic') > -1 && text.length > 3 && 
                        href.indexOf('view=') === -1 && href.indexOf('&p=') === -1 && href.indexOf('pid=') === -1 && href.indexOf('#entry') === -1) {
                        
                        var topicMatch = href.match(/showtopic=(\d+)/);
                        if (topicMatch) {
                            var baseUrl = 'https://4pda.to/forum/index.php?showtopic=' + topicMatch[1];
                            if (!seen[baseUrl]) {
                                seen[baseUrl] = true;
                                results.push({title: text, url: baseUrl});
                            }
                        }
                    }
                }
                return JSON.stringify(results);
            })()
        """.trimIndent()) { result ->
            if (result != null && result != "null" && result != "\"\"") {
                val cleanResult = result.trim('"').replace("\\\"", "\"").replace("\\\\", "\\")
                runOnUiThread {
                    parserCallback("window.onSearchFinished($cleanResult)")
                }
            } else {
                runOnUiThread {
                    parserCallback("window.onSearchFinished([])")
                }
            }
        }
    }


    private suspend fun downloadAttachment(url: String, cookies: String, referer: String): ByteArray? {
        return withContext(Dispatchers.IO) {
            try {
                val sb = StringBuilder()
                for (c in url) {
                    if (c > '\u007F' || c == ' ') {
                        sb.append(java.net.URLEncoder.encode(c.toString(), "UTF-8").replace("+", "%20"))
                    } else {
                        sb.append(c)
                    }
                }
                val safeUrl = sb.toString()

                val client = sharedHttpClient.newBuilder()
                    .connectTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
                    .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
                    .followRedirects(true)
                    .addNetworkInterceptor { chain ->
                        val builder = chain.request().newBuilder()
                            .header("User-Agent", MOBILE_UA)
                            .header("Cookie", cookies)
                            .header("Referer", referer)
                            .header("Accept", "*/*")
                        chain.proceed(builder.build())
                    }
                    .build()

                val req = okhttp3.Request.Builder().url(safeUrl).build()
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val bytes = resp.body?.bytes()
                        if (bytes != null && bytes.isNotEmpty()) {
                            val head = String(bytes.take(200).toByteArray(), Charsets.UTF_8).lowercase()
                            if (head.contains("<!doctype html") || head.contains("<html")) {
                                null
                            } else {
                                bytes
                            }
                        } else null
                    } else null
                }
            } catch (e: Exception) {
                null
            }
        }
    }

    // ════════════════════════════════════════════════
    //  VIEW TOGGLING (forum for debug)
    // ════════════════════════════════════════════════
    private fun showForumWebView() {
        isForumVisible = true
        isTranslatorVisible = false
        isGeminiAuthMode = false
        isSearchVisible = false
        webViewForum.visibility = View.VISIBLE
        webViewParser.visibility = View.GONE
        webViewTranslator.visibility = View.GONE
        webViewGeminiAuth.visibility = View.GONE
        webViewSearch.visibility = View.GONE
    }

    private fun showParserWebView() {
        isForumVisible = false
        isTranslatorVisible = false
        isGeminiAuthMode = false
        isSearchVisible = false
        webViewParser.visibility = View.VISIBLE
        webViewForum.visibility = View.GONE
        webViewTranslator.visibility = View.GONE
        webViewGeminiAuth.visibility = View.GONE
        webViewSearch.visibility = View.GONE
        // Returning home (auto after login, Back, or manually) always
        // refreshes the account block from the live forum session.
        syncAuthState()
    }

    override fun onResume() {
        super.onResume()
        if (::webViewParser.isInitialized) syncAuthState()
    }

    private fun showTranslatorWebView() {
        isForumVisible = false
        isTranslatorVisible = true
        isGeminiAuthMode = false
        isSearchVisible = false
        webViewTranslator.visibility = View.VISIBLE
        webViewParser.visibility = View.GONE
        webViewForum.visibility = View.GONE
        webViewGeminiAuth.visibility = View.GONE
        webViewSearch.visibility = View.GONE
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupSearchWebView() {
        webViewSearch.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            userAgentString = MOBILE_UA
        }
        webViewSearch.addJavascriptInterface(SearchBridge(), "SearchBridge")
        webViewSearch.webViewClient = object : EncryptedWebViewClient(this) {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                // Pass pending title to search UI
                val title = pendingSearchBookTitle
                if (title != null && url?.contains("search.html") == true) {
                    pendingSearchBookTitle = null
                    searchCallback("document.getElementById('queryInput').value='${title.escapeJs()}';")
                }
            }
        }
        webViewSearch.webChromeClient = object : android.webkit.WebChromeClient() {
            override fun onConsoleMessage(cm: android.webkit.ConsoleMessage?): Boolean {
                if (cm != null && cm.messageLevel() == android.webkit.ConsoleMessage.MessageLevel.ERROR) {
                    AppLogger.e("WebViewSR", "${cm.message()} (${cm.sourceId()}:${cm.lineNumber()})")
                }
                return true
            }
        }
        // DownloadListener — intercepts file downloads
        webViewSearch.setDownloadListener { url, _, contentDisposition, mimetype, _ ->
            try {
                val fileName = safeDownloadName(android.webkit.URLUtil.guessFileName(url, contentDisposition, mimetype))
                searchCallback("window.onDownloadStarted && window.onDownloadStarted('${fileName.escapeJs()}');")
                val req = android.app.DownloadManager.Request(android.net.Uri.parse(url)).apply {
                    setTitle(fileName)
                    setDescription("Скачивание книги")
                    setNotificationVisibility(android.app.DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    setDestinationInExternalPublicDir(android.os.Environment.DIRECTORY_DOWNLOADS, fileName)
                    addRequestHeader("User-Agent", MOBILE_UA)
                    val cookies = android.webkit.CookieManager.getInstance().getCookie(url)
                    if (!cookies.isNullOrEmpty()) addRequestHeader("Cookie", cookies)
                }
                val dm = getSystemService(DOWNLOAD_SERVICE) as android.app.DownloadManager
                dm.enqueue(req)
                searchCallback("window.onDownloadDone && window.onDownloadDone('${fileName.escapeJs()}');")
            } catch (e: Exception) {
                searchCallback("window.onDownloadError && window.onDownloadError('${(e.message ?: "Ошибка").escapeJs()}');")
            }
        }
        webViewSearch.loadUrl("file:///android_asset/search.html")
    }

    private fun showSearchWebView() {
        isForumVisible = false
        isTranslatorVisible = false
        isGeminiAuthMode = false
        isSearchVisible = true
        webViewSearch.visibility = View.VISIBLE
        webViewParser.visibility = View.GONE
        webViewForum.visibility = View.GONE
        webViewTranslator.visibility = View.GONE
        webViewGeminiAuth.visibility = View.GONE
    }

    private fun searchCallback(js: String) {
        val safeJs = "try { $js } catch(e) { console.error('searchCallback error:', e); }"
        runOnUiThread { webViewSearch.evaluateJavascript(safeJs, null) }
    }

    private fun showGeminiAuthWebView() {
        isForumVisible = false
        isTranslatorVisible = false
        isGeminiAuthMode = true
        isSearchVisible = false
        webViewGeminiAuth.visibility = View.VISIBLE
        webViewParser.visibility = View.GONE
        webViewForum.visibility = View.GONE
        webViewTranslator.visibility = View.GONE
        webViewSearch.visibility = View.GONE
    }

    // ════════════════════════════════════════════════
    //  COOKIES / AUTH
    // ════════════════════════════════════════════════
    private fun saveCookies(cookies: String) {
        getSharedPreferences("4pda_cookies", MODE_PRIVATE).edit()
            .putString("cookies", cookies)
            .apply()
    }

    private fun getSavedCookies(): String? {
        return getSharedPreferences("4pda_cookies", MODE_PRIVATE).getString("cookies", null)
    }

    private fun saveUsername(username: String) {
        getSharedPreferences("4pda_cookies", MODE_PRIVATE).edit()
            .putString("username", username)
            .apply()
    }

    private fun getSavedUsername(): String? {
        return getSharedPreferences("4pda_cookies", MODE_PRIVATE).getString("username", null)
    }

    private fun restoreCookies(cookies: String) {
        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookies.split(";").forEach { cookie ->
            val trimmed = cookie.trim()
            if (trimmed.isNotEmpty()) {
                // Saved cookies are bare name=value pairs; restore the
                // attributes getCookie() does not return.
                cookieManager.setCookie(COOKIE_URL, "$trimmed; Path=/; Domain=.4pda.to; Secure")
            }
        }
        cookieManager.flush()
    }

    private fun clearCookies() {
        stopLoginWatch()
        isWaitingForLogin = false
        loginBaselineCookies = null
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()
        getSharedPreferences("4pda_cookies", MODE_PRIVATE).edit()
            .remove("cookies")
            .remove("username")
            .apply()
    }

    /**
     * Extract username from the current forum page
     */
    private fun extractUsername(view: WebView?, onDone: (() -> Unit)? = null) {
        if (view == null) {
            onDone?.invoke()
            return
        }
        view.evaluateJavascript("""
            (function() {
                var el = document.querySelector('.uname') || document.querySelector('[data-member-name]');
                if (el && el.textContent.trim()) return el.textContent.trim();
                var header = document.querySelector('#header-member-link');
                if (header && header.textContent.trim()) return header.textContent.trim();
                var profile = document.querySelector('a[href*="showuser="]');
                if (profile && profile.textContent.trim()) return profile.textContent.trim();
                return null;
            })()
        """.trimIndent()) { result ->
            val name = result?.trim('"')?.replace("\\\"", "\"")?.trim()
            if (!name.isNullOrEmpty() && name != "null") {
                saveUsername(name)
            }
            onDone?.invoke()
        }
    }

    // ════════════════════════════════════════════════
    //  UTILITY
    // ════════════════════════════════════════════════
    private fun safeDownloadName(raw: String): String {
        val cleaned = raw
            .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_")
            .trim()
            .trimStart('.')
        return cleaned.ifBlank { "download_${System.currentTimeMillis()}" }
    }

    private fun guessMimeType(fileName: String): String =
        DownloadFileNames.canonicalMimeType(fileName, "")

    private fun saveFileDirectToDownloads(
        base64: String,
        fileName: String,
        mimeType: String,
        notifyUi: Boolean
    ): Boolean {
        return try {
            val bytes = android.util.Base64.decode(base64, android.util.Base64.DEFAULT)
            require(bytes.isNotEmpty()) { "Пустые данные файла $fileName" }
            val safeName = safeDownloadName(fileName)
            // Name and MIME must describe the actual bytes, otherwise the
            // Downloads row may not be recognised/shown as a picture.
            val (correctedName, resolvedMime) =
                DownloadFileNames.correctedNameAndMime(safeName, mimeType, bytes)
            val savedName = writeBytesToDownloads(bytes, correctedName, resolvedMime)
            AppLogger.i(TAG, "Saved to Downloads: $savedName (${bytes.size} bytes, $resolvedMime)")
            if (notifyUi) {
                showSingleToast("Сохранено в Загрузки: $savedName", Toast.LENGTH_SHORT)
                parserCallback("if(window.onFileSaved) window.onFileSaved('${savedName.escapeJs()}', true, '');")
                translatorCallback("if(window.onFileSaved) window.onFileSaved('${savedName.escapeJs()}', true, '');")
            }
            true
        } catch (e: Exception) {
            AppLogger.e(TAG, "Failed saving $fileName to Downloads: ${e.message}", e)
            if (notifyUi) {
                val err = e.message ?: "Ошибка сохранения"
                showSingleToast("Ошибка сохранения: $err", Toast.LENGTH_LONG)
                parserCallback("if(window.onFileSaved) window.onFileSaved('${fileName.escapeJs()}', false, '${err.escapeJs()}');")
                translatorCallback("if(window.onFileSaved) window.onFileSaved('${fileName.escapeJs()}', false, '${err.escapeJs()}');")
            }
            false
        }
    }

    /**
     * Names already present in the public Downloads folder, as far as this
     * app is allowed to see them. Covers saved by the app itself are visible,
     * which covers the reported collision: a second `1.jpg` while the first
     * one is still in Downloads. Files owned by other apps may be hidden by
     * scoped storage, so publishing below also retries with the next free
     * name if MediaStore refuses to clear the pending flag.
     */
    private fun existingDownloadNames(): List<String> {
        return try {
            val names = mutableListOf<String>()
            contentResolver.query(
                android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                arrayOf(
                    android.provider.MediaStore.MediaColumns.DISPLAY_NAME,
                    android.provider.MediaStore.MediaColumns.RELATIVE_PATH
                ),
                null, null, null
            )?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(
                    android.provider.MediaStore.MediaColumns.DISPLAY_NAME
                )
                val pathIndex = cursor.getColumnIndex(
                    android.provider.MediaStore.MediaColumns.RELATIVE_PATH
                )
                while (cursor.moveToNext()) {
                    val path = if (pathIndex >= 0) cursor.getString(pathIndex) else null
                    val inDownloads = path == null ||
                        path.trim('/').equals(
                            android.os.Environment.DIRECTORY_DOWNLOADS,
                            ignoreCase = true
                        )
                    if (inDownloads && nameIndex >= 0) {
                        cursor.getString(nameIndex)?.takeIf { it.isNotBlank() }?.let(names::add)
                    }
                }
            }
            names
        } catch (e: Exception) {
            AppLogger.w(TAG, "Could not list Downloads names: ${e.message}")
            emptyList()
        }
    }

    /**
     * Publishes Downloads rows this app left in the pending state, renaming
     * them to the next free name when the original numeric name is taken.
     * Empty pending rows are removed: they are the inactive items without a
     * thumbnail that file managers show after a collided save.
     */
    private fun repairPendingDownloads() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) return
        synchronized(downloadsWriteLock) {
            try {
                // (id, display name, size)
                val pending = mutableListOf<Triple<Long, String, Long>>()
                contentResolver.query(
                    android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    arrayOf(
                        android.provider.MediaStore.MediaColumns._ID,
                        android.provider.MediaStore.MediaColumns.DISPLAY_NAME,
                        android.provider.MediaStore.MediaColumns.SIZE
                    ),
                    "${android.provider.MediaStore.MediaColumns.IS_PENDING} = 1",
                    null, null
                )?.use { cursor ->
                    while (cursor.moveToNext()) {
                        pending.add(
                            Triple(
                                cursor.getLong(0),
                                cursor.getString(1)?.takeIf { it.isNotBlank() } ?: "download",
                                cursor.getLong(2)
                            )
                        )
                    }
                }
                if (pending.isEmpty()) return

                // Published names only: remove one occurrence per pending
                // row, so a published 1.jpg still blocks reusing that name
                // for a pending second 1.jpg.
                val publishedNames = existingDownloadNames().toMutableList()
                for (row in pending) publishedNames.remove(row.second)
                val takenNames = publishedNames.toMutableSet()
                for (row in pending) {
                    val uri = android.content.ContentUris.withAppendedId(
                        android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        row.first
                    )
                    if (row.third <= 0L) {
                        try { contentResolver.delete(uri, null, null) } catch (_: Exception) {}
                        AppLogger.i(TAG, "Removed empty pending Downloads row: ${row.second}")
                        continue
                    }
                    val publishName = DownloadFileNames.uniqueName(row.second, takenNames)
                    val values = android.content.ContentValues().apply {
                        put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, publishName)
                        put(
                            android.provider.MediaStore.MediaColumns.MIME_TYPE,
                            DownloadFileNames.canonicalMimeType(publishName, "")
                        )
                        put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0)
                    }
                    try {
                        contentResolver.update(uri, values, null, null)
                        takenNames.add(publishName)
                        AppLogger.i(TAG, "Repaired pending Downloads row: ${row.second} -> $publishName")
                    } catch (e: Exception) {
                        AppLogger.w(TAG, "Could not repair pending ${row.second}: ${e.message}")
                    }
                }
            } catch (e: Exception) {
                AppLogger.w(TAG, "Pending Downloads repair failed: ${e.message}")
            }
        }
    }

    private fun writeBytesToDownloads(bytes: ByteArray, fileName: String, mimeType: String): String {
        // One writer at a time: "save all covers" fires several bridge calls
        // in quick succession, and parallel inserts race on the same names.
        synchronized(downloadsWriteLock) {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                val resolver = contentResolver
                val takenNames = existingDownloadNames().toMutableSet()
                val requestedName = DownloadFileNames.uniqueName(fileName, takenNames)
                takenNames.add(requestedName)

                val contentValues = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, requestedName)
                    put(android.provider.MediaStore.MediaColumns.MIME_TYPE, mimeType)
                    put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS)
                    put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = resolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, contentValues)
                    ?: throw java.io.IOException("MediaStore не вернул URI для $requestedName")
                try {
                    resolver.openOutputStream(uri)?.use { outputStream ->
                        outputStream.write(bytes)
                        outputStream.flush()
                    } ?: throw java.io.IOException("Не удалось открыть поток записи для $requestedName")

                    // Publish and verify. Clearing IS_PENDING is the step
                    // that makes the file active/visible as a picture to
                    // other apps; its result used to be ignored, so a
                    // refused publish (name already taken in Downloads)
                    // was reported as a successful save while the row
                    // stayed pending and greyed out. Retry with the next
                    // free numeric name instead of leaving it pending.
                    var lastError: Exception? = null
                    repeat(20) { publishAttempt ->
                        val publishName = if (publishAttempt == 0) {
                            requestedName
                        } else {
                            DownloadFileNames.uniqueName(fileName, takenNames)
                                .also { takenNames.add(it) }
                        }
                        val doneValues = android.content.ContentValues().apply {
                            put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, publishName)
                            put(android.provider.MediaStore.MediaColumns.MIME_TYPE, mimeType)
                            put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0)
                        }
                        val updated = try {
                            resolver.update(uri, doneValues, null, null)
                        } catch (e: Exception) {
                            lastError = e
                            AppLogger.w(TAG, "Publishing $publishName failed: ${e.message}")
                            0
                        }

                        val publishedName = resolver.query(
                            uri,
                            arrayOf(
                                android.provider.MediaStore.MediaColumns.DISPLAY_NAME,
                                android.provider.MediaStore.MediaColumns.IS_PENDING,
                                android.provider.MediaStore.MediaColumns.SIZE
                            ),
                            null, null, null
                        )?.use { cursor ->
                            if (!cursor.moveToFirst()) {
                                null
                            } else {
                                val actualName = cursor.getString(0)
                                val isPending = cursor.getInt(1)
                                val size = cursor.getLong(2)
                                // The row state is the source of truth:
                                // some devices report 0 updated rows yet
                                // still clear the pending flag.
                                if (updated == 0 && isPending == 0) {
                                    AppLogger.w(TAG, "Publish update reported 0 rows for $publishName")
                                }
                                actualName?.takeIf {
                                    isPending == 0 && size > 0L && it.isNotBlank()
                                }
                            }
                        }
                        if (publishedName != null) {
                            if (publishedName != fileName) {
                                AppLogger.i(
                                    TAG,
                                    "Downloads name collision: $fileName saved as $publishedName"
                                )
                            }
                            return publishedName
                        }
                    }
                    throw java.io.IOException(
                        "Android не опубликовал файл $fileName в Загрузках" +
                            (lastError?.message?.let { ": $it" } ?: "")
                    )
                } catch (e: Exception) {
                    try { resolver.delete(uri, null, null) } catch (_: Exception) {}
                    throw e
                }
            } else {
                @Suppress("DEPRECATION")
                val downloadsDir = android.os.Environment.getExternalStoragePublicDirectory(
                    android.os.Environment.DIRECTORY_DOWNLOADS
                )
                if (!downloadsDir.exists()) downloadsDir.mkdirs()
                // Do not silently overwrite an earlier picture with the
                // same numeric name on legacy Android either.
                val uniqueName = DownloadFileNames.uniqueName(
                    fileName,
                    downloadsDir.list()?.toSet() ?: emptySet()
                )
                val outFile = java.io.File(downloadsDir, uniqueName)
                outFile.writeBytes(bytes)
                android.media.MediaScannerConnection.scanFile(
                    this,
                    arrayOf(outFile.absolutePath),
                    arrayOf(mimeType),
                    null
                )
                return outFile.name
            }
        }
    }

    private fun sanitizeFileName(name: String): String {
        if (name.isBlank()) return name
        
        // Определяем расширение для сохранения
        val lowerName = name.lowercase()
        val doubleExtMatch = Regex("\\.(fb2|pdf|epub)\\.zip$").find(lowerName)
        
        val ext = if (doubleExtMatch != null) doubleExtMatch.value else {
            val lastIdx = name.lastIndexOf('.')
            if (lastIdx > 0) name.substring(lastIdx) else ""
        }
        
        val baseName = if (doubleExtMatch != null) {
            name.substring(0, name.length - ext.length)
        } else {
            val lastIdx = name.lastIndexOf('.')
            if (lastIdx > 0) name.substring(0, lastIdx) else name
        }
        
        // Символы-разделители: пробел, точка, подчерк, тире (все виды), скобки (все виды)
        val separatorRegex = Regex("[\\s._\\-—–\\(\\)\\[\\]\\{\\}]+")
        var cleaned = baseName.replace(separatorRegex, "_")
        
        // Убираем подчеркивания с краев
        cleaned = cleaned.trim('_')
        
        if (cleaned.isEmpty()) return name
        
        return "$cleaned$ext"
    }

    private fun translatorCallback(js: String) {
        val safeJs = "try { $js } catch(e) { console.error('translatorCallback error:', e); }"
        runOnUiThread {
            webViewTranslator.evaluateJavascript(safeJs, null)
        }
    }

    private fun parserCallback(js: String) {
        val safeJs = "try { $js } catch(e) { console.error('parserCallback error:', e); if(typeof actionLog==='function') actionLog('parserCallback error: ' + e.message, 'err'); }"
        runOnUiThread {
            webViewParser.evaluateJavascript(safeJs, null)
        }
    }

    private fun String.escapeJs(): String {
        return this.replace("\\", "\\\\")
            .replace("'", "\\'")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "")
            .replace("\u2028", "\\u2028")
            .replace("\u2029", "\\u2029")
    }

    override fun onBackPressed() {
        if (logPanel.visibility == View.VISIBLE) {
            logPanel.visibility = View.GONE
        } else if (isForumVisible) {
            // User backed out of the login page manually: stop watching,
            // showParserWebView() still refreshes the account block.
            stopLoginWatch()
            isWaitingForLogin = false
            loginBaselineCookies = null
            showParserWebView()
        } else if (isTranslatorVisible) {
            showParserWebView()
        } else if (isSearchVisible) {
            showParserWebView()
        } else if (webViewParser.canGoBack()) {
            webViewParser.goBack()
        } else {
            super.onBackPressed()
        }
    }

    override fun onDestroy() {
        stopLoginWatch()
        AppLogger.removeListener(logListener)
        webViewParser.destroy()
        webViewForum.destroy()
        webViewTranslator.destroy()
        webViewGeminiAuth.destroy()
        webViewSearch.destroy()
        super.onDestroy()
    }

    // ════════════════════════════════════════════════
    //  ВСТРОЕННЫЙ ПРОСМОТРЩИК СТРАНИЦ (для результатов поиска)
    // ════════════════════════════════════════════════
    @SuppressLint("SetJavaScriptEnabled")
    private fun openUrlInApp(url: String) {
        val dialog = android.app.Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)

        val targetHost = Uri.parse(url).host.orEmpty()
        val isZLibrary = targetHost.contains("z-lib") || targetHost.contains("z-library")
        val retainedSearchWebView = if (isZLibrary) {
            com.bookparser.app.web.search.WebViewSearcher.get().takeSessionWebView(url)
        } else null
        val wv = retainedSearchWebView ?: WebView(this)
        wv.apply {
            setBackgroundColor(0xFFFFFFFF.toInt())
            settings.javaScriptEnabled = true
            settings.javaScriptCanOpenWindowsAutomatically = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            settings.userAgentString =
                com.bookparser.app.web.search.WebViewSearcher.browserUserAgent(this@MainActivity)
        }
        AppLogger.i(
            "PageViewer",
            if (retainedSearchWebView != null) "Using Z-Library search session" else "Using new WebView"
        )
        // Куки заглушки могут выставляться из iframe челленджа — без этого пройденный
        // антибот иногда не «прилипает»
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)
        // Некоторые антибот-скрипты закрывают вкладку через window.close(), после чего
        // Android WebView остаётся на пустом about:blank. Подменяем close до запуска JS сайта.
        androidx.webkit.WebViewCompat.addDocumentStartJavaScript(
            wv,
            "window.close=function(){console.warn('window.close blocked by app');};",
            setOf("*")
        )

        val urlBar = TextView(this).apply {
            text = Uri.parse(url).host ?: url
            setTextColor(0xFFECECEC.toInt())
            textSize = 14f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(16, 0, 16, 0)
        }

        fun makeBtn(label: String, onClick: () -> Unit) = Button(this).apply {
            text = label
            textSize = 16f
            setTextColor(0xFFECECEC.toInt())
            setBackgroundColor(0x00000000)
            minWidth = 0
            minimumWidth = 0
            setPadding(28, 0, 28, 0)
            setOnClickListener { onClick() }
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setBackgroundColor(0xFF1B1E24.toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48)
            )
            addView(makeBtn("←") { if (wv.canGoBack()) wv.goBack() else dialog.dismiss() })
            addView(urlBar)
            // Фолбэк: принудительно открыть во внешнем браузере
            addView(makeBtn("🌐") {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(wv.url ?: url)))
                } catch (_: Exception) {}
            })
            addView(makeBtn("✕") { dialog.dismiss() })
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFFFFFFFF.toInt())
            layoutParams = android.view.ViewGroup.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT
            )
            addView(topBar)
        }

        val pageContainer = android.widget.FrameLayout(this).apply {
            setBackgroundColor(0xFFFFFFFF.toInt())
            addView(wv, android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT
            ))
        }
        val progress = android.widget.ProgressBar(this).apply {
            isIndeterminate = true
        }
        pageContainer.addView(progress, android.widget.FrameLayout.LayoutParams(
            dp(48), dp(48), android.view.Gravity.CENTER
        ))

        val errorView = TextView(this).apply {
            visibility = View.GONE
            gravity = android.view.Gravity.CENTER
            setTextColor(0xFF202124.toInt())
            setBackgroundColor(0xFFFFFFFF.toInt())
            textSize = 16f
            setPadding(dp(24), dp(24), dp(24), dp(24))
            setOnClickListener {
                visibility = View.GONE
                progress.visibility = View.VISIBLE
                wv.reload()
            }
        }
        pageContainer.addView(errorView, android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT
        ))
        root.addView(pageContainer, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        fun showLoadError(message: String) {
            progress.visibility = View.GONE
            errorView.text = "$message\n\nНажмите, чтобы повторить"
            errorView.visibility = View.VISIBLE
            AppLogger.e("PageViewer", "$message ($url)")
        }

        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
        var blankPageRetries = 0
        val loadTimeout = Runnable {
            if (progress.visibility == View.VISIBLE && errorView.visibility != View.VISIBLE) {
                showLoadError("Сайт не ответил за 25 секунд")
                wv.stopLoading()
            }
        }

        fun scheduleLoadTimeout() {
            mainHandler.removeCallbacks(loadTimeout)
            mainHandler.postDelayed(loadTimeout, 25_000)
        }

        fun verifyPageContent(view: WebView, loadedUrl: String?) {
            mainHandler.postDelayed({
                if (!dialog.isShowing) return@postDelayed
                view.evaluateJavascript(
                    "(function(){return JSON.stringify({title:document.title||'',text:(document.body&&document.body.innerText||'').length,html:(document.documentElement&&document.documentElement.outerHTML||'').length,url:location.href});})()"
                ) { raw ->
                    AppLogger.i("PageViewer", "Loaded $loadedUrl, DOM=$raw")
                    val emptyDocument = raw == null || raw == "null" ||
                        Regex("\\\"html\\\":(\\d+)").find(raw)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { it < 200 } != false
                    if (emptyDocument && errorView.visibility != View.VISIBLE) {
                        if (blankPageRetries++ == 0) {
                            AppLogger.w("PageViewer", "Blank document, retrying without cache: $loadedUrl")
                            progress.visibility = View.VISIBLE
                            view.reload()
                            scheduleLoadTimeout()
                        } else {
                            showLoadError("Сайт вернул пустую страницу")
                        }
                    }
                }
            }, 2_500)
        }

        wv.webViewClient = object : WebViewClient() {
            private fun blockBlankNavigation(target: String?): Boolean {
                if (target == null) return false
                val normalized = target.trim().lowercase()
                if (normalized == "about:blank" || normalized.startsWith("data:text/html,<html></html>")) {
                    AppLogger.w("PageViewer", "Blocked blank navigation from ${wv.url}")
                    return true
                }
                return false
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: android.webkit.WebResourceRequest?
            ): Boolean = blockBlankNavigation(request?.url?.toString())

            @Suppress("DEPRECATION")
            override fun shouldOverrideUrlLoading(view: WebView?, targetUrl: String?): Boolean =
                blockBlankNavigation(targetUrl)

            override fun onPageStarted(view: WebView?, startedUrl: String?, favicon: android.graphics.Bitmap?) {
                if (blockBlankNavigation(startedUrl)) {
                    view?.stopLoading()
                    return
                }
                progress.visibility = View.VISIBLE
                errorView.visibility = View.GONE
                urlBar.text = startedUrl?.let { Uri.parse(it).host } ?: urlBar.text
                AppLogger.i("PageViewer", "Opening: $startedUrl")
                scheduleLoadTimeout()
            }

            override fun onPageFinished(view: WebView?, loadedUrl: String?) {
                mainHandler.removeCallbacks(loadTimeout)
                progress.visibility = View.GONE
                urlBar.text = loadedUrl?.let { Uri.parse(it).host } ?: urlBar.text
                CookieManager.getInstance().flush()
                if (view != null) verifyPageContent(view, loadedUrl)
            }

            override fun onReceivedError(
                view: WebView?,
                request: android.webkit.WebResourceRequest?,
                error: android.webkit.WebResourceError?
            ) {
                if (request?.isForMainFrame == true) {
                    showLoadError("Не удалось открыть страницу: ${error?.description ?: "ошибка сети"}")
                }
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: android.webkit.WebResourceRequest?,
                errorResponse: android.webkit.WebResourceResponse?
            ) {
                if (request?.isForMainFrame == true) {
                    showLoadError("Сайт вернул ошибку HTTP ${errorResponse?.statusCode ?: ""}")
                }
            }

            override fun onReceivedSslError(
                view: WebView?,
                handler: android.webkit.SslErrorHandler?,
                error: android.net.http.SslError?
            ) {
                handler?.cancel()
                showLoadError("Ошибка сертификата сайта")
            }
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                progress.visibility = if (newProgress < 100 && errorView.visibility != View.VISIBLE) {
                    View.VISIBLE
                } else {
                    View.GONE
                }
            }
        }

        // Скачивание прямо со страницы книги — через DownloadManager с куками и тем же UA
        wv.setDownloadListener { dlUrl, _, contentDisposition, mimetype, _ ->
            try {
                val fileName = safeDownloadName(android.webkit.URLUtil.guessFileName(dlUrl, contentDisposition, mimetype))
                val req = android.app.DownloadManager.Request(Uri.parse(dlUrl)).apply {
                    setTitle(fileName)
                    setNotificationVisibility(android.app.DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    setDestinationInExternalPublicDir(android.os.Environment.DIRECTORY_DOWNLOADS, fileName)
                    addRequestHeader("User-Agent", wv.settings.userAgentString)
                    val cookies = CookieManager.getInstance().getCookie(dlUrl)
                    if (!cookies.isNullOrEmpty()) addRequestHeader("Cookie", cookies)
                }
                (getSystemService(DOWNLOAD_SERVICE) as android.app.DownloadManager).enqueue(req)
                showSingleToast("Скачивание: $fileName", Toast.LENGTH_SHORT)
            } catch (e: Exception) {
                showSingleToast("Ошибка скачивания: ${e.message}", Toast.LENGTH_SHORT)
            }
        }

        dialog.setContentView(root)
        dialog.setOnKeyListener { _, keyCode, event ->
            if (keyCode == android.view.KeyEvent.KEYCODE_BACK && event.action == android.view.KeyEvent.ACTION_UP) {
                if (wv.canGoBack()) { wv.goBack(); true } else { dialog.dismiss(); true }
            } else false
        }
        dialog.setOnDismissListener {
            mainHandler.removeCallbacksAndMessages(null)
            try { (wv.parent as? android.view.ViewGroup)?.removeView(wv); wv.destroy() } catch (_: Exception) {}
        }
        dialog.show()
        dialog.window?.setLayout(
            android.view.WindowManager.LayoutParams.MATCH_PARENT,
            android.view.WindowManager.LayoutParams.MATCH_PARENT
        )
        wv.loadUrl(url)
    }

    private fun dp(v: Int): Int =
        (v * resources.displayMetrics.density).toInt()

    // ════════════════════════════════════════════════
    //  SEARCH BRIDGE (JS ↔ Kotlin для поиска книг)
    // ════════════════════════════════════════════════
    inner class SearchBridge {
        private val searchManager = com.bookparser.app.web.search.BookSearchManager()

        @android.webkit.JavascriptInterface
        fun stopSearch() {
            searchManager.stopAll()
        }

        @android.webkit.JavascriptInterface
        fun deliverSearchResults(siteId: String, resultJson: String) {
            runOnUiThread {
                searchCallback("window.onSiteResults && window.onSiteResults('$siteId', $resultJson);")
            }
        }

        @android.webkit.JavascriptInterface
        fun deliverSearchError(siteId: String, message: String) {
            runOnUiThread {
                searchCallback("window.onSiteError && window.onSiteError('$siteId', '${message.escapeJs()}');")
            }
        }

        @android.webkit.JavascriptInterface
        fun searchOnSite(siteId: String, query: String, domain: String) {
            AppLogger.i("SEARCH", "[$siteId] Delegating to BookSearchManager, domain=$domain")
            searchManager.search(
                siteId = siteId,
                query = query,
                domain = domain,
                scope = lifecycleScope,
                onResult = { id, json -> deliverSearchResults(id, json) },
                onError = { id, msg -> deliverSearchError(id, msg) }
            )
        }

        /** Скачивает файл в папку Downloads */
        @android.webkit.JavascriptInterface
        fun downloadFile(url: String, label: String, fileName: String) {
            runOnUiThread {
                try {
                    val safeName = safeDownloadName(fileName)
                    val req = android.app.DownloadManager.Request(android.net.Uri.parse(url)).apply {
                        setTitle(safeName)
                        setDescription("Скачивание книги")
                        setNotificationVisibility(android.app.DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                        setDestinationInExternalPublicDir(android.os.Environment.DIRECTORY_DOWNLOADS, safeName)
                        addRequestHeader("User-Agent", MOBILE_UA)
                        val cookies = android.webkit.CookieManager.getInstance().getCookie(url)
                        if (!cookies.isNullOrEmpty()) addRequestHeader("Cookie", cookies)
                    }
                    val dm = getSystemService(DOWNLOAD_SERVICE) as android.app.DownloadManager
                    dm.enqueue(req)
                    searchCallback("window.onDownloadDone && window.onDownloadDone('${safeName.escapeJs()}');")
                } catch (e: Exception) {
                    searchCallback("window.onDownloadError && window.onDownloadError('${(e.message ?: "Ошибка").escapeJs()}');")
                }
            }
        }

        /**
         * Открывает URL во встроенном просмотрщике приложения.
         * ВАЖНО: антибот-заглушка Z-Library ("Один момент…") уже пройдена
         * скрытым WebView во время поиска, и её куки лежат в CookieManager
         * приложения с привязкой к MOBILE_UA. Внешний браузер этих кук не
         * видит и виснет на заглушке, поэтому открываем страницу внутри.
         */
        @android.webkit.JavascriptInterface
        fun openInBrowser(url: String) {
            runOnUiThread { openUrlInApp(url) }
        }

        /** Возвращает сохранённые домены из SharedPreferences */
        @android.webkit.JavascriptInterface
        fun getDomains(): String {
            return getSharedPreferences("book_search", MODE_PRIVATE)
                .getString("domains", "{}") ?: "{}"
        }

        /** Сохраняет кастомные домены в SharedPreferences */
        @android.webkit.JavascriptInterface
        fun setDomains(json: String) {
            getSharedPreferences("book_search", MODE_PRIVATE).edit()
                .putString("domains", json)
                .apply()
        }

        /** Возвращает заголовок книги для предзаполнения поиска (опционально) */
        @android.webkit.JavascriptInterface
        fun getInitialQuery(): String {
            return pendingSearchBookTitle ?: ""
        }

        /** Возвращает пользователя на экран парсера */
        @android.webkit.JavascriptInterface
        fun returnToParser() {
            runOnUiThread { showParserWebView() }
        }
    }
}

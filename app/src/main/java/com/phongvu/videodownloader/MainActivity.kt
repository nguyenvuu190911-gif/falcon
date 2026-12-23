package com.phongvu.videodownloader

import android.app.Dialog
import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.json.JSONTokener

/**
 * Android Main Activity — VU DOWNLOADER FINAL v6.1 Native Standalone Edition.
 * Hosts the offline Liquid Glass WebView UI, handles Share/View intents, runtime permissions,
 * safe JSON-escaped JS bridge callbacks, and Android 14 Foreground Service coordination.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private val downloadEngine by lazy { DownloadEngine(applicationContext) }

    private var pageReady = false
    private var initialDataPushed = false
    private var pendingIncomingUrl: String? = null
    private var lastDownloadedUri: Uri? = null
    private var lastDownloadedMime: String = "video/mp4"
    private val deferredHydrateRunnable = Runnable { pushInitialPageData() }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ -> }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        @Suppress("DEPRECATION")
        window.statusBarColor = 0xFF020612.toInt()
        @Suppress("DEPRECATION")
        window.navigationBarColor = 0xFF020612.toInt()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        // Request highest supported display refresh rate (120Hz on Redmi K40 & modern AMOLED panels)
        try {
            val disp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) display
            else @Suppress("DEPRECATION") windowManager.defaultDisplay
            val curMode = disp?.mode
            val bestMode = disp?.supportedModes
                ?.filter { curMode == null || (it.physicalWidth == curMode.physicalWidth && it.physicalHeight == curMode.physicalHeight) }
                ?.maxByOrNull { it.refreshRate }
            if (bestMode != null) {
                window.attributes = window.attributes.apply {
                    preferredDisplayModeId = bestMode.modeId
                }
            }
        } catch (_: Exception) {
        }


        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            settings.allowContentAccess = true
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.mediaPlaybackRequiresUserGesture = false
            setBackgroundColor(0xFF020612.toInt())

            webChromeClient = object : WebChromeClient() {
                private val darkPoster by lazy {
                    Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).apply {
                        eraseColor(0xFF020612.toInt())
                    }
                }

                override fun getDefaultVideoPoster(): Bitmap = darkPoster
            }
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    pageReady = true
                    if (immersiveIntro) {
                        // Keep CPU/GPU/main thread 100% clear during the opening 2.2s dust particles
                        webView.removeCallbacks(deferredHydrateRunnable)
                        webView.postDelayed(deferredHydrateRunnable, 2200L)
                    } else {
                        pushInitialPageData()
                    }
                }

                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val uri = request?.url ?: return false
                    if (uri.scheme == "http" || uri.scheme == "https") {
                        try {
                            startActivity(Intent(Intent.ACTION_VIEW, uri))
                        } catch (_: Exception) {
                        }
                        return true
                    }
                    return false
                }
            }
            addJavascriptInterface(WebAppBridge(), "AndroidBridge")
        }

        // Wrap WebView inside a FrameLayout container: Android WebView ignores padding set directly on itself,
        // so applying systemBars + displayCutout + ime insets to the parent container prevents top/bottom overlap on all Android 10-15 / HyperOS devices!
        val rootContainer = FrameLayout(this).apply {
            setBackgroundColor(0xFF020612.toInt())
            addView(
                webView,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
        }

        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
            )
            if (immersiveIntro) view.setPadding(0, 0, 0, 0)
            else view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }

        setContentView(rootContainer)
        ViewCompat.requestApplyInsets(rootContainer)
        val direct = savedInstanceState != null || intent.action == Intent.ACTION_SEND ||
            intent.action == Intent.ACTION_VIEW || android.provider.Settings.Global.getFloat(
                contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f
            ) == 0f
        if (!direct) {
            immersiveIntro = true
            WindowInsetsControllerCompat(window, window.decorView).apply {
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(WindowInsetsCompat.Type.systemBars())
            }
            ViewCompat.requestApplyInsets(rootContainer)
        } else {
            PhongVuApp.releaseStartupGate()
        }
        webView.loadUrl("file:///android_asset/index.html" + if (direct) "#direct" else "")
        webView.postDelayed(permissionFallback, 12500L)

        DownloadForegroundService.onCancelRequested = {
            downloadEngine.cancel()
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (immersiveIntro) {
                    webView.evaluateJavascript("if(window.dismissFalconIntro) window.dismissFalconIntro()", null)
                    return
                }
                webView.evaluateJavascript("window.onAndroidBackPressed ? window.onAndroidBackPressed() : false;") { result ->
                    if (result != "true") {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                        isEnabled = true
                    }
                }
            }
        })

        handleIncomingIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        if (pageReady && !immersiveIntro) {
            checkClipboardAutoPaste()
            pushHistory()
        }
    }

    override fun onPostResume() {
        super.onPostResume()
        if (launchReady) finishIntro()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onDestroy() {
        if (::webView.isInitialized) {
            webView.removeCallbacks(deferredHydrateRunnable)
            webView.removeCallbacks(permissionFallback)
        }
        DownloadForegroundService.onCancelRequested = null
        super.onDestroy()
    }

    private var immersiveIntro = false
    private var launchReady = false
    private var permissionsRequested = false
    private val permissionFallback = Runnable { finishIntro() }

    private fun pushInitialPageData() {
        if (initialDataPushed || !pageReady || isDestroyed || isFinishing) return
        initialDataPushed = true
        if (::webView.isInitialized) webView.removeCallbacks(deferredHydrateRunnable)
        pushEngineStatus()
        pushHistory()
        pendingIncomingUrl?.let { pending ->
            pendingIncomingUrl = null
            evalJs("window.setIncomingUrl(${JSONObject.quote(pending)});")
        }
        if (!immersiveIntro) {
            checkClipboardAutoPaste()
        }
    }

    private fun finishIntro() {
        val wasImmersive = immersiveIntro
        PhongVuApp.releaseStartupGate()
        if (immersiveIntro && !isDestroyed && !isFinishing) {
            immersiveIntro = false
            WindowInsetsControllerCompat(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
            ViewCompat.requestApplyInsets(window.decorView)
        }
        pushInitialPageData()
        launchReady = true
        if (wasImmersive && pageReady) {
            checkClipboardAutoPaste()
        }
        if (permissionsRequested || isFinishing || isDestroyed ||
            !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return
        permissionsRequested = true
        webView.removeCallbacks(permissionFallback)
        requestRequiredPermissions()
    }

    private fun requestRequiredPermissions() {
        val toRequest = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                toRequest.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
            ) {
                toRequest.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }
        if (toRequest.isNotEmpty()) {
            permissionLauncher.launch(toRequest.toTypedArray())
        }
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        val incomingText: String? = when (intent.action) {
            Intent.ACTION_SEND -> if (intent.type == "text/plain") intent.getStringExtra(Intent.EXTRA_TEXT) else null
            Intent.ACTION_VIEW -> intent.dataString
            else -> null
        }
        if (incomingText.isNullOrBlank()) return

        if (pageReady) {
            evalJs("window.setIncomingUrl(${JSONObject.quote(incomingText)});")
        } else {
            pendingIncomingUrl = incomingText
        }
    }

    private fun checkClipboardAutoPaste() {
        try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = clipboard.primaryClip
            if (clip != null && clip.itemCount > 0) {
                val text = clip.getItemAt(0).text?.toString() ?: ""
                if (text.contains("http://") || text.contains("https://")) {
                    evalJs("window.onClipboardDetected(${JSONObject.quote(text)});")
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun pushEngineStatus() {
        lifecycleScope.launch {
            try {
                val info = downloadEngine.getEngineInfo()
                evalJs("window.onEngineStatus(${info});")
            } catch (_: Exception) {
            }
        }
    }

    private fun pushHistory() {
        val json = DownloadHistoryStore.getAllJson(this)
        evalJs("window.onHistoryLoaded($json);")
    }

    private fun evalJs(script: String) {
        runOnUiThread {
            try {
                webView.evaluateJavascript(script, null)
            } catch (_: Exception) {
            }
        }
    }

    private fun sendServiceCommand(intent: Intent, startForeground: Boolean = false) {
        try {
            if (startForeground) {
                ContextCompat.startForegroundService(this, intent)
            } else {
                startService(intent)
            }
        } catch (_: Exception) {
        }
    }

    inner class WebAppBridge {
        @JavascriptInterface
        fun onIntroFinished() {
            runOnUiThread { finishIntro() }
        }

        @JavascriptInterface
        fun readClipboard(): String {
            return try {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString() ?: ""
            } catch (_: Exception) {
                ""
            }
        }

        @JavascriptInterface
        fun copyToClipboard(label: String, text: String): Boolean {
            return try {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText(label.ifBlank { "PhongVu" }, text))
                true
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun analyzeUrl(rawUrl: String) {
            lifecycleScope.launch {
                try {
                    val info = downloadEngine.analyzeUrl(rawUrl)
                    evalJs("window.onAnalyzeResult(${info});")
                } catch (e: Exception) {
                    evalJs("window.onAnalyzeError(${JSONObject.quote(e.localizedMessage ?: "Không thể phân tích link")});")
                }
            }
        }

        @JavascriptInterface
        fun startDownloadJson(optionsJson: String) {
            val opts = try {
                val j = JSONObject(optionsJson)
                DownloadConfigBuilder.DownloadOptions(
                    url = j.optString("url", ""),
                    quality = j.optString("quality", "max"),
                    mode = j.optString("mode", "mp4"),
                    audioTrack = j.optString("audioTrack", "auto"),
                    subtitleMode = j.optString("subtitleMode", "off"),
                    useAria2 = j.optBoolean("useAria2", true),
                    engineMode = j.optString("engineMode", "native"),
                    muxPhotoAudio = j.optBoolean("muxPhotoAudio", true)
                )
            } catch (e: Exception) {
                evalJs("window.onDownloadError(${JSONObject.quote("Cấu hình tải không hợp lệ: ${e.message}")});")
                return
            }

            val startIntent = Intent(this@MainActivity, DownloadForegroundService::class.java).apply {
                action = DownloadForegroundService.ACTION_START
                putExtra(DownloadForegroundService.EXTRA_TITLE, "FALCON · Đang tải...")
            }
            sendServiceCommand(startIntent, startForeground = true)

            PhongVuApp.instance.appScope.launch {
                var lastNotifTime = 0L
                downloadEngine.startDownload(opts, object : DownloadEngine.DownloadCallback {
                    override fun onStart(title: String, platform: String) {
                        evalJs("window.onDownloadStarted(${JSONObject.quote(title)}, ${JSONObject.quote(platform)});")
                    }

                    override fun onProgress(
                        percentage: Int,
                        speedText: String,
                        etaText: String,
                        sizeText: String,
                        logText: String
                    ) {
                        val now = System.currentTimeMillis()
                        if (now - lastNotifTime >= 600L || percentage >= 98) {
                            lastNotifTime = now
                            val updateIntent = Intent(this@MainActivity, DownloadForegroundService::class.java).apply {
                                action = DownloadForegroundService.ACTION_UPDATE
                                putExtra(DownloadForegroundService.EXTRA_TITLE, "Đang tải ($percentage%)")
                                putExtra(DownloadForegroundService.EXTRA_PROGRESS, percentage)
                                putExtra(DownloadForegroundService.EXTRA_STATUS, "$percentage% · ${speedText.ifBlank { logText }}")
                            }
                            sendServiceCommand(updateIntent)
                        }

                        val payload = JSONObject().apply {
                            put("pct", percentage)
                            put("speed", speedText)
                            put("eta", etaText)
                            put("size", sizeText)
                            put("log", logText)
                        }
                        evalJs("window.onDownloadProgress($payload);")
                    }

                    override fun onComplete(item: DownloadHistoryStore.HistoryItem, extraSubCount: Int) {
                        lastDownloadedUri = Uri.parse(item.uri)
                        lastDownloadedMime = item.mimeType

                        val doneIntent = Intent(this@MainActivity, DownloadForegroundService::class.java).apply {
                            action = DownloadForegroundService.ACTION_COMPLETE
                            putExtra(DownloadForegroundService.EXTRA_TITLE, item.title)
                            putExtra(DownloadForegroundService.EXTRA_SAVED_URI, item.uri)
                            putExtra(DownloadForegroundService.EXTRA_MIME_TYPE, item.mimeType)
                        }
                        sendServiceCommand(doneIntent)

                        val payload = item.toJson().apply {
                            put("extraSubCount", extraSubCount)
                        }
                        evalJs("window.onDownloadCompleted($payload);")
                        pushHistory()
                        runOnUiThread {
                            val subNote = if (extraSubCount > 0) " (+$extraSubCount phụ đề .srt)" else ""
                            Toast.makeText(
                                this@MainActivity,
                                "Tải xong! Đã lưu vào Bộ sưu tập$subNote",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }

                    override fun onError(errorMsg: String) {
                        val stopIntent = Intent(this@MainActivity, DownloadForegroundService::class.java).apply {
                            action = DownloadForegroundService.ACTION_STOP
                        }
                        sendServiceCommand(stopIntent)
                        evalJs("window.onDownloadError(${JSONObject.quote(errorMsg)});")
                    }
                })
            }
        }

        @JavascriptInterface
        fun cancelDownload() {
            downloadEngine.cancel()
            val stopIntent = Intent(this@MainActivity, DownloadForegroundService::class.java).apply {
                action = DownloadForegroundService.ACTION_STOP
            }
            sendServiceCommand(stopIntent)
        }

        @JavascriptInterface
        fun openMedia(uriStr: String, mimeType: String) {
            val uri = if (uriStr.isBlank()) lastDownloadedUri else Uri.parse(uriStr)
            val mime = mimeType.ifBlank { lastDownloadedMime }
            if (uri != null) {
                runOnUiThread { ShareHelper.openMedia(this@MainActivity, uri, mime) }
            }
        }

        @JavascriptInterface
        fun openMultiTrackPlayer(uriStr: String, mimeType: String) {
            val uri = if (uriStr.isBlank()) lastDownloadedUri else Uri.parse(uriStr)
            val mime = mimeType.ifBlank { lastDownloadedMime }
            if (uri != null) {
                runOnUiThread { ShareHelper.openInMultiTrackPlayer(this@MainActivity, uri, mime) }
            }
        }

        @JavascriptInterface
        fun shareMedia(uriStr: String, target: String, mimeType: String) {
            val uri = if (uriStr.isBlank()) lastDownloadedUri else Uri.parse(uriStr)
            val mime = mimeType.ifBlank { lastDownloadedMime }
            if (uri == null) return
            val pkgs = when (target.lowercase()) {
                "capcut" -> ShareHelper.PACKAGES_CAPCUT
                "tiktok" -> ShareHelper.PACKAGES_TIKTOK
                "zalo" -> ShareHelper.PACKAGES_ZALO
                "facebook" -> ShareHelper.PACKAGES_FACEBOOK
                else -> emptyList()
            }
            runOnUiThread { ShareHelper.shareToApp(this@MainActivity, uri, pkgs, mime) }
        }

        @JavascriptInterface
        fun openGallery() {
            runOnUiThread { ShareHelper.openGallery(this@MainActivity) }
        }

        @JavascriptInterface
        fun getHistory(): String = DownloadHistoryStore.getAllJson(this@MainActivity)

        @JavascriptInterface
        fun deleteHistoryItem(id: String, deleteFile: Boolean) {
            DownloadHistoryStore.deleteItem(this@MainActivity, id, deleteFile)
            pushHistory()
        }

        @JavascriptInterface
        fun saveCookies(rawText: String) {
            lifecycleScope.launch {
                try {
                    val count = CookiesManager.saveCookies(this@MainActivity, rawText)
                    val res = JSONObject().apply {
                        put("ok", true)
                        put("count", count)
                    }
                    evalJs("window.onCookiesSaved($res);")
                    pushEngineStatus()
                } catch (e: Exception) {
                    val res = JSONObject().apply {
                        put("ok", false)
                        put("error", e.localizedMessage ?: "Cookies không hợp lệ")
                    }
                    evalJs("window.onCookiesSaved($res);")
                }
            }
        }

        @JavascriptInterface
        fun clearCookies() {
            CookiesManager.clearCookies(this@MainActivity)
            pushEngineStatus()
            evalJs("window.onCookiesSaved({ok:true,count:0,cleared:true});")
        }

        @JavascriptInterface
        fun updateYtDlp(nightly: Boolean) {
            lifecycleScope.launch {
                try {
                    val res = downloadEngine.updateYtDlp(nightly)
                    evalJs("window.onYtDlpUpdated($res);")
                    pushEngineStatus()
                } catch (e: Exception) {
                    val err = JSONObject().apply {
                        put("status", "ERROR")
                        put("error", e.localizedMessage ?: "Không thể cập nhật yt-dlp")
                    }
                    evalJs("window.onYtDlpUpdated($err);")
                }
            }
        }

        @JavascriptInterface
        fun refreshEngineStatus() {
            pushEngineStatus()
        }

        @JavascriptInterface
        fun openSocialLogin(platform: String) {
            runOnUiThread {
                showSocialLoginDialog(platform.lowercase())
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun showSocialLoginDialog(platform: String) {
        val normPlat = when (platform.lowercase()) {
            "facebook", "fb" -> "facebook"
            "linkedin", "li" -> "linkedin"
            "twitter", "x" -> "twitter"
            else -> "instagram"
        }
        val displayName = when (normPlat) {
            "facebook" -> "Facebook"
            "linkedin" -> "LinkedIn"
            "twitter" -> "X (Twitter)"
            else -> "Instagram"
        }
        val titleStr = "Đăng nhập $displayName"
        val rawDefaultUa = try { WebSettings.getDefaultUserAgent(this) } catch (_: Exception) { "" }
        var isDesktopMode = false
        var autoDesktopFallbackUsed = false
        val loginUrl = WebViewStealthHelper.selectLoginUrl(normPlat, desktopMode = false)
        val cookieUrls = when (normPlat) {
            "facebook" -> listOf("https://www.facebook.com", "https://m.facebook.com", "https://facebook.com", "https://web.facebook.com")
            "linkedin" -> listOf("https://www.linkedin.com", "https://linkedin.com", "https://m.linkedin.com")
            "twitter" -> listOf("https://x.com", "https://www.x.com", "https://mobile.x.com", "https://twitter.com", "https://www.twitter.com")
            else -> listOf("https://www.instagram.com", "https://instagram.com", "https://i.instagram.com")
        }
        val targetDomain = when (normPlat) {
            "facebook" -> ".facebook.com"
            "linkedin" -> ".linkedin.com"
            "twitter" -> ".x.com"
            else -> ".instagram.com"
        }
        val clearHost = when (normPlat) {
            "facebook" -> "https://www.facebook.com"
            "linkedin" -> "https://www.linkedin.com"
            "twitter" -> "https://x.com"
            else -> "https://www.instagram.com"
        }
        val authCookieKey = when (normPlat) {
            "facebook" -> "c_user"
            "linkedin" -> "li_at"
            "twitter" -> "auth_token"
            else -> "sessionid"
        }

        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)

        // If our CookiesManager had cleared an expired session, also expire the stale WebView auth cookie
        // so the platform shows a real fresh login screen instead of bouncing in a loop!
        val hadSavedSession = CookiesManager.hasSessionFor(this, normPlat)
        val preCombined = cookieUrls.mapNotNull { cm.getCookie(it) }.joinToString("; ")
        val initialAuthVal = CookiesManager.extractCookieValue(preCombined, authCookieKey)
        if (!hadSavedSession && initialAuthVal.isNotEmpty()) {
            cm.setCookie(clearHost, "$authCookieKey=; Max-Age=0; path=/; domain=$targetDomain")
            if (normPlat == "facebook") {
                cm.setCookie(clearHost, "xs=; Max-Age=0; path=/; domain=$targetDomain")
            }
            cm.flush()
        }
        val baselineAuthVal = if (!hadSavedSession) "" else initialAuthVal

        val dialog = Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        var captured = false
        var currentPageUrl = loginUrl
        val pollHandler = Handler(Looper.getMainLooper())

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF060A10.toInt())
        }

        val dp = resources.displayMetrics.density
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xFF0F1724.toInt())
            setPadding((12 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt(), (10 * dp).toInt())
        }

        val closeBtn = Button(this).apply {
            text = "← Đóng"
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.TRANSPARENT)
            textSize = 13f
            setOnClickListener { dialog.dismiss() }
        }

        val titleTv = TextView(this).apply {
            text = titleStr
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        lateinit var loginWebView: WebView

        fun tryCaptureCookies(manual: Boolean): Boolean {
            if (captured) return true
            cm.flush()
            val combined = cookieUrls.mapNotNull { cm.getCookie(it) }.joinToString("; ")
            val hasValidAuth = CookiesManager.hasValidAuthCookie(normPlat, combined)
            val newAuthVal = CookiesManager.extractCookieValue(combined, authCookieKey)
            val stillOnLoginPage = (currentPageUrl.contains("/accounts/login", ignoreCase = true) ||
                currentPageUrl.contains("/login", ignoreCase = true) ||
                currentPageUrl.contains("/i/flow/login", ignoreCase = true) ||
                currentPageUrl.contains("/uas/login", ignoreCase = true)) &&
                !currentPageUrl.contains("save-device", ignoreCase = true)

            // Anti-loop rule:
            // Auto-capture ONLY when we have a genuinely valid non-empty auth cookie AND either:
            //  - it is a newly created session (different from stale baseline), OR
            //  - user has finished navigating past the /login screen!
            val allowAutoCapture = hasValidAuth && (
                (newAuthVal.isNotEmpty() && newAuthVal != baselineAuthVal) ||
                    (!stillOnLoginPage && !hadSavedSession)
                )

            if (allowAutoCapture || (manual && hasValidAuth)) {
                val cleanMobileUa = WebViewStealthHelper.sanitizeWebViewUserAgent(rawDefaultUa)
                if (cleanMobileUa.isNotBlank()) CookiesManager.saveWebViewUserAgent(this@MainActivity, cleanMobileUa)
                var count = CookiesManager.mergeDomainCookies(this@MainActivity, targetDomain, combined)
                if (normPlat == "twitter") {
                    count = CookiesManager.mergeDomainCookies(this@MainActivity, ".twitter.com", combined)
                }
                if (count > 0) {
                    captured = true
                    dialog.dismiss()
                    pushEngineStatus()
                    Toast.makeText(
                        this@MainActivity,
                        "Đã kết nối $displayName thành công!",
                        Toast.LENGTH_SHORT
                    ).show()
                    evalJs("window.onSocialLoginSuccess && window.onSocialLoginSuccess(${JSONObject.quote(normPlat)});")
                    return true
                }
            }
            if (manual) {
                Toast.makeText(
                    this@MainActivity,
                    "Hãy hoàn tất đăng nhập $displayName trước khi bấm Lưu!",
                    Toast.LENGTH_SHORT
                ).show()
            }
            return false
        }

        var modeBtn: Button? = null
        if (normPlat == "facebook") {
            modeBtn = Button(this).apply {
                text = "PC"
                setTextColor(0xFF93C5FD.toInt())
                setBackgroundColor(Color.TRANSPARENT)
                textSize = 12f
                minWidth = 0
                minimumWidth = 0
                setPadding((8 * dp).toInt(), (4 * dp).toInt(), (8 * dp).toInt(), (4 * dp).toInt())
                setOnClickListener {
                    isDesktopMode = !isDesktopMode
                    text = if (isDesktopMode) "Mobile" else "PC"
                    val targetUa = WebViewStealthHelper.selectLoginUserAgent(normPlat, rawDefaultUa, isDesktopMode)
                    val targetUrl = WebViewStealthHelper.selectLoginUrl(normPlat, isDesktopMode)
                    WebViewStealthHelper.applyLoginStealth(loginWebView, targetUa)
                    loginWebView.loadUrl(targetUrl, WebViewStealthHelper.STEALTH_HEADERS)
                }
            }
        }

        val reloadBtn = Button(this).apply {
            text = "↻"
            setTextColor(0xFF93C5FD.toInt())
            setBackgroundColor(Color.TRANSPARENT)
            textSize = 16f
            minWidth = 0
            minimumWidth = 0
            setPadding((8 * dp).toInt(), (4 * dp).toInt(), (8 * dp).toInt(), (4 * dp).toInt())
            setOnClickListener {
                val curUrl = loginWebView.url
                if (curUrl.isNullOrBlank() || curUrl.startsWith("about:") || curUrl.startsWith("data:")) {
                    loginWebView.loadUrl(
                        currentPageUrl.ifBlank { WebViewStealthHelper.selectLoginUrl(normPlat, isDesktopMode) },
                        WebViewStealthHelper.STEALTH_HEADERS
                    )
                } else {
                    loginWebView.reload()
                }
            }
        }

        val saveBtn = Button(this).apply {
            text = "✓ Lưu"
            setTextColor(0xFF20D775.toInt())
            setBackgroundColor(Color.TRANSPARENT)
            textSize = 13f
            setOnClickListener { tryCaptureCookies(manual = true) }
        }

        topBar.addView(closeBtn)
        topBar.addView(titleTv)
        modeBtn?.let { topBar.addView(it) }
        topBar.addView(reloadBtn)
        topBar.addView(saveBtn)

        loginWebView = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            WebViewStealthHelper.applyLoginStealth(
                this,
                WebViewStealthHelper.selectLoginUserAgent(normPlat, rawDefaultUa, isDesktopMode)
            )
            cm.setAcceptThirdPartyCookies(this, true)
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val uri = request?.url ?: return false
                    val scheme = uri.scheme?.lowercase().orEmpty()
                    return scheme != "http" && scheme != "https" && scheme != "about" && scheme != "blob" && scheme != "data"
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (!url.isNullOrBlank()) currentPageUrl = url
                    tryCaptureCookies(manual = false)
                    if (normPlat == "facebook" && !captured && !isDesktopMode && !autoDesktopFallbackUsed && dialog.isShowing) {
                        val checkJs = "(function(){var f=!!document.querySelector('input[name=\"email\"],input[name=\"pass\"],#m_login_email,input[type=\"password\"]');var t=(document.body&&document.body.innerText?document.body.innerText:'').slice(0,700);return JSON.stringify({hasForm:f,text:t});})();"
                        view?.evaluateJavascript(checkJs) { raw ->
                            if (captured || !dialog.isShowing || isDesktopMode || autoDesktopFallbackUsed) return@evaluateJavascript
                            val parsed = try {
                                when (val v = JSONTokener(raw?.trim().orEmpty()).nextValue()) {
                                    is JSONObject -> v
                                    is String -> JSONObject(v)
                                    else -> null
                                }
                            } catch (_: Exception) {
                                null
                            } ?: return@evaluateJavascript
                            val hasForm = parsed.optBoolean("hasForm", false)
                            val bodyText = parsed.optString("text", "")
                            if (!hasForm && WebViewStealthHelper.isFacebookUnsupportedBrowserPage(url, bodyText)) {
                                autoDesktopFallbackUsed = true
                                isDesktopMode = true
                                modeBtn?.text = "Mobile"
                                WebViewStealthHelper.applyLoginStealth(
                                    loginWebView,
                                    WebViewStealthHelper.DESKTOP_CHROME_UA
                                )
                                Toast.makeText(
                                    this@MainActivity,
                                    "Đang tự chuyển sang giao diện Facebook PC...",
                                    Toast.LENGTH_SHORT
                                ).show()
                                val desktopUrl = WebViewStealthHelper.selectLoginUrl("facebook", desktopMode = true)
                                loginWebView.loadUrl(desktopUrl, WebViewStealthHelper.STEALTH_HEADERS)
                            }
                        }
                    }
                }
            }
        }

        // Poll every 1s for React SPA logins (Instagram/Facebook often set sessionid via XHR without full page reload!)
        val pollTask = object : Runnable {
            override fun run() {
                if (captured || !dialog.isShowing) return
                val u = try { loginWebView.url.orEmpty() } catch (_: Exception) { "" }
                if (u.isNotBlank()) currentPageUrl = u
                if (!tryCaptureCookies(manual = false)) {
                    pollHandler.postDelayed(this, 1000L)
                }
            }
        }

        root.addView(topBar)
        root.addView(loginWebView)

        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }

        dialog.setContentView(root)
        dialog.setOnDismissListener {
            pollHandler.removeCallbacksAndMessages(null)
            try {
                loginWebView.stopLoading()
                loginWebView.destroy()
            } catch (_: Exception) {
            }
        }
        dialog.show()
        loginWebView.loadUrl(loginUrl, WebViewStealthHelper.STEALTH_HEADERS)
        pollHandler.postDelayed(pollTask, 1500L)
    }
}

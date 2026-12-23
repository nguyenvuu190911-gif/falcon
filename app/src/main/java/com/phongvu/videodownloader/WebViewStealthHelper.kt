package com.phongvu.videodownloader

import android.annotation.SuppressLint
import android.webkit.WebView
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature

/**
 * Strips Android WebView fingerprints (`; wv`, `Version/4.0`, `X-Requested-With: <pkg>`)
 * and selects clean browser User-Agents + URLs for social login and offscreen scraping WebViews.
 */
object WebViewStealthHelper {

    const val FACEBOOK_IOS_MOBILE_UA =
        "Mozilla/5.0 (iPhone; CPU iPhone OS 18_3 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.3 Mobile/15E148 Safari/604.1"

    const val DESKTOP_CHROME_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"

    const val FALLBACK_MOBILE_CHROME_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Mobile Safari/537.36"

    val STEALTH_HEADERS: Map<String, String> = mapOf("X-Requested-With" to "")

    private val WV_TOKEN_REGEX = Regex(";\\s*wv\\b", RegexOption.IGNORE_CASE)
    private val VERSION_TOKEN_REGEX = Regex("Version/\\d+(?:\\.\\d+)*\\s*", RegexOption.IGNORE_CASE)
    private val MULTI_SPACE_REGEX = Regex("\\s{2,}")
    private val CHROME_MAJOR_REGEX = Regex("Chrome/(\\d+)")

    fun sanitizeWebViewUserAgent(rawUa: String): String {
        val trimmed = rawUa.trim()
        if (trimmed.isEmpty()) return FALLBACK_MOBILE_CHROME_UA

        val cleaned = trimmed
            .replace(WV_TOKEN_REGEX, "")
            .replace(VERSION_TOKEN_REGEX, "")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()

        val chromeMajor = CHROME_MAJOR_REGEX.find(cleaned)?.groupValues?.getOrNull(1)?.toIntOrNull()
        return if (chromeMajor == null || chromeMajor < 120) {
            FALLBACK_MOBILE_CHROME_UA
        } else {
            cleaned
        }
    }

    fun selectLoginUserAgent(platform: String, rawDefaultUa: String, desktopMode: Boolean): String {
        if (desktopMode) return DESKTOP_CHROME_UA
        return if (platform.equals("facebook", ignoreCase = true)) {
            FACEBOOK_IOS_MOBILE_UA
        } else {
            sanitizeWebViewUserAgent(rawDefaultUa)
        }
    }

    fun selectLoginUrl(platform: String, desktopMode: Boolean): String {
        return when (platform.lowercase()) {
            "facebook" -> if (desktopMode) "https://www.facebook.com/login/" else "https://m.facebook.com/login/"
            "linkedin" -> "https://www.linkedin.com/login"
            "twitter" -> "https://x.com/i/flow/login"
            else -> "https://www.instagram.com/accounts/login/"
        }
    }

    fun isFacebookUnsupportedBrowserPage(url: String?, bodyText: String?): Boolean {
        val u = url.orEmpty().lowercase()
        val b = bodyText.orEmpty().lowercase()
        return u.contains("unsupportedbrowser") ||
            u.contains("/lite/") ||
            b.contains("trình duyệt này không hỗ trợ") ||
            b.contains("this browser is not supported") ||
            b.contains("browser is not supported") ||
            b.contains("tải ứng dụng facebook lite") ||
            b.contains("download facebook lite")
    }

    @SuppressLint("RestrictedApi")
    fun suppressRequestedWith(webView: WebView) {
        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
                WebSettingsCompat.setRequestedWithHeaderOriginAllowList(webView.settings, emptySet())
            }
        } catch (_: Exception) {
        }
    }

    fun applyLoginStealth(webView: WebView, userAgent: String) {
        suppressRequestedWith(webView)
        webView.settings.apply {
            userAgentString = userAgent
            builtInZoomControls = true
            displayZoomControls = false
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(false)
        }
    }
}

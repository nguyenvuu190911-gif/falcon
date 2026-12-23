package com.phongvu.videodownloader

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Manages optional Netscape cookies.txt for YouTube 18+/Members, Instagram, Douyin, Facebook.
 * Automatically converts Cookie-Editor JSON exports into valid Netscape format.
 */
object CookiesManager {

    private const val FILE_NAME = "yt_cookies.txt"
    private const val PREFS_NAME = "pv_social_auth_meta"
    private const val KEY_WEBVIEW_UA = "webview_ua"

    fun getCookiesFile(context: Context): File = File(context.filesDir, FILE_NAME)

    fun saveWebViewUserAgent(context: Context, userAgent: String) {
        if (userAgent.isBlank()) return
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_WEBVIEW_UA, userAgent.trim())
            .apply()
    }

    fun getWebViewUserAgent(context: Context): String {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_WEBVIEW_UA, "")
            .orEmpty()
    }

    fun hasCookies(context: Context): Boolean {
        val f = getCookiesFile(context)
        return f.exists() && f.length() > 20
    }

    fun getCookieLineCount(context: Context): Int {
        val f = getCookiesFile(context)
        if (!f.exists()) return 0
        return f.readLines().count { line ->
            val t = line.trim()
            t.isNotEmpty() && !t.startsWith("#") && t.contains("\t")
        }
    }

    fun clearCookies(context: Context) {
        val f = getCookiesFile(context)
        if (f.exists()) f.delete()
    }

    /**
     * Removes cookies ONLY for a specific domain suffix (e.g. `instagram.com`), keeping all other domains intact!
     */
    fun clearDomainCookies(context: Context, domainSuffix: String) {
        val f = getCookiesFile(context)
        if (!f.exists()) return
        val suffix = domainSuffix.trimStart('.').lowercase()
        val kept = f.readLines().filter { line ->
            val t = line.trim()
            if (t.isEmpty() || t.startsWith("#")) return@filter false
            val cols = t.split("\t")
            if (cols.size < 7) return@filter false
            val dom = cols[0].trimStart('.').lowercase()
            !(dom == suffix || dom.endsWith(".$suffix"))
        }
        if (kept.isEmpty()) {
            f.delete()
        } else {
            f.writeText("# Netscape HTTP Cookie File\n" + kept.joinToString("\n") + "\n", Charsets.UTF_8)
        }
    }

    fun extractCookieValue(cookieHeader: String, name: String): String {
        for (part in cookieHeader.split(";")) {
            val idx = part.indexOf('=')
            if (idx <= 0) continue
            val k = part.substring(0, idx).trim()
            if (k.equals(name, ignoreCase = false)) {
                return part.substring(idx + 1).trim().trim('"')
            }
        }
        return ""
    }

    fun hasValidAuthCookie(platform: String, cookieHeader: String): Boolean {
        return when (platform.lowercase()) {
            "instagram" -> {
                val sid = extractCookieValue(cookieHeader, "sessionid")
                sid.length >= 10 && !sid.equals("deleted", ignoreCase = true)
            }
            "facebook" -> {
                val cUser = extractCookieValue(cookieHeader, "c_user")
                val xs = extractCookieValue(cookieHeader, "xs")
                cUser.all { it.isDigit() } && cUser.length >= 5 && xs.length >= 6
            }
            "linkedin" -> {
                val liAt = extractCookieValue(cookieHeader, "li_at")
                liAt.length >= 10 && !liAt.equals("deleted", ignoreCase = true)
            }
            "twitter", "x" -> {
                val auth = extractCookieValue(cookieHeader, "auth_token")
                auth.length >= 10 && !auth.equals("deleted", ignoreCase = true)
            }
            else -> cookieHeader.contains("=")
        }
    }

    /**
     * Merges cookies captured from Android WebView (`CookieManager.getCookie(url)`) for a target domain
     * (e.g. `.instagram.com` or `.facebook.com`) into `yt_cookies.txt` while keeping cookies from other domains!
     */
    fun mergeDomainCookies(context: Context, domain: String, cookieHeader: String): Int {
        val f = getCookiesFile(context)
        val existing = if (f.exists()) f.readText(Charsets.UTF_8) else ""
        val merged = mergeDomainCookiesRaw(existing, domain, cookieHeader)
        if (merged.isBlank()) return 0
        f.writeText(merged, Charsets.UTF_8)
        return getCookieLineCount(context)
    }

    /**
     * Pure unit-testable cookie merger: updates/replaces cookies for `domain` from a `k1=v1; k2=v2` header string.
     */
    fun mergeDomainCookiesRaw(existingNetscape: String, domain: String, cookieHeader: String): String {
        val normDomain = if (domain.startsWith(".")) domain.lowercase() else ".${domain.lowercase()}"
        val bareDomain = normDomain.trimStart('.')
        val newPairs = cookieHeader.split(";")
            .map { it.trim() }
            .filter { it.contains("=") }
            .mapNotNull { part ->
                val idx = part.indexOf('=')
                if (idx <= 0) null
                else part.substring(0, idx).trim() to part.substring(idx + 1).trim()
            }
            .filter { it.first.isNotEmpty() && it.second.isNotEmpty() && !it.second.equals("\"\"", ignoreCase = true) }
        if (newPairs.isEmpty()) return existingNetscape

        // Deduplicate by cookie name (keep last non-empty value if multiple URLs were concatenated)
        val deduped = LinkedHashMap<String, String>()
        for ((k, v) in newPairs) {
            deduped[k] = v
        }
        val newNames = deduped.keys
        val keptLines = existingNetscape.lines().filter { line ->
            val t = line.trim()
            if (t.isEmpty() || t.startsWith("#")) return@filter false
            val cols = t.split("\t")
            if (cols.size < 7) return@filter false
            val lineDom = cols[0].lowercase()
            val lineName = cols[5]
            val sameDomain = lineDom == normDomain || lineDom == bareDomain || lineDom.endsWith(".$bareDomain")
            !(sameDomain && lineName in newNames)
        }.toMutableList()

        val expiry = (System.currentTimeMillis() / 1000L) + 31536000L // +1 year
        for ((name, value) in deduped) {
            keptLines.add("$normDomain\tTRUE\t/\tTRUE\t$expiry\t$name\t$value")
        }
        return buildString {
            append("# Netscape HTTP Cookie File\n")
            keptLines.forEach { append(it).append("\n") }
        }
    }

    /**
     * Builds an HTTP `Cookie: k=v; ...` header string from `yt_cookies.txt` for a given domain suffix (e.g. `instagram.com`).
     */
    fun buildCookieHeader(context: Context, domainSuffix: String): String {
        val map = getCookiesMapForDomain(context, domainSuffix)
        return map.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    fun getCookiesMapForDomain(context: Context, domainSuffix: String): Map<String, String> {
        val f = getCookiesFile(context)
        if (!f.exists()) return emptyMap()
        return parseCookiesMapForDomain(f.readText(Charsets.UTF_8), domainSuffix)
    }

    fun parseCookiesMapForDomain(netscapeText: String, domainSuffix: String): Map<String, String> {
        val suffix = domainSuffix.trimStart('.').lowercase()
        val out = LinkedHashMap<String, String>()
        for (line in netscapeText.lines()) {
            val t = line.trim()
            if (t.isEmpty() || t.startsWith("#")) continue
            val cols = t.split("\t")
            if (cols.size < 7) continue
            val dom = cols[0].trimStart('.').lowercase()
            if (dom == suffix || dom.endsWith(".$suffix")) {
                out[cols[5]] = cols[6]
            }
        }
        return out
    }

    fun hasSessionFor(context: Context, platform: String): Boolean {
        return when (platform.lowercase()) {
            "instagram" -> {
                val m = getCookiesMapForDomain(context, "instagram.com")
                val sid = m["sessionid"].orEmpty().trim('"')
                sid.length >= 10 && !sid.equals("deleted", ignoreCase = true)
            }
            "facebook" -> {
                val m = getCookiesMapForDomain(context, "facebook.com")
                val cUser = m["c_user"].orEmpty().trim('"')
                val xs = m["xs"].orEmpty().trim('"')
                cUser.all { it.isDigit() } && cUser.length >= 5 && xs.length >= 6
            }
            "linkedin" -> {
                val m = getCookiesMapForDomain(context, "linkedin.com")
                val liAt = m["li_at"].orEmpty().trim('"')
                liAt.length >= 10 && !liAt.equals("deleted", ignoreCase = true)
            }
            "twitter", "x" -> {
                val m1 = getCookiesMapForDomain(context, "x.com")
                val m2 = getCookiesMapForDomain(context, "twitter.com")
                val auth = (m1["auth_token"] ?: m2["auth_token"]).orEmpty().trim('"')
                auth.length >= 10 && !auth.equals("deleted", ignoreCase = true)
            }
            else -> hasCookies(context)
        }
    }

    fun saveCookies(context: Context, rawText: String): Int {
        val normalized = normalizeToNetscape(rawText)
        if (normalized.isBlank()) {
            throw IllegalArgumentException("Nội dung cookies không hợp lệ. Hãy dán Netscape cookies.txt hoặc Cookie-Editor JSON.")
        }
        val f = getCookiesFile(context)
        f.writeText(normalized, Charsets.UTF_8)
        return getCookieLineCount(context)
    }

    /**
     * Pure conversion function (unit-testable): accepts Netscape .txt or Cookie-Editor JSON.
     */
    fun normalizeToNetscape(rawText: String): String {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return ""

        if (trimmed.startsWith("[") || trimmed.startsWith("{")) {
            return try {
                val arr: JSONArray = if (trimmed.startsWith("[")) {
                    JSONArray(trimmed)
                } else {
                    val obj = JSONObject(trimmed)
                    obj.optJSONArray("cookies") ?: JSONArray().put(obj)
                }
                val sb = StringBuilder("# Netscape HTTP Cookie File\n")
                var count = 0
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val domain = item.optString("domain", "").trim()
                    val name = item.optString("name", "").trim()
                    val value = item.optString("value", "")
                    if (domain.isEmpty() || name.isEmpty()) continue
                    val includeSub = if (domain.startsWith(".")) "TRUE" else "FALSE"
                    val path = item.optString("path", "/").ifBlank { "/" }
                    val secure = if (item.optBoolean("secure", false)) "TRUE" else "FALSE"
                    val expiry = when {
                        item.has("expirationDate") && !item.isNull("expirationDate") ->
                            item.optDouble("expirationDate", 0.0).toLong().coerceAtLeast(0L)
                        item.has("expiry") && !item.isNull("expiry") ->
                            item.optLong("expiry", 0L).coerceAtLeast(0L)
                        else -> 0L
                    }
                    sb.append("$domain\t$includeSub\t$path\t$secure\t$expiry\t$name\t$value\n")
                    count++
                }
                if (count > 0) sb.toString() else ""
            } catch (_: Exception) {
                ""
            }
        }

        // Netscape format validation
        val validLines = trimmed.lines().filter { line ->
            val t = line.trim()
            t.startsWith("#") || t.split("\t").size >= 7
        }
        val dataLines = validLines.count { !it.trim().startsWith("#") && it.contains("\t") }
        if (dataLines == 0) return ""
        return buildString {
            if (!trimmed.startsWith("# Netscape")) {
                append("# Netscape HTTP Cookie File\n")
            }
            append(validLines.joinToString("\n"))
            append("\n")
        }
    }
}

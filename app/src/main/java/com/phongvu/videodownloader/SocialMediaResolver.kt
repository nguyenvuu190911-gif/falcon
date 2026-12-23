package com.phongvu.videodownloader

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Native Direct Social Media Resolver (v6.3.4) for:
 *  - Instagram Story Highlights (`/s/<base64>?story_media_id=...`), Stories, Photo+Music Posts & Carousels
 *  - TikTok Photo Mode & Multi-Slide Photo+Music Posts (all HD slides + original soundtrack)
 *  - Facebook Photo Posts, Stories & `/share/p/` links when `yt-dlp` finds no video stream
 */
object SocialMediaResolver {

    private const val TAG = "SocialMediaResolver"
    private const val MOBILE_UA = WebViewStealthHelper.FALLBACK_MOBILE_CHROME_UA

    data class ResolvedSocialMedia(
        val title: String = "",
        val platform: String = "",
        val videoUrl: String? = null,
        val hlsUrl: String? = null,
        val dashVideoUrl: String? = null,
        val dashAudioUrl: String? = null,
        val imageUrls: List<String> = emptyList(),
        val audioUrl: String? = null,
        val audioStartMs: Long = 0L,
        val audioDurationMs: Long = 0L,
        val articleText: String? = null,
        val requiresLogin: Boolean = false,
        val loginPlatform: String? = null,
        val errorDetail: String? = null,
        val extraItems: List<ResolvedSocialMedia> = emptyList()
    ) {
        fun hasMedia(): Boolean = !videoUrl.isNullOrBlank() ||
            !hlsUrl.isNullOrBlank() ||
            (!dashVideoUrl.isNullOrBlank() && !dashAudioUrl.isNullOrBlank()) ||
            !dashVideoUrl.isNullOrBlank() ||
            imageUrls.isNotEmpty() ||
            !audioUrl.isNullOrBlank() ||
            !articleText.isNullOrBlank() ||
            extraItems.isNotEmpty()
    }

    /**
     * Resolves TikTok Photo Mode slideshows AND normal TikTok HD videos via TikWM (`hd=1`).
     * Used directly for `/photo/` posts and as zero-failure fallback when TikTok blocks device IP on `yt-dlp`.
     */
    fun resolveTikTokPhoto(rawUrl: String): ResolvedSocialMedia? = resolveTikTokMedia(rawUrl, allowVideoFallback = false)

    fun resolveTikTokMedia(rawUrl: String, allowVideoFallback: Boolean = true): ResolvedSocialMedia? {
        return try {
            val form = "url=${URLEncoder.encode(rawUrl, "UTF-8")}&hd=1"
            val conn = (URL("https://www.tikwm.com/api/").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 12_000
                readTimeout = 15_000
                doOutput = true
                setRequestProperty("User-Agent", MOBILE_UA)
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                outputStream.use { it.write(form.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.readText().orEmpty()
            conn.disconnect()
            if (code !in 200..299 || body.isBlank()) return null

            val root = JSONObject(body)
            if (root.optInt("code", -1) != 0) return null
            val data = root.optJSONObject("data") ?: return null

            val rawTitle = data.optString("title", "").trim()
            val author = data.optJSONObject("author")?.optString("nickname", "")?.trim().orEmpty()
            val musicTitle = data.optJSONObject("music_info")?.optString("title", "")?.trim().orEmpty()
            val title = when {
                rawTitle.isNotBlank() -> rawTitle.take(80)
                author.isNotBlank() && musicTitle.isNotBlank() -> "$author - $musicTitle"
                author.isNotBlank() -> "TikTok_$author"
                else -> "TikTok_${System.currentTimeMillis()}"
            }

            val imagesArr = data.optJSONArray("images")
            val imgs = mutableListOf<String>()
            if (imagesArr != null) {
                for (i in 0 until imagesArr.length()) {
                    val u = imagesArr.optString(i, "").trim()
                    if (u.startsWith("http")) imgs.add(u)
                }
            }
            val musicUrl = data.optString("music", "").takeIf { it.startsWith("http") }
                ?: data.optJSONObject("music_info")?.optString("play", "")?.takeIf { it.startsWith("http") }

            if (imgs.isNotEmpty()) {
                return ResolvedSocialMedia(
                    title = title,
                    platform = "tiktok",
                    imageUrls = imgs,
                    audioUrl = musicUrl
                )
            }

            if (!allowVideoFallback) return null

            val hdPlay = data.optString("hdplay", "").trim().takeIf { it.startsWith("http") }
            val play = data.optString("play", "").trim().takeIf { it.startsWith("http") }
            val bestVideo = hdPlay ?: play ?: return null
            ResolvedSocialMedia(
                title = title,
                platform = "tiktok",
                videoUrl = bestVideo
            )
        } catch (e: Exception) {
            Log.w(TAG, "TikWM resolve note: ${e.message}")
            null
        }
    }

    /**
     * Resolves Instagram Story Highlights (`/s/<base64>?story_media_id=...`), User Stories (`/stories/<user>/<id>/`),
     * and Photo/Carousel+Music Posts using:
     *  - Tier 1: Direct `www.instagram.com/api/v1/...` with official Web headers (`X-IG-App-ID: 936619743392459`,
     *            `X-ASBD-ID: 359341`, `X-IG-WWW-Claim: 0`, exact WebView User-Agent, `X-CSRFToken`, `Cookie`)
     *  - Tier 2: Chromium-native `WebViewApiFetcher` same-origin `fetch()` (immune to TLS/JA4 & claim checks!)
     * Never loops on fake login errors when user already has a valid session!
     */
    fun resolveInstagram(context: Context, rawUrl: String): ResolvedSocialMedia? {
        val target = DownloadConfigBuilder.parseInstagramUrl(rawUrl)
        val cookieMap = CookiesManager.getCookiesMapForDomain(context, "instagram.com")
        val hasSession = CookiesManager.hasSessionFor(context, "instagram")
        val cookieHeader = cookieMap.entries.joinToString("; ") { "${it.key}=${it.value}" }
        val csrfToken = cookieMap["csrftoken"].orEmpty()
        val webUa = CookiesManager.getWebViewUserAgent(context).ifBlank { MOBILE_UA }

        // If it's a Story or Highlight and user hasn't signed in yet, prompt 1-tap login
        if (target.isStoryOrHighlight && !hasSession) {
            return ResolvedSocialMedia(
                platform = "instagram",
                requiresLogin = true,
                loginPlatform = "instagram"
            )
        }

        var confirmedExpired = false
        var sawHttp200 = false
        var lastHttpCode = 0

        fun queryIgApi(apiPath: String): JSONObject? {
            // Tier 1: Direct www.instagram.com Web API (matches WebView sessionid!)
            val (code1, json1) = fetchInstagramWebJson("https://www.instagram.com$apiPath", cookieHeader, csrfToken, webUa)
            lastHttpCode = code1
            if (code1 in 200..299 && json1 != null) {
                sawHttp200 = true
                return json1
            }

            // Tier 2: Chromium-native WebView same-origin fetch() (uses live WebView CookieJar + Chrome TLS!)
            if (hasSession) {
                val (code2, json2) = WebViewApiFetcher.fetchInstagramJson(context, apiPath, csrfToken)
                if (code2 > 0) lastHttpCode = code2
                if (code2 in 200..299 && json2 != null) {
                    sawHttp200 = true
                    return json2
                }
                if (code1 == 401 && code2 == 401) {
                    confirmedExpired = true
                }
            }
            return null
        }

        // 1. Highlight endpoint: /api/v1/feed/reels_media/?reel_ids=highlight:<highlightId>
        if (!target.highlightId.isNullOrBlank()) {
            val reelKey = "highlight:${target.highlightId}"
            val apiPath = "/api/v1/feed/reels_media/?reel_ids=${URLEncoder.encode(reelKey, "UTF-8")}"
            val json = queryIgApi(apiPath)
            if (json != null) {
                val reel = json.optJSONObject("reels")?.optJSONObject(reelKey)
                    ?: json.optJSONArray("reels_media")?.optJSONObject(0)
                val items = reel?.optJSONArray("items")
                if (items != null && items.length() > 0) {
                    val reelTitle = reel.optString("title", "").trim()
                    val ownerName = reel.optJSONObject("user")?.optString("username", "")?.trim().orEmpty()
                    val multi = extractStoryItems(items, target.storyMediaId, ownerName, reelTitle)
                    if (multi != null) return multi
                }
            }
        }

        // 2. User Story endpoint (`/stories/<username>/<storyId>/` or `/stories/<username>/`):
        //    Resolve user_id from username -> fetch `/api/v1/feed/reels_media/?reel_ids=<userId>`!
        var resolvedUserId = target.userId
        if (resolvedUserId.isNullOrBlank() && !target.username.isNullOrBlank()) {
            val profilePath = "/api/v1/users/web_profile_info/?username=${URLEncoder.encode(target.username, "UTF-8")}"
            val profileJson = queryIgApi(profilePath)
            resolvedUserId = profileJson?.optJSONObject("data")?.optJSONObject("user")?.optString("id", "")
                ?.takeIf { it.isNotBlank() }
        }
        if (!resolvedUserId.isNullOrBlank() && target.isStoryOrHighlight) {
            val apiPath = "/api/v1/feed/reels_media/?reel_ids=${URLEncoder.encode(resolvedUserId, "UTF-8")}"
            val json = queryIgApi(apiPath)
            if (json != null) {
                val reel = json.optJSONObject("reels")?.optJSONObject(resolvedUserId)
                    ?: json.optJSONArray("reels_media")?.optJSONObject(0)
                val items = reel?.optJSONArray("items")
                if (items != null && items.length() > 0) {
                    val ownerName = reel.optJSONObject("user")?.optString("username", "")?.trim()
                        ?: target.username.orEmpty()
                    val multi = extractStoryItems(items, target.storyMediaId, ownerName, "")
                    if (multi != null) return multi
                }
            }
        }

        // 3. Direct media info endpoint: /api/v1/media/<storyMediaId>/info/ (works for exact Story slide, Post, Reel, Carousel!)
        if (!target.storyMediaId.isNullOrBlank()) {
            val apiPath = "/api/v1/media/${target.storyMediaId}/info/"
            val json = queryIgApi(apiPath)
            if (json != null) {
                val item = json.optJSONArray("items")?.optJSONObject(0)
                if (item != null) {
                    val ownerName = item.optJSONObject("user")?.optString("username", "")?.trim().orEmpty()
                    val extracted = extractInstagramItem(item, ownerName, "")
                    if (extracted.hasMedia()) return extracted
                }
            }
        }

        // Only report requiresLogin if BOTH Tier 1 & Tier 2 explicitly confirmed HTTP 401/require_login!
        if (confirmedExpired) {
            // Clear dead IG session so clicking Login opens a fresh login screen instead of auto-closing!
            CookiesManager.clearDomainCookies(context, "instagram.com")
            return ResolvedSocialMedia(
                platform = "instagram",
                requiresLogin = true,
                loginPlatform = "instagram",
                errorDetail = "Phiên đăng nhập Instagram đã hết hạn. Bấm nút \"Đăng nhập Instagram\" để đăng nhập lại!"
            )
        }

        // If IG returned HTTP 200 with empty items, or 404, the story expired or is private (do NOT ask to login repeatedly!)
        if (target.isStoryOrHighlight && sawHttp200) {
            return ResolvedSocialMedia(
                platform = "instagram",
                requiresLogin = false,
                errorDetail = "Story/Highlight này đã hết hạn (quá 24h), bị xóa, hoặc thuộc tài khoản riêng tư chưa theo dõi."
            )
        }
        if (target.isStoryOrHighlight && lastHttpCode > 0 && lastHttpCode != 401) {
            Log.w(TAG, "IG Story resolve fell through with HTTP $lastHttpCode (hasSession=$hasSession)")
        }
        return null
    }

    private fun fetchInstagramWebJson(
        url: String,
        cookieHeader: String,
        csrfToken: String,
        userAgent: String
    ): Pair<Int, JSONObject?> {
        return try {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 12_000
                readTimeout = 15_000
                setRequestProperty("User-Agent", userAgent)
                setRequestProperty("X-IG-App-ID", "936619743392459")
                setRequestProperty("X-ASBD-ID", "359341")
                setRequestProperty("X-IG-WWW-Claim", "0")
                setRequestProperty("X-Requested-With", "XMLHttpRequest")
                setRequestProperty("Origin", "https://www.instagram.com")
                setRequestProperty("Referer", "https://www.instagram.com/")
                setRequestProperty("Accept", "*/*")
                setRequestProperty("Accept-Language", "vi-VN,vi;q=0.9,en-US;q=0.8")
                setRequestProperty("Sec-Fetch-Site", "same-origin")
                setRequestProperty("Sec-Fetch-Mode", "cors")
                setRequestProperty("Sec-Fetch-Dest", "empty")
                if (csrfToken.isNotBlank()) setRequestProperty("X-CSRFToken", csrfToken)
                if (cookieHeader.isNotBlank()) setRequestProperty("Cookie", cookieHeader)
            }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.readText().orEmpty()
            conn.disconnect()
            if (code in 300..399) return 401 to null
            if (code !in 200..299) {
                val trimmedErr = body.trim()
                if (trimmedErr.startsWith("{")) {
                    val errObj = try { JSONObject(trimmedErr) } catch (_: Exception) { null }
                    if (errObj?.optBoolean("require_login", false) == true) return 401 to null
                }
                return code to null
            }
            val trimmed = body.trim()
            if (!trimmed.startsWith("{")) return 401 to null
            val obj = JSONObject(trimmed)
            if (obj.optBoolean("require_login", false)) return 401 to null
            code to obj
        } catch (e: Exception) {
            Log.w(TAG, "IG Web API fetch error: ${e.message}")
            0 to null
        }
    }

    private fun extractStoryItems(
        items: JSONArray,
        storyMediaId: String?,
        ownerName: String,
        reelTitle: String
    ): ResolvedSocialMedia? {
        if (!storyMediaId.isNullOrBlank()) {
            val picked = pickStoryItem(items, storyMediaId) ?: return null
            val single = extractInstagramItem(picked, ownerName, reelTitle)
            return if (single.hasMedia()) single else null
        }

        // Whole Highlight / Story tray (no specific story_media_id) -> extract ALL slides (up to 25) in Best Quality!
        val extractedList = mutableListOf<ResolvedSocialMedia>()
        val limit = items.length().coerceAtMost(25)
        for (i in 0 until limit) {
            val obj = items.optJSONObject(i) ?: continue
            val slideHint = if (limit > 1) {
                val base = reelTitle.ifBlank { "Story" }
                "${base}_${i + 1}"
            } else {
                reelTitle
            }
            val ex = extractInstagramItem(obj, ownerName, slideHint)
            if (ex.hasMedia()) extractedList.add(ex)
        }
        if (extractedList.isEmpty()) return null
        val first = extractedList.first()
        return if (extractedList.size == 1) first else first.copy(extraItems = extractedList.drop(1))
    }

    private fun pickStoryItem(items: JSONArray, storyMediaId: String?): JSONObject? {
        if (!storyMediaId.isNullOrBlank()) {
            for (i in 0 until items.length()) {
                val it = items.optJSONObject(i) ?: continue
                val pk = it.optString("pk", "")
                val id = it.optString("id", "")
                if (pk == storyMediaId || id == storyMediaId || id.startsWith("${storyMediaId}_")) {
                    return it
                }
            }
        }
        return items.optJSONObject(0)
    }

    private fun extractInstagramItem(item: JSONObject, ownerName: String, titleHint: String): ResolvedSocialMedia {
        val caption = item.optJSONObject("caption")?.optString("text", "")?.trim().orEmpty()
        val title = when {
            caption.isNotBlank() -> caption.lines().first().take(75)
            titleHint.isNotBlank() && ownerName.isNotBlank() -> "${ownerName}_$titleHint"
            titleHint.isNotBlank() -> titleHint
            ownerName.isNotBlank() -> "Instagram_$ownerName"
            else -> "Instagram_${item.optString("pk", System.currentTimeMillis().toString())}"
        }

        // 1. Check direct video stream first (Story/Highlight/Reel video -> already includes audio!)
        val bestVideo = pickBestUrlFromArray(item.optJSONArray("video_versions"))
        if (!bestVideo.isNullOrBlank()) {
            return ResolvedSocialMedia(title = title, platform = "instagram", videoUrl = bestVideo)
        }

        // 2. Check Carousel media (multiple slides: photos or videos)
        val carousel = item.optJSONArray("carousel_media")
        val images = mutableListOf<String>()
        if (carousel != null && carousel.length() > 0) {
            for (i in 0 until carousel.length()) {
                val slide = carousel.optJSONObject(i) ?: continue
                val slideImg = pickBestUrlFromArray(slide.optJSONObject("image_versions2")?.optJSONArray("candidates"))
                if (!slideImg.isNullOrBlank()) images.add(slideImg)
            }
        }
        if (images.isEmpty()) {
            val singleImg = pickBestUrlFromArray(item.optJSONObject("image_versions2")?.optJSONArray("candidates"))
            if (!singleImg.isNullOrBlank()) images.add(singleImg)
        }

        // 3. Extract Instagram Music Sticker / Post Music / Original Sound (exact start & overlap duration!)
        var audioUrl: String? = null
        var startMs = 0L
        var durationMs = 0L

        fun tryExtractMusicAsset(assetObj: JSONObject?, consumptionObj: JSONObject?) {
            if (!audioUrl.isNullOrBlank() || assetObj == null) return
            val prog = assetObj.optString("progressive_download_url", "").trim()
                .ifBlank { assetObj.optString("fast_start_progressive_download_url", "").trim() }
            if (prog.startsWith("http")) {
                audioUrl = prog
                val src = consumptionObj ?: assetObj
                startMs = src.optLong("audio_asset_start_time_in_ms", 0L)
                    .takeIf { it > 0L } ?: assetObj.optLong("audio_asset_start_time_in_ms", 0L)
                durationMs = src.optLong("overlap_duration_in_ms", 0L)
                    .takeIf { it > 0L } ?: assetObj.optLong("overlap_duration_in_ms", 0L)
            }
        }

        val musicStickers = item.optJSONArray("story_music_stickers")
        if (musicStickers != null && musicStickers.length() > 0) {
            val st0 = musicStickers.optJSONObject(0)
            tryExtractMusicAsset(st0?.optJSONObject("music_asset_info"), st0)
        }
        val musicMeta = item.optJSONObject("music_metadata")?.optJSONObject("music_info")
        if (musicMeta != null) {
            tryExtractMusicAsset(
                musicMeta.optJSONObject("music_asset_info"),
                musicMeta.optJSONObject("music_consumption_info")
            )
        }
        val clipsMeta = item.optJSONObject("clips_metadata")
        if (clipsMeta != null) {
            val cm = clipsMeta.optJSONObject("music_info")
            if (cm != null) {
                tryExtractMusicAsset(
                    cm.optJSONObject("music_asset_info"),
                    cm.optJSONObject("music_consumption_info")
                )
            }
            val orig = clipsMeta.optJSONObject("original_sound_info")
            if (audioUrl.isNullOrBlank() && orig != null) {
                val u = orig.optString("progressive_download_url", "").trim()
                if (u.startsWith("http")) audioUrl = u
            }
        }

        return ResolvedSocialMedia(
            title = title,
            platform = "instagram",
            imageUrls = images,
            audioUrl = audioUrl,
            audioStartMs = startMs,
            audioDurationMs = durationMs
        )
    }

    private fun pickBestUrlFromArray(arr: JSONArray?): String? {
        if (arr == null || arr.length() == 0) return null
        var bestUrl: String? = null
        var bestArea = -1L
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val u = obj.optString("url", "").trim()
            if (!u.startsWith("http")) continue
            val w = obj.optLong("width", 0L)
            val h = obj.optLong("height", 0L)
            val area = w * h
            if (bestUrl == null || area > bestArea) {
                bestUrl = u
                bestArea = area
            }
        }
        return bestUrl
    }

    private fun fetchFacebookDesktopHtml(startUrl: String, cookieHeader: String): Triple<String, String, Boolean> {
        val desktopUa = WebViewStealthHelper.DESKTOP_CHROME_UA
        var cur = startUrl
            .replace("https://m.facebook.com/", "https://www.facebook.com/", ignoreCase = true)
            .replace("https://mbasic.facebook.com/", "https://www.facebook.com/", ignoreCase = true)
        var html = ""
        var finalUrl = cur
        for (hop in 0 until 5) {
            val conn = (URL(cur).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 12_000
                readTimeout = 15_000
                setRequestProperty("User-Agent", desktopUa)
                setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                setRequestProperty("Accept-Language", "vi-VN,vi;q=0.9,en-US;q=0.8")
                setRequestProperty("Sec-Fetch-Mode", "navigate")
                setRequestProperty("Sec-Fetch-Dest", "document")
                setRequestProperty("Sec-Fetch-Site", "none")
                if (cookieHeader.isNotBlank()) setRequestProperty("Cookie", cookieHeader)
            }
            val code = conn.responseCode
            val loc = conn.getHeaderField("Location")
            if (code in 300..399 && !loc.isNullOrBlank()) {
                conn.disconnect()
                cur = if (loc.startsWith("http")) loc else URL(URL(cur), loc).toString()
                finalUrl = cur
                continue
            }
            html = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.readText().orEmpty()
            conn.disconnect()
            break
        }
        val hitLoginWall = (finalUrl.contains("/login.php", ignoreCase = true) ||
            finalUrl.contains("facebook.com/login", ignoreCase = true)) &&
            !finalUrl.contains("save-device", ignoreCase = true)
        return Triple(finalUrl, html, hitLoginWall)
    }

    /**
     * Dedicated Facebook Story, Reel & Photo/Post resolver (v6.5.3):
     *  - Supports `/stories/<bucketId>/<base64CardToken>/` (decodes exact cardId so it downloads the shared slide!)
     *  - Supports `/share/v/...`, `/reel/<id>`, `/videos/<id>` with Anonymous Desktop SSR first (no cookie clash!)
     *    + exact Reel/Video ID scoping so higher-bitrate recommended reels NEVER replace the requested Reel!
     *  - Tier 2: Chromium WebView Story Interceptor (captures Comet GraphQL XHR + live `<video>` / HD `<img>` + music!)
     */
    fun resolveFacebookFallback(context: Context, resolvedUrl: String): ResolvedSocialMedia? {
        val storyTarget = DownloadConfigBuilder.parseFacebookStoryUrl(resolvedUrl)
        val cookieHeader = CookiesManager.buildCookieHeader(context, "facebook.com")
        val hasSession = CookiesManager.hasSessionFor(context, "facebook")

        if (storyTarget.isStory && !hasSession) {
            return ResolvedSocialMedia(
                platform = "facebook",
                requiresLogin = true,
                loginPlatform = "facebook",
                errorDetail = "Facebook Story yêu cầu đăng nhập Facebook. Bấm nút \"Đăng nhập Facebook\" bên dưới (1 chạm) rồi tải ngay!"
            )
        }

        // Tier 1: Fast direct Desktop Comet SSR HTML fetch on www.facebook.com
        var hitLoginWall = false
        var bestFinalUrl = resolvedUrl
        var bestTargetId: String? = storyTarget.cardId ?: DownloadConfigBuilder.extractFacebookVideoId(resolvedUrl)

        if (!storyTarget.isStory) {
            // Tier 1A: Anonymous Desktop SSR first (public Reels/Videos return full 1080p DASH + HD without cookie interference!)
            try {
                val (anonUrl, anonHtml, anonWall) = fetchFacebookDesktopHtml(resolvedUrl, "")
                if (anonUrl.isNotBlank()) bestFinalUrl = anonUrl
                val anonTargetId = DownloadConfigBuilder.extractFacebookVideoId(anonUrl)
                    ?: DownloadConfigBuilder.extractFacebookVideoId(resolvedUrl)
                if (!anonTargetId.isNullOrBlank()) bestTargetId = anonTargetId
                hitLoginWall = anonWall
                if (anonHtml.isNotBlank()) {
                    val extractedAnon = extractFacebookFromHtml(anonHtml, anonTargetId, null, isStory = false)
                    if (extractedAnon != null && extractedAnon.hasMedia()) {
                        return extractedAnon
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "FB Tier 1A anonymous HTTP error: ${e.message}")
            }
        }

        // Tier 1B (Story OR logged-in fallback for private/friends-only Reels/Videos):
        if (storyTarget.isStory || cookieHeader.isNotBlank()) {
            try {
                val (authUrl, authHtml, authWall) = fetchFacebookDesktopHtml(resolvedUrl, cookieHeader)
                if (authUrl.isNotBlank()) bestFinalUrl = authUrl
                val authTargetId = storyTarget.cardId
                    ?: DownloadConfigBuilder.extractFacebookVideoId(authUrl)
                    ?: DownloadConfigBuilder.extractFacebookVideoId(resolvedUrl)
                if (!authTargetId.isNullOrBlank()) bestTargetId = authTargetId
                hitLoginWall = hitLoginWall || authWall
                if (authHtml.isNotBlank()) {
                    val extracted = extractFacebookFromHtml(
                        authHtml,
                        authTargetId,
                        storyTarget.rawCardToken,
                        isStory = storyTarget.isStory
                    )
                    if (extracted != null && extracted.hasMedia()) {
                        return extracted
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "FB Tier 1B HTTP error: ${e.message}")
            }
        }

        // Tier 2: Chromium WebView Comet GraphQL + onLoadResource Network Sniffer (same live cookie jar & real UA!)
        if (resolvedUrl.contains("facebook.com", ignoreCase = true) || resolvedUrl.contains("fb.watch", ignoreCase = true)) {
            val wvUrl = if (!storyTarget.isStory && bestFinalUrl.startsWith("http") &&
                !bestFinalUrl.contains("/login", ignoreCase = true)
            ) {
                DownloadConfigBuilder.canonicalizeFacebookUrl(bestFinalUrl)
            } else {
                resolvedUrl
            }
            val wvJson = WebViewApiFetcher.fetchFacebookStoryMedia(
                context,
                wvUrl,
                bestTargetId,
                storyTarget.rawCardToken
            )
            if (wvJson != null) {
                if (wvJson.optBoolean("loginWall", false)) {
                    val sessionDead = wvJson.optBoolean("sessionDead", !hasSession)
                    // NEVER wipe valid Facebook cookies unless WebView itself confirmed c_user/xs are truly gone!
                    if (hasSession && sessionDead) {
                        CookiesManager.clearDomainCookies(context, "facebook.com")
                    }
                    return ResolvedSocialMedia(
                        platform = "facebook",
                        requiresLogin = !hasSession || sessionDead,
                        loginPlatform = "facebook",
                        errorDetail = when {
                            !hasSession -> "Bài đăng/Story Facebook này yêu cầu đăng nhập Facebook. Bấm nút \"Đăng nhập Facebook\" bên dưới (1 chạm)!"
                            sessionDead -> "Phiên đăng nhập Facebook đã hết hạn. Bấm nút \"Đăng nhập Facebook\" để đăng nhập lại!"
                            else -> "Facebook đang chặn tải Story này (tin giới hạn bạn bè / đã quá 24h / yêu cầu xác minh trên app FB). Tài khoản Facebook của bạn vẫn đang kết nối."
                        }
                    )
                }
                val vid = wvJson.optString("videoUrl", "").trim().takeIf { it.startsWith("http") }
                val dashVid = wvJson.optString("dashVideoUrl", "").trim().takeIf { it.startsWith("http") }
                val dashAud = wvJson.optString("dashAudioUrl", "").trim().takeIf { it.startsWith("http") }
                val aud = wvJson.optString("audioUrl", "").trim().takeIf { it.startsWith("http") }
                val imgsArr = wvJson.optJSONArray("imageUrls")
                val imgs = mutableListOf<String>()
                if (imgsArr != null) {
                    for (i in 0 until imgsArr.length()) {
                        val u = imgsArr.optString(i, "").trim()
                        if (u.startsWith("http")) imgs.add(u)
                    }
                }
                if (vid != null || dashVid != null || imgs.isNotEmpty() || aud != null) {
                    val title = wvJson.optString("title", "").trim()
                        .ifBlank { if (storyTarget.isStory) "Facebook_Story_${storyTarget.cardId ?: System.currentTimeMillis()}" else "Facebook_${System.currentTimeMillis()}" }
                    return ResolvedSocialMedia(
                        title = title,
                        platform = "facebook",
                        videoUrl = vid,
                        dashVideoUrl = dashVid,
                        dashAudioUrl = dashAud,
                        imageUrls = imgs,
                        audioUrl = aud
                    )
                }
            }
        }

        // Never wipe a live FB session or trap in a login loop just because Tier 1 HTTP saw a redirect!
        if (hitLoginWall && !hasSession) {
            return ResolvedSocialMedia(
                platform = "facebook",
                requiresLogin = true,
                loginPlatform = "facebook",
                errorDetail = "Bài đăng/Story Facebook này yêu cầu đăng nhập Facebook. Bấm nút \"Đăng nhập Facebook\" bên dưới (1 chạm)!"
            )
        }

        if (storyTarget.isStory) {
            return ResolvedSocialMedia(
                platform = "facebook",
                requiresLogin = false,
                errorDetail = "Không tìm thấy video/ảnh trong Facebook Story này (có thể tin đã quá 24h, bị xóa, hoặc giới hạn quyền xem)."
            )
        }
        return null
    }

    internal data class FbDashBest(
        val videoUrl: String,
        val audioUrl: String?,
        val bandwidth: Long,
        val minDim: Int
    ) {
        val isFullHd: Boolean get() = audioUrl != null && (minDim >= 1080 || bandwidth >= 2_500_000L)
    }

    /** Picks the highest-bandwidth DASH video Representation (+ first audio) inside a Facebook card chunk. */
    internal fun parseFacebookDashBest(rawChunk: String): FbDashBest? {
        if (!rawChunk.contains("BaseURL")) return null
        val xml = rawChunk.replace("\\\\/", "/")
            .replace("\\/", "/")
            .replace("\\\"", "\"")
            .replace("\\u003C", "<", ignoreCase = true)
            .replace("\\u003E", ">", ignoreCase = true)
            .replace("\\u0026", "&")
            .replace("&amp;", "&")
            .replace("\\n", "\n")
        val videoPat = Regex("<Representation[^>]*mimeType=[\"']video/[^\"']+[\"'][^>]*>[\\s\\S]*?<BaseURL[^>]*>([^<]+)</BaseURL>", RegexOption.IGNORE_CASE)
        val audioPat = Regex("<Representation[^>]*mimeType=[\"']audio/[^\"']+[\"'][^>]*>[\\s\\S]*?<BaseURL[^>]*>([^<]+)</BaseURL>", RegexOption.IGNORE_CASE)
        val bwPat = Regex("bandwidth=[\"'](\\d+)[\"']", RegexOption.IGNORE_CASE)
        val wPat = Regex("\\bwidth=[\"'](\\d+)[\"']", RegexOption.IGNORE_CASE)
        val hPat = Regex("\\bheight=[\"'](\\d+)[\"']", RegexOption.IGNORE_CASE)
        var bestUrl: String? = null
        var bestBw = -1L
        var bestDim = 0
        for (m in videoPat.findAll(xml)) {
            val u = m.groupValues[1].trim()
            if (!u.startsWith("http")) continue
            val openTag = m.value.substringBefore(">")
            val bw = bwPat.find(openTag)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
            val w = wPat.find(openTag)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
            val h = hPat.find(openTag)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
            val dim = if (w > 0 && h > 0) minOf(w, h) else maxOf(w, h)
            if (bestUrl == null || bw > bestBw) {
                bestUrl = u
                bestBw = bw
                bestDim = dim
            }
        }
        val vUrl = bestUrl ?: return null
        val aUrl = audioPat.find(xml)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.startsWith("http") }
        return FbDashBest(vUrl, aUrl, bestBw.coerceAtLeast(0L), bestDim)
    }

    /** Parses `Content-Range: bytes 0-0/12345678` -> 12345678 (or -1 when absent/invalid). */
    internal fun parseContentRangeTotal(header: String?): Long {
        val m = Regex("""bytes\s+\d+-\d+/(\d+)""").find(header.orEmpty()) ?: return -1L
        return m.groupValues[1].toLongOrNull() ?: -1L
    }

    /** Number of parallel HTTP Range streams used by the turbo CDN downloader. */
    internal fun chooseParallelStreamCount(totalBytes: Long): Int = when {
        totalBytes >= 40L * 1024L * 1024L -> 12
        totalBytes >= 8L * 1024L * 1024L -> 8
        totalBytes >= 1_536_000L -> 6
        else -> 1
    }

    internal fun buildFacebookTargetIdList(targetCardId: String?, rawCardToken: String?): List<String> {
        val ids = LinkedHashSet<String>()
        fun addToken(raw: String?) {
            val t = raw?.trim().orEmpty()
            if (t.isEmpty()) return
            ids.add(t)
            ids.add(t.trimEnd('='))
        }
        addToken(rawCardToken)
        if (!rawCardToken.isNullOrBlank()) {
            try {
                addToken(URLDecoder.decode(rawCardToken, "UTF-8"))
            } catch (_: Exception) {
            }
        }
        val cid = targetCardId?.trim().orEmpty()
        if (cid.isNotEmpty()) {
            ids.add(cid)
            ids.add("S:_ISC:$cid")
        }
        return ids.toList()
    }

    private val FB_ENTITY_ID_KEYS = setOf(
        "id", "story_card_id", "story_card", "card_id", "post_id", "legacy_fbid", "story_id",
        "video_id", "videoId", "legacy_attachment_id"
    )
    private val FB_CARD_MEDIA_MARKERS = listOf(
        "progressive_url",
        "browser_native_hd_url",
        "browser_native_sd_url",
        "playable_url",
        "hd_src",
        "sd_src",
        "manifest_xml",
        "BaseURL",
        "photo_image",
        "full_width_image",
        "viewer_image",
        "progressive_download_url",
        "audio_url"
    )
    private val FB_B64_CARD_TOKEN_REGEX = Regex("UzpfSVND[A-Za-z0-9+/=%_-]{6,}")

    private fun isFbMultiCardContainer(obj: JSONObject): Boolean {
        if (obj.has("unified_stories") || obj.has("unified_stories_with_notes")) return true
        val edges = obj.opt("edges") as? JSONArray
        if (edges != null && edges.length() > 1) return true
        val nodes = obj.opt("nodes") as? JSONArray
        if (nodes != null && nodes.length() > 1) return true
        return false
    }

    private fun fbValueMatchesTarget(value: Any?, targetSet: Set<String>): Boolean {
        if (value == null || value === JSONObject.NULL) return false
        if (value is JSONArray || value is JSONObject) return false
        val s = value.toString().trim()
        if (s.isEmpty()) return false
        return s in targetSet || s.trimEnd('=') in targetSet
    }

    private fun fbObjectMatchesTargetDepth(obj: JSONObject, targetSet: Set<String>, maxDepth: Int): Boolean {
        if (isFbMultiCardContainer(obj)) return false
        for (key in FB_ENTITY_ID_KEYS) {
            if (obj.has(key) && fbValueMatchesTarget(obj.opt(key), targetSet)) return true
        }
        if (maxDepth <= 0) return false
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val child = obj.opt(k)
            if (child is JSONObject && fbObjectMatchesTargetDepth(child, targetSet, maxDepth - 1)) {
                return true
            }
        }
        return false
    }

    private fun fbTextContainsMedia(txt: String): Boolean {
        if (txt.length < 30) return false
        for (marker in FB_CARD_MEDIA_MARKERS) {
            if (txt.contains(marker)) return true
        }
        return txt.contains("\"image\"") && txt.contains("scontent")
    }

    private fun collectMatchedFbCardsFromJson(
        node: Any?,
        targetSet: Set<String>,
        out: MutableList<String>
    ) {
        when (node) {
            is JSONObject -> {
                val beforeCount = out.size
                val keys = node.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val child = node.opt(k)
                    if (child is JSONObject || child is JSONArray) {
                        collectMatchedFbCardsFromJson(child, targetSet, out)
                    }
                }
                if (out.size == beforeCount && !isFbMultiCardContainer(node)) {
                    if (fbObjectMatchesTargetDepth(node, targetSet, 2)) {
                        val serialized = node.toString()
                        if (fbTextContainsMedia(serialized)) {
                            out.add(serialized)
                        }
                    }
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    val child = node.opt(i)
                    if (child is JSONObject || child is JSONArray) {
                        collectMatchedFbCardsFromJson(child, targetSet, out)
                    }
                }
            }
        }
    }

    private fun extractBraceBalancedObjectAt(text: String, anchorIdx: Int): String? {
        fun scanBackwardOpenBrace(fromIdx: Int): Int {
            var depth = 0
            var i = fromIdx
            while (i >= 0) {
                val c = text[i]
                if (c == '"' && (i == 0 || text[i - 1] != '\\')) {
                    i--
                    while (i >= 0) {
                        if (text[i] == '"' && (i == 0 || text[i - 1] != '\\')) break
                        i--
                    }
                } else if (c == '}') {
                    depth++
                } else if (c == '{') {
                    if (depth == 0) return i
                    depth--
                }
                i--
            }
            return -1
        }

        fun scanForwardCloseBrace(openIdx: Int): Int {
            var depth = 0
            var inStr = false
            var i = openIdx
            val limit = minOf(text.length, openIdx + 220_000)
            while (i < limit) {
                val c = text[i]
                if (c == '"' && (i == 0 || text[i - 1] != '\\')) {
                    inStr = !inStr
                } else if (!inStr) {
                    if (c == '{') depth++
                    else if (c == '}') {
                        depth--
                        if (depth == 0) return i
                    }
                }
                i++
            }
            return -1
        }

        var openIdx = scanBackwardOpenBrace((anchorIdx - 1).coerceAtLeast(0))
        for (step in 0..1) {
            if (openIdx < 0) break
            val closeIdx = scanForwardCloseBrace(openIdx)
            if (closeIdx > openIdx) {
                val candidate = text.substring(openIdx, closeIdx + 1)
                if (!candidate.contains("\"edges\":[") && !candidate.contains("\"unified_stories\"") && fbTextContainsMedia(candidate)) {
                    return candidate
                }
            }
            if (openIdx <= 0) break
            openIdx = scanBackwardOpenBrace(openIdx - 1)
        }
        return null
    }

    internal fun findMatchingFacebookStoryCardChunks(rawText: String, targetIds: Set<String>): List<String> {
        if (rawText.isBlank() || targetIds.isEmpty()) return emptyList()
        val matched = LinkedHashSet<String>()

        fun tryParseAndCollect(candidateJson: String) {
            val cleaned = candidateJson.trim().removePrefix("for (;;);").trim()
            if (cleaned.length < 20) return
            var wholeParsed = false
            if ((cleaned.startsWith("{") || cleaned.startsWith("[")) && targetIds.any { cleaned.contains(it) }) {
                try {
                    when {
                        cleaned.startsWith("{") -> collectMatchedFbCardsFromJson(JSONObject(cleaned), targetIds, matchedListOrAdd(matched))
                        cleaned.startsWith("[") -> collectMatchedFbCardsFromJson(JSONArray(cleaned), targetIds, matchedListOrAdd(matched))
                    }
                    wholeParsed = true
                } catch (_: Exception) {
                }
            }
            if (wholeParsed || !cleaned.contains('\n')) return
            for (piece in cleaned.lines()) {
                val p = piece.trim().removePrefix("for (;;);").trim()
                if (p.length < 20) continue
                if (!targetIds.any { p.contains(it) }) continue
                try {
                    when {
                        p.startsWith("{") -> collectMatchedFbCardsFromJson(JSONObject(p), targetIds, matchedListOrAdd(matched))
                        p.startsWith("[") -> collectMatchedFbCardsFromJson(JSONArray(p), targetIds, matchedListOrAdd(matched))
                    }
                } catch (_: Exception) {
                }
            }
        }

        // 1. Direct JSON payload (GraphQL / Relay chunk / unit test JSON)
        val trimmedRaw = rawText.trim()
        if (trimmedRaw.startsWith("{") || trimmedRaw.startsWith("[") || trimmedRaw.startsWith("for (;;);")) {
            tryParseAndCollect(trimmedRaw)
        }

        // 2. Embedded <script type="application/json"> Relay payloads
        if (matched.isEmpty()) {
            val scriptPat = Regex("<script[^>]*type=[\"']application/json[\"'][^>]*>([\\s\\S]*?)</script>", RegexOption.IGNORE_CASE)
            for (m in scriptPat.findAll(rawText)) {
                val body = m.groupValues[1]
                if (targetIds.any { body.contains(it) }) {
                    tryParseAndCollect(body)
                }
            }
        }

        // 3. Brace-balanced object fallback for non-strict JS scripts (only on entity ID keys, never routeParams)
        if (matched.isEmpty()) {
            val idPattern = targetIds.joinToString("|") { Regex.escape(it) }
            val keyMatchPat = Regex("\"(?:id|story_card_id|story_card|card_id|post_id|legacy_fbid|story_id|video_id|videoId|legacy_attachment_id)\"\\s*:\\s*\"(?:$idPattern)=?\"")
            for (m in keyMatchPat.findAll(rawText)) {
                extractBraceBalancedObjectAt(rawText, m.range.first)?.let { matched.add(it) }
            }
        }

        return matched.toList()
    }

    private fun matchedListOrAdd(set: LinkedHashSet<String>): MutableList<String> {
        return object : ArrayList<String>() {
            override fun add(element: String): Boolean {
                set.add(element)
                return super.add(element)
            }
        }
    }

    internal fun extractFacebookFromHtml(
        html: String,
        targetCardId: String?,
        rawCardToken: String? = null,
        isStory: Boolean = true
    ): ResolvedSocialMedia? {
        fun unescapeFbUrl(raw: String): String {
            return raw.replace("\\\\/", "/")
                .replace("\\/", "/")
                .replace("\\\"", "\"")
                .replace("\\u0026", "&")
                .replace("\\u0025", "%")
                .replace("&amp;", "&")
                .trim()
        }

        val targetIds = buildFacebookTargetIdList(targetCardId, rawCardToken).toSet()
        val matchedChunks = if (targetIds.isNotEmpty()) {
            findMatchingFacebookStoryCardChunks(html, targetIds)
        } else {
            emptyList()
        }

        val isMultiStoryBucket = html.contains("unified_stories") ||
            html.contains("unified_stories_with_notes") ||
            FB_B64_CARD_TOKEN_REGEX.findAll(html).map { it.value.trimEnd('=') }.toSet().size > 1

        if (targetIds.isNotEmpty() && matchedChunks.isEmpty() && isMultiStoryBucket) {
            return null
        }

        val scopedMode = matchedChunks.isNotEmpty()
        val searchTargets = if (scopedMode) matchedChunks else listOf(html)
        val fallbackTitle = extractOgTitle(html).ifBlank {
            if (isStory) "Facebook_Story_${targetCardId ?: System.currentTimeMillis()}"
            else "Facebook_Video_${targetCardId ?: System.currentTimeMillis()}"
        }

        fun enclosingProgItem(src: String, mStart: Int, mEnd: Int): String {
            var depth = 0
            var openPos = -1
            var i = (mStart - 1).coerceAtLeast(0)
            val minI = (mStart - 350).coerceAtLeast(0)
            while (i >= minI) {
                val c = src[i]
                if (c == '"' && (i == 0 || src[i - 1] != '\\')) {
                    i--
                    while (i >= minI && !(src[i] == '"' && (i == 0 || src[i - 1] != '\\'))) i--
                } else if (c == '}') {
                    depth++
                } else if (c == '{') {
                    if (depth == 0) {
                        openPos = i
                        break
                    }
                    depth--
                }
                i--
            }
            if (openPos >= 0) {
                var d2 = 0
                var inS2 = false
                var j = openPos
                val maxJ = minOf(src.length, openPos + 500)
                while (j < maxJ) {
                    val c = src[j]
                    if (c == '"' && (j == 0 || src[j - 1] != '\\')) inS2 = !inS2
                    else if (!inS2) {
                        if (c == '{') d2++
                        else if (c == '}') {
                            d2--
                            if (d2 == 0) return src.substring(openPos, j + 1)
                        }
                    }
                    j++
                }
            }
            return src.substring((mStart - 140).coerceAtLeast(0), minOf(src.length, mEnd + 160))
        }

        fun extractFromChunk(chunk: String, allowOgImage: Boolean): ResolvedSocialMedia? {
            // 1. Facebook 2026 videoDeliveryResponseResult.progressive_urls -> HD ONLY first (key-order independent)
            val progRegex = Regex("\"progressive_url\"\\s*:\\s*\"(https:[^\"]+)\"")
            var hdProgUrl: String? = null
            var sdProgUrl: String? = null
            for (m in progRegex.findAll(chunk)) {
                val u = unescapeFbUrl(m.groupValues[1])
                if (!u.startsWith("http")) continue
                val itemBox = enclosingProgItem(chunk, m.range.first, m.range.last + 1)
                if (itemBox.contains("\"HD\"", ignoreCase = true)) {
                    if (hdProgUrl == null) hdProgUrl = u
                } else {
                    if (sdProgUrl == null) sdProgUrl = u
                }
            }
            val dashBestEarly = parseFacebookDashBest(chunk)
            if (dashBestEarly != null && dashBestEarly.isFullHd) {
                // 1080p+ DASH (+ AAC audio) beats the 720p progressive "HD" of the SAME story card
                return ResolvedSocialMedia(
                    title = fallbackTitle,
                    platform = "facebook",
                    dashVideoUrl = dashBestEarly.videoUrl,
                    dashAudioUrl = dashBestEarly.audioUrl
                )
            }
            if (hdProgUrl != null) {
                return ResolvedSocialMedia(title = fallbackTitle, platform = "facebook", videoUrl = hdProgUrl)
            }

            // 2. Classic HD video fields
            val hdVideoPatterns = listOf(
                Regex("\"browser_native_hd_url\"\\s*:\\s*\"(https:[^\"]+)\""),
                Regex("\"playable_url_quality_hd\"\\s*:\\s*\"(https:[^\"]+)\""),
                Regex("\"hd_src_no_ratelimit\"\\s*:\\s*\"(https:[^\"]+)\""),
                Regex("\"hd_src\"\\s*:\\s*\"(https:[^\"]+)\"")
            )
            for (pat in hdVideoPatterns) {
                val vUrl = pat.find(chunk)?.groupValues?.getOrNull(1)?.let(::unescapeFbUrl)
                if (!vUrl.isNullOrBlank() && vUrl.startsWith("http")) {
                    return ResolvedSocialMedia(title = fallbackTitle, platform = "facebook", videoUrl = vUrl)
                }
            }

            // 3. DASH Split <Representation mimeType="video/..."><BaseURL>...</BaseURL> (higher bitrate than SD progressive!)
            val dashVideoPat = Regex("<Representation[^>]*mimeType=[\"']video/[^\"']+[\"'][^>]*>[\\s\\S]*?<BaseURL[^>]*>([^<]+)</BaseURL>", RegexOption.IGNORE_CASE)
            val dashAudioPat = Regex("<Representation[^>]*mimeType=[\"']audio/[^\"']+[\"'][^>]*>[\\s\\S]*?<BaseURL[^>]*>([^<]+)</BaseURL>", RegexOption.IGNORE_CASE)
            val bwPat = Regex("bandwidth=[\"'](\\d+)[\"']", RegexOption.IGNORE_CASE)
            val xmlChunk = unescapeFbUrl(chunk)
                .replace("\\u003C", "<", ignoreCase = true)
                .replace("\\u003E", ">", ignoreCase = true)
                .replace("\\n", "\n")
            var bestDashVid: String? = null
            var bestBw = -1L
            for (m in dashVideoPat.findAll(xmlChunk)) {
                val u = unescapeFbUrl(m.groupValues[1])
                if (!u.startsWith("http")) continue
                val bw = bwPat.find(m.value)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
                if (bestDashVid == null || bw > bestBw) {
                    bestBw = bw
                    bestDashVid = u
                }
            }
            val dashAud = dashAudioPat.find(xmlChunk)?.groupValues?.getOrNull(1)?.let(::unescapeFbUrl)?.takeIf { it.startsWith("http") }
            if (bestDashVid != null) {
                return ResolvedSocialMedia(
                    title = fallbackTitle,
                    platform = "facebook",
                    dashVideoUrl = bestDashVid,
                    dashAudioUrl = dashAud
                )
            }

            // 4. SD Progressive fallback
            if (sdProgUrl != null) {
                return ResolvedSocialMedia(title = fallbackTitle, platform = "facebook", videoUrl = sdProgUrl)
            }
            val sdVideoPatterns = listOf(
                Regex("\"browser_native_sd_url\"\\s*:\\s*\"(https:[^\"]+)\""),
                Regex("\"playable_url\"\\s*:\\s*\"(https:[^\"]+)\""),
                Regex("\"sd_src_no_ratelimit\"\\s*:\\s*\"(https:[^\"]+)\""),
                Regex("\"sd_src\"\\s*:\\s*\"(https:[^\"]+)\""),
                Regex("\"base_url\"\\s*:\\s*\"(https:[^\"']*video[^\"]+)\"")
            )
            for (pat in sdVideoPatterns) {
                val vUrl = pat.find(chunk)?.groupValues?.getOrNull(1)?.let(::unescapeFbUrl)
                if (!vUrl.isNullOrBlank() && vUrl.startsWith("http")) {
                    return ResolvedSocialMedia(title = fallbackTitle, platform = "facebook", videoUrl = vUrl)
                }
            }

            // 5. HD Photo + Optional Story/Post Music Audio
            val imgs = LinkedHashSet<String>()
            val imgPatterns = mutableListOf(
                Regex("\"photo_image\"\\s*:\\s*\\{\"uri\"\\s*:\\s*\"(https:[^\"]+)\""),
                Regex("\"full_width_image\"\\s*:\\s*\\{\"uri\"\\s*:\\s*\"(https:[^\"]+)\""),
                Regex("\"viewer_image\"\\s*:\\s*\\{\"uri\"\\s*:\\s*\"(https:[^\"]+)\""),
                Regex("\"image\"\\s*:\\s*\\{\"uri\"\\s*:\\s*\"(https:[^\"']*scontent[^\"]+)\"")
            )
            if (allowOgImage) {
                imgPatterns.add(Regex("<meta[^>]+property=\"og:image\"[^>]+content=\"(https:[^\"]+)\""))
            }
            for (pat in imgPatterns) {
                for (m in pat.findAll(chunk)) {
                    val u = unescapeFbUrl(m.groupValues[1])
                    if (u.startsWith("http") && !u.contains("static.xx.fbcdn.net/rsrc")) {
                        imgs.add(u)
                    }
                    if (imgs.size >= 15) break
                }
                if (imgs.isNotEmpty()) break
            }

            var audioUrl: String? = null
            val audioPatterns = listOf(
                Regex("\"progressive_download_url\"\\s*:\\s*\"(https:[^\"]+)\""),
                Regex("\"progressive_url\"\\s*:\\s*\"(https:[^\"]+)\""),
                Regex("\"audio_url\"\\s*:\\s*\"(https:[^\"]+)\"")
            )
            for (pat in audioPatterns) {
                val aUrl = pat.find(chunk)?.groupValues?.getOrNull(1)?.let(::unescapeFbUrl)
                if (!aUrl.isNullOrBlank() && aUrl.startsWith("http")) {
                    audioUrl = aUrl
                    break
                }
            }

            if (imgs.isEmpty() && audioUrl == null) return null
            return ResolvedSocialMedia(
                title = fallbackTitle,
                platform = "facebook",
                imageUrls = imgs.toList(),
                audioUrl = audioUrl
            )
        }

        for (chunk in searchTargets) {
            val extracted = extractFromChunk(chunk, allowOgImage = !scopedMode)
            if (extracted != null) return extracted
        }
        return null
    }

    private fun decodeHtmlEntities(raw: String): String {
        var s = raw
            .replace("&amp;", "&")
            .replace("&#039;", "'")
            .replace("&apos;", "'")
            .replace("&quot;", "\"")
            .replace("&nbsp;", " ")
            .replace("&middot;", "·")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
        s = Regex("&#x([0-9a-fA-F]+);").replace(s) { m ->
            val cp = m.groupValues[1].toIntOrNull(16) ?: return@replace m.value
            if (Character.isValidCodePoint(cp)) String(Character.toChars(cp)) else m.value
        }
        s = Regex("&#(\\d+);").replace(s) { m ->
            val cp = m.groupValues[1].toIntOrNull() ?: return@replace m.value
            if (Character.isValidCodePoint(cp)) String(Character.toChars(cp)) else m.value
        }
        return s.replace('\u00A0', ' ').replace(Regex("[\\s\\u200B]+"), " ").trim()
    }

    private fun extractOgTitle(html: String): String {
        val m = Regex("<meta[^>]+property=\"og:title\"[^>]+content=\"([^\"]+)\"").find(html)
            ?: Regex("<title>([^<]+)</title>").find(html)
        val raw = m?.groupValues?.getOrNull(1).orEmpty()
        if (raw.isBlank()) return ""
        return decodeHtmlEntities(raw)
            .replace(" | Facebook", "")
            .replace(" | LinkedIn", "")
            .trim()
            .take(75)
    }

    /**
     * Resolves X (Twitter) videos (up to 1080p+), multi-photo tweets, GIFs, and X Articles / News posts
     * via `api.fxtwitter.com` with zero login required!
     */
    fun resolveXTwitter(context: Context, rawUrl: String): ResolvedSocialMedia? {
        val target = DownloadConfigBuilder.parseXStatusUrl(rawUrl)
        val statusId = target.statusId ?: return null
        val userSeg = target.username.orEmpty().ifBlank { "i" }
        val apiUrl = "https://api.fxtwitter.com/$userSeg/status/$statusId"

        return try {
            val conn = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 14_000
                setRequestProperty("User-Agent", "PhongVuDownloader/6.4.2")
                setRequestProperty("Accept", "application/json")
            }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.readText().orEmpty()
            conn.disconnect()
            if (code !in 200..299 || body.isBlank()) {
                return if (code == 401 || code == 403) {
                    ResolvedSocialMedia(
                        platform = "twitter",
                        requiresLogin = !CookiesManager.hasSessionFor(context, "twitter"),
                        loginPlatform = "twitter"
                    )
                } else {
                    null
                }
            }

            val root = JSONObject(body)
            val tweet = root.optJSONObject("tweet") ?: return null
            val authorObj = tweet.optJSONObject("author")
            val authorName = authorObj?.optString("name", "")?.trim().orEmpty()
            val screenName = authorObj?.optString("screen_name", "")?.trim().orEmpty()
            val createdAt = tweet.optString("created_at", "").trim()
            val rawText = tweet.optString("text", "").trim()

            // Optional X Long-form Article (News / Blog on X)
            val articleObj = tweet.optJSONObject("article")
            val articleTitle = articleObj?.optString("title", "")?.trim().orEmpty()
            val articlePreview = articleObj?.optString("preview_text", "")?.trim().orEmpty()
            val articleBlocksSb = StringBuilder()
            val contentBlocks = articleObj?.optJSONObject("content")?.optJSONArray("blocks")
            if (contentBlocks != null) {
                for (i in 0 until contentBlocks.length()) {
                    val blkText = contentBlocks.optJSONObject(i)?.optString("text", "")?.trim().orEmpty()
                    if (blkText.isNotBlank()) articleBlocksSb.append(blkText).append("\n\n")
                }
            }
            val fullArticleBody = articleBlocksSb.toString().trim().ifBlank { articlePreview }

            val baseTitle = when {
                articleTitle.isNotBlank() -> articleTitle.take(80)
                rawText.isNotBlank() -> rawText.replace(Regex("https?://\\S+"), "").trim().ifBlank { "X_$screenName" }.take(80)
                authorName.isNotBlank() -> "X_${authorName}_$statusId"
                else -> "X_$statusId"
            }

            val mediaObj = tweet.optJSONObject("media")
            val videos = mutableListOf<String>()
            val photos = mutableListOf<String>()

            fun pickBestVideoUrl(vObj: JSONObject?): String? {
                if (vObj == null) return null
                var bestUrl = vObj.optString("url", "").trim().takeIf { it.startsWith("http") }
                var bestBitrate = -1
                val variants = vObj.optJSONArray("variants")
                if (variants != null) {
                    for (i in 0 until variants.length()) {
                        val vr = variants.optJSONObject(i) ?: continue
                        val ct = vr.optString("content_type", "")
                        val u = vr.optString("url", "").trim()
                        val br = vr.optInt("bitrate", 0)
                        if (ct.contains("mp4", ignoreCase = true) && u.startsWith("http") && br >= bestBitrate) {
                            bestBitrate = br
                            bestUrl = u
                        }
                    }
                }
                return bestUrl
            }

            val vidArr = mediaObj?.optJSONArray("videos")
            if (vidArr != null) {
                for (i in 0 until vidArr.length()) {
                    pickBestVideoUrl(vidArr.optJSONObject(i))?.let { videos.add(it) }
                }
            }
            val photoArr = mediaObj?.optJSONArray("photos")
            if (photoArr != null) {
                for (i in 0 until photoArr.length()) {
                    val pu = photoArr.optJSONObject(i)?.optString("url", "")?.trim().orEmpty()
                    if (pu.startsWith("http")) {
                        val origUrl = if (pu.contains("pbs.twimg.com/media/") && !pu.contains("name=")) {
                            if (pu.contains("?")) "$pu&name=orig" else "$pu?name=orig"
                        } else {
                            pu
                        }
                        photos.add(origUrl)
                    }
                }
            }
            // Cover image for X Article if present
            val artCover = articleObj?.optJSONObject("cover_media")
                ?.optJSONObject("media_info")?.optString("original_img_url", "")?.trim().orEmpty()
            if (artCover.startsWith("http") && artCover !in photos) {
                photos.add(artCover)
            }

            val formattedNewsText = buildString {
                if (articleTitle.isNotBlank()) append(articleTitle).append("\n")
                if (authorName.isNotBlank() || screenName.isNotBlank()) {
                    append("Tác giả: ").append(authorName)
                    if (screenName.isNotBlank()) append(" (@").append(screenName).append(")")
                    append("\n")
                }
                if (createdAt.isNotBlank()) append("Thời gian: ").append(createdAt).append("\n")
                append("Nguồn: ").append(target.url).append("\n")
                append("========================================\n\n")
                if (fullArticleBody.isNotBlank()) {
                    append(fullArticleBody)
                } else if (rawText.isNotBlank()) {
                    append(rawText)
                }
            }.trim()

            // Multi-video tweet -> bundle cleanly into extraItems
            if (videos.size > 1) {
                val items = videos.mapIndexed { idx, vUrl ->
                    ResolvedSocialMedia(
                        title = "${baseTitle}_${idx + 1}",
                        platform = "twitter",
                        videoUrl = vUrl
                    )
                }
                return items.first().copy(extraItems = items.drop(1))
            }
            if (videos.size == 1) {
                return ResolvedSocialMedia(
                    title = baseTitle,
                    platform = "twitter",
                    videoUrl = videos.first(),
                    articleText = if (fullArticleBody.length >= 60) formattedNewsText else null
                )
            }
            if (photos.isNotEmpty() || formattedNewsText.length >= 40) {
                return ResolvedSocialMedia(
                    title = baseTitle,
                    platform = "twitter",
                    imageUrls = photos,
                    articleText = if (fullArticleBody.isNotBlank() || photos.isEmpty()) formattedNewsText else null
                )
            }
            null
        } catch (e: Exception) {
            Log.w(TAG, "X/Twitter fxtwitter resolve error: ${e.message}")
            null
        }
    }

    /**
     * Resolves LinkedIn native Videos (`dms.licdn.com`), HLS streams, HD Post Images/Carousels,
     * and LinkedIn Pulse News/Articles using Tier 1 Desktop HTTP + Tier 2 Chromium WebView interceptor.
     */
    fun resolveLinkedIn(context: Context, rawUrl: String): ResolvedSocialMedia? {
        val cookieHeader = CookiesManager.buildCookieHeader(context, "linkedin.com")
        val hasSession = CookiesManager.hasSessionFor(context, "linkedin")

        // Tier 1: Fast Desktop HTML + JSON-LD + data-sources parser
        val httpResolved = try {
            val conn = (URL(rawUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = true
                connectTimeout = 12_000
                readTimeout = 15_000
                setRequestProperty(
                    "User-Agent",
                    WebViewStealthHelper.DESKTOP_CHROME_UA
                )
                setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                setRequestProperty("Accept-Language", "en-US,en;q=0.9,vi;q=0.8")
                if (cookieHeader.isNotBlank()) setRequestProperty("Cookie", cookieHeader)
            }
            val code = conn.responseCode
            val finalUrl = conn.url?.toString().orEmpty()
            val html = if (code in 200..299) conn.inputStream.bufferedReader().readText() else ""
            conn.disconnect()

            if (html.isNotBlank() && !finalUrl.contains("/authwall", ignoreCase = true) && !finalUrl.contains("/uas/login", ignoreCase = true)) {
                parseLinkedInHtml(html, rawUrl)
            } else {
                null
            }
        } catch (e: Exception) {
            Log.w(TAG, "LinkedIn HTTP resolve note: ${e.message}")
            null
        }

        if (httpResolved != null && httpResolved.hasMedia()) {
            return httpResolved
        }

        // Tier 2: Chromium-native WebView Interceptor (handles JS-rendered feed updates & signed-in posts!)
        val wvObj = WebViewApiFetcher.fetchLinkedInMedia(context, rawUrl)
        if (wvObj != null) {
            if (wvObj.optBoolean("loginWall", false)) {
                return ResolvedSocialMedia(
                    platform = "linkedin",
                    requiresLogin = true,
                    loginPlatform = "linkedin",
                    errorDetail = if (hasSession) {
                        "Phiên đăng nhập LinkedIn đã hết hạn hoặc bài viết thuộc nhóm riêng tư. Vào Cài đặt -> Kết nối lại LinkedIn."
                    } else {
                        "Bài đăng LinkedIn này yêu cầu đăng nhập. Bấm nút \"Đăng nhập LinkedIn\" bên dưới (1 chạm) rồi tải ngay!"
                    }
                )
            }
            val vid = wvObj.optString("videoUrl", "").trim().takeIf { it.startsWith("http") }
            val hls = wvObj.optString("hlsUrl", "").trim().takeIf { it.startsWith("http") }
            val title = wvObj.optString("title", "").trim().ifBlank { "LinkedIn_${System.currentTimeMillis()}" }.take(80)
            val artBody = wvObj.optString("articleText", "").trim()
            val imgs = mutableListOf<String>()
            val imgArr = wvObj.optJSONArray("imageUrls")
            if (imgArr != null) {
                for (i in 0 until imgArr.length()) {
                    val u = imgArr.optString(i, "").trim()
                    if (u.startsWith("http")) imgs.add(u)
                }
            }
            val formattedArt = if (artBody.length >= 40) {
                "$title\nNguồn: $rawUrl\n========================================\n\n$artBody"
            } else {
                null
            }
            val res = ResolvedSocialMedia(
                title = title,
                platform = "linkedin",
                videoUrl = vid,
                hlsUrl = hls,
                imageUrls = imgs,
                articleText = if (vid == null && hls == null) formattedArt else null
            )
            if (res.hasMedia()) return res
        }

        if (!hasSession) {
            return ResolvedSocialMedia(
                platform = "linkedin",
                requiresLogin = true,
                loginPlatform = "linkedin",
                errorDetail = "Bài đăng LinkedIn này yêu cầu đăng nhập. Bấm nút \"Đăng nhập LinkedIn\" bên dưới (1 chạm) rồi tải ngay!"
            )
        }
        return null
    }

    private fun parseLinkedInHtml(html: String, sourceUrl: String): ResolvedSocialMedia? {
        var bestVideo: String? = null
        var bestHls: String? = null
        var bestBitrate = -1
        var title = extractOgTitle(html)
        var articleBody = ""
        val imgs = LinkedHashSet<String>()

        fun unescHtml(s: String): String = s
            .replace("&quot;", "\"")
            .replace("&amp;", "&")
            .replace("&#39;", "'")
            .replace("&#x27;", "'")
            .replace("\\/", "/")
            .replace("\\u0026", "&")

        // 1. Parse LinkedIn native video `data-sources="[...]"` JSON array (highest bitrate MP4!)
        val dsRegex = Regex("data-sources=\"(\\[[^\"<>]+\\])\"", RegexOption.IGNORE_CASE)
        for (m in dsRegex.findAll(html)) {
            try {
                val arr = JSONArray(unescHtml(m.groupValues[1]))
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val src = o.optString("src", "").trim()
                    val br = o.optInt("data-bitrate", o.optInt("bitrate", 0))
                    if (src.startsWith("http")) {
                        if (src.contains(".m3u8", ignoreCase = true)) {
                            if (bestHls == null) bestHls = src
                        } else if (br >= bestBitrate) {
                            bestBitrate = br
                            bestVideo = src
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }

        // 2. Parse `<script type="application/ld+json">` (VideoObject / Article / NewsArticle / SocialMediaPosting)
        val ldRegex = Regex("<script[^>]+type=[\"']application/ld\\+json[\"'][^>]*>([\\s\\S]*?)</script>", RegexOption.IGNORE_CASE)
        for (m in ldRegex.findAll(html)) {
            val rawJson = m.groupValues[1].trim()
            try {
                val obj = JSONObject(rawJson)
                val cUrl = obj.optString("contentUrl", "").trim()
                if (cUrl.startsWith("http")) {
                    if (cUrl.contains(".m3u8", ignoreCase = true) && bestHls == null) bestHls = cUrl
                    else if (bestVideo == null) bestVideo = cUrl
                }
                val hl = obj.optString("headline", "").trim()
                if (hl.isNotBlank() && title.isBlank()) title = hl.take(80)
                val body = obj.optString("articleBody", "").trim()
                if (body.length > articleBody.length) articleBody = body

                val imgField = obj.opt("image")
                when (imgField) {
                    is String -> if (imgField.startsWith("http")) imgs.add(imgField)
                    is JSONObject -> imgField.optString("url", "").takeIf { it.startsWith("http") }?.let { imgs.add(it) }
                    is JSONArray -> {
                        for (i in 0 until imgField.length()) {
                            val el = imgField.opt(i)
                            if (el is String && el.startsWith("http")) imgs.add(el)
                            else if (el is JSONObject) el.optString("url", "").takeIf { it.startsWith("http") }?.let { imgs.add(it) }
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }

        // 3. Direct dms.licdn.com fallback regex
        if (bestVideo == null) {
            Regex("https://dms\\.licdn\\.com/playlist/vid/[^\"'\\s<>\\\\]+\\.mp4[^\"'\\s<>\\\\]*", RegexOption.IGNORE_CASE)
                .find(html)?.value?.let { bestVideo = unescHtml(it) }
        }
        if (bestHls == null) {
            Regex("https://dms\\.licdn\\.com/playlist/vid/[^\"'\\s<>\\\\]+\\.m3u8[^\"'\\s<>\\\\]*", RegexOption.IGNORE_CASE)
                .find(html)?.value?.let { bestHls = unescHtml(it) }
        }

        // 4. HD Post / Article Images on media.licdn.com/dms/image
        val imgRegex = Regex("https://media\\.licdn\\.com/dms/image/[^\"'\\s<>\\\\]+", RegexOption.IGNORE_CASE)
        for (m in imgRegex.findAll(html)) {
            val u = unescHtml(m.value)
            val low = u.lowercase()
            if ((low.contains("feedshare") || low.contains("article-cover") || low.contains("article-inline") || low.contains("videocover")) &&
                !low.contains("profile-displayphoto") && !low.contains("company-logo") && !low.contains("shrink_100")
            ) {
                imgs.add(u)
                if (imgs.size >= 10) break
            }
        }

        // 5. Fallback article/news description from og:description if LinkedIn Pulse or text post
        if (articleBody.isBlank()) {
            val ogDesc = Regex("<meta[^>]+(?:property|name)=[\"'](?:og:description|description)[\"'][^>]+content=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.getOrNull(1)?.let { unescHtml(it).trim() }.orEmpty()
            if (ogDesc.length >= 60) articleBody = ogDesc
        }

        val finalTitle = title.ifBlank { "LinkedIn_${System.currentTimeMillis()}" }.take(80)
        val formattedArticle = if (articleBody.length >= 40) {
            "$finalTitle\nNguồn: $sourceUrl\n========================================\n\n$articleBody"
        } else {
            null
        }

        val resolved = ResolvedSocialMedia(
            title = finalTitle,
            platform = "linkedin",
            videoUrl = bestVideo,
            hlsUrl = bestHls,
            imageUrls = imgs.toList(),
            articleText = if (bestVideo == null && bestHls == null) formattedArticle else null
        )
        return if (resolved.hasMedia()) resolved else null
    }

    /**
     * High-speed CDN downloader with automatic 4-stream parallel HTTP Range acceleration
     * for files >= 4 MB (2x-4x faster on X, LinkedIn, FB, IG, TikTok HD!), falling back cleanly
     * to a 256KB-buffered single stream when the CDN does not advertise byte ranges.
     */
    fun downloadUrlToFile(
        url: String,
        destFile: File,
        cookieHeader: String = "",
        referer: String = "",
        onBytes: ((downloaded: Long, total: Long, bytesPerSec: Long) -> Unit)? = null
    ): Boolean {
        return try {
            var finalUrl = url
            var totalLen = -1L
            var acceptsRanges = false

            // 1. Resolve redirects & inspect Content-Length / Accept-Ranges via fast HEAD probe
            for (hop in 0 until 5) {
                val head = (URL(finalUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "HEAD"
                    instanceFollowRedirects = false
                    connectTimeout = 8_000
                    readTimeout = 8_000
                    setRequestProperty("User-Agent", MOBILE_UA)
                    if (cookieHeader.isNotBlank()) setRequestProperty("Cookie", cookieHeader)
                    if (referer.isNotBlank()) setRequestProperty("Referer", referer)
                }
                val code = head.responseCode
                val loc = head.getHeaderField("Location")
                if (code in 300..399 && !loc.isNullOrBlank() && loc.startsWith("http")) {
                    head.disconnect()
                    finalUrl = loc
                    continue
                }
                if (code in 200..299) {
                    totalLen = head.contentLengthLong
                    acceptsRanges = head.getHeaderField("Accept-Ranges")?.contains("bytes", ignoreCase = true) == true
                }
                head.disconnect()
                break
            }

            // 2. Parallel 6-12 stream HTTP Range Turbo for HD media (>= ~1.5 MB). Many CDNs (fbcdn/tiktokcdn) reject HEAD
            //    or omit Accept-Ranges, so probe with a 1-byte ranged GET before giving up on parallelism.
            if (!(acceptsRanges && totalLen > 0)) {
                try {
                    val probe = (URL(finalUrl).openConnection() as HttpURLConnection).apply {
                        instanceFollowRedirects = true
                        connectTimeout = 8_000
                        readTimeout = 8_000
                        setRequestProperty("User-Agent", MOBILE_UA)
                        setRequestProperty("Range", "bytes=0-0")
                        setRequestProperty("Accept-Encoding", "identity")
                        if (cookieHeader.isNotBlank()) setRequestProperty("Cookie", cookieHeader)
                        if (referer.isNotBlank()) setRequestProperty("Referer", referer)
                    }
                    if (probe.responseCode == 206) {
                        val probedTotal = parseContentRangeTotal(probe.getHeaderField("Content-Range"))
                        if (probedTotal > 0) {
                            totalLen = probedTotal
                            acceptsRanges = true
                        }
                    }
                    probe.disconnect()
                } catch (_: Exception) {
                }
            }
            val streamCount = chooseParallelStreamCount(totalLen)
            if (acceptsRanges && streamCount > 1) {
                var parallelOk = false
                for (attempt in 0 until 2) {
                    parallelOk = downloadParallelRanges(finalUrl, destFile, totalLen, cookieHeader, referer, onBytes, streamCount)
                    if (parallelOk) break
                    if (destFile.exists()) destFile.delete()
                }
                if (parallelOk) return true
                if (destFile.exists()) destFile.delete()
            }

            // 3. Single-stream 256KB-buffered high-speed fallback (also handles CDNs blocking HEAD/Range)
            var cur = finalUrl
            for (hop in 0 until 5) {
                val conn = (URL(cur).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    setRequestProperty("User-Agent", MOBILE_UA)
                    if (cookieHeader.isNotBlank()) setRequestProperty("Cookie", cookieHeader)
                    if (referer.isNotBlank()) setRequestProperty("Referer", referer)
                }
                val code = conn.responseCode
                val loc = conn.getHeaderField("Location")
                if (code in 300..399 && !loc.isNullOrBlank() && loc.startsWith("http")) {
                    conn.disconnect()
                    cur = loc
                    continue
                }
                if (code !in 200..299) {
                    conn.disconnect()
                    return false
                }
                val streamLen = conn.contentLengthLong
                val startNs = System.nanoTime()
                var lastReportNs = startNs
                var readTotal = 0L
                conn.inputStream.use { input ->
                    FileOutputStream(destFile).use { out ->
                        val buf = ByteArray(256 * 1024)
                        var n: Int
                        while (input.read(buf).also { n = it } != -1) {
                            out.write(buf, 0, n)
                            readTotal += n
                            if (onBytes != null) {
                                val now = System.nanoTime()
                                if (now - lastReportNs >= 220_000_000L) {
                                    lastReportNs = now
                                    val elapsedSec = ((now - startNs) / 1_000_000_000.0).coerceAtLeast(0.05)
                                    onBytes(readTotal, streamLen, (readTotal / elapsedSec).toLong())
                                }
                            }
                        }
                    }
                }
                conn.disconnect()
                return destFile.exists() && destFile.length() > 512L
            }
            false
        } catch (e: Exception) {
            Log.w(TAG, "Direct download error ($url): ${e.message}")
            false
        }
    }

    private fun downloadParallelRanges(
        url: String,
        destFile: File,
        totalLen: Long,
        cookieHeader: String,
        referer: String,
        onBytes: ((downloaded: Long, total: Long, bytesPerSec: Long) -> Unit)?,
        threadsCount: Int
    ): Boolean {
        val chunkSize = totalLen / threadsCount
        val downloaded = java.util.concurrent.atomic.AtomicLong(0L)
        val failed = java.util.concurrent.atomic.AtomicBoolean(false)
        val startNs = System.nanoTime()
        val lastReportNs = java.util.concurrent.atomic.AtomicLong(startNs)

        return try {
            java.io.RandomAccessFile(destFile, "rw").use { it.setLength(totalLen) }
            val workers = (0 until threadsCount).map { idx ->
                val start = idx * chunkSize
                val end = if (idx == threadsCount - 1) totalLen - 1 else (start + chunkSize - 1)
                Thread {
                    var conn: HttpURLConnection? = null
                    try {
                        conn = (URL(url).openConnection() as HttpURLConnection).apply {
                            instanceFollowRedirects = true
                            connectTimeout = 15_000
                            readTimeout = 30_000
                            setRequestProperty("User-Agent", MOBILE_UA)
                            setRequestProperty("Range", "bytes=$start-$end")
                            setRequestProperty("Accept-Encoding", "identity")
                            if (cookieHeader.isNotBlank()) setRequestProperty("Cookie", cookieHeader)
                            if (referer.isNotBlank()) setRequestProperty("Referer", referer)
                        }
                        if (conn.responseCode != 206) {
                            failed.set(true)
                            return@Thread
                        }
                        java.io.RandomAccessFile(destFile, "rw").use { raf ->
                            raf.seek(start)
                            conn.inputStream.use { input ->
                                val buf = ByteArray(256 * 1024)
                                var n = 0
                                while (!failed.get() && input.read(buf).also { n = it } != -1) {
                                    raf.write(buf, 0, n)
                                    val curTotal = downloaded.addAndGet(n.toLong())
                                    if (onBytes != null) {
                                        val now = System.nanoTime()
                                        val prev = lastReportNs.get()
                                        if (now - prev >= 220_000_000L && lastReportNs.compareAndSet(prev, now)) {
                                            val elapsedSec = ((now - startNs) / 1_000_000_000.0).coerceAtLeast(0.05)
                                            onBytes(curTotal, totalLen, (curTotal / elapsedSec).toLong())
                                        }
                                    }
                                }
                            }
                        }
                    } catch (_: Exception) {
                        failed.set(true)
                    } finally {
                        conn?.disconnect()
                    }
                }.apply { start() }
            }
            workers.forEach { it.join(480_000L) }
            !failed.get() && downloaded.get() >= totalLen && destFile.exists() && destFile.length() == totalLen
        } catch (_: Exception) {
            false
        }
    }
}

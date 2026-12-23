package com.phongvu.videodownloader

import java.io.File
import java.util.Locale
import java.util.regex.Pattern

/**
 * Pure, unit-testable download configuration & parser logic matching VU DOWNLOADER FINAL v6.2.
 * Key v6.2 guarantees:
 *  - TikTok / Douyin: Strictly muxed original streams (`b[vcodec!=none][acodec!=none]`) -> NEVER loses creator voiceover!
 *  - Facebook / IG / Threads / X: Uses `bv[acodec=none]` -> NEVER overwrites already-muxed original audio!
 *  - All non-YouTube social platforms: Original-only mode (best quality + original audio, no subs/dual-audio).
 *  - YouTube (MrBeast / Mark Rober): 4K60 + Studio VI+EN Dual-Audio (excludes DRC & descriptive) + Clean VI+EN Subs.
 *  - Full real-time progress parsing for BOTH `yt-dlp` AND `aria2c` (`DL:`, `(pct%)`, `ETA:`).
 */
object DownloadConfigBuilder {

    data class DownloadOptions(
        val url: String,
        val quality: String = "max",           // max, 2160, 1440, 1080, 720, 480
        val mode: String = "mp4",              // mp4, mp3, m4a, flac, srt
        val audioTrack: String = "dual_vi_en", // auto, dual_vi_en, vi, en
        val subtitleMode: String = "embed_vi_en", // off, embed_vi_en, embed_vi, srt_sidecar
        val useAria2: Boolean = true,
        val engineMode: String = "native",     // native, cloud
        val muxPhotoAudio: Boolean = true      // true: merge Photo+Audio into MP4; false: save separate MP3 + original Photos
    )

    data class InstagramTarget(
        val normalizedUrl: String,
        val highlightId: String? = null,
        val storyMediaId: String? = null,
        val userId: String? = null,
        val username: String? = null,
        val shortcode: String? = null,
        val isStoryOrHighlight: Boolean = false
    )

    data class FacebookStoryTarget(
        val url: String,
        val bucketId: String? = null,
        val rawCardToken: String? = null,
        val cardId: String? = null,
        val isStory: Boolean = false
    )

    data class XStatusTarget(
        val url: String,
        val username: String? = null,
        val statusId: String? = null,
        val isStatus: Boolean = false
    )

    data class ProgressStats(
        val pct: Int? = null,
        val speed: String = "",
        val size: String = "",
        val eta: String = "",
        val stage: String = ""
    )

    private val URL_REGEX = Pattern.compile("https?://[^\\s]+")
    private val UNMERGED_FRAGMENT_REGEX = Regex("\\.f[0-9A-Za-z_-]+\\.(mp4|m4a|webm|mp3|opus|mkv|ts)$", RegexOption.IGNORE_CASE)
    private val YTDLP_LINE_SPEED = Regex("at\\s+([0-9.]+\\s*[KMGTP]?i?B/s)", RegexOption.IGNORE_CASE)
    private val YTDLP_LINE_SIZE = Regex("of\\s+~?\\s*([0-9.]+\\s*[KMGTP]?i?B)", RegexOption.IGNORE_CASE)
    private val YTDLP_LINE_PCT = Regex("(\\d+(?:\\.\\d+)?)%")
    private val ARIA2_SPEED = Regex("DL:([0-9.]+[KMGTP]?i?B)", RegexOption.IGNORE_CASE)
    private val ARIA2_SIZE = Regex("([0-9.]+[KMGTP]?i?B/[0-9.]+[KMGTP]?i?B)", RegexOption.IGNORE_CASE)
    private val ARIA2_PCT = Regex("\\((\\d{1,3})%\\)")
    private val ARIA2_ETA = Regex("ETA:([0-9a-zA-Z:]+)")

    fun extractCleanUrl(rawInput: String): String {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return ""
        val matcher = URL_REGEX.matcher(trimmed)
        if (!matcher.find()) return trimmed
        return matcher.group()
            .trimEnd('/', '?', ',', '.', ';', '!', ')', ']', '}', '"', '\'', '”', '’')
    }

    fun normalizeDouyinUrl(url: String): String {
        val lower = url.lowercase(Locale.ROOT)
        if (!lower.contains("douyin") && !lower.contains("iesdouyin")) return url
        val m1 = Pattern.compile("/(?:video|note|share/video)/(\\d+)").matcher(url)
        if (m1.find()) return "https://www.douyin.com/video/${m1.group(1)}"
        val m2 = Pattern.compile("modal_id=(\\d+)").matcher(url)
        if (m2.find()) return "https://www.douyin.com/video/${m2.group(1)}"
        return url
    }

    fun isTikTokPhotoUrl(url: String): Boolean {
        val lower = url.lowercase(Locale.ROOT)
        return lower.contains("tiktok.com") && lower.contains("/photo/")
    }

    /**
     * Rewrites TikTok Photo Mode URLs (`/photo/<id>`) to `/video/<id>` so yt-dlp's TikTokIE
     * extracts the HD cover/photo + original soundtrack cleanly instead of raising Unsupported URL!
     */
    fun normalizeTikTokUrl(url: String): String {
        val lower = url.lowercase(Locale.ROOT)
        if (!lower.contains("tiktok.com") || !lower.contains("/photo/")) return url
        return url.replace(Regex("/photo/(\\d+)", RegexOption.IGNORE_CASE), "/video/$1")
    }

    private const val IG_SHORTCODE_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    fun instagramShortcodeToMediaId(shortcode: String): String? {
        if (shortcode.isBlank()) return null
        var id = java.math.BigInteger.ZERO
        val base64 = java.math.BigInteger.valueOf(64L)
        for (ch in shortcode) {
            val idx = IG_SHORTCODE_ALPHABET.indexOf(ch)
            if (idx < 0) return null
            id = id.multiply(base64).add(java.math.BigInteger.valueOf(idx.toLong()))
        }
        return id.toString()
    }

    private fun decodeBase64Flexible(raw: String): String? {
        return try {
            val clean = raw.replace('-', '+').replace('_', '/').filter { !it.isWhitespace() }
            val table = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
            val out = java.io.ByteArrayOutputStream()
            var buf = 0
            var bits = 0
            for (ch in clean) {
                if (ch == '=') break
                val v = table.indexOf(ch)
                if (v < 0) return null
                buf = (buf shl 6) or v
                bits += 6
                if (bits >= 8) {
                    bits -= 8
                    out.write((buf shr bits) and 0xFF)
                }
            }
            String(out.toByteArray(), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Parses Instagram Highlight share URLs (`/s/<base64>?story_media_id=<mediaId>_<userId>`),
     * `/stories/highlights/<id>/`, `/stories/<user>/<id>/`, and `/p|reel|tv/<shortcode>/`.
     */
    fun parseInstagramUrl(url: String): InstagramTarget {
        val lower = url.lowercase(Locale.ROOT)
        if (!lower.contains("instagram.com") && !lower.contains("instagr.am")) {
            return InstagramTarget(normalizedUrl = url)
        }

        // Extract optional ?story_media_id=4030925188029840797_70644495525
        val storyParamMatch = Regex("[?&]story_media_id=(\\d+)(?:_(\\d+))?").find(url)
        val paramMediaId = storyParamMatch?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
        val paramUserId = storyParamMatch?.groupValues?.getOrNull(2)?.takeIf { it.isNotBlank() }

        // Case 1: /s/<base64> (e.g. aGlnaGxpZ2h0OjE4MjE5Njk2MzU1MzYwODEz -> "highlight:18219696355360813")
        val shortShareMatch = Regex("instagram\\.com/s/([A-Za-z0-9_=-]+)", RegexOption.IGNORE_CASE).find(url)
        if (shortShareMatch != null) {
            val decoded = decodeBase64Flexible(shortShareMatch.groupValues[1]) ?: ""
            val hlMatch = Regex("highlight:(\\d+)").find(decoded)
            if (hlMatch != null) {
                val hlId = hlMatch.groupValues[1]
                return InstagramTarget(
                    normalizedUrl = "https://www.instagram.com/stories/highlights/$hlId/",
                    highlightId = hlId,
                    storyMediaId = paramMediaId,
                    userId = paramUserId,
                    isStoryOrHighlight = true
                )
            }
            if (paramMediaId != null) {
                return InstagramTarget(
                    normalizedUrl = url,
                    storyMediaId = paramMediaId,
                    userId = paramUserId,
                    isStoryOrHighlight = true
                )
            }
        }

        // Case 2: /stories/highlights/<highlightId>/
        val hlDirect = Regex("instagram\\.com/stories/highlights/(\\d+)", RegexOption.IGNORE_CASE).find(url)
        if (hlDirect != null) {
            val hlId = hlDirect.groupValues[1]
            return InstagramTarget(
                normalizedUrl = "https://www.instagram.com/stories/highlights/$hlId/",
                highlightId = hlId,
                storyMediaId = paramMediaId,
                userId = paramUserId,
                isStoryOrHighlight = true
            )
        }

        // Case 3: /stories/<username>/<storyId>/ OR /stories/<username>/
        val storyDirect = Regex("instagram\\.com/stories/([^/?#]+)(?:/(\\d+))?", RegexOption.IGNORE_CASE).find(url)
        if (storyDirect != null) {
            val uname = storyDirect.groupValues[1]
            if (!uname.equals("highlights", ignoreCase = true)) {
                val sid = storyDirect.groupValues.getOrNull(2)?.takeIf { it.isNotBlank() } ?: paramMediaId
                return InstagramTarget(
                    normalizedUrl = url,
                    storyMediaId = sid,
                    userId = paramUserId,
                    username = uname,
                    isStoryOrHighlight = true
                )
            }
        }

        // Case 4: /p/<shortcode>/, /reel/<shortcode>/, /reels/<shortcode>/, /tv/<shortcode>/
        val postMatch = Regex("instagram\\.com/(?:[^/?#]+/)?(?:p|reels?|tv)/([A-Za-z0-9_-]+)", RegexOption.IGNORE_CASE).find(url)
        if (postMatch != null) {
            val sc = postMatch.groupValues[1]
            return InstagramTarget(
                normalizedUrl = url,
                shortcode = sc,
                storyMediaId = instagramShortcodeToMediaId(sc),
                isStoryOrHighlight = false
            )
        }

        return InstagramTarget(normalizedUrl = url, storyMediaId = paramMediaId, userId = paramUserId)
    }

    /**
     * Parses Facebook Story URLs like:
     * `https://www.facebook.com/stories/221801962088844/UzpfSVNDOjE0OTU2MDY5MjYwMTI1MzI=/?bucket_count=9`
     * Decodes Base64 card token (`S:_ISC:1495606926012532`) to extract exact numeric card ID `1495606926012532`.
     */
    fun parseFacebookStoryUrl(url: String): FacebookStoryTarget {
        val lower = url.lowercase(Locale.ROOT)
        if (!lower.contains("facebook.com") && !lower.contains("fb.com")) {
            return FacebookStoryTarget(url = url, isStory = false)
        }
        val m = Regex("facebook\\.com/stories/([^/?#]+)(?:/([^/?#]+))?", RegexOption.IGNORE_CASE).find(url)
            ?: return FacebookStoryTarget(url = url, isStory = false)
        val bucketId = m.groupValues[1].takeIf { it.isNotBlank() }
        val rawToken = m.groupValues.getOrNull(2)?.takeIf { it.isNotBlank() }
        val decoded = rawToken?.let { decodeBase64Flexible(it) }.orEmpty()
        val cardId = Regex("(\\d{8,})$").find(decoded)?.groupValues?.getOrNull(1)
            ?: rawToken?.takeIf { it.all { ch -> ch.isDigit() } }
        return FacebookStoryTarget(
            url = url,
            bucketId = bucketId,
            rawCardToken = rawToken,
            cardId = cardId,
            isStory = true
        )
    }

    /**
     * Extracts numeric Facebook Reel/Video ID (`>= 8` digits) from canonical or resolved URLs:
     * `/reel/<id>`, `/reels/<id>`, `/videos/<id>`, `/watch/?v=<id>`.
     */
    fun extractFacebookVideoId(url: String): String? {
        val lower = url.lowercase(Locale.ROOT)
        if (!lower.contains("facebook.com") && !lower.contains("fb.com")) return null
        val patterns = listOf(
            Regex("/(?:reel|reels)/(\\d{8,})", RegexOption.IGNORE_CASE),
            Regex("/videos/(?:[^/?#]+/)?(\\d{8,})", RegexOption.IGNORE_CASE),
            Regex("/watch/(?:\\?[^#]*\\bv=)?(\\d{8,})", RegexOption.IGNORE_CASE),
            Regex("[?&]v=(\\d{8,})", RegexOption.IGNORE_CASE)
        )
        for (p in patterns) {
            val id = p.find(url)?.groupValues?.getOrNull(1)
            if (!id.isNullOrBlank()) return id
        }
        return null
    }

    /**
     * Canonicalizes resolved Facebook Reel/Video URLs by stripping tracking query parameters
     * (`rdid=`, `share_url=`, `mibextid=`), while leaving `/stories/...` and `/watch/?v=...` untouched.
     */
    fun canonicalizeFacebookUrl(url: String): String {
        val lower = url.lowercase(Locale.ROOT)
        if (!lower.contains("facebook.com") && !lower.contains("fb.com")) return url
        if (lower.contains("/stories/") || lower.contains("/watch/")) return url
        val reelMatch = Regex("https?://[^/]*facebook\\.com/(?:reel|reels)/(\\d{8,})(?:[/?#].*)?", RegexOption.IGNORE_CASE).find(url)
        if (reelMatch != null) {
            return "https://www.facebook.com/reel/${reelMatch.groupValues[1]}/"
        }
        val videoMatch = Regex("(https?://[^/]*facebook\\.com/(?:[^/?#]+/)?videos/(?:[^/?#]+/)?\\d{8,})(?:[/?#](.*))?$", RegexOption.IGNORE_CASE).find(url)
        if (videoMatch != null && (lower.contains("rdid=") || lower.contains("share_url=") || lower.contains("mibextid="))) {
            return "${videoMatch.groupValues[1].trimEnd('/')}/"
        }
        return url
    }

    /**
     * Parses X / Twitter status & article URLs:
     * `https://x.com/SpaceX/status/1845442658397049011`, `https://twitter.com/i/web/status/123456`,
     * `https://mobile.x.com/user/status/123456`, `https://fxtwitter.com/user/status/123456`.
     */
    fun parseXStatusUrl(url: String): XStatusTarget {
        val lower = url.lowercase(Locale.ROOT)
        if (!lower.contains("x.com") && !lower.contains("twitter.com") &&
            !lower.contains("fxtwitter.com") && !lower.contains("vxtwitter.com") && !lower.contains("fixupx.com")
        ) {
            return XStatusTarget(url = url, isStatus = false)
        }
        val m = Regex(
            "(?:x|twitter|fxtwitter|vxtwitter|fixupx)\\.com/(?:i/web|([^/?#]+))/status(?:es)?/(\\d+)",
            RegexOption.IGNORE_CASE
        ).find(url)
        if (m != null) {
            val user = m.groupValues.getOrNull(1)?.takeIf { it.isNotBlank() } ?: "i"
            val id = m.groupValues[2]
            return XStatusTarget(
                url = "https://x.com/$user/status/$id",
                username = user,
                statusId = id,
                isStatus = true
            )
        }
        return XStatusTarget(url = url, isStatus = false)
    }

    fun shouldResolveRedirects(url: String): Boolean {
        val lower = url.lowercase(Locale.ROOT)
        return lower.contains("v.douyin.com") ||
            lower.contains("vt.tiktok.com") ||
            lower.contains("vm.tiktok.com") ||
            lower.contains("tiktok.com/t/") ||
            lower.contains("fb.watch") ||
            lower.contains("fb.com/") ||
            lower.contains("facebook.com/share/") ||
            lower.contains("l.facebook.com/") ||
            lower.contains("instagram.com/share/") ||
            lower.contains("instagr.am/") ||
            lower.contains("lnkd.in/") ||
            lower.contains("t.co/")
    }

    fun detectPlatform(url: String): String {
        val u = url.lowercase(Locale.ROOT)
        return when {
            u.contains("youtube.com") || u.contains("youtu.be") -> "youtube"
            u.contains("douyin.com") || u.contains("iesdouyin.com") -> "douyin"
            u.contains("tiktok.com") -> "tiktok"
            u.contains("facebook.com") || u.contains("fb.watch") || u.contains("fb.com") -> "facebook"
            u.contains("instagram.com") || u.contains("instagr.am") -> "instagram"
            u.contains("threads.net") || u.contains("threads.com") -> "threads"
            u.contains("linkedin.com") || u.contains("lnkd.in") -> "linkedin"
            u.contains("x.com") || u.contains("twitter.com") || u.contains("fxtwitter.com") ||
                u.contains("vxtwitter.com") || u.contains("fixupx.com") || u.contains("t.co/") -> "twitter"
            u.contains(".m3u8") || u.contains("/hls/") -> "hls"
            else -> "other"
        }
    }

    fun isSocialPlatform(platform: String): Boolean {
        return platform in setOf("tiktok", "douyin", "facebook", "instagram", "threads", "twitter", "linkedin")
    }

    /**
     * Strict Social Original-Only normalization:
     * Non-YouTube social platforms (TikTok, IG, FB, Douyin, Threads, X) ALWAYS keep Best Quality +
     * 100% original video & original audio, with zero subtitles and zero dual-audio remux!
     */
    fun normalizeOptionsForPlatform(platform: String, options: DownloadOptions): DownloadOptions {
        val normMode = options.mode.lowercase(Locale.ROOT)
        if (platform != "youtube" && normMode == "mp4") {
            return options.copy(
                audioTrack = "auto",
                subtitleMode = "off"
            )
        }
        return options
    }

    /**
     * v6.2 Anti-Bug Rule:
     * Disable aria2c on TikTok/Douyin/IG/FB/Threads/X/HLS where signed CDN URLs reject multi-range requests
     * and can cause muted or corrupted files. Enable 16-connection aria2c on YouTube & direct CDNs.
     */
    fun shouldUseAria2(platform: String, userEnabled: Boolean): Boolean {
        if (!userEnabled) return false
        return platform !in setOf("tiktok", "douyin", "instagram", "facebook", "threads", "twitter", "linkedin", "hls")
    }

    fun maxHeightForQuality(quality: String): Int? {
        return when (quality.lowercase(Locale.ROOT)) {
            "2160", "4k" -> 2160
            "1440", "2k" -> 1440
            "1080", "fhd" -> 1080
            "720", "hd" -> 720
            "480", "sd" -> 480
            else -> null // max / original
        }
    }

    /**
     * Builds the optimal v6.2 yt-dlp `-f` format string for every platform, quality, mode & audio track.
     */
    fun buildFormatSelector(platform: String, quality: String, mode: String, audioTrack: String): String {
        val normMode = mode.lowercase(Locale.ROOT)
        if (normMode in setOf("mp3", "m4a", "flac")) {
            // CRITICAL: On TikTok/Douyin, `bestaudio` picks `format_id=audio` (music.playUrl = background song ONLY, 0% creator voiceover!).
            // Always extract audio from the non-watermarked MUXED video+audio stream on TikTok/Douyin!
            if (platform == "tiktok" || platform == "douyin") {
                return "b[vcodec!=none][acodec!=none][vcodec!*=bytevc2][format_note!*=?watermark][format_note!*=?UNPLAYABLE]/" +
                    "b[vcodec!=none][acodec!=none][format_note!*=?watermark]/" +
                    "b[vcodec!=none][acodec!=none]/b/best"
            }
            // YouTube multi-dubbing audio selection (MrBeast / Mark Rober): Original / Vietnamese / English
            // For M4A mode, prefer native `[ext=m4a]` first for 0-second lossless copy (zero CPU re-encode!).
            if (platform == "youtube") {
                val noDrc = "[format_note!*=?DRC][format_note!*=?descriptive]"
                val m4aPref = if (normMode == "m4a") "[ext=m4a]" else ""
                return when (audioTrack.lowercase(Locale.ROOT)) {
                    "vi" ->
                        (if (m4aPref.isNotEmpty()) "ba[protocol^=http]${m4aPref}[abr>=96]${noDrc}[language^=vi]/" else "") +
                            "ba[protocol^=http][abr>=96]${noDrc}[language^=vi]/" +
                            "ba${noDrc}[language^=vi]/" +
                            "ba[language^=vi]/" +
                            "ba[protocol^=http]${m4aPref}[abr>=96]${noDrc}/ba${noDrc}/bestaudio/best"
                    "en" ->
                        (if (m4aPref.isNotEmpty()) "ba[protocol^=http]${m4aPref}[abr>=96]${noDrc}[language^=en][format_note*=original]/ba[protocol^=http]${m4aPref}[abr>=96]${noDrc}[language^=en]/" else "") +
                            "ba[protocol^=http][abr>=96]${noDrc}[language^=en][format_note*=original]/" +
                            "ba[protocol^=http][abr>=96]${noDrc}[language^=en]/" +
                            "ba${noDrc}[language^=en]/" +
                            "ba[language^=en]/" +
                            "ba[protocol^=http]${m4aPref}[abr>=96]${noDrc}/ba${noDrc}/bestaudio/best"
                    else -> // "auto", "original", or fallback from "dual_vi_en" -> true Original Voice first!
                        (if (m4aPref.isNotEmpty()) "ba[protocol^=http]${m4aPref}[abr>=96]${noDrc}[format_note*=original]/" else "") +
                            "ba[protocol^=http][abr>=96]${noDrc}[format_note*=original]/" +
                            "ba${noDrc}[format_note*=original]/" +
                            "ba[protocol^=http]${m4aPref}[abr>=96]${noDrc}/ba${noDrc}/bestaudio/best"
                }
            }
            return "bestaudio/best"
        }
        if (normMode == "srt") {
            return "best"
        }

        val maxH = maxHeightForQuality(quality)
        val hf = if (maxH != null) "[height<=$maxH]" else ""

        // 1. TikTok & Douyin — CRITICAL v6.2 VOICEOVER FIX:
        // TikTok exposes a separate `format_id=audio` (music.playUrl = background song ONLY, 0% creator voice!)
        // AND broken video-only `/media-video-hvc1/` streams. Using `bv*+ba` replaced creator voice with music-only!
        // Strictly pick best-quality original MUXED video+audio (`b[vcodec!=none][acodec!=none]`) with NO watermark!
        if (platform == "tiktok" || platform == "douyin") {
            return "b${hf}[vcodec!=none][acodec!=none][vcodec!*=bytevc2][format_note!*=?watermark][format_note!*=?UNPLAYABLE]/" +
                "b${hf}[vcodec!=none][acodec!=none][format_note!*=?watermark]/" +
                "b${hf}[vcodec!=none][acodec!=none]/" +
                "b[vcodec!=none][acodec!=none][format_note!*=?watermark]/" +
                "b[vcodec!=none][acodec!=none]/b/best"
        }

        // 2. Facebook — use `bv[acodec=none]` (never `bv*`) so an already-muxed FB HD video NEVER loses its original audio!
        // Use `!=?none` on progressive streams so unknown (`None`) vcodec/acodec on `format_id=hd` still matches!
        if (platform == "facebook") {
            return if (maxH != null) {
                "bv${hf}[acodec=none][ext=mp4]+ba[vcodec=none][ext=m4a]/" +
                    "bv${hf}[acodec=none]+ba[vcodec=none]/" +
                    "b${hf}[format_id=hd][acodec!=?none]/" +
                    "b${hf}[vcodec!=?none][acodec!=?none]/b/best"
            } else {
                "bv[acodec=none][width>=1280]+ba[vcodec=none]/" +
                    "bv[acodec=none][height>=1280]+ba[vcodec=none]/" +
                    "bv[acodec=none][width>=720][height>=720]+ba[vcodec=none]/" +
                    "b[format_id=hd][acodec!=?none]/" +
                    "b[vcodec!=?none][acodec!=?none]/" +
                    "bv[acodec=none]+ba[vcodec=none]/b/best"
            }
        }

        // 3. YouTube — Studio Dual-Audio (Tiếng Việt + English Original, MrBeast / Mark Rober)
        // Prefer VP9/H.264 (`vcodec!^=av01`) for universal hardware decoding across ALL Android 7-15 devices (with AV1 fallback);
        // excludes `format_id=18` (360p po_token 403 trap!), excludes DRC & descriptive narrator tracks;
        // prefers >=96kbps direct HTTPS m4a (128k 0s copy!)
        if (platform == "youtube") {
            val noDrc = "[format_note!*=?DRC][format_note!*=?descriptive]"
            val v = "bv*${hf}[vcodec!^=av01][format_id!=18]"
            val vAny = "bv*${hf}[format_id!=18]"
            val b = "b${hf}[format_id!=18]/b${hf}/b/best"
            return when (audioTrack.lowercase(Locale.ROOT)) {
                "dual_vi_en" ->
                    "${v}+ba[protocol^=http][ext=m4a][abr>=96]${noDrc}[language^=vi]+ba[protocol^=http][ext=m4a][abr>=96]${noDrc}[language^=en][format_note*=original]/" +
                        "${v}+ba[protocol^=http][ext=m4a][abr>=96]${noDrc}[language^=vi]+ba[protocol^=http][ext=m4a][abr>=96]${noDrc}[language^=en]/" +
                        "${v}+ba[protocol^=http][abr>=96]${noDrc}[language^=vi]+ba[protocol^=http][abr>=96]${noDrc}[language^=en]/" +
                        "${v}+ba[ext=m4a]${noDrc}[language^=vi]+ba[ext=m4a]${noDrc}[language^=en]/" +
                        "${v}+ba${noDrc}[language^=vi]+ba${noDrc}[language^=en]/" +
                        "${vAny}+ba[protocol^=http][ext=m4a][abr>=96]${noDrc}[language^=vi]+ba[protocol^=http][ext=m4a][abr>=96]${noDrc}[language^=en]/" +
                        "${v}+ba[protocol^=http][ext=m4a][abr>=96]${noDrc}[language^=vi]/" +
                        "${v}+ba${noDrc}[language^=vi]/" +
                        "${v}+ba[protocol^=http][ext=m4a][abr>=96]${noDrc}[language^=en][format_note*=original]/" +
                        "${v}+ba${noDrc}[language^=en]/" +
                        "${v}+ba[protocol^=http][ext=m4a][abr>=96]${noDrc}/" +
                        "${v}+ba/${vAny}+ba/${b}"
                "vi" ->
                    "${v}+ba[protocol^=http][ext=m4a][abr>=96]${noDrc}[language^=vi]/" +
                        "${v}+ba${noDrc}[language^=vi]/" +
                        "${v}+ba[language^=vi]/" +
                        "${v}+ba[protocol^=http][ext=m4a]${noDrc}/${v}+ba/${vAny}+ba/${b}"
                "en" ->
                    "${v}+ba[protocol^=http][ext=m4a][abr>=96]${noDrc}[language^=en][format_note*=original]/" +
                        "${v}+ba[protocol^=http][ext=m4a][abr>=96]${noDrc}[language^=en]/" +
                        "${v}+ba${noDrc}[language^=en]/" +
                        "${v}+ba[protocol^=http][ext=m4a]${noDrc}/${v}+ba/${vAny}+ba/${b}"
                else ->
                    "${v}+ba[protocol^=http][ext=m4a][abr>=96]${noDrc}[format_note*=original]/" +
                        "${v}+ba[protocol^=http][ext=m4a][abr>=96]${noDrc}/" +
                        "${v}+ba/${vAny}+ba/${b}"
            }
        }

        // 4. Instagram / Threads / X / HLS / other:
        // Merge `+ba` ONLY when the video stream truly has NO audio (`acodec=none`), preserving muxed original audio!
        return "bv${hf}[acodec=none]+ba[vcodec=none]/b${hf}[vcodec!=?none][acodec!=?none]/bv${hf}+ba/b${hf}/b/best"
    }

    /**
     * Builds the optimal yt-dlp `-S` format sort order:
     * - TikTok/Douyin: Highest resolution + bitrate first (1080p beats 720p `play`!)
     * - YouTube Max/4K/2K: Highest resolution + 60fps + direct HTTPS + 8-bit SDR + m4a AAC (0s copy remux into MP4!)
     * - Instagram / Facebook / Social: Highest resolution FIRST (1080p beats 720p/640p!), then H.264/HEVC + AAC.
     */
    fun buildFormatSort(platform: String, quality: String, mode: String): String? {
        if (mode.lowercase(Locale.ROOT) != "mp4") return null
        val maxH = maxHeightForQuality(quality)
        val resKey = if (maxH != null) "res:$maxH" else "res:2160"

        if (platform == "tiktok" || platform == "douyin") {
            return "$resKey,fps,br,vcodec:h264,hdr:sdr,aext:m4a,size"
        }
        if (platform == "youtube") {
            return when {
                maxH == null || maxH >= 1440 -> "$resKey,fps,proto,hdr:sdr,vcodec:h264,aext:m4a,acodec:aac,br,size"
                else -> "$resKey,fps,proto,hdr:sdr,vcodec:h264,aext:m4a,acodec:aac,ext:mp4:m4a"
            }
        }
        return when {
            maxH == null || maxH >= 1440 -> "$resKey,fps,vcodec:h264,hdr:sdr,aext:m4a,proto,br,size"
            else -> "$resKey,fps,vcodec:h264,acodec:aac,ext:mp4:m4a"
        }
    }

    fun isDualAudioRequested(platform: String, mode: String, audioTrack: String): Boolean {
        return platform == "youtube" &&
            mode.lowercase(Locale.ROOT) == "mp4" &&
            audioTrack.lowercase(Locale.ROOT) == "dual_vi_en"
    }

    /**
     * v6.2 Unmerged Fragment Guard:
     * Never return `.part`, `.ytdl`, thumbnail images, or unmerged `.f<id>.mp4` DASH video-only streams.
     */
    fun collectFinishedMedia(jobDir: File, mode: String): List<File> {
        val normMode = mode.lowercase(Locale.ROOT)
        val allowedExts = when (normMode) {
            "mp3" -> setOf("mp3")
            "m4a" -> setOf("m4a", "aac")
            "flac" -> setOf("flac")
            "srt" -> setOf("srt", "vtt", "ass")
            else -> setOf("mp4", "mkv", "webm", "mov")
        }

        val files = jobDir.listFiles()?.filter { f ->
            f.isFile &&
                f.length() > 0L &&
                !f.name.endsWith(".part", ignoreCase = true) &&
                !f.name.endsWith(".ytdl", ignoreCase = true) &&
                !f.name.endsWith(".temp", ignoreCase = true) &&
                !UNMERGED_FRAGMENT_REGEX.containsMatchIn(f.name) &&
                f.extension.lowercase(Locale.ROOT) in allowedExts
        }.orEmpty()

        return files.sortedByDescending { it.length() }
    }

    fun collectSidecarSubtitles(jobDir: File): List<File> {
        return jobDir.listFiles()?.filter { f ->
            f.isFile &&
                f.length() > 0L &&
                f.extension.lowercase(Locale.ROOT) in setOf("srt", "vtt")
        }.orEmpty().sortedBy { it.name }
    }

    /**
     * Fallback collector for TikTok Photo Mode / Slideshow posts (where the post has NO video stream,
     * only an original MP3/M4A soundtrack + cover/photos).
     */
    fun collectAudioFallback(jobDir: File): List<File> {
        return jobDir.listFiles()?.filter { f ->
            f.isFile &&
                f.length() > 0L &&
                !f.name.endsWith(".part", ignoreCase = true) &&
                !f.name.endsWith(".ytdl", ignoreCase = true) &&
                !UNMERGED_FRAGMENT_REGEX.containsMatchIn(f.name) &&
                f.extension.lowercase(Locale.ROOT) in setOf("mp3", "m4a", "aac", "opus", "ogg")
        }.orEmpty().sortedByDescending { it.length() }
    }

    fun collectImageFiles(jobDir: File): List<File> {
        return jobDir.listFiles()?.filter { f ->
            f.isFile &&
                f.length() > 0L &&
                f.extension.lowercase(Locale.ROOT) in setOf("jpg", "jpeg", "png", "webp")
        }.orEmpty().sortedByDescending { it.length() }
    }

    /**
     * Deduplicates consecutive identical YouTube timedtext SRT cues (e.g., MrBeast 550 raw -> 275 clean cues)
     * and strips BOM/HTML tags/zero-width chars.
     */
    fun deduplicateSrt(rawText: String): String {
        val normalized = rawText
            .removePrefix("\uFEFF")
            .replace("\u200B", "")
            .replace("\r\n", "\n")
            .replace("\r", "\n")
            .trim()
        if (normalized.isEmpty() || !normalized.contains("-->")) return normalized

        val blocks = normalized.split(Regex("\\n{2,}"))
        val cues = mutableListOf<Triple<String, String, String>>()
        val tsRegex = Regex("(\\d{1,2}:)?(\\d{2}:\\d{2})[.,](\\d{3})\\s*-->\\s*(\\d{1,2}:)?(\\d{2}:\\d{2})[.,](\\d{3})")

        for (blk in blocks) {
            val lines = blk.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val tsIdx = lines.indexOfFirst { it.contains("-->") && tsRegex.containsMatchIn(it) }
            if (tsIdx < 0) continue
            val m = tsRegex.find(lines[tsIdx]) ?: continue
            val h1 = (m.groupValues[1].ifEmpty { "00:" }).padStart(3, '0')
            val h2 = (m.groupValues[4].ifEmpty { "00:" }).padStart(3, '0')
            val tStart = "$h1${m.groupValues[2]},${m.groupValues[3]}"
            val tEnd = "$h2${m.groupValues[5]},${m.groupValues[6]}"
            if (tStart == tEnd) continue

            val bodyLines = mutableListOf<String>()
            for (rawLn in lines.drop(tsIdx + 1)) {
                val cleaned = rawLn
                    .replace(Regex("<[^>]+>"), " ")
                    .replace("&amp;", "&")
                    .replace("&lt;", "<")
                    .replace("&gt;", ">")
                    .replace("&nbsp;", " ")
                    .replace(Regex("\\s+"), " ")
                    .replace(Regex("\\s+([,.:;?!])"), "$1")
                    .trim()
                if (cleaned.isNotEmpty() && (bodyLines.isEmpty() || bodyLines.last() != cleaned)) {
                    bodyLines.add(cleaned)
                }
            }
            val body = bodyLines.joinToString("\n").trim()
            if (body.isEmpty()) continue

            if (cues.isNotEmpty() && cues.last().third == body) {
                val prev = cues.last()
                cues[cues.lastIndex] = Triple(prev.first, tEnd, body)
            } else {
                cues.add(Triple(tStart, tEnd, body))
            }
        }

        if (cues.isEmpty()) return normalized
        return cues.mapIndexed { idx, (ts, te, body) ->
            "${idx + 1}\n$ts --> $te\n$body"
        }.joinToString("\n\n") + "\n"
    }

    fun sanitizeFileName(rawTitle: String, ext: String): String {
        val cleaned = rawTitle
            .replace(Regex("[\\\\/:*?\"<>|\\r\\n]+"), "_")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(85)
            .ifBlank { "PhongVu_Video_${System.currentTimeMillis()}" }
        return "$cleaned.$ext"
    }

    /**
     * Parses BOTH standard yt-dlp progress lines AND aria2c 16-connection progress lines
     * (`[#abc123 45MiB/120MiB(37%) CN:16 DL:24MiB ETA:3s]`).
     */
    fun parseProgressLine(line: String?): ProgressStats {
        if (line.isNullOrBlank()) return ProgressStats(stage = "Đang tải...")
        val lower = line.lowercase(Locale.ROOT)

        // Aria2c line detection
        if (line.contains("DL:") || (line.startsWith("[#") && line.contains("%)"))) {
            val pct = ARIA2_PCT.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()?.coerceIn(0, 100)
            val spdRaw = ARIA2_SPEED.find(line)?.groupValues?.getOrNull(1) ?: ""
            val speed = if (spdRaw.isNotEmpty()) "$spdRaw/s" else ""
            val size = ARIA2_SIZE.find(line)?.groupValues?.getOrNull(1) ?: ""
            val etaRaw = ARIA2_ETA.find(line)?.groupValues?.getOrNull(1) ?: ""
            val eta = if (etaRaw.isNotEmpty()) "ETA: $etaRaw" else ""
            return ProgressStats(
                pct = pct,
                speed = speed,
                size = size,
                eta = eta,
                stage = "Aria2c 16 luồng tốc độ tối đa..."
            )
        }

        val stage = when {
            lower.contains("[merger]") || lower.contains("merging formats") -> "Đang ghép Video + Audio 0s (FFmpeg)..."
            lower.contains("[extractaudio]") -> "Đang trích xuất âm thanh chất lượng cao..."
            lower.contains("[embedsubtitle]") -> "Đang nhúng phụ đề EN + VI vào video..."
            lower.contains("[embedthumbnail]") -> "Đang nhúng ảnh bìa & metadata..."
            lower.contains("[ffmpeg]") || lower.contains("[videoremuxer]") -> "Đang đóng gói chuẩn MP4 (0s copy)..."
            lower.contains("writing video subtitles") || lower.contains("downloading subtitles") -> "Đang tải phụ đề EN + VI..."
            lower.contains("[download]") -> "Đang tải luồng tốc độ cao..."
            else -> line.take(72)
        }
        val pct = YTDLP_LINE_PCT.find(line)?.groupValues?.getOrNull(1)?.toFloatOrNull()?.toInt()?.coerceIn(0, 100)
        val speed = YTDLP_LINE_SPEED.find(line)?.groupValues?.getOrNull(1) ?: ""
        val size = YTDLP_LINE_SIZE.find(line)?.groupValues?.getOrNull(1) ?: ""
        return ProgressStats(pct = pct, speed = speed, size = size, stage = stage)
    }

    fun formatEta(etaSeconds: Long): String {
        if (etaSeconds <= 0L || etaSeconds > 86400L) return "ETA: --:--"
        val mins = etaSeconds / 60
        val secs = etaSeconds % 60
        return String.format(Locale.US, "ETA: %02d:%02d", mins, secs)
    }

    /**
     * Computes `Matrix.setScale(sx, sy, viewW/2, viewH/2)` factors so a `TextureView`
     * renders full-bleed center-crop without distortion on any aspect ratio.
     */
    fun computeCenterCropScale(viewW: Int, viewH: Int, videoW: Int, videoH: Int): Pair<Float, Float> {
        if (viewW <= 0 || viewH <= 0 || videoW <= 0 || videoH <= 0) return Pair(1f, 1f)
        val videoRatio = videoW.toFloat() / videoH.toFloat()
        val viewRatio = viewW.toFloat() / viewH.toFloat()
        return if (videoRatio > viewRatio) {
            Pair(videoRatio / viewRatio, 1f)
        } else {
            Pair(1f, viewRatio / videoRatio)
        }
    }
}

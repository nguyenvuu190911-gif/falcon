package com.phongvu.videodownloader

import android.content.Context
import android.net.Uri
import android.util.Log
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.UUID

/**
 * Full-Featured Native Android Video Downloader Engine (v6.2).
 * Runs real yt-dlp + FFmpeg + Aria2c + QuickJS directly on the Android device using the phone's own IP,
 * with automatic YouTube subtitle-429 fallback, TikTok voiceover protection, and optional Cloud Render v6.1 fallback.
 */
class DownloadEngine(private val context: Context) {

    interface DownloadCallback {
        fun onStart(title: String, platform: String)
        fun onProgress(percentage: Int, speedText: String, etaText: String, sizeText: String, logText: String)
        fun onComplete(item: DownloadHistoryStore.HistoryItem, extraSubCount: Int)
        fun onError(errorMsg: String)
    }

    @Volatile
    private var isCancelled = false

    @Volatile
    private var activeProcessId: String? = null

    fun cancel() {
        isCancelled = true
        val pid = activeProcessId
        if (!pid.isNullOrBlank()) {
            try {
                YoutubeDL.getInstance().destroyProcessById(pid)
            } catch (e: Exception) {
                Log.w(TAG, "Cancel process warning: ${e.message}")
            }
        }
    }

    suspend fun getEngineInfo(): JSONObject = withContext(Dispatchers.IO) {
        val ready = PhongVuApp.engineReady.await()
        val ytdlpVer = try {
            if (ready.isSuccess) YoutubeDL.getInstance().version(context) ?: "bundled" else "error"
        } catch (_: Exception) {
            "unknown"
        }
        JSONObject().apply {
            put("ready", ready.isSuccess)
            put("ytdlpVersion", ytdlpVer)
            put("ffmpegReady", PhongVuApp.ffmpegReady)
            put("aria2Ready", PhongVuApp.aria2Ready)
            put("hasCookies", CookiesManager.hasCookies(context))
            put("cookieCount", CookiesManager.getCookieLineCount(context))
            put("hasIgSession", CookiesManager.hasSessionFor(context, "instagram"))
            put("hasFbSession", CookiesManager.hasSessionFor(context, "facebook"))
            put("hasLiSession", CookiesManager.hasSessionFor(context, "linkedin"))
            put("hasXSession", CookiesManager.hasSessionFor(context, "twitter"))
            put("cloudUrl", CLOUD_FALLBACK_URL)
        }
    }

    suspend fun updateYtDlp(nightly: Boolean = false): JSONObject = withContext(Dispatchers.IO) {
        PhongVuApp.engineReady.await()
        val channel = if (nightly) YoutubeDL.UpdateChannel._NIGHTLY else YoutubeDL.UpdateChannel._STABLE
        val status = YoutubeDL.getInstance().updateYoutubeDL(context, channel)
        val ver = YoutubeDL.getInstance().version(context) ?: "latest"
        JSONObject().apply {
            put("status", status?.name ?: "DONE")
            put("version", ver)
        }
    }

    /**
     * Quick metadata inspection (thumbnail, title, duration, max resolution, available VI/EN audio tracks).
     */
    suspend fun analyzeUrl(rawInput: String): JSONObject = withContext(Dispatchers.IO) {
        val ready = PhongVuApp.engineReady.await()
        if (ready.isFailure) {
            throw IllegalStateException("Động cơ yt-dlp chưa khởi tạo xong: ${ready.exceptionOrNull()?.localizedMessage}")
        }

        val resolvedRaw = resolveShortLinksIfNeeded(DownloadConfigBuilder.extractCleanUrl(rawInput))
        val cleanUrl = DownloadConfigBuilder.normalizeTikTokUrl(resolvedRaw)
        if (cleanUrl.isBlank()) throw IllegalArgumentException("Liên kết video không hợp lệ.")
        val platform = DownloadConfigBuilder.detectPlatform(cleanUrl)

        if (platform == "linkedin" || platform == "twitter") {
            val resolved = if (platform == "linkedin") {
                SocialMediaResolver.resolveLinkedIn(context, resolvedRaw)
            } else {
                SocialMediaResolver.resolveXTwitter(context, resolvedRaw)
            }
            if (resolved != null && resolved.hasMedia()) {
                val mediaKind = when {
                    !resolved.videoUrl.isNullOrBlank() || !resolved.hlsUrl.isNullOrBlank() -> "Video HD"
                    resolved.imageUrls.isNotEmpty() && !resolved.articleText.isNullOrBlank() -> "Tin tức + ${resolved.imageUrls.size} Ảnh"
                    resolved.imageUrls.isNotEmpty() -> "${resolved.imageUrls.size} Ảnh gốc HD"
                    else -> "Bài viết / Tin tức"
                }
                return@withContext JSONObject().apply {
                    put("url", cleanUrl)
                    put("platform", platform)
                    put("title", resolved.title.ifBlank { platform.uppercase() })
                    put("uploader", mediaKind)
                    put("duration", 0)
                    put("thumbnail", resolved.imageUrls.firstOrNull().orEmpty())
                    put("maxHeight", if (!resolved.videoUrl.isNullOrBlank() || !resolved.hlsUrl.isNullOrBlank()) 1080 else 0)
                    put("hasViAudio", false)
                    put("hasEnAudio", false)
                }
            }
        }

        val request = YoutubeDLRequest(cleanUrl).apply {
            addOption("--no-playlist")
            addOption("--no-warnings")
            if (platform == "youtube") {
                addOption("--extractor-args", YT_PLAYER_CLIENTS)
            }
            if (CookiesManager.hasCookies(context)) {
                addOption("--cookies", CookiesManager.getCookiesFile(context).absolutePath)
            }
        }

        val info = try {
            YoutubeDL.getInstance().getInfo(request)
        } catch (ex: Exception) {
            if (platform == "facebook") {
                val fbResolved = SocialMediaResolver.resolveFacebookFallback(context, cleanUrl)
                if (fbResolved != null && fbResolved.hasMedia()) {
                    val hasVideo = !fbResolved.videoUrl.isNullOrBlank() ||
                        !fbResolved.dashVideoUrl.isNullOrBlank() ||
                        !fbResolved.hlsUrl.isNullOrBlank()
                    val maxH = when {
                        !fbResolved.dashVideoUrl.isNullOrBlank() -> 1080
                        hasVideo -> 720
                        else -> 0
                    }
                    return@withContext JSONObject().apply {
                        put("url", cleanUrl)
                        put("platform", "facebook")
                        put("title", fbResolved.title.ifBlank { "Facebook HD" })
                        put("uploader", if (hasVideo) "Facebook HD" else "${fbResolved.imageUrls.size} Ảnh HD")
                        put("duration", 0)
                        put("thumbnail", fbResolved.imageUrls.firstOrNull().orEmpty())
                        put("maxHeight", maxH)
                        put("hasViAudio", false)
                        put("hasEnAudio", false)
                    }
                }
            }
            throw ex
        }
        var maxHeight = 0
        var hasViAudio = false
        var hasEnAudio = false
        info.formats?.forEach { fmt ->
            val h = fmt.height
            if (h > maxHeight) maxHeight = h
            val lang = (fmt.formatNote ?: "").lowercase() + " " + (fmt.format ?: "").lowercase()
            if (lang.contains("vietnamese") || lang.contains("vi-") || lang.contains("[vi]")) hasViAudio = true
            if (lang.contains("english") || lang.contains("en-") || lang.contains("[en]")) hasEnAudio = true
        }

        JSONObject().apply {
            put("url", cleanUrl)
            put("platform", platform)
            put("title", info.title ?: "Video")
            put("uploader", info.uploader ?: info.uploaderId ?: "")
            put("duration", info.duration)
            put("thumbnail", info.thumbnail ?: "")
            put("maxHeight", maxHeight)
            put("hasViAudio", hasViAudio)
            put("hasEnAudio", hasEnAudio)
        }
    }

    suspend fun startDownload(
        rawOptions: DownloadConfigBuilder.DownloadOptions,
        callback: DownloadCallback
    ) = withContext(Dispatchers.IO) {
        isCancelled = false
        val cleaned = DownloadConfigBuilder.extractCleanUrl(rawOptions.url)
        if (cleaned.isBlank()) {
            callback.onError("Vui lòng dán liên kết video hợp lệ.")
            return@withContext
        }

        val resolvedRaw = resolveShortLinksIfNeeded(cleaned)
        val isTikTokPhotoPost = DownloadConfigBuilder.isTikTokPhotoUrl(resolvedRaw)
        val igTarget = DownloadConfigBuilder.parseInstagramUrl(resolvedRaw)
        val resolvedUrl = when {
            isTikTokPhotoPost -> DownloadConfigBuilder.normalizeTikTokUrl(resolvedRaw)
            igTarget.normalizedUrl != resolvedRaw -> igTarget.normalizedUrl
            else -> resolvedRaw
        }
        val platform = DownloadConfigBuilder.detectPlatform(resolvedUrl)
        // Enforce strict Social Original-Only mode for TikTok/IG/FB/Douyin/Threads/X
        val options = DownloadConfigBuilder.normalizeOptionsForPlatform(platform, rawOptions)

        if (options.engineMode.equals("cloud", ignoreCase = true)) {
            runCloudFallbackDownload(resolvedUrl, platform, options, callback)
            return@withContext
        }

        val ready = PhongVuApp.engineReady.await()
        if (ready.isFailure) {
            callback.onError("Lỗi khởi tạo động cơ nội bộ: ${ready.exceptionOrNull()?.localizedMessage}")
            return@withContext
        }

        val jobId = "pv_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}"
        val jobDir = File(context.cacheDir, "jobs/$jobId").apply { mkdirs() }
        activeProcessId = jobId

        try {
            val initMsg = if (platform == "youtube") {
                "Đang phân tích luồng YOUTUBE 4K (EN+VI)..."
            } else {
                "Đang tải bản gốc ${platform.uppercase()} (Best Quality)..."
            }
            callback.onStart(initMsg, platform)
            callback.onProgress(2, "", "ETA: --:--", "", "Khởi chạy yt-dlp + FFmpeg trực tiếp trên máy...")

            // Fast-path A: Dedicated 429-Immune Subtitle Job (`Sub VI/EN`)
            if (options.mode.equals("srt", ignoreCase = true) && !isCancelled) {
                runDedicatedSubtitleJob(resolvedUrl, platform, jobDir, callback)
                return@withContext
            }

            // Fast-path B: TikTok Photo Mode / Slideshow (/photo/<id>) -> fetch ALL HD slides + original music via TikWM first!
            if (isTikTokPhotoPost && !isCancelled) {
                callback.onProgress(8, "Photo Mode", "ETA: --:--", "", "Đang lấy toàn bộ Ảnh HD & Nhạc gốc TikTok...")
                val ttResolved = SocialMediaResolver.resolveTikTokMedia(resolvedRaw, allowVideoFallback = false)
                if (ttResolved != null && ttResolved.hasMedia()) {
                    if (handleResolvedSocialMedia(ttResolved, options, jobDir, callback)) {
                        return@withContext
                    }
                }
            }

            // Fast-path B: Instagram Story Highlights (/s/<base64>?story_media_id=...) & Stories -> native IG Web/WebView API
            if (platform == "instagram" && igTarget.isStoryOrHighlight && !isCancelled) {
                callback.onProgress(8, "IG Story", "ETA: --:--", "", "Đang phân tích Instagram Story / Highlight...")
                val igResolved = SocialMediaResolver.resolveInstagram(context, resolvedRaw)
                if (igResolved != null) {
                    if (igResolved.requiresLogin) {
                        callback.onError(
                            igResolved.errorDetail
                                ?: "Instagram Story/Highlight yêu cầu đăng nhập Instagram. Bấm nút \"Đăng nhập Instagram\" bên dưới (1 chạm) rồi tải ngay!"
                        )
                        return@withContext
                    }
                    if (!igResolved.errorDetail.isNullOrBlank() && !igResolved.hasMedia()) {
                        callback.onError(igResolved.errorDetail)
                        return@withContext
                    }
                    if (igResolved.hasMedia()) {
                        if (handleResolvedSocialMedia(igResolved, options, jobDir, callback)) {
                            return@withContext
                        }
                    }
                }
            }

            // Fast-path C: Facebook Stories (/stories/<bucketId>/<base64Token>/) -> native FB Desktop + Chromium WebView Interceptor
            val fbStoryTarget = DownloadConfigBuilder.parseFacebookStoryUrl(resolvedRaw)
            if (platform == "facebook" && fbStoryTarget.isStory && !isCancelled) {
                callback.onProgress(10, "FB Story", "ETA: --:--", "", "Đang phân tích Facebook Story HD (Video / Ảnh + Nhạc)...")
                val fbResolved = SocialMediaResolver.resolveFacebookFallback(context, resolvedRaw)
                if (fbResolved != null) {
                    if (fbResolved.requiresLogin) {
                        callback.onError(
                            fbResolved.errorDetail
                                ?: "Facebook Story yêu cầu đăng nhập Facebook. Bấm nút \"Đăng nhập Facebook\" bên dưới (1 chạm) rồi tải ngay!"
                        )
                        return@withContext
                    }
                    if (!fbResolved.errorDetail.isNullOrBlank() && !fbResolved.hasMedia()) {
                        callback.onError(fbResolved.errorDetail)
                        return@withContext
                    }
                    if (fbResolved.hasMedia()) {
                        if (handleResolvedSocialMedia(fbResolved, options, jobDir, callback)) {
                            return@withContext
                        }
                    }
                }
            }

            // Fast-path D: LinkedIn Videos, Photos & Pulse News/Articles (yt-dlp does not support /posts/ or /pulse/)
            if (platform == "linkedin" && !isCancelled) {
                callback.onProgress(10, "LinkedIn", "ETA: --:--", "", "Đang phân tích Video / Ảnh / Bài viết LinkedIn...")
                val liResolved = SocialMediaResolver.resolveLinkedIn(context, resolvedRaw)
                if (liResolved != null) {
                    if (liResolved.requiresLogin) {
                        callback.onError(
                            liResolved.errorDetail
                                ?: "Bài đăng LinkedIn này yêu cầu đăng nhập. Bấm nút \"Đăng nhập LinkedIn\" bên dưới (1 chạm) rồi tải ngay!"
                        )
                        return@withContext
                    }
                    if (!liResolved.errorDetail.isNullOrBlank() && !liResolved.hasMedia()) {
                        callback.onError(liResolved.errorDetail)
                        return@withContext
                    }
                    if (liResolved.hasMedia() && handleResolvedSocialMedia(liResolved, options, jobDir, callback)) {
                        return@withContext
                    }
                }
            }

            // Fast-path E: X (Twitter) Videos 1080p, Multi-Photo Tweets, GIFs & X News/Articles (zero-login instant API)
            if (platform == "twitter" && !isCancelled) {
                callback.onProgress(10, "X / Twitter", "ETA: --:--", "", "Đang phân tích Video / Ảnh / Tin tức từ X...")
                val xResolved = SocialMediaResolver.resolveXTwitter(context, resolvedRaw)
                if (xResolved != null && xResolved.hasMedia()) {
                    if (handleResolvedSocialMedia(xResolved, options, jobDir, callback)) {
                        return@withContext
                    }
                }
            }

            var lastPct = 2
            var detectedTitle = ""

            fun executeRequest(req: YoutubeDLRequest) = YoutubeDL.getInstance().execute(req, jobId) { progress, etaSec, line ->
                if (isCancelled) return@execute
                val stats = DownloadConfigBuilder.parseProgressLine(line)

                if (!line.isNullOrBlank() && line.contains("Destination:", ignoreCase = true)) {
                    val destName = line.substringAfter("Destination:").trim().substringAfterLast('/')
                    val base = destName.substringBeforeLast('.').replace(Regex("\\.f[0-9A-Za-z_-]+$"), "")
                    if (base.isNotBlank()) detectedTitle = base
                }

                val parsedPct = stats.pct
                val pct = when {
                    parsedPct != null && parsedPct > 0 -> parsedPct.coerceIn(2, 96)
                    progress >= 0f -> progress.toInt().coerceIn(2, 96)
                    else -> lastPct
                }
                if (pct > lastPct) lastPct = pct

                val etaStr = stats.eta.ifBlank { DownloadConfigBuilder.formatEta(etaSec) }
                callback.onProgress(
                    percentage = pct,
                    speedText = stats.speed.ifBlank { if (pct >= 95) "FFmpeg" else "Đang tải" },
                    etaText = etaStr,
                    sizeText = stats.size,
                    logText = stats.stage
                )
            }

            // Download Video + Audio cleanly at maximum speed first (subtitles run in 429-immune post-step!)
            fun runWithRescue(req: YoutubeDLRequest): com.yausername.youtubedl_android.YoutubeDLResponse? {
                return try {
                    executeRequest(req)
                } catch (ex: Exception) {
                    val m = (ex.localizedMessage ?: ex.toString()).lowercase()
                    if (!isCancelled && options.mode.equals("mp4", ignoreCase = true) &&
                        (m.contains("conversion failed") || m.contains("postprocessing") || m.contains("ffmpeg"))
                    ) {
                        callback.onProgress(95, "FFmpeg Rescue", "ETA: 00:05", "", "Đang tự động đóng gói lại luồng 4K + Âm thanh đã tải...")
                        val rescuedMp4 = File(jobDir, "rescued_merged.mp4")
                        if (FfmpegMediaMuxer.rescueMergeFragments(context, jobDir, rescuedMp4)) {
                            jobDir.listFiles()?.forEach { f ->
                                if (f.absolutePath != rescuedMp4.absolutePath) f.deleteRecursively()
                            }
                            return null
                        }
                    }
                    throw ex
                }
            }

            var response: com.yausername.youtubedl_android.YoutubeDLResponse? = try {
                val req1 = buildYoutubeDlRequest(resolvedUrl, platform, options, jobDir, includeAutoSubs = false, writeThumbForPhoto = isTikTokPhotoPost)
                runWithRescue(req1)
            } catch (err1: Exception) {
                val msg1 = (err1.localizedMessage ?: err1.toString()).lowercase()
                val isAria2Error = msg1.contains("aria2c") || msg1.contains("exited with code")
                if (!isCancelled && isAria2Error) {
                    // Instant zero-failure fallback: bypass aria2c (code 22 = googlevideo HTTP 400/403 on pipelining/multi-range)
                    // and use yt-dlp's native 10MB-chunked high-speed downloader!
                    callback.onProgress(lastPct.coerceAtMost(20), "Native 10M", "ETA: --:--", "", "Đang chuyển luồng tải trực tiếp tốc độ cao (bỏ qua aria2c)...")
                    jobDir.listFiles()?.forEach { it.deleteRecursively() }
                    try {
                        val reqNoAria = buildYoutubeDlRequest(
                            resolvedUrl, platform, options, jobDir,
                            includeAutoSubs = false,
                            useFallbackClients = false,
                            writeThumbForPhoto = isTikTokPhotoPost,
                            forceDisableAria2 = true
                        )
                        runWithRescue(reqNoAria)
                    } catch (err2: Exception) {
                        if (!isCancelled && platform == "youtube") {
                            callback.onProgress(lastPct.coerceAtMost(25), "Retry 4K", "ETA: --:--", "", "Đang chuyển luồng dự phòng YouTube 4K (Full Client)...")
                            jobDir.listFiles()?.forEach { it.deleteRecursively() }
                            val reqFb = buildYoutubeDlRequest(
                                resolvedUrl, platform, options, jobDir,
                                includeAutoSubs = false,
                                useFallbackClients = true,
                                forceDisableAria2 = true
                            )
                            runWithRescue(reqFb)
                        } else {
                            throw err2
                        }
                    }
                } else if (!isCancelled && platform == "youtube" &&
                    (msg1.contains("403") || msg1.contains("forbidden") || msg1.contains("unable to download video data") ||
                        msg1.contains("requested format") || msg1.contains("player response") || msg1.contains("unable to extract") ||
                        msg1.contains("format") || msg1.contains("sign in") || msg1.contains("conversion failed") || msg1.contains("postprocessing"))
                ) {
                    // Fallback to full player_client (including `default` JS solver + web_safari) without aria2c
                    callback.onProgress(lastPct.coerceAtMost(25), "Retry 4K", "ETA: --:--", "", "Đang chuyển luồng dự phòng YouTube 4K (Full Client)...")
                    jobDir.listFiles()?.forEach { it.deleteRecursively() }
                    val reqFb = buildYoutubeDlRequest(
                        resolvedUrl, platform, options, jobDir,
                        includeAutoSubs = false,
                        useFallbackClients = true,
                        forceDisableAria2 = true
                    )
                    runWithRescue(reqFb)
                } else if (!isCancelled &&
                    platform != "facebook" &&
                    platform != "instagram" &&
                    (msg1.contains("unable to extract") || msg1.contains("js challenge") || msg1.contains("sign in") || msg1.contains("player response") || msg1.contains("blocked"))
                ) {
                    // Self-healing auto-update for non-YouTube platforms or deep JS challenges
                    callback.onProgress(lastPct, "Update", "ETA: --:--", "", "Đang tự động cập nhật lõi yt-dlp Nightly mới nhất & thử lại...")
                    try {
                        YoutubeDL.getInstance().updateYoutubeDL(context, YoutubeDL.UpdateChannel._NIGHTLY)
                        jobDir.listFiles()?.forEach { it.deleteRecursively() }
                        val reqRetry = buildYoutubeDlRequest(
                            resolvedUrl, platform, options, jobDir,
                            includeAutoSubs = false,
                            useFallbackClients = true,
                            forceDisableAria2 = true
                        )
                        runWithRescue(reqRetry)
                    } catch (_: Exception) {
                        throw err1
                    }
                } else {
                    throw err1
                }
            }

            if (isCancelled) {
                callback.onError("Đã hủy quá trình tải.")
                return@withContext
            }

            // Collect merged/finished output safely (never unmerged .f<id>.mp4 fragments!)
            val mediaFiles = DownloadConfigBuilder.collectFinishedMedia(jobDir, options.mode)
            val audioFallback = if (mediaFiles.isEmpty() && options.mode.equals("mp4", ignoreCase = true)) {
                DownloadConfigBuilder.collectAudioFallback(jobDir)
            } else {
                emptyList()
            }
            // Detect audio-only `.mp4` containers (e.g. TikTok `/photo/<id>` `format_id=audio`) via URL OR real ffprobe stream check!
            val primaryMp4IsAudioOnly = mediaFiles.firstOrNull()?.let { f ->
                options.mode.equals("mp4", ignoreCase = true) &&
                    DownloadConfigBuilder.isSocialPlatform(platform) &&
                    f.extension.equals("mp4", ignoreCase = true) &&
                    FfmpegMediaMuxer.hasVideoStream(context, f) == false
            } ?: false
            val isPhotoModeAudioOnly = (isTikTokPhotoPost && options.mode.equals("mp4", ignoreCase = true)) ||
                primaryMp4IsAudioOnly ||
                (mediaFiles.isEmpty() && audioFallback.isNotEmpty())

            if (mediaFiles.isEmpty() && !isPhotoModeAudioOnly) {
                // Before failing on TikTok/IG/FB, run native social fallback!
                if (platform == "tiktok") {
                    val ttResolved = SocialMediaResolver.resolveTikTokMedia(resolvedRaw, allowVideoFallback = true)
                    if (ttResolved != null && ttResolved.hasMedia() && handleResolvedSocialMedia(ttResolved, options, jobDir, callback)) {
                        return@withContext
                    }
                }
                if (platform == "instagram" || platform == "facebook") {
                    val fbResolved = if (platform == "instagram") {
                        SocialMediaResolver.resolveInstagram(context, resolvedRaw)
                    } else {
                        SocialMediaResolver.resolveFacebookFallback(context, resolvedUrl)
                    }
                    if (fbResolved != null) {
                        if (fbResolved.requiresLogin) {
                            callback.onError(
                                fbResolved.errorDetail
                                    ?: "Bài đăng ${platform.uppercase()} này yêu cầu đăng nhập. Bấm nút \"Đăng nhập\" bên dưới (1 chạm) rồi tải lại!"
                            )
                            return@withContext
                        }
                        if (!fbResolved.errorDetail.isNullOrBlank() && !fbResolved.hasMedia()) {
                            callback.onError(fbResolved.errorDetail)
                            return@withContext
                        }
                        if (fbResolved.hasMedia() && handleResolvedSocialMedia(fbResolved, options, jobDir, callback)) {
                            return@withContext
                        }
                    }
                }
                val errLines = response?.err.orEmpty().lines()
                val errTail = errLines
                    .lastOrNull { it.isNotBlank() && !it.trim().startsWith("WARNING:", ignoreCase = true) }
                    ?: errLines.lastOrNull { it.isNotBlank() }
                    ?: "Không tìm thấy file đầu ra sau khi tải."
                callback.onError(friendlyErrorMessage(errTail, platform))
                return@withContext
            }

            // Unified Photo + Audio Pipeline (TikTok / Douyin / IG / FB):
            // 1) Default: Merge HD Photo(s) + Original Audio into ONE MP4 video (audio + image together just like original!)
            // 2) Fallback (or if user disabled mux in Settings): Save 320k .mp3 to Music + Original HD Photo(s) to Pictures!
            if (isPhotoModeAudioOnly && DownloadConfigBuilder.isSocialPlatform(platform)) {
                val audioSrc = audioFallback.firstOrNull() ?: mediaFiles.firstOrNull()
                var imgs = DownloadConfigBuilder.collectImageFiles(jobDir)
                if (imgs.isEmpty()) {
                    callback.onProgress(90, "Photo Mode", "ETA: 00:02", "", "Đang tải Ảnh HD gốc của bài đăng...")
                    try {
                        val thumbReq = YoutubeDLRequest(resolvedUrl).apply {
                            addOption("--skip-download")
                            addOption("--write-thumbnail")
                            addOption("--no-playlist")
                            addOption("--no-warnings")
                            if (CookiesManager.hasCookies(context)) {
                                addOption("--cookies", CookiesManager.getCookiesFile(context).absolutePath)
                            }
                            addOption("-o", File(jobDir, "%(title).80s.%(ext)s").absolutePath)
                        }
                        YoutubeDL.getInstance().execute(thumbReq)
                        imgs = DownloadConfigBuilder.collectImageFiles(jobDir)
                    } catch (_: Exception) {
                    }
                }
                val titleHint = detectedTitle.ifBlank { audioSrc?.nameWithoutExtension ?: imgs.firstOrNull()?.nameWithoutExtension ?: "${platform}_Photo" }
                if (finalizePhotoAndAudio(
                        title = titleHint,
                        platform = platform,
                        options = options,
                        imageFiles = imgs,
                        audioFile = audioSrc,
                        audioStartMs = 0L,
                        audioDurationMs = 0L,
                        jobDir = jobDir,
                        callback = callback
                    )
                ) {
                    return@withContext
                }
            }

            val initialPrimaryFile = mediaFiles.firstOrNull() ?: audioFallback.firstOrNull()
            if (initialPrimaryFile == null) {
                callback.onError("Không tìm thấy file đầu ra để lưu.")
                return@withContext
            }
            var rawPrimaryFile: File = initialPrimaryFile

            val displayTitle = detectedTitle.ifBlank { initialPrimaryFile.nameWithoutExtension }
            var extraSubCount = 0

            // 429-Immune Post-Download YouTube Subtitle Pipeline (Embedded Soft-Subs OR Sidecar .SRT):
            if (platform == "youtube" && options.mode.lowercase() == "mp4" && options.subtitleMode != "off") {
                val subMode = options.subtitleMode.lowercase()
                val wantVi = subMode == "embed_vi_en" || subMode == "embed_vi" || subMode == "srt_sidecar"
                callback.onProgress(95, "Phụ đề", "ETA: 00:02", formatSize(rawPrimaryFile.length()), "Đang tải & đồng bộ phụ đề VI + EN...")
                val subDir = File(jobDir, "subs").apply { mkdirs() }
                val srts = extractNormalizedSubtitles(resolvedUrl, platform, wantVi = wantVi, subDir = subDir, titleHint = displayTitle)
                if (srts.isNotEmpty()) {
                    if (subMode == "srt_sidecar") {
                        for (sub in srts) {
                            val subName = DownloadConfigBuilder.sanitizeFileName(sub.nameWithoutExtension, "srt")
                            if (MediaStoreHelper.saveDocumentToDownloads(context, sub, subName, "text/plain") != null) {
                                extraSubCount++
                            }
                        }
                    } else if (subMode == "embed_vi_en" || subMode == "embed_vi") {
                        val tracks = if (subMode == "embed_vi") {
                            srts.filter { Regex("\\.(vi|vie)(?:-[A-Za-z0-9]+)?$", RegexOption.IGNORE_CASE).containsMatchIn(it.nameWithoutExtension) }
                                .ifEmpty { srts.take(1) }
                        } else {
                            srts.take(2)
                        }
                        if (tracks.isNotEmpty() && rawPrimaryFile.extension.equals("mp4", ignoreCase = true)) {
                            callback.onProgress(97, "FFmpeg", "ETA: 00:01", formatSize(rawPrimaryFile.length()), "Đang nhúng phụ đề mềm VI+EN vào Video 4K...")
                            val subbedOut = File(jobDir, "video_subbed.mp4")
                            if (FfmpegMediaMuxer.embedSubtitlesIntoMp4(context, rawPrimaryFile, tracks, subbedOut)) {
                                // Free multi-GB unsubbed temp file immediately before MediaStore gallery copy
                                if (rawPrimaryFile.absolutePath != subbedOut.absolutePath) {
                                    rawPrimaryFile.delete()
                                }
                                rawPrimaryFile = subbedOut
                            } else {
                                // Low-storage graceful fallback: save .SRT files directly so subtitles are never lost
                                for (sub in tracks) {
                                    val subName = DownloadConfigBuilder.sanitizeFileName(sub.nameWithoutExtension, "srt")
                                    if (MediaStoreHelper.saveDocumentToDownloads(context, sub, subName, "text/plain") != null) {
                                        extraSubCount++
                                    }
                                }
                            }
                        }
                    }
                }
            }

            val rawExt = rawPrimaryFile.extension.lowercase()
            if (rawExt == "srt" || rawExt == "vtt") {
                try {
                    val cleanedSrt = DownloadConfigBuilder.deduplicateSrt(rawPrimaryFile.readText(Charsets.UTF_8))
                    if (cleanedSrt.isNotBlank()) rawPrimaryFile.writeText(cleanedSrt, Charsets.UTF_8)
                } catch (_: Exception) {
                }
            }

            val mimeType = MediaStoreHelper.mimeTypeForExtension(rawExt)
            val safeFileName = DownloadConfigBuilder.sanitizeFileName(displayTitle, rawExt)

            callback.onProgress(98, "Đang lưu", "ETA: 00:01", formatSize(rawPrimaryFile.length()), "Đang lưu vào Bộ sưu tập Android (MediaStore)...")

            val savedMediaUri: Uri? = when {
                options.mode.lowercase() in setOf("mp3", "m4a", "flac") ->
                    MediaStoreHelper.saveAudioToMusic(context, rawPrimaryFile, safeFileName, mimeType)
                options.mode.lowercase() == "srt" ->
                    MediaStoreHelper.saveDocumentToDownloads(context, rawPrimaryFile, safeFileName, "text/plain")
                else ->
                    MediaStoreHelper.saveVideoToGallery(context, rawPrimaryFile, safeFileName, mimeType)
            }

            if (savedMediaUri == null) {
                callback.onError("Không thể ghi file vào bộ nhớ Android. Hãy kiểm tra dung lượng trống.")
                return@withContext
            }

            val qualityTag = if (platform == "youtube" && options.mode.lowercase() in setOf("mp3", "m4a", "flac")) {
                val trackLabel = when (options.audioTrack.lowercase()) {
                    "vi" -> "VI"
                    "en" -> "EN"
                    else -> "GỐC"
                }
                "${options.quality.uppercase()} · $trackLabel"
            } else {
                options.quality.uppercase()
            }

            val historyItem = DownloadHistoryStore.addItem(
                context = context,
                title = displayTitle,
                fileName = safeFileName,
                uri = savedMediaUri,
                platform = platform,
                quality = qualityTag,
                ext = rawExt.uppercase(),
                mimeType = mimeType,
                sizeBytes = rawPrimaryFile.length()
            )

            callback.onProgress(100, "Hoàn tất", "Đã lưu", formatSize(historyItem.sizeBytes), "Đã lưu thành công vào Bộ sưu tập!")
            callback.onComplete(historyItem, extraSubCount)
        } catch (e: Exception) {
            if (isCancelled) {
                callback.onError("Đã hủy quá trình tải.")
            } else {
                // Smart TikTok / IG / FB fallback when yt-dlp fails (IP block, no-video post, Share redirect, Story)
                if (platform == "tiktok") {
                    try {
                        callback.onProgress(35, "Fallback", "ETA: --:--", "", "Đang chuyển luồng dự phòng TikTok HD (không logo)...")
                        val ttResolved = SocialMediaResolver.resolveTikTokMedia(resolvedRaw, allowVideoFallback = true)
                        if (ttResolved != null && ttResolved.hasMedia() && handleResolvedSocialMedia(ttResolved, options, jobDir, callback)) {
                            return@withContext
                        }
                    } catch (_: Exception) {
                    }
                }
                if (platform == "instagram" || platform == "facebook") {
                    try {
                        callback.onProgress(30, "Fallback", "ETA: --:--", "", "Đang chuyển trình trích xuất HD ${platform.uppercase()}...")
                        val fbResolved = if (platform == "instagram") {
                            SocialMediaResolver.resolveInstagram(context, resolvedRaw)
                        } else {
                            SocialMediaResolver.resolveFacebookFallback(context, resolvedUrl)
                        }
                        if (fbResolved != null) {
                            if (fbResolved.requiresLogin) {
                                callback.onError(
                                    fbResolved.errorDetail
                                        ?: "Bài đăng ${platform.uppercase()} này yêu cầu đăng nhập. Bấm nút \"Đăng nhập\" bên dưới (1 chạm) rồi tải lại!"
                                )
                                return@withContext
                            }
                            if (!fbResolved.errorDetail.isNullOrBlank() && !fbResolved.hasMedia()) {
                                callback.onError(fbResolved.errorDetail)
                                return@withContext
                            }
                            if (fbResolved.hasMedia() && handleResolvedSocialMedia(fbResolved, options, jobDir, callback)) {
                                return@withContext
                            }
                        }
                    } catch (_: Exception) {
                    }
                }
                Log.e(TAG, "Download error", e)
                callback.onError(friendlyErrorMessage(e.localizedMessage ?: e.toString(), platform))
            }
        } finally {
            activeProcessId = null
            jobDir.deleteRecursively()
        }
    }

    /**
     * Downloads direct CDN media returned by SocialMediaResolver (IG Highlights/Stories/Posts,
     * TikTok multi-slide Photo Mode, Facebook Story/Photo fallback).
     * Automatically handles BOTH single-item AND multi-slide IG Highlight/Story collections!
     */
    private fun handleResolvedSocialMedia(
        resolved: SocialMediaResolver.ResolvedSocialMedia,
        options: DownloadConfigBuilder.DownloadOptions,
        jobDir: File,
        callback: DownloadCallback
    ): Boolean {
        val allItems = if (resolved.extraItems.isNotEmpty()) {
            listOf(resolved.copy(extraItems = emptyList())) + resolved.extraItems
        } else {
            listOf(resolved)
        }
        val totalSlides = allItems.size
        if (totalSlides == 1) {
            return handleSingleResolvedItem(allItems[0], options, jobDir, callback, totalSlides = 1) != null
        }

        var savedCount = 0
        var lastSaved: DownloadHistoryStore.HistoryItem? = null
        for ((idx, slide) in allItems.withIndex()) {
            if (isCancelled) break
            val slideDir = File(jobDir, "slide_item_${idx + 1}").apply { mkdirs() }
            val silentCb = object : DownloadCallback {
                override fun onStart(title: String, platform: String) {}
                override fun onProgress(percentage: Int, speedText: String, etaText: String, sizeText: String, logText: String) {
                    val overallPct = (((idx * 100) + percentage) / totalSlides).coerceIn(5, 99)
                    callback.onProgress(
                        overallPct,
                        speedText.ifBlank { "Story ${idx + 1}/$totalSlides" },
                        etaText,
                        sizeText,
                        "[${idx + 1}/$totalSlides] $logText"
                    )
                }
                override fun onComplete(item: DownloadHistoryStore.HistoryItem, extraSubCount: Int) {
                    lastSaved = item
                }
                override fun onError(errorMsg: String) {}
            }
            val saved = handleSingleResolvedItem(slide, options, slideDir, silentCb, totalSlides = totalSlides)
            if (saved != null) {
                savedCount++
                lastSaved = saved
            }
            slideDir.deleteRecursively()
        }

        val finalItem = lastSaved ?: return false
        val summaryItem = finalItem.copy(
            title = "${finalItem.title} ($savedCount/$totalSlides Story)"
        )
        callback.onProgress(
            100,
            "Hoàn tất",
            "Đã lưu $savedCount/$totalSlides",
            formatSize(finalItem.sizeBytes),
            "Đã tải trọn bộ $savedCount/$totalSlides Story HD vào Bộ sưu tập!"
        )
        callback.onComplete(summaryItem, 0)
        return true
    }

    private fun handleSingleResolvedItem(
        resolved: SocialMediaResolver.ResolvedSocialMedia,
        options: DownloadConfigBuilder.DownloadOptions,
        jobDir: File,
        callback: DownloadCallback,
        totalSlides: Int
    ): DownloadHistoryStore.HistoryItem? {
        val plat = resolved.platform.ifBlank { "social" }
        val cookieHeader = when (plat) {
            "instagram" -> CookiesManager.buildCookieHeader(context, "instagram.com")
            "facebook" -> CookiesManager.buildCookieHeader(context, "facebook.com")
            "linkedin" -> CookiesManager.buildCookieHeader(context, "linkedin.com")
            "twitter" -> CookiesManager.buildCookieHeader(context, "x.com")
            else -> ""
        }
        val referer = when (plat) {
            "instagram" -> "https://www.instagram.com/"
            "facebook" -> "https://www.facebook.com/"
            "tiktok" -> "https://www.tiktok.com/"
            "linkedin" -> "https://www.linkedin.com/"
            "twitter" -> "https://x.com/"
            else -> ""
        }
        val safeBase = resolved.title.ifBlank { "${plat.uppercase()}_${System.currentTimeMillis()}" }
        val normMode = options.mode.lowercase()

        // Case 0.5: Direct HLS (.m3u8) stream (e.g. LinkedIn adaptive video) -> lossless download via yt-dlp to MP4
        if (resolved.videoUrl.isNullOrBlank() && resolved.dashVideoUrl.isNullOrBlank() && !resolved.hlsUrl.isNullOrBlank()) {
            callback.onProgress(22, "HLS HD", "ETA: --:--", "", "Đang tải video HD (HLS) ${plat.uppercase()}...")
            val hlsOut = File(jobDir, "hls_video.mp4")
            try {
                val hlsReq = YoutubeDLRequest(resolved.hlsUrl).apply {
                    addOption("-o", hlsOut.absolutePath)
                    addOption("--merge-output-format", "mp4")
                    addOption("--concurrent-fragments", "8")
                    addOption("--no-warnings")
                    if (referer.isNotBlank()) addOption("--referer", referer)
                    if (CookiesManager.hasCookies(context)) {
                        addOption("--cookies", CookiesManager.getCookiesFile(context).absolutePath)
                    }
                }
                YoutubeDL.getInstance().execute(hlsReq, activeProcessId ?: "hls_dl") { p, _, _ ->
                    if (!isCancelled && p >= 0f) {
                        callback.onProgress((22 + (p * 0.7f).toInt()).coerceIn(22, 92), "HLS HD", "ETA: --:--", "", "Đang tải video HD (${plat.uppercase()})...")
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "HLS resolve download warning: ${e.message}")
            }
            if (hlsOut.exists() && hlsOut.length() > 8192L && !isCancelled) {
                val fn = DownloadConfigBuilder.sanitizeFileName(safeBase, "mp4")
                callback.onProgress(95, "Đang lưu", "ETA: 00:01", formatSize(hlsOut.length()), "Đang lưu video HD vào Bộ sưu tập...")
                val u = MediaStoreHelper.saveVideoToGallery(context, hlsOut, fn, "video/mp4") ?: return null
                val it = DownloadHistoryStore.addItem(context, safeBase, fn, u, plat, "HD", "MP4", "video/mp4", hlsOut.length())
                if (totalSlides == 1) {
                    callback.onProgress(100, "Hoàn tất", "Đã lưu", formatSize(hlsOut.length()), "Đã lưu video HD gốc vào Bộ sưu tập!")
                    callback.onComplete(it, 0)
                }
                return it
            }
        }

        // Case 0: Facebook DASH split video (+ optional audio) -> parallel download both & lossless mux (or audio-only extraction)
        if (resolved.videoUrl.isNullOrBlank() && !resolved.dashVideoUrl.isNullOrBlank()) {
            if (normMode in setOf("mp3", "m4a", "flac") && !resolved.dashAudioUrl.isNullOrBlank()) {
                callback.onProgress(30, "Âm thanh", "ETA: --:--", "", "Đang tải âm thanh gốc (${plat.uppercase()})...")
                val audOnly = File(jobDir, "dash_audio_only.m4a")
                if (SocialMediaResolver.downloadUrlToFile(resolved.dashAudioUrl, audOnly, cookieHeader, referer) && !isCancelled) {
                    if (normMode == "m4a") {
                        val fnA = DownloadConfigBuilder.sanitizeFileName(safeBase, "m4a")
                        val uriA = MediaStoreHelper.saveAudioToMusic(context, audOnly, fnA, "audio/mp4") ?: return null
                        val itemA = DownloadHistoryStore.addItem(context, safeBase, fnA, uriA, plat, "AAC", "M4A", "audio/mp4", audOnly.length())
                        if (totalSlides == 1) {
                            callback.onProgress(100, "Hoàn tất", "Đã lưu", formatSize(audOnly.length()), "Đã lưu nhạc M4A vào Music!")
                            callback.onComplete(itemA, 0)
                        }
                        return itemA
                    }
                    callback.onProgress(85, "FFmpeg", "ETA: 00:02", "", "Đang trích xuất âm thanh 320kbps...")
                    val mp3Dash = File(jobDir, "dash_extracted.mp3")
                    if (FfmpegMediaMuxer.convertAudioToMp3(context, audOnly, mp3Dash)) {
                        val fnM = DownloadConfigBuilder.sanitizeFileName(safeBase, "mp3")
                        val uriM = MediaStoreHelper.saveAudioToMusic(context, mp3Dash, fnM, "audio/mpeg") ?: return null
                        val itemM = DownloadHistoryStore.addItem(context, safeBase, fnM, uriM, plat, "320K", "MP3", "audio/mpeg", mp3Dash.length())
                        if (totalSlides == 1) {
                            callback.onProgress(100, "Hoàn tất", "Đã lưu", formatSize(mp3Dash.length()), "Đã trích xuất & lưu nhạc MP3 vào Music!")
                            callback.onComplete(itemM, 0)
                        }
                        return itemM
                    }
                }
            }
            callback.onProgress(20, "Tải HD", "ETA: --:--", "", "Đang tải video HD (DASH) ${plat.uppercase()}...")
            val dv = File(jobDir, "dash_video.mp4")
            val da = File(jobDir, "dash_audio.m4a")
            val audioOk = java.util.concurrent.atomic.AtomicBoolean(false)
            val dashAudioSrc = resolved.dashAudioUrl
            // Audio track downloads in parallel with the video track -> saturates the line instead of waiting serially
            val audioThread: Thread? = if (!dashAudioSrc.isNullOrBlank()) {
                Thread { audioOk.set(SocialMediaResolver.downloadUrlToFile(dashAudioSrc, da, cookieHeader, referer)) }.apply { start() }
            } else null
            val okV = SocialMediaResolver.downloadUrlToFile(resolved.dashVideoUrl, dv, cookieHeader, referer) { dl, total, bps ->
                val pct = if (total > 0) (20 + ((dl * 55) / total).toInt()).coerceIn(20, 75) else 50
                val etaTxt = if (bps > 0 && total > dl) DownloadConfigBuilder.formatEta((total - dl) / bps) else "ETA: --:--"
                callback.onProgress(pct, if (bps > 0) "${formatSize(bps)}/s" else "Tải HD", etaTxt, formatSize(dl), "Đang tải video HD (DASH)...")
            }
            audioThread?.join(240_000L)
            if (!okV || isCancelled) return null
            var outFile = dv
            if (audioOk.get() && da.exists() && da.length() > 0L) {
                callback.onProgress(80, "Ghép", "ETA: 00:02", "", "Đang ghép video + âm thanh gốc không mất chất lượng...")
                val merged = File(jobDir, "dash_merged.mp4")
                if (FfmpegMediaMuxer.muxDashVideoAndAudio(context, dv, da, merged)) outFile = merged
            }
            val fn = DownloadConfigBuilder.sanitizeFileName(safeBase, "mp4")
            callback.onProgress(95, "Đang lưu", "ETA: 00:01", formatSize(outFile.length()), "Đang lưu video HD vào Bộ sưu tập...")
            val u = MediaStoreHelper.saveVideoToGallery(context, outFile, fn, "video/mp4") ?: return null
            val it = DownloadHistoryStore.addItem(context, safeBase, fn, u, plat, "HD", "MP4", "video/mp4", outFile.length())
            if (totalSlides == 1) {
                callback.onProgress(100, "Hoàn tất", "Đã lưu", formatSize(outFile.length()), "Đã lưu video HD gốc vào Bộ sưu tập!")
                callback.onComplete(it, 0)
            }
            return it
        }

        // Case 1: Direct HD Video (IG Video Story/Highlight/Reel, FB Story/Video HD)
        if (!resolved.videoUrl.isNullOrBlank()) {
            callback.onProgress(20, "Tải HD", "ETA: --:--", "", "Đang tải video HD gốc (${plat.uppercase()})...")
            val vidFile = File(jobDir, "direct_video.mp4")
            val ok = SocialMediaResolver.downloadUrlToFile(resolved.videoUrl, vidFile, cookieHeader, referer) { dl, total, bps ->
                val pct = if (total > 0) (20 + ((dl * 68) / total).toInt()).coerceIn(20, 88) else 55
                val spd = if (bps > 0) "${formatSize(bps)}/s" else "Tải HD"
                val sz = if (total > 0) "${formatSize(dl)}/${formatSize(total)}" else formatSize(dl)
                val etaTxt = if (bps > 0 && total > dl) DownloadConfigBuilder.formatEta((total - dl) / bps) else "ETA: --:--"
                callback.onProgress(pct, spd, etaTxt, sz, "Đang tải video HD gốc (${plat.uppercase()})...")
            }
            if (!ok || isCancelled) return null

            // If user explicitly asked for MP3/M4A/FLAC audio extraction
            if (normMode in setOf("mp3", "m4a", "flac")) {
                callback.onProgress(90, "FFmpeg", "ETA: 00:02", "", "Đang trích xuất âm thanh 320kbps...")
                val mp3Out = File(jobDir, "extracted.mp3")
                if (FfmpegMediaMuxer.convertAudioToMp3(context, vidFile, mp3Out)) {
                    val fileName = DownloadConfigBuilder.sanitizeFileName(safeBase, "mp3")
                    val uri = MediaStoreHelper.saveAudioToMusic(context, mp3Out, fileName, "audio/mpeg") ?: return null
                    val item = DownloadHistoryStore.addItem(
                        context, safeBase, fileName, uri, plat, "320K", "MP3", "audio/mpeg", mp3Out.length()
                    )
                    if (totalSlides == 1) {
                        callback.onProgress(100, "Hoàn tất", "Đã lưu", formatSize(mp3Out.length()), "Đã trích xuất & lưu nhạc MP3 vào Music!")
                        callback.onComplete(item, 0)
                    }
                    return item
                }
            }

            val fileName = DownloadConfigBuilder.sanitizeFileName(safeBase, "mp4")
            callback.onProgress(95, "Đang lưu", "ETA: 00:01", formatSize(vidFile.length()), "Đang lưu video HD vào Bộ sưu tập...")
            val uri = MediaStoreHelper.saveVideoToGallery(context, vidFile, fileName, "video/mp4") ?: return null
            val item = DownloadHistoryStore.addItem(
                context, safeBase, fileName, uri, plat, "HD", "MP4", "video/mp4", vidFile.length()
            )
            if (totalSlides == 1) {
                callback.onProgress(100, "Hoàn tất", "Đã lưu", formatSize(vidFile.length()), "Đã lưu video HD gốc vào Bộ sưu tập!")
                callback.onComplete(item, 0)
            }
            return item
        }

        // Case 2: Photo(s) + Optional Original Audio (TikTok Slideshow, IG Photo+Music Sticker, FB Story/Photo)
        val downloadedImgs = mutableListOf<File>()
        if (resolved.imageUrls.isNotEmpty() && normMode !in setOf("mp3", "m4a", "flac")) {
            val totalImgs = resolved.imageUrls.size.coerceAtMost(30)
            for (idx in 0 until totalImgs) {
                if (isCancelled) return null
                val pct = 20 + ((idx + 1) * 40 / totalImgs)
                callback.onProgress(pct, "Ảnh ${idx + 1}/$totalImgs", "ETA: --:--", "", "Đang tải ảnh gốc HD (${idx + 1}/$totalImgs)...")
                val imgUrl = resolved.imageUrls[idx]
                val ext = when {
                    imgUrl.contains(".png", ignoreCase = true) -> "png"
                    imgUrl.contains(".webp", ignoreCase = true) -> "webp"
                    else -> "jpg"
                }
                val f = File(jobDir, String.format("slide_%02d.%s", idx + 1, ext))
                if (SocialMediaResolver.downloadUrlToFile(imgUrl, f, cookieHeader, referer)) {
                    downloadedImgs.add(f)
                }
            }
        }

        var downloadedAudio: File? = null
        if (!resolved.audioUrl.isNullOrBlank()) {
            if (isCancelled) return null
            callback.onProgress(68, "Âm thanh", "ETA: 00:02", "", "Đang tải âm thanh gốc của bài đăng...")
            val audExt = when {
                resolved.audioUrl.contains(".mp3", ignoreCase = true) -> "mp3"
                resolved.audioUrl.contains(".m4a", ignoreCase = true) -> "m4a"
                else -> "m4a"
            }
            val af = File(jobDir, "orig_audio.$audExt")
            if (SocialMediaResolver.downloadUrlToFile(resolved.audioUrl, af, cookieHeader, referer)) {
                downloadedAudio = af
            }
        }

        if (downloadedImgs.isEmpty() && downloadedAudio == null) {
            // Case 3: Pure News / Article Text (X Article / Thread or LinkedIn Pulse / Post)
            val artText = resolved.articleText?.trim().orEmpty()
            if (artText.isNotBlank()) {
                callback.onProgress(85, "Tin tức", "ETA: 00:01", "", "Đang lưu bài viết / tin tức (${plat.uppercase()}) vào Documents...")
                val txtFile = File(jobDir, "article.txt")
                txtFile.writeText(artText, Charsets.UTF_8)
                val txtName = DownloadConfigBuilder.sanitizeFileName(safeBase, "txt")
                val txtUri = MediaStoreHelper.saveDocumentToDownloads(context, txtFile, txtName, "text/plain") ?: return null
                val item = DownloadHistoryStore.addItem(
                    context, "[Tin tức] $safeBase", txtName, txtUri, plat, "TIN TỨC", "TXT", "text/plain", txtFile.length()
                )
                if (totalSlides == 1) {
                    callback.onProgress(100, "Hoàn tất", "Đã lưu", formatSize(txtFile.length()), "Đã lưu bài viết / tin tức (.TXT) vào Download/PhongVuDownloader!")
                    callback.onComplete(item, 0)
                }
                return item
            }
            return null
        }

        // If an X Article / LinkedIn News post ALSO has cover/attached photos, save the clean `.txt` article alongside!
        val companionArticle = resolved.articleText?.trim().orEmpty()
        if (companionArticle.length >= 40 && downloadedImgs.isNotEmpty() && downloadedAudio == null) {
            try {
                val txtFile = File(jobDir, "article.txt")
                txtFile.writeText(companionArticle, Charsets.UTF_8)
                val txtName = DownloadConfigBuilder.sanitizeFileName(safeBase, "txt")
                MediaStoreHelper.saveDocumentToDownloads(context, txtFile, txtName, "text/plain")
            } catch (_: Exception) {
            }
        }

        var capturedItem: DownloadHistoryStore.HistoryItem? = null
        val itemCb = if (totalSlides == 1) {
            object : DownloadCallback {
                override fun onStart(title: String, platform: String) = callback.onStart(title, platform)
                override fun onProgress(percentage: Int, speedText: String, etaText: String, sizeText: String, logText: String) =
                    callback.onProgress(percentage, speedText, etaText, sizeText, logText)
                override fun onComplete(item: DownloadHistoryStore.HistoryItem, extraSubCount: Int) {
                    capturedItem = item
                    callback.onComplete(item, extraSubCount)
                }
                override fun onError(errorMsg: String) = callback.onError(errorMsg)
            }
        } else {
            object : DownloadCallback {
                override fun onStart(title: String, platform: String) {}
                override fun onProgress(percentage: Int, speedText: String, etaText: String, sizeText: String, logText: String) =
                    callback.onProgress(percentage, speedText, etaText, sizeText, logText)
                override fun onComplete(item: DownloadHistoryStore.HistoryItem, extraSubCount: Int) {
                    capturedItem = item
                }
                override fun onError(errorMsg: String) {}
            }
        }

        val ok = finalizePhotoAndAudio(
            title = safeBase,
            platform = plat,
            options = options,
            imageFiles = downloadedImgs,
            audioFile = downloadedAudio,
            audioStartMs = resolved.audioStartMs,
            audioDurationMs = resolved.audioDurationMs,
            jobDir = jobDir,
            callback = itemCb
        )
        return if (ok) capturedItem else null
    }

    /**
     * Unified Photo+Audio finalizer across IG, FB, and TikTok:
     *  - If mode == mp4 AND muxPhotoAudio == true AND both Photo(s) & Audio exist:
     *      Muxes HD Photo(s) + Original Audio via on-device FFmpeg into ONE MP4 video -> saves to Movies!
     *  - If FFmpeg mux fails OR muxPhotoAudio == false:
     *      Converts audio to real 320kbps MP3 -> saves to Music AND saves all original HD photos to Pictures!
     *  - If Photo-only (no audio): saves all original HD photos to Pictures!
     *  - If Audio-only (or user selected MP3/M4A/FLAC): saves clean 320k MP3/audio to Music!
     */
    private fun finalizePhotoAndAudio(
        title: String,
        platform: String,
        options: DownloadConfigBuilder.DownloadOptions,
        imageFiles: List<File>,
        audioFile: File?,
        audioStartMs: Long,
        audioDurationMs: Long,
        jobDir: File,
        callback: DownloadCallback
    ): Boolean {
        val normMode = options.mode.lowercase()
        val hasPhotos = imageFiles.isNotEmpty()
        val hasAudio = audioFile != null && audioFile.exists() && audioFile.length() > 512L

        // 1. Primary path: Merge Photo(s) + Audio into ONE MP4 (âm thanh + hình ảnh đi chung như gốc!)
        if (normMode == "mp4" && options.muxPhotoAudio && hasPhotos && hasAudio) {
            val slideNote = if (imageFiles.size > 1) "${imageFiles.size} ảnh" else "ảnh HD"
            callback.onProgress(84, "FFmpeg", "ETA: 00:02", "", "Đang ghép $slideNote + âm thanh gốc thành Video MP4...")
            val mergedMp4 = File(jobDir, "photo_audio_merged.mp4")
            val muxOk = FfmpegMediaMuxer.muxPhotoAndAudioToMp4(
                context = context,
                imageFiles = imageFiles,
                audioFile = audioFile!!,
                outputMp4 = mergedMp4,
                audioStartMs = audioStartMs,
                audioDurationMs = audioDurationMs
            )
            if (muxOk) {
                val safeName = DownloadConfigBuilder.sanitizeFileName(title, "mp4")
                callback.onProgress(97, "Đang lưu", "ETA: 00:01", formatSize(mergedMp4.length()), "Đang lưu Video (Ảnh + Nhạc gốc) vào Bộ sưu tập...")
                val uri = MediaStoreHelper.saveVideoToGallery(context, mergedMp4, safeName, "video/mp4")
                if (uri != null) {
                    val item = DownloadHistoryStore.addItem(
                        context = context,
                        title = title,
                        fileName = safeName,
                        uri = uri,
                        platform = platform,
                        quality = if (imageFiles.size > 1) "${imageFiles.size} ẢNH+NHẠC" else "ẢNH+NHẠC",
                        ext = "MP4",
                        mimeType = "video/mp4",
                        sizeBytes = mergedMp4.length()
                    )
                    callback.onProgress(100, "Hoàn tất", "Đã lưu", formatSize(mergedMp4.length()), "Đã ghép Ảnh gốc + Âm thanh thành Video MP4 vào Bộ sưu tập!")
                    callback.onComplete(item, 0)
                    return true
                }
            }
        }

        // 2. Separate Save / Fallback path: Save original HD Photos to Gallery (Pictures) + real 320k MP3 to Music!
        var savedPhotoCount = 0
        var firstPhotoUri: Uri? = null
        var firstPhotoFile: File? = null
        var firstPhotoName = ""
        var firstPhotoMime = "image/jpeg"

        if (hasPhotos && normMode !in setOf("mp3", "m4a", "flac")) {
            callback.onProgress(88, "Lưu ảnh", "ETA: 00:01", "", "Đang lưu ${imageFiles.size} ảnh gốc HD vào Bộ sưu tập...")
            imageFiles.forEachIndexed { idx, img ->
                val imgExt = img.extension.lowercase().ifBlank { "jpg" }
                val imgMime = MediaStoreHelper.mimeTypeForExtension(imgExt)
                val suffixTitle = if (imageFiles.size > 1) "${title}_${idx + 1}" else title
                val imgName = DownloadConfigBuilder.sanitizeFileName(suffixTitle, imgExt)
                val pUri = MediaStoreHelper.saveImageToGallery(context, img, imgName, imgMime)
                if (pUri != null) {
                    savedPhotoCount++
                    if (firstPhotoUri == null) {
                        firstPhotoUri = pUri
                        firstPhotoFile = img
                        firstPhotoName = imgName
                        firstPhotoMime = imgMime
                    }
                }
            }
        }

        var savedAudioUri: Uri? = null
        var savedAudioFile: File? = null
        var savedAudioName = ""
        var savedAudioExt = "mp3"
        var savedAudioMime = "audio/mpeg"

        if (hasAudio) {
            callback.onProgress(94, "MP3 320k", "ETA: 00:01", "", "Đang lưu file âm thanh MP3 riêng vào Music...")
            val mp3File = File(jobDir, "soundtrack_320k.mp3")
            val mp3Ok = FfmpegMediaMuxer.convertAudioToMp3(context, audioFile!!, mp3File, audioStartMs, audioDurationMs)
            val finalAudio = if (mp3Ok) mp3File else audioFile
            val rawAudExt = finalAudio.extension.lowercase()
            savedAudioExt = if (mp3Ok) "mp3" else if (rawAudExt == "mp4") "m4a" else rawAudExt.ifBlank { "mp3" }
            savedAudioMime = MediaStoreHelper.mimeTypeForExtension(savedAudioExt)
            savedAudioName = DownloadConfigBuilder.sanitizeFileName(title, savedAudioExt)
            savedAudioUri = MediaStoreHelper.saveAudioToMusic(context, finalAudio, savedAudioName, savedAudioMime)
            if (savedAudioUri != null) {
                savedAudioFile = finalAudio
            }
        }

        val primaryUri = firstPhotoUri ?: savedAudioUri ?: return false
        val primaryIsPhoto = firstPhotoUri != null && firstPhotoFile != null
        val item = DownloadHistoryStore.addItem(
            context = context,
            title = when {
                savedPhotoCount > 0 && savedAudioUri != null -> "[Ảnh+MP3] $title"
                savedPhotoCount > 0 -> "[Ảnh HD] $title"
                else -> title
            },
            fileName = if (primaryIsPhoto) firstPhotoName else savedAudioName,
            uri = primaryUri,
            platform = platform,
            quality = when {
                savedPhotoCount > 0 && savedAudioUri != null -> "ẢNH + MP3"
                savedPhotoCount > 0 -> "${savedPhotoCount} ẢNH HD"
                else -> "320K"
            },
            ext = if (primaryIsPhoto) firstPhotoFile!!.extension.uppercase() else savedAudioExt.uppercase(),
            mimeType = if (primaryIsPhoto) firstPhotoMime else savedAudioMime,
            sizeBytes = if (primaryIsPhoto) firstPhotoFile!!.length() else (savedAudioFile?.length() ?: 0L)
        )

        val doneMsg = when {
            savedPhotoCount > 0 && savedAudioUri != null ->
                "Đã lưu riêng $savedPhotoCount Ảnh gốc (Pictures) & Nhạc .${savedAudioExt.uppercase()} (Music)!"
            savedPhotoCount > 0 ->
                "Đã lưu $savedPhotoCount Ảnh gốc HD vào Bộ sưu tập (Pictures)!"
            else ->
                "Đã lưu file nhạc .${savedAudioExt.uppercase()} vào Music!"
        }
        callback.onProgress(100, "Hoàn tất", "Đã lưu", formatSize(item.sizeBytes), doneMsg)
        callback.onComplete(item, 0)
        return true
    }

    private fun buildYoutubeDlRequest(
        url: String,
        platform: String,
        options: DownloadConfigBuilder.DownloadOptions,
        jobDir: File,
        includeAutoSubs: Boolean,
        useFallbackClients: Boolean = false,
        writeThumbForPhoto: Boolean = false,
        forceDisableAria2: Boolean = false
    ): YoutubeDLRequest {
        val normMode = options.mode.lowercase()
        val request = YoutubeDLRequest(url)

        request.addOption("-o", File(jobDir, "%(title).80s.%(ext)s").absolutePath)
        request.addOption("--no-playlist")
        request.addOption("--no-mtime")
        request.addOption("--newline")
        request.addOption("--retries", "5")
        request.addOption("--fragment-retries", "5")
        request.addOption("--socket-timeout", "15")
        request.addOption("--concurrent-fragments", "16")
        request.addOption("--buffer-size", "1M")
        if (writeThumbForPhoto) {
            request.addOption("--write-thumbnail")
        }

        if (platform == "youtube") {
            request.addOption("--extractor-args", if (useFallbackClients) YT_PLAYER_CLIENTS_FALLBACK else YT_PLAYER_CLIENTS)
        }
        if (platform == "douyin") {
            request.addOption("--referer", "https://www.douyin.com/")
        }

        if (CookiesManager.hasCookies(context)) {
            request.addOption("--cookies", CookiesManager.getCookiesFile(context).absolutePath)
        }

        // Turbo Aria2c 8-connection acceleration for YouTube 4K & direct CDNs.
        // CRITICAL v6.4.5 fix: NEVER pass `--enable-http-pipelining=true` or conflicting `-k`/`--min-split-size`
        // (googlevideo.com rejects HTTP pipelining with HTTP 400/403 -> `aria2c exited with code 22`!).
        // When aria2c is disabled or bypassed on fallback, use yt-dlp's native 10MB-chunked high-speed downloader!
        if (!forceDisableAria2 && PhongVuApp.aria2Ready && normMode != "srt" && DownloadConfigBuilder.shouldUseAria2(platform, options.useAria2)) {
            request.addOption("--downloader", "libaria2c.so")
            request.addOption(
                "--downloader-args",
                "aria2c:-x 8 -s 8 -j 8 -k 4M --file-allocation=none --disk-cache=16M --check-certificate=false --summary-interval=1 --max-tries=3 --retry-wait=1"
            )
        } else if (normMode != "srt" && platform == "youtube") {
            request.addOption("--http-chunk-size", "10M")
        }

        when (normMode) {
            "mp3", "m4a", "flac" -> {
                val audFmt = DownloadConfigBuilder.buildFormatSelector(platform, options.quality, normMode, options.audioTrack)
                request.addOption("-f", audFmt)
                request.addOption("-x")
                request.addOption("--audio-format", normMode)
                request.addOption("--audio-quality", "0")
                request.addOption("--add-metadata")
                if (normMode == "mp3" || normMode == "m4a") {
                    request.addOption("--embed-thumbnail")
                }
            }
            "srt" -> {
                request.addOption("--skip-download")
                request.addOption("--write-subs")
                if (includeAutoSubs) request.addOption("--write-auto-subs")
                request.addOption("--sub-langs", "vi,en,-live_chat")
                request.addOption("--sub-format", "vtt/srt/best")
                request.addOption("--sleep-subtitles", "0.5")
                request.addOption("--convert-subs", "srt")
            }
            else -> {
                val fmt = DownloadConfigBuilder.buildFormatSelector(platform, options.quality, normMode, options.audioTrack)
                request.addOption("-f", fmt)

                val sort = DownloadConfigBuilder.buildFormatSort(platform, options.quality, normMode)
                if (sort != null) {
                    request.addOption("-S", sort)
                }

                val isDual = DownloadConfigBuilder.isDualAudioRequested(platform, normMode, options.audioTrack)
                if (isDual) {
                    request.addOption("--audio-multistreams")
                }

                // TikTok/Douyin already download a single native MP4 -> zero unnecessary FFmpeg remux!
                // CRITICAL v6.4.2 fix:
                //  - Do NOT pass `--add-metadata` on YouTube MP4 (avoids rewriting 6GB 4K MP4 twice & avoids Unicode description FFmpeg crash!)
                //  - Do NOT pass `-disposition:a:1 0` or non-ASCII `title="Tiếng Việt"` in `Merger+ffmpeg_o` (breaks 1-audio videos & ASCII-locale Android Python!)
                //    yt-dlp natively tags audio stream languages (`vie`/`eng`) automatically!
                if (platform != "tiktok" && platform != "douyin") {
                    request.addOption("--merge-output-format", "mp4")
                    request.addOption("--postprocessor-args", "Merger+ffmpeg_o:-threads 0 -disposition:a:0 default -movflags +faststart")
                }

            }
        }

        return request
    }

    /**
     * Downloads YouTube (or other) subtitles in small independent steps so a 429 on one language
     * never aborts the rest, then converts VTT->SRT, dedups cues and synthesizes a VI track via parallel GTX if missing.
     */
    private fun extractNormalizedSubtitles(
        url: String,
        platform: String,
        wantVi: Boolean,
        subDir: File,
        titleHint: String
    ): List<File> {
        fun runSubStep(langs: String, withAuto: Boolean) {
            try {
                val req = YoutubeDLRequest(url).apply {
                    addOption("-o", File(subDir, "%(title).80s.%(ext)s").absolutePath)
                    addOption("--no-playlist")
                    addOption("--skip-download")
                    addOption("--write-subs")
                    if (withAuto) addOption("--write-auto-subs")
                    addOption("--sub-langs", langs)
                    addOption("--sub-format", "vtt/srt/best")
                    addOption("--convert-subs", "srt")
                    addOption("--sleep-subtitles", "0.5")
                    addOption("--no-warnings")
                    if (platform == "youtube") addOption("--extractor-args", YT_PLAYER_CLIENTS)
                    if (CookiesManager.hasCookies(context)) {
                        addOption("--cookies", CookiesManager.getCookiesFile(context).absolutePath)
                    }
                }
                YoutubeDL.getInstance().execute(req)
            } catch (e: Exception) {
                Log.w(TAG, "Subtitle step '$langs' note: ${e.message}")
            }
        }

        if (wantVi) runSubStep("vi,vi-VN", withAuto = false)
        runSubStep("en,en-orig,en-US", withAuto = true)
        if (wantVi && subDir.listFiles()?.none { Regex("\\.(vi|vie)(?:-[A-Za-z0-9]+)?\\.(srt|vtt)$", RegexOption.IGNORE_CASE).containsMatchIn(it.name) } == true) {
            runSubStep("vi", withAuto = true)
        }
        return SubtitleHelper.normalizeAndEnsureVietnameseSrt(subDir, wantVi, titleHint)
    }

    /**
     * Dedicated `Sub VI/EN` mode: downloads only subtitles, never touches video, saves `.srt` files to Documents/Downloads.
     */
    private fun runDedicatedSubtitleJob(
        url: String,
        platform: String,
        jobDir: File,
        callback: DownloadCallback
    ) {
        callback.onProgress(15, "Phụ đề", "ETA: 00:03", "", "Đang tải phụ đề EN + VI (chống 429)...")
        val subDir = File(jobDir, "subs").apply { mkdirs() }
        val titleHint = try {
            YoutubeDL.getInstance().getInfo(YoutubeDLRequest(url).apply {
                addOption("--no-playlist")
                addOption("--no-warnings")
                if (platform == "youtube") addOption("--extractor-args", YT_PLAYER_CLIENTS)
            }).title ?: "Subtitle"
        } catch (_: Exception) {
            "Subtitle"
        }
        val srts = extractNormalizedSubtitles(url, platform, wantVi = true, subDir = subDir, titleHint = titleHint)
        if (srts.isEmpty()) {
            callback.onError("Video này không có phụ đề công khai (hoặc YouTube tạm chặn 429). Thử lại sau vài phút.")
            return
        }
        callback.onProgress(85, "Đang lưu", "ETA: 00:01", "", "Đang lưu ${srts.size} file .SRT vào Documents/PhongVuDownloader...")
        var firstUri: Uri? = null
        var firstFile: File? = null
        var firstName = ""
        var saved = 0
        for (s in srts) {
            val name = DownloadConfigBuilder.sanitizeFileName(s.nameWithoutExtension, "srt")
            val uri = MediaStoreHelper.saveDocumentToDownloads(context, s, name, "text/plain")
            if (uri != null) {
                saved++
                if (firstUri == null) {
                    firstUri = uri; firstFile = s; firstName = name
                }
            }
        }
        if (firstUri == null || firstFile == null) {
            callback.onError("Không thể lưu file phụ đề vào bộ nhớ. Hãy kiểm tra quyền lưu trữ.")
            return
        }
        val item = DownloadHistoryStore.addItem(
            context, "[SRT x$saved] $titleHint", firstName, firstUri, platform, "SUB", "SRT", "text/plain", firstFile.length()
        )
        callback.onProgress(100, "Hoàn tất", "Đã lưu", formatSize(firstFile.length()), "Đã lưu $saved file phụ đề .SRT (VI + EN) vào Documents!")
        callback.onComplete(item, saved)
    }

    /**
     * Optional Cloud Render v6.1 Fallback (https://vu-downloader-final.onrender.com).
     */
    private fun runCloudFallbackDownload(
        url: String,
        platform: String,
        options: DownloadConfigBuilder.DownloadOptions,
        callback: DownloadCallback
    ) {
        val jobDir = File(context.cacheDir, "cloud_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            callback.onStart("Đang gửi tới Cloud Render...", platform)
            callback.onProgress(5, "Cloud", "ETA: --:--", "", "Đang kết nối máy chủ Cloud Render...")

            val qualityParam = when (options.mode.lowercase()) {
                "mp3" -> "mp3"
                "m4a" -> "m4a"
                "flac" -> "flac"
                "srt" -> "srt"
                else -> if (options.quality == "max") "best" else options.quality
            }

            val payload = JSONObject().apply {
                put("url", url)
                put("quality", qualityParam)
                put("sub_mode", if (platform != "youtube" || options.subtitleMode == "off") "none" else "embed")
                put("audio_mode", when {
                    platform != "youtube" -> "original"
                    options.audioTrack == "dual_vi_en" -> "dual"
                    options.audioTrack == "vi" -> "vi"
                    else -> "original"
                })
            }

            val startConn = (URL("$CLOUD_FALLBACK_URL/api/prepare_phone_download").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 20_000
                readTimeout = 30_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            }

            val startResp = JSONObject(startConn.inputStream.bufferedReader().readText())
            startConn.disconnect()
            val jobId = startResp.optString("job_id")
            if (jobId.isBlank()) {
                callback.onError(startResp.optString("error", "Cloud server không trả về mã tác vụ."))
                return
            }

            var readyFilename = ""
            var finalTitle = "Cloud_Video"
            var attempts = 0
            while (!isCancelled && attempts < 240) {
                attempts++
                Thread.sleep(1500)
                val pollConn = (URL("$CLOUD_FALLBACK_URL/api/job_status?id=$jobId").openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15_000
                    readTimeout = 15_000
                }
                val st = JSONObject(pollConn.inputStream.bufferedReader().readText())
                pollConn.disconnect()

                val status = st.optString("status")
                val progStr = st.optString("progress", "10%")
                val pct = Regex("(\\d+)%").find(progStr)?.groupValues?.getOrNull(1)?.toIntOrNull()?.coerceIn(5, 85) ?: 25
                val msg = progStr.ifBlank { "Cloud đang xử lý..." }
                finalTitle = st.optString("filename", finalTitle).substringBeforeLast('.').ifBlank { finalTitle }

                callback.onProgress(pct, "Cloud", "ETA: --:--", "", msg)

                if (status == "done" || status == "ready") {
                    readyFilename = st.optString("filename")
                    break
                } else if (status == "error") {
                    callback.onError(st.optString("error", msg))
                    return
                }
            }

            if (isCancelled) {
                callback.onError("Đã hủy quá trình tải.")
                return
            }
            if (readyFilename.isBlank()) {
                callback.onError("Cloud xử lý quá thời gian. Hãy chuyển về chế độ Máy (On-Device) để tải trực tiếp!")
                return
            }

            val ext = readyFilename.substringAfterLast('.', "mp4").lowercase()
            val tempFile = File(jobDir, readyFilename)
            val dlUrl = "$CLOUD_FALLBACK_URL/api/get_temp_file/${URLEncoder.encode(readyFilename, "UTF-8")}"
            val dlConn = (URL(dlUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 60_000
            }
            val totalLen = dlConn.contentLengthLong
            var readTotal = 0L
            dlConn.inputStream.use { input ->
                FileOutputStream(tempFile).use { out ->
                    val buf = ByteArray(128 * 1024)
                    var r: Int
                    while (input.read(buf).also { r = it } != -1 && !isCancelled) {
                        out.write(buf, 0, r)
                        readTotal += r
                        val p = if (totalLen > 0) 85 + ((readTotal * 13) / totalLen).toInt() else 90
                        callback.onProgress(p.coerceIn(85, 98), "Cloud→Máy", "", formatSize(readTotal), "Đang tải file từ Cloud về điện thoại...")
                    }
                }
            }
            dlConn.disconnect()

            if (isCancelled) {
                callback.onError("Đã hủy quá trình tải.")
                return
            }

            val mimeType = MediaStoreHelper.mimeTypeForExtension(ext)
            val safeName = DownloadConfigBuilder.sanitizeFileName(finalTitle, ext)
            val savedUri = when (ext) {
                "mp3", "m4a", "flac" -> MediaStoreHelper.saveAudioToMusic(context, tempFile, safeName, mimeType)
                "srt", "vtt" -> MediaStoreHelper.saveDocumentToDownloads(context, tempFile, safeName, mimeType)
                else -> MediaStoreHelper.saveVideoToGallery(context, tempFile, safeName, mimeType)
            } ?: run {
                callback.onError("Không thể lưu file vào Bộ sưu tập Android.")
                return
            }

            val item = DownloadHistoryStore.addItem(
                context = context,
                title = finalTitle,
                fileName = safeName,
                uri = savedUri,
                platform = platform,
                quality = options.quality.uppercase(),
                ext = ext.uppercase(),
                mimeType = mimeType,
                sizeBytes = tempFile.length()
            )
            callback.onProgress(100, "Hoàn tất", "Đã lưu", formatSize(tempFile.length()), "Đã lưu từ Cloud vào Bộ sưu tập!")
            callback.onComplete(item, 0)
        } catch (e: Exception) {
            callback.onError("Lỗi Cloud Fallback: ${e.localizedMessage}")
        } finally {
            jobDir.deleteRecursively()
        }
    }

    private fun resolveShortLinksIfNeeded(url: String): String {
        var resolved = url
        if (DownloadConfigBuilder.shouldResolveRedirects(url)) {
            var cur = url
            for (hop in 0 until 5) {
                try {
                    val plat = DownloadConfigBuilder.detectPlatform(cur)
                    val isFacebook = plat == "facebook"
                    val cookieHeader = when (plat) {
                        "facebook" -> CookiesManager.buildCookieHeader(context, "facebook.com")
                        "instagram" -> CookiesManager.buildCookieHeader(context, "instagram.com")
                        "linkedin" -> CookiesManager.buildCookieHeader(context, "linkedin.com")
                        "twitter" -> CookiesManager.buildCookieHeader(context, "x.com")
                        else -> ""
                    }

                    fun probeRedirect(targetUrl: String, useCookie: String): Pair<Int, String?> {
                        val conn = (URL(targetUrl).openConnection() as HttpURLConnection).apply {
                            instanceFollowRedirects = false
                            connectTimeout = 7_000
                            readTimeout = 7_000
                            if (isFacebook) {
                                setRequestProperty("User-Agent", WebViewStealthHelper.DESKTOP_CHROME_UA)
                                setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                                setRequestProperty("Accept-Language", "vi-VN,vi;q=0.9,en-US;q=0.8")
                                setRequestProperty("Sec-Fetch-Mode", "navigate")
                                setRequestProperty("Sec-Fetch-Dest", "document")
                                setRequestProperty("Sec-Fetch-Site", "none")
                            } else {
                                setRequestProperty("User-Agent", WebViewStealthHelper.FALLBACK_MOBILE_CHROME_UA)
                            }
                            if (useCookie.isNotBlank()) setRequestProperty("Cookie", useCookie)
                        }
                        val c = conn.responseCode
                        val l = conn.getHeaderField("Location")
                        conn.disconnect()
                        return Pair(c, l)
                    }

                    var (code, loc) = probeRedirect(cur, cookieHeader)
                    var nextUrl = if (code in 300..399 && !loc.isNullOrBlank()) {
                        if (loc.startsWith("http")) loc else URL(URL(cur), loc).toString()
                    } else {
                        null
                    }
                    // If authenticated Facebook probe failed (HTTP 400 / 200 without redirect) or bounced to /login,
                    // retry the same hop anonymously (cookies are not needed to resolve public /share/v/ links!).
                    if (isFacebook && cookieHeader.isNotBlank() &&
                        (nextUrl == null ||
                            nextUrl.contains("/login", ignoreCase = true) ||
                            nextUrl.contains("/checkpoint", ignoreCase = true))
                    ) {
                        val (anonCode, anonLoc) = probeRedirect(cur, "")
                        if (anonCode in 300..399 && !anonLoc.isNullOrBlank()) {
                            val anonNext = if (anonLoc.startsWith("http")) anonLoc else URL(URL(cur), anonLoc).toString()
                            if (!anonNext.contains("/login", ignoreCase = true) &&
                                !anonNext.contains("/checkpoint", ignoreCase = true)
                            ) {
                                nextUrl = anonNext
                            }
                        }
                    }

                    if (nextUrl != null) {
                        // Don't follow into login redirect pages (keep original share URL for resolver)
                        if (nextUrl.contains("/login", ignoreCase = true) ||
                            nextUrl.contains("accounts/login", ignoreCase = true) ||
                            nextUrl.contains("/checkpoint", ignoreCase = true)
                        ) {
                            break
                        }
                        cur = nextUrl
                        resolved = nextUrl
                    } else {
                        break
                    }
                } catch (_: Exception) {
                    break
                }
            }
        }
        resolved = DownloadConfigBuilder.canonicalizeFacebookUrl(resolved)
        return DownloadConfigBuilder.normalizeDouyinUrl(resolved)
    }

    private fun friendlyErrorMessage(raw: String, platform: String): String {
        val low = raw.lowercase()
        return when {
            (platform == "instagram" && (low.contains("login") || low.contains("cookies") || low.contains("empty media") || low.contains("unreachable"))) ->
                if (CookiesManager.hasSessionFor(context, "instagram")) {
                    "Không thể lấy bài đăng/Story Instagram này (có thể đã hết hạn 24h hoặc tài khoản riêng tư). Nếu phiên đã cũ, hãy vào Cài đặt -> Kết nối lại Instagram."
                } else {
                    "Link Instagram này yêu cầu đăng nhập Instagram. Bấm nút \"Đăng nhập Instagram\" bên dưới (1 chạm) rồi tải ngay!"
                }
            (platform == "facebook" && (low.contains("login") || low.contains("cookies") || low.contains("private") || low.contains("cannot parse"))) ->
                if (CookiesManager.hasSessionFor(context, "facebook")) {
                    "Không thể lấy bài đăng Facebook này (có thể là nhóm kín/riêng tư). Nếu phiên đã cũ, hãy vào Cài đặt -> Kết nối lại Facebook."
                } else {
                    "Link Facebook này yêu cầu đăng nhập Facebook. Bấm nút \"Đăng nhập Facebook\" bên dưới (1 chạm) rồi tải ngay!"
                }
            (platform == "linkedin" && (low.contains("login") || low.contains("authwall") || low.contains("cookies") || low.contains("unsupported"))) ->
                if (CookiesManager.hasSessionFor(context, "linkedin")) {
                    "Không thể lấy bài đăng LinkedIn này (có thể thuộc nhóm kín). Nếu phiên đã cũ, hãy vào Cài đặt -> Kết nối lại LinkedIn."
                } else {
                    "Link LinkedIn này yêu cầu đăng nhập LinkedIn. Bấm nút \"Đăng nhập LinkedIn\" bên dưới (1 chạm) rồi tải ngay!"
                }
            (platform == "twitter" && (low.contains("login") || low.contains("cookies") || low.contains("nsfw") || low.contains("age-restricted") || low.contains("age restricted") || low.contains("protected"))) ->
                if (CookiesManager.hasSessionFor(context, "twitter")) {
                    "Không thể lấy bài đăng X này (tài khoản khóa riêng tư hoặc bài đã xóa). Nếu phiên đã cũ, vào Cài đặt -> Kết nối lại X."
                } else {
                    "Bài đăng X (Twitter) này giới hạn độ tuổi hoặc riêng tư. Bấm nút \"Đăng nhập X\" bên dưới (1 chạm) rồi tải ngay!"
                }
            low.contains("sign in to confirm") || low.contains("cookies") ||
                low.contains("age-restricted") || low.contains("age restricted") ||
                low.contains("confirm your age") || low.contains("inappropriate for some users") ->
                "Video này yêu cầu đăng nhập/Cookies ($platform). Vào tab Cài đặt -> nạp Cookies rồi tải lại!"
            low.contains("private video") || low.contains("login required") ->
                "Video ở chế độ riêng tư hoặc cần đăng nhập ($platform). Hãy nạp Cookies trong tab Cài đặt."
            low.contains("fresh cookies") && platform == "douyin" ->
                "Douyin yêu cầu Cookies trình duyệt mới (hoặc thử chuyển sang Cloud Render trong Cài đặt)."
            low.contains("unable to resolve host") || low.contains("failed to connect") ||
                low.contains("err_internet_disconnected") || low.contains("network is unreachable") ||
                low.contains("no address associated") || low.contains("timed out") ->
                "Không có kết nối Internet hoặc mạng bị chặn. Kiểm tra Wi-Fi/5G rồi thử lại."
            low.contains("unsupported url") ->
                "Liên kết chưa được hỗ trợ hoặc không phải link video trực tiếp."
            else -> raw.take(220)
        }
    }

    private fun formatSize(bytes: Long): String {
        if (bytes <= 0L) return ""
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1.0) String.format("%.1f MB", mb) else String.format("%d KB", bytes / 1024)
    }

    companion object {
        private const val TAG = "DownloadEngine"
        const val CLOUD_FALLBACK_URL = "https://vu-downloader-final.onrender.com"
        const val YT_PLAYER_CLIENTS = "youtube:player_client=visionos,web_safari,android_vr"
        const val YT_PLAYER_CLIENTS_FALLBACK = "youtube:player_client=default,web_safari,android_vr"
    }
}

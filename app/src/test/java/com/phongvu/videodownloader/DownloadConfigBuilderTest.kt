package com.phongvu.videodownloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

class DownloadConfigBuilderTest {

    @Test
    fun extractCleanUrl_handlesDouyinShareTextAndTrailingPunctuation() {
        val raw = "7.12 复制打开抖音，看看【老君山】 https://v.douyin.com/7-elu9aSfC0/ 01/23"
        assertEquals("https://v.douyin.com/7-elu9aSfC0", DownloadConfigBuilder.extractCleanUrl(raw))
    }

    @Test
    fun normalizeDouyinUrl_extractsCanonicalVideoUrl() {
        assertEquals(
            "https://www.douyin.com/video/7412345678901234567",
            DownloadConfigBuilder.normalizeDouyinUrl("https://www.iesdouyin.com/share/video/7412345678901234567/?region=CN")
        )
        assertEquals(
            "https://www.douyin.com/video/7412345678901234567",
            DownloadConfigBuilder.normalizeDouyinUrl("https://www.douyin.com/jingxuan?modal_id=7412345678901234567")
        )
    }

    @Test
    fun normalizeTikTokUrl_rewritesPhotoModeToVideoUrl() {
        val raw = "https://www.tiktok.com/@spl6448/photo/7663506159994981640?_r=1"
        assertTrue(DownloadConfigBuilder.isTikTokPhotoUrl(raw))
        assertEquals(
            "https://www.tiktok.com/@spl6448/video/7663506159994981640?_r=1",
            DownloadConfigBuilder.normalizeTikTokUrl(raw)
        )
        assertFalse(DownloadConfigBuilder.isTikTokPhotoUrl("https://www.tiktok.com/@tiktok/video/7714103616696667423"))
    }

    @Test
    fun detectPlatform_identifiesAllSupportedPlatforms() {
        assertEquals("youtube", DownloadConfigBuilder.detectPlatform("https://youtu.be/abc123"))
        assertEquals("tiktok", DownloadConfigBuilder.detectPlatform("https://vt.tiktok.com/ZSj123"))
        assertEquals("douyin", DownloadConfigBuilder.detectPlatform("https://www.douyin.com/video/123"))
        assertEquals("facebook", DownloadConfigBuilder.detectPlatform("https://fb.watch/xyz"))
        assertEquals("instagram", DownloadConfigBuilder.detectPlatform("https://www.instagram.com/reel/C8abc/"))
        assertEquals("threads", DownloadConfigBuilder.detectPlatform("https://www.threads.net/@user/post/123"))
        assertEquals("twitter", DownloadConfigBuilder.detectPlatform("https://x.com/user/status/123"))
        assertEquals("hls", DownloadConfigBuilder.detectPlatform("https://cdn.example.com/live/master.m3u8"))
    }

    @Test
    fun normalizeOptionsForPlatform_enforcesOriginalOnlyOnSocialAndKeepsDualSubsOnYouTube() {
        val base = DownloadConfigBuilder.DownloadOptions(
            url = "https://vt.tiktok.com/ZSj123/",
            quality = "max",
            mode = "mp4",
            audioTrack = "dual_vi_en",
            subtitleMode = "embed_vi_en"
        )
        val socialNorm = DownloadConfigBuilder.normalizeOptionsForPlatform("tiktok", base)
        assertEquals("auto", socialNorm.audioTrack)
        assertEquals("off", socialNorm.subtitleMode)

        val ytNorm = DownloadConfigBuilder.normalizeOptionsForPlatform("youtube", base)
        assertEquals("dual_vi_en", ytNorm.audioTrack)
        assertEquals("embed_vi_en", ytNorm.subtitleMode)
    }

    @Test
    fun shouldUseAria2_disablesForSocialAndEnablesForYouTube() {
        assertTrue(DownloadConfigBuilder.shouldUseAria2("youtube", true))
        assertTrue(DownloadConfigBuilder.shouldUseAria2("other", true))
        assertFalse(DownloadConfigBuilder.shouldUseAria2("youtube", false))
        assertFalse(DownloadConfigBuilder.shouldUseAria2("tiktok", true))
        assertFalse(DownloadConfigBuilder.shouldUseAria2("douyin", true))
        assertFalse(DownloadConfigBuilder.shouldUseAria2("facebook", true))
        assertFalse(DownloadConfigBuilder.shouldUseAria2("instagram", true))
        assertFalse(DownloadConfigBuilder.shouldUseAria2("threads", true))
        assertFalse(DownloadConfigBuilder.shouldUseAria2("twitter", true))
        assertFalse(DownloadConfigBuilder.shouldUseAria2("hls", true))
    }

    @Test
    fun buildFormatSelector_tiktokNeverMergesMusicTrackAndKeepsOriginalVoiceover() {
        val ttFmt = DownloadConfigBuilder.buildFormatSelector("tiktok", "max", "mp4", "auto")
        assertTrue(ttFmt.startsWith("b[vcodec!=none][acodec!=none]"))
        assertFalse("TikTok must NEVER use +ba (music.playUrl overwrites creator voice!)", ttFmt.contains("+ba"))
        assertTrue(ttFmt.contains("watermark"))
        assertTrue(ttFmt.contains("bytevc2"))

        val ttMp3Fmt = DownloadConfigBuilder.buildFormatSelector("tiktok", "320k", "mp3", "auto")
        assertTrue("TikTok MP3 must extract from muxed voiceover stream, NEVER bestaudio!", ttMp3Fmt.startsWith("b[vcodec!=none][acodec!=none]"))
        assertFalse(ttMp3Fmt.contains("bestaudio"))

        val ttSort = DownloadConfigBuilder.buildFormatSort("tiktok", "max", "mp4")!!
        assertTrue(ttSort.startsWith("res:2160"))
        assertFalse("TikTok sort must not put ie_pref before res (720p play beats 1080p bitrateInfo)", ttSort.startsWith("ie_pref"))
    }

    @Test
    fun buildFormatSelector_facebookAndInstagramNeverOverwriteMuxedAudio() {
        val fbFmt = DownloadConfigBuilder.buildFormatSelector("facebook", "max", "mp4", "auto")
        assertTrue(fbFmt.contains("bv[acodec=none]"))
        assertTrue(fbFmt.contains("b[format_id=hd][acodec!=?none]"))
        assertFalse(fbFmt.contains("bv*"))

        val igFmt = DownloadConfigBuilder.buildFormatSelector("instagram", "max", "mp4", "auto")
        assertTrue(igFmt.startsWith("bv[acodec=none]+ba[vcodec=none]"))
        assertFalse(igFmt.contains("bv*"))

        val igSort = DownloadConfigBuilder.buildFormatSort("instagram", "max", "mp4")!!
        assertTrue("IG/FB sort must prioritize res before ie_pref so 1080p beats 720p", igSort.startsWith("res:2160"))
    }

    @Test
    fun buildFormatSelector_youtubeMrBeastDualAudioExcludesDrcAndDescriptive() {
        val dualFmt = DownloadConfigBuilder.buildFormatSelector("youtube", "max", "mp4", "dual_vi_en")
        assertTrue(dualFmt.startsWith("bv*[vcodec!^=av01][format_id!=18]+"))
        assertTrue(dualFmt.contains("[language^=vi]"))
        assertTrue(dualFmt.contains("[language^=en][format_note*=original]"))
        assertTrue(dualFmt.contains("[abr>=96]"))
        assertTrue(dualFmt.contains("[format_note!*=?DRC]"))
        assertTrue(dualFmt.contains("[format_note!*=?descriptive]"))
        assertTrue(DownloadConfigBuilder.isDualAudioRequested("youtube", "mp4", "dual_vi_en"))
        assertFalse(DownloadConfigBuilder.isDualAudioRequested("tiktok", "mp4", "dual_vi_en"))

        val ytSort = DownloadConfigBuilder.buildFormatSort("youtube", "max", "mp4")!!
        assertTrue(ytSort.contains("vcodec:h264"))
        assertFalse(ytSort.contains("ext:mp4:m4a"))

        val mp3Orig = DownloadConfigBuilder.buildFormatSelector("youtube", "320k", "mp3", "auto")
        assertTrue(mp3Orig.contains("[format_note*=original]"))
        assertTrue(mp3Orig.endsWith("bestaudio/best"))
    }

    @Test
    fun parseProgressLine_parsesBothAria2cAndYtDlpFormats() {
        val aria = DownloadConfigBuilder.parseProgressLine("[#2089b0 45MiB/120MiB(37%) CN:16 DL:24.5MiB ETA:3s]")
        assertEquals(37, aria.pct)
        assertEquals("24.5MiB/s", aria.speed)
        assertEquals("45MiB/120MiB", aria.size)
        assertEquals("ETA: 3s", aria.eta)

        val yt = DownloadConfigBuilder.parseProgressLine("[download]  62.4% of ~  210.50MiB at   18.40MiB/s ETA 00:04")
        assertEquals(62, yt.pct)
        assertEquals("18.40MiB/s", yt.speed)
        assertEquals("210.50MiB", yt.size)
    }

    @Test
    fun deduplicateSrt_removesMrBeastDuplicateTimedtextCues() {
        val raw = """
            1
            00:00:00,000 --> 00:00:04,350
             We're on a MISSION to give two MILLION people

            2
            00:00:00,000 --> 00:00:04,350
             We're on a MISSION to give two MILLION people

            3
            00:00:04,801 --> 00:00:07,133
             WOOoOOooO!

            4
            00:00:04,801 --> 00:00:07,133
             WOOoOOooO!
        """.trimIndent()
        val clean = DownloadConfigBuilder.deduplicateSrt(raw)
        val blocks = clean.trim().split(Regex("\\n{2,}"))
        assertEquals(2, blocks.size)
        assertTrue(blocks[0].startsWith("1\n00:00:00,000 --> 00:00:04,350\nWe're on a MISSION"))
        assertTrue(blocks[1].startsWith("2\n00:00:04,801 --> 00:00:07,133\nWOOoOOooO!"))
    }

    @Test
    fun collectFinishedMedia_filtersOutUnmergedDashFragmentsAndPartFiles() {
        val dir = createTempDirectory("pv_test_").toFile()
        try {
            File(dir, "video.f137.mp4").writeBytes(ByteArray(5000))
            File(dir, "video.f140-15.m4a").writeBytes(ByteArray(2000))
            File(dir, "video.mp4.part").writeBytes(ByteArray(8000))
            File(dir, "video.mp4").writeBytes(ByteArray(4000))

            val collected = DownloadConfigBuilder.collectFinishedMedia(dir, "mp4")
            assertEquals(1, collected.size)
            assertEquals("video.mp4", collected.first().name)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun collectAudioFallback_handlesTikTokPhotoModeAudioAndImage() {
        val dir = createTempDirectory("pv_tt_photo_").toFile()
        try {
            File(dir, "TikTok video #7716179821478448392.mp3").writeBytes(ByteArray(12000))
            File(dir, "TikTok video #7716179821478448392.jpeg").writeBytes(ByteArray(8000))
            assertTrue(DownloadConfigBuilder.collectFinishedMedia(dir, "mp4").isEmpty())
            val aud = DownloadConfigBuilder.collectAudioFallback(dir)
            val imgs = DownloadConfigBuilder.collectImageFiles(dir)
            assertEquals(1, aud.size)
            assertEquals("TikTok video #7716179821478448392.mp3", aud.first().name)
            assertEquals(1, imgs.size)
            assertEquals("TikTok video #7716179821478448392.jpeg", imgs.first().name)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun cookiesManager_convertsCookieEditorJsonToNetscape() {
        val json = """[{"domain":".youtube.com","name":"SID","value":"abc123","path":"/","secure":true,"expirationDate":1893456000}]"""
        val out = CookiesManager.normalizeToNetscape(json)
        assertTrue(out.startsWith("# Netscape HTTP Cookie File"))
        assertTrue(out.contains(".youtube.com\tTRUE\t/\tTRUE\t1893456000\tSID\tabc123"))
    }

    @Test
    fun parseInstagramUrl_decodesHighlightShareUrlAndStoryMediaId() {
        val raw = "https://www.instagram.com/s/aGlnaGxpZ2h0OjE4MjE5Njk2MzU1MzYwODEz?story_media_id=4030925188029840797_70644495525&jplx=MWttMjRvenBzYzA2ZQ=="
        val parsed = DownloadConfigBuilder.parseInstagramUrl(raw)
        assertTrue(parsed.isStoryOrHighlight)
        assertEquals("18219696355360813", parsed.highlightId)
        assertEquals("4030925188029840797", parsed.storyMediaId)
        assertEquals("70644495525", parsed.userId)
        assertEquals("https://www.instagram.com/stories/highlights/18219696355360813/", parsed.normalizedUrl)
    }

    @Test
    fun parseInstagramUrl_convertsPostShortcodeToNumericMediaId() {
        assertEquals("4030925188029840797", DownloadConfigBuilder.instagramShortcodeToMediaId("DfwuRoMsX2d"))
        val post = DownloadConfigBuilder.parseInstagramUrl("https://www.instagram.com/p/DfwuRoMsX2d/")
        assertFalse(post.isStoryOrHighlight)
        assertEquals("DfwuRoMsX2d", post.shortcode)
        assertEquals("4030925188029840797", post.storyMediaId)
    }

    @Test
    fun shouldResolveRedirects_coversFacebookInstagramAndTikTokShareLinks() {
        assertTrue(DownloadConfigBuilder.shouldResolveRedirects("https://www.facebook.com/share/r/1A2B3C/"))
        assertTrue(DownloadConfigBuilder.shouldResolveRedirects("https://www.facebook.com/share/p/1A2B3C/"))
        assertTrue(DownloadConfigBuilder.shouldResolveRedirects("https://www.instagram.com/share/reel/abc/"))
        assertTrue(DownloadConfigBuilder.shouldResolveRedirects("https://vt.tiktok.com/ZSso1vJJF/"))
        assertTrue(DownloadConfigBuilder.shouldResolveRedirects("https://www.tiktok.com/t/ZP8abc/"))
        assertFalse(DownloadConfigBuilder.shouldResolveRedirects("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
    }

    @Test
    fun cookiesManager_mergesDomainCookiesWithoutClobberingOtherDomains() {
        val initial = "# Netscape HTTP Cookie File\n.youtube.com\tTRUE\t/\tTRUE\t1999999999\tSID\tyt_sid_1\n"
        val mergedIg = CookiesManager.mergeDomainCookiesRaw(initial, ".instagram.com", "sessionid=ig_tok_99; csrftoken=csrf_123")
        val mergedBoth = CookiesManager.mergeDomainCookiesRaw(mergedIg, ".facebook.com", "c_user=10001; xs=fb_xs_99")

        val ytMap = CookiesManager.parseCookiesMapForDomain(mergedBoth, "youtube.com")
        val igMap = CookiesManager.parseCookiesMapForDomain(mergedBoth, "instagram.com")
        val fbMap = CookiesManager.parseCookiesMapForDomain(mergedBoth, "facebook.com")

        assertEquals("yt_sid_1", ytMap["SID"])
        assertEquals("ig_tok_99", igMap["sessionid"])
        assertEquals("csrf_123", igMap["csrftoken"])
        assertEquals("10001", fbMap["c_user"])
        assertEquals("fb_xs_99", fbMap["xs"])
    }

    @Test
    fun parseInstagramUrl_extractsUsernameAndStoryIdForUserStories() {
        val storyWithId = DownloadConfigBuilder.parseInstagramUrl("https://www.instagram.com/stories/cristiano/3570766765028588805/?igsh=abc")
        assertTrue(storyWithId.isStoryOrHighlight)
        assertEquals("cristiano", storyWithId.username)
        assertEquals("3570766765028588805", storyWithId.storyMediaId)

        val storyUserOnly = DownloadConfigBuilder.parseInstagramUrl("https://www.instagram.com/stories/cristiano/")
        assertTrue(storyUserOnly.isStoryOrHighlight)
        assertEquals("cristiano", storyUserOnly.username)
        assertEquals(null, storyUserOnly.storyMediaId)
    }

    @Test
    fun cookiesManager_validatesRealNonEmptySessionCookiesAndRejectsDeletedOrEmpty() {
        assertFalse(CookiesManager.hasValidAuthCookie("instagram", "csrftoken=abc; sessionid=; mid=xyz"))
        assertFalse(CookiesManager.hasValidAuthCookie("instagram", "sessionid=deleted; mid=xyz"))
        assertTrue(CookiesManager.hasValidAuthCookie("instagram", "csrftoken=abc; sessionid=70644495525%3AAbCdEfGhIj1234%3A29; ds_user_id=70644495525"))

        assertFalse(CookiesManager.hasValidAuthCookie("facebook", "c_user=; xs=abcdefg"))
        assertFalse(CookiesManager.hasValidAuthCookie("facebook", "c_user=100012345; xs="))
        assertTrue(CookiesManager.hasValidAuthCookie("facebook", "c_user=1000123456789; xs=42%3AAbCdEf12345"))
    }

    @Test
    fun subtitleHelper_convertsVttToCleanSrtAndParsesCues() {
        val vtt = "WEBVTT\n\n00:00:01.000 --> 00:00:03.500\nHello world\n\n00:00:04.000 --> 00:00:06.000\nSecond line\n"
        val srt = SubtitleHelper.vttToSrt(vtt)
        assertTrue(srt.contains("00:00:01,000 --> 00:00:03,500"))
        assertTrue(srt.startsWith("1\n"))
        val cues = SubtitleHelper.parseSrtCues(srt)
        assertEquals(2, cues.size)
        assertEquals("Hello world", cues[0].text)
    }

    @Test
    fun youtubeFormatSelector_excludesBrokenFormat18() {
        val fmt = DownloadConfigBuilder.buildFormatSelector("youtube", "max", "mp4", "dual_vi_en")
        assertTrue(fmt.contains("[format_id!=18]"))
    }

    @Test
    fun parseFacebookStoryUrl_decodesBase64CardTokenAndBucketId() {
        val raw = "https://www.facebook.com/stories/221801962088844/UzpfSVNDOjE0OTU2MDY5MjYwMTI1MzI=/?bucket_count=9&source=story_tray"
        val fb = DownloadConfigBuilder.parseFacebookStoryUrl(raw)
        assertTrue(fb.isStory)
        assertEquals("221801962088844", fb.bucketId)
        assertEquals("UzpfSVNDOjE0OTU2MDY5MjYwMTI1MzI=", fb.rawCardToken)
        assertEquals("1495606926012532", fb.cardId)
        assertFalse(DownloadConfigBuilder.parseFacebookStoryUrl("https://www.facebook.com/reel/123456789/").isStory)
    }

    @Test
    fun parseInstagramUrl_handlesDirectHighlightFolderWithoutStoryMediaId() {
        val raw = "https://www.instagram.com/stories/highlights/18024004181728022/"
        val parsed = DownloadConfigBuilder.parseInstagramUrl(raw)
        assertTrue(parsed.isStoryOrHighlight)
        assertEquals("18024004181728022", parsed.highlightId)
        assertEquals(null, parsed.storyMediaId)
        assertEquals("https://www.instagram.com/stories/highlights/18024004181728022/", parsed.normalizedUrl)
    }

    @Test
    fun linkedinAndX_detectionRedirectsAndStatusParsing() {
        assertEquals("linkedin", DownloadConfigBuilder.detectPlatform("https://www.linkedin.com/posts/satyanadella_ai-activity-7123456789/"))
        assertEquals("linkedin", DownloadConfigBuilder.detectPlatform("https://www.linkedin.com/pulse/future-of-ai-2026/"))
        assertEquals("linkedin", DownloadConfigBuilder.detectPlatform("https://lnkd.in/eAbCdEf"))
        assertTrue(DownloadConfigBuilder.isSocialPlatform("linkedin"))
        assertFalse(DownloadConfigBuilder.shouldUseAria2("linkedin", true))
        assertTrue(DownloadConfigBuilder.shouldResolveRedirects("https://lnkd.in/eAbCdEf"))
        assertTrue(DownloadConfigBuilder.shouldResolveRedirects("https://t.co/xyz12345"))

        assertEquals("twitter", DownloadConfigBuilder.detectPlatform("https://x.com/SpaceX/status/1845442658397049011"))
        assertEquals("twitter", DownloadConfigBuilder.detectPlatform("https://fxtwitter.com/SpaceX/status/1845442658397049011"))
        val x1 = DownloadConfigBuilder.parseXStatusUrl("https://x.com/SpaceX/status/1845442658397049011?s=20")
        assertTrue(x1.isStatus)
        assertEquals("SpaceX", x1.username)
        assertEquals("1845442658397049011", x1.statusId)
        assertEquals("https://x.com/SpaceX/status/1845442658397049011", x1.url)

        val x2 = DownloadConfigBuilder.parseXStatusUrl("https://twitter.com/i/web/status/123456789012345")
        assertTrue(x2.isStatus)
        assertEquals("i", x2.username)
        assertEquals("123456789012345", x2.statusId)

        assertFalse(DownloadConfigBuilder.parseXStatusUrl("https://www.youtube.com/watch?v=mVLZ7y7o58M").isStatus)
    }

    @Test
    fun cookiesManager_validatesLinkedInAndXAuthCookies() {
        assertFalse(CookiesManager.hasValidAuthCookie("linkedin", "lang=v=2; li_at="))
        assertFalse(CookiesManager.hasValidAuthCookie("linkedin", "li_at=deleted"))
        assertTrue(CookiesManager.hasValidAuthCookie("linkedin", "JSESSIONID=ajax:123; li_at=AQEDATEST1234567890ABCDEF"))

        assertFalse(CookiesManager.hasValidAuthCookie("twitter", "ct0=abc123; auth_token="))
        assertTrue(CookiesManager.hasValidAuthCookie("twitter", "ct0=abc123; auth_token=9f8e7d6c5b4a3210fedcba"))
    }

    @Test
    fun youtubeAudioOnlyModes_respectOriginalVietnameseAndEnglishVoiceSelection() {
        val viMp3 = DownloadConfigBuilder.buildFormatSelector("youtube", "320k", "mp3", "vi")
        assertTrue(viMp3.contains("[language^=vi]"))
        assertTrue(viMp3.contains("[format_note!*=?DRC]"))

        val enM4a = DownloadConfigBuilder.buildFormatSelector("youtube", "best", "m4a", "en")
        assertTrue(enM4a.contains("[ext=m4a]"))
        assertTrue(enM4a.contains("[language^=en]"))

        val origFlac = DownloadConfigBuilder.buildFormatSelector("youtube", "lossless", "flac", "auto")
        assertTrue(origFlac.contains("[format_note*=original]"))
    }

    @Test
    fun userReportedIgStoryFbStoryAndTikTokUrls_parseCleanly() {
        val ig = DownloadConfigBuilder.parseInstagramUrl("https://www.instagram.com/stories/lior/4050502277684184764/")
        assertTrue(ig.isStoryOrHighlight)
        assertEquals("lior", ig.username)
        assertEquals("4050502277684184764", ig.storyMediaId)

        val fb = DownloadConfigBuilder.parseFacebookStoryUrl(
            "https://www.facebook.com/stories/117110294755100/UzpfSVNDOjExODcyNjgwNTY5ODA4OTI=/?view_single=false"
        )
        assertTrue(fb.isStory)
        assertEquals("117110294755100", fb.bucketId)
        assertEquals("1187268056980892", fb.cardId)

        assertEquals("tiktok", DownloadConfigBuilder.detectPlatform("https://www.tiktok.com/@_uajvay/video/7718403479227731252"))
    }

    @Test
    fun facebook2026VideoDelivery_extractsHdProgressiveAndEscapedDashManifest() {
        val fbStory = DownloadConfigBuilder.parseFacebookStoryUrl(
            "https://www.facebook.com/stories/110927164952760/UzpfSVNDOjE2ODQxMTA2NDAwMjE1NjA=/?view_single=1"
        )
        assertTrue(fbStory.isStory)
        assertEquals("110927164952760", fbStory.bucketId)
        assertEquals("1684110640021560", fbStory.cardId)

        val progressiveHtml = """
            {"story_card":"1684110640021560","videoDeliveryResponseResult":{"progressive_urls":[
              {"progressive_url":"https:\/\/video-hkg4-1.xx.fbcdn.net\/o1\/v\/t2\/f2\/m367\/sd.mp4","metadata":{"quality":"SD"}},
              {"progressive_url":"https:\/\/video-hkg4-1.xx.fbcdn.net\/o1\/v\/t2\/f2\/m367\/hd_1080.mp4","metadata":{"quality":"HD"}}
            ]}}
        """.trimIndent()
        val resProg = SocialMediaResolver.extractFacebookFromHtml(progressiveHtml, "1684110640021560")
        assertTrue(resProg != null && resProg.videoUrl == "https://video-hkg4-1.xx.fbcdn.net/o1/v/t2/f2/m367/hd_1080.mp4")

        val dashHtml = """
            {"story_card":"1684110640021560","dash_manifests":[{"manifest_xml":"\u003CMPD>\u003CRepresentation mimeType=\"video\/mp4\" bandwidth=\"2500000\">\u003CBaseURL>https:\/\/video.fbcdn.net\/v_hd.mp4\u003C\/BaseURL>\u003C\/Representation>\u003CRepresentation mimeType=\"audio\/mp4\" bandwidth=\"128000\">\u003CBaseURL>https:\/\/video.fbcdn.net\/a.m4a\u003C\/BaseURL>\u003C\/Representation>\u003C\/MPD>"}]}
        """.trimIndent()
        val resDash = SocialMediaResolver.extractFacebookFromHtml(dashHtml, "1684110640021560")
        assertTrue(resDash != null && resDash.dashVideoUrl == "https://video.fbcdn.net/v_hd.mp4")
        assertEquals("https://video.fbcdn.net/a.m4a", resDash?.dashAudioUrl)
    }

    @Test
    fun sanitizeWebViewUserAgent_stripsWvTokenAndUpgradesOldChrome() {
        val rawModernWv = "Mozilla/5.0 (Linux; Android 14; V2324A Build/UP1A.231005.007; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/134.0.6998.135 Mobile Safari/537.36"
        val cleaned = WebViewStealthHelper.sanitizeWebViewUserAgent(rawModernWv)
        assertFalse(cleaned.contains("; wv"))
        assertFalse(cleaned.contains("Version/4.0"))
        assertTrue(cleaned.contains("Chrome/134.0.6998.135"))
        assertEquals(
            "Mozilla/5.0 (Linux; Android 14; V2324A Build/UP1A.231005.007) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.6998.135 Mobile Safari/537.36",
            cleaned
        )

        val oldWv = "Mozilla/5.0 (Linux; Android 11; Redmi Note 10; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/95.0.4638.74 Mobile Safari/537.36"
        assertEquals(WebViewStealthHelper.FALLBACK_MOBILE_CHROME_UA, WebViewStealthHelper.sanitizeWebViewUserAgent(oldWv))
        assertEquals(WebViewStealthHelper.FALLBACK_MOBILE_CHROME_UA, WebViewStealthHelper.sanitizeWebViewUserAgent("   "))
    }

    @Test
    fun selectLoginUserAgentAndUrl_routesFacebookMobileAndDesktopProperly() {
        val rawWv = "Mozilla/5.0 (Linux; Android 14; Pixel 8; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/134.0.0.0 Mobile Safari/537.36"
        assertEquals(
            WebViewStealthHelper.FACEBOOK_IOS_MOBILE_UA,
            WebViewStealthHelper.selectLoginUserAgent("facebook", rawWv, desktopMode = false)
        )
        assertEquals("https://m.facebook.com/login/", WebViewStealthHelper.selectLoginUrl("facebook", desktopMode = false))

        assertEquals(
            WebViewStealthHelper.DESKTOP_CHROME_UA,
            WebViewStealthHelper.selectLoginUserAgent("facebook", rawWv, desktopMode = true)
        )
        assertEquals("https://www.facebook.com/login/", WebViewStealthHelper.selectLoginUrl("facebook", desktopMode = true))

        val igUa = WebViewStealthHelper.selectLoginUserAgent("instagram", rawWv, desktopMode = false)
        assertFalse(igUa.contains("; wv"))
        assertTrue(igUa.contains("Chrome/134.0.0.0"))
    }

    @Test
    fun isFacebookUnsupportedBrowserPage_detectsBlockedInterstitialWithoutFalsePositives() {
        assertTrue(
            WebViewStealthHelper.isFacebookUnsupportedBrowserPage(
                "https://m.facebook.com/login/",
                "Trình duyệt này không hỗ trợ Facebook. Để tiếp tục sử dụng Facebook, hãy tải ứng dụng Facebook Lite."
            )
        )
        assertTrue(
            WebViewStealthHelper.isFacebookUnsupportedBrowserPage(
                "https://m.facebook.com/login/",
                "This browser is not supported. Download Facebook Lite to continue."
            )
        )
        assertTrue(
            WebViewStealthHelper.isFacebookUnsupportedBrowserPage(
                "https://m.facebook.com/unsupportedbrowser/",
                ""
            )
        )
        // Normal Facebook login page has "Facebook Lite" in footer links — must NOT trigger false positive!
        assertFalse(
            WebViewStealthHelper.isFacebookUnsupportedBrowserPage(
                "https://m.facebook.com/login/",
                "Đăng nhập Facebook. Số di động hoặc email. Mật khẩu. Quên mật khẩu? Tiếng Việt · Messenger · Facebook Lite · Meta"
            )
        )
    }

    @Test
    fun facebookStory_multiCardBucketNeverDownloadsFirstStoryWhenSecondTargeted() {
        val target = DownloadConfigBuilder.parseFacebookStoryUrl(
            "https://www.facebook.com/stories/122099639096914225/UzpfSVNDOjExMzM3OTcxMzU5NTgzMTA=/?view_single=1"
        )
        assertTrue(target.isStory)
        assertEquals("1133797135958310", target.cardId)
        assertEquals("UzpfSVNDOjExMzM3OTcxMzU5NTgzMTA=", target.rawCardToken)

        // Case 1: <head> routeParams mentions target token first, edges[0] is Story #1 Video, edges[1] is Story #2 Video (within 6000 chars!)
        val multiVideoHtml = """
            <html><head><title>Story | Facebook</title>
            <script type="application/json">{"routeParams":{"next":"https:\/\/www.facebook.com\/stories\/122099639096914225\/UzpfSVNDOjExMzM3OTcxMzU5NTgzMTA=\/?view_single=1"}}</script>
            <script type="application/json">{
              "unified_stories": {
                "edges": [
                  {
                    "node": {
                      "id": "UzpfSVNDOjk5OTExMTIyMjMzMzQ0NA==",
                      "story_card_info": {"story_card_id": "999111222333444"},
                      "attachments": [{"media": {"videoDeliveryResponseResult": {"progressive_urls": [
                        {"progressive_url": "https:\/\/video.fbcdn.net\/story1_sd.mp4", "metadata": {"quality": "SD"}},
                        {"progressive_url": "https:\/\/video.fbcdn.net\/story1_hd.mp4", "metadata": {"quality": "HD"}}
                      ]}}}]
                    }
                  },
                  {
                    "node": {
                      "id": "UzpfSVNDOjExMzM3OTcxMzU5NTgzMTA=",
                      "attachments": [{"media": {"videoDeliveryResponseResult": {"progressive_urls": [
                        {"progressive_url": "https:\/\/video.fbcdn.net\/story2_target_sd.mp4", "metadata": {"quality": "SD"}},
                        {"progressive_url": "https:\/\/video.fbcdn.net\/story2_target_hd.mp4", "metadata": {"quality": "HD"}}
                      ]}}}]
                    }
                  }
                ]
              }
            }</script></head></html>
        """.trimIndent()
        val res2 = SocialMediaResolver.extractFacebookFromHtml(multiVideoHtml, target.cardId, target.rawCardToken)
        assertTrue(res2 != null)
        assertEquals("https://video.fbcdn.net/story2_target_hd.mp4", res2?.videoUrl)

        // Case 2: Story #1 is Video HD while target Story #2 is Photo + Music -> must return Photo + Music, NEVER Story #1 Video!
        val story1VidStory2PhotoHtml = """
            <html><head><script type="application/json">{
              "unified_stories": {
                "edges": [
                  {"node": {"id": "UzpfSVNDOjk5OTExMTIyMjMzMzQ0NA==", "attachments": [{"media": {"playable_url_quality_hd": "https:\/\/video.fbcdn.net\/story1_wrong_vid.mp4"}}]}},
                  {"node": {"id": "UzpfSVNDOjExMzM3OTcxMzU5NTgzMTA=", "attachments": [{"media": {"photo_image": {"uri": "https:\/\/scontent.fbcdn.net\/story2_photo.jpg"}}}], "music_attachment": {"audio_url": "https:\/\/cdn.fbcdn.net\/story2_song.m4a"}}}
                ]
              }
            }</script></head></html>
        """.trimIndent()
        val resPhoto = SocialMediaResolver.extractFacebookFromHtml(story1VidStory2PhotoHtml, target.cardId, target.rawCardToken)
        assertTrue(resPhoto != null)
        assertEquals(null, resPhoto?.videoUrl)
        assertEquals(listOf("https://scontent.fbcdn.net/story2_photo.jpg"), resPhoto?.imageUrls)
        assertEquals("https://cdn.fbcdn.net/story2_song.m4a", resPhoto?.audioUrl)

        // Case 3: Multi-story bucket SSR only contains Story #1 (target Story #2 not loaded yet) -> MUST return null so WebView Tier 2 handles it!
        val missingTargetHtml = """
            <html><head>
            <script type="application/json">{"routeParams":{"next":"https:\/\/www.facebook.com\/stories\/122099639096914225\/UzpfSVNDOjExMzM3OTcxMzU5NTgzMTA=\/?view_single=1"}}</script>
            <script type="application/json">{
              "unified_stories": {
                "edges": [
                  {"node": {"id": "UzpfSVNDOjk5OTExMTIyMjMzMzQ0NA==", "attachments": [{"media": {"playable_url_quality_hd": "https:\/\/video.fbcdn.net\/story1_only.mp4"}}]}},
                  {"node": {"id": "UzpfSVNDOjExMTIyMjMzMzQ0NDU1NQ=="}}
                ]
              }
            }</script></head></html>
        """.trimIndent()
        val resMissing = SocialMediaResolver.extractFacebookFromHtml(missingTargetHtml, target.cardId, target.rawCardToken)
        assertEquals(null, resMissing)

        // Case 4: Target Story #2 has SD progressive + 1080p DASH -> must choose 1080p DASH over SD!
        val sdVsDashHtml = """
            <script type="application/json">{
              "node": {
                "id": "UzpfSVNDOjExMzM3OTcxMzU5NTgzMTA=",
                "attachments": [{
                  "media": {
                    "videoDeliveryResponseResult": {
                      "progressive_urls": [{"progressive_url": "https:\/\/video.fbcdn.net\/target_480p_sd.mp4", "metadata": {"quality": "SD"}}],
                      "dash_manifests": [{"manifest_xml": "\u003CMPD>\u003CRepresentation mimeType=\"video\/mp4\" bandwidth=\"600000\">\u003CBaseURL>https:\/\/video.fbcdn.net\/dash_360.mp4\u003C\/BaseURL>\u003C\/Representation>\u003CRepresentation mimeType=\"video\/mp4\" bandwidth=\"4500000\">\u003CBaseURL>https:\/\/video.fbcdn.net\/dash_1080.mp4\u003C\/BaseURL>\u003C\/Representation>\u003CRepresentation mimeType=\"audio\/mp4\" bandwidth=\"128000\">\u003CBaseURL>https:\/\/video.fbcdn.net\/dash_audio.m4a\u003C\/BaseURL>\u003C\/Representation>\u003C\/MPD>"}]
                    }
                  }
                }]
              }
            }</script>
        """.trimIndent()
        val resDash = SocialMediaResolver.extractFacebookFromHtml(sdVsDashHtml, target.cardId, target.rawCardToken)
        assertTrue(resDash != null)
        assertEquals(null, resDash?.videoUrl)
        assertEquals("https://video.fbcdn.net/dash_1080.mp4", resDash?.dashVideoUrl)
        assertEquals("https://video.fbcdn.net/dash_audio.m4a", resDash?.dashAudioUrl)
    }

    @Test
    fun facebookStory_prefersFullHd1080DashOver720ProgressiveHd() {
        val html = """
            <script type="application/json">{
              "node": {
                "id": "UzpfSVNDOjExMzM3OTcxMzU5NTgzMTA=",
                "media": {"videoDeliveryResponseResult": {
                  "progressive_urls": [{"metadata": {"quality": "HD"}, "progressive_url": "https:\/\/video.fbcdn.net\/prog_720_hd.mp4"}],
                  "dash_manifests": [{"manifest_xml": "\u003CMPD>\u003CRepresentation mimeType=\"video\/mp4\" width=\"1080\" height=\"1920\" bandwidth=\"4800000\">\u003CBaseURL>https:\/\/video.fbcdn.net\/dash_1080x1920.mp4\u003C\/BaseURL>\u003C\/Representation>\u003CRepresentation mimeType=\"audio\/mp4\" bandwidth=\"128000\">\u003CBaseURL>https:\/\/video.fbcdn.net\/dash_aac.m4a\u003C\/BaseURL>\u003C\/Representation>\u003C\/MPD>"}]
                }}
              }
            }</script>
        """.trimIndent()
        val res = SocialMediaResolver.extractFacebookFromHtml(html, "1133797135958310", "UzpfSVNDOjExMzM3OTcxMzU5NTgzMTA=")
        assertTrue(res != null)
        assertEquals(null, res?.videoUrl)
        assertEquals("https://video.fbcdn.net/dash_1080x1920.mp4", res?.dashVideoUrl)
        assertEquals("https://video.fbcdn.net/dash_aac.m4a", res?.dashAudioUrl)

        // Low-bitrate 720p DASH must NOT outrank progressive HD
        val low = html.replace("width=\\\"1080\\\" height=\\\"1920\\\" bandwidth=\\\"4800000\\\"", "width=\\\"720\\\" height=\\\"1280\\\" bandwidth=\\\"1200000\\\"")
        val resLow = SocialMediaResolver.extractFacebookFromHtml(low, "1133797135958310", "UzpfSVNDOjExMzM3OTcxMzU5NTgzMTA=")
        assertEquals("https://video.fbcdn.net/prog_720_hd.mp4", resLow?.videoUrl)
    }

    @Test
    fun turboDownloader_helpersParseContentRangeAndPickStreamCount() {
        assertEquals(15728640L, SocialMediaResolver.parseContentRangeTotal("bytes 0-0/15728640"))
        assertEquals(-1L, SocialMediaResolver.parseContentRangeTotal("garbage"))
        assertEquals(-1L, SocialMediaResolver.parseContentRangeTotal(null))
        assertEquals(1, SocialMediaResolver.chooseParallelStreamCount(1L * 1024L * 1024L))
        assertEquals(6, SocialMediaResolver.chooseParallelStreamCount(2L * 1024L * 1024L))
        assertEquals(8, SocialMediaResolver.chooseParallelStreamCount(12L * 1024L * 1024L))
        assertEquals(12, SocialMediaResolver.chooseParallelStreamCount(50L * 1024L * 1024L))
    }

    @Test
    fun facebookReelHelpers_extractVideoIdAndCanonicalizeTrackingParams() {
        assertEquals(
            "2414082478966376",
            DownloadConfigBuilder.extractFacebookVideoId(
                "https://www.facebook.com/reel/2414082478966376?rdid=OLCIEBy7jaXNgoA4&share_url=https%3A%2F%2Fwww.facebook.com%2Fshare%2Fv%2F1F1cjUNGLh%2F"
            )
        )
        assertEquals(
            "987654321012345",
            DownloadConfigBuilder.extractFacebookVideoId("https://www.facebook.com/somepage/videos/987654321012345/")
        )
        assertEquals(
            "123456789012345",
            DownloadConfigBuilder.extractFacebookVideoId("https://www.facebook.com/watch/?v=123456789012345")
        )
        assertEquals(null, DownloadConfigBuilder.extractFacebookVideoId("https://www.facebook.com/share/v/1F1cjUNGLh/"))

        assertEquals(
            "https://www.facebook.com/reel/2414082478966376/",
            DownloadConfigBuilder.canonicalizeFacebookUrl(
                "https://www.facebook.com/reel/2414082478966376?rdid=OLCIEBy7jaXNgoA4&share_url=https%3A%2F%2Fwww.facebook.com%2Fshare%2Fv%2F1F1cjUNGLh%2F"
            )
        )
        val storyUrl = "https://www.facebook.com/stories/221801962088844/UzpfSVNDOjE0OTU2MDY5MjYwMTI1MzI=/?view_single=1"
        assertEquals(storyUrl, DownloadConfigBuilder.canonicalizeFacebookUrl(storyUrl))
    }

    @Test
    fun facebookReelHtml_scopesTargetIdOverHigherBitrateRecommendedReelAndDecodesViTitle() {
        val targetReelId = "2414082478966376"
        val multiReelHtml = """
            <html><head>
            <meta property="og:title" content="17&#xa0;tri&#x1ec7;u l&#x1b0;&#x1ee3;t xem | &#x110;&#xe2;y l&#xe0; video test" />
            </head><body>
            <script type="application/json">{
              "recommended_reels": [
                {
                  "video": {
                    "id": "6354259537960157",
                    "video_id": "6354259537960157",
                    "browser_native_hd_url": "https:\/\/video.fbcdn.net\/recommended_other_hd.mp4",
                    "videoDeliveryResponseResult": {
                      "dash_manifests": [{"manifest_xml": "\u003CMPD>\u003CRepresentation mimeType=\"video\/mp4\" width=\"1920\" height=\"1080\" bandwidth=\"16457323\">\u003CBaseURL>https:\/\/video.fbcdn.net\/recommended_other_16mbps.mp4\u003C\/BaseURL>\u003C\/Representation>\u003CRepresentation mimeType=\"audio\/mp4\" bandwidth=\"128000\">\u003CBaseURL>https:\/\/video.fbcdn.net\/recommended_other_audio.m4a\u003C\/BaseURL>\u003C\/Representation>\u003C\/MPD>"}]
                    }
                  }
                }
              ],
              "target_reel": {
                "video": {
                  "id": "$targetReelId",
                  "video_id": "$targetReelId",
                  "browser_native_hd_url": "https:\/\/video.fbcdn.net\/target_720p_prog.mp4",
                  "videoDeliveryResponseResult": {
                    "dash_manifests": [{"manifest_xml": "\u003CMPD>\u003CRepresentation mimeType=\"video\/mp4\" width=\"1280\" height=\"720\" bandwidth=\"1644947\">\u003CBaseURL>https:\/\/video.fbcdn.net\/target_720p.mp4\u003C\/BaseURL>\u003C\/Representation>\u003CRepresentation mimeType=\"video\/mp4\" width=\"1920\" height=\"1080\" bandwidth=\"2285651\">\u003CBaseURL>https:\/\/video.fbcdn.net\/target_1080p.mp4\u003C\/BaseURL>\u003C\/Representation>\u003CRepresentation mimeType=\"audio\/mp4\" bandwidth=\"70347\">\u003CBaseURL>https:\/\/video.fbcdn.net\/target_audio.m4a\u003C\/BaseURL>\u003C\/Representation>\u003C\/MPD>"}]
                  }
                }
              }
            }</script>
            </body></html>
        """.trimIndent()

        val resolved = SocialMediaResolver.extractFacebookFromHtml(multiReelHtml, targetReelId, null, isStory = false)
        assertTrue(resolved != null)
        assertEquals("https://video.fbcdn.net/target_1080p.mp4", resolved?.dashVideoUrl)
        assertEquals("https://video.fbcdn.net/target_audio.m4a", resolved?.dashAudioUrl)
        assertEquals(null, resolved?.videoUrl)
        assertEquals("17 triệu lượt xem | Đây là video test", resolved?.title)
    }

    @Test
    fun computeCenterCropScale_preservesAspectRatioForPortraitAndLandscapeIntro() {
        val (px, py) = DownloadConfigBuilder.computeCenterCropScale(1080, 2400, 1080, 1920)
        assertEquals(1.25f, px, 0.001f)
        assertEquals(1.0f, py, 0.001f)

        val (lx, ly) = DownloadConfigBuilder.computeCenterCropScale(2400, 1080, 1920, 1080)
        assertEquals(1.0f, lx, 0.001f)
        assertEquals(1.25f, ly, 0.001f)

        val (ex, ey) = DownloadConfigBuilder.computeCenterCropScale(1080, 1920, 1080, 1920)
        assertEquals(1.0f, ex, 0.001f)
        assertEquals(1.0f, ey, 0.001f)

        val (zx, zy) = DownloadConfigBuilder.computeCenterCropScale(0, 1920, 1080, 1920)
        assertEquals(1.0f, zx, 0.001f)
        assertEquals(1.0f, zy, 0.001f)
    }
}

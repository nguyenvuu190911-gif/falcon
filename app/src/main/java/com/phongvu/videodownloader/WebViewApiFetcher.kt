package com.phongvu.videodownloader

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Chromium-Native Same-Origin Fetcher (v6.3.5).
 * Executes Instagram `/api/v1/...` requests directly inside Android's real Chromium WebView
 * on the `https://www.instagram.com` origin, automatically carrying:
 *  - Real Chrome TLS/HTTP2 fingerprint (immune to JA3/JA4 blocking)
 *  - Real live WebView CookieJar (including HttpOnly `sessionid`)
 *  - Real `sessionStorage['www-claim-v2']` header
 */
object WebViewApiFetcher {

    private const val TAG = "WebViewApiFetcher"

    @SuppressLint("SetJavaScriptEnabled")
    fun fetchInstagramJson(
        context: Context,
        apiPath: String,
        csrfToken: String = "",
        timeoutSec: Long = 16L
    ): Pair<Int, JSONObject?> {
        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<Pair<Int, JSONObject?>>(0 to null)
        val finished = AtomicBoolean(false)
        val webViewRef = AtomicReference<WebView?>(null)
        val mainHandler = Handler(Looper.getMainLooper())

        fun finishOnce(code: Int, json: JSONObject?) {
            if (finished.compareAndSet(false, true)) {
                resultRef.set(code to json)
                mainHandler.post {
                    try {
                        webViewRef.getAndSet(null)?.apply {
                            stopLoading()
                            destroy()
                        }
                    } catch (_: Exception) {
                    }
                }
                latch.countDown()
            }
        }

        mainHandler.post {
            try {
                val wv = WebView(context.applicationContext)
                webViewRef.set(wv)
                WebViewStealthHelper.suppressRequestedWith(wv)
                wv.settings.javaScriptEnabled = true
                wv.settings.domStorageEnabled = true
                wv.settings.userAgentString = WebViewStealthHelper.sanitizeWebViewUserAgent(wv.settings.userAgentString)
                val cm = CookieManager.getInstance()
                cm.setAcceptCookie(true)
                val existingIg = cm.getCookie("https://www.instagram.com").orEmpty()
                if (!CookiesManager.hasValidAuthCookie("instagram", existingIg)) {
                    for ((k, v) in CookiesManager.getCookiesMapForDomain(context, "instagram.com")) {
                        cm.setCookie("https://www.instagram.com", "$k=$v; domain=.instagram.com; path=/; Secure")
                    }
                    cm.flush()
                }
                cm.setAcceptThirdPartyCookies(wv, true)

                val bridge = object {
                    @JavascriptInterface
                    fun onResult(status: Int, body: String) {
                        try {
                            val trimmed = body.trim()
                            if (status in 200..299 && trimmed.startsWith("{")) {
                                val obj = JSONObject(trimmed)
                                if (obj.optBoolean("require_login", false)) {
                                    finishOnce(401, null)
                                } else {
                                    finishOnce(status, obj)
                                }
                            } else {
                                finishOnce(if (status == 0) 0 else status, null)
                            }
                        } catch (_: Exception) {
                            finishOnce(status, null)
                        }
                    }
                }
                wv.addJavascriptInterface(bridge, "PvFetchBridge")

                val invoked = AtomicBoolean(false)
                wv.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        if (!invoked.compareAndSet(false, true)) return
                        val quotedPath = JSONObject.quote(apiPath)
                        val quotedCsrf = JSONObject.quote(csrfToken)
                        val js = """
                            (function() {
                              try {
                                var csrf = $quotedCsrf;
                                if (!csrf) {
                                  var m = document.cookie.match(/(?:^|;\s*)csrftoken=([^;]+)/);
                                  if (m) csrf = decodeURIComponent(m[1]);
                                }
                                var claim = '0';
                                try { claim = sessionStorage.getItem('www-claim-v2') || '0'; } catch(e) {}
                                var hdrs = {
                                  'X-IG-App-ID': '936619743392459',
                                  'X-ASBD-ID': '359341',
                                  'X-IG-WWW-Claim': claim,
                                  'X-Requested-With': 'XMLHttpRequest',
                                  'Accept': '*/*'
                                };
                                if (csrf) hdrs['X-CSRFToken'] = csrf;
                                fetch($quotedPath, {
                                  method: 'GET',
                                  credentials: 'include',
                                  headers: hdrs
                                }).then(function(r) {
                                  var st = r.status;
                                  return r.text().then(function(t) {
                                    PvFetchBridge.onResult(st, t || '');
                                  });
                                }).catch(function(err) {
                                  PvFetchBridge.onResult(0, String(err));
                                });
                              } catch (ex) {
                                PvFetchBridge.onResult(0, String(ex));
                              }
                            })();
                        """.trimIndent()
                        view?.evaluateJavascript(js, null)
                    }
                }
                // Load tiny same-origin endpoint on www.instagram.com so fetch() runs cleanly in IG's origin!
                wv.loadUrl("https://www.instagram.com/robots.txt")
            } catch (e: Exception) {
                Log.w(TAG, "WebView fetch init error: ${e.message}")
                finishOnce(0, null)
            }
        }

        try {
            latch.await(timeoutSec, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
        }
        if (!finished.get()) {
            finishOnce(0, null)
        }
        return resultRef.get()
    }

    /**
     * Loads a Facebook Story/Post URL inside a hidden Chromium WebView (carrying live FB cookies & TLS),
     * intercepts Comet Relay GraphQL responses AND hydrated DOM `<video>` / HD `<img>` elements to extract
     * Best Quality HD Video OR HD Photo + Original Music for Facebook Stories!
     */
    @SuppressLint("SetJavaScriptEnabled")
    fun fetchFacebookStoryMedia(
        context: Context,
        storyUrl: String,
        targetCardId: String? = null,
        rawCardToken: String? = null,
        timeoutSec: Long = 24L
    ): JSONObject? {
        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<JSONObject?>(null)
        val finished = AtomicBoolean(false)
        val webViewRef = AtomicReference<WebView?>(null)
        val mainHandler = Handler(Looper.getMainLooper())
        val switchedToMobile = AtomicBoolean(false)
        val resourceVideoRef = AtomicReference<String?>(null)
        val resourceAudioRef = AtomicReference<String?>(null)

        fun finishOnce(obj: JSONObject?) {
            if (finished.compareAndSet(false, true)) {
                resultRef.set(obj)
                mainHandler.post {
                    try {
                        webViewRef.getAndSet(null)?.apply {
                            stopLoading()
                            removeJavascriptInterface("PvFbBridge")
                            destroy()
                        }
                    } catch (_: Exception) {
                    }
                }
                latch.countDown()
            }
        }

        mainHandler.post {
            try {
                val cm = CookieManager.getInstance()
                cm.setAcceptCookie(true)
                val liveWebCookies = listOf("https://www.facebook.com", "https://m.facebook.com")
                    .mapNotNull { cm.getCookie(it) }.joinToString("; ")
                if (!CookiesManager.hasValidAuthCookie("facebook", liveWebCookies)) {
                    for ((k, v) in CookiesManager.getCookiesMapForDomain(context, "facebook.com")) {
                        cm.setCookie("https://www.facebook.com", "$k=$v; domain=.facebook.com; path=/; Secure")
                        cm.setCookie("https://m.facebook.com", "$k=$v; domain=.facebook.com; path=/; Secure")
                    }
                    cm.flush()
                }

                val wv = WebView(context.applicationContext)
                webViewRef.set(wv)
                WebViewStealthHelper.suppressRequestedWith(wv)
                wv.settings.javaScriptEnabled = true
                wv.settings.domStorageEnabled = true
                wv.settings.useWideViewPort = true
                wv.settings.loadWithOverviewMode = true
                wv.settings.mediaPlaybackRequiresUserGesture = false
                // Give offscreen WebView a real viewport (1280x900) so Comet React IntersectionObserver mounts the Story <video>!
                wv.measure(
                    android.view.View.MeasureSpec.makeMeasureSpec(1280, android.view.View.MeasureSpec.EXACTLY),
                    android.view.View.MeasureSpec.makeMeasureSpec(900, android.view.View.MeasureSpec.EXACTLY)
                )
                wv.layout(0, 0, 1280, 900)

                val desktopUa = WebViewStealthHelper.DESKTOP_CHROME_UA
                val mobileUa = WebViewStealthHelper.FACEBOOK_IOS_MOBILE_UA
                wv.settings.userAgentString = desktopUa
                cm.setAcceptThirdPartyCookies(wv, true)

                val targetIdsList = SocialMediaResolver.buildFacebookTargetIdList(targetCardId, rawCardToken)
                val targetIdsJson = JSONArray(targetIdsList).toString()

                fun isWebViewLoggedIn(): Boolean {
                    val cur = listOf("https://www.facebook.com", "https://m.facebook.com", "https://facebook.com")
                        .mapNotNull { cm.getCookie(it) }.joinToString("; ")
                    return CookiesManager.hasValidAuthCookie("facebook", cur)
                }

                val desktopStoryUrl = storyUrl
                    .replace("https://m.facebook.com/", "https://www.facebook.com/", ignoreCase = true)
                    .replace("https://mbasic.facebook.com/", "https://www.facebook.com/", ignoreCase = true)
                val mobileStoryUrl = desktopStoryUrl
                    .replace("https://www.facebook.com/", "https://m.facebook.com/", ignoreCase = true)
                    .replace("https://web.facebook.com/", "https://m.facebook.com/", ignoreCase = true)

                fun switchToMobilePhase(view: WebView?) {
                    if (view == null || !switchedToMobile.compareAndSet(false, true)) return
                    mainHandler.post {
                        try {
                            view.stopLoading()
                            view.settings.userAgentString = mobileUa
                            view.measure(
                                android.view.View.MeasureSpec.makeMeasureSpec(412, android.view.View.MeasureSpec.EXACTLY),
                                android.view.View.MeasureSpec.makeMeasureSpec(915, android.view.View.MeasureSpec.EXACTLY)
                            )
                            view.layout(0, 0, 412, 915)
                            view.loadUrl(mobileStoryUrl, WebViewStealthHelper.STEALTH_HEADERS)
                        } catch (_: Exception) {
                        }
                    }
                }

                val bridge = object {
                    @JavascriptInterface
                    fun onMediaCaptured(jsonStr: String) {
                        try {
                            val obj = JSONObject(jsonStr)
                            if (obj.optBoolean("loginWall", false)) {
                                if (isWebViewLoggedIn() && !switchedToMobile.get()) {
                                    switchToMobilePhase(webViewRef.get())
                                    return
                                }
                                obj.put("sessionDead", !isWebViewLoggedIn())
                                finishOnce(obj)
                                return
                            }
                            var hasVid = obj.optString("videoUrl", "").startsWith("http")
                            val hasDash = obj.optString("dashVideoUrl", "").startsWith("http")
                            val hasImg = (obj.optJSONArray("imageUrls")?.length() ?: 0) > 0
                            // Resource-sniffed MP4 is a LAST-RESORT fallback only: never let a preloaded Story #1 stream
                            // override an exact DASH / Photo capture of the targeted Story card!
                            if (!hasVid && !hasDash && !hasImg) {
                                resourceVideoRef.get()?.let {
                                    obj.put("videoUrl", it)
                                    hasVid = true
                                }
                            }
                            if (hasVid && obj.optString("audioUrl", "").isBlank() && obj.optString("dashAudioUrl", "").isBlank()) {
                                resourceAudioRef.get()?.let { obj.put("audioUrl", it) }
                            }
                            if (hasVid || hasDash || hasImg) {
                                finishOnce(obj)
                            } else if (obj.optBoolean("phaseTimeout", false) && !switchedToMobile.get()) {
                                switchToMobilePhase(webViewRef.get())
                            }
                        } catch (_: Exception) {
                        }
                    }
                }
                wv.addJavascriptInterface(bridge, "PvFbBridge")

                val snifferJs = """
                    (function() {
                      if (window.__pvFbHooked) return;
                      window.__pvFbHooked = true;
                      var targetIds = $targetIdsJson;
                      var entityIdKeys = ['id', 'story_card_id', 'story_card', 'card_id', 'post_id', 'legacy_fbid', 'story_id', 'video_id', 'videoId', 'legacy_attachment_id'];
                      var best = { videoUrl: '', dashVideoUrl: '', dashAudioUrl: '', audioUrl: '', imageUrls: [], title: '' };
                      function unesc(s) {
                        return (s || '')
                          .replace(/\\\\\//g, '/')
                          .replace(/\\\//g, '/')
                          .replace(/\\"/g, '"')
                          .replace(/\\u0026/gi, '&')
                          .replace(/\\u003C/gi, '<')
                          .replace(/\\u003E/gi, '>')
                          .replace(/\\u0025/gi, '%')
                          .replace(/&amp;/g, '&');
                      }
                      function matchesTargetVal(v) {
                        if (v === null || v === undefined || typeof v === 'object') return false;
                        var s = String(v).trim();
                        if (!s) return false;
                        var trimmedEq = s.replace(/=+$/, '');
                        for (var i = 0; i < targetIds.length; i++) {
                          if (s === targetIds[i] || trimmedEq === targetIds[i]) return true;
                        }
                        return false;
                      }
                      function urlMatchesTarget(u) {
                        if (!targetIds.length) return true;
                        if (!u) return false;
                        for (var i = 0; i < targetIds.length; i++) {
                          if (u.indexOf(targetIds[i]) !== -1) return true;
                        }
                        return false;
                      }
                      function hasAnyTargetStr(s) {
                        if (!targetIds.length) return true;
                        for (var i = 0; i < targetIds.length; i++) {
                          if (s.indexOf(targetIds[i]) !== -1) return true;
                        }
                        return false;
                      }
                      function isMultiCardContainer(obj) {
                        if (!obj || typeof obj !== 'object' || Array.isArray(obj)) return false;
                        if (obj.unified_stories || obj.unified_stories_with_notes) return true;
                        if (Array.isArray(obj.edges) && obj.edges.length > 1) return true;
                        if (Array.isArray(obj.nodes) && obj.nodes.length > 1) return true;
                        return false;
                      }
                      function objMatchesTargetDepth(obj, depth) {
                        if (!obj || typeof obj !== 'object' || Array.isArray(obj) || isMultiCardContainer(obj)) return false;
                        for (var i = 0; i < entityIdKeys.length; i++) {
                          if (Object.prototype.hasOwnProperty.call(obj, entityIdKeys[i]) && matchesTargetVal(obj[entityIdKeys[i]])) {
                            return true;
                          }
                        }
                        if (depth <= 0) return false;
                        var keys = Object.keys(obj);
                        for (var k = 0; k < keys.length; k++) {
                          var ch = obj[keys[k]];
                          if (ch && typeof ch === 'object' && !Array.isArray(ch) && objMatchesTargetDepth(ch, depth - 1)) {
                            return true;
                          }
                        }
                        return false;
                      }
                      function textHasMedia(s) {
                        if (!s || s.length < 30) return false;
                        return s.indexOf('progressive_url') !== -1 || s.indexOf('browser_native_hd_url') !== -1 ||
                          s.indexOf('browser_native_sd_url') !== -1 || s.indexOf('playable_url') !== -1 ||
                          s.indexOf('hd_src') !== -1 || s.indexOf('sd_src') !== -1 ||
                          s.indexOf('manifest_xml') !== -1 || s.indexOf('BaseURL') !== -1 ||
                          s.indexOf('photo_image') !== -1 || s.indexOf('full_width_image') !== -1 ||
                          s.indexOf('viewer_image') !== -1 || s.indexOf('progressive_download_url') !== -1 ||
                          s.indexOf('audio_url') !== -1 || (s.indexOf('"image"') !== -1 && s.indexOf('scontent') !== -1);
                      }
                      function collectTargetCards(node, out) {
                        if (!node || typeof node !== 'object') return;
                        if (Array.isArray(node)) {
                          for (var i = 0; i < node.length; i++) collectTargetCards(node[i], out);
                          return;
                        }
                        var before = out.length;
                        var keys = Object.keys(node);
                        for (var k = 0; k < keys.length; k++) {
                          var ch = node[keys[k]];
                          if (ch && typeof ch === 'object') collectTargetCards(ch, out);
                        }
                        if (out.length === before && !isMultiCardContainer(node) && objMatchesTargetDepth(node, 2)) {
                          var ser = JSON.stringify(node);
                          if (textHasMedia(ser)) out.push(ser);
                        }
                      }
                      function findTargetChunksByBraces(txt) {
                        var out = [];
                        for (var i = 0; i < targetIds.length; i++) {
                          var tid = targetIds[i];
                          var esc = tid.replace(/[.*+?^${'$'}{}()|[\]\\]/g, '\\$&');
                          var re = new RegExp('"(?:id|story_card_id|story_card|card_id|post_id|legacy_fbid|story_id)"\\s*:\\s*"' + esc + '=?"', 'g');
                          var m;
                          while ((m = re.exec(txt)) !== null) {
                            var scanBack = function(from) {
                              var d = 0;
                              for (var j = from; j >= 0; j--) {
                                var c = txt[j];
                                if (c === '"' && (j === 0 || txt[j - 1] !== '\\')) {
                                  j--;
                                  while (j >= 0 && !(txt[j] === '"' && (j === 0 || txt[j - 1] !== '\\'))) j--;
                                } else if (c === '}') d++;
                                else if (c === '{') { if (d === 0) return j; d--; }
                              }
                              return -1;
                            };
                            var openIdx = scanBack(Math.max(0, m.index - 1));
                            for (var step = 0; step < 2 && openIdx >= 0; step++) {
                              var d2 = 0, inS = false, closeIdx = -1;
                              var lim = Math.min(txt.length, openIdx + 220000);
                              for (var p = openIdx; p < lim; p++) {
                                var ch = txt[p];
                                if (ch === '"' && (p === 0 || txt[p - 1] !== '\\')) inS = !inS;
                                else if (!inS) {
                                  if (ch === '{') d2++;
                                  else if (ch === '}') { d2--; if (d2 === 0) { closeIdx = p; break; } }
                                }
                              }
                              if (closeIdx > openIdx) {
                                var cand = txt.slice(openIdx, closeIdx + 1);
                                if (cand.indexOf('"edges":[') === -1 && cand.indexOf('"unified_stories"') === -1 && textHasMedia(cand)) {
                                  out.push(cand);
                                  break;
                                }
                              }
                              openIdx = openIdx > 0 ? scanBack(openIdx - 1) : -1;
                            }
                          }
                        }
                        return out;
                      }
                      function findMatchedCardChunks(rawTxt) {
                        var chunks = [];
                        if (!rawTxt || !hasAnyTargetStr(rawTxt)) return chunks;
                        var cleaned = rawTxt.replace(/^\s*for\s*\(;;\);/, '').trim();
                        var wholeParsed = false;
                        if (cleaned.length >= 20 && (cleaned[0] === '{' || cleaned[0] === '[')) {
                          try {
                            collectTargetCards(JSON.parse(cleaned), chunks);
                            wholeParsed = true;
                          } catch(e) {}
                        }
                        if (!wholeParsed && cleaned.indexOf('\n') !== -1) {
                          var lines = cleaned.split(/\n+/);
                          for (var i = 0; i < lines.length; i++) {
                            var ln = lines[i].replace(/^\s*for\s*\(;;\);/, '').trim();
                            if (ln.length < 20 || (ln[0] !== '{' && ln[0] !== '[')) continue;
                            if (!hasAnyTargetStr(ln)) continue;
                            try {
                              collectTargetCards(JSON.parse(ln), chunks);
                            } catch(e) {}
                          }
                        }
                        if (chunks.length === 0) {
                          chunks = findTargetChunksByBraces(rawTxt);
                        }
                        return chunks;
                      }
                      function scanDashXml(rawTxt) {
                        var txt = unesc(rawTxt);
                        var m = txt.match(/<Representation[^>]*mimeType=["']video\/[^"']+["'][^>]*>[\s\S]*?<BaseURL[^>]*>([^<]+)<\/BaseURL>/gi);
                        if (m && m.length > 0 && !best.dashVideoUrl) {
                          var bestBw = -1, bestUrl = '';
                          for (var i = 0; i < m.length; i++) {
                            var bwM = m[i].match(/bandwidth=["'](\d+)["']/i);
                            var bw = bwM ? parseInt(bwM[1], 10) : 0;
                            var uM = m[i].match(/<BaseURL[^>]*>([^<]+)<\/BaseURL>/i);
                            if (uM && uM[1] && bw >= bestBw) {
                              bestBw = bw;
                              bestUrl = unesc(uM[1]);
                            }
                          }
                          if (bestUrl.indexOf('http') === 0) best.dashVideoUrl = bestUrl;
                        }
                        var am = txt.match(/<Representation[^>]*mimeType=["']audio\/[^"']+["'][^>]*>[\s\S]*?<BaseURL[^>]*>([^<]+)<\/BaseURL>/i);
                        if (am && am[0] && !best.dashAudioUrl) {
                          var auM = am[0].match(/<BaseURL[^>]*>([^<]+)<\/BaseURL>/i);
                          if (auM && auM[1]) {
                            var au = unesc(auM[1]);
                            if (au.indexOf('http') === 0) best.dashAudioUrl = au;
                          }
                        }
                      }
                      function parseDashBest(rawTxt) {
                        var txt = unesc(rawTxt);
                        var reps = txt.match(/<Representation[^>]*mimeType=["']video\/[^"']+["'][^>]*>[\s\S]*?<BaseURL[^>]*>([^<]+)<\/BaseURL>/gi);
                        var res = { video: '', audio: '', bw: 0, dim: 0, full: false };
                        if (reps && reps.length > 0) {
                          var bestBw = -1;
                          for (var i = 0; i < reps.length; i++) {
                            var bwM = reps[i].match(/bandwidth=["'](\d+)["']/i);
                            var bw = bwM ? parseInt(bwM[1], 10) : 0;
                            var wM = reps[i].match(/\bwidth=["'](\d+)["']/i);
                            var hM = reps[i].match(/\bheight=["'](\d+)["']/i);
                            var w = wM ? parseInt(wM[1], 10) : 0;
                            var h = hM ? parseInt(hM[1], 10) : 0;
                            var dim = (w > 0 && h > 0) ? Math.min(w, h) : Math.max(w, h);
                            var uM = reps[i].match(/<BaseURL[^>]*>([^<]+)<\/BaseURL>/i);
                            if (uM && uM[1] && bw >= bestBw) {
                              bestBw = bw;
                              res.video = unesc(uM[1]);
                              res.bw = bw;
                              res.dim = dim;
                            }
                          }
                        }
                        var am = txt.match(/<Representation[^>]*mimeType=["']audio\/[^"']+["'][^>]*>[\s\S]*?<BaseURL[^>]*>([^<]+)<\/BaseURL>/i);
                        if (am && am[1]) res.audio = unesc(am[1]);
                        if (res.video.indexOf('http') !== 0) res.video = '';
                        if (res.audio.indexOf('http') !== 0) res.audio = '';
                        res.full = !!(res.video && res.audio && (res.dim >= 1080 || res.bw >= 2500000));
                        return res;
                      }
                      function enclosingProgItem(src, mStart, mEnd) {
                        var depth = 0, openPos = -1, minI = Math.max(0, mStart - 350);
                        for (var i = Math.max(0, mStart - 1); i >= minI; i--) {
                          var c = src[i];
                          if (c === '"' && (i === 0 || src[i - 1] !== '\\')) {
                            i--;
                            while (i >= minI && !(src[i] === '"' && (i === 0 || src[i - 1] !== '\\'))) i--;
                          } else if (c === '}') depth++;
                          else if (c === '{') { if (depth === 0) { openPos = i; break; } depth--; }
                        }
                        if (openPos >= 0) {
                          var d2 = 0, inS2 = false, maxJ = Math.min(src.length, openPos + 500);
                          for (var j = openPos; j < maxJ; j++) {
                            var ch = src[j];
                            if (ch === '"' && (j === 0 || src[j - 1] !== '\\')) inS2 = !inS2;
                            else if (!inS2) {
                              if (ch === '{') d2++;
                              else if (ch === '}') { d2--; if (d2 === 0) return src.slice(openPos, j + 1); }
                            }
                          }
                        }
                        return src.slice(Math.max(0, mStart - 140), Math.min(src.length, mEnd + 160));
                      }
                      function extractMediaFromChunk(chunk) {
                        // 1. Progressive HD FIRST (key-order independent)
                        var progRe = /"progressive_url"\s*:\s*"(https:[^"]+)"/g;
                        var m, sdUrl = '', hdUrl = '';
                        while ((m = progRe.exec(chunk)) !== null) {
                          var u = unesc(m[1]);
                          if (u.indexOf('http') !== 0) continue;
                          var itemBox = enclosingProgItem(chunk, m.index, m.index + m[0].length);
                          if (itemBox.indexOf('"HD"') !== -1 || itemBox.indexOf('"hd"') !== -1) {
                            if (!hdUrl) hdUrl = u;
                          } else {
                            if (!sdUrl) sdUrl = u;
                          }
                        }
                        var dashInfo = (chunk.indexOf('BaseURL') !== -1) ? parseDashBest(chunk) : null;
                        if (!best.videoUrl && !best.dashVideoUrl && dashInfo && dashInfo.full) {
                          best.dashVideoUrl = dashInfo.video;
                          best.dashAudioUrl = dashInfo.audio;
                        }
                        if (hdUrl && !best.videoUrl && !best.dashVideoUrl) best.videoUrl = hdUrl;
                        // 2. Classic HD patterns
                        var hdPats = [
                          /"browser_native_hd_url"\s*:\s*"(https:[^"]+)"/,
                          /"playable_url_quality_hd"\s*:\s*"(https:[^"]+)"/,
                          /"hd_src_no_ratelimit"\s*:\s*"(https:[^"]+)"/,
                          /"hd_src"\s*:\s*"(https:[^"]+)"/
                        ];
                        if (!best.videoUrl && !best.dashVideoUrl) {
                          for (var i = 0; i < hdPats.length; i++) {
                            var hm = chunk.match(hdPats[i]);
                            if (hm && hm[1]) {
                              var hu = unesc(hm[1]);
                              if (hu.indexOf('http') === 0) { best.videoUrl = hu; break; }
                            }
                          }
                        }
                        // 3. DASH Split (higher bitrate than SD progressive!)
                        if (!best.videoUrl && !best.dashVideoUrl && chunk.indexOf('BaseURL') !== -1) {
                          scanDashXml(chunk);
                        }
                        // 4. SD fallback (only if neither HD nor DASH video found)
                        if (!best.videoUrl && !best.dashVideoUrl) {
                          if (sdUrl) best.videoUrl = sdUrl;
                          else {
                            var sdPats = [
                              /"browser_native_sd_url"\s*:\s*"(https:[^"]+)"/,
                              /"playable_url"\s*:\s*"(https:[^"]+)"/,
                              /"sd_src_no_ratelimit"\s*:\s*"(https:[^"]+)"/,
                              /"sd_src"\s*:\s*"(https:[^"]+)"/,
                              /"base_url"\s*:\s*"(https:[^"']*video[^"]+)"/
                            ];
                            for (var j = 0; j < sdPats.length; j++) {
                              var sm = chunk.match(sdPats[j]);
                              if (sm && sm[1]) {
                                var su = unesc(sm[1]);
                                if (su.indexOf('http') === 0) { best.videoUrl = su; break; }
                              }
                            }
                          }
                        }
                        // 5. Audio + HD Photo
                        var aPats = [/"progressive_download_url"\s*:\s*"(https:[^"]+)"/, /"audio_url"\s*:\s*"(https:[^"]+)"/];
                        if (!best.audioUrl) {
                          for (var a = 0; a < aPats.length; a++) {
                            var am = chunk.match(aPats[a]);
                            if (am && am[1]) {
                              var au = unesc(am[1]);
                              if (au.indexOf('http') === 0) { best.audioUrl = au; break; }
                            }
                          }
                        }
                        if (!best.videoUrl && !best.dashVideoUrl) {
                          var iPats = [
                            /"photo_image"\s*:\s*\{"uri"\s*:\s*"(https:[^"]+)"/,
                            /"full_width_image"\s*:\s*\{"uri"\s*:\s*"(https:[^"]+)"/,
                            /"viewer_image"\s*:\s*\{"uri"\s*:\s*"(https:[^"]+)"/,
                            /"image"\s*:\s*\{"uri"\s*:\s*"(https:[^"']*scontent[^"]+)"/
                          ];
                          for (var k = 0; k < iPats.length; k++) {
                            var im = chunk.match(iPats[k]);
                            if (im && im[1]) {
                              var iu = unesc(im[1]);
                              if (iu.indexOf('http') === 0 && iu.indexOf('static.xx.fbcdn') === -1 && best.imageUrls.indexOf(iu) === -1) {
                                best.imageUrls.push(iu);
                                break;
                              }
                            }
                          }
                        }
                      }
                      function scanText(txt) {
                        if (!txt || txt.length < 40) return;
                        if (targetIds.length > 0) {
                          var scopedChunks = findMatchedCardChunks(txt);
                          if (scopedChunks.length === 0) return;
                          for (var c = 0; c < scopedChunks.length; c++) {
                            extractMediaFromChunk(scopedChunks[c]);
                          }
                        } else {
                          extractMediaFromChunk(txt);
                        }
                        if (best.videoUrl || (best.dashVideoUrl && best.dashAudioUrl)) {
                          best.title = (document.title || '').replace(' | Facebook', '').trim();
                          PvFbBridge.onMediaCaptured(JSON.stringify(best));
                        }
                      }
                      var origFetch = window.fetch;
                      if (origFetch) {
                        window.fetch = function() {
                          return origFetch.apply(this, arguments).then(function(resp) {
                            try {
                              var u = String(resp.url || '');
                              if (u.indexOf('graphql') !== -1 || u.indexOf('stories') !== -1 || u.indexOf('video') !== -1) {
                                resp.clone().text().then(scanText).catch(function(){});
                              }
                            } catch(e){}
                            return resp;
                          });
                        };
                      }
                      var origSend = XMLHttpRequest.prototype.send;
                      XMLHttpRequest.prototype.send = function() {
                        this.addEventListener('load', function() {
                          try {
                            if (this.responseText && this.responseText.length > 100) scanText(this.responseText);
                          } catch(e){}
                        });
                        return origSend.apply(this, arguments);
                      };
                      var ticks = 0;
                      var clickedView = false;
                      var timer = setInterval(function() {
                        ticks++;
                        try {
                          var pth = (location.pathname || '').toLowerCase();
                          if ((pth === '/login' || pth === '/login/' || pth.indexOf('/login.php') === 0) && pth.indexOf('save-device') === -1) {
                            clearInterval(timer);
                            PvFbBridge.onMediaCaptured(JSON.stringify({ loginWall: true }));
                            return;
                          }
                          if (!clickedView && ticks >= 1 && ticks <= 6) {
                            var btns = document.querySelectorAll('div[role="button"], button, a, span');
                            for (var b = 0; b < btns.length; b++) {
                              var bt = (btns[b].innerText || '').trim().toLowerCase();
                              if (bt === 'xem tin' || bt === 'view story' || bt === 'nhấp để xem tin' || bt === 'click to view story' || bt === 'xem câu chuyện' || bt.indexOf('view story') !== -1 || bt.indexOf('xem tin') !== -1) {
                                clickedView = true;
                                btns[b].click();
                                break;
                              }
                            }
                          }
                          var sjs = document.querySelectorAll('script[type="application/json"]');
                          for (var s = 0; s < sjs.length; s++) {
                            var st = sjs[s].textContent || '';
                            if (st.length > 200 && hasAnyTargetStr(st) && textHasMedia(st)) {
                              scanText(st);
                            }
                          }
                          if (ticks >= 9 && (targetIds.length === 0 || urlMatchesTarget(location.href))) {
                            if (!best.videoUrl && !best.dashVideoUrl) {
                              var vids = document.querySelectorAll('video');
                              var cx = (window.innerWidth || 412) / 2, cy = (window.innerHeight || 900) / 2;
                              var bestDist = 1e9, pickedSrc = '';
                              for (var v = 0; v < vids.length; v++) {
                                var src = vids[v].currentSrc || vids[v].src || '';
                                if (src.indexOf('https://') !== 0) continue;
                                var r = vids[v].getBoundingClientRect();
                                if (r.width >= 150 && r.height >= 200) {
                                  var d = Math.hypot((r.left + r.width / 2) - cx, (r.top + r.height / 2) - cy);
                                  if (d < bestDist) { bestDist = d; pickedSrc = src; }
                                } else if (!pickedSrc) {
                                  pickedSrc = src;
                                }
                              }
                              if (pickedSrc) best.videoUrl = pickedSrc;
                            }
                            if (!best.videoUrl && !best.dashVideoUrl && best.imageUrls.length === 0) {
                              var imgs = document.querySelectorAll('img[src*="scontent"]');
                              var maxArea = 0, topImg = '';
                              for (var p = 0; p < imgs.length; p++) {
                                var im = imgs[p];
                                var w = im.naturalWidth || im.width || 0;
                                var h = im.naturalHeight || im.height || 0;
                                if (w >= 300 && h >= 300 && (w * h) > maxArea) {
                                  maxArea = w * h;
                                  topImg = im.src;
                                }
                              }
                              if (topImg) best.imageUrls.push(topImg);
                            }
                          }
                          if (best.videoUrl || (best.dashVideoUrl && best.dashAudioUrl) || (ticks >= 9 && (best.dashVideoUrl || best.imageUrls.length > 0))) {
                            clearInterval(timer);
                            best.title = (document.title || '').replace(' | Facebook', '').trim();
                            PvFbBridge.onMediaCaptured(JSON.stringify(best));
                          } else if (ticks >= 14) {
                            clearInterval(timer);
                            best.phaseTimeout = true;
                            best.title = (document.title || '').replace(' | Facebook', '').trim();
                            PvFbBridge.onMediaCaptured(JSON.stringify(best));
                          }
                        } catch(e){}
                      }, 750);
                    })();
                """.trimIndent()

                wv.webViewClient = object : WebViewClient() {
                    override fun onLoadResource(view: WebView?, url: String?) {
                        super.onLoadResource(view, url)
                        val u = url ?: return
                        val curPage = try { view?.url.orEmpty() } catch (_: Exception) { "" }
                        val wrongStoryPage = targetIdsList.isNotEmpty() &&
                            curPage.contains("Uzpf", ignoreCase = true) &&
                            targetIdsList.none { curPage.contains(it) }
                        if (wrongStoryPage) return

                        val low = u.lowercase()
                        val isFbMediaHost = low.contains("fbcdn.net") || low.contains("scontent")
                        val isVideoLike = low.contains(".mp4") || low.contains("/o1/v/t2/") || low.contains("/v/t42.") || low.contains("/v/t39.25447")
                        if (isFbMediaHost && isVideoLike && !low.contains(".jpg") && !low.contains(".png") && !low.contains(".webp")) {
                            val cleanMp4 = u.replace(Regex("[&?]bytestart=\\d+"), "")
                                .replace(Regex("[&?]byteend=\\d+"), "")
                            if (low.contains("audio") || low.contains("dash_audio") || low.contains("mime=audio")) {
                                if (resourceAudioRef.get() == null) resourceAudioRef.set(cleanMp4)
                            } else {
                                if (resourceVideoRef.get() == null) resourceVideoRef.set(cleanMp4)
                            }
                        }
                    }

                    override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                        super.onPageStarted(view, url, favicon)
                        val low = url.orEmpty().lowercase()
                        if ((low.contains("/login.php") || low.contains("facebook.com/login")) && !low.contains("save-device")) {
                            if (isWebViewLoggedIn() && !switchedToMobile.get()) {
                                switchToMobilePhase(view)
                                return
                            }
                            finishOnce(JSONObject().put("loginWall", true).put("sessionDead", !isWebViewLoggedIn()))
                            return
                        }
                        view?.evaluateJavascript(snifferJs, null)
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        val low = url.orEmpty().lowercase()
                        if ((low.contains("/login.php") || low.contains("facebook.com/login")) && !low.contains("save-device")) {
                            if (isWebViewLoggedIn() && !switchedToMobile.get()) {
                                switchToMobilePhase(view)
                                return
                            }
                            finishOnce(JSONObject().put("loginWall", true).put("sessionDead", !isWebViewLoggedIn()))
                            return
                        }
                        view?.evaluateJavascript(snifferJs, null)
                    }
                }
                wv.loadUrl(desktopStoryUrl, WebViewStealthHelper.STEALTH_HEADERS)
            } catch (e: Exception) {
                Log.w(TAG, "WebView FB Story fetch error: ${e.message}")
                finishOnce(null)
            }
        }

        try {
            latch.await(timeoutSec, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
        }
        if (!finished.get()) {
            val capVid = resourceVideoRef.get()
            if (!capVid.isNullOrBlank()) {
                val fallbackObj = JSONObject().put("videoUrl", capVid)
                resourceAudioRef.get()?.let { fallbackObj.put("audioUrl", it) }
                finishOnce(fallbackObj)
            } else {
                finishOnce(null)
            }
        }
        return resultRef.get()
    }

    /**
     * Loads a LinkedIn Post / Video / Pulse Article in an offscreen Chromium WebView using real LinkedIn cookies,
     * intercepting `dms.licdn.com` MP4/HLS streams, `data-sources`, `application/ld+json`, HD `media.licdn.com` images,
     * and full clean article/news text.
     */
    @SuppressLint("SetJavaScriptEnabled")
    fun fetchLinkedInMedia(
        context: Context,
        postUrl: String,
        timeoutSec: Long = 16L
    ): JSONObject? {
        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<JSONObject?>(null)
        val finished = AtomicBoolean(false)
        val webViewRef = AtomicReference<WebView?>(null)
        val mainHandler = Handler(Looper.getMainLooper())

        fun finishOnce(obj: JSONObject?) {
            if (finished.compareAndSet(false, true)) {
                resultRef.set(obj)
                mainHandler.post {
                    try {
                        webViewRef.getAndSet(null)?.apply {
                            stopLoading()
                            removeJavascriptInterface("PvLiBridge")
                            destroy()
                        }
                    } catch (_: Exception) {
                    }
                }
                latch.countDown()
            }
        }

        mainHandler.post {
            try {
                val cm = CookieManager.getInstance()
                cm.setAcceptCookie(true)
                val savedCookies = CookiesManager.getCookiesMapForDomain(context, "linkedin.com")
                for ((k, v) in savedCookies) {
                    cm.setCookie("https://www.linkedin.com", "$k=$v; domain=.linkedin.com; path=/; Secure")
                }
                cm.flush()

                val wv = WebView(context.applicationContext)
                webViewRef.set(wv)
                WebViewStealthHelper.suppressRequestedWith(wv)
                wv.settings.javaScriptEnabled = true
                wv.settings.domStorageEnabled = true
                wv.settings.mediaPlaybackRequiresUserGesture = true
                wv.settings.loadsImagesAutomatically = false
                wv.settings.userAgentString = WebViewStealthHelper.DESKTOP_CHROME_UA
                cm.setAcceptThirdPartyCookies(wv, true)

                val bridge = object {
                    @JavascriptInterface
                    fun onMediaCaptured(jsonStr: String) {
                        try {
                            val obj = JSONObject(jsonStr)
                            if (obj.optBoolean("loginWall", false)) {
                                finishOnce(obj)
                                return
                            }
                            val hasVid = obj.optString("videoUrl", "").startsWith("http")
                            val hasHls = obj.optString("hlsUrl", "").startsWith("http")
                            val hasImg = (obj.optJSONArray("imageUrls")?.length() ?: 0) > 0
                            val hasArt = obj.optString("articleText", "").length >= 40
                            if (hasVid || hasHls || hasImg || hasArt) {
                                finishOnce(obj)
                            }
                        } catch (_: Exception) {
                        }
                    }
                }
                wv.addJavascriptInterface(bridge, "PvLiBridge")

                val snifferJs = """
                    (function() {
                      if (window.__pvLiHooked) return;
                      window.__pvLiHooked = true;
                      var best = { videoUrl: '', hlsUrl: '', imageUrls: [], title: '', articleText: '' };
                      var bestBitrate = -1;
                      function addImg(u) {
                        if (!u || u.indexOf('http') !== 0) return;
                        if (u.indexOf('profile-displayphoto') !== -1 || u.indexOf('company-logo') !== -1 || u.indexOf('shrink_100') !== -1 || u.indexOf('shrink_200') !== -1 || u.indexOf('static.licdn.com') !== -1) return;
                        if (best.imageUrls.indexOf(u) === -1 && best.imageUrls.length < 12) best.imageUrls.push(u);
                      }
                      function unesc(s) {
                        return (s || '').replace(/&amp;/g, '&').replace(/&quot;/g, '"').replace(/\\\//g, '/').replace(/\\u0026/g, '&');
                      }
                      function scanText(txt) {
                        if (!txt || txt.length < 30) return;
                        var mp4s = txt.match(/https:\/\/dms\.licdn\.com\/playlist\/vid\/[^"'\s<>\\]+\.mp4[^"'\s<>\\]*/gi);
                        if (mp4s && mp4s.length > 0 && !best.videoUrl) best.videoUrl = unesc(mp4s[0]);
                        var m3u8s = txt.match(/https:\/\/dms\.licdn\.com\/playlist\/vid\/[^"'\s<>\\]+\.m3u8[^"'\s<>\\]*/gi);
                        if (m3u8s && m3u8s.length > 0 && !best.hlsUrl) best.hlsUrl = unesc(m3u8s[0]);
                        var pM = txt.match(/"progressiveUrl"\s*:\s*"(https:[^"]+)"/i) || txt.match(/"src"\s*:\s*"(https:\/\/dms\.licdn\.com\/[^"]+)"/i);
                        if (pM && pM[1] && !best.videoUrl) {
                          var u = unesc(pM[1]);
                          if (u.indexOf('.m3u8') !== -1) best.hlsUrl = u; else best.videoUrl = u;
                        }
                      }
                      var origFetch = window.fetch;
                      if (origFetch) {
                        window.fetch = function() {
                          return origFetch.apply(this, arguments).then(function(resp) {
                            try {
                              var u = String(resp.url || '');
                              if (u.indexOf('voyager') !== -1 || u.indexOf('graphql') !== -1 || u.indexOf('dms.licdn') !== -1) {
                                resp.clone().text().then(scanText).catch(function(){});
                              }
                            } catch(e){}
                            return resp;
                          });
                        };
                      }
                      var ticks = 0;
                      var timer = setInterval(function() {
                        ticks++;
                        try {
                          var path = (location.pathname || '').toLowerCase();
                          if (path.indexOf('/login') === 0 || path.indexOf('/uas/login') === 0 || path.indexOf('/authwall') === 0) {
                            clearInterval(timer);
                            PvLiBridge.onMediaCaptured(JSON.stringify({ loginWall: true }));
                            return;
                          }
                          var vids = document.querySelectorAll('video');
                          for (var v = 0; v < vids.length; v++) {
                            var ds = vids[v].getAttribute('data-sources');
                            if (ds) {
                              try {
                                var arr = JSON.parse(ds);
                                for (var i = 0; i < arr.length; i++) {
                                  var s = arr[i].src || '';
                                  var br = parseInt(arr[i]['data-bitrate'] || arr[i].bitrate || '0', 10) || 0;
                                  if (s.indexOf('http') === 0) {
                                    if (s.indexOf('.m3u8') !== -1) { if (!best.hlsUrl) best.hlsUrl = s; }
                                    else if (br >= bestBitrate) { bestBitrate = br; best.videoUrl = s; }
                                  }
                                }
                              } catch(e){}
                            }
                            var curSrc = vids[v].currentSrc || vids[v].src || '';
                            if (curSrc.indexOf('https://') === 0 && !best.videoUrl) best.videoUrl = curSrc;
                          }
                          var ldNodes = document.querySelectorAll('script[type="application/ld+json"]');
                          for (var l = 0; l < ldNodes.length; l++) {
                            try {
                              var ld = JSON.parse(ldNodes[l].textContent || '{}');
                              if (ld.contentUrl && ld.contentUrl.indexOf('http') === 0 && !best.videoUrl) best.videoUrl = ld.contentUrl;
                              if (ld.headline && !best.title) best.title = ld.headline;
                              if (ld.articleBody && ld.articleBody.length > best.articleText.length) best.articleText = ld.articleBody;
                              if (ld.image) {
                                var iu = typeof ld.image === 'string' ? ld.image : (ld.image.url || '');
                                addImg(iu);
                              }
                            } catch(e){}
                          }
                          scanText(document.documentElement.innerHTML || '');
                          var imgs = document.querySelectorAll('img[src*="media.licdn.com/dms/image"]');
                          for (var p = 0; p < imgs.length; p++) {
                            var u = imgs[p].getAttribute('data-delayed-url') || imgs[p].src || '';
                            if (u.indexOf('feedshare') !== -1 || u.indexOf('article-cover') !== -1 || u.indexOf('article-inline') !== -1) {
                              addImg(u);
                            }
                          }
                          if (!best.articleText) {
                            var artEl = document.querySelector('.reader-article-content, .article-content__body, .update-components-text, .feed-shared-update-v2__description, article');
                            if (artEl && artEl.innerText && artEl.innerText.trim().length > 40) {
                              best.articleText = artEl.innerText.trim();
                            }
                          }
                          if (!best.title) {
                            best.title = (document.title || '').replace(/\s*\|\s*LinkedIn\s*$/i, '').trim();
                          }
                          if (best.videoUrl || (ticks >= 4 && (best.hlsUrl || best.imageUrls.length > 0 || best.articleText.length >= 40))) {
                            clearInterval(timer);
                            PvLiBridge.onMediaCaptured(JSON.stringify(best));
                          } else if (ticks >= 14) {
                            clearInterval(timer);
                            PvLiBridge.onMediaCaptured(JSON.stringify(best));
                          }
                        } catch(e){}
                      }, 750);
                    })();
                """.trimIndent()

                wv.webViewClient = object : WebViewClient() {
                    override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                        super.onPageStarted(view, url, favicon)
                        if (url != null && (url.contains("/authwall", true) || url.contains("/uas/login", true))) {
                            finishOnce(JSONObject().put("loginWall", true))
                            return
                        }
                        view?.evaluateJavascript(snifferJs, null)
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        if (url != null && (url.contains("/authwall", true) || url.contains("/uas/login", true))) {
                            finishOnce(JSONObject().put("loginWall", true))
                            return
                        }
                        view?.evaluateJavascript(snifferJs, null)
                    }
                }
                wv.loadUrl(postUrl)
            } catch (e: Exception) {
                Log.w(TAG, "WebView LinkedIn fetch error: ${e.message}")
                finishOnce(null)
            }
        }

        try {
            latch.await(timeoutSec, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
        }
        if (!finished.get()) {
            finishOnce(null)
        }
        return resultRef.get()
    }
}

package com.phongvu.videodownloader

import android.app.Application
import android.content.Context
import android.util.Log
import com.yausername.aria2c.Aria2c
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/**
 * Application entry point that initializes native on-device yt-dlp, FFmpeg, and Aria2c
 * off the main thread so the UI boots immediately with zero ANR.
 */
class PhongVuApp : Application() {

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        instance = this
        initNativeEnginesAsync()
    }

    private fun initNativeEnginesAsync() {
        appScope.launch {
            // Give the opening intro animation a clean CPU/I/O head start so playback never stutters.
            withTimeoutOrNull(2200L) {
                startupHeadStart.await()
            }
            val prevPriority = try {
                android.os.Process.getThreadPriority(android.os.Process.myTid())
            } catch (_: Exception) {
                android.os.Process.THREAD_PRIORITY_DEFAULT
            }
            try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            } catch (_: Exception) {
            }
            try {
                // Force-refresh stale 2025 yt-dlp extracted by older APK versions so R.raw.ytdlp (2026.12.06+) is unpacked immediately!
                try {
                    val prefs = getSharedPreferences("pv_engine_meta", Context.MODE_PRIVATE)
                    val unpackedVer = prefs.getString("bundled_ytdlp_ver", "") ?: ""
                    if (unpackedVer != BUNDLED_YTDLP_VERSION) {
                        val staleBin = File(noBackupFilesDir, "${YoutubeDL.baseName}/${YoutubeDL.ytdlpDirName}/${YoutubeDL.ytdlpBin}")
                        if (staleBin.exists()) {
                            staleBin.delete()
                            Log.i(TAG, "Removed stale yt-dlp binary before re-unpacking $BUNDLED_YTDLP_VERSION")
                        }
                    }
                    YoutubeDL.getInstance().init(this@PhongVuApp)
                    prefs.edit().putString("bundled_ytdlp_ver", BUNDLED_YTDLP_VERSION).apply()
                } catch (e: Exception) {
                    YoutubeDL.getInstance().init(this@PhongVuApp)
                    Log.w(TAG, "Bundled yt-dlp refresh note: ${e.message}")
                }
                try {
                    FFmpeg.getInstance().init(this@PhongVuApp)
                    ffmpegReady = true
                } catch (e: Exception) {
                    Log.w(TAG, "FFmpeg init warning: ${e.message}", e)
                }
                try {
                    Aria2c.getInstance().init(this@PhongVuApp)
                    aria2Ready = true
                } catch (e: Exception) {
                    Log.w(TAG, "Aria2c init warning: ${e.message}", e)
                }
                engineReady.complete(Result.success(Unit))
                Log.i(TAG, "Native engines ready (yt-dlp=${YoutubeDL.getInstance().version(this@PhongVuApp)}, ffmpeg=$ffmpegReady, aria2=$aria2Ready)")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to initialize native yt-dlp engine", e)
                engineReady.complete(Result.failure(e))
            } finally {
                try {
                    android.os.Process.setThreadPriority(prevPriority)
                } catch (_: Exception) {
                }
            }
        }
    }

    companion object {
        private const val TAG = "PhongVuApp"
        const val BUNDLED_YTDLP_VERSION = "2026.12.06.003813"

        private val startupHeadStart = CompletableDeferred<Unit>()

        fun releaseStartupGate() {
            startupHeadStart.complete(Unit)
        }

        @Volatile
        lateinit var instance: PhongVuApp
            private set

        val engineReady = CompletableDeferred<Result<Unit>>()

        @Volatile
        var ffmpegReady: Boolean = false
            private set

        @Volatile
        var aria2Ready: Boolean = false
            private set
    }
}

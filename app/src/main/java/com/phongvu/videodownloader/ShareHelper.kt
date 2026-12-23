package com.phongvu.videodownloader

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import android.widget.Toast

/**
 * Android Action Bar Sharing & Media Playback Helper.
 * Opens downloaded media directly in native player / Gallery, or sends to CapCut, TikTok, Zalo, Facebook.
 */
object ShareHelper {

    fun openMedia(context: Context, uri: Uri, mimeType: String = "video/mp4") {
        try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mimeType)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(Intent.createChooser(intent, "Mở bằng ứng dụng:"))
        } catch (e: Exception) {
            Toast.makeText(context, "Không thể mở file: ${e.localizedMessage}", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Opens video directly in a multi-track audio & mov_text subtitle player (VLC -> MX Player -> MPV -> Mi Video),
     * or falls back to Android's "Open with" chooser so users can switch VI <-> EN voice & subtitles in 1 tap.
     */
    fun openInMultiTrackPlayer(context: Context, uri: Uri, mimeType: String = "video/mp4") {
        try {
            val pm = context.packageManager
            for (pkg in PACKAGES_MULTI_TRACK_PLAYERS) {
                val direct = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, mimeType)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    setPackage(pkg)
                }
                if (pm.queryIntentActivities(direct, 0).isNotEmpty()) {
                    context.startActivity(direct)
                    return
                }
            }
            Toast.makeText(
                context,
                "Cài VLC (CH Play) hoặc chọn Mi Video để đổi giọng VI/EN & phụ đề!",
                Toast.LENGTH_LONG
            ).show()
            openMedia(context, uri, mimeType)
        } catch (e: Exception) {
            openMedia(context, uri, mimeType)
        }
    }

    fun openGallery(context: Context) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, MediaStore.Video.Media.EXTERNAL_CONTENT_URI).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (_: Exception) {
            try {
                val fallback = Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_APP_GALLERY)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(fallback)
            } catch (_: Exception) {
                Toast.makeText(context, "File đã lưu tại Movies/PhongVuDownloader & Music/PhongVuDownloader", Toast.LENGTH_LONG).show()
            }
        }
    }

    fun shareToApp(context: Context, uri: Uri, targetPackages: List<String> = emptyList(), mimeType: String = "video/mp4") {
        try {
            val pm = context.packageManager
            for (pkg in targetPackages) {
                val direct = Intent(Intent.ACTION_SEND).apply {
                    type = mimeType
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    setPackage(pkg)
                }
                if (pm.queryIntentActivities(direct, 0).isNotEmpty()) {
                    context.startActivity(direct)
                    return
                }
            }

            if (targetPackages.isNotEmpty()) {
                Toast.makeText(context, "Chưa cài app này — mở menu chia sẻ hệ thống...", Toast.LENGTH_SHORT).show()
            }

            val generic = Intent(Intent.ACTION_SEND).apply {
                type = mimeType
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(generic, "Chia sẻ qua:")
            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(chooser)
        } catch (e: Exception) {
            Toast.makeText(context, "Lỗi chia sẻ: ${e.localizedMessage}", Toast.LENGTH_SHORT).show()
        }
    }

    val PACKAGES_CAPCUT = listOf("com.lemon.lvoverseas", "com.lemon.lv")
    val PACKAGES_TIKTOK = listOf("com.zhiliaoapp.musically", "com.ss.android.ugc.trill")
    val PACKAGES_ZALO = listOf("com.zing.zalo")
    val PACKAGES_FACEBOOK = listOf("com.facebook.katana")
    val PACKAGES_MULTI_TRACK_PLAYERS = listOf(
        "org.videolan.vlc",
        "com.mxtech.videoplayer.pro",
        "com.mxtech.videoplayer.ad",
        "is.xyz.mpv",
        "com.miui.videoplayer",
        "com.miui.video"
    )
}

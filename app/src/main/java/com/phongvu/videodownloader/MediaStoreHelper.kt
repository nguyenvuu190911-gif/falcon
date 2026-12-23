package com.phongvu.videodownloader

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileInputStream

/**
 * Android Scoped Storage & MediaStore Helper (Android 7 through Android 14).
 * Publishes Videos to Movies/PhongVuDownloader, Audio to Music/PhongVuDownloader,
 * and Subtitles to Documents/PhongVuDownloader so they appear immediately in Gallery & Files.
 */
object MediaStoreHelper {

    fun mimeTypeForExtension(ext: String): String {
        return when (ext.lowercase().trimStart('.')) {
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "flac" -> "audio/flac"
            "wav" -> "audio/wav"
            "opus", "ogg" -> "audio/ogg"
            "srt", "vtt", "ass" -> "text/plain"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            else -> "application/octet-stream"
        }
    }

    fun saveVideoToGallery(
        context: Context,
        tempFile: File,
        fileName: String,
        mimeType: String = "video/mp4"
    ): Uri? {
        val relativeSubDir = "${Environment.DIRECTORY_MOVIES}/PhongVuDownloader"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Video.Media.MIME_TYPE, mimeType)
                put(MediaStore.Video.Media.RELATIVE_PATH, relativeSubDir)
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }

            val resolver = context.contentResolver
            val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = resolver.insert(collection, values) ?: return null

            try {
                resolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(tempFile).use { input ->
                        input.copyTo(out, bufferSize = 256 * 1024)
                    }
                }
                values.clear()
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                return uri
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                e.printStackTrace()
                return null
            }
        } else {
            val targetDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                "PhongVuDownloader"
            )
            if (!targetDir.exists()) targetDir.mkdirs()
            val targetFile = uniqueTargetFile(targetDir, fileName)
            tempFile.copyTo(targetFile, overwrite = true)
            MediaScannerConnection.scanFile(context, arrayOf(targetFile.absolutePath), arrayOf(mimeType), null)
            return FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", targetFile)
        }
    }

    fun saveAudioToMusic(
        context: Context,
        tempFile: File,
        fileName: String,
        mimeType: String = "audio/mpeg"
    ): Uri? {
        val relativeSubDir = "${Environment.DIRECTORY_MUSIC}/PhongVuDownloader"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Audio.Media.MIME_TYPE, mimeType)
                put(MediaStore.Audio.Media.RELATIVE_PATH, relativeSubDir)
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }

            val resolver = context.contentResolver
            val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = resolver.insert(collection, values) ?: return null

            try {
                resolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(tempFile).use { input ->
                        input.copyTo(out, bufferSize = 256 * 1024)
                    }
                }
                values.clear()
                values.put(MediaStore.Audio.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                return uri
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                e.printStackTrace()
                return null
            }
        } else {
            val targetDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC),
                "PhongVuDownloader"
            )
            if (!targetDir.exists()) targetDir.mkdirs()
            val targetFile = uniqueTargetFile(targetDir, fileName)
            tempFile.copyTo(targetFile, overwrite = true)
            MediaScannerConnection.scanFile(context, arrayOf(targetFile.absolutePath), arrayOf(mimeType), null)
            return FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", targetFile)
        }
    }

    fun saveImageToGallery(
        context: Context,
        tempFile: File,
        fileName: String,
        mimeType: String = "image/jpeg"
    ): Uri? {
        val relativeSubDir = "${Environment.DIRECTORY_PICTURES}/PhongVuDownloader"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.MIME_TYPE, mimeType)
                put(MediaStore.Images.Media.RELATIVE_PATH, relativeSubDir)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }

            val resolver = context.contentResolver
            val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = resolver.insert(collection, values) ?: return null

            try {
                resolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(tempFile).use { input ->
                        input.copyTo(out, bufferSize = 128 * 1024)
                    }
                }
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                return uri
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                e.printStackTrace()
                return null
            }
        } else {
            val targetDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                "PhongVuDownloader"
            )
            if (!targetDir.exists()) targetDir.mkdirs()
            val targetFile = uniqueTargetFile(targetDir, fileName)
            tempFile.copyTo(targetFile, overwrite = true)
            MediaScannerConnection.scanFile(context, arrayOf(targetFile.absolutePath), arrayOf(mimeType), null)
            return FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", targetFile)
        }
    }

    fun saveDocumentToDownloads(
        context: Context,
        tempFile: File,
        fileName: String,
        mimeType: String = "text/plain"
    ): Uri? {

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            // Android 10-14 MediaStore rejects unmapped subtitle MIME types like `application/x-subrip`.
            // Always register `.srt`/`.vtt`/`.ass` with safe `text/plain` while preserving the `.srt` filename!
            val safeDocMime = when {
                mimeType.equals("application/x-subrip", ignoreCase = true) ||
                    mimeType.equals("text/vtt", ignoreCase = true) ||
                    fileName.endsWith(".srt", ignoreCase = true) ||
                    fileName.endsWith(".vtt", ignoreCase = true) ||
                    fileName.endsWith(".ass", ignoreCase = true) -> "text/plain"
                else -> mimeType
            }

            val targets = listOf(
                MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to "${Environment.DIRECTORY_DOWNLOADS}/PhongVuDownloader",
                MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to "${Environment.DIRECTORY_DOCUMENTS}/PhongVuDownloader"
            )

            for ((collection, relDir) in targets) {
                var insertedUri: Uri? = null
                try {
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                        put(MediaStore.MediaColumns.MIME_TYPE, safeDocMime)
                        put(MediaStore.MediaColumns.RELATIVE_PATH, relDir)
                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                    }
                    insertedUri = resolver.insert(collection, values) ?: continue
                    resolver.openOutputStream(insertedUri)?.use { out ->
                        FileInputStream(tempFile).use { input ->
                            input.copyTo(out, bufferSize = 64 * 1024)
                        }
                    } ?: throw IllegalStateException("openOutputStream returned null")

                    values.clear()
                    values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                    resolver.update(insertedUri, values, null, null)
                    return insertedUri
                } catch (e: Exception) {
                    if (insertedUri != null) {
                        try { resolver.delete(insertedUri, null, null) } catch (_: Exception) {}
                    }
                    e.printStackTrace()
                }
            }
            return null
        } else {
            val targetDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS),
                "PhongVuDownloader"
            )
            if (!targetDir.exists()) targetDir.mkdirs()
            val targetFile = uniqueTargetFile(targetDir, fileName)
            tempFile.copyTo(targetFile, overwrite = true)
            MediaScannerConnection.scanFile(context, arrayOf(targetFile.absolutePath), arrayOf(mimeType), null)
            return FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", targetFile)
        }
    }

    private fun uniqueTargetFile(dir: File, fileName: String): File {
        var candidate = File(dir, fileName)
        if (!candidate.exists()) return candidate
        val base = fileName.substringBeforeLast('.')
        val ext = fileName.substringAfterLast('.', "")
        var idx = 1
        while (candidate.exists()) {
            val suffix = if (ext.isNotEmpty()) "${base}_$idx.$ext" else "${base}_$idx"
            candidate = File(dir, suffix)
            idx++
        }
        return candidate
    }
}

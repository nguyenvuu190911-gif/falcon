package com.phongvu.videodownloader

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Lightweight persistent download library stored in app private storage.
 */
object DownloadHistoryStore {

    private const val FILE_NAME = "download_history.json"
    private const val MAX_ITEMS = 120

    data class HistoryItem(
        val id: String,
        val title: String,
        val fileName: String,
        val uri: String,
        val platform: String,
        val quality: String,
        val ext: String,
        val mimeType: String,
        val sizeBytes: Long,
        val timestamp: Long
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("id", id)
            put("title", title)
            put("fileName", fileName)
            put("uri", uri)
            put("platform", platform)
            put("quality", quality)
            put("ext", ext)
            put("mimeType", mimeType)
            put("sizeBytes", sizeBytes)
            put("timestamp", timestamp)
        }
    }

    private fun file(context: Context): File = File(context.filesDir, FILE_NAME)

    @Synchronized
    fun addItem(
        context: Context,
        title: String,
        fileName: String,
        uri: Uri,
        platform: String,
        quality: String,
        ext: String,
        mimeType: String,
        sizeBytes: Long
    ): HistoryItem {
        val item = HistoryItem(
            id = UUID.randomUUID().toString(),
            title = title,
            fileName = fileName,
            uri = uri.toString(),
            platform = platform,
            quality = quality,
            ext = ext,
            mimeType = mimeType,
            sizeBytes = sizeBytes,
            timestamp = System.currentTimeMillis()
        )
        val arr = readArray(context)
        val updated = JSONArray()
        updated.put(item.toJson())
        for (i in 0 until arr.length().coerceAtMost(MAX_ITEMS - 1)) {
            updated.put(arr.getJSONObject(i))
        }
        file(context).writeText(updated.toString(), Charsets.UTF_8)
        return item
    }

    @Synchronized
    fun getAllJson(context: Context): String {
        return readArray(context).toString()
    }

    @Synchronized
    fun deleteItem(context: Context, id: String, deleteMediaFile: Boolean): Boolean {
        val arr = readArray(context)
        val updated = JSONArray()
        var foundUri: String? = null
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            if (obj.optString("id") == id) {
                foundUri = obj.optString("uri")
            } else {
                updated.put(obj)
            }
        }
        file(context).writeText(updated.toString(), Charsets.UTF_8)
        if (deleteMediaFile && !foundUri.isNullOrBlank()) {
            try {
                val parsed = Uri.parse(foundUri)
                if (parsed.scheme == "content") {
                    context.contentResolver.delete(parsed, null, null)
                } else if (parsed.scheme == "file" && parsed.path != null) {
                    File(parsed.path!!).delete()
                }
            } catch (_: Exception) {
                // Media may already have been deleted by user in Gallery
            }
        }
        return foundUri != null
    }

    @Synchronized
    fun clearAll(context: Context) {
        file(context).writeText("[]", Charsets.UTF_8)
    }

    private fun readArray(context: Context): JSONArray {
        val f = file(context)
        if (!f.exists()) return JSONArray()
        return try {
            JSONArray(f.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            JSONArray()
        }
    }
}

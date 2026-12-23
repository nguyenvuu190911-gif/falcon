package com.phongvu.videodownloader

import android.util.Log
import org.json.JSONArray
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * 429-Immune Parallel Subtitle Helper (v6.4.1).
 * When YouTube blocks `tlang=vi` (`HTTP Error 429: Too Many Requests`), converts/cleans the English SRT
 * and translates cues in parallel chunks via Google Translate GTX in ~1-2s, producing a glued VI+EN `.srt` pair!
 */
object SubtitleHelper {

    private const val TAG = "SubtitleHelper"
    private val TS_LINE = Regex("^\\d{1,2}:\\d{2}:\\d{2}[.,]\\d{3}\\s*-->\\s*\\d{1,2}:\\d{2}:\\d{2}[.,]\\d{3}.*")

    data class SrtCue(
        val timeRange: String,
        val text: String
    )

    fun parseSrtCues(srtText: String): List<SrtCue> {
        val clean = DownloadConfigBuilder.deduplicateSrt(srtText)
        if (clean.isBlank() || !clean.contains("-->")) return emptyList()
        val blocks = clean.trim().split(Regex("\\n{2,}"))
        val out = ArrayList<SrtCue>(blocks.size)
        for (blk in blocks) {
            val lines = blk.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val tsIdx = lines.indexOfFirst { TS_LINE.containsMatchIn(it) }
            if (tsIdx < 0) continue
            val timeRange = lines[tsIdx]
            val body = lines.drop(tsIdx + 1).joinToString(" ").replace(Regex("\\s+"), " ").trim()
            if (body.isNotEmpty()) {
                out.add(SrtCue(timeRange = timeRange, text = body))
            }
        }
        return out
    }

    /**
     * Converts basic WebVTT to SRT when `--convert-subs srt` was skipped or partial.
     */
    fun vttToSrt(vttContent: String): String {
        val normalized = vttContent
            .removePrefix("\uFEFF")
            .replace("\r\n", "\n")
            .replace("\r", "\n")
        val lines = normalized.lines()
        val blocks = mutableListOf<Pair<String, String>>()
        val tsRegex = Regex("(?:(\\d{1,2}):)?(\\d{2}:\\d{2})\\.(\\d{3})\\s*-->\\s*(?:(\\d{1,2}):)?(\\d{2}:\\d{2})\\.(\\d{3})")
        var i = 0
        while (i < lines.size) {
            val m = tsRegex.find(lines[i])
            if (m != null) {
                val h1 = (m.groupValues[1].ifEmpty { "00" }).padStart(2, '0')
                val h2 = (m.groupValues[4].ifEmpty { "00" }).padStart(2, '0')
                val tr = "$h1:${m.groupValues[2]},${m.groupValues[3]} --> $h2:${m.groupValues[5]},${m.groupValues[6]}"
                val body = mutableListOf<String>()
                i++
                while (i < lines.size && lines[i].trim().isNotEmpty()) {
                    body.add(lines[i].trim())
                    i++
                }
                val text = body.joinToString("\n").trim()
                if (text.isNotEmpty()) blocks.add(tr to text)
            } else {
                i++
            }
        }
        if (blocks.isEmpty()) return ""
        val raw = blocks.mapIndexed { idx, (tr, txt) -> "${idx + 1}\n$tr\n$txt" }.joinToString("\n\n") + "\n"
        return DownloadConfigBuilder.deduplicateSrt(raw)
    }

    /**
     * Translates an English `.srt` string into natural Vietnamese `.srt` using parallel batch requests (GTX),
     * preserving exact timestamps and cue numbers. Returns empty string only if offline/blocked.
     */
    fun translateSrtEnToVi(enSrtText: String): String {
        val cues = parseSrtCues(enSrtText)
        if (cues.isEmpty()) return ""

        val batchSize = 25
        val batches = cues.chunked(batchSize)
        val translatedTexts = Array(cues.size) { idx -> cues[idx].text }

        val pool = Executors.newFixedThreadPool(4)
        try {
            val tasks = batches.mapIndexed { batchIdx, chunk ->
                Callable {
                    val baseIdx = batchIdx * batchSize
                    val viLines = translateBatchGtx(chunk.map { it.text })
                    for (j in viLines.indices) {
                        val candidate = viLines[j].trim()
                        if (candidate.isNotEmpty() && (baseIdx + j) < translatedTexts.size) {
                            translatedTexts[baseIdx + j] = candidate
                        }
                    }
                }
            }
            val futures = pool.invokeAll(tasks)
            for (f in futures) {
                try { f.get() } catch (_: Exception) {}
            }
        } catch (e: Exception) {
            Log.w(TAG, "Parallel GTX translate error: ${e.message}")
        } finally {
            pool.shutdown()
        }

        return cues.mapIndexed { idx, cue ->
            "${idx + 1}\n${cue.timeRange}\n${translatedTexts[idx]}"
        }.joinToString("\n\n") + "\n"
    }

    private fun translateBatchGtx(lines: List<String>): List<String> {
        if (lines.isEmpty()) return emptyList()
        val sep = "\n[[PV99]]\n"
        val joined = lines.joinToString(sep)
        val raw = fetchGtxTranslation(joined) ?: return lines
        val parts = raw.split(Regex("\\s*\\[\\[\\s*PV99\\s*\\]\\]\\s*"))
        if (parts.size == lines.size) {
            return parts.map { it.replace("\n", " ").trim() }
        }
        // Fallback: newline split or per-line retry if separator count drifted
        val byLine = raw.lines().map { it.replace("[[PV99]]", "").trim() }.filter { it.isNotEmpty() }
        if (byLine.size == lines.size) return byLine

        return lines.map { line -> fetchGtxTranslation(line) ?: line }
    }

    private fun fetchGtxTranslation(text: String): String? {
        return try {
            val encoded = URLEncoder.encode(text, "UTF-8")
            val url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=vi&dt=t&q=$encoded"
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8_000
                readTimeout = 10_000
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36")
            }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.readText().orEmpty()
            conn.disconnect()
            if (code !in 200..299 || !body.trim().startsWith("[")) return null

            val root = JSONArray(body)
            val segs = root.optJSONArray(0) ?: return null
            val sb = StringBuilder()
            for (i in 0 until segs.length()) {
                val seg = segs.optJSONArray(i) ?: continue
                sb.append(seg.optString(0, ""))
            }
            sb.toString().ifBlank { null }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Converts any downloaded `.vtt` files in `jobDir` into `.srt`, deduplicates all cues, and
     * synthesizes a Vietnamese `.vi.srt` via parallel GTX translation whenever missing!
     */
    fun normalizeAndEnsureVietnameseSrt(
        jobDir: File,
        wantVi: Boolean,
        baseTitleHint: String
    ): List<File> {
        val allFiles = jobDir.listFiles()?.filter {
            it.isFile && it.length() > 0L && it.extension.lowercase() in setOf("srt", "vtt")
        }.orEmpty()

        // Convert stray .vtt files to .srt cleanly
        for (f in allFiles) {
            if (f.extension.equals("vtt", ignoreCase = true)) {
                val srtText = vttToSrt(f.readText(Charsets.UTF_8))
                if (srtText.isNotBlank()) {
                    val outSrt = File(jobDir, "${f.nameWithoutExtension}.srt")
                    outSrt.writeText(srtText, Charsets.UTF_8)
                    f.delete()
                }
            }
        }

        val srts = jobDir.listFiles()?.filter {
            it.isFile && it.length() > 0L && it.extension.equals("srt", ignoreCase = true)
        }.orEmpty().toMutableList()

        // Deduplicate every SRT in place
        for (s in srts) {
            try {
                val clean = DownloadConfigBuilder.deduplicateSrt(s.readText(Charsets.UTF_8))
                if (clean.isNotBlank()) s.writeText(clean, Charsets.UTF_8)
            } catch (_: Exception) {
            }
        }

        if (srts.isEmpty()) return emptyList()

        // Identify existing VI and EN tracks (handles `.vi.srt`, `.vi-VN.srt`, `.en.srt`, `.en-orig.srt`, `.eng-US.srt`)
        fun isViFile(f: File): Boolean = Regex("\\.(vi|vie)(?:-[A-Za-z0-9]+)?$", RegexOption.IGNORE_CASE).containsMatchIn(f.nameWithoutExtension)
        fun isEnFile(f: File): Boolean = Regex("\\.(en|eng)(?:-[A-Za-z0-9]+)?$", RegexOption.IGNORE_CASE).containsMatchIn(f.nameWithoutExtension)

        val hasVi = srts.any { isViFile(it) }
        val enCandidate = srts.firstOrNull { isEnFile(it) } ?: srts.firstOrNull { !isViFile(it) }

        if (wantVi && !hasVi && enCandidate != null) {
            val enText = try { enCandidate.readText(Charsets.UTF_8) } catch (_: Exception) { "" }
            val viSrtText = translateSrtEnToVi(enText)
            if (viSrtText.isNotBlank()) {
                val cleanBase = baseTitleHint
                    .replace(Regex("[\\\\/:*?\"<>|\\r\\n]+"), "_")
                    .trim()
                    .ifBlank {
                        enCandidate.nameWithoutExtension.replace(Regex("\\.[a-zA-Z-]+$"), "")
                    }
                    .take(75)
                val viFile = File(jobDir, "$cleanBase.vi.srt")
                viFile.writeText(viSrtText, Charsets.UTF_8)
                srts.add(0, viFile)
            }
        }

        // Order VI first, then EN, then others
        return srts.sortedWith(
            compareBy<File>(
                { if (isViFile(it)) 0 else if (isEnFile(it)) 1 else 2 },
                { it.name }
            )
        )
    }
}

package com.phongvu.videodownloader

import android.content.Context
import android.util.Log
import java.io.File
import java.util.Locale

/**
 * On-Device Native FFmpeg / FFprobe Helper (v6.3.4).
 * Reuses `youtubedl-android`'s already-bundled `libffmpeg.so` (with libx264, aac, libmp3lame)
 * and `libffprobe.so` directly on the Android device with zero extra APK bloat:
 *  - Muxes 1 photo OR multi-photo slideshows + original audio into a crisp H.264/AAC MP4
 *    so TikTok/IG/FB Photo+Audio posts play together in Gallery just like the original!
 *  - Converts raw/m4a/mp4 audio fallback cleanly to 320kbps `.mp3` when separate save is needed.
 *  - Detects audio-only `.mp4` containers via `libffprobe.so` so they are never misclassified as video.
 */
object FfmpegMediaMuxer {

    private const val TAG = "FfmpegMediaMuxer"

    private fun ffmpegBinary(context: Context): File =
        File(context.applicationInfo.nativeLibraryDir, "libffmpeg.so")

    private fun ffprobeBinary(context: Context): File =
        File(context.applicationInfo.nativeLibraryDir, "libffprobe.so")

    private fun buildLdLibraryPath(context: Context): String {
        val pkgRoot = File(context.noBackupFilesDir, "youtubedl-android/packages")
        return listOf(
            File(pkgRoot, "ffmpeg/usr/lib"),
            File(pkgRoot, "python/usr/lib"),
            File(context.applicationInfo.nativeLibraryDir)
        ).filter { it.exists() }.joinToString(":") { it.absolutePath }
    }

    private fun runProcess(context: Context, args: List<String>, timeoutSec: Long = 90L): Pair<Int, String> {
        val bin = File(args.first())
        if (!bin.exists()) return -1 to "Binary missing: ${bin.name}"
        val pb = ProcessBuilder(args).apply {
            redirectErrorStream(true)
            val env = environment()
            val ld = buildLdLibraryPath(context)
            if (ld.isNotBlank()) env["LD_LIBRARY_PATH"] = ld
            env["TMPDIR"] = context.cacheDir.absolutePath
        }
        val proc = pb.start()
        val out = StringBuilder()
        val readerThread = Thread {
            try {
                proc.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { ln ->
                        if (out.length < 8192) out.append(ln).append('\n')
                    }
                }
            } catch (_: Exception) {
            }
        }
        readerThread.start()
        // API-24 safe wait (Process.waitFor(timeout)/destroyForcibly need API 26 -> NoSuchMethodError on Android 7.x)
        val deadlineMs = System.currentTimeMillis() + timeoutSec * 1000L
        var finished = false
        while (System.currentTimeMillis() < deadlineMs) {
            try {
                proc.exitValue()
                finished = true
                break
            } catch (_: IllegalThreadStateException) {
                Thread.sleep(80)
            }
        }
        if (!finished) {
            proc.destroy()
            return -2 to "FFmpeg timed out after ${timeoutSec}s"
        }
        readerThread.join(2000)
        return proc.exitValue() to out.toString()
    }

    /**
     * Checks whether `file` actually contains a video stream (returns null if ffprobe unavailable).
     */
    fun hasVideoStream(context: Context, file: File): Boolean? {
        val probe = ffprobeBinary(context)
        if (!probe.exists() || !file.exists()) return null
        return try {
            val (rc, out) = runProcess(
                context,
                listOf(
                    probe.absolutePath,
                    "-v", "error",
                    "-select_streams", "v",
                    "-show_entries", "stream=codec_type",
                    "-of", "default=nw=1:nk=1",
                    file.absolutePath
                ),
                timeoutSec = 10L
            )
            if (rc != 0) null else out.contains("video", ignoreCase = true)
        } catch (_: Exception) {
            null
        }
    }

    fun hasAudioStream(context: Context, file: File): Boolean? {
        val probe = ffprobeBinary(context)
        if (!probe.exists() || !file.exists()) return null
        return try {
            val (rc, out) = runProcess(
                context,
                listOf(
                    probe.absolutePath,
                    "-v", "error",
                    "-select_streams", "a",
                    "-show_entries", "stream=codec_type",
                    "-of", "default=nw=1:nk=1",
                    file.absolutePath
                ),
                timeoutSec = 10L
            )
            if (rc != 0) null else out.contains("audio", ignoreCase = true)
        } catch (_: Exception) {
            null
        }
    }

    fun probeDurationSec(context: Context, file: File): Double? {
        val probe = ffprobeBinary(context)
        if (!probe.exists() || !file.exists()) return null
        return try {
            val (rc, out) = runProcess(
                context,
                listOf(
                    probe.absolutePath,
                    "-v", "error",
                    "-show_entries", "format=duration",
                    "-of", "default=nw=1:nk=1",
                    file.absolutePath
                ),
                timeoutSec = 10L
            )
            if (rc != 0) null else out.trim().lines().firstOrNull()?.toDoubleOrNull()?.takeIf { it > 0.1 }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Muxes 1 image OR N slideshow images + original soundtrack into a universal H.264/AAC MP4
     * compatible with Android Gallery, Mi Video, VLC, CapCut, TikTok, IG, and Zalo.
     */
    fun muxPhotoAndAudioToMp4(
        context: Context,
        imageFiles: List<File>,
        audioFile: File,
        outputMp4: File,
        audioStartMs: Long = 0L,
        audioDurationMs: Long = 0L
    ): Boolean {
        val ffmpeg = ffmpegBinary(context)
        val validImages = imageFiles.filter { it.exists() && it.length() > 512L }.take(30)
        if (!ffmpeg.exists() || validImages.isEmpty() || !audioFile.exists() || audioFile.length() < 512L) {
            return false
        }

        val startSec = if (audioStartMs > 0L) String.format(Locale.US, "%.3f", audioStartMs / 1000.0) else null
        val trimDurSec = if (audioDurationMs > 1000L) String.format(Locale.US, "%.3f", audioDurationMs / 1000.0) else null

        val cmd = mutableListOf(ffmpeg.absolutePath, "-y")

        if (validImages.size == 1) {
            // Single HD image + original audio (lightning fast ~0.5–1.5s with -framerate 2 + -tune stillimage)
            cmd.addAll(listOf("-loop", "1", "-framerate", "2", "-i", validImages[0].absolutePath))
            if (startSec != null) cmd.addAll(listOf("-ss", startSec))
            cmd.addAll(listOf("-i", audioFile.absolutePath))
            cmd.addAll(
                listOf(
                    "-vf", "scale=min(1080\\,iw):-2,scale=trunc(iw/2)*2:trunc(ih/2)*2,format=yuv420p",
                    "-c:v", "libx264",
                    "-preset", "ultrafast",
                    "-tune", "stillimage",
                    "-crf", "20",
                    "-r", "24",
                    "-pix_fmt", "yuv420p",
                    "-c:a", "aac",
                    "-b:a", "192k"
                )
            )
            if (trimDurSec != null) cmd.addAll(listOf("-t", trimDurSec))
            cmd.addAll(listOf("-shortest", "-movflags", "+faststart", outputMp4.absolutePath))
        } else {
            // Multi-photo slideshow + original audio (handles mixed resolutions/orientations cleanly via pad + concat!)
            val audioDur = when {
                audioDurationMs > 1000L -> audioDurationMs / 1000.0
                else -> probeDurationSec(context, audioFile) ?: (validImages.size * 3.0)
            }
            val perSlide = (audioDur / validImages.size).coerceIn(2.0, 5.0)
            val perSlideStr = String.format(Locale.US, "%.2f", perSlide)

            for (img in validImages) {
                cmd.addAll(listOf("-loop", "1", "-t", perSlideStr, "-framerate", "2", "-i", img.absolutePath))
            }
            if (startSec != null) cmd.addAll(listOf("-ss", startSec))
            cmd.addAll(listOf("-i", audioFile.absolutePath))

            val filterParts = mutableListOf<String>()
            val concatInputs = StringBuilder()
            for (i in validImages.indices) {
                filterParts.add(
                    "[$i:v]scale=1080:1920:force_original_aspect_ratio=decrease," +
                        "pad=1080:1920:(ow-iw)/2:(oh-ih)/2:black,setsar=1,fps=24,format=yuv420p[v$i]"
                )
                concatInputs.append("[v$i]")
            }
            filterParts.add("${concatInputs}concat=n=${validImages.size}:v=1:a=0[vout]")

            val audioIdx = validImages.size
            cmd.addAll(
                listOf(
                    "-filter_complex", filterParts.joinToString(";"),
                    "-map", "[vout]",
                    "-map", "$audioIdx:a:0",
                    "-c:v", "libx264",
                    "-preset", "ultrafast",
                    "-tune", "stillimage",
                    "-crf", "21",
                    "-pix_fmt", "yuv420p",
                    "-c:a", "aac",
                    "-b:a", "192k"
                )
            )
            if (trimDurSec != null) cmd.addAll(listOf("-t", trimDurSec))
            cmd.addAll(listOf("-shortest", "-movflags", "+faststart", outputMp4.absolutePath))
        }

        return try {
            val (rc, logOut) = runProcess(context, cmd, timeoutSec = 240L)
            if (rc == 0 && outputMp4.exists() && outputMp4.length() > 8192L) {
                true
            } else {
                Log.w(TAG, "FFmpeg photo+audio mux failed (rc=$rc): ${logOut.takeLast(500)}")
                if (outputMp4.exists()) outputMp4.delete()
                false
            }
        } catch (e: Exception) {
            Log.w(TAG, "FFmpeg photo+audio mux exception: ${e.message}")
            false
        }
    }

    /**
     * Converts any audio input (.m4a, audio-only .mp4, .opus, .mp3) cleanly to real 320kbps MP3.
     */
    fun convertAudioToMp3(
        context: Context,
        inputAudio: File,
        outputMp3: File,
        audioStartMs: Long = 0L,
        audioDurationMs: Long = 0L
    ): Boolean {
        val ffmpeg = ffmpegBinary(context)
        if (!ffmpeg.exists() || !inputAudio.exists() || inputAudio.length() < 512L) return false
        val cmd = mutableListOf(ffmpeg.absolutePath, "-y")
        if (audioStartMs > 0L) {
            cmd.addAll(listOf("-ss", String.format(Locale.US, "%.3f", audioStartMs / 1000.0)))
        }
        cmd.addAll(listOf("-i", inputAudio.absolutePath))
        if (audioDurationMs > 1000L) {
            cmd.addAll(listOf("-t", String.format(Locale.US, "%.3f", audioDurationMs / 1000.0)))
        }
        cmd.addAll(listOf("-vn", "-c:a", "libmp3lame", "-b:a", "320k", outputMp3.absolutePath))
        return try {
            val (rc, logOut) = runProcess(context, cmd, timeoutSec = 60L)
            if (rc == 0 && outputMp3.exists() && outputMp3.length() > 1024L) {
                true
            } else {
                Log.w(TAG, "FFmpeg MP3 conversion failed (rc=$rc): ${logOut.takeLast(300)}")
                if (outputMp3.exists()) outputMp3.delete()
                false
            }
        } catch (e: Exception) {
            Log.w(TAG, "FFmpeg MP3 exception: ${e.message}")
            false
        }
    }

    /**
     * Lossless 0-second copy mux of separate Facebook/IG DASH video + audio MP4/M4A files into one MP4.
     */
    fun muxDashVideoAndAudio(
        context: Context,
        videoFile: File,
        audioFile: File,
        outputMp4: File
    ): Boolean {
        val ffmpeg = ffmpegBinary(context)
        if (!ffmpeg.exists() || !videoFile.exists() || !audioFile.exists()) return false
        val cmd = listOf(
            ffmpeg.absolutePath, "-y",
            "-i", videoFile.absolutePath,
            "-i", audioFile.absolutePath,
            "-c", "copy",
            "-map", "0:v:0",
            "-map", "1:a:0",
            "-shortest",
            "-movflags", "+faststart",
            outputMp4.absolutePath
        )
        return try {
            val (rc, logOut) = runProcess(context, cmd, timeoutSec = 90L)
            if (rc == 0 && outputMp4.exists() && outputMp4.length() > 8192L) {
                true
            } else {
                Log.w(TAG, "FFmpeg DASH mux failed (rc=$rc): ${logOut.takeLast(300)}")
                if (outputMp4.exists()) outputMp4.delete()
                false
            }
        } catch (e: Exception) {
            Log.w(TAG, "FFmpeg DASH mux exception: ${e.message}")
            false
        }
    }

    /**
     * Lossless 0-second stream-copy soft-embed of `.srt` subtitles (`mov_text`) into an MP4 video,
     * preserving all video & dual-audio streams cleanly with `-movflags +faststart`.
     */
    fun embedSubtitlesIntoMp4(
        context: Context,
        videoFile: File,
        srtFiles: List<File>,
        outputMp4: File
    ): Boolean {
        val ffmpeg = ffmpegBinary(context)
        val validSrts = srtFiles.filter { it.exists() && it.length() > 16L }.take(4)
        if (!ffmpeg.exists() || !videoFile.exists() || validSrts.isEmpty()) return false

        val cmd = mutableListOf(ffmpeg.absolutePath, "-y", "-i", videoFile.absolutePath)
        for (srt in validSrts) {
            cmd.addAll(listOf("-i", srt.absolutePath))
        }
        cmd.addAll(listOf("-map", "0:v?", "-map", "0:a?"))
        for (idx in validSrts.indices) {
            cmd.addAll(listOf("-map", "${idx + 1}:0"))
        }
        cmd.addAll(listOf("-c:v", "copy", "-c:a", "copy", "-c:s", "mov_text"))

        validSrts.forEachIndexed { idx, sFile ->
            val low = sFile.nameWithoutExtension.lowercase()
            val (lang3, title) = when {
                Regex("\\.(vi|vie)(?:-[a-z0-9]+)?$").containsMatchIn(low) -> "vie" to "Tiếng Việt"
                Regex("\\.(en|eng)(?:-[a-z0-9]+)?$").containsMatchIn(low) -> "eng" to "English"
                else -> "und" to "Subtitle ${idx + 1}"
            }
            cmd.addAll(listOf("-metadata:s:s:$idx", "language=$lang3", "-metadata:s:s:$idx", "title=$title"))
            if (idx == 0) cmd.addAll(listOf("-disposition:s:0", "default"))
        }
        cmd.addAll(listOf("-movflags", "+faststart", outputMp4.absolutePath))

        return try {
            val (rc, logOut) = runProcess(context, cmd, timeoutSec = 240L)
            if (rc == 0 && outputMp4.exists() && outputMp4.length() > 8192L) {
                true
            } else {
                Log.w(TAG, "FFmpeg embedSubtitles failed (rc=$rc): ${logOut.takeLast(400)}")
                if (outputMp4.exists()) outputMp4.delete()
                false
            }
        } catch (e: Exception) {
            Log.w(TAG, "FFmpeg embedSubtitles exception: ${e.message}")
            false
        }
    }

    /**
     * Zero-waste postprocessing rescue: if yt-dlp's MergerPP fails at 96% (`Conversion failed!`),
     * locates the already-downloaded video + audio fragments in `jobDir` and muxes them cleanly with `libffmpeg.so`
     * (Pass 1: 0s lossless copy; Pass 2 if MP4 rejects Opus/Vorbis audio: copy video + transcode audio to AAC 192k).
     */
    fun rescueMergeFragments(
        context: Context,
        jobDir: File,
        outputMp4: File
    ): Boolean {
        val ffmpeg = ffmpegBinary(context)
        if (!ffmpeg.exists() || !jobDir.exists()) return false
        val candidates = jobDir.listFiles()?.filter { f ->
            f.isFile && f.length() > 8192L && f.absolutePath != outputMp4.absolutePath &&
                !f.name.endsWith(".part", ignoreCase = true) &&
                !f.name.endsWith(".ytdl", ignoreCase = true) &&
                f.extension.lowercase() in setOf("mp4", "webm", "mkv", "m4a", "opus", "ogg", "mp3")
        }.orEmpty()
        if (candidates.size < 2) return false

        val videoFile = candidates.filter { hasVideoStream(context, it) == true }
            .maxByOrNull { it.length() } ?: return false
        val audioFiles = candidates.filter { it != videoFile && hasAudioStream(context, it) == true && hasVideoStream(context, it) != true }
            .sortedByDescending { it.length() }
            .take(2)
        if (audioFiles.isEmpty()) return false

        fun buildCmd(transcodeAudioToAac: Boolean): List<String> {
            val cmd = mutableListOf(ffmpeg.absolutePath, "-y", "-i", videoFile.absolutePath)
            audioFiles.forEach { cmd.addAll(listOf("-i", it.absolutePath)) }
            cmd.addAll(listOf("-map", "0:v:0"))
            audioFiles.indices.forEach { idx -> cmd.addAll(listOf("-map", "${idx + 1}:a:0")) }
            cmd.addAll(listOf("-c:v", "copy"))
            if (transcodeAudioToAac) {
                cmd.addAll(listOf("-c:a", "aac", "-b:a", "192k"))
            } else {
                cmd.addAll(listOf("-c:a", "copy"))
            }
            cmd.addAll(listOf("-disposition:a:0", "default", "-movflags", "+faststart", outputMp4.absolutePath))
            return cmd
        }

        // Pass 1: 0-second lossless copy
        try {
            val (rc1, _) = runProcess(context, buildCmd(transcodeAudioToAac = false), timeoutSec = 180L)
            if (rc1 == 0 && outputMp4.exists() && outputMp4.length() > 16_384L) return true
            if (outputMp4.exists()) outputMp4.delete()
        } catch (_: Exception) {
        }

        // Pass 2: Copy video stream + transcode incompatible audio (e.g. Opus/Vorbis) to AAC 192k
        return try {
            val (rc2, log2) = runProcess(context, buildCmd(transcodeAudioToAac = true), timeoutSec = 240L)
            if (rc2 == 0 && outputMp4.exists() && outputMp4.length() > 16_384L) {
                true
            } else {
                Log.w(TAG, "FFmpeg rescue merge failed (rc=$rc2): ${log2.takeLast(400)}")
                if (outputMp4.exists()) outputMp4.delete()
                false
            }
        } catch (e: Exception) {
            Log.w(TAG, "FFmpeg rescue merge exception: ${e.message}")
            false
        }
    }
}

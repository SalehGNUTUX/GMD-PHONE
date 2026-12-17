package com.gnutux.gmd.media

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * توافقُ الفيديو وتقليصُه، بقواعدِ نسخةِ الحاسوبِ نفسِها (`electron/media.js`).
 *
 * «MP4» حاويةٌ لا ترميز: يوتيوب يضعُ فيها AV1 وVP9، والهاتفُ يفكُّهما والتلفازُ القديمُ لا
 * فكَّ عندَه فيرفضُ الملفّ. وما تقبلُه الأجهزةُ كلُّها هو H.264 ‏(High حتّى 4.1، ‏8 بت)
 * مع AAC مجسَّماً، وفهرسُ الملفِّ في أوّلِه. فيُفحَصُ ما نزلَ: ما طابقَ تُرِكَ، وما خالفَ
 * أُعيدَ ترميزُ المخالفِ وحدَه — صورةً أو صوتاً — ونُسِخَ الباقي.
 */
object Codec {

    data class Video(
        val codec: String, val profile: String, val level: Int, val pix: String,
        val width: Int, val height: Int, val fps: Double,
    ) {
        val shortSide get() = minOf(width, height)
        val longSide get() = maxOf(width, height)
    }

    data class Audio(val codec: String, val profile: String, val rate: Int, val channels: Int, val bitrate: Int)

    data class Info(
        val format: String, val duration: Double, val size: Long, val bitrate: Long,
        val video: Video?, val audio: Audio?,
    )

    /** مستوى التقليص، أو حجمٌ مطلوبٌ بالميغابايت. */
    data class Shrink(val level: Level = Level.MEDIUM, val targetMb: Int = 0)

    enum class Level(val crf: Int, val side: Int, val audioK: Int) {
        LIGHT(25, 1080, 128), MEDIUM(27, 720, 96), STRONG(30, 480, 64),
    }

    /** علامتانِ ثابتتانِ تقرؤهما الواجهةُ فتعرضُ نصَّهما المترجَم. */
    const val ALREADY_SMALL = "already small"
    const val TARGET_TOO_SMALL = "target too small"

    private fun env(context: Context, bin: String, args: List<String>): ProcessBuilder {
        val exe = File(context.applicationInfo.nativeLibraryDir, bin)
        if (!exe.canExecute()) error("$bin was not found")
        return ProcessBuilder(listOf(exe.absolutePath) + args).apply {
            environment()["LD_LIBRARY_PATH"] = Trimmer.libraryPath(context)
        }
    }

    /** يقرأُ ترميزَ الملفِّ بـffprobe، و`null` إن تعذّر. */
    fun probe(context: Context, file: File): Info? = runCatching {
        val p = env(context, "libffprobe.so", listOf(
            "-v", "error", "-print_format", "json", "-show_format", "-show_streams", file.absolutePath,
        )).redirectErrorStream(false).start()
        // خرجُ الخطأِ يُستهلَكُ في خيطِه وإلّا امتلأَ أنبوبُه فتجمّدت العمليّة
        Thread { runCatching { p.errorStream.use { it.readBytes() } } }.start()
        val text = p.inputStream.bufferedReader().use { it.readText() }
        if (p.waitFor() != 0) null else summarize(JSONObject(text))
    }.getOrNull()

    private fun ratio(s: String): Double {
        val a = s.substringBefore('/').toDoubleOrNull() ?: return 0.0
        val b = s.substringAfter('/', "1").toDoubleOrNull() ?: 1.0
        return if (b > 0) a / b else 0.0
    }

    private fun summarize(o: JSONObject): Info {
        val f = o.optJSONObject("format") ?: JSONObject()
        val streams = o.optJSONArray("streams")
        val list = (0 until (streams?.length() ?: 0)).map { streams!!.getJSONObject(it) }
        val v = list.find {
            it.optString("codec_type") == "video" &&
                it.optJSONObject("disposition")?.optInt("attached_pic") != 1
        }
        val a = list.find { it.optString("codec_type") == "audio" }
        return Info(
            format = f.optString("format_name"),
            duration = f.optString("duration").toDoubleOrNull() ?: 0.0,
            size = f.optString("size").toLongOrNull() ?: 0L,
            bitrate = f.optString("bit_rate").toLongOrNull() ?: 0L,
            video = v?.let {
                Video(
                    it.optString("codec_name"), it.optString("profile"), it.optInt("level"),
                    it.optString("pix_fmt"), it.optInt("width"), it.optInt("height"),
                    ratio(it.optString("avg_frame_rate")).takeIf { r -> r > 0 }
                        ?: ratio(it.optString("r_frame_rate")),
                )
            },
            audio = a?.let {
                Audio(it.optString("codec_name"), it.optString("profile"),
                    it.optString("sample_rate").toIntOrNull() ?: 0, it.optInt("channels"),
                    it.optString("bit_rate").toIntOrNull() ?: 0)
            },
        )
    }

    private val PROFILES = setOf("Constrained Baseline", "Baseline", "Main", "High")

    private fun videoOk(v: Video) = v.codec == "h264" && v.profile in PROFILES &&
        v.pix == "yuv420p" && v.level <= 41 && v.shortSide <= 1088 && v.longSide <= 1920 &&
        (v.fps <= 30.5 || (v.fps <= 60.5 && v.shortSide <= 720))

    private fun audioOk(a: Audio?) = a == null || (a.codec == "aac" &&
        (a.profile == "LC" || a.profile.isEmpty()) && a.rate <= 48000 && a.channels <= 2)

    /** تصغيرٌ لا يُكبِّر، وأبعادٌ زوجيّة، وسقفُ الإطارات. */
    private fun filters(v: Video, side: Int, maxFps: Int): String = buildList {
        if (v.shortSide > side) add(if (v.width >= v.height) "scale=-2:$side" else "scale=$side:-2")
        else if (v.width % 2 != 0 || v.height % 2 != 0) add("scale=trunc(iw/2)*2:trunc(ih/2)*2")
        if (v.fps > maxFps + 0.5) add("fps=$maxFps")
        add("format=yuv420p")
    }.joinToString(",")

    private fun h264(v: Video, side: Int, rate: List<String>): List<String> {
        val out = minOf(v.shortSide, side)
        val maxFps = if (out <= 720) 60 else 30
        val level = if (out <= 720 && v.fps <= 30.5) "3.1" else "4.1"
        // ‏veryfast لا medium: المعالجُ معالجُ هاتف، والفرقُ في الحجمِ أقلُّ من الفرقِ في الزمن
        return listOf("-vf", filters(v, side, maxFps), "-c:v", "libx264", "-preset", "veryfast") + rate +
            listOf("-profile:v", "high", "-level:v", level)
    }

    private fun capped(crf: Int, side: Int): List<String> {
        val m = if (side <= 480) 4 else if (side <= 720) 8 else 16
        return listOf("-crf", "$crf", "-maxrate", "${m}M", "-bufsize", "${m * 2}M")
    }

    private fun aac(k: Int) = listOf("-c:a", "aac", "-b:a", "${k}k", "-ac", "2", "-ar", "44100")

    private val MAPS = listOf("-map", "0:V:0", "-map", "0:a:0?")
    private val MP4_TAIL = listOf("-sn", "-dn", "-map_metadata", "0", "-movflags", "+faststart", "-f", "mp4")

    /**
     * يجعلُ [file] صالحاً لكلِّ جهاز، ويُعيدُ الملفَّ نفسَه إن كانَ صالحاً أو تعذّرَ تحويلُه:
     * ملفٌّ يعملُ على الهاتفِ وحدَه خيرٌ من لا شيء.
     */
    fun makeUniversal(
        context: Context, file: File,
        onProcess: (Process) -> Unit, onPercent: (Float) -> Unit,
    ): File {
        val info = probe(context, file) ?: return file
        val v = info.video ?: return file
        val vOk = videoOk(v); val aOk = audioOk(info.audio)
        val isMp4 = file.extension.equals("mp4", true) && "mp4" in info.format
        if (vOk && aOk && isMp4) return file

        val out = File(file.parentFile, "universal-${file.nameWithoutExtension}.temp")
        val args = listOf("-i", file.absolutePath) + MAPS +
            (if (vOk) listOf("-c:v", "copy", "-tag:v", "avc1")
             else h264(v, 1080, capped(21, minOf(v.shortSide, 1080)))) +
            (if (info.audio == null) emptyList() else if (aOk) listOf("-c:a", "copy") else aac(160)) +
            MP4_TAIL
        return try {
            encode(context, args, info.duration, out, onProcess, onPercent)
            val final = File(file.parentFile, "${file.nameWithoutExtension}.mp4")
            file.delete()
            if (out.renameTo(final)) final else out
        } catch (e: Throwable) {
            out.delete()
            file
        }
    }

    /** يُقلِّصُ [input] إلى [output]. يرمي [ALREADY_SMALL] إن لم يصغُر. */
    fun shrink(
        context: Context, input: File, output: File, want: Shrink,
        onProcess: (Process) -> Unit, onPercent: (Float) -> Unit,
    ) {
        val info = probe(context, input) ?: error("could not read the chosen file")
        val duration = info.duration.coerceAtLeast(1.0)
        val target = want.targetMb * 1_048_576L
        if (target > 0 && input.length() <= target) error(ALREADY_SMALL)
        val head = listOf("-i", input.absolutePath)
        val v = info.video

        val args = if (v == null) {
            if (info.audio == null) error("could not read the chosen file")
            val k = if (target > 0) (target * 8 * 0.96 / duration / 1000).toInt().coerceAtMost(320)
                    else want.level.audioK
            if (k < 24) error(TARGET_TOO_SMALL)
            if (info.bitrate > 0 && info.bitrate / 1000 <= k * 1.05) error(ALREADY_SMALL)
            head + listOf("-map", "0:a:0", "-map_metadata", "0") +
                (if (output.extension.equals("mp3", true)) listOf("-c:a", "libmp3lame", "-b:a", "${k}k", "-f", "mp3")
                 else aac(k) + listOf("-movflags", "+faststart", "-f", "mp4"))
        } else if (target > 0) {
            // مرورٌ واحدٌ لا اثنان: الثاني يُضاعفُ الزمنَ والبطّاريّة، والهامشُ يمتصُّ الفرق
            val total = target * 8 * 0.92 / duration
            val ak = if (info.audio != null) (total * 0.12 / 1000).toInt().coerceIn(32, 128) else 0
            val bps = (total - ak * 1000).toLong()
            if (bps < 40_000) error(TARGET_TOO_SMALL)
            val rate = listOf("-b:v", "$bps", "-maxrate", "${bps * 5 / 4}", "-bufsize", "${bps * 2}")
            head + MAPS + h264(v, sideFor(v, bps), rate) + (if (ak > 0) aac(ak) else emptyList()) + MP4_TAIL
        } else {
            val lv = want.level
            val ak = info.audio?.bitrate?.takeIf { it > 0 }?.let { minOf(lv.audioK, it / 1000 + 1) } ?: lv.audioK
            head + MAPS + h264(v, lv.side, capped(lv.crf, lv.side)) +
                (if (info.audio != null) aac(ak.coerceAtLeast(32)) else emptyList()) + MP4_TAIL
        }
        encode(context, args, duration, output, onProcess, onPercent)
        if (output.length() >= input.length()) { output.delete(); error(ALREADY_SMALL) }
    }

    /** أكبرُ بعدٍ يبقى معه الفيديو مقبولاً في هذا المعدَّل. */
    private fun sideFor(v: Video, bps: Long): Int {
        val fps = v.fps.coerceIn(1.0, 60.0)
        val aspect = v.longSide.toDouble() / v.shortSide.coerceAtLeast(1)
        return listOf(1080, 720, 480, 360).firstOrNull {
            it <= v.shortSide && bps / (it * it * aspect * fps) >= 0.045
        } ?: 240
    }

    private fun encode(
        context: Context, args: List<String>, duration: Double, output: File,
        onProcess: (Process) -> Unit, onPercent: (Float) -> Unit,
    ) {
        val p = env(context, "libffmpeg.so", listOf("-y", "-nostdin", "-hide_banner") + args + output.absolutePath)
            .redirectErrorStream(true).start()
        onProcess(p)
        val tail = ArrayDeque<String>()
        p.inputStream.bufferedReader().forEachLine { line ->
            if (tail.size >= 30) tail.removeFirst()
            tail.addLast(line)
            Trimmer.progressSeconds(line)?.let {
                if (duration > 0) onPercent((it / duration * 100).toFloat().coerceIn(0f, 100f))
            }
        }
        val code = p.waitFor()
        if (code != 0 || output.length() == 0L) {
            output.delete()
            error("ffmpeg failed (exit $code)\n${tail.joinToString("\n").takeLast(600)}")
        }
    }

    fun sizeText(bytes: Long): String = when {
        bytes >= 1L shl 30 -> String.format(Locale.ROOT, "%.2f GB", bytes / (1L shl 30).toDouble())
        bytes >= 1L shl 20 -> String.format(Locale.ROOT, "%.1f MB", bytes / (1L shl 20).toDouble())
        bytes >= 1L shl 10 -> String.format(Locale.ROOT, "%.0f KB", bytes / (1L shl 10).toDouble())
        else -> "$bytes B"
    }
}

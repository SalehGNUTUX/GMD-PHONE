package com.gnutux.gmd.download

import android.content.Context
import android.os.Environment
import com.gnutux.gmd.media.Codec
import com.gnutux.gmd.media.Trimmer
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLException
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * مقطعٌ زمنيٌّ يُقتَصُّ من المادّة.
 *
 * القطعُ يقعُ عند أقربِ إطارٍ مفتاحيّ، فقد يزيدُ المقطعُ ثانيةً أو ينقصُها. وإجبارُ
 * الإطاراتِ (‏`--force-keyframes-at-cuts`) يُدقّقُ الحدَّ لكنّه يُعيدُ الترميزَ كاملاً،
 * وذلك على الهاتفِ دقائقُ من المعالجةِ ونصيبٌ من البطّاريّة لأجلِ جزءٍ من الثانية.
 */
data class Section(val startSec: Int, val endSec: Int) {
    val valid: Boolean get() = startSec >= 0 && endSec > startSec
    fun toArg(): String = "*$startSec-$endSec"
    fun startClock(): String = clock(startSec)
    fun endClock(): String = clock(endSec)

    private fun clock(t: Int): String =
        "%02d:%02d:%02d".format(Locale.ROOT, t / 3600, (t % 3600) / 60, t % 60)
}

/** عنصرٌ واحدٌ في قائمةِ تشغيل، كما يراه المستخدمُ قبلَ أن يختار. */
data class PlaylistEntry(val index: Int, val title: String, val duration: String)

/** قائمةُ تشغيلٍ مكتشَفةٌ خلفَ الرابط. */
data class PlaylistInfo(
    val title: String,
    val entries: List<PlaylistEntry>,
) {
    val count: Int get() = entries.size

    /**
     * اسمُ مجلَّدٍ صالحٌ لنظامِ الملفّاتِ ولـMediaStore.
     *
     * `RELATIVE_PATH` يرفضُ المحارفَ التي يرفضُها نظامُ الملفّات، وعنوانُ القائمةِ
     * يأتي من الشبكةِ فقد يحملُ أيّاً منها — وقد يكونُ فارغاً أصلاً.
     */
    fun folderName(): String {
        // والنقاطُ في الطرفَين تُقَصُّ أيضاً: `..` اسماً يصعدُ بالمسارِ خارجَ GMD،
        // واسمٌ يبدأُ بنقطةٍ مجلَّدٌ مخفيٌّ لا يراه عارضُ الملفّات
        val cleaned = title.replace(Regex("""[/\\:*?"<>|\r\n]"""), " ")
            .replace(Regex("""\s+"""), " ").trim().take(60)
            .trim { it == '.' || it.isWhitespace() }
        return cleaned.takeUnless { it.isBlank() || it == "." || it == ".." } ?: "playlist"
    }
}

/** ما يُطلَبُ تنزيلُه من قائمةِ تشغيل: مؤشّراتُ العناصرِ ومجلَّدُها. */
data class PlaylistJob(val folder: String, val items: List<Int>) {
    /** صيغةُ `--playlist-items`: أرقامٌ مفصولةٌ بفواصل. */
    fun toArg(): String = items.joinToString(",")
}

/** ما يريده المستخدم: فيديو بجودة، أو صوت بصيغة، وقد يريد جزءاً منه. */
sealed interface Job {
    val url: String
    val section: Section?
    val playlist: PlaylistJob?

    data class Video(
        override val url: String,
        val quality: Quality,
        val container: VideoFormat = VideoFormat.MP4,
        override val section: Section? = null,
        override val playlist: PlaylistJob? = null,
    ) : Job

    data class Audio(
        override val url: String,
        val format: AudioFormat,
        override val section: Section? = null,
        override val playlist: PlaylistJob? = null,
    ) : Job
}

/**
 * الجودةُ سقفٌ على **الضلعِ الأصغر**، لا على الارتفاع.
 *
 * كانت السلسلةُ ترشِّحُ بـ`height` وحدَه: `bv*[height<=720]+ba/best[height<=720]`.
 * وهذا صحيحٌ في الفيديو الأفقيِّ حيثُ الارتفاعُ هو الضلعُ الأصغر، وخاطئٌ في العموديِّ
 * حيثُ ينقلبُ الأمر: مقطعُ «720p» عموديّاً مقاسُه 720×1280، فارتفاعُه 1280 يتجاوزُ
 * كلَّ سقفٍ يطلبُه المستخدم — حتّى سقفَ 1080 — فلا تُطابِقُ الشرطَ صيغةٌ واحدةٌ
 * ويموتُ التنزيلُ بـ`Requested format is not available`. ومقاطعُ فيسبوك عموديّةٌ
 * في غالبِها، فظهرَ العطبُ هناك أوّلاً، لا لأنّ فيسبوك خاصٌّ بشيء.
 *
 * فتُرِكَ الترشيحُ إلى `-S res:N`، وحقلُ `res` عندَ yt-dlp هو الضلعُ الأصغرُ نفسُه،
 * فيَصحُّ في الاتّجاهَين. وهو ترتيبٌ لا شرطٌ قاطع: يُقدِّمُ الأقربَ عندَ السقفِ أو
 * دونَه، فإن لم يكن في المصدرِ إلّا ما فوقَه اختارَ أصغرَ ما فوقَه بدلَ أن يفشل.
 * و`[height>0]` يستبعدُ الصيغَ التي لا تُعلِنُ مقاسَها (‏`sd`/`hd` في فيسبوك) من
 * التفضيلِ الأوّل، لأنّ المجهولَ يتصدّرُ ترتيبَ `res` زوراً، ويُبقيها احتياطاً أخيراً.
 */
private const val CAPPED = "bv*[height>0]+ba/b[height>0]/bv*+ba/b"

/**
 * ما تفكُّه الأجهزةُ كلُّها: H.264 حتّى المستوى 4.1 مع AAC. ويُطلَبُ أوّلاً مع MP4 فلا يلزمُ
 * ترميزٌ في الهاتف؛ ومقطعُ 1080p بستّينَ إطاراً (المستوى 4.2) يُستبدَلُ به 720p لهذا.
 * فإن لم يوجد أُخِذَ الأقربُ وحوَّلَه [com.gnutux.gmd.media.Codec].
 */
private const val UNIVERSAL =
    "bv*[vcodec~='^avc1\\.(42|4[dD]|64)[0-9a-fA-F]{2}([01][0-9a-fA-F]|2[0-9])$']+ba[acodec^=mp4a]"

enum class Quality(val selector: String, val sort: String?, val label: String) {
    BEST("bv*+ba/b", null, "qbest"),
    P1080(CAPPED, "res:1080", "q1080"),
    P720(CAPPED, "res:720", "q720"),
    P480(CAPPED, "res:480", "q480"),
}

/**
 * حاويةُ الفيديو الناتجة.
 *
 * والدمجُ لا الترميزُ من جديد: `--merge-output-format` يُعيدُ تغليفَ التيّارَين في
 * حاويةٍ أخرى — عملُ ثوانٍ — بينما إعادةُ الترميزِ دقائقُ على الهاتفِ ونصيبٌ من
 * البطّاريّةِ وخسارةٌ في الجودة. ولذلك تُفضَّلُ الصيغةُ في **الاختيارِ** أيضاً
 * (‏`ext:` في ترتيبِ yt-dlp) فيُنتقى تيّارٌ لا يحتاجُ تغليفاً أصلاً.
 *
 * و[BEST] لا يفرضُ شيئاً: يأخذُ ما يُعطيه الموقعُ كما هو، وهو أسرعُ ما يكون.
 */
enum class VideoFormat(val ext: String?, val sortKey: String?) {
    BEST(null, null),
    // والمفتاحُ ترميزٌ لا امتداد: `ext:mp4` كانَ يقبلُ AV1 وVP9 داخلَ MP4، فيرفضُه التلفاز
    MP4("mp4", "vcodec:h264,fps:30,acodec:aac"),
    WEBM("webm", "vext:webm,acodec:opus"),
    // مصفوفة Matroska تقبلُ كلَّ ترميزٍ فلا تحتاجُ تفضيلاً في الاختيار
    MKV("mkv", null),
}

enum class AudioFormat(val ext: String) {
    MP3("mp3"), M4A("m4a"), OPUS("opus"), FLAC("flac"), WAV("wav"), VORBIS("vorbis"),
}

data class MediaInfo(
    val title: String,
    val uploader: String,
    val duration: String,
    val resolution: String,
    val ext: String,
    val views: String,
    val thumbnail: String?,
    /** نصُّ صندوقِ الوصفِ كما كتبَه صاحبُه؛ فارغٌ إن لم يكن. */
    val description: String = "",
)

/** عنوانُ رابطٍ ونصُّ وصفِه، مقطعاً كانَ أو قائمةً أو منشوراً. */
data class MediaText(val title: String, val description: String)

/**
 * ما يُؤخَذُ من المقطعِ غيرَ صوتِه وصورتِه. واسمُ الثابتِ يُحفَظُ في `choice` من السجلّ،
 * ومدخلُه فيه ملفٌّ (`isFile`) لأنّه يُحفَظُ في `Download/GMD` مثلَه.
 */
enum class Extra {
    SUBS, COVER, COMPLETE;
    companion object { fun of(choice: String): Extra? = entries.firstOrNull { it.name == choice } }
}

/**
 * غلافٌ حول yt-dlp. لا نبني هنا نصَّ أمرٍ ولا نمرّر شيئاً عبر صدفة: كلُّ قيمةٍ من
 * المستخدم — الرابطُ قبلَ غيرِه — تدخل خانةً مستقلّةً في YoutubeDLRequest، فينتفي
 * حقنُ الأوامر من أصله لا بالهروب منه. وهو الدرس نفسه الذي فُرِض على نسخة سطح
 * المكتب في 26.9.0، وهنا تفرضه بنيةُ المكتبة مجّاناً.
 */
object Downloader {

    /**
     * مجلَّد عملٍ خاصّ بالتطبيق؛ النقل إلى معرض الوسائط يجري بعد الاكتمال.
     *
     * ولكلِّ مهمّةٍ مجلَّدُها باسمِ معرِّفِها: كانَ المجلَّدُ واحداً يُمسَحُ في مطلعِ كلِّ تنزيل، فلو
     * جرى تنزيلان معاً محا أحدُهما ما نزّلَه الآخرُ لتوِّه.
     */
    fun stagingDir(context: Context, name: String = "video"): File =
        File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "staging/$name")
            .apply { mkdirs() }

    fun dropStaging(context: Context, name: String) {
        runCatching { stagingDir(context, name).deleteRecursively() }
    }

    /** بقايا تشغيلٍ قُتِلَ في منتصفِه. ولا يُمَسُّ مجلَّدُ الاقتصاص: له خدمتُه. */
    fun sweepStaging(context: Context) {
        runCatching {
            stagingDir(context, "trim").parentFile?.listFiles()
                ?.filter { it.name != "trim" }?.forEach { it.deleteRecursively() }
        }
    }

    /**
     * نوعُ المهمّة: أقسامٌ مستقلّةٌ في الواجهةِ تعملُ معاً. و[FILE] رابطٌ مباشرٌ يُنزَّلُ
     * كما هو بلا yt-dlp ويُحفَظُ في `Download/GMD`. و[EXTRA] ترجماتٌ أو غلافٌ أو الكلُّ معاً.
     */
    enum class Kind { VIDEO, AUDIO, FILE, EXTRA }

    val Job.kind: Kind get() = if (this is Job.Audio) Kind.AUDIO else Kind.VIDEO

    /**
     * ما يجري الآنَ فعلاً، لا نسبةٌ مجرّدةٌ لا يُدرى ممَّ هي.
     *
     * التنزيلُ ليس كلَّ العمل: يعقبُه استخراجُ صوتٍ أو تجميعُ تيّارَين ثمّ نقلٌ إلى
     * المعرض. وكانَ الشريطُ يقفُ عندَ 100٪ في هذه المراحلِ بلا كلمة، فيظنُّ
     * المستخدمُ أنّ البرنامجَ تجمّدَ وقد يُلغي عملاً كادَ يتمّ.
     */
    enum class Phase { DOWNLOADING, CONVERTING, MERGING, SAVING }

    /**
     * يقرأُ سطرَ yt-dlp فيعرفُ المرحلةَ وموضعَ العنصرِ من القائمة.
     *
     * والقراءةُ من الخرجِ لا من المكتبة: نداءُ التقدُّمِ لا يُعطي إلّا نسبةً ومدّةً
     * متبقّية، وهما يخصّانِ التنزيلَ وحدَه ويجمُدانِ فيما بعدَه.
     */
    object Watch {
        private val ITEM = Regex("""Downloading (?:item|video) (\d+) of (\d+)""")

        fun phaseOf(line: String): Phase? = when {
            line.contains("[ExtractAudio]") -> Phase.CONVERTING
            line.contains("[Merger]") -> Phase.MERGING
            line.contains("[VideoConvertor]") || line.contains("[Fixup") -> Phase.CONVERTING
            line.contains("[download]") -> Phase.DOWNLOADING
            else -> null
        }

        /** رقمُ العنصرِ الجاري وعدَدُ القائمةِ كما يُعلنُهما yt-dlp. */
        fun itemOf(line: String): Pair<Int, Int>? =
            ITEM.find(line)?.destructured?.let { (i, n) -> i.toInt() to n.toInt() }
    }

    // ── تبديلُ yt-dlp من تحتِ من يعملُ به ─────────────────────────────────────
    /** من يعملُ الآنَ بـyt-dlp. التحديثُ يمحو المجلَّدَ ويكتبُه، فلا يجري وأحدٌ فيه. */
    private val users = java.util.concurrent.atomic.AtomicInteger(0)
    /** يُمسِكُه التحديثُ حتّى يتمّ، فمن طلبَ العملَ أثناءَه انتظرَ ثوانيَ ولم يسقط. */
    private val toolGate = kotlinx.coroutines.sync.Mutex()

    private suspend fun <T> usingTool(block: suspend () -> T): T {
        toolGate.withLock { users.incrementAndGet() }
        try { return block() } finally { users.decrementAndGet() }
    }

    /** العنوانُ والوصفُ بلا تنزيل. والقائمةُ بعنوانِها ووصفِها هي لا بأوّلِ مقطعٍ فيها. */
    suspend fun fetchText(url: String): Result<MediaText> = withContext(Dispatchers.IO) {
        runCatching {
            val request = YoutubeDLRequest(sanitize(url)).apply {
                addOption("--dump-single-json")
                addOption("--flat-playlist")
                addOption("--no-playlist")
                addOption("--no-warnings")
            }
            val o = JSONObject(usingTool { YoutubeDL.getInstance().execute(request).out })
            fun text(key: String) = if (o.isNull(key)) "" else o.optString(key)
            MediaText(text("title"), text("description"))
        }
    }

    suspend fun fetchInfo(url: String): Result<MediaInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val info = usingTool { YoutubeDL.getInstance().getInfo(sanitize(url)) }
            MediaInfo(
                title = info.title ?: "—",
                uploader = info.uploader ?: "—",
                duration = formatDuration(info.duration),
                resolution = info.resolution ?: "—",
                ext = info.ext ?: "—",
                views = info.viewCount?.toString() ?: "—",
                thumbnail = info.thumbnail,
                description = info.description.orEmpty(),
            )
        }
    }

    /**
     * يكشفُ ما إذا كان الرابطُ قائمةَ تشغيل، ويُعيدُ عناصرَها بلا تنزيلِ شيء.
     *
     * `--flat-playlist` يمنعُ yt-dlp من زيارةِ كلِّ عنصرٍ على حدة، فقائمةٌ فيها مئةُ
     * مقطعٍ تُكشَفُ بطلبٍ واحدٍ لا بمئة. ويُعادُ `null` إن كان الرابطُ مقطعاً مفرداً.
     */
    suspend fun fetchPlaylist(url: String): PlaylistInfo? = withContext(Dispatchers.IO) {
        runCatching {
            val request = YoutubeDLRequest(sanitize(url)).apply {
                addOption("--flat-playlist")
                addOption("--dump-single-json")
                addOption("--no-warnings")
            }
            val out = usingTool { YoutubeDL.getInstance().execute(request).out }
            val root = JSONObject(out)
            val entriesJson = root.optJSONArray("entries")
            val isPlaylist = root.optString("_type") == "playlist" ||
                (entriesJson != null && entriesJson.length() > 1)
            if (!isPlaylist || entriesJson == null) return@runCatching null

            val entries = buildList {
                for (i in 0 until entriesJson.length()) {
                    val e = entriesJson.optJSONObject(i) ?: continue
                    add(
                        PlaylistEntry(
                            index = i + 1,
                            title = e.optString("title").ifBlank {
                                e.optString("id").ifBlank { "#${i + 1}" }
                            },
                            duration = e.optString("duration_string"),
                        )
                    )
                }
            }
            if (entries.size < 2) null
            else PlaylistInfo(root.optString("title"), entries)
        }.getOrNull()
    }

    /**
     * ينفّذ المهمّة ويستدعي [onProgress] بنسبةٍ مئويّةٍ ومدّةٍ متبقّية.
     * [processId] يسمح بإلغائها لاحقاً عبر [cancel].
     */
    /**
     * [onFileReady] يُنادى بكلِّ ملفٍّ اكتملَ **أثناءَ** العمل، لا بعدَ انتهائِه كلِّه.
     *
     * فقائمةُ تشغيلٍ من سبعةِ مقاطعَ كانت تبقى في مجلَّدِ العملِ حتّى ينتهيَ آخرُها،
     * ثمّ تُنقَلُ دفعةً واحدةً إلى المعرض — فلا يرى صاحبُها في المعرضِ شيئاً وقد
     * نزلَ خمسةٌ منها. والملفّاتُ المسلَّمةُ لا تعودُ في القائمةِ الأخيرةِ فلا تُنقَلُ
     * مرّتَين.
     */
    suspend fun run(
        context: Context,
        job: Job,
        processId: String,
        onProgress: (percent: Float, etaSeconds: Long, line: String) -> Unit,
        onFileReady: ((File) -> Unit)? = null,
        /** عددُ الأجزاءِ المتوازيةِ لبثٍّ مقطَّع. */
        connections: Int = 1,
        onConvert: (Float) -> Unit = {},
    ): Result<List<File>> = withContext(Dispatchers.IO) {
        fun finish(f: File): File {
            if ((job as? Job.Video)?.container != VideoFormat.MP4) return f
            val r = universal(context, f, processId, onConvert)
            stopIfCancelled(processId)
            return r
        }
        runCatching { usingTool {
            try {
                val out = stagingDir(context, processId)
                out.listFiles()?.forEach { it.deleteRecursively() }   // بقايا محاولةٍ سابقة
                stagings[processId] = out
                val failure = Failure()

                // الاقتصاصُ لا معنى له في قائمةِ تشغيل: حدٌّ زمنيٌّ واحدٌ لا يصلح
                // لمقاطعَ مختلفةِ الطول
                val section = job.section?.takeIf { it.valid && job.playlist == null }

                // رابطٌ مرفوضٌ يسقطُ هنا برسالتِه، لا بعدَ محاولةٍ تبتلعُ سببَها
                sanitize(job.url)

                // المسلك الأوّل: نطلب من الخادم الجزءَ وحدَه فلا يُنزَّل ما لا يُراد،
                // وهو على الهاتف توفيرٌ حقيقيّ في البيانات والوقت معاً.
                val first =
                    attempt(context, job, section, processId, out, failure, onProgress, onFileReady, connections)
                // قبلَ الحكمِ على المحاولةِ الأولى: سقوطُها قتلاً ليس سقوطَها فشلاً
                stopIfCancelled(processId)
                // وما سُلِّمَ أثناءَ العملِ نجاحٌ وإن خلت القائمةُ الأخيرة: قائمةٌ سقطَ
                // آخرُ عناصرِها كانت تُعَدُّ فاشلةً كلَّها وقد حُفِظَ ما قبلَه في المعرض
                if (first.isNotEmpty() || failure.delivered > 0) {
                    return@usingTool (if (section != null)
                        listOf(trim(context, first.first(), section, processId))
                    else first).map(::finish)
                }

                // ويرفض بعضُ المواقع — يوتيوب منها — أن يجلب ffmpeg نطاقاً من روابطها
                // فيردّ 403. فإن كان القصُّ مطلوباً وسقط، نزّلنا المادّةَ كاملةً ثمّ
                // اقتصصناها هنا. أبطأُ وأكثرُ بيانات، لكنّه ينجح حيث يفشل الأوّل.
                if (section == null) error(failure.message ?: "no output file was produced")

                out.listFiles()?.forEach { it.deleteRecursively() }
                val whole = attempt(context, job, null, processId, out, failure, onProgress, null, connections)
                    .firstOrNull() ?: error(failure.message ?: "no output file was produced")
                stopIfCancelled(processId)
                listOf(finish(trim(context, whole, section, processId)))
            } finally {
                release(processId)
            }
        } }
    }

    /**
     * ترجماتٌ أو غلافٌ أو الكلُّ معاً، ملفّاتٍ في مجلَّدِ العمل.
     *
     * واللغاتُ العربيّةُ والإنجليزيّةُ ولغةُ المقطعِ وحدَها: يوتيوب يعرضُ ترجمةً آليّةً بأكثرَ من
     * مئةِ لغةٍ ويردُّ من طلبَها كلَّها بـ429. و`--ignore-errors` كي لا يُضيعَ ملفُّ ترجمةٍ
     * متعذِّرٌ الفيديو الذي نزل.
     */
    suspend fun runExtra(
        context: Context, url: String, extra: Extra, processId: String, connections: Int,
        onProgress: (percent: Float, etaSeconds: Long, line: String) -> Unit,
        onConvert: (Float) -> Unit,
    ): Result<List<File>> = withContext(Dispatchers.IO) {
        runCatching { usingTool {
            try {
                val out = stagingDir(context, processId)
                out.listFiles()?.forEach { it.deleteRecursively() }
                stagings[processId] = out
                val request = YoutubeDLRequest(sanitize(url)).apply {
                    addOption("--no-mtime")
                    addOption("--no-playlist")
                    addOption("--ignore-errors")
                    addOption("-o", "${out.absolutePath}/%(title).80s.%(ext)s")
                    if (extra != Extra.COMPLETE) addOption("--skip-download")
                    if (extra != Extra.COVER) {
                        addOption("--write-subs")
                        addOption("--write-auto-subs")
                        addOption("--sub-langs", SUB_LANGS)
                        addOption("--convert-subs", "srt")
                    }
                    if (extra != Extra.SUBS) addOption("--write-thumbnail")
                    if (extra == Extra.COMPLETE) {
                        addOption("--write-description")
                        addOption("-f", "$UNIVERSAL/${Quality.P1080.selector}")
                        addOption("-S", "${Quality.P1080.sort},${VideoFormat.MP4.sortKey}")
                        addOption("--merge-output-format", "mp4")
                        if (connections > 1) addOption("--concurrent-fragments", connections)
                    }
                }
                var failure: String? = null
                try {
                    val r = YoutubeDL.getInstance().execute(request, processId) { p, eta, line -> onProgress(p, eta, line) }
                    if (r.exitCode != 0) failure = r.err.lines().lastOrNull { it.startsWith("ERROR:") }
                } catch (e: Throwable) {
                    failure = e.message ?: e::class.java.name
                }
                stopIfCancelled(processId)
                val files = out.listFiles()
                    ?.filter { it.isFile && it.length() > 0 && !WORKING.containsMatchIn(it.name) }.orEmpty()
                val isVideo = { f: File -> !IMAGE.containsMatchIn(f.name) && !SIDE.containsMatchIn(f.name) }
                // بلا الفيديو ليست «شاملة»: يُبلَّغُ سببُ سقوطِه ولا يُسلَّمُ غلافُه نجاحاً
                if (files.isEmpty() || (extra == Extra.COMPLETE && files.none(isVideo)))
                    error(failure ?: if (extra == Extra.SUBS) NO_SUBTITLES else "no output file was produced")
                files.map { f ->
                    when {
                        IMAGE.containsMatchIn(f.name) -> asJpeg(f)
                        // `.description` لا يفتحُه تطبيقٌ في الهاتف
                        f.extension == "description" -> File(f.parentFile, f.nameWithoutExtension + ".txt")
                            .takeIf { f.renameTo(it) } ?: f
                        isVideo(f) -> universal(context, f, processId, onConvert).also { stopIfCancelled(processId) }
                        else -> f
                    }
                }.sortedByDescending { it.length() }
            } finally {
                release(processId)
            }
        } }
    }

    /** أغلفةُ يوتيوب WebP، وكثيرٌ من التطبيقاتِ لا يقبلُها. ومن تعذّرَ تحويلُه بقيَ كما هو. */
    private fun asJpeg(f: File): File {
        if (!f.extension.equals("webp", ignoreCase = true)) return f
        return runCatching {
            val bitmap = android.graphics.BitmapFactory.decodeFile(f.path) ?: return f
            val jpg = File(f.parentFile, f.nameWithoutExtension + ".jpg")
            jpg.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 95, it) }
            bitmap.recycle()
            f.delete()
            jpg
        }.getOrDefault(f)
    }

    private const val SUB_LANGS = "ar([_-][A-Z]+)?,en([_-][A-Z]+)?,.*-orig"
    private val SIDE = Regex("""\.(srt|vtt|ass|ttml|srv\d|json3?|lrc|description|txt)$""", RegexOption.IGNORE_CASE)

    /** علامةٌ ثابتةٌ تقرؤها الواجهةُ فتعرضُ نصَّها المترجَم. */
    const val NO_SUBTITLES = "no subtitles were found"

    /**
     * يجعلُ الملفَّ صالحاً لكلِّ جهازٍ إن خالف. و[early] لما يُحفَظُ من قائمةٍ وبقيّتُها تنزل:
     * عمليّتاهما قد تجريانِ معاً فلكلٍّ مقبضُه.
     */
    fun universal(
        context: Context, file: File, processId: String, onPercent: (Float) -> Unit, early: Boolean = false,
    ): File {
        val key = if (early) "$processId#early" else processId
        return try {
            Codec.makeUniversal(context, file, onProcess = { trimmers[key] = it }, onPercent = onPercent)
        } finally {
            trimmers.remove(key)
        }
    }

    // ── الإلغاء ──────────────────────────────────────────────────────────────

    /**
     * إلغاءُ مهمّةٍ بعينِها، ويُعرَفُ بمعرِّفِها لا بكونِها «الجاريةَ الآن»: قسمُ
     * الفيديو وقسمُ الصوتِ يعملانِ معاً.
     *
     * وقتلُ عمليّةِ yt-dlp وحدَه لم يكن إلغاءً:
     *
     * - `attempt` يبتلعُ كلَّ خطأٍ ويُعيدُ قائمةً فارغة، فلا يُفرَّقُ بينَ محاولةٍ
     *   سقطت وبينَ محاولةٍ قتلَها المستخدم. وفي مهمّةٍ فيها اقتصاصٌ يعني ذلك أنّ
     *   الإلغاءَ كانَ **يبدأُ تنزيلاً جديداً**: المسلكُ الأوّلُ «فشل» فيُسلَكُ
     *   الثاني، وهو تنزيلُ المادّةِ كاملةً. فالزرُّ الذي ضغطَه صاحبُه ليوقفَ العملَ
     *   كانَ يُضاعِفُه.
     * - ومرحلةُ القصِّ ليست yt-dlp أصلاً بل ffmpeg بـ`ProcessBuilder`، ولا يعرفُها
     *   `destroyProcessById` بحال.
     *
     * فالعَلَمُ هو المرجع: يُرفَعُ هنا، ويُستشارُ بينَ كلِّ مرحلتَين في [run]،
     * وتُقتَلُ معه العمليّتانِ كلتاهما.
     */
    fun cancel(processId: String) {
        cancelled.add(processId)
        // أبناءُ yt-dlp يُجمَعونَ **قبلَ** قتلِه: المكتبةُ تقتلُ عمليّةَ بايثون وحدَها،
        // فيبقى ffmpeg الذي شغّلَه يتيماً يكتبُ في مجلَّدِ العملِ دقائقَ بعدَ الإلغاء
        val orphans = stagings[processId]?.let { runCatching { workersOf(it) }.getOrNull() }.orEmpty()
        runCatching { YoutubeDL.getInstance().destroyProcessById(processId) }
        runCatching { trimmers.remove(processId)?.destroy() }
        runCatching { trimmers.remove("$processId#early")?.destroy() }
        orphans.forEach { pid -> runCatching { android.os.Process.killProcess(pid) } }
    }

    /**
     * عمليّاتُ التطبيقِ التي تعملُ في مجلَّدِ العملِ هذا: بايثون نفسُه — في وسائطِه
     * `-o` بمسارِ المجلَّد — وffmpeg الذي يكتبُ ناتجَه فيه.
     *
     * والتمييزُ بالمجلَّدِ لا بقرابةِ العمليّات: لكلِّ مهمّةٍ مجلَّدُها، فلا يُقتَلُ
     * ffmpeg تنزيلٍ آخرَ يجري في القسمِ الثاني. و`/proc` لا يُري التطبيقَ إلّا
     * عمليّاتِه، و`killProcess` لا يقتلُ إلّا ما كانَ من مستخدمِه.
     */
    private fun workersOf(dir: File): List<Int> {
        val marker = dir.absolutePath + "/"
        val self = android.os.Process.myPid()
        return File("/proc").listFiles().orEmpty().mapNotNull { d ->
            val pid = d.name.toIntOrNull() ?: return@mapNotNull null
            if (pid == self) return@mapNotNull null
            val cmd = runCatching { File(d, "cmdline").readBytes() }.getOrNull()
                ?: return@mapNotNull null
            pid.takeIf { String(cmd).replace('\u0000', ' ').contains(marker) }
        }
    }

    /** مجلَّدُ عملِ كلِّ مهمّةٍ جارية، ليُعرَفَ به ما شغّلَته من عمليّات. */
    private val stagings = ConcurrentHashMap<String, File>()

    private class Cancelled : Exception("cancelled")

    private fun stopIfCancelled(processId: String) {
        if (processId in cancelled) throw Cancelled()
    }

    /** المهامُّ التي طُلِبَ إلغاؤها، ويُمحى المعرِّفُ عندَ انتهائِها. */
    private val cancelled: MutableSet<String> =
        java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    /** عمليّةُ ffmpeg التابعةُ لكلِّ مهمّة، لتُقتَلَ بمعرِّفِ صاحبتِها لا بغيرِه. */
    private val trimmers = ConcurrentHashMap<String, Process>()

    private fun release(processId: String) {
        cancelled.remove(processId)
        stagings.remove(processId)
        trimmers.remove(processId)
    }

    /**
     * خطأُ آخرِ محاولةٍ داخليّة، ليُبلَّغَ عنه بدلَ رسالةٍ عامّة.
     *
     * وهو صندوقٌ لكلِّ مهمّةٍ لا حقلٌ في الكائنِ المفرد: مهمّتانِ تجريانِ معاً كانتا
     * تتشاركانِ حقلاً واحداً، فيُنسَبُ خطأُ إحداهما إلى الأخرى.
     */
    private class Failure {
        @Volatile var message: String? = null
        /** عددُ ما سُلِّمَ أثناءَ العملِ عبرَ `onFileReady`؛ لا يعودُ في القائمةِ الأخيرة. */
        @Volatile var delivered: Int = 0
    }

    /** محاولةُ تنزيلٍ واحدة؛ تُعيد الملفّاتِ الناتجةَ أو قائمةً فارغةً إن فشلت. */
    private fun attempt(
        context: Context,
        job: Job,
        section: Section?,
        processId: String,
        out: File,
        failure: Failure,
        onProgress: (Float, Long, String) -> Unit,
        onFileReady: ((File) -> Unit)? = null,
        connections: Int = 1,
    ): List<File> {
        /** ما سُلِّمَ أثناءَ العمل، فلا يُسلَّمُ ثانيةً في النهاية. */
        val delivered = java.util.Collections.synchronizedSet(HashSet<String>())
        val request = YoutubeDLRequest(sanitize(job.url)).apply {
            addOption("--no-mtime")
            if (connections > 1) addOption("--concurrent-fragments", connections)
            if (job.playlist != null) {
                // ترتيبُ العناصرِ يُكتَبُ في الاسم، فيبقى ترتيبُ القائمةِ ظاهراً في
                // المجلَّد مهما رتّبَه عارضُ الوسائطِ أبجديّاً
                addOption("-o", "${out.absolutePath}/%(playlist_index)02d - %(title).60s.%(ext)s")
                addOption("--yes-playlist")
                addOption("--playlist-items", job.playlist!!.toArg())
                // فشلُ عنصرٍ لا يُسقِطُ القائمةَ كلَّها
                addOption("--ignore-errors")
                // في مجلَّدٍ تحتَ مجلَّدِ العمل كي لا يُسلَّمَ مع المقاطع
                File(out, "state").mkdirs()
                addOption("--download-archive", File(out, "state/done.txt").absolutePath)
            } else {
                addOption("-o", "${out.absolutePath}/%(title).80s.%(ext)s")
                addOption("--no-playlist")
            }
            section?.let { addOption("--download-sections", it.toArg()) }
            when (job) {
                is Job.Video -> {
                    addOption("-f",
                        if (job.container == VideoFormat.MP4) "$UNIVERSAL/${job.quality.selector}"
                        else job.quality.selector)
                    // ترتيبٌ واحدٌ يجمعُ القيدَين: yt-dlp يقبلُ `-S` مرّةً واحدةً
                    // بقائمةٍ مفصولةٍ بفواصل، وتكرارُ الخيارِ يُلغي أوّلَه
                    val sort = listOfNotNull(job.quality.sort, job.container.sortKey)
                    if (sort.isNotEmpty()) addOption("-S", sort.joinToString(","))
                    job.container.ext?.let { addOption("--merge-output-format", it) }
                }
                is Job.Audio -> {
                    addOption("--extract-audio")
                    addOption("--audio-format", job.format.ext)
                    if (job.format == AudioFormat.MP3) addOption("--audio-quality", "0")
                    // الغلافُ صورةً إلى جانبِ المقطع، لا مدموجاً فيه: الدمجُ عملٌ
                    // بعدَ المعالجةِ يفشلُ على بعضِ الصيغِ فيُعَدُّ التنزيلُ كلُّه
                    // فاشلاً وقد كُتِبَ الملفُّ فعلاً. وكتابةُ الصورةِ إن خابت
                    // فتحذيرٌ لا خطأ. و[CoverStore] يتبنّاها بعدَ الحفظِ ويمحوها.
                    addOption("--write-thumbnail")
                }
            }
        }

        val items = job.playlist?.items
        return try {
            // المكتبةُ ترمي عندَ كلِّ رمزِ خروجٍ غيرِ صفر، ولو سقطَ عنصرٌ واحدٌ من قائمةٍ
            // نجحَ باقيها — فكانَ ما اكتملَ بعدَ آخرِ تسليمٍ يُمحى مع مجلَّدِ العمل
            fun once(): Int = try {
                YoutubeDL.getInstance().execute(request, processId) { p, eta, line ->
                    onProgress(p, eta, line)
                    // انتقالُ العنصرِ إعلانٌ بأنّ ما قبلَه تمَّ: يُسلَّمُ الآنَ ولا
                    // يُنتظَرُ به آخرُ القائمة
                    if (onFileReady != null && items != null) {
                        Watch.itemOf(line)?.let {
                            sweep(out, delivered, onFileReady)
                        }
                    }
                }.exitCode
            } catch (e: YoutubeDLException) {
                if (items == null || processId in cancelled) throw e
                failure.message = e.message
                1
            }
            var code = once()
            // ما تعذّرَ من القائمةِ يُعادُ مرّةً من تلقائِه، وما اكتملَ يُتخطّى بالأرشيف
            if (items != null && code != 0 && processId !in cancelled) {
                if (onFileReady != null) sweep(out, delivered, onFileReady)
                code = once()
            }
            val produced = out.listFiles()
                ?.filter { it.isFile && it.length() > 0 && !WORKING.containsMatchIn(it.name) }
                ?.filter { !IMAGE.containsMatchIn(it.name) }
                ?.filter { it.name !in delivered }
                ?.sortedBy { it.name }
                .orEmpty()

            // النجاح يُقاس برمز الخروج ووجود ملفٍّ فعليّ — لا بالبحث عن كلمة "error"
            // في الخرج، فـ yt-dlp يطبعها على محاولةٍ فاشلةٍ ثمّ ينجح بالتالية.
            // وفي قائمةِ التشغيل يُمرَّر `--ignore-errors` فيخرج برمزٍ غيرِ صفرٍ وقد
            // نجح بعضُها، فما نزل يُحفَظ ولا يُهدَر لأجل ما سقط.
            if (code != 0 && produced.isEmpty() && delivered.isEmpty()) {
                failure.message = failure.message ?: "yt-dlp exited with $code"
                return emptyList()
            }
            if (produced.isEmpty() && delivered.isEmpty()) failure.message = failure.message ?: "no output file was produced"
            produced
        } catch (e: Throwable) {
            failure.message = e.message ?: e::class.java.name
            emptyList()
        } finally {
            failure.delivered = delivered.size
        }
    }

    /**
     * يُسلّمُ ما تمَّ من عناصرِ القائمةِ أوّلاً بأوّل، ولا يمسُّ ما يجري.
     *
     * ويُستدعى لحظةَ إعلانِ yt-dlp عنصراً جديداً، وهي اللحظةُ التي فرغَ فيها ممّا
     * قبلَه **تنزيلاً وما بعدَ معالجةٍ معاً** — يستخرجُ الصوتَ ويُجمّعُ التيّاراتِ
     * ويمحو وسائطَه ثمّ ينتقل. فكلُّ ملفٍّ في مجلَّدِ العملِ حينَها تامٌّ، ولا
     * يُستثنى إلّا ما تُعلِنُ لاحقتُه أنّه قيدُ العمل (`.part` و`.f137.mp4`) وصورُ
     * الأغلفة.
     *
     * وكانَ التمييزُ برقمِ العنصرِ في أوّلِ الاسمِ (`07 - العنوان.mp3`) مقيساً على
     * ما اختارَه المستخدمُ من القائمة. وذلك يصحُّ في قائمةٍ مسطَّحةٍ ويسقطُ في
     * **قناة**: القناةُ قوائمُ داخلَ قائمة (مقاطعُ وShorts)، فالمختارُ عنصرانِ
     * بينما الملفّاتُ تُرقَّمُ بترتيبِها في القائمةِ الداخليّةِ إلى 253 — فلا
     * يُسلَّمُ منها إلّا `01` و`02` ويبقى الباقي حبيسَ مجلَّدِ العملِ حتّى تنتهيَ
     * القناةُ كلُّها.
     */
    private fun sweep(
        out: File,
        delivered: MutableSet<String>,
        onFileReady: (File) -> Unit,
    ) {
        out.listFiles()?.forEach { f ->
            if (!f.isFile || f.length() == 0L) return@forEach
            if (f.name in delivered) return@forEach
            if (WORKING.containsMatchIn(f.name)) return@forEach
            if (IMAGE.containsMatchIn(f.name)) return@forEach
            delivered.add(f.name)
            // وقد يصيرُ MP4 بعدَ تحويلِه، فلا يُسلَّمُ ثانيةً باسمِه الجديد
            delivered.add("${f.nameWithoutExtension}.mp4")
            onFileReady(f)
        }
    }

    /** لواحقُ عملٍ جارٍ أو قِطَعٍ لم تُجمَّع بعد. */
    private val WORKING = Regex("""\.(part|ytdl|temp|f\d+\.[a-z0-9]+)$""")

    /** صورةُ الغلافِ ليست مقطعاً: تُتبنّى غلافاً ولا تُنقَلُ إلى المعرض. */
    private val IMAGE = Regex("""\.(webp|jpe?g|png)$""", RegexOption.IGNORE_CASE)

    /**
     * يقتصُّ المقطعَ من ملفٍّ منزَّلٍ كاملاً.
     *
     * والعملُ نفسُه يقعُ حينَ يقتصُّ المستخدمُ ملفّاً من جهازِه، فاستدعاءُ ffmpeg
     * مشترَكٌ في [Trimmer] لا منسوخٌ هنا: علّةٌ في وُسَطائه تُصلَحُ مرّةً للمسلكَين.
     */
    private fun trim(context: Context, input: File, section: Section, processId: String): File {
        val output = File(input.parentFile, "clip-${input.name}")
        try {
            // مقبضُ العمليّةِ يُحفَظُ باسمِ المهمّة: [cancel] لا يقتلُ ffmpeg غيرِها
            Trimmer.cut(context, input, section, output, onProcess = { trimmers[processId] = it })
        } catch (e: Throwable) {
            // قتلُ العمليّةِ يُخرِجُ ffmpeg برمزٍ غيرِ صفر، فيبدو عطباً وهو إلغاء
            stopIfCancelled(processId)
            throw e
        } finally {
            trimmers.remove(processId)
        }
        stopIfCancelled(processId)
        input.delete()
        return output
    }

    /** يُحدِّث ثنائيّ yt-dlp نفسه — الجزء الذي يحتاج تحديثاً أسبوعيّاً. */
    suspend fun updateYtDlp(context: Context): Result<ToolUpdate> = withContext(Dispatchers.IO) {
        runCatching {
            toolGate.withLock {
                if (users.get() > 0) return@withLock ToolUpdate.BUSY
                when (YoutubeDL.getInstance().updateYoutubeDL(context, YoutubeDL.UpdateChannel.STABLE)) {
                    YoutubeDL.UpdateStatus.DONE -> ToolUpdate.UPDATED
                    else -> ToolUpdate.CURRENT
                }
            }
        }
    }

    /** [BUSY] تنزيلٌ يعملُ بالنسخةِ الحاليّة، فيُعادُ في المرّةِ التالية. */
    enum class ToolUpdate { UPDATED, CURRENT, BUSY }

    /**
     * التحديثُ الذي لا يطلبُه أحد: عندَ كلِّ فتحٍ وفي الفحصِ الدوريّ. ولا يُسألُ أكثرَ من مرّةٍ كلَّ
     * عشرِ دقائق، فواجهةُ GitHub تعدُّ الطلبات.
     */
    suspend fun autoUpdateYtDlp(context: Context): ToolUpdate? {
        val settings = com.gnutux.gmd.data.Settings(context)
        if (!settings.autoTools.first()) return null
        if (System.currentTimeMillis() - settings.lastToolUpdate.first() <
            com.gnutux.gmd.data.Settings.OPEN_INTERVAL_MS) return null
        val r = updateYtDlp(context).getOrNull() ?: return null
        if (r != ToolUpdate.BUSY) settings.markToolUpdated()
        return r
    }

    suspend fun version(context: Context): String? = withContext(Dispatchers.IO) {
        runCatching { YoutubeDL.getInstance().version(context) }.getOrNull()
    }

    /**
     * يمنع رابطاً يبدأ بشَرطة من أن يُقرأ خياراً، ويقصّ الفراغ المحيط.
     *
     * و`removePrefix` كانَ يُزيلُ شرطةً واحدة، فـ`--exec` يصيرُ `-exec` ويبقى خياراً.
     * والقصُّ وحدَه لا يكفي: yt-dlp يقبلُ مساراتٍ محلّيّةً ومخطَّطاتٍ غيرَ الويب، فلا
     * يمرُّ إلّا `http://` و`https://`.
     */
    private fun sanitize(url: String): String {
        val cleaned = url.trim().trimStart('-').trim()
        if (!isSupportedUrl(cleaned)) throw UnsupportedLink()
        return cleaned
    }

    /** علامةٌ ثابتةٌ في رسالةِ الرفض، تقرؤها الواجهةُ فتعرضُ نصَّها المترجَم. */
    const val UNSUPPORTED_LINK = "unsupported link: only http:// and https:// addresses are accepted"

    class UnsupportedLink : IllegalArgumentException(UNSUPPORTED_LINK)

    private val WEB_URL = Regex("""^https?://[^\s/?#@]+(?:[/?#]\S*)?$""", RegexOption.IGNORE_CASE)

    /** أهو رابطُ ويبٍ يُعطى لـyt-dlp؟ بلا شرطةٍ بادئةٍ ولا مخطَّطٍ غيرِ `http(s)`. */
    fun isSupportedUrl(url: String): Boolean = WEB_URL.matches(url.trim())

    /**
     * أيُشيرُ الرابطُ إلى الجهازِ نفسِه أو إلى شبكتِه المحلّيّة؟
     *
     * رابطٌ يصلُ بالمشاركةِ لا يُسأَلُ عنه yt-dlp من تلقائِه إن كانَ كذلك: صفحةٌ
     * ما تستطيعُ أن تُرسِلَ إلى GMD رابطاً إلى الموجِّهِ أو إلى خدمةٍ على الهاتفِ نفسِه
     * فيطرقَه نيابةً عنها. والفحصُ نصّيٌّ لا استعلامُ أسماء، فلا يُطرَقُ شيءٌ لأجلِه.
     */
    fun isPrivateHost(url: String): Boolean {
        val host = runCatching { android.net.Uri.parse(url.trim()).host }.getOrNull()
            ?.trim('[', ']')?.trimEnd('.')?.lowercase() ?: return true
        if (host.isEmpty()) return true
        if (host == "localhost" || host.endsWith(".localhost")) return true
        if (':' in host) {
            // IPv6: الحلقةُ والمحلّيُّ الرابطُ والفريدُ المحلّيّ، والمُعيَّنُ من IPv4
            if (host == "::1" || host == "::" ) return true
            if (host.startsWith("fe8") || host.startsWith("fe9") ||
                host.startsWith("fea") || host.startsWith("feb")) return true
            if (host.startsWith("fc") || host.startsWith("fd")) return true
            val mapped = host.substringAfterLast(':')
            return '.' in mapped && isPrivateIpv4(mapped) != false
        }
        // اسمٌ بلا نقطةٍ اسمُ جهازٍ في الشبكةِ المحلّيّة (`router`) أو عددٌ يُقرَأُ عنواناً
        if ('.' !in host) return true
        return isPrivateIpv4(host) == true
    }

    /**
     * `true` لعنوانٍ خاصّ، و`false` لعامّ، و`null` إن لم يكن عنوانَ IPv4 أصلاً.
     * والصيغُ الغريبةُ (‏`0x7f.1` و`017.0.0.1`) تُعَدُّ خاصّةً: بايثون يقبلُها عنواناً.
     */
    private fun isPrivateIpv4(host: String): Boolean? {
        val labels = host.split('.')
        if (labels.any { !Regex("""^(0x[0-9a-f]*|\d+)$""").matches(it) }) return null
        if (labels.size != 4 || labels.any { it.startsWith("0x") || (it.length > 1 && it.startsWith("0")) }) return true
        val b = labels.map { it.toIntOrNull() ?: return true }
        if (b.any { it > 255 }) return true
        return b[0] == 127 || b[0] == 10 || b[0] == 0 ||
            (b[0] == 172 && b[1] in 16..31) ||
            (b[0] == 192 && b[1] == 168) ||
            (b[0] == 169 && b[1] == 254) ||
            (b[0] == 100 && b[1] in 64..127)
    }

    private fun formatDuration(seconds: Int?): String {
        val s = seconds ?: return "—"
        val h = s / 3600; val m = (s % 3600) / 60; val sec = s % 60
        return if (h > 0) "%02d:%02d:%02d".format(Locale.ROOT, h, m, sec)
        else "%02d:%02d".format(Locale.ROOT, m, sec)
    }
}

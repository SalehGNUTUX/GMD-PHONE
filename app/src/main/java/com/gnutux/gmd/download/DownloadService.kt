package com.gnutux.gmd.download

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.gnutux.gmd.MainActivity
import com.gnutux.gmd.R
import com.gnutux.gmd.data.LocalePrefs
import com.gnutux.gmd.data.Settings
import com.gnutux.gmd.download.Downloader.Kind
import com.gnutux.gmd.download.Downloader.Phase
import com.gnutux.gmd.files.FileFetcher
import com.gnutux.gmd.media.CoverStore
import com.gnutux.gmd.history.HistoryEntry
import com.gnutux.gmd.history.HistoryStore
import com.gnutux.gmd.history.Outcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** ما تعرضه الواجهة عن التنزيل الجاري. */
sealed interface Progress {
    data object Idle : Progress

    /**
     * [phase] ما يجري الآن: تنزيلٌ أم تحويلٌ أم تجميعٌ أم حفظ. والنسبةُ وحدَها لا
     * تكفي: تقفُ عند 100٪ حين ينتهي التنزيلُ ويبدأ ما بعدَه، فيظنُّ المستخدمُ أنّ
     * البرنامجَ تجمّد. و[item] موضعُ العنصرِ من قائمةِ التشغيل، فيُعرَفَ ما تمَّ منها.
     */
    data class Running(
        val percent: Float,
        val etaSeconds: Long,
        val line: String,
        val phase: Phase = Phase.DOWNLOADING,
        val item: Int = 0,
        val itemCount: Int = 0,
    ) : Progress

    /**
     * [uri] عنوانُ المدخلِ في معرضِ الوسائط — بدونِه لا فتحَ ولا مشاركةَ للناتج.
     * و[count] عددُ ما حُفِظ: أكثرُ من واحدٍ حين تكونُ المادّةُ قائمةَ تشغيل.
     */
    data class Done(
        val displayName: String,
        val relativePath: String,
        val uri: String,
        val count: Int = 1,
    ) : Progress
    data class Failed(val message: String) : Progress
}

/**
 * ما تحتاجُه الواجهةُ لتستعيدَ نفسَها بعدَ إغلاقِ التطبيقِ وإعادةِ فتحِه.
 *
 * الخدمةُ تبقى حيّةً بإشعارِها بينما تُهدَمُ الشاشةُ ونموذجُها، فيعودُ المستخدمُ إلى
 * حقلٍ فارغٍ بينما التنزيلُ يعمل. وهذه هي ذاكرةُ ما كان.
 */
data class JobInfo(
    /** معرِّفُ مدخلِ السجلِّ الموسومِ «سارياً»، ليُعرَفَ الحيُّ من المهجور. */
    val entryId: Long,
    val url: String,
    val choice: String,
    val container: String?,
    val playlistTitle: String?,
    val playlistItems: List<Int>,
    val sectionStart: Int?,
    val sectionEnd: Int?,
    val title: String? = null,
)

/** طلبٌ ينتظرُ أن يفرغَ قسمُه. */
data class QueuedJob(val entryId: Long, val kind: Kind, val url: String, val title: String?)

/**
 * خدمة مُقدِّمة تُنفّذ التنزيل.
 *
 * ليست تحسيناً بل شرط عمل: أندرويد يجمّد العمليّة حين تغادر الواجهة المقدّمة،
 * فتنزيل مقطعٍ طويل يموت في منتصفه لو جرى في نطاق شاشة. الإشعار الدائم هو الثمن
 * الذي يفرضه النظام مقابل بقاء العمل حيّاً، وقفل اليقظة يمنع نوم المعالج معه.
 *
 * وهي تحملُ **مهمّةً لكلِّ قسم**: قسمُ الفيديو وقسمُ الصوتِ يعملانِ معاً على
 * رابطَين مختلفَين. وكانت المهمّةُ واحدةً وحالتُها واحدة، فيرى المستخدمُ في قسمٍ
 * تقدُّمَ القسمِ الآخر، ويُلغي هذا ما يجري في ذاك.
 */
class DownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** لا يُمَسُّ إلّا من الخيطِ الرئيس، كما [runners] حينَ يُسأَلُ أفرغَت أم لا. */
    private var wakeLock: PowerManager.WakeLock? = null
    private var wakeRenewal: kotlinx.coroutines.Job? = null

    /**
     * آخرُ طلبِ بدءٍ وصلَ الخدمة. `stopSelfResult` به لا `stopSelf`: إن وصلَ طلبٌ
     * جديدٌ بعدَه لم تُوقَف الخدمةُ من تحتِ مهمّتِه.
     */
    private var lastStartId = 0

    /** بياناتُ المحاولةِ الجاريةِ، تُكتَبُ في السجلِّ مهما آلت إليه. */
    private data class Attempt(
        val url: String,
        val isAudio: Boolean,
        val isFile: Boolean,
        val choice: String,
        val container: String?,
        val title: String?,
        val uploader: String?,
        val duration: String?,
        val thumbnail: String?,
        val section: Section?,
        val playlist: PlaylistJob?,
        val playlistTitle: String?,
    )

    /**
     * مهمّةٌ جارية. و`recorded` يمنعُ تسجيلَ المحاولةِ مرّتَين: الإلغاءُ يُنهيها وقد
     * سُجِّلت، وقد يتلاقى المسلكانِ حينَ يُلغي المستخدمُ تنزيلاً في لحظةِ انتهائه.
     */
    private class Runner(
        val processId: String,
        val attempt: Attempt,
        /** معرِّفُ مدخلِ السجلِّ المكتوبِ عندَ البدء، ليُختَمَ في موضعِه لا في مدخلٍ ثانٍ. */
        val entryId: Long,
        val recorded: AtomicBoolean = AtomicBoolean(false),
    )

    private val runners = ConcurrentHashMap<Kind, Runner>()

    /**
     * ما ينتظرُ دورَه: رابطٌ ثانٍ في قسمٍ يعملُ لا يُرفَضُ ولا يزاحمُ الجاري، بل يبدأُ بعدَه.
     * ولا يُمَسُّ إلّا من الخيطِ الرئيس، وصورتُه للواجهةِ في [queued].
     */
    private val waiting = ArrayDeque<Triple<Long, Kind, Intent>>()

    private fun publishQueue() {
        _queued.value = waiting.map { (id, kind, i) ->
            QueuedJob(id, kind, i.getStringExtra(EXTRA_URL).orEmpty(),
                i.getStringExtra(EXTRA_PL_TITLE) ?: i.getStringExtra(EXTRA_TITLE))
        }
    }

    private fun dropQueued(match: (Long) -> Boolean) {
        val gone = waiting.filter { match(it.first) }
        if (gone.isEmpty()) return
        waiting.removeAll(gone.toSet())
        publishQueue()
        gone.forEach { (id, _, _) ->
            writeAsync { HistoryStore.update(applicationContext, id) { it.copy(outcome = Outcome.CANCELLED) } }
        }
    }

    /** فرغَ القسم: يبدأُ التالي فيه، وإلّا نُظِرَ أتُوقَفُ الخدمة. */
    private fun advance(kind: Kind) {
        val next = waiting.firstOrNull { it.second == kind }
        if (next != null && !runners.containsKey(kind)) {
            waiting.remove(next)
            publishQueue()
            begin(next.third, next.first, kind, queued = true)
        }
        stopIfDone()
    }

    private var lastId = 0L
    /** معرِّفٌ بالوقتِ لا يتكرّرُ ولو وصلَ طلبانِ في اللحظةِ نفسِها. */
    private fun newId(): Long = maxOf(System.currentTimeMillis(), lastId + 1).also { lastId = it }

    /**
     * أَما زالت هذه المهمّةُ صاحبةَ قسمِها؟
     *
     * وهو الحارسُ الذي كانَ ينقصُ زرَّ الإلغاء: `stopWork` كانَ يضعُ [Progress.Idle]
     * ثمّ يمضي، والخيطُ يعملُ فيكتبُ [Progress.Running] مع كلِّ سطرٍ يُخرِجُه
     * yt-dlp — فتعودُ الشاشةُ إلى «جارٍ التنزيل» في اللحظةِ نفسِها، ويبدو الزرُّ
     * لا يستجيب. ثمّ يختمُ الخيطُ عملَه بإشعارِ فشلٍ لعملٍ أُلغِيَ عمداً.
     *
     * فما خرجَ من الخريطةِ لا يكتبُ في الواجهةِ ولا في الإشعارِ ولا في السجلّ.
     */
    private fun live(kind: Kind, runner: Runner): Boolean = runners[kind] === runner

    override fun onBind(intent: Intent?): IBinder? = null

    /** الإشعاراتُ تُكتَبُ بلغةِ الواجهةِ المختارة، لا بلغةِ النظامِ وحدَها. */
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(LocalePrefs.wrap(base))
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            ACTION_STOP -> {
                val kind = intent.getStringExtra(EXTRA_KIND)?.let { runCatching { Kind.valueOf(it) }.getOrNull() }
                // «أوقِف الكلّ» لا يمسُّ قسماً لا يعمل: حالةُ اكتمالِه أو فشلِه تبقى لصاحبِه
                if (kind != null) stopWork(kind)
                else {
                    dropQueued { true }
                    runners.keys.toList().ifEmpty { stopIfDone(); emptyList() }.forEach { stopWork(it) }
                }
                return START_NOT_STICKY
            }
            ACTION_UNQUEUE -> {
                val id = intent.getLongExtra(EXTRA_ID, 0L)
                dropQueued { it == id }
                stopIfDone()
                return START_NOT_STICKY
            }
            ACTION_START -> Unit
            else -> { settleForeground(); return START_NOT_STICKY }
        }

        val url = intent.getStringExtra(EXTRA_URL).orEmpty()
        val isFile = intent.getBooleanExtra(EXTRA_IS_FILE, false)
        val isAudio = !isFile && intent.getBooleanExtra(EXTRA_IS_AUDIO, false)
        val kind = when {
            isFile -> if (Extra.of(intent.getStringExtra(EXTRA_CHOICE).orEmpty()) != null) Kind.EXTRA else Kind.FILE
            isAudio -> Kind.AUDIO
            else -> Kind.VIDEO
        }
        if (url.isBlank()) { settleForeground(); return START_NOT_STICKY }
        val id = newId()
        // مهمّةٌ جاريةٌ في القسمِ نفسِه لا تُستبدَلُ من تحتِها: يُصَفُّ الطلبُ بعدَها.
        // ونقرةٌ مكرّرةٌ على الرابطِ نفسِه بخياراتِه نفسِها لا تُصَفُّ مرّتَين
        if (runners.containsKey(kind)) {
            startForegroundSafely()
            fun same(i: Intent) = i.getStringExtra(EXTRA_URL) == url &&
                i.getStringExtra(EXTRA_CHOICE) == intent.getStringExtra(EXTRA_CHOICE) &&
                i.getIntExtra(EXTRA_START, -1) == intent.getIntExtra(EXTRA_START, -1)
            if (waiting.none { it.second == kind && same(it.third) }) {
                waiting.addLast(Triple(id, kind, Intent(intent)))
                publishQueue()
                openRecord(id, attemptOf(intent), Outcome.QUEUED)
            }
            return START_NOT_STICKY
        }
        begin(intent, id, kind, queued = false)
        return START_NOT_STICKY
    }

    private fun attemptOf(intent: Intent): Attempt {
        val isFile = intent.getBooleanExtra(EXTRA_IS_FILE, false)

        // تُلتقَط الآن لأنّ `intent` لا يبقى متاحاً داخل المهمّة المتزامنة
        return Attempt(
            url = intent.getStringExtra(EXTRA_URL).orEmpty(),
            isAudio = !isFile && intent.getBooleanExtra(EXTRA_IS_AUDIO, false),
            isFile = isFile,
            choice = intent.getStringExtra(EXTRA_CHOICE).orEmpty(),
            container = intent.getStringExtra(EXTRA_CONTAINER),
            title = intent.getStringExtra(EXTRA_TITLE),
            uploader = intent.getStringExtra(EXTRA_UPLOADER),
            duration = intent.getStringExtra(EXTRA_DURATION),
            thumbnail = intent.getStringExtra(EXTRA_THUMB),
            section = Section(
                intent.getIntExtra(EXTRA_START, -1),
                intent.getIntExtra(EXTRA_END, -1),
            ).takeIf { it.valid },
            playlist = intent.getStringExtra(EXTRA_PL_FOLDER)?.let { folder ->
                intent.getIntArrayExtra(EXTRA_PL_ITEMS)?.takeIf { it.isNotEmpty() }
                    ?.let { PlaylistJob(folder, it.toList()) }
            },
            playlistTitle = intent.getStringExtra(EXTRA_PL_TITLE),
        )
    }

    /** يبدأُ مهمّةً في قسمٍ فارغ. و[queued] إن كانت في الطابورِ فلها مدخلٌ في السجلّ. */
    private fun begin(intent: Intent, id: Long, kind: Kind, queued: Boolean) {
        val attempt = attemptOf(intent)
        val url = attempt.url
        val choice = attempt.choice
        val isAudio = attempt.isAudio

        // أندرويد 12 فما فوق قد يرفضُ صفةَ المقدِّمةِ (طلبٌ من الخلفيّةِ، أو استُنفِدَت
        // حصّةُ dataSync في أندرويد 15) فيرمي استثناءً يُسقِطُ التطبيقَ كلَّه. يُعرَضُ
        // فشلاً برسالةٍ مفهومةٍ بدلَ ذلك، قبلَ أن يُسجَّلَ شيءٌ أو يبدأ
        if (startForegroundSafely() != null) {
            val msg = getString(R.string.err_fgs_start)
            setProgress(kind, Progress.Failed(msg))
            notifyTerminal(kind, getString(R.string.notif_failed), msg)
            if (queued) writeAsync {
                HistoryStore.update(applicationContext, id) { it.copy(outcome = Outcome.FAILED, error = msg) }
            }
            if (runners.isEmpty()) dropQueued { true }
            stopIfDone()
            return
        }

        if (runners.isEmpty()) Downloader.sweepStaging(this)
        val processId = "${kind.name}-$id"
        val runner = Runner(processId, attempt, entryId = id)
        runners[kind] = runner
        // المحاولةُ تدخلُ السجلَّ الآنَ موسومةً «سارية»، لا عندَ نهايتِها: كانَ
        // المستخدمُ يفتحُ السجلَّ وتنزيلٌ يجري فلا يجدُ له أثراً
        if (queued) writeAsync {
            HistoryStore.update(applicationContext, id) { it.copy(outcome = Outcome.RUNNING) }
        } else openRecord(id, attempt, Outcome.RUNNING)
        cancelTerminal(kind)
        store(kind, JobInfo(
            entryId = id,
            title = attempt.playlistTitle ?: attempt.title,
            url = url,
            choice = choice,
            container = attempt.container,
            playlistTitle = attempt.playlistTitle,
            playlistItems = attempt.playlist?.items.orEmpty(),
            sectionStart = attempt.section?.startSec,
            sectionEnd = attempt.section?.endSec,
        ))

        acquireWakeLock()

        if (kind == Kind.FILE) { runFile(kind, runner); return }
        if (kind == Kind.EXTRA) { runExtra(kind, runner, Extra.valueOf(choice)); return }

        val job: Job = if (isAudio) {
            Job.Audio(url,
                runCatching { AudioFormat.valueOf(choice) }.getOrDefault(AudioFormat.MP3),
                attempt.section, attempt.playlist)
        } else {
            Job.Video(url,
                runCatching { Quality.valueOf(choice) }.getOrDefault(Quality.P1080),
                runCatching { VideoFormat.valueOf(attempt.container.orEmpty()) }
                    .getOrDefault(VideoFormat.MP4),
                attempt.section, attempt.playlist)
        }

        scope.launch {
            setProgress(kind, Progress.Running(0f, -1, ""))
            var phase = Phase.DOWNLOADING
            var item = 0
            var itemCount = attempt.playlist?.items?.size ?: 0
            val folder = attempt.playlist?.folder

            // ما اكتملَ من القائمةِ يُنقَلُ إلى المعرضِ أوّلاً بأوّل، لا بعدَ آخرِ
            // مقطعٍ فيها: كانَ صاحبُها يفتحُ المعرضَ وقد نزلَ خمسةٌ من سبعةٍ فلا
            // يجدُ شيئاً. والقناةُ لأنّ النداءَ يقعُ في خيطِ قراءةِ خرجِ yt-dlp،
            // والنقلُ عملٌ مُعلَّقٌ لا يجري فيه.
            val ready = Channel<java.io.File>(Channel.UNLIMITED)
            val savedEarly = java.util.concurrent.atomic.AtomicInteger(0)
            val lastEarly = java.util.concurrent.atomic.AtomicReference<MediaStoreSaver.Saved?>(null)
            val bytesEarly = java.util.concurrent.atomic.AtomicLong(0)
            val toMp4 = job is Job.Video && job.container == VideoFormat.MP4
            val saver = launch {
                for (raw in ready) {
                    val f = if (toMp4 && live(kind, runner))
                        Downloader.universal(applicationContext, raw, processId, {}, early = true) else raw
                    MediaStoreSaver.save(applicationContext, f, isAudio, folder).onSuccess {
                        bytesEarly.addAndGet(it.bytes)
                        // الغلافُ نزلَ صورةً إلى جانبِ المقطع: يُتبنّى الآنَ وقد
                        // صارَ للمقطعِ عنوانٌ في المعرضِ يُربَطُ به
                        if (isAudio) CoverStore.adopt(applicationContext, f, it.uri)
                        lastEarly.set(it)
                        savedEarly.incrementAndGet()
                    }
                }
            }

            suspend fun attemptRun() = Downloader.run(
                applicationContext, job, processId,
                onProgress = { percent, eta, line ->
                    Downloader.Watch.phaseOf(line)?.let { phase = it }
                    Downloader.Watch.itemOf(line)?.let { (i, n) -> item = i; itemCount = n }
                    if (live(kind, runner)) {
                        setProgress(kind, Progress.Running(percent, eta, line, phase, item, itemCount))
                        notifyOngoing()
                    }
                },
                onFileReady = { ready.trySend(it) },
                connections = Settings(applicationContext).connections.first(),
                onConvert = { percent ->
                    if (live(kind, runner)) {
                        setProgress(kind, Progress.Running(percent, -1, "", Phase.CONVERTING, item, itemCount))
                        notifyOngoing()
                    }
                },
            )
            var result = attemptRun()
            // نسخةُ yt-dlp المشحونةُ تقدُمُ أسرعَ من التطبيقِ فيردُّها يوتيوب بـ403. فتُحدَّثُ
            // مرّةً ويُعادُ الطلب، بدلَ أن يُترَكَ صاحبُه أمامَ رسالةٍ وزرّ
            if (result.isFailure && live(kind, runner) && savedEarly.get() == 0 && refreshTool(result)) {
                if (live(kind, runner)) result = attemptRun()
            }
            ready.close()
            saver.join()

            // أُلغِيت وهي تعمل: ما نزلَ من عناصرِ القائمةِ قبلَ الإلغاءِ محفوظٌ
            // بالفعل، وما بقيَ في مجلَّدِ العملِ يُترَكُ لـ[stopWork] يمحوه. ولا
            // تُكتَبُ نتيجةٌ ولا إشعار: السجلُّ خُتِمَ «أُلغِيَ» هناك
            if (!live(kind, runner)) return@launch

            result.fold(
                onSuccess = { files ->
                    // النقلُ إلى المعرضِ مرحلةٌ يراها المستخدم: ملفّاتُ قائمةٍ كاملةٍ
                    // قد تكونُ مئاتِ الميغابايت، والصمتُ عندها يُقرَأُ تجمُّداً
                    setProgress(kind, Progress.Running(100f, -1, "", Phase.SAVING, item, itemCount))
                    notifyOngoing(force = true)
                    // كلُّ ملفٍّ يُنقَل على حدة، وقائمةُ التشغيل تُودَع مجلَّداً باسمِها.
                    // وفشلُ ملفٍّ لا يُهدِر ما نجح قبلَه: ما حُفِظ يبقى محفوظاً.
                    // وما نُقِلَ أثناءَ العملِ محسوبٌ هنا فلا يُعَدُّ التنزيلُ فاشلاً
                    // لأنّ مجلَّدَ العملِ فرغَ منه.
                    var saved: MediaStoreSaver.Saved? = lastEarly.get()
                    var count = savedEarly.get()
                    var bytes = bytesEarly.get()
                    var lastError: Throwable? = null
                    files.forEach { f ->
                        MediaStoreSaver.save(applicationContext, f, isAudio, folder).fold(
                            onSuccess = {
                                if (isAudio) CoverStore.adopt(applicationContext, f, it.uri)
                                saved = it; count++; bytes += it.bytes
                            },
                            onFailure = { lastError = it },
                        )
                    }
                    val s = saved
                    if (s == null) {
                        fail(kind, runner, lastError ?: IllegalStateException("nothing could be saved"))
                    } else {
                        val name = if (count > 1) (attempt.playlistTitle ?: s.relativePath)
                                   else s.displayName
                        closeRecord(runner, Outcome.SUCCESS, null, s.uri.toString(), name, s.relativePath, count, bytes)
                        setProgress(kind, Progress.Done(name, s.relativePath, s.uri.toString(), count))
                        notifyTerminal(kind, getString(R.string.notif_done), name, s.takeIf { count == 1 })
                    }
                },
                onFailure = { fail(kind, runner, it) },
            )
            // ختامُ المهمّةِ في الخيطِ الرئيس، حيثُ يُبدَأُ غيرُها: كانَ يجري هنا في
            // خيطِ العمل، فقد يُسأَلُ «أفرغَت المهامّ؟» ومهمّةٌ جديدةٌ تُسجَّلُ في
            // اللحظةِ نفسِها، فتُوقَفُ الخدمةُ من تحتِها
            Downloader.dropStaging(applicationContext, runner.processId)
            withContext(Dispatchers.Main) {
                runners.remove(kind, runner)
                advance(kind)
            }
        }
    }

    /**
     * رابطٌ مباشرٌ: يُنزَّلُ بـ[FileFetcher] ثمّ يُنقَلُ إلى `Download/GMD`.
     *
     * والحارسُ [live] نفسُه: ما أُلغِيَ لا يكتبُ في الواجهةِ ولا في السجلّ.
     */
    private fun runFile(kind: Kind, runner: Runner) {
        scope.launch {
            setProgress(kind, Progress.Running(0f, -1, ""))
            val result = FileFetcher.fetch(
                runner.attempt.url,
                Downloader.stagingDir(applicationContext, runner.processId),
                runner.processId,
                Settings(applicationContext).connections.first(),
            ) { percent, eta, done, total ->
                if (live(kind, runner)) {
                    setProgress(kind, Progress.Running(
                        percent.coerceAtLeast(0f), eta, sizeLine(done, total), Phase.DOWNLOADING,
                    ))
                    notifyOngoing()
                }
            }
            if (!live(kind, runner)) return@launch
            result.fold(
                onSuccess = { file ->
                    setProgress(kind, Progress.Running(100f, -1, "", Phase.SAVING))
                    notifyOngoing(force = true)
                    MediaStoreSaver.saveDownload(applicationContext, file).fold(
                        onSuccess = { s ->
                            closeRecord(runner, Outcome.SUCCESS, null, s.uri.toString(), s.displayName, s.relativePath,
                                bytes = s.bytes)
                            setProgress(kind, Progress.Done(s.displayName, s.relativePath, s.uri.toString()))
                            notifyTerminal(kind, getString(R.string.notif_done), s.displayName, s)
                        },
                        onFailure = {
                            file.delete()
                            fail(kind, runner, it)
                        },
                    )
                },
                onFailure = { fail(kind, runner, it) },
            )
            Downloader.dropStaging(applicationContext, runner.processId)
            withContext(Dispatchers.Main) {
                runners.remove(kind, runner)
                advance(kind)
            }
        }
    }

    /** ترجماتٌ أو غلافٌ إلى `Download/GMD`، والشاملُ مجلَّدٌ باسمِ المقطعِ فيها. */
    private fun runExtra(kind: Kind, runner: Runner, extra: Extra) {
        scope.launch {
            setProgress(kind, Progress.Running(0f, -1, ""))
            var phase = Phase.DOWNLOADING
            val connections = Settings(applicationContext).connections.first()
            fun show(percent: Float, eta: Long, p: Phase) {
                if (!live(kind, runner)) return
                setProgress(kind, Progress.Running(percent, eta, "", p))
                notifyOngoing()
            }
            suspend fun attemptRun() = Downloader.runExtra(
                applicationContext, runner.attempt.url, extra, runner.processId, connections,
                onProgress = { percent, eta, line ->
                    Downloader.Watch.phaseOf(line)?.let { phase = it }
                    show(percent, eta, phase)
                },
                onConvert = { show(it, -1, Phase.CONVERTING) },
            )
            var result = attemptRun()
            if (result.isFailure && live(kind, runner) && refreshTool(result) && live(kind, runner)) result = attemptRun()
            if (!live(kind, runner)) return@launch
            result.fold(
                onSuccess = { files ->
                    setProgress(kind, Progress.Running(100f, -1, "", Phase.SAVING))
                    notifyOngoing(force = true)
                    val folder = if (extra == Extra.COMPLETE)
                        PlaylistInfo(files.first().nameWithoutExtension, emptyList()).folderName() else null
                    val saved = files.map { MediaStoreSaver.saveDownload(applicationContext, it, folder) }
                    // أكبرُها أوّلُها: الفيديو في الشامل، فهو ما يُفتَحُ ويُشارَك
                    val main = saved.firstNotNullOfOrNull { it.getOrNull() }
                    if (main == null) fail(kind, runner,
                        saved.firstNotNullOfOrNull { it.exceptionOrNull() } ?: IllegalStateException("nothing could be saved"))
                    else {
                        closeRecord(runner, Outcome.SUCCESS, null, main.uri.toString(), main.displayName,
                            main.relativePath, bytes = saved.sumOf { it.getOrNull()?.bytes ?: 0L })
                        setProgress(kind, Progress.Done(main.displayName, main.relativePath, main.uri.toString(),
                            saved.count { it.isSuccess }))
                        notifyTerminal(kind, getString(R.string.notif_done), main.displayName, main)
                    }
                },
                onFailure = {
                    fail(kind, runner, if (it.message == Downloader.NO_SUBTITLES)
                        IllegalStateException(getString(R.string.extra_no_subs)) else it)
                },
            )
            Downloader.dropStaging(applicationContext, runner.processId)
            withContext(Dispatchers.Main) {
                runners.remove(kind, runner)
                advance(kind)
            }
        }
    }

    /** يُحدِّثُ yt-dlp إن كانَ العطبُ ممّا يُصلِحُه ذلك. يُعيدُ `true` إن تبدّلت النسخة. */
    private suspend fun refreshTool(result: Result<*>): Boolean {
        val message = result.exceptionOrNull()?.message ?: return false
        if (!STALE_TOOL.containsMatchIn(message)) return false
        val settings = Settings(applicationContext)
        if (System.currentTimeMillis() - settings.lastToolUpdate.first() < TOOL_INTERVAL_MS) return false
        // وإن كانَ قسمٌ آخرُ يعملُ بالنسخةِ نفسِها رُدَّ بـBUSY: لا تُبدَّلُ من تحتِه
        val status = Downloader.updateYtDlp(applicationContext).getOrNull() ?: return false
        if (status != Downloader.ToolUpdate.BUSY) settings.markToolUpdated()
        return status == Downloader.ToolUpdate.UPDATED
    }

    /** «12.4 MB / 80.0 MB» — بأرقامٍ لاتينيّةٍ في كلِّ لغة. */
    private fun sizeLine(done: Long, total: Long): String {
        fun mb(b: Long) = String.format(java.util.Locale.ROOT, "%.1f MB", b / 1_048_576.0)
        return if (total > 0) "${mb(done)} / ${mb(total)}" else mb(done)
    }

    /**
     * أندرويد 15 يحدُّ خدماتِ dataSync بستِّ ساعاتٍ في اليوم، ثمّ يُنادي هذا ويُمهِلُ
     * ثوانيَ قبلَ أن يُسقِطَ التطبيق. فيُوقَفُ كلُّ عملٍ ويُختَمُ فاشلاً بسببِه.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        val reason = IllegalStateException(getString(R.string.err_fgs_timeout))
        dropQueued { true }
        Kind.entries.forEach { kind ->
            val runner = runners.remove(kind) ?: return@forEach
            Downloader.cancel(runner.processId)
            FileFetcher.cancel(runner.processId)
            fail(kind, runner, reason)
            forget(kind)
        }
        stopIfDone()
    }

    private fun fail(kind: Kind, runner: Runner, t: Throwable) {
        val msg = t.message ?: t::class.java.simpleName
        closeRecord(runner, Outcome.FAILED, msg, null, null, null)
        setProgress(kind, Progress.Failed(msg))
        notifyTerminal(kind, getString(R.string.notif_failed), msg)
    }

    /** يفتحُ مدخلَ المحاولةِ في السجلِّ لحظةَ بدئِها أو دخولِها الطابور. */
    private fun openRecord(id: Long, a: Attempt, outcome: Outcome) {
        writeAsync {
            HistoryStore.add(
                applicationContext,
                HistoryEntry(
                    id = id, url = a.url, title = a.title, uploader = a.uploader,
                    duration = a.duration, thumbnail = a.thumbnail, isAudio = a.isAudio,
                    isFile = a.isFile,
                    choice = a.choice, container = a.container,
                    outcome = outcome, error = null,
                    savedUri = null, savedName = null, savedPath = null,
                    timestamp = id,
                    sectionStart = a.section?.startSec, sectionEnd = a.section?.endSec,
                    playlistTitle = a.playlistTitle,
                    playlistRequested = a.playlist?.items?.size,
                    playlistSaved = null,
                ),
            )
        }
    }

    /**
     * يختمُ المدخلَ بنتيجتِه مرّةً واحدة.
     *
     * والحارسُ الذرّيُّ يمنعُ ختمَين: الإلغاءُ يُنهي المهمّةَ وقد خُتِمت، وقد يتلاقى
     * المسلكانِ حينَ يُلغي المستخدمُ تنزيلاً في لحظةِ انتهائه.
     */
    private fun closeRecord(
        runner: Runner,
        outcome: Outcome,
        error: String?,
        uri: String?,
        name: String?,
        path: String?,
        savedCount: Int = 1,
        bytes: Long = 0L,
    ) {
        if (!runner.recorded.compareAndSet(false, true)) return
        writeAsync {
            HistoryStore.update(applicationContext, runner.entryId) { e ->
                e.copy(
                    outcome = outcome, error = error,
                    savedUri = uri, savedName = name, savedPath = path, savedBytes = bytes,
                    playlistSaved = if (outcome == Outcome.SUCCESS && e.isPlaylist) savedCount
                                    else e.playlistSaved,
                )
            }
        }
    }

    /**
     * في نطاقٍ مستقلٍّ عن `scope`: هذا الأخير يُلغى في onDestroy وقد تُقتَل الخدمةُ فورَ
     * التسجيل، فتضيعُ الكتابة.
     */
    private fun writeAsync(block: suspend () -> Unit) {
        // بالتتابعِ لا بالتوازي: «انتظار» ثمّ «سارية» ثمّ النتيجة، ولا يسبقُ لاحقٌ سابقَه
        records.trySend(block)
    }

    private fun stopWork(kind: Kind) {
        // لا مهمّةَ في القسم — خدمةٌ أُعيدَ إنشاؤها أو حالةٌ بقيت من قبل — فالواجهةُ
        // تعودُ ساكنةً على كلِّ حال، والخدمةُ لا تبقى حيّةً بلا عمل
        val runner = runners.remove(kind) ?: run {
            setProgress(kind, Progress.Idle)
            forget(kind)
            advance(kind)
            return
        }
        // يُكتفى بقتلِ العمليّاتِ ورفعِ رايةِ الإلغاء، ولا يُلغى الخيطُ نفسُه:
        // إلغاؤه يقذفُ `CancellationException` فيتخطّى تنظيفَ مجلَّدِ العمل، وقد
        // يبتلعُه `runCatching` في [Downloader.run] فلا يُدرى أوقعَ أم لم يقع.
        // وهو لا يُوقِفُ شيئاً أصلاً: العملُ في عمليّةٍ أصليّةٍ لا في تعليقٍ
        // يُقاطَع. فالرايةُ تُنهيه في أوّلِ مفصلٍ بعدَها
        Downloader.cancel(runner.processId)
        FileFetcher.cancel(runner.processId)
        // ونصفُ المقطعِ يُمحى الآن: قد يكونُ مئاتِ الميغابايت تقعدُ في ذاكرةِ
        // الجهازِ لا يراها أحدٌ حتّى التنزيلِ التالي. والمحوُ هنا لا في الخيط،
        // لأنّ الخدمةَ تتوقّفُ فورَ إلغاءِ آخرِ مهمّةٍ فيُلغى الخيطُ معها
        Downloader.dropStaging(this, runner.processId)
        closeRecord(runner, Outcome.CANCELLED, null, null, null, null)
        setProgress(kind, Progress.Idle)
        forget(kind)
        cancelTerminal(kind)
        advance(kind)
    }

    /**
     * طلبُ بدءٍ لا عملَ بعدَه — رابطٌ فارغٌ أو قسمٌ مشغولٌ أو نيّةٌ مجهولة.
     *
     * وأندرويد يُسقِطُ التطبيقَ إن لم يُستدعَ `startForeground` بعدَ
     * `startForegroundService`، فيُستدعى ثمّ يُنظَرُ أثمّةَ عملٌ يستحقُّ البقاء.
     */
    private fun settleForeground() {
        startForegroundSafely()
        stopIfDone()
    }

    /**
     * لا تُرفَعُ صفةُ المقدِّمةِ ما دامت مهمّةٌ أخرى تعمل.
     *
     * ويُستدعى من الخيطِ الرئيسِ وحدَه، فلا يتسابقُ مع بدءِ مهمّةٍ جديدة.
     */
    private fun stopIfDone() {
        if (runners.isNotEmpty() || waiting.isNotEmpty()) { notifyOngoing(); return }
        releaseWakeLock()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE)
        else @Suppress("DEPRECATION") stopForeground(true)
        stopSelfResult(lastStartId)
    }

    override fun onDestroy() {
        releaseWakeLock()
        dropQueued { true }
        scope.cancel()
        super.onDestroy()
    }

    // ── الإشعار ───────────────────────────────────────────────────────────────
    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(CHANNEL, getString(R.string.notif_channel_dl),
            NotificationManager.IMPORTANCE_LOW).apply {
            description = getString(R.string.notif_channel_dl_desc)
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    /** اسمُ القسمِ كما يراه المستخدم. */
    private fun label(kind: Kind): String = getString(
        when (kind) {
            Kind.AUDIO -> R.string.menu_audio
            Kind.VIDEO -> R.string.menu_video
            Kind.FILE -> R.string.menu_direct
            Kind.EXTRA -> R.string.menu_extra
        }
    )

    private fun phaseLabel(phase: Phase): String = getString(
        when (phase) {
            Phase.DOWNLOADING -> R.string.phase_downloading
            Phase.CONVERTING -> R.string.phase_converting
            Phase.MERGING -> R.string.phase_merging
            Phase.SAVING -> R.string.phase_saving
        }
    )

    /**
     * إشعارُ العملِ الجاري: مهمّةٌ واحدةٌ باسمِها ومرحلتِها، أو مهمّتانِ في سطرٍ واحد.
     *
     * والنظامُ لا يقبلُ إلّا إشعارَ مقدِّمةٍ واحداً لكلِّ خدمة، فيُجمَعُ فيه ما يجري
     * بدلَ أن يُطمَسَ أحدُهما بالآخر.
     */
    private fun buildOngoing(): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        val running = Kind.entries.mapNotNull { k ->
            (progressOf(k) as? Progress.Running)?.let { k to it }
        }
        val percent = running.map { it.second.percent }.takeIf { it.isNotEmpty() }
            ?.average()?.toInt() ?: 0
        val single = running.singleOrNull()

        val title = when {
            single != null -> "${getString(R.string.notif_downloading)} — ${label(single.first)}"
            running.size > 1 -> getString(R.string.notif_downloading_n, running.size)
            else -> getString(R.string.notif_downloading)
        }
        val text = when {
            single != null -> buildString {
                append(phaseLabel(single.second.phase))
                if (single.second.itemCount > 1 && single.second.item > 0) {
                    append("  ·  ")
                    append(getString(R.string.phase_item, single.second.item, single.second.itemCount))
                }
            }
            else -> running.joinToString("  ·  ") {
                "${label(it.first)} ${it.second.percent.toInt()}%"
            }
        } + if (waiting.isEmpty()) "" else "  ·  " + getString(R.string.tasks_waiting_n, waiting.size)

        return NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, percent.coerceIn(0, 100), percent <= 0)
            .apply {
                // زرُّ الإيقافِ يوقفُ المهمّةَ المعنيّةَ حين تكونُ واحدة، وكلَّ ما
                // يجري حين تكونانِ اثنتَين — ولا يُترَكُ زرٌّ يوقفُ ما لا يقصدُه
                val stop = Intent(this@DownloadService, DownloadService::class.java)
                    .setAction(ACTION_STOP)
                    .apply { single?.let { putExtra(EXTRA_KIND, it.first.name) } }
                addAction(0,
                    getString(if (single != null) R.string.notif_stop else R.string.notif_stop_all),
                    PendingIntent.getService(this@DownloadService, 2,
                        stop, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            }
            .build()
    }

    /**
     * يُحدَّثُ الإشعارُ نصفَ ثانيةٍ على الأكثر.
     *
     * فـyt-dlp يطبعُ سطرَ تقدُّمٍ عشراتِ المرّاتِ في الثانية، ومهمّتانِ تُضاعِفانِه،
     * وأندرويد يخنقُ من يُكثِرُ فيُهمِلُ تحديثاتِه — فيقفُ الشريطُ من كثرةِ ما تحرَّك.
     */
    @Volatile private var lastNotify = 0L

    private fun notifyOngoing(force: Boolean = false) {
        if (runners.isEmpty()) return
        val now = System.currentTimeMillis()
        if (!force && now - lastNotify < NOTIFY_INTERVAL_MS) return
        lastNotify = now
        runCatching {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ONGOING, buildOngoing())
        }
    }

    /** إشعارُ النهايةِ لكلِّ قسمٍ على حدة، فلا يمحو انتهاءُ أحدِهما خبرَ الآخر. */
    private fun notifyTerminal(
        kind: Kind, title: String, text: String?, saved: MediaStoreSaver.Saved? = null,
    ) {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle("$title — ${label(kind)}")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .apply {
                // ما نزلَ يُفتَحُ ويُشارَكُ من الإشعارِ نفسِه بلا رجوعٍ إلى التطبيق
                val s = saved ?: return@apply
                val mime = com.gnutux.gmd.files.FileLibrary.mimeOf(s.displayName)
                addAction(0, getString(R.string.files_open), viaActivity(
                    Intent(Intent.ACTION_VIEW).setDataAndType(s.uri, mime)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
                    100 + kind.ordinal))
                addAction(0, getString(R.string.files_share), viaActivity(
                    Intent.createChooser(
                        Intent(Intent.ACTION_SEND).setType(mime)
                            .putExtra(Intent.EXTRA_STREAM, s.uri)
                            .apply { clipData = android.content.ClipData.newRawUri(null, s.uri) }
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION),
                    200 + kind.ordinal))
            }
            .build()
        runCatching {
            getSystemService(NotificationManager::class.java).notify(NOTIF_TERMINAL + kind.ordinal, n)
        }
    }

    private fun viaActivity(intent: Intent, code: Int): PendingIntent =
        PendingIntent.getActivity(this, code, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun cancelTerminal(kind: Kind) {
        runCatching {
            getSystemService(NotificationManager::class.java).cancel(NOTIF_TERMINAL + kind.ordinal)
        }
    }

    /** يُعيدُ سببَ الرفضِ إن رفضَ النظامُ صفةَ المقدِّمة، و`null` إن قبلَها. */
    private fun startForegroundSafely(): Throwable? = try {
        val n = buildOngoing()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ONGOING, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ONGOING, n)
        }
        null
    } catch (t: Throwable) {
        t
    }

    /**
     * يأخذُ القفلَ أو يُجدِّدُه فتبدأُ مهلتُه من الآن.
     *
     * كانَ يُؤخَذُ مرّةً لساعتَين ولا يُجدَّد، فقائمةٌ طويلةٌ تتجاوزُهما يُكمِلُها المعالجُ
     * نائماً. والقفلُ غيرُ معدودٍ فإعادةُ أخذِه تمدُّ مهلتَه ولا تُضاعِفُه، ويُجدَّدُ مع كلِّ
     * مهمّةٍ تبدأ وكلَّ بضعِ دقائقَ ما دامَ عملٌ يجري. والمهلةُ قصيرةٌ عمداً: إن تعطّلَ
     * التجديدُ لم يبقَ القفلُ يستنزفُ البطّاريّةَ ساعات.
     */
    private fun acquireWakeLock() {
        val lock = wakeLock ?: (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "gmd:download")
            .apply { setReferenceCounted(false) }
            .also { wakeLock = it }
        runCatching { lock.acquire(WAKE_TIMEOUT_MS) }
        if (wakeRenewal?.isActive != true) {
            wakeRenewal = scope.launch(Dispatchers.Main) {
                while (isActive) {
                    delay(WAKE_RENEW_MS)
                    if (runners.isEmpty()) break
                    runCatching { wakeLock?.acquire(WAKE_TIMEOUT_MS) }
                }
            }
        }
    }

    private fun releaseWakeLock() {
        wakeRenewal?.cancel()
        wakeRenewal = null
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
    }

    companion object {
        private const val CHANNEL = "gmd.downloads"
        private const val NOTIF_ONGOING = 1001
        /** أعطابٌ سببُها في الغالبِ قِدَمُ yt-dlp. */
        private val STALE_TOOL = Regex(
            "HTTP Error 403|Unable to extract|nsig|Sign in to confirm|Requested format is not available|Cannot parse data",
            RegexOption.IGNORE_CASE)
        /** التحديثُ يجري عندَ كلِّ فتح؛ وهذا لما تقادمَ والتطبيقُ مفتوح. */
        private const val TOOL_INTERVAL_MS = 60 * 60 * 1000L
        private const val NOTIFY_INTERVAL_MS = 500L
        private const val WAKE_TIMEOUT_MS = 30 * 60 * 1000L
        private const val WAKE_RENEW_MS = 5 * 60 * 1000L
        /** يُزادُ عليه ترتيبُ القسم، فلكلِّ قسمٍ إشعارُ نهايةٍ مستقلّ. */
        private const val NOTIF_TERMINAL = 1010
        const val ACTION_START = "com.gnutux.gmd.START"
        const val ACTION_STOP = "com.gnutux.gmd.STOP"
        const val ACTION_UNQUEUE = "com.gnutux.gmd.UNQUEUE"
        private const val EXTRA_ID = "id"
        private const val EXTRA_URL = "url"
        private const val EXTRA_IS_AUDIO = "isAudio"
        private const val EXTRA_IS_FILE = "isFile"
        private const val EXTRA_KIND = "kind"
        private const val EXTRA_CHOICE = "choice"
        private const val EXTRA_CONTAINER = "container"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_UPLOADER = "uploader"
        private const val EXTRA_DURATION = "duration"
        private const val EXTRA_THUMB = "thumb"
        private const val EXTRA_START = "sectionStart"
        private const val EXTRA_END = "sectionEnd"
        private const val EXTRA_PL_FOLDER = "playlistFolder"
        private const val EXTRA_PL_ITEMS = "playlistItems"
        private const val EXTRA_PL_TITLE = "playlistTitle"

        /** حالةُ كلِّ قسمٍ على حدة. */
        private val _progress = MutableStateFlow<Map<Kind, Progress>>(emptyMap())
        val progress: StateFlow<Map<Kind, Progress>> = _progress

        fun progressOf(kind: Kind): Progress = _progress.value[kind] ?: Progress.Idle

        /**
         * القراءةُ والكتابةُ ذرّيّتانِ بـ`update`: القسمانِ يكتبانِ من خيطَين، وكانت
         * `value = value + …` تُضيعُ كتابةَ أحدِهما إن تلاقيا.
         */
        private fun setProgress(kind: Kind, value: Progress) {
            _progress.update { it + (kind to value) }
        }

        private val _queued = MutableStateFlow<List<QueuedJob>>(emptyList())
        val queued: StateFlow<List<QueuedJob>> = _queued

        /** كتاباتُ السجلِّ بترتيبِ وقوعِها، في نطاقٍ يبقى بعدَ الخدمة. */
        private val records = Channel<suspend () -> Unit>(Channel.UNLIMITED).also { ch ->
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                for (write in ch) runCatching { write() }
            }
        }

        fun unqueue(context: Context, id: Long) {
            context.startService(Intent(context, DownloadService::class.java)
                .setAction(ACTION_UNQUEUE).putExtra(EXTRA_ID, id))
        }

        private val _jobs = MutableStateFlow<Map<Kind, JobInfo>>(emptyMap())
        val jobs: StateFlow<Map<Kind, JobInfo>> = _jobs

        fun reset(kind: Kind) {
            _progress.update { it - kind }
            _jobs.update { it - kind }
        }

        internal fun forget(kind: Kind) { _jobs.update { it - kind } }

        internal fun store(kind: Kind, info: JobInfo) {
            _jobs.update { it + (kind to info) }
        }

        /**
         * [title] وما بعدَه بياناتُ المقطعِ كما جُلِبت في الواجهةِ قبلَ التنزيل.
         * تُمرَّرُ لتُحفَظَ في السجلّ: الخدمةُ لا تعرفُها ولا تُعيدُ جلبَها، فسؤالُ
         * yt-dlp مرّةً ثانيةً عمّا في اليدِ إهدارُ ثوانٍ وشبكة.
         */
        fun start(
            context: Context,
            url: String,
            isAudio: Boolean,
            choice: String,
            container: String? = null,
            title: String? = null,
            uploader: String? = null,
            duration: String? = null,
            thumbnail: String? = null,
            sectionStart: Int = -1,
            sectionEnd: Int = -1,
            playlistFolder: String? = null,
            playlistItems: IntArray? = null,
            playlistTitle: String? = null,
            isFile: Boolean = false,
        ) {
            val intent = Intent(context, DownloadService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_URL, url)
                .putExtra(EXTRA_IS_AUDIO, isAudio)
                .putExtra(EXTRA_IS_FILE, isFile)
                .putExtra(EXTRA_CHOICE, choice)
                .putExtra(EXTRA_CONTAINER, container)
                .putExtra(EXTRA_TITLE, title)
                .putExtra(EXTRA_UPLOADER, uploader)
                .putExtra(EXTRA_DURATION, duration)
                .putExtra(EXTRA_THUMB, thumbnail)
                .putExtra(EXTRA_START, sectionStart)
                .putExtra(EXTRA_END, sectionEnd)
                .putExtra(EXTRA_PL_FOLDER, playlistFolder)
                .putExtra(EXTRA_PL_ITEMS, playlistItems)
                .putExtra(EXTRA_PL_TITLE, playlistTitle)
            androidx.core.content.ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context, kind: Kind) {
            context.startService(
                Intent(context, DownloadService::class.java)
                    .setAction(ACTION_STOP)
                    .putExtra(EXTRA_KIND, kind.name)
            )
        }
    }
}

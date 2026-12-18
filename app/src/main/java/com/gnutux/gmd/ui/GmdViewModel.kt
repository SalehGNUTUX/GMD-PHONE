package com.gnutux.gmd.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.gnutux.gmd.data.Settings
import com.gnutux.gmd.download.AudioFormat
import com.gnutux.gmd.download.DownloadService
import com.gnutux.gmd.download.JobInfo
import com.gnutux.gmd.history.HistoryEntry
import com.gnutux.gmd.history.HistoryStore
import com.gnutux.gmd.history.Outcome
import com.gnutux.gmd.download.Downloader
import com.gnutux.gmd.download.Extra
import com.gnutux.gmd.download.MediaText
import com.gnutux.gmd.download.MediaInfo
import com.gnutux.gmd.download.PlaylistInfo
import com.gnutux.gmd.download.Quality
import com.gnutux.gmd.download.Section
import com.gnutux.gmd.download.VideoFormat
import com.gnutux.gmd.GmdApp
import com.gnutux.gmd.ToolsState
import com.gnutux.gmd.media.MediaLibrary
import com.gnutux.gmd.media.Trimmer
import com.gnutux.gmd.player.Track
import com.gnutux.gmd.update.UpdateDownload
import com.gnutux.gmd.update.UpdateService
import com.gnutux.gmd.update.Updater
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

/** حالةُ تحديثِ ثنائيّ yt-dlp. */
sealed interface ToolPhase {
    data object Idle : ToolPhase
    data object Working : ToolPhase
    data object UpToDate : ToolPhase
    /** تنزيلٌ يعملُ به الآن. */
    data object Busy : ToolPhase
    data class Updated(val version: String) : ToolPhase
    data class Failed(val message: String) : ToolPhase
}

sealed interface UpdatePhase {
    data object Idle : UpdatePhase
    data object Checking : UpdatePhase
    data object UpToDate : UpdatePhase
    data class Available(val info: Updater.Check) : UpdatePhase
    data class Downloading(val received: Long, val total: Long) : UpdatePhase
    data class Downloaded(val file: File) : UpdatePhase
    data class Error(val message: String) : UpdatePhase
}

/** يقبل ثوانيَ مجرّدة، أو m:ss، أو h:mm:ss. ويُعيد null إن لم يصحّ. */
fun parseClock(text: String): Int? {
    val t = text.trim()
    if (t.isEmpty()) return null
    val parts = t.split(":")
    if (parts.size > 3) return null
    var total = 0
    for (p in parts) {
        val n = p.trim().toIntOrNull() ?: return null
        if (n < 0) return null
        total = total * 60 + n
    }
    return total
}

private fun formatClock(t: Int): String =
    if (t >= 3600) "%d:%02d:%02d".format(Locale.ROOT, t / 3600, (t % 3600) / 60, t % 60)
    else "%d:%02d".format(Locale.ROOT, t / 60, t % 60)

/**
 * حالةُ قسمٍ واحدٍ من قسمَي التنزيل: رابطُه ومعلوماتُه وقائمتُه وخياراتُه.
 *
 * كانت هذه الحقولُ في نموذجِ العرضِ مرّةً واحدةً يتقاسمُها القسمان، فيرى المستخدمُ
 * في قسمِ الفيديو رابطَ الصوتِ وقائمتَه وتقدُّمَه، ولا يستطيعُ أن يُنزّلَ في أحدِهما
 * وهو يعملُ في الآخر. والقسمانِ عملانِ مستقلّانِ فحالتاهما مستقلّتان.
 */
class SectionState(
    private val application: Application,
    private val scope: CoroutineScope,
    val isAudio: Boolean,
) {
    val url = MutableStateFlow("")
    val quality = MutableStateFlow(Quality.P1080)
    /** حاويةُ الفيديو: MP4 افتراضاً لأنّها أوسعُ ما تقبلُه المشغّلاتُ والمعارض. */
    val videoFormat = MutableStateFlow(VideoFormat.MP4)
    val audioFormat = MutableStateFlow(AudioFormat.MP3)

    /** ما يُمرَّرُ للخدمةِ ويُحفَظُ في السجلّ: صيغةُ الصوتِ أو جودةُ الفيديو. */
    fun choice(): String = if (isAudio) audioFormat.value.name else quality.value.name

    // ── الاقتصاص ──────────────────────────────────────────────────────────────
    // النصُّ يبقى كما يكتبه المستخدم ويُحلَّل عند الطلب، فتحويله رقماً مع كلِّ حرفٍ
    // يمنعه من كتابة «1:05» أصلاً — تُمسَح «:» قبل أن يبلغها.
    val clipEnabled = MutableStateFlow(false)
    val clipStart = MutableStateFlow("")
    val clipEnd = MutableStateFlow("")

    /** المقطع المطلوب، أو null إن كان الاقتصاص مطفأً أو حدّاه غير صالحين. */
    fun section(): Section? {
        if (!clipEnabled.value) return null
        val s = parseClock(clipStart.value) ?: 0
        val e = parseClock(clipEnd.value) ?: return null
        return Section(s, e).takeIf { it.valid }
    }

    /** يملأ حقول الاقتصاص من محاولةٍ سابقة، لتُعاد بمثلها. */
    fun setSection(start: Int?, end: Int?) {
        if (start == null || end == null) {
            clipEnabled.value = false; clipStart.value = ""; clipEnd.value = ""
            return
        }
        clipEnabled.value = true
        clipStart.value = formatClock(start)
        clipEnd.value = formatClock(end)
    }

    private val _info = MutableStateFlow<MediaInfo?>(null)
    val info: StateFlow<MediaInfo?> = _info

    private val _infoLoading = MutableStateFlow(false)
    val infoLoading: StateFlow<Boolean> = _infoLoading

    private val _infoError = MutableStateFlow<String?>(null)
    val infoError: StateFlow<String?> = _infoError

    private val _playlist = MutableStateFlow<PlaylistInfo?>(null)
    val playlist: StateFlow<PlaylistInfo?> = _playlist

    /** مؤشّرات العناصر المختارة؛ الكلُّ مختارٌ عند الكشف كما في نسخة الحاسوب. */
    val playlistSelection = MutableStateFlow<Set<Int>>(emptySet())

    fun togglePlaylistItem(index: Int) {
        val s = playlistSelection.value
        playlistSelection.value = if (index in s) s - index else s + index
    }

    fun togglePlaylistAll() {
        val all = _playlist.value?.entries?.map { it.index }?.toSet().orEmpty()
        playlistSelection.value = if (playlistSelection.value.size == all.size) emptySet() else all
    }

    private var autoInfoJob: Job? = null

    /**
     * رابطٌ ينتظرُ أن يطلبَ صاحبُه معلوماتِه بنفسِه، ولا يُسأَلُ عنه yt-dlp تلقائيّاً.
     *
     * وذلك في حالتَين: رابطٌ وصلَ من تطبيقٍ آخرَ بالمشاركةِ أو بالفتح — فلا تطرقُ
     * صفحةٌ ما عنواناً عبرَ GMD بمجرّدِ أن تُرسِلَه إليه — ورابطٌ إلى الجهازِ نفسِه أو
     * شبكتِه المحلّيّة. والواجهةُ تعرضُ مكانَ المعاينةِ زرّاً يُطلِقُ الجلب.
     */
    private val _awaitingFetch = MutableStateFlow(false)
    val awaitingFetch: StateFlow<Boolean> = _awaitingFetch

    /**
     * كلُّ تغييرٍ للرابطِ يُطلِقُ جلبَ المعلوماتِ من تلقائِه، بعدَ مهلةٍ قصيرة.
     *
     * المهلةُ ليست زينة: `setUrl` تُستدعى على كلِّ حرفٍ يُكتَب، وبلا تأخيرٍ يُشغَّلُ
     * yt-dlp عشراتِ المرّاتِ في ثانية. وكلُّ استدعاءٍ جديدٍ يُلغي سابقَه، فلا تصلُ
     * إلّا نتيجةُ الرابطِ الأخير.
     */
    fun setUrl(value: String, fromIntent: Boolean = false) {
        url.value = value
        _info.value = null
        _infoError.value = null
        _playlist.value = null
        playlistSelection.value = emptySet()
        autoInfoJob?.cancel()
        _infoLoading.value = false
        _awaitingFetch.value = false

        val target = value.trim()
        if (!Downloader.isSupportedUrl(target)) return
        if (fromIntent || Downloader.isPrivateHost(target)) {
            _awaitingFetch.value = true
            return
        }

        autoInfoJob = scope.launch {
            delay(AUTO_INFO_DELAY_MS)
            fetchAll(target)
        }
    }

    /** الجلبُ الذي طلبَه المستخدمُ بنفسِه لرابطٍ لا يُجلَبُ تلقائيّاً. */
    fun fetchNow() {
        val target = url.value.trim()
        if (!Downloader.isSupportedUrl(target)) return
        // الأدواتُ قد تكونُ ما تزالُ تُهيَّأُ: يبقى الزرُّ فيُعادُ نقرُه بعدَها
        if (GmdApp.instance.tools.value !is ToolsState.Ready) return
        _awaitingFetch.value = false
        autoInfoJob?.cancel()
        autoInfoJob = scope.launch { fetchAll(target) }
    }

    private suspend fun fetchAll(target: String) {
        // الأدواتُ قد تكونُ ما تزالُ تُهيَّأُ عندَ أوّلِ تشغيل
        if (GmdApp.instance.tools.value !is ToolsState.Ready) return
        _infoLoading.value = true
        // الكشفُ عن القائمة أوّلاً: `--flat-playlist` طلبٌ واحدٌ مهما طالت،
        // ولو سألنا عن المقطعِ أوّلاً لجلبنا بياناتِ أوّلِ عنصرٍ لا القائمة.
        val pl = Downloader.fetchPlaylist(target)
        if (pl != null) {
            _playlist.value = pl
            playlistSelection.value = pl.entries.map { it.index }.toSet()
        } else {
            Downloader.fetchInfo(target).fold(
                onSuccess = { _info.value = it },
                onFailure = { _infoError.value = it.message ?: "failed" },
            )
        }
        _infoLoading.value = false
    }

    /**
     * يستعيدُ قسماً تركَه المستخدمُ يعملُ ثمّ أغلقَ التطبيق.
     *
     * ولا يُطلَقُ الجلبُ التلقائيُّ هنا: التنزيلُ جارٍ فعلاً، وسؤالُ yt-dlp عن رابطٍ
     * يُنزَّلُ الآنَ إنفاقٌ للشبكةِ على ما لا يُنتظَر. لكنّ القائمةَ تُجلَبُ إن كانت
     * المهمّةُ قائمةَ تشغيل، فبلا عناصرِها لا يُرى ما تمَّ منها.
     */
    fun restore(info: JobInfo) {
        if (url.value.isNotBlank()) return
        url.value = info.url
        runCatching {
            if (isAudio) audioFormat.value = AudioFormat.valueOf(info.choice)
            else quality.value = Quality.valueOf(info.choice)
        }
        info.container?.let { c -> runCatching { videoFormat.value = VideoFormat.valueOf(c) } }
        setSection(info.sectionStart, info.sectionEnd)
        if (info.playlistItems.isNotEmpty()) {
            playlistSelection.value = info.playlistItems.toSet()
            autoInfoJob?.cancel()
            autoInfoJob = scope.launch {
                if (GmdApp.instance.tools.value !is ToolsState.Ready) return@launch
                _playlist.value = Downloader.fetchPlaylist(info.url)
            }
        }
    }

    fun loadInfo() {
        val target = url.value.trim()
        if (target.isEmpty()) return
        // ما ليسَ رابطَ ويبٍ لا يُعطى لـyt-dlp: يقبلُ مساراتٍ محلّيّةً ومخطَّطاتٍ أخرى
        if (!Downloader.isSupportedUrl(target)) {
            _infoError.value = application.getString(com.gnutux.gmd.R.string.err_bad_url)
            return
        }
        _awaitingFetch.value = false
        scope.launch {
            _infoLoading.value = true
            _infoError.value = null
            Downloader.fetchInfo(target).fold(
                onSuccess = { _info.value = it },
                onFailure = { _infoError.value = it.message ?: "failed" },
            )
            _infoLoading.value = false
        }
    }

    private companion object {
        /** مهلةُ الهدوءِ قبلَ سؤالِ yt-dlp عن رابطٍ يُكتَبُ حرفاً حرفاً. */
        const val AUTO_INFO_DELAY_MS = 700L
    }
}

class GmdViewModel(app: Application) : AndroidViewModel(app) {

    private val settings = Settings(app)

    /** قسمانِ مستقلّانِ يعملانِ معاً: رابطٌ هنا وآخرُ هناك، وتنزيلانِ متوازيان. */
    val video = SectionState(app, viewModelScope, isAudio = false)
    val audio = SectionState(app, viewModelScope, isAudio = true)

    /** شاشةُ «معلومات الوسائط» ترابطُها الخاصّ: سؤالٌ لا يُبدِّلُ تنزيلاً جارياً. */
    val probe = SectionState(app, viewModelScope, isAudio = false)

    fun section(isAudio: Boolean): SectionState = if (isAudio) audio else video

    /**
     * رابطُ قسمِ الملفّات. في النموذجِ لا في الشاشة كي لا يضيعَ بالتنقُّل، كحقلَي
     * القسمَين الآخرَين.
     */
    val fileUrl = kotlinx.coroutines.flow.MutableStateFlow("")

    /** رابطُ «خيارات إضافيّة» وما اختيرَ فيها: `TEXT` أو `LIST` أو اسمُ [Extra]. */
    val extraUrl = MutableStateFlow("")
    val extraChoice = MutableStateFlow("TEXT")

    private val _text = MutableStateFlow<Result<MediaText>?>(null)
    val text: StateFlow<Result<MediaText>?> = _text
    private val _textLoading = MutableStateFlow(false)
    val textLoading: StateFlow<Boolean> = _textLoading
    private var textJob: Job? = null

    fun setExtraUrl(value: String) {
        extraUrl.value = value
        // جوابُ رابطٍ سابقٍ لا يبقى تحتَ رابطٍ جديد
        textJob?.cancel(); _text.value = null; _textLoading.value = false
    }

    fun fetchText() {
        textJob?.cancel()
        textJob = viewModelScope.launch {
            _text.value = null; _textLoading.value = true
            val r = Downloader.fetchText(extraUrl.value)
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            _text.value = r; _textLoading.value = false
        }
    }

    /**
     * محاولةٌ ناجحةٌ سابقةٌ لهذا الرابطِ المباشرِ بعينِه. والمطابقةُ على النصِّ بعدَ
     * القصّ لا على مفتاحٍ مطبَّع: معاملاتُ الرابطِ المباشرِ قد تكونُ هي الملفّ.
     */
    suspend fun findPreviousFile(url: String): HistoryEntry? {
        val u = url.trim()
        if (u.isBlank()) return null
        return HistoryStore.all(getApplication()).firstOrNull {
            it.outcome == Outcome.SUCCESS && it.isFile && it.url.trim() == u
        }
    }

    /** روابطُ ما نزلَ في قسمِ الملفّات، بالاسمِ الذي حُفِظَ به — لنسخِ الرابطِ من القائمة. */
    suspend fun fileSources(): Map<String, String> =
        HistoryStore.all(getApplication())
            .filter { it.isFile && it.outcome == Outcome.SUCCESS && it.savedName != null }
            // الأحدثُ يغلبُ إن تكرّرَ الاسم
            .sortedBy { it.timestamp }
            .associate { it.savedName!! to it.url }

    init {
        // حالةُ التنزيل تُملَى من الخدمة لا من هنا، فهي التي تبقى حيّةً بعد
        // مغادرة الواجهة، وإليها يعود المستخدمُ فيجد التقدُّم كما تركه.
        viewModelScope.launch {
            UpdateService.state.collect { s ->
                when (s) {
                    is UpdateDownload.Running -> _update.value =
                        UpdatePhase.Downloading(s.received, s.total)
                    is UpdateDownload.Done -> _update.value = UpdatePhase.Downloaded(s.file)
                    is UpdateDownload.Failed -> _update.value = UpdatePhase.Error(s.message)
                    UpdateDownload.Idle -> Unit
                }
            }
        }
    }

    /**
     * يُعيدُ إلى الشاشةِ ما كانَ يعملُ حينَ أُغلِقَ التطبيق.
     *
     * الخدمةُ تبقى حيّةً بإشعارِها بينما تُهدَمُ الشاشةُ ونموذجُها معها، فكانَ
     * المستخدمُ يعودُ إلى حقلٍ فارغٍ وشريطٍ ساكنٍ والتنزيلُ يجري في الخلفيّة.
     */
    fun restoreRunningJobs() {
        val jobs = DownloadService.jobs.value
        jobs.forEach { (kind, info) ->
            when (kind) {
                // قسمُ الملفّاتِ حقلٌ واحدٌ لا جودةَ فيه ولا قائمة
                Downloader.Kind.FILE -> fileUrl.value = info.url
                Downloader.Kind.EXTRA -> {
                    extraUrl.value = info.url
                    Extra.of(info.choice)?.let { extraChoice.value = it.name }
                }
                else -> section(kind == Downloader.Kind.AUDIO).restore(info)
            }
        }
        // ومدخلاتُ السجلِّ الموسومةُ «سارية» ولا مهمّةَ لها: خدمةٌ قُتِلت مع عمليّتِها
        // فلم يُكتَب ختامُها. تُختَمُ ملغاةً بدلَ أن تبقى تكذبُ على صاحبِها.
        viewModelScope.launch {
            HistoryStore.settleOrphans(getApplication(), 
                jobs.values.map { it.entryId }.toSet() +
                    DownloadService.queued.value.map { it.entryId })
        }
    }

    fun parseClock(text: String): Int? = com.gnutux.gmd.ui.parseClock(text)

    /**
     * محاولةٌ ناجحةٌ سابقةٌ لنفسِ الرابطِ ونفسِ النوع، أو `null`.
     *
     * فمن نزّلَ مقطعاً بالأمسِ ثمّ لصقَ رابطَه اليومَ لا يُترَكُ يُنزّلُه ثانيةً وهو
     * لا يدري — بياناتٌ وزمنٌ ومساحةٌ تُنفَقُ على ما في يدِه.
     *
     * والمطابقةُ على مفتاحٍ مطبَّعٍ لا على النصِّ الخام: روابطُ المشاركةِ تحملُ
     * `si=` مختلفاً في كلِّ مرّة، فمقارنةُ الحرفِ بالحرفِ لا تُطابِقُ رابطَين
     * لمقطعٍ واحد.
     */
    suspend fun findPrevious(url: String, isAudio: Boolean): HistoryEntry? {
        val key = urlKey(url)
        if (key.isBlank()) return null
        return HistoryStore.all(getApplication()).firstOrNull {
            it.outcome == Outcome.SUCCESS && !it.isFile && it.isAudio == isAudio && urlKey(it.url) == key
        }
    }

    /**
     * صفُّ التشغيلِ الذي يخصُّ مدخلاً ناجحاً في السجلّ.
     *
     * ومدخلُ قائمةِ التشغيلِ مدخلٌ واحدٌ بمجلَّدِها لا سطرٌ لكلِّ ملفّ، فالصفُّ يُبنى
     * من المعرضِ بمجلَّدِها مرتَّباً بالاسم — والاسمُ يبدأُ برقمِ العنصر — لا من
     * عنوانِ آخرِ ملفٍّ حُفِظ. وإلّا شُغِّلَ مقطعٌ واحدٌ ممّا طلبَ صاحبُه سماعَه كلَّه.
     */
    suspend fun queueFor(entry: HistoryEntry): List<Track> {
        if (!entry.isAudio) return emptyList()
        val folder = entry.savedPath
            ?.substringAfter("${android.os.Environment.DIRECTORY_MUSIC}/GMD/", "")
            ?.trim('/')?.takeIf { it.isNotBlank() }
        if (folder != null) {
            val items = MediaLibrary.list(getApplication())
                .filter { it.isAudio && it.folder == folder }
                .sortedBy { it.name }
            if (items.isNotEmpty()) {
                return items.map { Track(it.uri.toString(), it.name, it.durationMs) }
            }
        }
        val uri = entry.savedUri ?: return emptyList()
        return listOf(Track(uri, entry.savedName ?: entry.title.orEmpty(), 0L))
    }

    private fun urlKey(url: String): String = runCatching {
        val u = Uri.parse(url.trim())
        val v = u.getQueryParameter("v")
        val list = u.getQueryParameter("list")
        buildString {
            append(u.host.orEmpty().removePrefix("www.").removePrefix("m."))
            append(u.path.orEmpty().trimEnd('/'))
            v?.let { append("?v=").append(it) }
            list?.let { append("&list=").append(it) }
        }.lowercase()
    }.getOrDefault(url.trim().lowercase())

    // ── اقتصاصُ ملفٍّ من الجهاز ────────────────────────────────────────────────
    // حالةٌ مستقلّةٌ عن حقولِ الاقتصاصِ عندَ التنزيل: الشاشتانِ تعملانِ على مادّتَين
    // مختلفتَين، وخلطُهما يجعلُ اختيارَ ملفٍّ يُبدِّلُ حدَّي رابطٍ قيدَ التنزيل.
    /** مادّةُ شاشةِ التقليص. */
    val shrinkSource = MutableStateFlow<Trimmer.Source?>(null)

    private val _trimSource = MutableStateFlow<Trimmer.Source?>(null)
    val trimSource: StateFlow<Trimmer.Source?> = _trimSource
    val trimStart = MutableStateFlow("")
    val trimEnd = MutableStateFlow("")

    /**
     * يُبدِّل مادّةَ الاقتصاص، ويُصفّر الحدَّين فلا يبقى حدُّ ملفٍّ على ملفٍّ آخر.
     *
     * والحدُّ الأعلى يُملأُ بمدّةِ المقطعِ إن عرفَها النظام: القصُّ يبدأُ من مقطعٍ
     * كاملٍ يُقلَّمُ طرفاه، فالمدّةُ هي المبدأُ الطبيعيُّ لا حقلٌ فارغٌ يُملأُ باليد.
     * ومن أرادَ أقلَّ منها غيَّرَ الرقم.
     */
    fun setTrimSource(source: Trimmer.Source?) {
        _trimSource.value = source
        trimStart.value = ""
        trimEnd.value = source?.durationMs
            ?.takeIf { it > 0 }
            ?.let { clockOf(it / 1000) }
            .orEmpty()
    }

    /** ثوانٍ إلى `H:MM:SS`، وهي الصيغةُ التي تقرؤها حقولُ الوقتِ الثلاثة. */
    private fun clockOf(seconds: Long): String =
        "%d:%02d:%02d".format(Locale.ROOT, seconds / 3600, (seconds % 3600) / 60, seconds % 60)

    private val _ytdlpVersion = MutableStateFlow<String?>(null)
    val ytdlpVersion: StateFlow<String?> = _ytdlpVersion

    private val _update = MutableStateFlow<UpdatePhase>(UpdatePhase.Idle)
    val update: StateFlow<UpdatePhase> = _update

    val autoCheckUpdates = settings.autoCheckUpdates
    val allowPrerelease = settings.allowPrerelease
    val squareCards = settings.squareCards
    val connections = settings.connections
    val autoTools = settings.autoTools
    fun setAutoTools(value: Boolean) = viewModelScope.launch { settings.setAutoTools(value) }
    fun setConnections(value: Int) = viewModelScope.launch { settings.setConnections(value) }

    fun loadYtDlpVersion() {
        viewModelScope.launch { _ytdlpVersion.value = Downloader.version(getApplication()) }
    }

    private val _ytdlpPhase = MutableStateFlow<ToolPhase>(ToolPhase.Idle)
    val ytdlpPhase: StateFlow<ToolPhase> = _ytdlpPhase

    /**
     * تحديثُ ثنائيّ yt-dlp.
     *
     * كانت الحالةُ لا تُعرَض: يُنقَر الزرُّ فلا دوّارةَ ولا رسالة، ولا يُدرى أعملَ
     * أم لم يعمل. صارت المراحلُ مكشوفةً كما في تحديثِ البرنامج نفسِه.
     */
    fun updateYtDlp(onDone: (Boolean) -> Unit = {}) {
        if (_ytdlpPhase.value is ToolPhase.Working) return
        viewModelScope.launch {
            _ytdlpPhase.value = ToolPhase.Working
            val result = Downloader.updateYtDlp(getApplication())
            _ytdlpVersion.value = Downloader.version(getApplication())
            _ytdlpPhase.value = result.fold(
                onSuccess = { status ->
                    when (status) {
                        Downloader.ToolUpdate.UPDATED -> ToolPhase.Updated(_ytdlpVersion.value.orEmpty())
                        Downloader.ToolUpdate.CURRENT -> ToolPhase.UpToDate
                        Downloader.ToolUpdate.BUSY -> ToolPhase.Busy
                    }
                },
                onFailure = { ToolPhase.Failed(it.message ?: it::class.java.simpleName) },
            )
            onDone(result.isSuccess)
        }
    }

    fun dismissYtDlpPhase() { _ytdlpPhase.value = ToolPhase.Idle }

    // ── التحديثُ الذاتيّ ───────────────────────────────────────────────────────
    fun setAutoCheck(value: Boolean) = viewModelScope.launch { settings.setAutoCheckUpdates(value) }
    fun setAllowPrerelease(value: Boolean) = viewModelScope.launch { settings.setAllowPrerelease(value) }
    fun setSquareCards(value: Boolean) = viewModelScope.launch { settings.setSquareCards(value) }

    /** رسالةُ الإصدارِ الجديدِ معروضةٌ الآن. */
    private val _askUpdate = MutableStateFlow(false)
    val askUpdate: StateFlow<Boolean> = _askUpdate

    fun showUpdate() { _askUpdate.value = true }

    /** «لاحقاً»: تسكتُ الرسالةُ عن هذه النسخةِ يوماً، ويبقى الشريطُ في أعلى الشاشة. */
    fun postponeUpdate() {
        _askUpdate.value = false
        (_update.value as? UpdatePhase.Available)?.let { viewModelScope.launch { settings.postponeUpdate(it.info.version) } }
    }

    /**
     * عندَ كلِّ فتحٍ وكلَّ ستِّ ساعاتٍ والتطبيقُ مفتوح: تحديثُ yt-dlp بصمت، وفحصُ إصدارٍ جديد
     * تظهرُ رسالتُه إن وُجِد.
     */
    suspend fun onOpen() {
        viewModelScope.launch {
            if (GmdApp.instance.tools.first { it !is ToolsState.Preparing } !is ToolsState.Ready) return@launch
            if (Downloader.autoUpdateYtDlp(getApplication()) == Downloader.ToolUpdate.UPDATED) loadYtDlpVersion()
        }
        if (!settings.autoCheckUpdates.first()) return
        if (System.currentTimeMillis() - settings.lastUpdateCheck.first() < Settings.OPEN_INTERVAL_MS) return
        val idle = { _update.value is UpdatePhase.Idle || _update.value is UpdatePhase.UpToDate || _update.value is UpdatePhase.Available }
        if (!idle()) return
        val result = Updater.check(getApplication(), settings.allowPrerelease.first())
        if (!result.ok) return   // بلا شبكة: يُعادُ في الفتحِ التالي
        settings.markUpdateChecked()
        if (!result.updateAvailable || !idle()) return
        _update.value = UpdatePhase.Available(result)
        val (version, at) = settings.updateLater.first()
        if (version != result.version || System.currentTimeMillis() - at > Settings.LATER_MS) _askUpdate.value = true
    }

    fun checkForUpdates() {
        viewModelScope.launch {
            _update.value = UpdatePhase.Checking
            val result = Updater.check(getApplication(), settings.allowPrerelease.first())
            settings.markUpdateChecked()
            _update.value = when {
                !result.ok -> UpdatePhase.Error(result.error ?: "failed")
                result.updateAvailable -> UpdatePhase.Available(result)
                else -> UpdatePhase.UpToDate
            }
        }
    }

    /**
     * يُسلّم التنزيلَ إلى خدمةٍ مقدِّمة.
     *
     * كان يجري في نطاق هذا الـViewModel، وأندرويد يُجمّد العمليّة حين تغادر
     * الواجهةُ المقدّمةَ — فحزمةٌ تقارب 40 م.ب تموت في منتصفها كلّما نظر
     * المستخدمُ في تطبيقٍ آخر. والاستئناف من موضع الانقطاع يتكفّل به
     * [Updater.download] بملفّ `.part` وترويسة `Range`.
     */
    fun downloadUpdate(asset: Updater.Asset) {
        UpdateService.reset()
        UpdateService.start(getApplication(), asset)
    }

    fun cancelUpdateDownload() {
        UpdateService.stop(getApplication())
        _update.value = UpdatePhase.Idle
        _askUpdate.value = false
    }
    fun dismissUpdate() { _update.value = UpdatePhase.Idle }
}

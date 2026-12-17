package com.gnutux.gmd.media

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.gnutux.gmd.MainActivity
import com.gnutux.gmd.R
import com.gnutux.gmd.data.LocalePrefs
import com.gnutux.gmd.download.Section
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** ما تعرضُه الواجهةُ عن الاقتصاصِ الجاري. */
sealed interface TrimProgress {
    data object Idle : TrimProgress
    /** نسخُ الملفِّ إلى مجلَّدِ العملِ حينَ لا مسارَ مباشرَ له. */
    data class Copying(val percent: Float) : TrimProgress
    data class Cutting(val percent: Float) : TrimProgress
    data object Saving : TrimProgress
    data class Done(
        val displayName: String, val relativePath: String, val uri: String,
        val before: Long = 0L, val after: Long = 0L,
    ) : TrimProgress
    data class Failed(val message: String) : TrimProgress
}

/**
 * خدمةٌ مقدِّمةٌ تُنفّذُ اقتصاصَ ملفٍّ من الجهاز.
 *
 * القصُّ بنسخِ التيّاراتِ سريعٌ في الغالب، لكنّ ملفّاً كبيراً بلا مسارٍ مباشرٍ
 * يُنسَخُ أوّلاً — وذلك قد يطولُ دقائق. وأندرويد يجمّدُ العمليّةَ حينَ تغادرُ
 * الواجهةُ المقدّمة، فما يجري في نطاقِ شاشةٍ يموتُ بمجرَّدِ أن ينظرَ المستخدمُ في
 * تطبيقٍ آخر: الإشعارُ الدائمُ هو ثمنُ بقاءِ العملِ حيّاً، وقفلُ اليقظةِ معه.
 */
class TrimService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var wakeLock: PowerManager.WakeLock? = null

    /**
     * أوقفَه المستخدمُ أو النظام. فقتلُ ffmpeg يُخرِجُه برمزٍ غيرِ صفر، وكانَ ذلك
     * يُعرَضُ «فشلَ الاقتصاص» لعملٍ أُلغِيَ عمداً، ويُعيدُ تحديثُ التقدُّمِ المتأخِّرُ
     * إشعاراً دائماً لا يُزاح بعدَ أن رُفِعَت صفةُ المقدِّمة.
     */
    @Volatile private var cancelRequested = false
    @Volatile private var running = false

    override fun onBind(intent: Intent?): IBinder? = null

    /** الإشعاراتُ بلغةِ الواجهةِ المختارة، لا بلغةِ النظامِ وحدَها. */
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(LocalePrefs.wrap(base))
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopWork(); return START_NOT_STICKY }
            ACTION_START -> Unit
            else -> { stopSelf(); return START_NOT_STICKY }
        }

        val uri = intent.getStringExtra(EXTRA_URI)?.let(Uri::parse)
        val name = intent.getStringExtra(EXTRA_NAME).orEmpty()
        val section = Section(
            intent.getIntExtra(EXTRA_START, -1),
            intent.getIntExtra(EXTRA_END, -1),
        )
        val shrink = intent.getStringExtra(EXTRA_LEVEL)?.let { level ->
            Codec.Shrink(
                runCatching { Codec.Level.valueOf(level) }.getOrDefault(Codec.Level.MEDIUM),
                intent.getIntExtra(EXTRA_TARGET, 0),
            )
        }
        // عملٌ واحدٌ في كلِّ مرّة: الترميزُ يأخذُ المعالجَ كلَّه
        if (running) return START_NOT_STICKY
        if (uri == null || (shrink == null && !section.valid)) { stopSelf(); return START_NOT_STICKY }

        val source = Trimmer.Source(
            uri = uri,
            displayName = name.ifBlank { "clip" },
            isAudio = intent.getBooleanExtra(EXTRA_IS_AUDIO, false),
            durationMs = intent.getLongExtra(EXTRA_DURATION, 0L),
            sizeBytes = intent.getLongExtra(EXTRA_SIZE, 0L),
        )

        cancelRequested = false
        _shrinking.value = shrink != null
        val title = getString(if (shrink != null) R.string.notif_shrinking else R.string.notif_trimming)
        // النظامُ قد يرفضُ صفةَ المقدِّمةِ فيرمي استثناءً يُسقِطُ التطبيق: يُعرَضُ فشلاً
        if (!startForegroundSafely(buildNotification(0, title, ongoing = true))) {
            _progress.value = TrimProgress.Failed(getString(R.string.err_fgs_start))
            stopSelf()
            return START_NOT_STICKY
        }
        acquireWakeLock()
        running = true

        scope.launch {
            _progress.value = TrimProgress.Cutting(0f)
            val result = Trimmer.trim(applicationContext, source, section, shrink) { phase ->
                _progress.value = when (phase) {
                    is Trimmer.Phase.Copying -> TrimProgress.Copying(phase.percent)
                    is Trimmer.Phase.Cutting -> TrimProgress.Cutting(phase.percent)
                    Trimmer.Phase.Saving -> TrimProgress.Saving
                }
                val percent = when (phase) {
                    // النسخُ نصفُ الطريقِ والقصُّ نصفُها، فالشريطُ لا يرتدُّ إلى
                    // الصفرِ حينَ تنتقلُ المرحلة
                    is Trimmer.Phase.Copying -> phase.percent / 2f
                    is Trimmer.Phase.Cutting -> if (shrink != null) phase.percent else 50f + phase.percent / 2f
                    Trimmer.Phase.Saving -> 100f
                }
                if (!cancelRequested) notify(buildNotification(percent.toInt(), title, ongoing = true))
            }

            result.fold(
                onSuccess = { saved ->
                    _progress.value = TrimProgress.Done(
                        saved.displayName, saved.relativePath, saved.uri.toString(),
                        source.sizeBytes, saved.bytes,
                    )
                    notify(buildNotification(100, getString(if (shrink != null) R.string.notif_shrink_done else R.string.notif_trim_done),
                        ongoing = false, text = saved.displayName))
                },
                onFailure = { t ->
                    // ما أوقفَه المستخدمُ أو النظامُ قد خُتِمَ هناك، فلا يُكتَبُ فوقَه
                    if (cancelRequested) return@fold
                    val msg = when {
                        t.message == Codec.ALREADY_SMALL -> getString(R.string.shrink_already_small)
                        t.message == Codec.TARGET_TOO_SMALL -> getString(R.string.shrink_target_small)
                        else -> t.message ?: t::class.java.simpleName
                    }
                    _progress.value = TrimProgress.Failed(msg)
                    notify(buildNotification(0, failedTitle(),
                        ongoing = false, text = msg))
                },
            )
            if (!cancelRequested) finish()
        }
        return START_NOT_STICKY
    }

    private fun failedTitle() = getString(
        if (_shrinking.value) R.string.notif_shrink_failed else R.string.notif_trim_failed)

    private fun stopWork() {
        cancelRequested = true
        Trimmer.cancel()
        _progress.value = TrimProgress.Idle
        finish(remove = true)
    }

    /** أندرويد 15 يحدُّ خدماتِ dataSync بوقتٍ يوميّ؛ يُوقَفُ العملُ ويُختَمُ فاشلاً بسببِه. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        cancelRequested = true
        Trimmer.cancel()
        val msg = getString(R.string.err_fgs_timeout)
        _progress.value = TrimProgress.Failed(msg)
        finish(remove = true)
        notify(buildNotification(0, failedTitle(), ongoing = false, text = msg))
    }

    /**
     * [remove] حينَ أُوقِفَ العمل: يُزالُ الإشعارُ معه. وإلّا فُصِلَ إشعارُ النهايةِ
     * عن الخدمةِ ليبقى خبراً يُزيحُه المستخدم.
     */
    private fun finish(remove: Boolean = false) {
        running = false
        releaseWakeLock()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(if (remove) STOP_FOREGROUND_REMOVE else STOP_FOREGROUND_DETACH)
        } else @Suppress("DEPRECATION") stopForeground(remove)
        if (remove) runCatching { getSystemService(NotificationManager::class.java).cancel(NOTIF_ID) }
        stopSelf()
    }

    override fun onDestroy() {
        releaseWakeLock()
        scope.cancel()
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(CHANNEL, getString(R.string.notif_channel_trim),
            NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(
        percent: Int,
        title: String,
        ongoing: Boolean,
        text: String? = null,
    ): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        return NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_crop)
            .setContentIntent(open)
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .apply {
                if (ongoing) {
                    setProgress(100, percent.coerceIn(0, 100), percent <= 0)
                    addAction(0, getString(R.string.notif_stop),
                        PendingIntent.getService(this@TrimService, 1,
                            Intent(this@TrimService, TrimService::class.java).setAction(ACTION_STOP),
                            PendingIntent.FLAG_IMMUTABLE))
                }
            }
            .build()
    }

    private fun notify(n: Notification) {
        runCatching { getSystemService(NotificationManager::class.java).notify(NOTIF_ID, n) }
    }

    private fun startForegroundSafely(n: Notification): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, n)
        }
        true
    } catch (_: Throwable) {
        false
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "gmd:trim").apply {
            setReferenceCounted(false)
            acquire(3 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
    }

    companion object {
        private const val CHANNEL = "gmd.trim"
        /** يخالفُ معرِّفَ إشعارِ التنزيلِ كي لا يطمسَ أحدُهما الآخر. */
        private const val NOTIF_ID = 1003
        const val ACTION_START = "com.gnutux.gmd.TRIM_START"
        const val ACTION_STOP = "com.gnutux.gmd.TRIM_STOP"
        private const val EXTRA_URI = "uri"
        private const val EXTRA_NAME = "name"
        private const val EXTRA_IS_AUDIO = "isAudio"
        private const val EXTRA_DURATION = "durationMs"
        private const val EXTRA_SIZE = "sizeBytes"
        private const val EXTRA_START = "start"
        private const val EXTRA_END = "end"
        private const val EXTRA_LEVEL = "level"
        private const val EXTRA_TARGET = "targetMb"

        private val _progress = MutableStateFlow<TrimProgress>(TrimProgress.Idle)
        val progress: StateFlow<TrimProgress> = _progress

        /** أهو تقليصٌ أم اقتصاص؟ الخدمةُ واحدةٌ ولكلٍّ شاشتُه، فلا تعرضُ إحداهما عملَ الأخرى. */
        private val _shrinking = MutableStateFlow(false)
        val shrinking: StateFlow<Boolean> = _shrinking

        val busy: Boolean get() = _progress.value.let {
            it is TrimProgress.Copying || it is TrimProgress.Cutting || it is TrimProgress.Saving
        }

        fun reset() { _progress.value = TrimProgress.Idle }

        fun start(context: Context, source: Trimmer.Source, section: Section?, shrink: Codec.Shrink? = null) {
            val intent = Intent(context, TrimService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_URI, source.uri.toString())
                .putExtra(EXTRA_NAME, source.displayName)
                .putExtra(EXTRA_IS_AUDIO, source.isAudio)
                .putExtra(EXTRA_DURATION, source.durationMs)
                .putExtra(EXTRA_SIZE, source.sizeBytes)
                .putExtra(EXTRA_START, section?.startSec ?: -1)
                .putExtra(EXTRA_END, section?.endSec ?: -1)
                .putExtra(EXTRA_LEVEL, shrink?.level?.name)
                .putExtra(EXTRA_TARGET, shrink?.targetMb ?: 0)
            androidx.core.content.ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.startService(Intent(context, TrimService::class.java).setAction(ACTION_STOP))
        }
    }
}

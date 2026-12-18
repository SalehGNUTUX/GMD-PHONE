package com.gnutux.gmd.update

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.gnutux.gmd.GmdApp
import com.gnutux.gmd.MainActivity
import com.gnutux.gmd.R
import com.gnutux.gmd.ToolsState
import com.gnutux.gmd.data.LocalePrefs
import com.gnutux.gmd.data.Settings
import com.gnutux.gmd.download.Downloader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * الفحصُ الدوريُّ والتطبيقُ مغلق: إشعارٌ إن صدرَ إصدارٌ جديد، وتحديثُ yt-dlp بلا سؤال.
 *
 * و`JobScheduler` من النظامِ نفسِه، يجمعُ العملَ مع غيرِه فلا يوقظُ الجهازَ وحدَه؛ ولا خدمةَ
 * دائمةً ولا مكتبةَ تُزادُ إلى الحزمة.
 */
class CheckJob : JobService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun attachBaseContext(base: Context) = super.attachBaseContext(LocalePrefs.wrap(base))

    override fun onStartJob(params: JobParameters): Boolean {
        scope.launch {
            runCatching { checkApp() }
            runCatching {
                if (withTimeoutOrNull(120_000) { GmdApp.instance.tools.first { it is ToolsState.Ready } } != null)
                    Downloader.autoUpdateYtDlp(applicationContext)
            }
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean { scope.cancel(); return true }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    private suspend fun checkApp() {
        val settings = Settings(applicationContext)
        if (!settings.autoCheckUpdates.first()) return
        val r = Updater.check(applicationContext, settings.allowPrerelease.first())
        if (!r.ok || !r.updateAvailable || settings.notifiedUpdate.first() == r.version) return
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) manager.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.notif_channel_new), NotificationManager.IMPORTANCE_DEFAULT))
        manager.notify(NOTIFICATION, NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle(getString(R.string.update_banner, r.version))
            .setContentText(getString(R.string.update_tap))
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .setAutoCancel(true)
            .build())
        settings.markUpdateNotified(r.version)
    }

    companion object {
        private const val JOB = 4001
        private const val NOTIFICATION = 1040
        private const val CHANNEL = "gmd.new_version"
        private const val PERIOD_MS = 12L * 60 * 60 * 1000

        /** يُستدعى عندَ كلِّ إقلاعٍ ولا يُعيدُ ما جُدوِل، وإلّا تأخّرَ الفحصُ مع كلِّ فتح. */
        fun schedule(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            if (scheduler.allPendingJobs.any { it.id == JOB }) return
            scheduler.schedule(JobInfo.Builder(JOB, ComponentName(context, CheckJob::class.java))
                .setPeriodic(PERIOD_MS)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .build())
        }
    }
}

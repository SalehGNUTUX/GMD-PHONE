package com.gnutux.gmd

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.gnutux.gmd.data.ThemeMode
import com.gnutux.gmd.data.ThemePrefs
import com.gnutux.gmd.data.LocalePrefs
import com.gnutux.gmd.ui.GmdApp as GmdUi
import com.gnutux.gmd.ui.GmdTheme
import com.gnutux.gmd.ui.GmdViewModel

class MainActivity : ComponentActivity() {

    private var sharedUrl by mutableStateOf<String?>(null)
    private var systemDark by mutableStateOf(false)

    private val askNotifications =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    /** اللغةُ تُطبَّقُ قبلَ تحميلِ أيِّ مورد، وإلّا ظهرت الشاشةُ بلغةِ النظامِ ثمّ ارتدّت. */
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocalePrefs.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sharedUrl = extractUrl(intent)
        volumeControlStream = android.media.AudioManager.STREAM_MUSIC

        // بلا هذا الإذن لا يظهر إشعار التقدُّم على أندرويد 13 فما فوق، والتنزيل
        // يجري أعمى. يُطلب مرّةً ولا يُلحّ.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        systemDark = isNight(resources.configuration)
        setContent {
            val mode by ThemePrefs.mode(this).collectAsStateWithLifecycle()
            val dark = when (mode) {
                ThemeMode.SYSTEM -> systemDark
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
            }
            LaunchedEffect(dark) { paintWindow(dark) }
            GmdTheme(dark) {
                val vm: GmdViewModel = viewModel()
                GmdUi(vm = vm, incomingUrl = sharedUrl, onUrlConsumed = { sharedUrl = null })
            }
        }
    }

    /**
     * سمةُ النظامِ تُؤخَذُ من هنا لا من `isSystemInDarkTheme`: السياقُ المغلَّفُ باللغةِ يُثبِّتُ
     * إعداداتِه كلَّها عندَ الإنشاء، فلا يرى Compose تبدُّلَ السمةِ والتطبيقُ مفتوح.
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        systemDark = isNight(newConfig)
    }

    private fun isNight(c: Configuration) =
        c.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

    /** ما حولَ Compose من النافذة: أرضيّتُها والشريطانِ وأيقوناتُهما. */
    @Suppress("DEPRECATION")
    private fun paintWindow(dark: Boolean) {
        val background = (if (dark) 0xFF0B0B0D else 0xFFFAF9F8).toInt()
        window.setBackgroundDrawable(ColorDrawable(background))
        window.statusBarColor = background
        // قبلَ أندرويد 8 لا تُعتَّمُ أزرارُ الشريطِ السفليّ، فيبقى داكناً كي تُرى
        window.navigationBarColor =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) background else 0xFF0B0B0D.toInt()
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
    }

    /** التطبيق singleTask، فمشاركة رابطٍ ثانٍ تصل هنا لا إلى onCreate. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        extractUrl(intent)?.let { sharedUrl = it }
    }

    /**
     * ورقة المشاركة ترسل نصّاً حرّاً غالباً — عنوان المقطع ثمّ رابطه مثلاً — فنلتقط
     * أوّل رابطٍ فيه بدل رفض ما ليس رابطاً خالصاً.
     */
    private fun extractUrl(intent: Intent?): String? {
        val raw = when (intent?.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_VIEW -> intent.dataString
            else -> null
        } ?: return null
        return URL_RE.find(raw)?.value ?: raw.trim().takeIf { it.startsWith("http") }
    }

    private companion object {
        val URL_RE = Regex("""https?://\S+""")
    }
}

package com.gnutux.gmd.data

import android.app.UiModeManager
import android.content.Context
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

enum class ThemeMode { SYSTEM, LIGHT, DARK }

/**
 * سمةُ الواجهة. في SharedPreferences لا DataStore للسببِ نفسِه في [LocalePrefs]: تُقرَأُ قبلَ
 * رسمِ أوّلِ إطار، وإلّا ومضت الشاشةُ بالسمةِ الأخرى.
 */
object ThemePrefs {
    private const val FILE = "gmd-locale"
    private const val KEY = "ui_theme"

    private var state: MutableStateFlow<ThemeMode>? = null

    fun mode(context: Context): StateFlow<ThemeMode> = state ?: MutableStateFlow(
        runCatching {
            ThemeMode.valueOf(context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY, null)!!)
        }.getOrDefault(ThemeMode.SYSTEM)
    ).also { state = it }

    fun set(context: Context, mode: ThemeMode) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString(KEY, mode.name).apply()
        mode(context)
        state?.value = mode
        // وشاشةُ الإقلاعِ يرسمُها النظامُ قبلَ التطبيق، فيُعلَمُ بالاختيار
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) runCatching {
            context.getSystemService(UiModeManager::class.java).setApplicationNightMode(when (mode) {
                ThemeMode.SYSTEM -> UiModeManager.MODE_NIGHT_AUTO
                ThemeMode.LIGHT -> UiModeManager.MODE_NIGHT_NO
                ThemeMode.DARK -> UiModeManager.MODE_NIGHT_YES
            })
        }
    }
}

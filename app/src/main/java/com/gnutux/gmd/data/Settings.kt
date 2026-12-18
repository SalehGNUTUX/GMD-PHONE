package com.gnutux.gmd.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore("gmd-settings")

/** الإعدادات القليلة التي تحتاج البقاء بين الجلسات. */
class Settings(private val context: Context) {

    val autoCheckUpdates: Flow<Boolean> = context.dataStore.data.map { it[AUTO_CHECK] ?: true }
    val allowPrerelease: Flow<Boolean> = context.dataStore.data.map { it[ALLOW_PRE] ?: false }
    val lastUpdateCheck: Flow<Long> = context.dataStore.data.map { it[LAST_CHECK] ?: 0L }

    /**
     * شكلُ بطاقاتِ القائمةِ الرئيسة: مربَّعاتٌ اثنانِ في الصفِّ (الافتراض) أو
     * مستطيلاتٌ في عمودٍ واحد.
     *
     * والمربَّعُ افتراضاً كنسخةِ الحاسوب: تُرى ثمانيةُ أقسامٍ في شاشةٍ واحدةٍ بدلَ
     * أربعةٍ ونصف، ولكلِّ قسمٍ وصفُه تحتَ اسمِه.
     */
    val squareCards: Flow<Boolean> = context.dataStore.data.map { it[SQUARE_CARDS] ?: true }

    /** عددُ اتّصالاتِ التنزيلِ للملفِّ الواحد؛ 1 بلا تقسيم. */
    val connections: Flow<Int> = context.dataStore.data.map { it[CONNECTIONS] ?: DEFAULT_CONNECTIONS }

    suspend fun setConnections(value: Int) =
        context.dataStore.edit { it[CONNECTIONS] = value }.let { }

    /** آخرُ مرّةٍ حُدِّثَ فيها yt-dlp من تلقائِه. */
    val lastToolUpdate: Flow<Long> = context.dataStore.data.map { it[LAST_TOOL] ?: 0L }

    /** تحديثُ yt-dlp في الخلفيّةِ بلا سؤال. */
    val autoTools: Flow<Boolean> = context.dataStore.data.map { it[AUTO_TOOLS] ?: true }
    suspend fun setAutoTools(value: Boolean) = context.dataStore.edit { it[AUTO_TOOLS] = value }.let { }

    /** النسخةُ التي قيلَ لها «لاحقاً» ومتى. */
    val updateLater: Flow<Pair<String, Long>> = context.dataStore.data.map { (it[LATER] ?: "") to (it[LATER_AT] ?: 0L) }
    suspend fun postponeUpdate(version: String) =
        context.dataStore.edit { it[LATER] = version; it[LATER_AT] = System.currentTimeMillis() }.let { }

    /** آخرُ نسخةٍ أُشعِرَ بها من الخلفيّة، فلا يتكرّرُ الإشعارُ نفسُه كلَّ نصفِ يوم. */
    val notifiedUpdate: Flow<String> = context.dataStore.data.map { it[NOTIFIED] ?: "" }
    suspend fun markUpdateNotified(version: String) = context.dataStore.edit { it[NOTIFIED] = version }.let { }

    suspend fun markToolUpdated() =
        context.dataStore.edit { it[LAST_TOOL] = System.currentTimeMillis() }.let { }

    suspend fun setAutoCheckUpdates(value: Boolean) =
        context.dataStore.edit { it[AUTO_CHECK] = value }.let { }

    suspend fun setAllowPrerelease(value: Boolean) =
        context.dataStore.edit { it[ALLOW_PRE] = value }.let { }

    suspend fun setSquareCards(value: Boolean) =
        context.dataStore.edit { it[SQUARE_CARDS] = value }.let { }

    suspend fun markUpdateChecked() =
        context.dataStore.edit { it[LAST_CHECK] = System.currentTimeMillis() }.let { }

    companion object {
        private val AUTO_CHECK = booleanPreferencesKey("auto_check_updates")
        private val ALLOW_PRE = booleanPreferencesKey("allow_prerelease")
        private val LAST_CHECK = longPreferencesKey("last_update_check")
        private val SQUARE_CARDS = booleanPreferencesKey("square_cards")
        private val LAST_TOOL = longPreferencesKey("last_tool_update")
        private val CONNECTIONS = intPreferencesKey("connections")
        const val DEFAULT_CONNECTIONS = 8
        val CONNECTION_CHOICES = listOf(1, 4, 8, 16)

        private val AUTO_TOOLS = booleanPreferencesKey("auto_tools")
        private val LATER = stringPreferencesKey("update_later")
        private val LATER_AT = longPreferencesKey("update_later_at")
        private val NOTIFIED = stringPreferencesKey("update_notified")

        /** الفحصُ والتطبيقُ مفتوح: كلَّ ستِّ ساعات. */
        const val CHECK_INTERVAL_MS = 6L * 60 * 60 * 1000
        /** وعندَ كلِّ فتح، ولا يُكرَّرُ قبلَ عشرِ دقائقَ حتّى لا يُستنفَدَ حدُّ طلباتِ GitHub. */
        const val OPEN_INTERVAL_MS = 10L * 60 * 1000
        /** سكوتُ رسالةِ التحديثِ بعدَ «لاحقاً». */
        const val LATER_MS = 24L * 60 * 60 * 1000
    }
}

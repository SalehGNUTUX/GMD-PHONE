package com.gnutux.gmd.download

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.coroutines.resume

/**
 * ينقل الملفّ المُنتَج إلى معرض الوسائط.
 *
 * المسارات الحرّة التي تعتمدها نسخة سطح المكتب لم تعد متاحة منذ أندرويد 10:
 * الكتابة خارج مساحة التطبيق تمرّ عبر MediaStore، وهو أيضاً ما يجعل الملفّ يظهر
 * في تطبيق المعرض ومشغّل الصوت بدل أن يبقى حبيس مجلَّد التطبيق.
 *
 * وما قبلَ أندرويد 10 بالعكس: لا `RELATIVE_PATH` هناك أصلاً، فمدخلٌ يُنشَأُ بلا مسارٍ
 * يقعُ في جذرِ الذاكرةِ أو يرفضُه النظام. فيُكتَبُ الملفُّ بمسارِه الحقيقيِّ في
 * `Movies/GMD` أو `Music/GMD` — بإذنِ الكتابةِ الذي تطلبُه الواجهةُ قبلَ البدء — ثمّ
 * يُفهرَسُ ليصيرَ له عنوانُ `content://` كغيرِه.
 */
object MediaStoreSaver {

    data class Saved(
        val uri: Uri, val displayName: String, val relativePath: String, val bytes: Long = 0L,
    )

    /**
     * [subFolder] مجلَّدٌ فرعيٌّ داخلَ GMD لقائمةِ تشغيل، فتُحفَظ كلُّ قائمةٍ في
     * مجلَّدٍ باسمِها بدلَ أن تختلطَ مقاطعُها بغيرِها في مجلَّدٍ واحد.
     */
    suspend fun save(
        context: Context,
        source: File,
        isAudio: Boolean,
        subFolder: String? = null,
    ): Result<Saved> =
        withContext(Dispatchers.IO) {
            runCatching {
                val name = source.name
                val bytes = source.length()
                val mime = mimeOf(name, isAudio)
                val folder = if (isAudio) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES
                val relative = if (subFolder.isNullOrBlank()) "$folder/GMD"
                               else "$folder/GMD/$subFolder"

                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    return@runCatching saveLegacy(context, source, isAudio, mime, folder, relative)
                        .copy(bytes = bytes)
                }

                val collection = if (isAudio) MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                                 else MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relative)
                    // IS_PENDING يخفي الملفّ عن التطبيقات الأخرى حتى يكتمل النسخ،
                    // فلا يظهر في المعرض مقطعاً نصفَ مكتوب
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }

                val resolver = context.contentResolver
                val uri = resolver.insert(collection, values)
                    ?: error("MediaStore refused to create an entry")

                try {
                    resolver.openOutputStream(uri)?.use { out ->
                        source.inputStream().use { it.copyTo(out, DEFAULT_BUFFER_SIZE) }
                    } ?: error("could not open the destination for writing")

                    // رفعُ العلَمِ داخلَ المحاولةِ لا بعدَها: إن رفضَه النظامُ بقيَ
                    // المدخلُ معلَّقاً لا يراه أحدٌ ويشغلُ مساحةً حتّى يمحوَه النظامُ
                    // بعدَ أسبوع — فيُمحى الآنَ كما يُمحى نسخٌ فاشل
                    values.clear()
                    values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                } catch (e: Throwable) {
                    runCatching { resolver.delete(uri, null, null) }   // لا نترك مدخلاً فارغاً في المعرض
                    throw e
                }

                source.delete()
                Saved(uri, name, relative, bytes)
            }
        }

    /**
     * ملفُّ قسمِ الملفّاتِ — مستندٌ أو أرشيفٌ أو حزمة — إلى `Download/GMD`.
     *
     * لا إلى `Movies` ولا `Music`: MediaStore يرفضُ هناك ما ليسَ مرئيّاً أو صوتاً، ثمّ إنّ
     * المستخدمَ يبحثُ عن ملفٍّ نزّلَه في مجلَّدِ التنزيلات. ومجموعةُ `Downloads` تقبلُ أيَّ
     * نوع، ويُري النظامُ التطبيقَ ما أنشأه فيها بلا إذن.
     */
    suspend fun saveDownload(context: Context, source: File, subFolder: String? = null): Result<Saved> =
        withContext(Dispatchers.IO) {
            runCatching {
                val name = source.name
                val bytes = source.length()
                val mime = MimeTypeMap.getSingleton()
                    .getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
                    ?: "application/octet-stream"
                val relative = "${Environment.DIRECTORY_DOWNLOADS}/GMD" + subFolder?.let { "/$it" }.orEmpty()

                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    return@runCatching saveDownloadLegacy(context, source, mime, relative)
                        .copy(bytes = bytes)
                }

                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relative)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(
                    MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values,
                ) ?: error("MediaStore refused to create an entry")
                try {
                    resolver.openOutputStream(uri)?.use { out ->
                        source.inputStream().use { it.copyTo(out, DEFAULT_BUFFER_SIZE) }
                    } ?: error("could not open the destination for writing")
                    values.clear()
                    values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                } catch (e: Throwable) {
                    runCatching { resolver.delete(uri, null, null) }
                    throw e
                }
                // MediaStore يُفرِدُ الاسمَ إن سبقَه ملفٌّ بمثلِه، فيُقرَأُ الاسمُ الذي استقرَّ
                val finalName = runCatching {
                    resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)
                        ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
                }.getOrNull() ?: name
                source.delete()
                Saved(uri, finalName, relative, bytes)
            }
        }

    /** قبلَ أندرويد 10: ملفٌّ حقيقيٌّ في `Download/GMD` بإذنِ الكتابة، ثمّ فهرسة. */
    @Suppress("DEPRECATION")
    private suspend fun saveDownloadLegacy(context: Context, source: File, mime: String, relative: String): Saved {
        val dir = File(Environment.getExternalStorageDirectory(), relative)
        if (!dir.isDirectory && !dir.mkdirs()) error("could not create $relative")
        val dest = uniqueFile(dir, source.name)
        try {
            if (!source.renameTo(dest)) {
                source.inputStream().use { input ->
                    dest.outputStream().use { input.copyTo(it, DEFAULT_BUFFER_SIZE) }
                }
                source.delete()
            }
        } catch (e: Throwable) {
            dest.delete()
            throw e
        }
        // الفهرسةُ تُظهِرُه لتطبيقِ الملفّاتِ وللحاسوبِ عبرَ USB؛ وفشلُها لا يُفشِلُ الحفظ:
        // الملفُّ في مكانِه، وقسمُ الملفّاتِ يقرأُ المجلَّدَ نفسَه في هذه الإصدارات
        val uri = scan(context, dest, mime) ?: Uri.fromFile(dest)
        return Saved(uri, dest.name, relative)
    }

    /**
     * الحفظُ قبلَ أندرويد 10: ملفٌّ حقيقيٌّ في المجلَّدِ العامِّ ثمّ فهرسة.
     *
     * والاسمُ يُفرَدُ إن سبقَه ملفٌّ بمثلِه، فلا يُكتَبُ فوقَ مقطعٍ نزلَ من قبل. والفهرسةُ
     * بالماسحِ أوّلاً لأنّه يملأُ المدّةَ وما إليها، فإن لم يُجِب في مهلتِه أُدرِجَ المدخلُ
     * بمسارِه (`DATA`) يدويّاً — وهو ما يرشّحُ به [com.gnutux.gmd.media.MediaLibrary]
     * في هذه الإصداراتِ فيظهرُ في المعرضِ على الحالَين.
     */
    @Suppress("DEPRECATION")
    private suspend fun saveLegacy(
        context: Context,
        source: File,
        isAudio: Boolean,
        mime: String,
        folder: String,
        relative: String,
    ): Saved {
        val root = Environment.getExternalStoragePublicDirectory(folder)
        val dir = File(root.parentFile ?: root, relative)
        if (!dir.isDirectory && !dir.mkdirs()) error("could not create $relative")

        val dest = uniqueFile(dir, source.name)
        try {
            // المجلَّدُ العامُّ ومجلَّدُ العملِ على قرصٍ واحدٍ غالباً فتكفي إعادةُ
            // التسمية، وإلّا نُسِخَ الملفّ
            if (!source.renameTo(dest)) {
                source.inputStream().use { input ->
                    dest.outputStream().use { input.copyTo(it, DEFAULT_BUFFER_SIZE) }
                }
                source.delete()
            }
        } catch (e: Throwable) {
            dest.delete()
            throw e
        }

        val uri = scan(context, dest, mime) ?: run {
            val collection = if (isAudio) MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                             else MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DATA, dest.absolutePath)
                put(MediaStore.MediaColumns.DISPLAY_NAME, dest.name)
                put(MediaStore.MediaColumns.TITLE, dest.nameWithoutExtension)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.SIZE, dest.length())
                put(MediaStore.MediaColumns.DATE_ADDED, System.currentTimeMillis() / 1000)
            }
            context.contentResolver.insert(collection, values)
        } ?: error("MediaStore refused to index ${dest.name}")

        return Saved(uri, dest.name, relative)
    }

    /** ينتظرُ الماسحَ ليُعيدَ عنوانَ الملفّ، ولا ينتظرُه أكثرَ من مهلتِه. */
    private suspend fun scan(context: Context, file: File, mime: String): Uri? =
        withTimeoutOrNull(SCAN_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                MediaScannerConnection.scanFile(
                    context.applicationContext, arrayOf(file.absolutePath), arrayOf(mime),
                ) { _, uri -> if (cont.isActive) cont.resume(uri) }
            }
        }

    /** `اسم.mp4` ثمّ `اسم (1).mp4` وهكذا، حتّى يخلوَ الاسم. */
    private fun uniqueFile(dir: File, name: String): File {
        var f = File(dir, name)
        if (!f.exists()) return f
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 1
        while (f.exists()) f = File(dir, "$base ($i)$ext").also { i++ }
        return f
    }

    /**
     * يمحو مدخلاتِ GMD المعلَّقةَ من تشغيلٍ سابق — عمليّةٌ قُتِلت في منتصفِ النسخِ
     * فبقيَ مدخلُها مخفيّاً يشغلُ المساحة.
     *
     * ويُستدعى مرّةً عندَ إقلاعِ التطبيق، ولا يمسُّ إلّا ما أُضيفَ قبلَ [before] (بالثواني):
     * تنزيلٌ يبدأُ في اللحظةِ نفسِها ينشئُ مدخلَه معلَّقاً أيضاً، ومحوُه من تحتِه يُفسِدُه.
     */
    fun sweepPending(context: Context, before: Long) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val resolver = context.contentResolver
        listOf(
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to Environment.DIRECTORY_MOVIES,
            MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to Environment.DIRECTORY_MUSIC,
            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to Environment.DIRECTORY_DOWNLOADS,
        ).forEach { (collection, root) ->
            runCatching {
                val where = "${MediaStore.MediaColumns.IS_PENDING} = 1 AND " +
                    "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? AND " +
                    "${MediaStore.MediaColumns.DATE_ADDED} < ?"
                val args = arrayOf("$root/GMD%", before.toString())
                val columns = arrayOf(MediaStore.MediaColumns._ID)
                // المعلَّقُ لا يظهرُ في الاستعلامِ إلّا إن طُلِبَ صراحةً، والنظامُ لا
                // يُري تطبيقاً معلَّقاتِ غيرِه — فما يعودُ هنا ملكُ GMD وحدَه
                val cursor = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    resolver.query(collection, columns, Bundle().apply {
                        putString(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION, where)
                        putStringArray(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args)
                        putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
                    }, null)
                } else {
                    @Suppress("DEPRECATION")
                    resolver.query(MediaStore.setIncludePending(collection), columns, where, args, null)
                }
                val ids = cursor?.use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }.orEmpty()
                ids.forEach { id ->
                    val item = ContentUris.withAppendedId(collection, id)
                    runCatching {
                        @Suppress("DEPRECATION")
                        resolver.delete(
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) item
                            else MediaStore.setIncludePending(item),
                            null, null,
                        )
                    }
                }
            }
        }
    }

    private const val SCAN_TIMEOUT_MS = 15_000L

    private fun mimeOf(name: String, isAudio: Boolean): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
        return if (isAudio) "audio/*" else "video/*"
    }
}

package com.gnutux.gmd.files

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/** ملفٌّ في `Download/GMD` كما يعرضُه قسمُ الملفّات. */
data class FileEntry(
    /** عنوانٌ يُفتَحُ به ويُشارَك: ‏`content://` دائماً. */
    val uri: Uri,
    val name: String,
    val sizeBytes: Long,
    /** وقتُ الإضافةِ بالملّي ثانية. */
    val addedMs: Long,
    val mime: String,
    /** المسارُ الحقيقيُّ قبلَ أندرويد 10 وحدَه، للحذف. */
    val legacyFile: File? = null,
) {
    val ext: String get() = FileKinds.extOf(name)
    val category: FileCategory get() = FileKinds.categoryOf(ext)
}

/**
 * ما نزلَ برابطٍ مباشرٍ: يُقرَأُ من مجلَّدِ `Download/GMD` نفسِه لا من سجلٍّ منفصل،
 * كما يُقرَأُ المعرضُ من `Movies/GMD` — فما حذفَه المستخدمُ بتطبيقِ الملفّاتِ لا يبقى
 * هنا سطراً وهميّاً.
 *
 * ومنذ أندرويد 10 يُري النظامُ التطبيقَ ما أنشأه هو في التنزيلاتِ بلا إذن، ولا إذنَ
 * يُريه ما أنشأه غيرُه هناك — فإعادةُ تثبيتِ GMD تُخفي ملفّاتِه القديمةَ عن هذا القسم
 * وتبقى في مكانِها يراها تطبيقُ الملفّات.
 */
object FileLibrary {

    private val RELATIVE = "${Environment.DIRECTORY_DOWNLOADS}/GMD/"

    suspend fun list(context: Context): List<FileEntry> = withContext(Dispatchers.IO) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) queryStore(context) else listLegacy(context)
        }.getOrDefault(emptyList())
    }

    private fun queryStore(context: Context): List<FileEntry> {
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val columns = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.MIME_TYPE,
        )
        // المجلَّدُ وما تحتَه، ولا يُلتقَطُ مجلَّدٌ آخرُ اسمُه GMD في موضعٍ غيرِه
        val where = "${MediaStore.MediaColumns.RELATIVE_PATH} = ? OR ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
        val args = arrayOf(RELATIVE, "$RELATIVE%")
        return context.contentResolver.query(collection, columns, where, args, null)?.use { c ->
            buildList {
                while (c.moveToNext()) {
                    val name = c.getString(1) ?: continue
                    add(FileEntry(
                        uri = ContentUris.withAppendedId(collection, c.getLong(0)),
                        name = name,
                        sizeBytes = c.getLong(2),
                        addedMs = c.getLong(3) * 1000,
                        mime = c.getString(4) ?: mimeOf(name),
                    ))
                }
            }
        }.orEmpty()
    }

    @Suppress("DEPRECATION")
    private fun listLegacy(context: Context): List<FileEntry> {
        val dir = File(Environment.getExternalStorageDirectory(), RELATIVE)
        return dir.walkTopDown().maxDepth(2).filter { it.isFile && !it.name.endsWith(".part") }.map { f ->
            FileEntry(
                uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f),
                name = f.name,
                sizeBytes = f.length(),
                addedMs = f.lastModified(),
                mime = mimeOf(f.name),
                legacyFile = f,
            )
        }.toList()
    }

    /**
     * يحذفُ ملفّاً من القسم ومن الجهاز. يُعيدُ `false` إن رفضَ النظام — ملفٌّ من تثبيتٍ
     * سابقٍ لم يعد للتطبيقِ ملكَه.
     */
    suspend fun delete(context: Context, entry: FileEntry): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val legacy = entry.legacyFile
            if (legacy != null) {
                val ok = legacy.delete() || !legacy.exists()
                // ويُمحى مدخلُ الفهرسِ إن كانَ له مدخل، فلا يبقى في تطبيقاتِ الوسائطِ اسمٌ بلا ملفّ
                @Suppress("DEPRECATION")
                runCatching {
                    context.contentResolver.delete(
                        MediaStore.Files.getContentUri("external"),
                        "${MediaStore.MediaColumns.DATA} = ?", arrayOf(legacy.absolutePath),
                    )
                }
                ok
            } else {
                context.contentResolver.delete(entry.uri, null, null) > 0
            }
        }.getOrDefault(false)
    }

    fun mimeOf(name: String): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(
            name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        ) ?: "application/octet-stream"
}

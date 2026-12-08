package com.gnutux.gmd.files

import java.text.Collator
import java.util.Locale

/**
 * تصنيفُ الملفّاتِ بامتدادِها لقسمِ الملفّات.
 *
 * الفئةُ للتجميعِ والامتدادُ للتبويب: من نزّلَ عشرينَ ملفّاً يريدُ أن يرى «الأرشيفاتِ»
 * معاً أوّلاً، ثمّ يضيّقَ إلى `zip` وحدَه. والجدولُ نفسُه في نسخةِ الحاسوب
 * (`src/fileKinds.js`) فلا يختلفُ تصنيفُ ملفٍّ بينَ النسختَين — وكلُّ تعديلٍ هنا يُنقَلُ
 * إلى هناك.
 */
enum class FileCategory { DOCUMENTS, ARCHIVES, IMAGES, PACKAGES, MEDIA, OTHER }

enum class FileSort { DATE, SIZE, NAME }

object FileKinds {

    private val TABLE: Map<FileCategory, List<String>> = mapOf(
        FileCategory.DOCUMENTS to listOf("pdf", "doc", "docx", "odt", "rtf", "txt", "md", "epub", "mobi",
            "azw3", "djvu", "xls", "xlsx", "ods", "csv", "ppt", "pptx", "odp", "json", "xml", "html", "htm"),
        FileCategory.ARCHIVES to listOf("zip", "rar", "7z", "tar", "gz", "tgz", "bz2", "tbz2", "xz", "txz",
            "zst", "lz", "lzma", "cab", "tar.gz", "tar.xz", "tar.bz2", "tar.zst"),
        FileCategory.IMAGES to listOf("jpg", "jpeg", "png", "gif", "webp", "svg", "bmp", "tif", "tiff",
            "heic", "avif", "ico"),
        FileCategory.PACKAGES to listOf("apk", "xapk", "apks", "deb", "rpm", "appimage", "flatpak",
            "flatpakref", "snap", "exe", "msi", "dmg", "iso", "img", "run", "sh", "bin", "jar"),
        FileCategory.MEDIA to listOf("mp4", "mkv", "webm", "avi", "mov", "m4v", "ts", "flv", "mp3", "m4a",
            "opus", "flac", "wav", "ogg", "oga", "aac"),
    )

    private val BY_EXT: Map<String, FileCategory> =
        TABLE.flatMap { (cat, exts) -> exts.map { it to cat } }.toMap()

    private val COMPOUND = Regex("""\.(tar\.(?:gz|xz|bz2|zst))$""")
    private val SPACE = Regex("""\s""")

    /** امتدادُ الاسمِ بحروفٍ صغيرة، والمركَّبُ منه (`tar.gz`) امتدادٌ واحد. وبلا امتدادٍ: "". */
    fun extOf(name: String): String {
        val lower = name.lowercase(Locale.ROOT)
        COMPOUND.find(lower)?.let { return it.groupValues[1] }
        val dot = lower.lastIndexOf('.')
        // نقطةٌ في أوّلِ الاسمِ ملفٌّ مخفيٌّ لا امتداد
        if (dot <= 0 || dot == lower.length - 1) return ""
        val ext = lower.substring(dot + 1)
        // ما طالَ أو حوى فراغاً جزءٌ من الاسمِ لا امتداد: «تقرير v2.final version»
        return if (ext.length > 10 || SPACE.containsMatchIn(ext)) "" else ext
    }

    fun categoryOf(ext: String): FileCategory = BY_EXT[ext] ?: FileCategory.OTHER

    /**
     * ترتيبُ القائمة. والأسماءُ بمقارِنِ اللغةِ لا بالحروفِ الخام: «ملف 10» بعدَ «ملف 9»
     * عندَ المستخدم، وحروفُ العربيّةِ والحالةُ اللاتينيّةُ تُرتَّبانِ كما يُتوقَّع.
     */
    fun <T> sort(list: List<T>, key: FileSort, asc: Boolean,
                 name: (T) -> String, size: (T) -> Long, date: (T) -> Long): List<T> {
        val collator = Collator.getInstance().apply { strength = Collator.SECONDARY }
        val cmp: Comparator<T> = when (key) {
            FileSort.DATE -> compareBy(date)
            FileSort.SIZE -> compareBy(size)
            FileSort.NAME -> Comparator { a, b -> naturalCompare(name(a), name(b), collator) }
        }
        return list.sortedWith(if (asc) cmp else cmp.reversed())
    }

    /** مقارنةٌ تقرأُ الأرقامَ أعداداً: `2` قبلَ `10`. */
    private fun naturalCompare(a: String, b: String, collator: Collator): Int {
        val ra = CHUNK.findAll(a).map { it.value }.toList()
        val rb = CHUNK.findAll(b).map { it.value }.toList()
        for (i in 0 until minOf(ra.size, rb.size)) {
            val x = ra[i]; val y = rb[i]
            val nx = x.toBigIntegerOrNull(); val ny = y.toBigIntegerOrNull()
            val c = if (nx != null && ny != null) nx.compareTo(ny) else collator.compare(x, y)
            if (c != 0) return c
        }
        return ra.size - rb.size
    }

    private val CHUNK = Regex("""\d+|\D+""")
}

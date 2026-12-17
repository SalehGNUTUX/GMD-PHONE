package com.gnutux.gmd.files

import java.text.Collator
import java.util.Locale

/**
 * تصنيفُ الملفّاتِ بامتدادِها لقسمِ الملفّات.
 *
 * الفئةُ للتجميعِ والامتدادُ للتبويب: من نزّلَ عشرينَ ملفّاً يريدُ أن يرى «الأرشيفاتِ»
 * معاً أوّلاً، ثمّ يضيّقَ إلى `zip` وحدَه. والجدولُ نفسُه في نسخةِ الحاسوب
 * (`electron/fileKinds.json`) فلا يختلفُ تصنيفُ ملفٍّ بينَ النسختَين — وكلُّ تعديلٍ هنا يُنقَلُ
 * إلى هناك.
 */
enum class FileCategory { VIDEO, AUDIO, DOCUMENTS, ARCHIVES, IMAGES, PACKAGES, OTHER }

enum class FileSort { DATE, SIZE, NAME }

object FileKinds {

    private val TABLE: Map<FileCategory, List<String>> = mapOf(
        FileCategory.VIDEO to listOf(
            "mp4", "mkv", "webm", "avi", "mov", "m4v", "ts", "m2ts", "mts", "flv", "wmv", "mpg",
            "mpeg", "vob", "ogv", "3gp", "3g2", "rm", "rmvb", "asf", "f4v", "divx", "m3u8", "mpd",
        ),
        FileCategory.AUDIO to listOf(
            "mp3", "m4a", "opus", "flac", "wav", "ogg", "oga", "aac", "wma", "aiff", "aif", "ape",
            "alac", "amr", "mka", "m4b", "ac3", "dts", "mid", "midi", "weba", "wv",
        ),
        FileCategory.DOCUMENTS to listOf(
            "pdf", "doc", "docx", "docm", "dot", "dotx", "odt", "ott", "rtf", "txt", "md", "epub",
            "mobi", "azw", "azw3", "fb2", "djvu", "djv", "cbz", "cbr", "xls", "xlsx", "xlsm", "ods",
            "csv", "tsv", "ppt", "pptx", "pps", "ppsx", "odp", "odg", "json", "xml", "yaml", "yml",
            "html", "htm", "mhtml", "tex", "ps", "log", "ics", "vcf", "srt", "vtt", "ass", "pages",
            "numbers", "key", "xps",
        ),
        FileCategory.ARCHIVES to listOf(
            "zip", "zipx", "rar", "7z", "tar", "gz", "tgz", "bz2", "tbz", "tbz2", "xz", "txz", "zst",
            "tzst", "lz", "lz4", "lzma", "cab", "arj", "lzh", "ace", "cpio", "wim", "tar.gz", "tar.xz",
            "tar.bz2", "tar.zst", "tar.lz", "tar.lz4",
        ),
        FileCategory.IMAGES to listOf(
            "jpg", "jpeg", "jfif", "png", "apng", "gif", "webp", "svg", "svgz", "bmp", "tif", "tiff",
            "heic", "heif", "avif", "jxl", "ico", "psd", "xcf", "kra", "ai", "eps", "raw", "cr2",
            "nef", "arw", "dng",
        ),
        FileCategory.PACKAGES to listOf(
            "apk", "xapk", "apks", "apkm", "aab", "deb", "rpm", "appimage", "flatpak", "flatpakref",
            "flatpakrepo", "snap", "exe", "msi", "msix", "appx", "dmg", "pkg", "iso", "img", "run",
            "sh", "bin", "jar", "ipa", "xpi", "crx", "whl", "gem", "vsix", "vdi", "vmdk", "ova",
            "qcow2",
        ),
    )

    private val BY_EXT: Map<String, FileCategory> =
        TABLE.flatMap { (cat, exts) -> exts.map { it to cat } }.toMap()

    private val COMPOUND = Regex("""\.(tar\.(?:gz|xz|bz2|zst|lz4|lz))$""")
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
        return if (ext.length > 11 || SPACE.containsMatchIn(ext)) "" else ext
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

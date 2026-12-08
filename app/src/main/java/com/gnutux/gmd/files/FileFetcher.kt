package com.gnutux.gmd.files

import android.webkit.MimeTypeMap
import com.gnutux.gmd.download.Downloader
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * تنزيلُ رابطٍ مباشرٍ — ملفٌّ بعينِه لا صفحةُ موقعٍ يُستخرَجُ منها مقطع.
 *
 * بعميلِ HTTP الذي في أندرويد نفسِه لا بأداةٍ خارجيّة: لا عمليّةَ تُطلَقُ ولا صدفةَ
 * ولا خرجَ يُقرَأُ ويُفسَّر، فالتقدُّمُ عدُّ بايتاتٍ لا تخمينٌ من سطرِ نصّ، والإلغاءُ
 * قطعُ اتّصالٍ لا قتلُ عمليّةٍ قد تُخلِّفُ أبناءً. ونسخةُ الحاسوبِ تستعملُ wget أو
 * aria2c لأنّهما في النظامِ هناك؛ وهنا لا يُحتاجُ إليهما لملفٍّ واحد.
 *
 * والإعادةُ توجيهاً تُتبَعُ يدويّاً: `HttpURLConnection` لا يتبعُ من http إلى https
 * ولا العكس، وأكثرُ روابطِ التنزيلِ تمرُّ بمحطّةٍ أو اثنتَين — ويُرفَضُ ما خرجَ منها
 * عن http(s).
 */
object FileFetcher {

    private class Live(val cancelled: AtomicBoolean = AtomicBoolean(false)) {
        @Volatile var connection: HttpURLConnection? = null
    }

    private val live = ConcurrentHashMap<String, Live>()

    /** يُلغي تنزيلاً جارياً بمعرِّفِه. لا أثرَ له إن لم يكن. */
    fun cancel(processId: String) {
        live[processId]?.let { l ->
            l.cancelled.set(true)
            // قطعُ الاتّصالِ يُوقِظُ القراءةَ المعلَّقةَ فوراً بدلَ انتظارِ مهلتِها
            runCatching { l.connection?.disconnect() }
        }
    }

    class Cancelled : IOException("cancelled")

    /**
     * يُنزِّلُ [url] إلى [dir] ويُعيدُ الملفَّ الكامل.
     *
     * يُكتَبُ أوّلاً إلى `.part` ثمّ يُعادُ تسميتُه، فلا يُعامَلُ نصفُ ملفٍّ كاملاً إن
     * انقطعَ العمل. و[onProgress] يُستدعى مرّةً كلَّ ربعِ ثانيةٍ على الأكثر: النسبةُ
     * (أو -1 حينَ لا يُعلِنُ الخادمُ الحجم)، والمتبقّي بالثواني، والمنزَّلُ بالبايت.
     */
    fun fetch(
        url: String,
        dir: File,
        processId: String,
        onProgress: (percent: Float, etaSeconds: Long, done: Long, total: Long) -> Unit,
    ): Result<File> {
        val state = Live()
        live[processId] = state
        var part: File? = null
        return try {
            if (!Downloader.isSupportedUrl(url)) throw IOException("unsupported link")
            var target = URL(url.trim())
            var conn: HttpURLConnection
            var hops = 0
            while (true) {
                if (state.cancelled.get()) throw Cancelled()
                conn = (target.openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    // اسمٌ عامٌّ لا يكشفُ شيئاً عن الجهازِ أو صاحبِه؛ وبعضُ الخوادمِ
                    // يرفضُ طلباً بلا عميلٍ مُسمّى
                    setRequestProperty("User-Agent", "GMD-PHONE")
                    setRequestProperty("Accept-Encoding", "identity")
                }
                state.connection = conn
                val code = conn.responseCode
                if (code in 300..399 && code != 304) {
                    val location = conn.getHeaderField("Location")
                        ?: throw IOException("HTTP $code without a location")
                    conn.disconnect()
                    val next = URI(target.toString()).resolve(location.trim()).toURL()
                    if (next.protocol !in setOf("http", "https")) {
                        throw IOException("redirect to an unsupported scheme: ${next.protocol}")
                    }
                    if (++hops > MAX_REDIRECTS) throw IOException("too many redirects")
                    target = next
                    continue
                }
                if (code != HttpURLConnection.HTTP_OK) {
                    conn.disconnect()
                    throw IOException("HTTP $code")
                }
                break
            }

            val total = conn.contentLengthLong
            // ‏`usableSpace` صفرٌ حينَ يتعذّرُ على النظامِ قياسُه، فلا يُرفَضُ التنزيلُ لأجلِه
            val free = dir.usableSpace
            if (total > 0 && free > 0 && free < total + SPACE_MARGIN) {
                conn.disconnect()
                throw IOException("not enough free space")
            }

            val name = nameFor(
                disposition = conn.getHeaderField("Content-Disposition"),
                finalUrl = target,
                contentType = conn.contentType,
            )
            dir.mkdirs()
            val out = File(dir, "$name.part").also { part = it }
            var done = 0L
            var lastTick = 0L
            val started = System.currentTimeMillis()
            conn.inputStream.use { input ->
                out.outputStream().use { output ->
                    val buf = ByteArray(BUFFER)
                    while (true) {
                        if (state.cancelled.get()) throw Cancelled()
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        done += n
                        val now = System.currentTimeMillis()
                        if (now - lastTick >= TICK_MS) {
                            lastTick = now
                            val elapsed = (now - started).coerceAtLeast(1) / 1000.0
                            val rate = done / elapsed
                            val percent = if (total > 0) (done * 100f / total) else -1f
                            val eta = if (total > 0 && rate > 0) ((total - done) / rate).toLong() else -1
                            onProgress(percent, eta, done, total)
                        }
                    }
                }
            }
            // خادمٌ أعلنَ حجماً ثمّ قطعَ قبلَه: ملفٌّ ناقصٌ لا يُسلَّمُ على أنّه كامل
            if (total > 0 && done != total) throw IOException("connection closed early ($done of $total bytes)")
            if (done == 0L) throw IOException("the server sent an empty file")
            onProgress(100f, 0, done, total)

            val final = uniqueIn(dir, name)
            if (!out.renameTo(final)) throw IOException("could not finish ${final.name}")
            part = null
            Result.success(final)
        } catch (e: Throwable) {
            // الإلغاءُ يقطعُ الاتّصالَ فيرمي القارئُ خطأَ شبكةٍ لا [Cancelled]، فيُردُّ
            // إليه هنا كي لا يُسجَّلَ إلغاءٌ مقصودٌ فشلاً
            Result.failure(if (state.cancelled.get()) Cancelled() else e)
        } finally {
            part?.delete()
            runCatching { state.connection?.disconnect() }
            live.remove(processId)
        }
    }

    /**
     * اسمُ الملفّ: من `Content-Disposition` أوّلاً — `filename*` بترميزِه ثمّ `filename`
     * — وإلّا فآخرُ مقطعٍ من الرابطِ النهائيِّ بعدَ الإعادات. ثمّ يُنقّى ممّا لا يصلحُ
     * في اسمِ ملفّ، ويُضافُ امتدادٌ من نوعِ المحتوى إن خلا منه.
     */
    internal fun nameFor(disposition: String?, finalUrl: URL, contentType: String?): String {
        val fromHeader = disposition?.let { d ->
            Regex("""filename\*\s*=\s*([^']*)'[^']*'([^;]+)""", RegexOption.IGNORE_CASE).find(d)?.let {
                val charset = it.groupValues[1].ifBlank { "UTF-8" }
                runCatching { URLDecoder.decode(it.groupValues[2].trim().trim('"'), charset) }.getOrNull()
            } ?: Regex("""filename\s*=\s*"([^"]*)"""", RegexOption.IGNORE_CASE).find(d)?.groupValues?.get(1)
              ?: Regex("""filename\s*=\s*([^;]+)""", RegexOption.IGNORE_CASE).find(d)?.groupValues?.get(1)?.trim()
        }
        val fromUrl = finalUrl.path.substringAfterLast('/').let {
            runCatching { URLDecoder.decode(it.replace("+", "%2B"), "UTF-8") }.getOrDefault(it)
        }
        var name = sanitize(fromHeader?.substringAfterLast('/')?.substringAfterLast('\\') ?: "")
            .ifBlank { sanitize(fromUrl) }
            .ifBlank { "download" }
        if (FileKinds.extOf(name).isEmpty()) {
            val mime = contentType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
            MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)?.let { name = "$name.$it" }
        }
        return name
    }

    /** يُزيلُ ما يرفضُه نظامُ الملفّاتِ أو MediaStore، ويحدُّ الطول. */
    internal fun sanitize(raw: String): String {
        val cleaned = raw.replace(Regex("""[\u0000-\u001f\u007f/\\:*?"<>|]"""), "_")
            .trim().trim('.', ' ')
        if (cleaned == "." || cleaned == "..") return ""
        if (cleaned.length <= MAX_NAME) return cleaned
        // يُقصُّ من الاسمِ لا من الامتداد
        val ext = FileKinds.extOf(cleaned)
        val keep = MAX_NAME - (if (ext.isEmpty()) 0 else ext.length + 1)
        return cleaned.substring(0, keep).trimEnd('.', ' ') + (if (ext.isEmpty()) "" else ".$ext")
    }

    private fun uniqueIn(dir: File, name: String): File {
        var f = File(dir, name)
        if (!f.exists()) return f
        val ext = FileKinds.extOf(name)
        val base = if (ext.isEmpty()) name else name.dropLast(ext.length + 1)
        var i = 1
        while (f.exists()) f = File(dir, if (ext.isEmpty()) "$base ($i)" else "$base ($i).$ext").also { i++ }
        return f
    }

    private const val CONNECT_TIMEOUT_MS = 20_000
    private const val READ_TIMEOUT_MS = 60_000
    private const val MAX_REDIRECTS = 10
    private const val BUFFER = 64 * 1024
    private const val TICK_MS = 250L
    private const val MAX_NAME = 180
    /** يُبقى هذا القدرُ حرّاً بعدَ الملفّ: النسخُ إلى مجلَّدِ التنزيلاتِ يحتاجُ مثلَه. */
    private const val SPACE_MARGIN = 16L * 1024 * 1024
}

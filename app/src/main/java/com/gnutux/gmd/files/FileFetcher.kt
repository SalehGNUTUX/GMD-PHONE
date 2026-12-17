package com.gnutux.gmd.files

import android.webkit.MimeTypeMap
import com.gnutux.gmd.download.Downloader
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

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
        /** اتّصالاتُ الأجزاءِ المتوازية، لتُقطَعَ كلُّها عندَ الإلغاء. */
        val parts: MutableSet<HttpURLConnection> = ConcurrentHashMap.newKeySet()
    }

    private val live = ConcurrentHashMap<String, Live>()

    /** يُلغي تنزيلاً جارياً بمعرِّفِه. لا أثرَ له إن لم يكن. */
    fun cancel(processId: String) {
        live[processId]?.let { l ->
            l.cancelled.set(true)
            // قطعُ الاتّصالِ يُوقِظُ القراءةَ المعلَّقةَ فوراً بدلَ انتظارِ مهلتِها
            runCatching { l.connection?.disconnect() }
            l.parts.forEach { c -> runCatching { c.disconnect() } }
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
        connections: Int = 1,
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
                conn = open(target)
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
            if (connections > 1 && total >= MIN_SPLIT &&
                conn.getHeaderField("Accept-Ranges")?.contains("bytes", true) == true
            ) {
                val validator = conn.getHeaderField("ETag")?.takeIf { !it.startsWith("W/") }
                    ?: conn.getHeaderField("Last-Modified")
                conn.disconnect()
                if (fetchSplit(target, out, total, validator, connections, state, onProgress)) {
                    val final = uniqueIn(dir, name)
                    if (!out.renameTo(final)) throw IOException("could not finish ${final.name}")
                    part = null
                    return Result.success(final)
                }
                // خادمٌ أعلنَ القبولَ ولم يلتزم: يُنزَّلُ الملفُّ دفعةً واحدة
                if (state.cancelled.get()) throw Cancelled()
                conn = open(target)
                state.connection = conn
                if (conn.responseCode != HttpURLConnection.HTTP_OK) throw IOException("HTTP ${conn.responseCode}")
            }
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

    private fun open(url: URL): HttpURLConnection =
        (url.openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            // اسمٌ عامٌّ لا يكشفُ شيئاً عن الجهازِ أو صاحبِه؛ وبعضُ الخوادمِ
            // يرفضُ طلباً بلا عميلٍ مُسمّى
            setRequestProperty("User-Agent", "GMD-PHONE")
            setRequestProperty("Accept-Encoding", "identity")
        }

    /** الخادمُ ردَّ بغيرِ الجزءِ المطلوب، أو تبدّلَ الملفُّ تحتَنا. */
    private class NotRanged : IOException("the server does not serve ranges")

    private class Chunk(var pos: Long, val end: Long, var failures: Int = 0)

    /**
     * تنزيلٌ بعدّةِ اتّصالاتٍ معاً، كلٌّ منها يأخذُ قطعةً من الملفِّ ثمّ التي تليها.
     *
     * والقطعُ أكثرُ من الاتّصالات: اتّصالٌ بطيءٌ لا يحبسُ ثُمنَ الملفّ، ومن فرغَ أخذَ غيرَها.
     * وقطعةٌ انقطعت تُكمَلُ من موضعِها، فانقطاعُ الشبكةِ لحظةً لا يُسقِطُ التنزيل.
     * يُعيدُ `false` إن لم يلتزم الخادمُ بالأجزاء، فيُعادُ الطلبُ كاملاً.
     */
    private fun fetchSplit(
        url: URL, out: File, total: Long, validator: String?, connections: Int, state: Live,
        onProgress: (Float, Long, Long, Long) -> Unit,
    ): Boolean {
        RandomAccessFile(out, "rw").use { it.setLength(total) }
        val size = (total / (connections * 4L)).coerceIn(1L shl 20, 32L shl 20)
        val queue = ConcurrentLinkedDeque<Chunk>()
        var at = 0L
        while (at < total) { queue.add(Chunk(at, minOf(at + size, total) - 1)); at += size }
        val done = AtomicLong(0)
        val failure = AtomicReference<IOException?>(null)
        val unfinished = AtomicInteger(queue.size)

        fun worker() {
            while (!state.cancelled.get() && failure.get() == null && unfinished.get() > 0) {
                val chunk = queue.pollFirst() ?: run { Thread.sleep(100); null } ?: continue
                val before = chunk.pos
                try {
                    fetchChunk(url, out, chunk, total, validator, state, done)
                    unfinished.decrementAndGet()
                } catch (e: NotRanged) {
                    failure.compareAndSet(null, e)
                } catch (e: IOException) {
                    chunk.failures = if (chunk.pos > before) 1 else chunk.failures + 1
                    if (chunk.failures > MAX_CHUNK_FAILURES) failure.compareAndSet(null, e)
                    queue.addFirst(chunk)
                    if (!state.cancelled.get()) Thread.sleep(500L * chunk.failures)
                }
            }
        }

        val threads = List(connections) { Thread { runCatching { worker() }.onFailure {
            failure.compareAndSet(null, IOException(it.message ?: it::class.java.simpleName))
        } }.apply { start() } }
        val started = System.currentTimeMillis()
        while (threads.any { it.isAlive }) {
            Thread.sleep(TICK_MS)
            val got = done.get()
            val rate = got / ((System.currentTimeMillis() - started).coerceAtLeast(1) / 1000.0)
            onProgress(got * 100f / total, if (rate > 0) ((total - got) / rate).toLong() else -1, got, total)
        }
        if (state.cancelled.get()) throw Cancelled()
        failure.get()?.let { if (it is NotRanged) return false else throw it }
        if (done.get() != total) throw IOException("connection closed early (${done.get()} of $total bytes)")
        return true
    }

    private fun fetchChunk(
        url: URL, out: File, chunk: Chunk, total: Long, validator: String?, state: Live, done: AtomicLong,
    ) {
        val conn = open(url)
        state.parts.add(conn)
        try {
            conn.setRequestProperty("Range", "bytes=${chunk.pos}-${chunk.end}")
            validator?.let { conn.setRequestProperty("If-Range", it) }
            when (val code = conn.responseCode) {
                HttpURLConnection.HTTP_PARTIAL -> Unit
                HttpURLConnection.HTTP_OK, 416 -> throw NotRanged()
                else -> throw IOException("HTTP $code")
            }
            val range = conn.getHeaderField("Content-Range").orEmpty().replace(" ", "").lowercase(Locale.ROOT)
            if (!range.startsWith("bytes${chunk.pos}-") || !range.endsWith("/$total")) throw NotRanged()
            RandomAccessFile(out, "rw").use { file ->
                file.seek(chunk.pos)
                conn.inputStream.use { input ->
                    val buf = ByteArray(BUFFER)
                    while (chunk.pos <= chunk.end) {
                        if (state.cancelled.get()) throw Cancelled()
                        val n = input.read(buf, 0, minOf(buf.size.toLong(), chunk.end - chunk.pos + 1).toInt())
                        if (n < 0) throw IOException("connection closed early")
                        file.write(buf, 0, n)
                        chunk.pos += n
                        done.addAndGet(n.toLong())
                    }
                }
            }
        } finally {
            state.parts.remove(conn)
            runCatching { conn.disconnect() }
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
    /** ما دونَه ينزلُ في لحظةٍ باتّصالٍ واحد. */
    private const val MIN_SPLIT = 4L * 1024 * 1024
    private const val MAX_CHUNK_FAILURES = 5
    private const val TICK_MS = 250L
    private const val MAX_NAME = 180
    /** يُبقى هذا القدرُ حرّاً بعدَ الملفّ: النسخُ إلى مجلَّدِ التنزيلاتِ يحتاجُ مثلَه. */
    private const val SPACE_MARGIN = 16L * 1024 * 1024
}

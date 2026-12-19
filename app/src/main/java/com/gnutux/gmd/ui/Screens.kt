package com.gnutux.gmd.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.gnutux.gmd.R
import com.gnutux.gmd.download.AudioFormat
import com.gnutux.gmd.download.DownloadService
import com.gnutux.gmd.data.LocalePrefs
import com.gnutux.gmd.data.ThemeMode
import com.gnutux.gmd.data.ThemePrefs
import com.gnutux.gmd.data.Share
import com.gnutux.gmd.download.Downloader
import com.gnutux.gmd.download.Downloader.Kind
import com.gnutux.gmd.download.Downloader.Phase
import com.gnutux.gmd.download.Progress
import com.gnutux.gmd.download.Quality
import com.gnutux.gmd.download.VideoFormat
import com.gnutux.gmd.player.PlayerService
import com.gnutux.gmd.update.Updater
import kotlinx.coroutines.launch
import java.util.Locale

/** حقل الرابط مع زرّ لصقٍ — على الهاتف اللصق أكثر من الكتابة بكثير. */
@Composable
private fun UrlField(st: SectionState, enabled: Boolean = true) {
    val context = LocalContext.current
    val url by st.url.collectAsStateWithLifecycle()
    OutlinedTextField(
        value = url,
        onValueChange = st::setUrl,
        label = { Text(stringResource(R.string.enter_url)) },
        singleLine = true,
        textStyle = centeredFieldStyle,
        // القسمُ يعملُ: الحقلُ مقفولٌ فلا يُكتَبُ فوقَ رابطٍ يُنزَّلُ الآنَ فيغيبَ
        // تقدُّمُه وما تمَّ من قائمتِه — والتنزيلُ يُكمِلُ في الخلفيّةِ لا يدري به
        enabled = enabled,
        modifier = Modifier.fillMaxWidth(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        trailingIcon = {
            IconButton(enabled = enabled, onClick = {
                val clip = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                // يُلتقَطُ الرابطُ من النصِّ المنسوخ، ولا يُلصَقُ النصُّ خاماً إن خلا من
                // رابطِ ويب: ما ليسَ رابطاً لا يُعطى لـyt-dlp
                val text = clip.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
                val link = text?.let { Regex("""https?://\S+""", RegexOption.IGNORE_CASE).find(it)?.value }
                when {
                    link != null -> st.setUrl(link)
                    !text.isNullOrBlank() -> Toast.makeText(context,
                        context.getString(R.string.err_bad_url), Toast.LENGTH_SHORT).show()
                }
            }) {
                Icon(Icons.Filled.ContentPaste, stringResource(R.string.paste_from_clip))
            }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun DownloadScreen(
    vm: GmdViewModel,
    progress: Progress,
    isAudio: Boolean,
    enabled: Boolean,
    onOpenGallery: () -> Unit,
) {
    val context = LocalContext.current
    // لكلِّ قسمٍ حالتُه: رابطُ الصوتِ لا يظهرُ في الفيديو، وتنزيلٌ هنا لا يمنعُ
    // تنزيلاً هناك
    val st = vm.section(isAudio)
    val url by st.url.collectAsStateWithLifecycle()
    val quality by st.quality.collectAsStateWithLifecycle()
    val container by st.videoFormat.collectAsStateWithLifecycle()
    val format by st.audioFormat.collectAsStateWithLifecycle()
    val info by st.info.collectAsStateWithLifecycle()
    val clipOn by st.clipEnabled.collectAsStateWithLifecycle()
    val playlist by st.playlist.collectAsStateWithLifecycle()
    val plSelection by st.playlistSelection.collectAsStateWithLifecycle()
    val running = progress is Progress.Running
    val jobs by DownloadService.jobs.collectAsStateWithLifecycle()
    val runningJob = jobs[if (isAudio) Kind.AUDIO else Kind.VIDEO]
    /** أما زالَ في الحقلِ ما يُنزَّلُ الآن؟ */
    val onRunning = running && url.trim() == runningJob?.url
    val scope = rememberCoroutineScope()
    /** محاولةٌ ناجحةٌ سابقةٌ لهذا الرابط، تُعرَضُ قبلَ أن يُعادَ تنزيلُه. */
    var already by remember { mutableStateOf<com.gnutux.gmd.history.HistoryEntry?>(null) }

    val storageGate = rememberStorageGate()

    fun begin() {
        if (!running) DownloadService.reset(if (isAudio) Kind.AUDIO else Kind.VIDEO)
        val i = st.info.value
        val sec = st.section()
        val pl = st.playlist.value
        DownloadService.start(
            context, st.url.value.trim(), isAudio,
            if (isAudio) st.audioFormat.value.name else st.quality.value.name,
            container = if (isAudio) null else st.videoFormat.value.name,
            title = i?.title, uploader = i?.uploader,
            duration = i?.duration, thumbnail = i?.thumbnail,
            sectionStart = sec?.startSec ?: -1,
            sectionEnd = sec?.endSec ?: -1,
            playlistFolder = pl?.folderName(),
            playlistItems = if (pl != null) st.playlistSelection.value.sorted().toIntArray() else null,
            playlistTitle = pl?.title,
        )
        // والطلبُ مصفوفٌ وراءَ الجاري، فيفرغُ الحقلُ لرابطٍ آخر
        if (running) {
            Toast.makeText(context, context.getString(R.string.queue_added), Toast.LENGTH_SHORT).show()
            st.setUrl("")
        }
    }

    fun start() {
        // ما ليسَ رابطَ ويبٍ يُرفَضُ هنا برسالةٍ مفهومة، لا بعدَ أن تبدأَ الخدمة
        if (!Downloader.isSupportedUrl(st.url.value)) {
            Toast.makeText(context, context.getString(R.string.err_bad_url), Toast.LENGTH_LONG).show()
            return
        }
        // وقبلَ أندرويد 10 لا حفظَ بلا إذنِ الكتابة: يُطلَبُ الآنَ لا بعدَ التنزيل
        storageGate { begin() }
    }

    already?.let { previous ->
        AlertDialog(
            onDismissRequest = { already = null },
            title = { Text(stringResource(R.string.already_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(stringResource(R.string.already_message))
                    previous.savedPath?.let {
                        Text("${stringResource(R.string.save_to)}: $it",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { already = null; start() }) {
                    Text(stringResource(R.string.already_again))
                }
            },
            dismissButton = {
                Row {
                    previous.savedUri?.let { uri ->
                        TextButton(onClick = {
                            already = null
                            // الصوتُ إلى المشغّلِ الداخليِّ لا إلى مشغّلِ النظام،
                            // وقائمةُ التشغيلِ تُسمَعُ كلُّها بترتيبِها لا مقطعاً منها
                            scope.launch {
                                val queue = vm.queueFor(previous)
                                if (queue.isNotEmpty()) {
                                    PlayerService.play(context, queue, 0)
                                } else if (!previous.isAudio) {
                                    com.gnutux.gmd.player.VideoActivity.open(context, listOf(
                                        com.gnutux.gmd.player.Track(uri, previous.title ?: previous.savedName.orEmpty(), 0L)), 0)
                                } else {
                                    runCatching {
                                        context.startActivity(
                                            android.content.Intent(android.content.Intent.ACTION_VIEW)
                                                .setDataAndType(android.net.Uri.parse(uri),
                                                    if (previous.isAudio) "audio/*" else "video/*")
                                                .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        )
                                    }
                                }
                            }
                        }) { Text(stringResource(R.string.play_file)) }
                    }
                    TextButton(onClick = { already = null }) {
                        Text(stringResource(R.string.cancel))
                    }
                }
            },
        )
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        UrlField(st)
        MediaPreviewCard(st)
        PlaylistCard(st, if (running && !onRunning) Progress.Idle else progress)

        Text(
            stringResource(if (isAudio) R.string.format else R.string.quality),
            style = MaterialTheme.typography.labelLarge,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (isAudio) {
                AudioFormat.entries.forEach { f ->
                    FilterChip(
                        selected = format == f,
                        onClick = { st.audioFormat.value = f },
                        label = { Text(f.ext.uppercase()) },
                    )
                }
            } else {
                Quality.entries.forEach { q ->
                    FilterChip(
                        selected = quality == q,
                        onClick = { st.quality.value = q },
                        label = { Text(stringResource(labelOf(q))) },
                    )
                }
            }
        }

        // حاويةُ الفيديو: كانَ القسمُ يفرضُ MP4 بلا خيار، والصوتُ فيه ستُّ صيغ.
        // وWEBM أخفُّ وMKV يقبلُ كلَّ ترميزٍ فلا يُعادُ تغليفُ شيءٍ لأجلِه.
        if (!isAudio) {
            Text(stringResource(R.string.format), style = MaterialTheme.typography.labelLarge)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                VideoFormat.entries.forEach { f ->
                    FilterChip(
                        selected = container == f,
                        onClick = { st.videoFormat.value = f },
                        label = { Text(stringResource(vlabelOf(f))) },
                    )
                }
            }
        }

        if (playlist == null) ClipSection(st)

        if (running) {
            runningJob?.title?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            JobProgress(progress as Progress.Running, showLine = false)
            OutlinedButton(
                onClick = { DownloadService.stop(context, if (isAudio) Kind.AUDIO else Kind.VIDEO) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.cancel)) }
        }
        if (onRunning) QueueHint()
        else {
            Button(
                onClick = {
                    // سؤالُ السجلِّ أوّلاً: رابطٌ نُزِّلَ ونجحَ من قبلُ لا يُعادُ
                    // تنزيلُه صامتاً — بياناتٌ وزمنٌ ومساحةٌ تُنفَقُ على ما في اليد
                    scope.launch {
                        val previous = vm.findPrevious(url.trim(), isAudio)
                        if (previous != null) already = previous else start()
                    }
                },
                enabled = enabled && url.isNotBlank() &&
                    (!clipOn || st.section() != null) &&
                    (playlist == null || plSelection.isNotEmpty()),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(if (running) Icons.Filled.PlaylistAdd else Icons.Filled.Download, null)
                Spacer(Modifier.width(8.dp))
                Text(
                    if (running) stringResource(R.string.queue_add)
                    else if (playlist != null)
                        stringResource(R.string.playlist_download_n, plSelection.size)
                    else stringResource(R.string.download)
                )
            }
        }

        when (progress) {
            is Progress.Done -> DoneCard(progress, isAudio, onOpenGallery)
            is Progress.Failed -> FailureCard(vm, progress.message)
            else -> Unit
        }
    }
}

/**
 * بطاقةُ الفشل.
 *
 * خرجُ yt-dlp يفتحُ غالباً بتحذيرِ قِدَمِ النسخةِ — خمسةُ أسطرٍ — فيغرقُ سطرُ
 * `ERROR:` تحتَه، فنرفعُ أسطرَ الخطأِ إلى الأعلى ونُبقي الخرجَ كاملاً للنسخ.
 * ثمّ نترجمُ الأعطابَ الشائعةَ إلى نصيحةٍ قابلةٍ للتنفيذ: رسالةٌ إنجليزيّةٌ لا
 * إجراءَ لها تتركُ المستخدمَ واقفاً، وأكثرُ ما يُصلِحُها تحديثُ yt-dlp نفسِه
 * لأنّ المواقعَ تتغيّرُ أسرعَ من الحزمةِ المشحونةِ في التطبيق.
 */
@Composable
private fun FailureCard(vm: GmdViewModel, message: String) {
    val context = LocalContext.current

    val errorLines = remember(message) {
        message.lineSequence()
            .filter { it.trimStart().startsWith("ERROR:") }
            .joinToString("\n")
            .ifBlank { message.trim() }
    }

    val hint = remember(message) {
        when {
            message.contains(Downloader.UNSUPPORTED_LINK) -> R.string.err_bad_url
            message.contains("Requested format is not available", true) -> R.string.err_no_format
            message.contains("HTTP Error 403", true) ||
                message.contains("Unsupported URL", true) ||
                message.contains("Unable to extract", true) ||
                message.contains("Cannot parse data", true) ||
                message.contains("login required", true) ||
                message.contains("private video", true) -> R.string.err_extractor
            message.contains("Unable to download webpage", true) ||
                message.contains("HTTP Error", true) ||
                message.contains("timed out", true) ||
                message.contains("Temporary failure in name resolution", true) -> R.string.err_network
            else -> null
        }
    }
    val offerToolUpdate = hint == R.string.err_no_format ||
        hint == R.string.err_extractor ||
        message.contains("older than", true)

    var updating by remember(message) { mutableStateOf(false) }
    var updateResult by remember(message) { mutableStateOf<String?>(null) }

    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(Icons.Filled.ErrorOutline, null)
                Text(stringResource(R.string.notif_failed), style = MaterialTheme.typography.titleSmall)
            }
            Text(errorLines, style = MaterialTheme.typography.bodySmall)
            hint?.let { Text(stringResource(it), style = MaterialTheme.typography.bodyMedium) }
            updateResult?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (offerToolUpdate) {
                    TextButton(
                        enabled = !updating,
                        onClick = {
                            updating = true
                            updateResult = null
                            vm.updateYtDlp { ok ->
                                updating = false
                                updateResult = context.getString(
                                    if (ok) R.string.ytdlp_updated else R.string.ytdlp_update_failed
                                )
                            }
                        },
                    ) {
                        Text(stringResource(
                            if (updating) R.string.ytdlp_updating else R.string.ytdlp_update
                        ))
                    }
                }
                TextButton(onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("GMD", message))
                    Toast.makeText(context, context.getString(R.string.error_copied),
                        Toast.LENGTH_SHORT).show()
                }) {
                    Text(stringResource(R.string.copy_error))
                }
            }
        }
    }
}

/**
 * بطاقةُ المقطعِ قبلَ تنزيله: صورتُه المصغَّرةُ وعنوانُه ومدّتُه.
 *
 * تظهرُ من تلقائِها بعدَ لصقِ الرابط — لا زرَّ لجلبِها — لأنّ المستخدمَ يريدُ أن
 * يتيقّنَ أنّ الرابطَ هو المقصودُ قبلَ أن يبدأَ تنزيلاً قد يبلغُ مئاتِ الميغابايت.
 * وإن فشلَ الجلبُ لم نُظهِر شيئاً: التنزيلُ نفسُه سيُبلّغُ عن العطبِ إن وقع، ولا
 * معنى لإنذارِ المستخدمِ مرّتين.
 */
@Composable
private fun MediaPreviewCard(st: SectionState) {
    val info by st.info.collectAsStateWithLifecycle()
    val loading by st.infoLoading.collectAsStateWithLifecycle()

    if (loading) {
        Row(
            Modifier.fillMaxWidth().padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            Text(stringResource(R.string.fetching_info),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }

    // رابطٌ لا يُجلَبُ تلقائيّاً — وصلَ من تطبيقٍ آخرَ أو يُشيرُ إلى الشبكةِ المحلّيّة —
    // فيُعرَضُ زرٌّ يطلبُ به صاحبُه معلوماتِه، وبه تُكشَفُ قائمةُ التشغيلِ أيضاً
    val awaiting by st.awaitingFetch.collectAsStateWithLifecycle()
    if (info == null && awaiting) {
        OutlinedButton(onClick = st::fetchNow, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.fetch_info))
        }
        return
    }

    val i = info ?: return
    Card(Modifier.fillMaxWidth()) {
        Row(
            Modifier.padding(10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            i.thumbnail?.let { url ->
                AsyncImage(
                    model = url,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size(width = 104.dp, height = 68.dp)
                        .clip(RoundedCornerShape(8.dp)),
                )
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(i.title, style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    listOf(i.uploader, i.duration).filter { it != "\u2014" }.joinToString("  \u00b7  "),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * بطاقةُ الاكتمال.
 *
 * كان زرُّ «فتح المجلّد» يُطلِقُ `ACTION_VIEW` بنوعٍ بلا عنوانٍ إطلاقاً، وهي نيّةٌ
 * لا يقبلُها أيُّ تطبيق، فلم يكن يحدثُ شيءٌ عندَ نقره — ولم تكن العلّةُ صلاحيّات.
 * صارَ للمستخدمِ ثلاثةُ أفعالٍ صحيحة: يفتحُ المقطعَ نفسَه بعنوانِه في المعرض، أو
 * يشاركُه، أو ينتقلُ إلى معرضِ GMD داخلَ التطبيق.
 */
@Composable
private fun DoneCard(done: Progress.Done, isAudio: Boolean, onOpenGallery: () -> Unit) {
    val context = LocalContext.current
    val noAppLabel = stringResource(R.string.gallery_no_player)
    val uri = remember(done.uri) { Uri.parse(done.uri) }
    val mime = if (isAudio) "audio/*" else "video/*"

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Filled.CheckCircle, null)
                Text(stringResource(R.string.notif_done),
                    style = MaterialTheme.typography.titleSmall)
            }
            Text(
                if (done.count > 1)
                    "${done.displayName}  —  ${stringResource(R.string.done_files, done.count)}"
                else done.displayName,
                style = MaterialTheme.typography.bodySmall,
            )
            Text("${stringResource(R.string.save_to)}: ${done.relativePath}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (done.count == 1) TextButton(onClick = {
                    val ok = runCatching {
                        context.startActivity(
                            Intent(Intent.ACTION_VIEW)
                                .setDataAndType(uri, mime)
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        )
                        true
                    }.getOrDefault(false)
                    if (!ok) Toast.makeText(context, noAppLabel, Toast.LENGTH_SHORT).show()
                }) { Text(stringResource(R.string.play_file)) }
                if (done.count == 1) TextButton(onClick = {
                    runCatching {
                        context.startActivity(Intent.createChooser(
                            Intent(Intent.ACTION_SEND)
                                .setType(mime)
                                .putExtra(Intent.EXTRA_STREAM, uri)
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                            null,
                        ))
                    }
                }) { Text(stringResource(R.string.gallery_share)) }
                TextButton(onClick = onOpenGallery) {
                    Text(stringResource(R.string.menu_gallery))
                }
            }
        }
    }
}

/**
 * اقتصاصُ جزءٍ من المادّة.
 *
 * على الهاتفِ هذا توفيرٌ لا زينة: المسلكُ الأوّلُ يطلبُ من الخادمِ الجزءَ وحدَه فلا
 * يُنزَّلُ ما لا يُراد. وإن رفضَ الموقعُ ذلك — يوتيوب يردُّ 403 على جلبِ ffmpeg
 * نطاقاً من روابطه — نُزِّلت المادّةُ كاملةً واقتُصّت في الجهاز، بلا تدخّلٍ من
 * المستخدمِ ولا سؤال.
 */
@Composable
private fun ClipSection(st: SectionState, enabled: Boolean = true) {
    val clipOn by st.clipEnabled.collectAsStateWithLifecycle()
    val start by st.clipStart.collectAsStateWithLifecycle()
    val end by st.clipEnd.collectAsStateWithLifecycle()
    val info by st.info.collectAsStateWithLifecycle()

    val startOk = start.isBlank() || parseClock(start) != null
    val endOk = end.isBlank() || parseClock(end) != null
    val rangeOk = !clipOn || st.section() != null

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(stringResource(R.string.clip_title), Modifier.weight(1f),
                style = MaterialTheme.typography.labelLarge)
            Switch(
                checked = clipOn, enabled = enabled,
                onCheckedChange = { on ->
                    st.clipEnabled.value = on
                    // مدّةُ المقطعِ تُملأُ في «إلى» عندَ فتحِ القسم: القصُّ يُقلِّمُ
                    // طرفَي مقطعٍ كامل، فالمدّةُ هي المبدأُ الطبيعيُّ لا حقلٌ فارغ.
                    // وهي من معلوماتِ الرابطِ المجلوبةِ تلقائيّاً، فإن لم تُعرَف
                    // بقيَ الحقلُ فارغاً كما كان.
                    if (on && end.isBlank()) {
                        info?.duration?.let { d ->
                            parseClock(d.trim())?.let { seconds ->
                                st.clipEnd.value = "%d:%02d:%02d".format(Locale.ROOT,
                                    seconds / 3600, (seconds % 3600) / 60, seconds % 60)
                            }
                        }
                    }
                },
            )
        }

        if (clipOn) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ClockField(
                    label = stringResource(R.string.clip_from),
                    value = start,
                    onValueChange = { st.clipStart.value = it },
                    enabled = enabled,
                    isError = !startOk,
                    modifier = Modifier.weight(1f),
                )
                ClockField(
                    label = stringResource(R.string.clip_to),
                    value = end,
                    onValueChange = { st.clipEnd.value = it },
                    enabled = enabled,
                    isError = !endOk,
                    modifier = Modifier.weight(1f),
                )
            }
            Text(
                stringResource(if (rangeOk) R.string.clip_hint else R.string.clip_invalid),
                style = MaterialTheme.typography.labelSmall,
                color = if (rangeOk) MaterialTheme.colorScheme.onSurfaceVariant
                        else MaterialTheme.colorScheme.error,
            )
        }
    }
}

/**
 * يعرضُ ملاحظاتِ الإصدارِ نصّاً مقروءاً لا ترميزاً خاماً.
 *
 * الملاحظاتُ تأتي من CHANGELOG بصيغةِ Markdown، وكانت تُعرَضُ كما هي فتظهرُ
 * النجومُ والشَّرَطاتُ حروفاً بينَ يدَي القارئ. ولا مُصيِّرَ Markdown في Compose،
 * وإدخالُ مكتبةٍ لأجلِ بطاقةِ تحديثٍ ثمنٌ بلا مقابل — فيكفي تحويلُ ما يَرِدُ فعلاً
 * في سجلِّ هذا المشروع: العريضُ والشيفرةُ والعناوينُ والقوائم.
 */
private fun renderNotes(md: String): AnnotatedString = buildAnnotatedString {
    val bold = SpanStyle(fontWeight = FontWeight.Bold)
    val code = SpanStyle(fontFamily = FontFamily.Monospace)

    md.lineSequence().forEach { raw ->
        val line = raw.trimEnd()
        when {
            // الفواصل الأفقيّة لا معنى لها في بطاقةٍ صغيرة
            line.trim().matches(Regex("^-{3,}$")) -> return@forEach
            line.isBlank() -> { append("\n"); return@forEach }
            else -> Unit
        }

        var text = line
        // العنوان يُجرَّد من علاماته ويُكتَبُ عريضاً
        val heading = Regex("^#{1,6}\\s+").find(text)
        if (heading != null) text = text.removeRange(heading.range)
        // عنصر القائمة يأخذ نقطةً بدل الشَّرطة
        val bullet = Regex("^[-*]\\s+").find(text)
        if (bullet != null) {
            text = text.removeRange(bullet.range)
            append("• ")
        }

        // ثمّ يُقسَم السطر على العريض والشيفرة بحسب ترتيب ورودها
        val marks = Regex("\\*\\*(.+?)\\*\\*|`([^`]+)`")
        var last = 0
        marks.findAll(text).forEach { m ->
            append(text.substring(last, m.range.first))
            val b = m.groupValues[1]
            if (b.isNotEmpty()) withStyle(bold) { append(b) }
            else withStyle(code) { append(m.groupValues[2]) }
            last = m.range.last + 1
        }
        append(text.substring(last))

        if (heading != null) {
            // العنوان بلا علاماته يبقى بلا تمييز، فيُعرَّض كلُّه
            addStyle(bold, length - text.length, length)
        }
        append("\n")
    }
}

/**
 * قائمةُ التشغيلِ حين يقعُ خلفَ الرابطِ أكثرُ من مقطع.
 *
 * الأسلوبُ من نسخةِ الحاسوب — كشفٌ تلقائيّ، وقائمةُ عناصرَ بمربّعاتِ اختيار،
 * وتحديدُ الكلِّ، وعدَدٌ ظاهرٌ على زرِّ التنزيل — والقالبُ من الهاتف: بطاقةُ
 * Material 3 داخلَ الشاشةِ لا نافذةٌ منبثقةٌ تحجبُ ما وراءَها، فالشاشةُ ضيّقةٌ
 * والنافذةُ فيها تُخفي الجودةَ والصيغةَ اللتَين قد يريدُ تغييرَهما قبلَ التنزيل.
 */
@Composable
private fun PlaylistCard(st: SectionState, progress: Progress) {
    val playlist by st.playlist.collectAsStateWithLifecycle()
    val selection by st.playlistSelection.collectAsStateWithLifecycle()
    val pl = playlist ?: return
    // موضعُ العنصرِ الجاري كما يُعلنُه yt-dlp، فيُعرَفَ ما تمَّ من القائمةِ وما بقي.
    // وكانَ المستخدمُ لا يرى إلّا نسبةً واحدةً لا تدلُّ على أيِّ عنصرٍ هي.
    val running = progress as? Progress.Running
    val current = running?.item ?: 0
    val done = progress is Progress.Done

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(Icons.Filled.PlaylistPlay, null, tint = MaterialTheme.colorScheme.primary)
                Column(Modifier.weight(1f)) {
                    Text(
                        pl.title.ifBlank { stringResource(R.string.playlist_detected) },
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 2, overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        stringResource(R.string.playlist_selected_of, selection.size, pl.count),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(onClick = { st.togglePlaylistAll() }, enabled = running == null) {
                    Text(stringResource(
                        if (selection.size == pl.count) R.string.gallery_select_none
                        else R.string.gallery_select_all
                    ))
                }
            }

            Text(
                stringResource(R.string.playlist_folder_note, pl.folderName()),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            HorizontalDivider()

            // العناصرُ في عمودٍ محدودِ الارتفاع: الشاشةُ كلُّها داخلَ تمريرٍ واحد،
            // فقائمةٌ من مئةِ عنصرٍ بلا حدٍّ تدفعُ زرَّ التنزيلِ خارجَ متناولِ اليد.
            Column(
                Modifier.heightIn(max = 260.dp).verticalScroll(rememberScrollState()),
            ) {
                pl.entries.forEach { e ->
                    val picked = e.index in selection
                    val position = selection.sorted().indexOf(e.index) + 1
                    val itemDone = picked && (done || (current > 0 && position in 1 until current))
                    val itemNow = picked && current > 0 && position == current
                    Row(
                        Modifier.fillMaxWidth().clickable { st.togglePlaylistItem(e.index) }
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // أثناء العملِ تحلُّ علامةُ الحالِ محلَّ مربّعِ الاختيار:
                        // الاختيارُ قد انتهى، والذي يهمُّ الآنَ ما تمَّ وما يجري
                        when {
                            itemDone -> Icon(
                                Icons.Filled.CheckCircle, null,
                                Modifier.padding(horizontal = 12.dp).size(18.dp),
                                tint = MaterialTheme.colorScheme.primary,
                            )
                            itemNow -> CircularProgressIndicator(
                                Modifier.padding(horizontal = 12.dp).size(16.dp),
                                strokeWidth = 2.dp,
                            )
                            else -> Checkbox(
                                checked = picked,
                                enabled = running == null,
                                onCheckedChange = { st.togglePlaylistItem(e.index) },
                            )
                        }
                        Text(
                            "${e.index}. ${e.title}",
                            Modifier.weight(1f),
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                        if (e.duration.isNotBlank()) {
                            Text(e.duration, style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}

/** القسمُ يعمل: رابطٌ آخرُ يُصَفُّ بعدَه. */
@Composable
internal fun QueueHint() = Text(
    stringResource(R.string.queue_hint),
    style = MaterialTheme.typography.labelSmall,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
)

/** اسمُ المرحلةِ كما يراها المستخدم: تنزيلٌ أم تحويلٌ أم تجميعٌ أم حفظ. */
internal fun phaseLabel(phase: Phase) = when (phase) {
    Phase.DOWNLOADING -> R.string.phase_downloading
    Phase.CONVERTING -> R.string.phase_converting
    Phase.MERGING -> R.string.phase_merging
    Phase.SAVING -> R.string.phase_saving
}

/** اسمُ حاويةِ الفيديو كما يراها المستخدم. */
private fun vlabelOf(f: VideoFormat) = when (f) {
    VideoFormat.BEST -> R.string.vfmt_best
    VideoFormat.MP4 -> R.string.vfmt_mp4
    VideoFormat.WEBM -> R.string.vfmt_webm
    VideoFormat.MKV -> R.string.vfmt_mkv
}

private fun labelOf(q: Quality) = when (q) {
    Quality.BEST -> R.string.qbest
    Quality.P1080 -> R.string.q1080
    Quality.P720 -> R.string.q720
    Quality.P480 -> R.string.q480
}

@Composable
private fun ResultCard(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    body: String,
    error: Boolean = false,
    action: Pair<String, () -> Unit>? = null,
) {
    Card(
        Modifier.fillMaxWidth(),
        colors = if (error)
            CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
        else CardDefaults.cardColors(),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(icon, null)
                Text(title, style = MaterialTheme.typography.titleSmall)
            }
            Text(body, style = MaterialTheme.typography.bodySmall)
            action?.let { (label, onClick) ->
                TextButton(onClick = onClick) { Text(label) }
            }
        }
    }
}

@Composable
fun InfoScreen(vm: GmdViewModel, enabled: Boolean) {
    // شاشةٌ ثالثةٌ برابطِها: سؤالٌ عن مقطعٍ لا يُبدِّلُ رابطاً قيدَ التنزيل
    val st = vm.probe
    val url by st.url.collectAsStateWithLifecycle()
    val info by st.info.collectAsStateWithLifecycle()
    val loading by st.infoLoading.collectAsStateWithLifecycle()
    val error by st.infoError.collectAsStateWithLifecycle()

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        UrlField(st)
        Button(
            onClick = st::loadInfo,
            enabled = enabled && url.isNotBlank() && !loading,
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (loading) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
            }
            Text(stringResource(R.string.fetch_info))
        }
        error?.let {
            Text(it, color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall)
        }
        info?.let { i ->
            MediaTextCard(i.title.takeIf { it != "—" }.orEmpty(), i.description)
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    InfoRow(stringResource(R.string.info_uploader), i.uploader)
                    InfoRow(stringResource(R.string.info_duration), i.duration)
                    InfoRow(stringResource(R.string.info_resolution), i.resolution)
                    InfoRow(stringResource(R.string.info_format), i.ext)
                    InfoRow(stringResource(R.string.info_views), i.views)
                }
            }
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(88.dp))
        Text(value, style = MaterialTheme.typography.bodyMedium,
            maxLines = 3, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
fun SettingsScreen(vm: GmdViewModel) {
    val context = LocalContext.current
    val update by vm.update.collectAsStateWithLifecycle()
    val autoCheck by vm.autoCheckUpdates.collectAsStateWithLifecycle(initialValue = true)
    val allowPre by vm.allowPrerelease.collectAsStateWithLifecycle(initialValue = false)
    val ytdlp by vm.ytdlpVersion.collectAsStateWithLifecycle()
    val toolPhase by vm.ytdlpPhase.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) { vm.loadYtDlpVersion() }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        LanguageSection()

        val mode by ThemePrefs.mode(context).collectAsStateWithLifecycle()
        Text(stringResource(R.string.theme_title), style = MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ThemeMode.entries.forEach { m ->
                FilterChip(selected = mode == m, onClick = { ThemePrefs.set(context, m) },
                    label = { Text(stringResource(themeLabel(m))) })
            }
        }

        HorizontalDivider()

        val connections by vm.connections.collectAsStateWithLifecycle(
            initialValue = com.gnutux.gmd.data.Settings.DEFAULT_CONNECTIONS)
        Text(stringResource(R.string.settings_connections), style = MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            com.gnutux.gmd.data.Settings.CONNECTION_CHOICES.forEach { n ->
                FilterChip(selected = connections == n, onClick = { vm.setConnections(n) },
                    label = { Text("$n") })
            }
        }
        Text(stringResource(R.string.settings_connections_desc), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)

        HorizontalDivider()

        Text(stringResource(R.string.update_title), style = MaterialTheme.typography.titleMedium)

        UpdateSection(vm, update, context)

        HorizontalDivider()

        SwitchRow(stringResource(R.string.update_auto), stringResource(R.string.update_auto_desc),
            autoCheck, vm::setAutoCheck)
        SwitchRow(stringResource(R.string.update_allow_pre), stringResource(R.string.update_allow_pre_desc),
            allowPre, vm::setAllowPrerelease)

        HorizontalDivider()

        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("yt-dlp", style = MaterialTheme.typography.bodyLarge)
                    Text(ytdlp ?: "—", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (toolPhase is ToolPhase.Working) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(12.dp))
                }
                TextButton(
                    enabled = toolPhase !is ToolPhase.Working,
                    onClick = { vm.updateYtDlp() },
                ) {
                    // الزرُّ يُحدِّث الأداة، ونصُّه كان «تحقّق من وجود تحديث» —
                    // مفتاحُ زرِّ تحديثِ البرنامج نفسِه، فيلتبس الفعلان.
                    Text(stringResource(R.string.ytdlp_update))
                }
            }
            when (val t = toolPhase) {
                is ToolPhase.Working -> Text(stringResource(R.string.ytdlp_updating),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                is ToolPhase.UpToDate -> Text(stringResource(R.string.ytdlp_up_to_date),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary)
                is ToolPhase.Busy -> Text(stringResource(R.string.ytdlp_busy),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                is ToolPhase.Updated -> Text(stringResource(R.string.ytdlp_updated_to, t.version),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary)
                is ToolPhase.Failed -> Text("${stringResource(R.string.ytdlp_update_failed)} — ${t.message}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error)
                ToolPhase.Idle -> Unit
            }
        }
        val autoTools by vm.autoTools.collectAsStateWithLifecycle(initialValue = true)
        SwitchRow(stringResource(R.string.ytdlp_auto), stringResource(R.string.ytdlp_auto_desc),
            autoTools, vm::setAutoTools)

        HorizontalDivider()

        // ── مشاركةُ البرنامج ─────────────────────────────────────────────────
        //
        // زرّانِ لا زرٌّ واحد: من عندَه إنترنتٌ يُرسِلُ رابطاً، ومن لا إنترنتَ عندَه
        // — وهو حالُ كثيرين — يُرسِلُ الحزمةَ نفسَها عبرَ تطبيقِ مراسلةٍ محلّيّ.
        // والنصُّ بلغةِ الواجهةِ لا بلغةٍ واحدةٍ مكتوبةٍ في الشيفرة.
        Text(stringResource(R.string.share_section),
            style = MaterialTheme.typography.labelLarge)
        Text(
            stringResource(R.string.share_section_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val shareScope = rememberCoroutineScope()
        val shareFailed = stringResource(R.string.share_apk_failed)
        FilledTonalButton(
            onClick = { Share.shareText(context) },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(Icons.Filled.Share, null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.share_app_text))
        }
        FilledTonalButton(
            onClick = {
                shareScope.launch {
                    if (!Share.shareApk(context)) {
                        Toast.makeText(context, shareFailed, Toast.LENGTH_SHORT).show()
                    }
                }
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(Icons.Filled.Android, null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.share_app_apk))
        }

        HorizontalDivider()

        Text(stringResource(R.string.about_free), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            // الموقعُ أوّلاً: هو وجهُ المشروعِ لمن لا يقرأُ شيفرة. وهو موقعُ نسخةِ
            // الهاتفِ لا موقعُ نسخةِ الحاسوب — والعنوانانِ واحدٌ في [Share] فلا
            // يتفرّقانِ بعدَ اليوم
            TextButton(onClick = {
                runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(Share.SITE)))
                }
            }) { Text(stringResource(R.string.about_site)) }
            TextButton(onClick = {
                runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(Share.REPO)))
                }
            }) { Text(stringResource(R.string.about_repo)) }
        }
    }
}

/**
 * اختيارُ لغةِ الواجهة — كما في نسخةِ الحاسوب.
 *
 * الاختيارُ يُحفَظُ في SharedPreferences ثمّ تُعادُ الشاشةُ بناءً: لا سبيلَ إلى
 * تبديلِ لغةِ مواردَ محمَّلةٍ سلفاً في أندرويد، فإعادةُ البناءِ هي الطريقُ لتُقرَأَ
 * الموارِدُ من جديدٍ في `attachBaseContext`. و«تلقائيّ» يُعيدُ الأمرَ إلى النظام.
 */
@Composable
private fun LanguageSection() {
    val context = LocalContext.current
    var current by remember { mutableStateOf(LocalePrefs.get(context)) }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.language_title), style = MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(
                LocalePrefs.SYSTEM to R.string.language_system,
                "ar" to R.string.language_ar,
                "en" to R.string.language_en,
            ).forEach { (tag, label) ->
                FilterChip(
                    selected = current == tag,
                    onClick = {
                        if (current == tag) return@FilterChip
                        current = tag
                        LocalePrefs.set(context, tag)
                        (context as? Activity)?.recreate()
                    },
                    label = { Text(stringResource(label)) },
                )
            }
        }
    }
}

/** رسالةُ الإصدارِ الجديد، ومنها يُنزَّلُ ويُثبَّتُ بلا ذهابٍ إلى الإعدادات. */
@Composable
internal fun UpdateDialog(vm: GmdViewModel, update: UpdatePhase) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = vm::postponeUpdate,
        icon = { Icon(Icons.Filled.SystemUpdateAlt, null) },
        title = { Text(stringResource(R.string.update_dialog)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) { UpdateSection(vm, update, context, check = false) }
        },
        confirmButton = {
            // والتنزيلُ يُكمِلُ في خدمتِه بعدَ إغلاقِ الرسالة
            TextButton(onClick = vm::postponeUpdate) {
                Text(stringResource(if (update is UpdatePhase.Downloading) R.string.update_hide else R.string.update_later))
            }
        },
    )
}

@Composable
private fun UpdateSection(vm: GmdViewModel, update: UpdatePhase, context: Context, check: Boolean = true) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (check) OutlinedButton(
            onClick = vm::checkForUpdates,
            enabled = update !is UpdatePhase.Checking && update !is UpdatePhase.Downloading,
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (update is UpdatePhase.Checking) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
            }
            Text(stringResource(R.string.update_check_now))
        }

        when (val u = update) {
            is UpdatePhase.UpToDate ->
                Text(stringResource(R.string.update_up_to_date, Updater.currentVersion(context)),
                    style = MaterialTheme.typography.bodySmall)

            is UpdatePhase.Error ->
                Text("${stringResource(R.string.update_failed)}: ${u.message}",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall)

            is UpdatePhase.Available -> Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.update_available, u.info.version),
                            style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                        if (u.info.prerelease) {
                            AssistChip(onClick = {}, label = { Text(stringResource(R.string.update_prerelease)) })
                        }
                    }
                    if (u.info.notes.isNotBlank()) {
                        Text(renderNotes(u.info.notes.take(600)),
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 10, overflow = TextOverflow.Ellipsis)
                    }
                    val asset = u.info.asset
                    if (asset == null) {
                        Text(stringResource(R.string.update_no_asset),
                            style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = {
                            runCatching {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u.info.releaseUrl)))
                            }
                        }) { Text(stringResource(R.string.update_open_release)) }
                    } else {
                        Button(onClick = { vm.downloadUpdate(asset) }, modifier = Modifier.fillMaxWidth()) {
                            Text("${stringResource(R.string.update_download)} (${asset.size / 1048576} MB)")
                        }
                    }
                }
            }

            is UpdatePhase.Downloading -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val fraction = if (u.total > 0) u.received.toFloat() / u.total else 0f
                LinearProgressIndicator({ fraction }, Modifier.fillMaxWidth())
                Text("${u.received / 1048576} / ${u.total / 1048576} MB",
                    style = MaterialTheme.typography.labelMedium)
                TextButton(onClick = vm::cancelUpdateDownload) { Text(stringResource(R.string.cancel)) }
            }

            is UpdatePhase.Downloaded -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (!Updater.canInstall(context)) {
                    Text(stringResource(R.string.update_allow_unknown),
                        style = MaterialTheme.typography.bodySmall)
                }
                Button(onClick = { Updater.install(context, u.file) }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.update_restart))
                }
            }

            UpdatePhase.Idle, UpdatePhase.Checking -> Unit
        }
    }
}

@Composable
private fun SwitchRow(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(subtitle, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

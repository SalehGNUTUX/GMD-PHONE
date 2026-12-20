package com.gnutux.gmd.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.gnutux.gmd.player.PlaybackStore
import com.gnutux.gmd.player.VideoActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.gnutux.gmd.player.Track
import com.gnutux.gmd.R
import com.gnutux.gmd.download.AudioFormat
import com.gnutux.gmd.download.DownloadService
import com.gnutux.gmd.download.Downloader.Kind
import com.gnutux.gmd.download.Downloader.Phase
import com.gnutux.gmd.download.Extra
import com.gnutux.gmd.download.Progress
import com.gnutux.gmd.download.Quality
import com.gnutux.gmd.files.FileCategory
import com.gnutux.gmd.files.FileKinds
import com.gnutux.gmd.files.FileLibrary
import com.gnutux.gmd.history.HistoryEntry
import com.gnutux.gmd.history.HistoryStore
import com.gnutux.gmd.history.Outcome
import com.gnutux.gmd.media.Codec
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class TaskState { ALL, ACTIVE, DONE, STOPPED }

private val HistoryEntry.kind: Kind
    get() = when { isFile -> if (Extra.of(choice) != null) Kind.EXTRA else Kind.FILE; isAudio -> Kind.AUDIO; else -> Kind.VIDEO }

/** نوعُ المهمّة: من ملفِّها، وقبلَ نزولِه ممّا طُلِب. */
private val HistoryEntry.type: FileCategory
    get() = when {
        !isFile -> if (isAudio) FileCategory.AUDIO else FileCategory.VIDEO
        savedName == null && Extra.of(choice) != null -> when (Extra.of(choice)) {
            Extra.SUBS -> FileCategory.DOCUMENTS
            Extra.COVER -> FileCategory.IMAGES
            else -> FileCategory.VIDEO
        }
        else -> FileKinds.categoryOf(FileKinds.extOf(
            savedName ?: Uri.parse(url).lastPathSegment.orEmpty()))
    }

/** مهلةُ التراجعِ بعدَ الإزالةِ من القائمة. */
private const val UNDO_SECONDS = 10

/** كم يُعرَضُ هنا؛ والسجلُّ كلُّه في شاشتِه. */
private const val SHOWN = 60

/**
 * متابعةُ المهامّ: ما يجري وما ينتظرُ وما انتهى في موضعٍ واحد، بتقدّمِه ومعلوماتِه وأزرارِه.
 *
 * والسجلُّ للبحثِ عن محاولةٍ قديمةٍ ومسحِها؛ وهذه لما بينَ اليدَين الآن. وكلتاهما من
 * [HistoryStore]، وتقدُّمُ الجاري من [DownloadService].
 */
@Composable
fun TasksScreen(onRetry: (HistoryEntry) -> Unit, onPlay: (HistoryEntry) -> Unit, onOpenGallery: () -> Unit) {
    val context = LocalContext.current
    val progress by DownloadService.progress.collectAsStateWithLifecycle()
    val jobs by DownloadService.jobs.collectAsStateWithLifecycle()
    val changes by HistoryStore.changes.collectAsStateWithLifecycle()
    var items by remember { mutableStateOf<List<HistoryEntry>?>(null) }
    LaunchedEffect(changes) { items = HistoryStore.all(context).take(SHOWN) }

    var state by rememberSaveable { mutableStateOf(TaskState.ALL) }
    var type by rememberSaveable { mutableStateOf<FileCategory?>(null) }

    val all = items ?: return
    if (all.isEmpty()) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            // الفيديو المتروكُ قد يكونُ من المعرضِ ولا مهمّةَ في القائمة
            LeftVideoCard()
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(stringResource(R.string.tasks_empty), style = MaterialTheme.typography.titleSmall)
                    Text(stringResource(R.string.tasks_empty_hint), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        return
    }

    fun TaskState.has(e: HistoryEntry) = when (this) {
        TaskState.ALL -> true
        TaskState.ACTIVE -> e.active
        TaskState.DONE -> e.outcome == Outcome.SUCCESS
        TaskState.STOPPED -> !e.active && e.outcome != Outcome.SUCCESS
    }

    // ما حُدِّدَ بالنقرِ المطوّل، ولا يبقى فيه ما لم يعد في القائمة
    var picked by rememberSaveable(stateSaver = listSaver<Set<Long>, Long>({ it.toList() }, { it.toSet() })) {
        mutableStateOf(emptySet())
    }
    /** ما يُسأَلُ عن إزالتِه: المحدَّدُ، أو مهمّةٌ واحدةٌ من زرِّها. */
    var asked by remember { mutableStateOf<List<HistoryEntry>>(emptyList()) }
    val scope = rememberCoroutineScope()
    val shown = all.filter { state.has(it) && (type == null || it.type == type) }
    val chosen = shown.filter { it.id in picked }
    val selecting = chosen.isNotEmpty()
    BackHandler(enabled = selecting) { picked = emptySet() }

    if (asked.isNotEmpty()) AlertDialog(
        onDismissRequest = { asked = emptyList() },
        title = { Text(stringResource(R.string.tasks_remove)) },
        text = {
            Text(stringResource(R.string.tasks_remove_confirm, asked.size, UNDO_SECONDS) +
                if (asked.any { it.active }) "\n" + stringResource(R.string.tasks_remove_active) else "")
        },
        confirmButton = {
            TextButton(onClick = {
                val gone = asked
                asked = emptyList()
                // المنتظرُ قبلَ الجاري: إيقافُ الجاري يبدأُ ما بعدَه في الطابور
                gone.filter { it.outcome == Outcome.QUEUED }.forEach { DownloadService.unqueue(context, it.id) }
                gone.filter { it.outcome == Outcome.RUNNING && jobs[it.kind]?.entryId == it.id }
                    .forEach { DownloadService.stop(context, it.kind) }
                val ids = gone.map { it.id }.toSet()
                picked = emptySet()
                scope.launch { HistoryStore.dismiss(context, ids) }
            }) { Text(stringResource(R.string.gallery_delete)) }
        },
        dismissButton = { TextButton(onClick = { asked = emptyList() }) { Text(stringResource(R.string.cancel)) } },
    )

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        LeftVideoCard()
        if (selecting) Card(Modifier.fillMaxWidth()) {
            Row(Modifier.padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.gallery_selected, chosen.size), Modifier.weight(1f))
                val everything = chosen.size == shown.size
                TextButton(onClick = { picked = if (everything) emptySet() else shown.map { it.id }.toSet() }) {
                    Text(stringResource(if (everything) R.string.gallery_select_none else R.string.gallery_select_all))
                }
                IconButton(onClick = { asked = chosen }) {
                    Icon(Icons.Filled.Delete, stringResource(R.string.gallery_delete), tint = MaterialTheme.colorScheme.error)
                }
                IconButton(onClick = { picked = emptySet() }) { Icon(Icons.Filled.Close, stringResource(R.string.cancel)) }
            }
        } else Text(stringResource(R.string.tasks_hold_hint), style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(
                TaskState.ALL to R.string.files_all,
                TaskState.ACTIVE to R.string.tasks_active,
                TaskState.DONE to R.string.tasks_done,
                TaskState.STOPPED to R.string.tasks_stopped,
            ).forEach { (s, label) ->
                FilterChip(selected = state == s, onClick = { state = s },
                    label = { Text("${stringResource(label)} ${all.count { s.has(it) }}") })
            }
        }
        val byType = all.groupingBy { it.type }.eachCount()
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = type == null, onClick = { type = null },
                label = { Text(stringResource(R.string.tasks_all_types)) })
            FileCategory.entries.forEach { c ->
                FilterChip(
                    selected = type == c,
                    onClick = { type = if (type == c) null else c },
                    label = { Text("${stringResource(categoryLabel(c))} ${byType[c] ?: 0}") },
                    leadingIcon = { Icon(categoryIcon(c), null, Modifier.size(18.dp)) },
                )
            }
        }

        if (shown.isEmpty()) {
            Text(stringResource(R.string.tasks_none_here), Modifier.padding(24.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        // الجاري ثمّ المنتظرُ بترتيبِ دورِه، ثمّ ما انتهى بالأحدث
        shown.sortedWith(compareBy<HistoryEntry> {
            when (it.outcome) { Outcome.RUNNING -> 0; Outcome.QUEUED -> 1; else -> 2 }
        }.thenBy { if (it.outcome == Outcome.QUEUED) it.id else -it.id }).forEach { e ->
            key(e.id) {
                val live = (progress[e.kind] as? Progress.Running)
                    ?.takeIf { e.outcome == Outcome.RUNNING && jobs[e.kind]?.entryId == e.id }
                TaskCard(e, live, onRetry, onPlay, onOpenGallery, selecting, e.id in picked, { asked = listOf(e) }) {
                    picked = if (e.id in picked) picked - e.id else picked + e.id
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
private fun TaskCard(
    e: HistoryEntry, live: Progress.Running?,
    onRetry: (HistoryEntry) -> Unit, onPlay: (HistoryEntry) -> Unit, onOpenGallery: () -> Unit,
    selecting: Boolean, selected: Boolean, onRemove: () -> Unit, onPick: () -> Unit,
) {
    val context = LocalContext.current
    val copied = stringResource(R.string.files_link_copied)
    val failed = e.outcome == Outcome.FAILED

    val haptic = LocalHapticFeedback.current
    ElevatedCard(
        Modifier.fillMaxWidth().clip(CardDefaults.elevatedShape).combinedClickable(
            onClick = { if (selecting) onPick() },
            onLongClick = { haptic.performHapticFeedback(HapticFeedbackType.LongPress); onPick() },
        ).semantics { if (selecting) this.selected = selected },
        colors = if (selected) CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
            else CardDefaults.elevatedCardColors(),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(if (selected) Icons.Filled.CheckCircle else categoryIcon(e.type), null, tint = MaterialTheme.colorScheme.primary)
                Text(
                    e.savedName ?: e.playlistTitle?.ifBlank { null } ?: e.title
                        ?: (if (e.isFile) Uri.parse(e.url).lastPathSegment?.ifBlank { null } else null) ?: e.url,
                    Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
                Text(
                    stringResource(outcomeLabel(e.outcome)),
                    style = MaterialTheme.typography.labelMedium,
                    color = when {
                        failed -> MaterialTheme.colorScheme.error
                        e.outcome == Outcome.CANCELLED -> MaterialTheme.colorScheme.onSurfaceVariant
                        e.outcome == Outcome.SUCCESS -> MaterialTheme.colorScheme.success
                        else -> MaterialTheme.colorScheme.onSurface
                    },
                )
            }

            if (e.outcome == Outcome.RUNNING) {
                if (live != null) JobProgress(live, showLine = e.kind == Kind.FILE)
                else LinearProgressIndicator(Modifier.fillMaxWidth())
            }

            val quality = when {
                e.isFile -> extraLabel(e.choice)?.let { stringResource(it) }
                e.isAudio -> runCatching { AudioFormat.valueOf(e.choice).ext.uppercase(Locale.ROOT) }.getOrNull()
                else -> runCatching { Quality.valueOf(e.choice) }.getOrNull()?.let { q ->
                    listOfNotNull(if (q == Quality.BEST) null else q.name.drop(1) + "p",
                        e.container?.takeIf { it != "BEST" }).joinToString(" ").ifBlank { null }
                }
            }
            val details = listOfNotNull(
                quality,
                e.duration?.takeIf { it != "—" },
                e.savedBytes.takeIf { it > 0 }?.let { Codec.sizeText(it) },
                e.playlistRequested?.let { "${e.playlistSaved ?: 0}/$it" },
                SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(Date(e.timestamp)),
            )
            Text(details.joinToString("  ·  "), style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            e.savedPath?.let {
                Text("${stringResource(R.string.save_to)}: $it", style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (failed) e.error?.let { err ->
                Text(
                    err.lineSequence().filter { it.trimStart().startsWith("ERROR:") }
                        .joinToString("\n").ifBlank { err }.trim(),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 3, overflow = TextOverflow.Ellipsis,
                )
            }

            // أثناءَ التحديدِ النقرةُ للاختيارِ وحدَه
            if (!selecting) FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                val uri = e.savedUri?.let(Uri::parse)
                when {
                    e.outcome == Outcome.RUNNING ->
                        Action(R.string.notif_stop) { DownloadService.stop(context, e.kind) }
                    e.outcome == Outcome.QUEUED ->
                        Action(R.string.tasks_unqueue) { DownloadService.unqueue(context, e.id) }
                    e.outcome == Outcome.SUCCESS -> {
                        val mime = when {
                            e.isFile -> FileLibrary.mimeOf(e.savedName.orEmpty())
                            e.isAudio -> "audio/*"
                            else -> "video/*"
                        }
                        when {
                            e.isAudio && !e.isFile -> Action(R.string.play_file) { onPlay(e) }
                            e.isPlaylist -> Action(R.string.menu_gallery, onOpenGallery)
                            uri != null -> Action(if (e.isFile) R.string.files_open else R.string.play_file) {
                                if (e.isFile) openFile(context, uri, mime, e.savedName.orEmpty())
                                else VideoActivity.open(context,
                                    listOf(Track(uri.toString(), e.title ?: e.savedName.orEmpty(), 0L)), 0)
                            }
                        }
                        if (uri != null && !e.isPlaylist) Action(R.string.files_share) { shareFile(context, uri, mime) }
                        Action(R.string.history_again) { onRetry(e) }
                    }
                    else -> Action(R.string.retry) { onRetry(e) }
                }
                if (!e.active) Action(R.string.tasks_remove, onRemove)
                Action(R.string.files_copy_link) {
                    (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                        .setPrimaryClip(ClipData.newPlainText("GMD", e.url))
                    Toast.makeText(context, copied, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
}

@Composable
private fun Action(label: Int, onClick: () -> Unit) =
    TextButton(onClick = onClick, contentPadding = PaddingValues(horizontal = 10.dp)) { Text(stringResource(label)) }

internal fun outcomeLabel(o: Outcome) = when (o) {
    Outcome.QUEUED -> R.string.history_queued
    Outcome.RUNNING -> R.string.history_running
    Outcome.SUCCESS -> R.string.history_ok
    Outcome.FAILED -> R.string.history_failed
    Outcome.CANCELLED -> R.string.history_cancelled
}

/**
 * شريطُ مهمّةٍ ومرحلتُها وما بقيَ لها، في الأقسامِ وفي «متابعة المهامّ».
 *
 * وما لا نسبةَ له — استخراجُ الصوتِ والتجميعُ والحفظ — يُعرَضُ شريطاً غيرَ محدَّدٍ ومعه
 * اسمُ المرحلة: نسبةٌ واقفةٌ عندَ 100٪ تُقرَأُ تجمُّداً فيُلغى عملٌ كادَ يتمّ.
 */
@Composable
internal fun JobProgress(p: Progress.Running, showLine: Boolean) {
    val determinate = p.percent > 0f &&
        (p.phase == Phase.DOWNLOADING || (p.phase == Phase.CONVERTING && p.percent < 99.5f))
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (determinate) LinearProgressIndicator({ p.percent / 100f }, Modifier.fillMaxWidth())
        else LinearProgressIndicator(Modifier.fillMaxWidth())
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(
                buildString {
                    append(stringResource(phaseLabel(p.phase)))
                    if (p.itemCount > 1 && p.item > 0) {
                        append("  ·  ")
                        append(stringResource(R.string.phase_item, p.item, p.itemCount))
                    }
                },
                style = MaterialTheme.typography.labelMedium,
            )
            if (determinate) Text("${p.percent.toInt()}%", style = MaterialTheme.typography.labelMedium)
        }
        val extra = listOfNotNull(
            p.line.takeIf { showLine && it.isNotBlank() },
            if (determinate && p.etaSeconds > 0)
                "%02d:%02d".format(Locale.ROOT, p.etaSeconds / 60, p.etaSeconds % 60) else null,
        )
        if (extra.isNotEmpty()) {
            Text(extra.joinToString("  ·  "), style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** بعدَ الإزالةِ من «متابعة المهامّ»: مهلةٌ للتراجعِ تُرى في كلِّ شاشة. والملفّاتُ لا تُمَسُّ في الحالَين. */
@Composable
internal fun UndoDismiss() {
    val context = LocalContext.current
    val gone by HistoryStore.dismissed.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    LaunchedEffect(gone) {
        if (gone.isNotEmpty()) { kotlinx.coroutines.delay(UNDO_SECONDS * 1000L); HistoryStore.dismissed.value = emptyList() }
    }
    if (gone.isEmpty()) return
    Surface(color = MaterialTheme.colorScheme.inverseSurface, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.tasks_removed, gone.size), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = { scope.launch { HistoryStore.putBack(context) } }) {
                Text(stringResource(R.string.gallery_undo), color = MaterialTheme.colorScheme.inversePrimary)
            }
        }
    }
}

/** فيديو تُرِكَ قبلَ آخرِه، في رأسِ المعرضِ والمهامّ: نقرةٌ تُكمِلُه من حيثُ توقّف. */
@Composable
internal fun LeftVideoCard() {
    val context = LocalContext.current
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    var left by remember { mutableStateOf<PlaybackStore.LeftVideo?>(null) }
    LaunchedEffect(owner) {
        owner.repeatOnLifecycle(Lifecycle.State.RESUMED) { left = PlaybackStore.loadVideo(context) }
    }
    val v = left ?: return
    Card(onClick = { VideoActivity.open(context, v.queue, v.index) }, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(start = 14.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(Icons.Filled.PlayCircle, null, tint = MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.player_left) + if (v.positionMs > 0) "  ·  ${clockOf(v.positionMs)}" else "",
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                Text(v.track.title, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            IconButton(onClick = { PlaybackStore.clearVideo(context); left = null }) {
                Icon(Icons.Filled.Close, stringResource(R.string.player_left_hide))
            }
        }
    }
}

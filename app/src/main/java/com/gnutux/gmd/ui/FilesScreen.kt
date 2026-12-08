package com.gnutux.gmd.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.gnutux.gmd.R
import com.gnutux.gmd.download.DownloadService
import com.gnutux.gmd.download.Downloader
import com.gnutux.gmd.download.Downloader.Kind
import com.gnutux.gmd.download.Downloader.Phase
import com.gnutux.gmd.download.Progress
import com.gnutux.gmd.files.FileCategory
import com.gnutux.gmd.files.FileEntry
import com.gnutux.gmd.files.FileKinds
import com.gnutux.gmd.files.FileLibrary
import com.gnutux.gmd.files.FileSort
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * قسمُ الملفّات: تنزيلُ رابطٍ مباشرٍ في الأعلى، وما نزلَ بهذه الطريقةِ تحتَه.
 *
 * والمعرضُ للمرئيِّ والمسموعِ الذي استُخرِجَ من المواقع؛ وهذا لما سواه — مستندٌ أو
 * أرشيفٌ أو تطبيق — مصنَّفاً بنوعِه وامتدادِه، مع بحثٍ وترتيبٍ وتجميع. ولا يحتاجُ
 * yt-dlp، فيعملُ والأدواتُ تُستخرَجُ بعدُ أو تعذّرَ استخراجُها.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FilesScreen(vm: GmdViewModel, progress: Progress) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val url by vm.fileUrl.collectAsStateWithLifecycle()
    val running = progress is Progress.Running
    val storageGate = rememberStorageGate()
    var already by remember { mutableStateOf(false) }

    // ─── القائمة ────────────────────────────────────────────────────────────
    var entries by remember { mutableStateOf<List<FileEntry>?>(null) }
    var sources by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var reloadKey by remember { mutableIntStateOf(0) }
    // ما يُعادُ قراءتُه: عندَ الدخول، وعندَ تمامِ تنزيلٍ، وبطلبٍ صريح
    LaunchedEffect(reloadKey, progress is Progress.Done) {
        entries = FileLibrary.list(context)
        sources = vm.fileSources()
    }

    var query by rememberSaveable { mutableStateOf("") }
    var sort by rememberSaveable { mutableStateOf(FileSort.DATE) }
    var asc by rememberSaveable { mutableStateOf(false) }
    var grouped by rememberSaveable { mutableStateOf(true) }
    var category by rememberSaveable { mutableStateOf<FileCategory?>(null) }
    var ext by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingDelete by remember { mutableStateOf<FileEntry?>(null) }

    fun begin() {
        DownloadService.reset(Kind.FILE)
        DownloadService.start(context, url.trim(), isAudio = false, choice = "", isFile = true)
    }

    fun start() {
        if (!Downloader.isSupportedUrl(url)) {
            Toast.makeText(context, context.getString(R.string.err_bad_url), Toast.LENGTH_LONG).show()
            return
        }
        storageGate { begin() }
    }

    if (already) {
        AlertDialog(
            onDismissRequest = { already = false },
            title = { Text(stringResource(R.string.already_title)) },
            text = { Text(stringResource(R.string.already_message)) },
            confirmButton = {
                TextButton(onClick = { already = false; start() }) {
                    Text(stringResource(R.string.already_again))
                }
            },
            dismissButton = {
                TextButton(onClick = { already = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }

    pendingDelete?.let { entry ->
        val failed = stringResource(R.string.files_delete_failed)
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(R.string.gallery_delete)) },
            text = { Text(stringResource(R.string.files_delete_confirm, entry.name)) },
            confirmButton = {
                TextButton(onClick = {
                    pendingDelete = null
                    scope.launch {
                        if (!FileLibrary.delete(context, entry)) {
                            Toast.makeText(context, failed, Toast.LENGTH_LONG).show()
                        }
                        reloadKey++
                    }
                }) { Text(stringResource(R.string.gallery_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // ─── التنزيل ────────────────────────────────────────────────────────
        OutlinedTextField(
            value = url,
            onValueChange = { vm.fileUrl.value = it },
            label = { Text(stringResource(R.string.files_url_hint)) },
            singleLine = true,
            enabled = !running,
            modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            trailingIcon = {
                IconButton(enabled = !running, onClick = {
                    val clip = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val text = clip.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
                    val link = text?.let { Regex("""https?://\S+""", RegexOption.IGNORE_CASE).find(it)?.value }
                    when {
                        link != null -> vm.fileUrl.value = link
                        !text.isNullOrBlank() -> Toast.makeText(context,
                            context.getString(R.string.err_bad_url), Toast.LENGTH_SHORT).show()
                    }
                }) { Icon(Icons.Filled.ContentPaste, stringResource(R.string.paste_from_clip)) }
            },
        )
        Text(
            stringResource(R.string.files_where, "Download/GMD"),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (running) {
            val p = progress as Progress.Running
            val determinate = p.phase == Phase.DOWNLOADING && p.percent > 0f
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (determinate) LinearProgressIndicator({ p.percent / 100f }, Modifier.fillMaxWidth())
                else LinearProgressIndicator(Modifier.fillMaxWidth())
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(
                        if (p.phase == Phase.SAVING) stringResource(R.string.phase_saving)
                        else p.line.ifBlank { stringResource(R.string.phase_downloading) },
                        style = MaterialTheme.typography.labelMedium,
                    )
                    if (determinate) Text("${p.percent.toInt()}%", style = MaterialTheme.typography.labelMedium)
                }
                if (determinate && p.etaSeconds > 0) {
                    Text("%02d:%02d".format(Locale.ROOT, p.etaSeconds / 60, p.etaSeconds % 60),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            OutlinedButton(
                onClick = { DownloadService.stop(context, Kind.FILE) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.cancel)) }
        } else {
            Button(
                onClick = {
                    scope.launch {
                        if (vm.findPreviousFile(url) != null) already = true else start()
                    }
                },
                enabled = url.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Filled.Download, null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.download))
            }
        }

        when (progress) {
            is Progress.Done -> FileDoneCard(progress)
            is Progress.Failed -> FileFailureCard(progress.message) { start() }
            else -> Unit
        }

        HorizontalDivider(Modifier.padding(vertical = 4.dp))

        // ─── المكتبة ────────────────────────────────────────────────────────
        val all = entries
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.files_count, all?.size ?: 0),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = { reloadKey++ }) {
                Icon(Icons.Filled.Refresh, stringResource(R.string.files_refresh))
            }
        }

        if (all == null) {
            Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
            }
            return@Column
        }
        if (all.isEmpty()) {
            EmptyFiles()
            return@Column
        }

        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = { Text(stringResource(R.string.files_search)) },
            leadingIcon = { Icon(Icons.Filled.Search, null) },
            trailingIcon = {
                if (query.isNotEmpty()) IconButton(onClick = { query = "" }) {
                    Icon(Icons.Filled.Clear, stringResource(R.string.cancel))
                }
            },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        // الترتيبُ واتّجاهُه والتجميع
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(Icons.AutoMirrored.Filled.Sort, stringResource(R.string.files_sort),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.CenterVertically))
            FileSort.entries.forEach { s ->
                FilterChip(
                    selected = sort == s,
                    onClick = { sort = s },
                    label = { Text(stringResource(sortLabel(s))) },
                )
            }
            IconButton(onClick = { asc = !asc }, modifier = Modifier.align(Alignment.CenterVertically)) {
                Icon(
                    if (asc) Icons.Filled.ArrowUpward else Icons.Filled.ArrowDownward,
                    stringResource(if (asc) R.string.files_ascending else R.string.files_descending),
                )
            }
            FilterChip(
                selected = grouped,
                onClick = { grouped = !grouped },
                label = { Text(stringResource(R.string.files_group)) },
                leadingIcon = { Icon(Icons.Filled.Category, null, Modifier.size(18.dp)) },
            )
        }

        // الفئاتُ بأعدادِها، ثمّ امتداداتُ الفئةِ المختارة
        val byCategory = remember(all) { all.groupingBy { it.category }.eachCount() }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            FilterChip(
                selected = category == null,
                onClick = { category = null; ext = null },
                label = { Text("${stringResource(R.string.files_all)} ${all.size}") },
            )
            FileCategory.entries.filter { (byCategory[it] ?: 0) > 0 }.forEach { c ->
                FilterChip(
                    selected = category == c,
                    onClick = { category = if (category == c) null else c; ext = null },
                    label = { Text("${stringResource(categoryLabel(c))} ${byCategory[c]}") },
                    leadingIcon = { Icon(categoryIcon(c), null, Modifier.size(18.dp)) },
                )
            }
        }
        val inCategory = all.filter { category == null || it.category == category }
        val byExt = remember(inCategory) {
            inCategory.groupingBy { it.ext }.eachCount().toList().sortedByDescending { it.second }
        }
        if (byExt.size > 1) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                byExt.forEach { (e, n) ->
                    FilterChip(
                        selected = ext == e,
                        onClick = { ext = if (ext == e) null else e },
                        label = {
                            Text(
                                "${if (e.isEmpty()) stringResource(R.string.files_no_ext) else e.uppercase(Locale.ROOT)} $n",
                                style = MaterialTheme.typography.labelSmall,
                            )
                        },
                    )
                }
            }
        }

        val q = query.trim().lowercase(Locale.ROOT)
        val shown = FileKinds.sort(
            inCategory.filter { e ->
                (ext == null || e.ext == ext) &&
                    (q.isEmpty() || e.name.lowercase(Locale.ROOT).contains(q) ||
                        sources[e.name]?.lowercase(Locale.ROOT)?.contains(q) == true)
            },
            sort, asc,
            name = { it.name }, size = { it.sizeBytes }, date = { it.addedMs },
        )

        if (shown.isEmpty()) {
            Text(
                stringResource(R.string.files_no_match),
                Modifier.fillMaxWidth().padding(24.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else if (grouped && category == null) {
            // الفئةُ عنواناً بترتيبِ الجدول، والترتيبُ المختارُ داخلَ كلٍّ منها
            shown.groupBy { it.category }.toSortedMap(compareBy { it.ordinal }).forEach { (c, list) ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(top = 6.dp),
                ) {
                    Icon(categoryIcon(c), null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                    Text("${stringResource(categoryLabel(c))}  ·  ${list.size}",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary)
                }
                list.forEach { FileRow(it, sources[it.name], onDelete = { pendingDelete = it }) }
            }
        } else {
            shown.forEach { FileRow(it, sources[it.name], onDelete = { pendingDelete = it }) }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Text(
                stringResource(R.string.files_older_hidden),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
    }
}

@Composable
private fun EmptyFiles() {
    Column(
        Modifier.fillMaxWidth().padding(vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(Icons.Filled.FolderOpen, null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(stringResource(R.string.files_empty), style = MaterialTheme.typography.titleSmall)
        Text(
            stringResource(R.string.files_empty_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun FileRow(entry: FileEntry, source: String?, onDelete: () -> Unit) {
    val context = LocalContext.current
    var menu by remember { mutableStateOf(false) }
    val copied = stringResource(R.string.files_link_copied)
    val noLink = stringResource(R.string.files_no_link)

    ElevatedCard(Modifier.fillMaxWidth()) {
        Row(
            Modifier.clickable { openFile(context, entry) }.padding(start = 12.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(categoryIcon(entry.category), null, tint = MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(entry.name, style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                // الحجمُ والتاريخُ بأرقامٍ لاتينيّةٍ في كلِّ لغة
                Text(
                    buildString {
                        append(sizeText(entry.sizeBytes))
                        append("  ·  ")
                        append(DATE.format(Date(entry.addedMs)))
                        if (entry.ext.isNotEmpty()) { append("  ·  "); append(entry.ext.uppercase(Locale.ROOT)) }
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, null) }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.files_open)) },
                        leadingIcon = { Icon(Icons.AutoMirrored.Filled.OpenInNew, null) },
                        onClick = { menu = false; openFile(context, entry) },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.files_share)) },
                        leadingIcon = { Icon(Icons.Filled.Share, null) },
                        onClick = { menu = false; shareFile(context, entry.uri, entry.mime) },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.files_copy_link)) },
                        leadingIcon = { Icon(Icons.Filled.Link, null) },
                        onClick = {
                            menu = false
                            if (source == null) {
                                Toast.makeText(context, noLink, Toast.LENGTH_SHORT).show()
                            } else {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText("GMD", source))
                                Toast.makeText(context, copied, Toast.LENGTH_SHORT).show()
                            }
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.gallery_delete)) },
                        leadingIcon = { Icon(Icons.Filled.Delete, null) },
                        onClick = { menu = false; onDelete() },
                    )
                }
            }
        }
    }
}

@Composable
private fun FileDoneCard(done: Progress.Done) {
    val context = LocalContext.current
    val uri = remember(done.uri) { Uri.parse(done.uri) }
    val mime = remember(done.displayName) { FileLibrary.mimeOf(done.displayName) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Filled.CheckCircle, null)
                Text(stringResource(R.string.notif_done), style = MaterialTheme.typography.titleSmall)
            }
            Text(done.displayName, style = MaterialTheme.typography.bodySmall)
            Text("${stringResource(R.string.save_to)}: ${done.relativePath}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { openUri(context, uri, mime) }) { Text(stringResource(R.string.files_open)) }
                TextButton(onClick = { shareFile(context, uri, mime) }) { Text(stringResource(R.string.files_share)) }
            }
        }
    }
}

/**
 * سببُ الفشلِ بلغةِ المستخدم. ما يرميه [com.gnutux.gmd.files.FileFetcher] نصوصٌ ثابتةٌ
 * يُعرَفُ كلٌّ منها؛ وما عداها — خطأُ نظامٍ غيرُ متوقَّع — يُعرَضُ كما هو تحتَ الرسالة.
 */
@Composable
private fun FileFailureCard(message: String, onRetry: () -> Unit) {
    val http = Regex("""^HTTP (\d{3})""").find(message)?.groupValues?.get(1)
    val friendly = when {
        http != null -> stringResource(R.string.err_http, http)
        message.contains("not enough free space") -> stringResource(R.string.err_no_space)
        message.contains("closed early") || message.contains("empty file") -> stringResource(R.string.err_incomplete)
        message.contains("unsupported") -> stringResource(R.string.err_bad_url)
        message.contains("resolve host", ignoreCase = true) || message.contains("timeout", ignoreCase = true) ||
            message.contains("timed out", ignoreCase = true) || message.contains("connect", ignoreCase = true) ||
            message.contains("reset", ignoreCase = true) -> stringResource(R.string.err_network)
        else -> null
    }
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Filled.ErrorOutline, null)
                Text(stringResource(R.string.notif_failed), style = MaterialTheme.typography.titleSmall)
            }
            friendly?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            // النصُّ الأصليُّ لاتينيٌّ دائماً، فيُعرَضُ من اليسارِ ولو كانت الواجهةُ عربيّة
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Text(message, style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.8f),
                    maxLines = 4, overflow = TextOverflow.Ellipsis)
            }
            TextButton(onClick = onRetry) { Text(stringResource(R.string.retry)) }
        }
    }
}

private fun openFile(context: Context, entry: FileEntry) = openUri(context, entry.uri, entry.mime)

private fun openUri(context: Context, uri: Uri, mime: String) {
    try {
        context.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    } catch (e: ActivityNotFoundException) {
        Toast.makeText(context, context.getString(R.string.files_open_failed), Toast.LENGTH_SHORT).show()
    } catch (e: SecurityException) {
        Toast.makeText(context, context.getString(R.string.gallery_no_player), Toast.LENGTH_SHORT).show()
    }
}

private fun shareFile(context: Context, uri: Uri, mime: String) {
    runCatching {
        context.startActivity(
            Intent.createChooser(
                Intent(Intent.ACTION_SEND)
                    .setType(mime)
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                null,
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}

private val DATE = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT)

private fun sizeText(bytes: Long): String = when {
    bytes >= 1L shl 30 -> String.format(Locale.ROOT, "%.2f GB", bytes / (1L shl 30).toDouble())
    bytes >= 1L shl 20 -> String.format(Locale.ROOT, "%.1f MB", bytes / (1L shl 20).toDouble())
    bytes >= 1L shl 10 -> String.format(Locale.ROOT, "%.0f KB", bytes / (1L shl 10).toDouble())
    else -> "$bytes B"
}

private fun sortLabel(s: FileSort) = when (s) {
    FileSort.DATE -> R.string.files_sort_date
    FileSort.SIZE -> R.string.files_sort_size
    FileSort.NAME -> R.string.files_sort_name
}

private fun categoryLabel(c: FileCategory) = when (c) {
    FileCategory.DOCUMENTS -> R.string.files_cat_documents
    FileCategory.ARCHIVES -> R.string.files_cat_archives
    FileCategory.IMAGES -> R.string.files_cat_images
    FileCategory.PACKAGES -> R.string.files_cat_packages
    FileCategory.MEDIA -> R.string.files_cat_media
    FileCategory.OTHER -> R.string.files_cat_other
}

private fun categoryIcon(c: FileCategory): ImageVector = when (c) {
    FileCategory.DOCUMENTS -> Icons.Filled.Description
    FileCategory.ARCHIVES -> Icons.Filled.FolderZip
    FileCategory.IMAGES -> Icons.Filled.Image
    FileCategory.PACKAGES -> Icons.Filled.Android
    FileCategory.MEDIA -> Icons.Filled.PlayCircle
    FileCategory.OTHER -> Icons.AutoMirrored.Filled.InsertDriveFile
}

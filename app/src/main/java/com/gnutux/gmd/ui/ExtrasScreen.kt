package com.gnutux.gmd.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.gnutux.gmd.R
import com.gnutux.gmd.download.Downloader
import com.gnutux.gmd.download.Downloader.Kind
import com.gnutux.gmd.download.DownloadService
import com.gnutux.gmd.download.Progress

private class Choice(val id: String, val icon: ImageVector, val label: Int, val desc: Int)

private val CHOICES = listOf(
    Choice("TEXT", Icons.Filled.Description, R.string.extra_text, R.string.extra_text_desc),
    Choice("LIST", Icons.Filled.PlaylistPlay, R.string.extra_list, R.string.extra_list_desc),
    Choice("SUBS", Icons.Filled.Subtitles, R.string.extra_subs, R.string.extra_subs_desc),
    Choice("COVER", Icons.Filled.Image, R.string.extra_cover, R.string.extra_cover_desc),
    Choice("COMPLETE", Icons.Filled.Inventory2, R.string.extra_complete, R.string.extra_complete_desc),
)

/** اسمُ الخيارِ كما يُعرَضُ في المهامّ. */
internal fun extraLabel(id: String): Int? = CHOICES.firstOrNull { it.id == id }?.label

/**
 * خياراتُ التنزيلِ الإضافيّة: ما يُؤخَذُ من الرابطِ غيرَ الفيديو والصوت، كنسخةِ الحاسوب.
 * والقائمةُ والقناةُ تُسلَّمانِ إلى قسمَي الفيديو والصوت: فيهما اختيارُ العناصرِ أصلاً.
 */
@Composable
fun ExtrasScreen(vm: GmdViewModel, progress: Progress, enabled: Boolean, onList: (url: String, audio: Boolean) -> Unit) {
    val context = LocalContext.current
    val url by vm.extraUrl.collectAsStateWithLifecycle()
    val choice by vm.extraChoice.collectAsStateWithLifecycle()
    val text by vm.text.collectAsStateWithLifecycle()
    val loading by vm.textLoading.collectAsStateWithLifecycle()
    val storageGate = rememberStorageGate()
    val running = progress is Progress.Running
    val badUrl = stringResource(R.string.err_bad_url)
    val queued = stringResource(R.string.queue_added)

    fun checked(action: () -> Unit) {
        if (Downloader.isSupportedUrl(url)) action()
        else Toast.makeText(context, badUrl, Toast.LENGTH_LONG).show()
    }
    fun start() = checked {
        storageGate {
            if (running) Toast.makeText(context, queued, Toast.LENGTH_SHORT).show()
            else DownloadService.reset(Kind.EXTRA)
            DownloadService.start(context, url.trim(), isAudio = false, choice = choice, isFile = true)
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedTextField(
            value = url,
            onValueChange = vm::setExtraUrl,
            label = { Text(stringResource(R.string.enter_url)) },
            singleLine = true,
            textStyle = centeredFieldStyle,
            modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            trailingIcon = {
                IconButton(onClick = {
                    val clip = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val pasted = clip.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
                    val link = pasted?.let { Regex("""https?://\S+""", RegexOption.IGNORE_CASE).find(it)?.value }
                    if (link != null) vm.setExtraUrl(link)
                    else if (!pasted.isNullOrBlank()) Toast.makeText(context, badUrl, Toast.LENGTH_SHORT).show()
                }) { Icon(Icons.Filled.ContentPaste, stringResource(R.string.paste_from_clip)) }
            },
        )

        CHOICES.forEach { c ->
            val on = c.id == choice
            OutlinedCard(
                onClick = { vm.extraChoice.value = c.id },
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.outlinedCardColors(containerColor =
                    if (on) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface),
                border = CardDefaults.outlinedCardBorder().let {
                    if (on) androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.primary) else it
                },
            ) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Icon(c.icon, null, tint = MaterialTheme.colorScheme.primary)
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(c.label), style = MaterialTheme.typography.titleSmall)
                        Text(stringResource(c.desc), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    RadioButton(selected = on, onClick = null)
                }
            }
        }

        when (choice) {
            "TEXT" -> {
                Button(onClick = { checked(vm::fetchText) }, enabled = enabled && url.isNotBlank() && !loading,
                    modifier = Modifier.fillMaxWidth()) {
                    if (loading) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(stringResource(R.string.extra_fetch))
                }
                text?.fold(
                    onSuccess = { MediaTextCard(it.title, it.description) },
                    onFailure = {
                        Text(it.message.orEmpty(), color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall)
                    },
                )
            }
            "LIST" -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { checked { onList(url.trim(), false) } }, enabled = url.isNotBlank(),
                    modifier = Modifier.weight(1f)) { Text(stringResource(R.string.extra_as_video)) }
                Button(onClick = { checked { onList(url.trim(), true) } }, enabled = url.isNotBlank(),
                    modifier = Modifier.weight(1f)) { Text(stringResource(R.string.extra_as_audio)) }
            }
            else -> {
                Button(onClick = ::start, enabled = enabled && url.isNotBlank(), modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(if (running) R.string.queue_add else R.string.download))
                }
                Text(stringResource(R.string.files_where, "Download/GMD"), style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        when (progress) {
            is Progress.Running -> {
                JobProgress(progress, showLine = false)
                OutlinedButton(onClick = { DownloadService.stop(context, Kind.EXTRA) }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.cancel))
                }
            }
            is Progress.Done -> FileDoneCard(progress)
            is Progress.Failed -> FileFailureCard(progress.message) { start() }
            Progress.Idle -> Unit
        }
    }
}

/** عنوانُ المقطعِ ونصُّ وصفِه، ولكلٍّ زرُّ نسخِه. */
@Composable
internal fun MediaTextCard(title: String, description: String) {
    // اتّجاهُ النصِّ من لغتِه هو لا من لغةِ الواجهة
    val style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Content)
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            CopyHeader(R.string.info_media_title, title)
            SelectionContainer { Text(title.ifBlank { "—" }, Modifier.fillMaxWidth(), style = style) }
            CopyHeader(R.string.text_description, description)
            if (description.isBlank()) Text(stringResource(R.string.text_none), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            else Box(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                SelectionContainer { Text(description, Modifier.fillMaxWidth(), style = style) }
            }
            if (title.isNotBlank() && description.isNotBlank()) {
                val context = LocalContext.current
                OutlinedButton(onClick = { copyText(context, "$title\n\n$description") }, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Filled.ContentCopy, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.text_copy_all))
                }
            }
        }
    }
}

@Composable
private fun CopyHeader(label: Int, text: String) {
    val context = LocalContext.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(label), Modifier.weight(1f), style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        TextButton(enabled = text.isNotBlank(), onClick = { copyText(context, text) }) {
            Icon(Icons.Filled.ContentCopy, null, Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.text_copy))
        }
    }
}

internal fun copyText(context: Context, text: String) {
    (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
        .setPrimaryClip(ClipData.newPlainText("GMD", text))
    Toast.makeText(context, context.getString(R.string.text_copied), Toast.LENGTH_SHORT).show()
}

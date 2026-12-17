package com.gnutux.gmd.ui

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.gnutux.gmd.R
import com.gnutux.gmd.media.Codec
import com.gnutux.gmd.media.TrimProgress
import com.gnutux.gmd.media.TrimService
import com.gnutux.gmd.media.Trimmer
import kotlinx.coroutines.launch

/**
 * تقليصُ حجمِ فيديو أو صوتٍ من الجهاز، بمستوىً أو بحجمٍ يكتبُه المستخدم — لمشاركتِه حيثُ
 * للحجمِ حدّ. والأصلُ لا يُمَسّ، والناتجُ MP4 يعملُ على كلِّ جهاز.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ShrinkScreen(vm: GmdViewModel, trim: TrimProgress, onOpenGallery: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val storageGate = rememberStorageGate()
    val source by vm.shrinkSource.collectAsStateWithLifecycle()
    val mine by TrimService.shrinking.collectAsStateWithLifecycle()
    var showLibrary by remember { mutableStateOf(false) }
    var level by rememberSaveable { mutableStateOf(Codec.Level.MEDIUM) }
    var bySize by rememberSaveable { mutableStateOf(false) }
    var mb by rememberSaveable { mutableStateOf("") }

    val busy = trim is TrimProgress.Copying || trim is TrimProgress.Cutting || trim is TrimProgress.Saving
    val progress = if (mine) trim else TrimProgress.Idle
    fun clear() { if (!busy) TrimService.reset() }

    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            runCatching {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            clear()
            vm.shrinkSource.value = Trimmer.describe(context, uri)
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        val src = source
        if (src == null) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.shrink_pick_title), style = MaterialTheme.typography.titleSmall)
                    Text(stringResource(R.string.shrink_hint), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Button(onClick = { showLibrary = true }, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Filled.PhotoLibrary, null)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.trim_from_gmd))
                    }
                    OutlinedButton(onClick = { pick.launch(arrayOf("video/*", "audio/*")) },
                        modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Filled.FolderOpen, null)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.trim_from_device))
                    }
                }
            }
        } else {
            SourceCard(src, enabled = !busy) { vm.shrinkSource.value = null; clear() }

            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(
                    Codec.Level.LIGHT to R.string.shrink_light,
                    Codec.Level.MEDIUM to R.string.shrink_medium,
                    Codec.Level.STRONG to R.string.shrink_strong,
                ).forEach { (l, label) ->
                    FilterChip(selected = !bySize && level == l, enabled = !busy,
                        onClick = { level = l; bySize = false },
                        label = { Text(stringResource(label)) })
                }
                FilterChip(selected = bySize, enabled = !busy, onClick = { bySize = true },
                    label = { Text(stringResource(R.string.shrink_by_size)) })
            }
            if (bySize) {
                OutlinedTextField(
                    value = mb, onValueChange = { v -> mb = v.filter { it in '0'..'9' }.take(5) },
                    label = { Text(stringResource(R.string.shrink_target)) },
                    suffix = { Text("MB") }, singleLine = true, enabled = !busy,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                Text(
                    stringResource(when (level) {
                        Codec.Level.LIGHT -> R.string.shrink_light_desc
                        Codec.Level.MEDIUM -> R.string.shrink_medium_desc
                        Codec.Level.STRONG -> R.string.shrink_strong_desc
                    }),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (busy && mine) {
                val percent = when (progress) {
                    is TrimProgress.Copying -> progress.percent
                    is TrimProgress.Cutting -> progress.percent
                    else -> 100f
                }
                if (percent > 0f) LinearProgressIndicator({ percent / 100f }, Modifier.fillMaxWidth())
                else LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(
                    when (progress) {
                        is TrimProgress.Copying -> stringResource(R.string.trim_copying, percent.toInt())
                        is TrimProgress.Cutting -> stringResource(R.string.shrink_running, percent.toInt())
                        else -> stringResource(R.string.trim_saving)
                    },
                    style = MaterialTheme.typography.labelMedium,
                )
                Text(stringResource(R.string.shrink_slow_note), style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedButton(onClick = { TrimService.stop(context) }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.cancel))
                }
            } else {
                val target = mb.toIntOrNull() ?: 0
                Button(
                    onClick = {
                        storageGate {
                            TrimService.reset()
                            TrimService.start(context, src, null,
                                Codec.Shrink(level, if (bySize) target else 0))
                        }
                    },
                    enabled = !busy && (!bySize || target > 0),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Filled.Compress, null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.shrink_action))
                }
                if (busy) Text(stringResource(R.string.shrink_wait_trim), style = MaterialTheme.typography.labelSmall)
            }
        }

        when (progress) {
            is TrimProgress.Done -> TrimDoneCard(progress, src?.isAudio ?: false, onOpenGallery,
                title = R.string.notif_shrink_done)
            is TrimProgress.Failed -> TrimFailedCard(progress.message, R.string.notif_shrink_failed)
            else -> Unit
        }
    }

    if (showLibrary) LibraryPicker(onDismiss = { showLibrary = false }) { entry ->
        showLibrary = false
        clear()
        vm.shrinkSource.value = Trimmer.Source(entry.uri, entry.name, entry.isAudio, entry.durationMs, entry.sizeBytes)
    }
}

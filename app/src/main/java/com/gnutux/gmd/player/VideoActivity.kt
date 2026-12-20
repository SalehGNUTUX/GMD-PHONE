package com.gnutux.gmd.player

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import android.widget.VideoView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.VolumeDown
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.gnutux.gmd.R
import com.gnutux.gmd.data.LocalePrefs
import com.gnutux.gmd.ui.GmdTheme
import com.gnutux.gmd.ui.clockOf
import kotlinx.coroutines.delay

/**
 * مشغّلُ الفيديو: تقديمٌ وترجيعٌ 10 ثوانٍ، وسابقٌ وتالٍ في القائمة، وإكمالُ المشاهدة.
 *
 * نشاطٌ مستقلٌّ لا شاشةٌ في [com.gnutux.gmd.MainActivity]: يملأُ الشاشةَ ويدورُ بدورانِ المقطع،
 * وكلاهما لا يُرادُ لبقيّةِ التطبيق. و`VideoView` من النظامِ فلا مكتبةَ تُضافُ للحزمة.
 * والمواضعُ في [PlaybackStore] مع مواضعِ الاستماع، ومستوى الصوتِ واحدٌ في المشغّلَين.
 */
class VideoActivity : ComponentActivity() {

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocalePrefs.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uris = intent.getStringArrayExtra(EXTRA_URIS).orEmpty()
        val titles = intent.getStringArrayExtra(EXTRA_TITLES).orEmpty()
        if (uris.isEmpty()) { finish(); return }
        volumeControlStream = AudioManager.STREAM_MUSIC      // أزرارُ الجهازِ للوسائطِ ولو لم يبدأ التشغيل
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
        val start = intent.getIntExtra(EXTRA_INDEX, 0).coerceIn(uris.indices)
        setContent {
            GmdTheme(true) {
                VideoScreen(
                    uris.indices.map { Track(uris[it], titles.getOrElse(it) { "" }, 0L) }, start,
                    onShape = { wide ->
                        requestedOrientation = if (wide) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                            else ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                    },
                    onOther = { openOutside(Uri.parse(it)) },
                    onClose = { finish() },
                )
            }
        }
    }

    private fun openOutside(uri: Uri) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, contentResolver.getType(uri) ?: "video/*")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, R.string.gallery_no_player, Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        private const val EXTRA_URIS = "uris"
        private const val EXTRA_TITLES = "titles"
        private const val EXTRA_INDEX = "index"
        /** معرضٌ بآلافِ المقاطعِ لا تسعُه نيّةٌ واحدة، فيُؤخَذُ ما حولَ المختار. */
        private const val AROUND = 100

        fun open(context: Context, queue: List<Track>, index: Int) {
            if (queue.isEmpty()) return
            val at = index.coerceIn(queue.indices)
            val from = (at - AROUND).coerceAtLeast(0)
            val part = queue.subList(from, (at + AROUND).coerceAtMost(queue.size))
            context.startActivity(
                Intent(context, VideoActivity::class.java)
                    .putExtra(EXTRA_URIS, part.map { it.uri }.toTypedArray())
                    .putExtra(EXTRA_TITLES, part.map { it.title }.toTypedArray())
                    .putExtra(EXTRA_INDEX, at - from)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }
}

private const val STEP_MS = 10_000L
private const val HIDE_MS = 3_500L

@Composable
private fun VideoScreen(
    queue: List<Track>, start: Int,
    onShape: (Boolean) -> Unit, onOther: (String) -> Unit, onClose: () -> Unit,
) {
    var index by rememberSaveable { mutableIntStateOf(start) }
    val track = queue[index]
    var view by remember { mutableStateOf<VideoView?>(null) }
    var media by remember { mutableStateOf<MediaPlayer?>(null) }
    var wanted by rememberSaveable { mutableStateOf(true) }     // أيريدُه صاحبُه يعمل؟
    var playing by remember { mutableStateOf(false) }
    var position by remember { mutableLongStateOf(0L) }
    var duration by remember { mutableLongStateOf(0L) }
    var resumedAt by remember { mutableLongStateOf(0L) }
    var failed by remember { mutableStateOf(false) }
    var controls by remember { mutableStateOf(true) }
    var touched by remember { mutableIntStateOf(0) }            // كلُّ تعاملٍ يُجدِّدُ مهلةَ الإخفاء
    var dragging by remember { mutableStateOf(false) }
    var dragTo by remember { mutableFloatStateOf(0f) }
    val context = androidx.compose.ui.platform.LocalContext.current

    var volume by remember { mutableFloatStateOf(PlaybackStore.loadVolume(context).first) }
    var muted by remember { mutableStateOf(PlaybackStore.loadVolume(context).second) }
    var volumeOpen by rememberSaveable { mutableStateOf(false) }

    fun touch() { controls = true; touched++ }
    /** لا يُكتَبُ صفرٌ فوقَ موضعٍ محفوظ: المقطعُ لم يبدأ بعد. */
    fun keep() { if (duration > 0 && position > 0) PlaybackStore.savePosition(context, track.uri, position) }
    fun applyVolume() { val v = if (muted) 0f else volume; runCatching { media?.setVolume(v, v) } }
    fun setVolume(value: Float, mute: Boolean) {
        volume = value.coerceIn(0f, 1f); muted = mute
        PlaybackStore.saveVolume(context, volume, mute)
        applyVolume(); volumeOpen = true; touch()
    }
    fun seek(to: Long) {
        val at = to.coerceIn(0L, if (duration > 0) duration else Long.MAX_VALUE)
        position = at
        runCatching {
            val m = media
            // الافتراضيُّ يقفزُ إلى إطارٍ مفتاحيٍّ قد يسبقُ الموضعَ بثوانٍ
            if (m != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) m.seekTo(at, MediaPlayer.SEEK_CLOSEST)
            else view?.seekTo(at.toInt())
        }
    }
    fun go(to: Int) {
        if (to !in queue.indices) return
        keep()
        index = to; wanted = true; touch()
    }
    fun toggle() {
        wanted = !playing
        if (playing) { view?.pause(); keep() } else view?.start()
        playing = wanted
        touch()
    }

    val prepared by rememberUpdatedState<(MediaPlayer) -> Unit> { mp ->
        media = mp
        duration = mp.duration.toLong().coerceAtLeast(0L)
        applyVolume()
        if (mp.videoWidth > 0) onShape(mp.videoWidth > mp.videoHeight)
        val at = PlaybackStore.positionOf(context, track.uri, duration)
        if (at > 0) { seek(at); resumedAt = at } else position = 0L
        if (wanted) view?.start()
        touch()
    }
    val ended by rememberUpdatedState {
        PlaybackStore.clearPosition(context, track.uri)
        position = 0L; playing = false
        if (index + 1 < queue.size) { index++; wanted = true } else { wanted = false; PlaybackStore.clearVideo(context) }
        touch()
    }

    LaunchedEffect(view, index) {
        val v = view ?: return@LaunchedEffect
        media = null; failed = false; duration = 0L; position = 0L; resumedAt = 0L
        v.setVideoURI(Uri.parse(track.uri))
        var lastSave = 0L
        while (true) {
            delay(300)
            playing = runCatching { v.isPlaying }.getOrDefault(false)
            if (playing && !dragging) {
                position = v.currentPosition.toLong()
                if (kotlin.math.abs(position - lastSave) >= 5_000L) { lastSave = position; keep() }
            }
        }
    }
    LaunchedEffect(touched, playing, dragging) {
        if (playing && !dragging) { delay(HIDE_MS); controls = false }
    }
    LaunchedEffect(resumedAt, playing) { if (resumedAt > 0 && playing) { delay(8_000); resumedAt = 0L } }

    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    val leaving by rememberUpdatedState {
        // ما بلغَ آخرَه لا يُعرَضُ إكمالُه
        if (duration > 0 && position > 0) { keep(); PlaybackStore.saveVideo(context, queue, index) }
        view?.pause(); playing = false
    }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_PAUSE) leaving() }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }

    // أزرارُ الزمنِ من اليسارِ في كلِّ لغة، كشريطِ المقطع
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            AndroidView(
                factory = { c ->
                    FrameLayout(c).apply {
                        val v = VideoView(c)
                        addView(v, FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER))
                        v.setOnPreparedListener { prepared(it) }
                        v.setOnCompletionListener { ended() }
                        v.setOnErrorListener { _, _, _ -> failed = true; PlaybackStore.clearVideo(c); controls = true; true }
                        view = v
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
            val tap by rememberUpdatedState { if (controls) controls = false else touch() }
            val jump by rememberUpdatedState { by: Long -> seek(position + by); touch() }
            // سحبةٌ إلى أعلى أو أسفلَ ترفعُ الصوتَ وتخفضُه، كما في مشغّلاتِ الهاتف
            val slide by rememberUpdatedState { by: Float -> setVolume((if (muted) 0f else volume) + by, false) }
            Box(Modifier.fillMaxSize().pointerInput(Unit) {
                detectVerticalDragGestures { change, dy -> change.consume(); slide(-dy / (size.height * 0.7f)) }
            }.pointerInput(Unit) {
                detectTapGestures(
                    onTap = { tap() },
                    onDoubleTap = { jump(if (it.x < size.width / 2) -STEP_MS else STEP_MS) },
                )
            })

            AnimatedVisibility(controls, Modifier.align(Alignment.TopCenter), enter = fadeIn(), exit = fadeOut()) {
                Row(
                    Modifier.fillMaxWidth()
                        .background(Brush.verticalGradient(listOf(Color(0xCC000000), Color.Transparent)))
                        .padding(start = 8.dp, end = 8.dp, top = 12.dp, bottom = 28.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Key(Icons.Filled.Close, R.string.player_stop) { onClose() }
                    Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                        Text(track.title, color = Color.White, style = MaterialTheme.typography.titleMedium,
                            maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.fillMaxWidth())
                        if (queue.size > 1) Text(stringResource(R.string.phase_item, index + 1, queue.size),
                            color = Color(0xCCFFFFFF), style = MaterialTheme.typography.labelMedium)
                    }
                    Key(volumeIcon(volume, muted), R.string.player_volume) { volumeOpen = !volumeOpen; touch() }
                    Key(Icons.AutoMirrored.Filled.OpenInNew, R.string.player_other_app) { onOther(track.uri) }
                }
            }

            if (failed) Column(Modifier.align(Alignment.Center).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(stringResource(R.string.player_video_failed), color = Color.White)
                TextButton(onClick = { onOther(track.uri) }) { Text(stringResource(R.string.player_other_app)) }
            }

            AnimatedVisibility(controls, Modifier.align(Alignment.BottomCenter), enter = fadeIn(), exit = fadeOut()) {
                Column(
                    Modifier.fillMaxWidth()
                        .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xCC000000))))
                        .padding(start = 16.dp, end = 16.dp, top = 28.dp, bottom = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    if (resumedAt > 0) Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.player_resumed, clockOf(resumedAt)), color = Color.White,
                            style = MaterialTheme.typography.labelLarge)
                        TextButton(onClick = { resumedAt = 0L; PlaybackStore.clearPosition(context, track.uri); seek(0L); touch() }) {
                            Text(stringResource(R.string.player_restart))
                        }
                    }
                    if (volumeOpen) Row(verticalAlignment = Alignment.CenterVertically) {
                        Key(volumeIcon(volume, muted), if (muted) R.string.player_unmute else R.string.player_mute) { setVolume(volume, !muted) }
                        val level = if (muted) 0f else volume
                        Slider(value = level, onValueChange = { setVolume(it, false) },
                            modifier = Modifier.weight(1f).padding(horizontal = 10.dp))
                        Text("${(level * 100).toInt()}%", color = Color.White, style = MaterialTheme.typography.labelMedium)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val at = if (dragging) dragTo.toLong() else position
                        Text(clockOf(at), color = Color.White, style = MaterialTheme.typography.labelMedium)
                        Slider(
                            value = at.toFloat().coerceIn(0f, duration.coerceAtLeast(1L).toFloat()),
                            valueRange = 0f..duration.coerceAtLeast(1L).toFloat(),
                            onValueChange = { dragging = true; dragTo = it },
                            onValueChangeFinished = { seek(dragTo.toLong()); dragging = false; touch() },
                            enabled = duration > 0,
                            modifier = Modifier.weight(1f).padding(horizontal = 10.dp),
                        )
                        Text(clockOf(duration), color = Color.White, style = MaterialTheme.typography.labelMedium)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (queue.size > 1) Key(Icons.Filled.SkipPrevious, R.string.player_previous, index > 0) { go(index - 1) }
                        Key(Icons.Filled.Replay10, R.string.player_back10) { seek(position - STEP_MS); touch() }
                        Key(if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                            if (playing) R.string.player_pause else R.string.player_play, big = true) { toggle() }
                        Key(Icons.Filled.Forward10, R.string.player_forward10) { seek(position + STEP_MS); touch() }
                        if (queue.size > 1) Key(Icons.Filled.SkipNext, R.string.player_next, index + 1 < queue.size) { go(index + 1) }
                    }
                }
            }
        }
    }
}

@Composable
private fun Key(icon: ImageVector, label: Int, enabled: Boolean = true, big: Boolean = false, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(if (big) 64.dp else 52.dp)) {
        Icon(icon, stringResource(label), Modifier.size(if (big) 46.dp else 32.dp),
            tint = if (enabled) Color.White else Color(0x55FFFFFF))
    }
}

private fun volumeIcon(volume: Float, muted: Boolean): ImageVector = when {
    muted || volume == 0f -> Icons.AutoMirrored.Filled.VolumeOff
    volume < 0.5f -> Icons.AutoMirrored.Filled.VolumeDown
    else -> Icons.AutoMirrored.Filled.VolumeUp
}

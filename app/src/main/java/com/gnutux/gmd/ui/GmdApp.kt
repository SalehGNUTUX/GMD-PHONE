package com.gnutux.gmd.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.gnutux.gmd.GmdApp as AppClass
import com.gnutux.gmd.R
import com.gnutux.gmd.ToolsState
import com.gnutux.gmd.download.AudioFormat
import com.gnutux.gmd.download.DownloadService
import com.gnutux.gmd.download.Downloader
import com.gnutux.gmd.download.Quality
import com.gnutux.gmd.download.VideoFormat
import com.gnutux.gmd.download.Progress
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.gnutux.gmd.data.LocalePrefs
import com.gnutux.gmd.data.Settings
import com.gnutux.gmd.data.ThemeMode
import com.gnutux.gmd.data.ThemePrefs
import com.gnutux.gmd.download.Extra
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.gnutux.gmd.history.HistoryEntry
import com.gnutux.gmd.media.MediaEntry
import com.gnutux.gmd.media.Trimmer
import com.gnutux.gmd.media.TrimService
import com.gnutux.gmd.player.PlayerService
import com.gnutux.gmd.player.Track

enum class Screen { Menu, Tasks, Video, Audio, Extras, Files, Trim, Shrink, Gallery, Player, History, Info, Settings }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GmdApp(vm: GmdViewModel, incomingUrl: String?, onUrlConsumed: () -> Unit) {
    val context = LocalContext.current
    var screen by rememberSaveable { mutableStateOf(Screen.Menu) }

    val tools by AppClass.instance.tools.collectAsStateWithLifecycle()
    // حالةُ كلِّ قسمٍ على حدة: تنزيلانِ قد يجريانِ معاً
    val progress by DownloadService.progress.collectAsStateWithLifecycle()
    val queued by DownloadService.queued.collectAsStateWithLifecycle()
    val trim by TrimService.progress.collectAsStateWithLifecycle()
    val player by PlayerService.state.collectAsStateWithLifecycle()
    val update by vm.update.collectAsStateWithLifecycle()
    // شكلُ بطاقاتِ القائمة: مربَّعاتٌ اثنانِ في الصفِّ افتراضاً، كنسخةِ الحاسوب
    val squareCards by vm.squareCards.collectAsStateWithLifecycle(initialValue = true)

    // رابطٌ وصل من ورقة المشاركة: يملأ الحقل ويقفز إلى شاشة الفيديو مباشرةً،
    // فالمستخدم شارك الرابط ليُنزّله لا ليعيد لصقه. ولا يُسأَلُ عنه yt-dlp حتّى
    // يطلبَ صاحبُه ذلك: أيُّ تطبيقٍ أو صفحةٍ تستطيعُ أن تُرسِلَ إلى GMD رابطاً
    LaunchedEffect(incomingUrl) {
        incomingUrl?.let {
            vm.video.setUrl(it, fromIntent = true)
            screen = Screen.Video
            onUrlConsumed()
        }
    }

    // عندَ كلِّ فتح — ولو كانَ التطبيقُ في الذاكرة — ثمّ دوريّاً ما دامَ ظاهراً
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner) {
        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) { vm.onOpen(); delay(Settings.CHECK_INTERVAL_MS) }
        }
    }
    val askUpdate by vm.askUpdate.collectAsStateWithLifecycle()
    if (askUpdate) UpdateDialog(vm, update)

    // ما كانَ يعملُ حينَ أُغلِقَ التطبيقُ يعودُ إلى شاشتِه: الخدمةُ تبقى حيّةً
    // بإشعارِها بينما تُهدَمُ الشاشةُ ونموذجُها، فكانَ المستخدمُ يعودُ إلى حقلٍ
    // فارغٍ وشريطٍ ساكنٍ والتنزيلُ يجري
    LaunchedEffect(Unit) { vm.restoreRunningJobs() }

    // وآخرُ ما استُمِعَ إليه يعودُ موقوفاً عندَ موضعِه، فنقرةٌ واحدةٌ تُكمِلُ ما بدأ
    LaunchedEffect(Unit) { PlayerService.restore(context) }

    val scope = rememberCoroutineScope()
    val goneLabel = stringResource(R.string.gallery_no_player)
    var confirmExit by remember { mutableStateOf(false) }

    // زرُّ الرجوع: يعودُ إلى القائمة من أيِّ شاشةٍ فرعيّة، ولا يخرجُ من التطبيقِ
    // إلّا من القائمةِ نفسِها وبعدَ تأكيد. وكان يخرجُ رأساً من أيِّ موضعٍ بلا سؤال،
    // فيُفقَد ما في الحقولِ بضغطةٍ واحدةٍ غيرِ مقصودة.
    BackHandler(enabled = screen != Screen.Menu) { screen = Screen.Menu }
    BackHandler(enabled = screen == Screen.Menu && !confirmExit) { confirmExit = true }

    // الصوتُ إلى المشغّلِ الداخليّ: صفٌّ من مجلَّدِ القائمةِ مرتَّباً، أو المقطعُ وحدَه
    val playEntry: (HistoryEntry) -> Unit = { entry ->
        scope.launch {
            val queue = vm.queueFor(entry)
            if (queue.isNotEmpty()) PlayerService.play(context, queue, 0)
            else Toast.makeText(context, goneLabel, Toast.LENGTH_SHORT).show()
        }
    }

    // إعادةُ المحاولةِ بالخياراتِ نفسِها: إغلاقُ بطاقةِ الخطأِ كان يُضيعُ الرابطَ وسببَ الفشلِ
    // معاً. وما يجري أو ينتظرُ لا يُعادُ: يُفتَحُ حيثُ يُرى. وإن كانَ القسمُ يعملُ بغيرِه ملأَ
    // الرابطُ الحقلَ ليُضافَ إلى الطابور، والجاري لا يُمَسّ
    val retry: (HistoryEntry) -> Unit = { entry ->
        val kind = when {
            entry.isFile -> if (Extra.of(entry.choice) != null) Downloader.Kind.EXTRA else Downloader.Kind.FILE
            entry.isAudio -> Downloader.Kind.AUDIO
            else -> Downloader.Kind.VIDEO
        }
        if (entry.active) screen = Screen.Tasks
        else {
            if (progress[kind] !is Progress.Running) DownloadService.reset(kind)
            if (kind == Downloader.Kind.EXTRA) {
                vm.setExtraUrl(entry.url)
                vm.extraChoice.value = entry.choice
                screen = Screen.Extras
            } else if (entry.isFile) {
                vm.fileUrl.value = entry.url
                screen = Screen.Files
            } else {
                val st = vm.section(entry.isAudio)
                st.setUrl(entry.url)
                st.setSection(entry.sectionStart, entry.sectionEnd)
                if (entry.isAudio) runCatching { st.audioFormat.value = AudioFormat.valueOf(entry.choice) }
                else runCatching { st.quality.value = Quality.valueOf(entry.choice) }
                entry.container?.let { c -> runCatching { st.videoFormat.value = VideoFormat.valueOf(c) } }
                screen = if (entry.isAudio) Screen.Audio else Screen.Video
            }
        }
    }

    if (confirmExit) {
        val activity = LocalContext.current as? Activity
        AlertDialog(
            onDismissRequest = { confirmExit = false },
            title = { Text(stringResource(R.string.exit_title)) },
            text = { Text(stringResource(R.string.exit_message)) },
            confirmButton = {
                TextButton(onClick = { confirmExit = false; activity?.finish() }) {
                    Text(stringResource(R.string.exit_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmExit = false }) {
                    Text(stringResource(R.string.exit_stay))
                }
            },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        when (screen) {
                            Screen.Menu -> stringResource(R.string.app_title)
                            Screen.Video -> stringResource(R.string.video_title)
                            Screen.Audio -> stringResource(R.string.audio_title)
                            Screen.Extras -> stringResource(R.string.menu_extra)
                            Screen.Files -> stringResource(R.string.files_title)
                            Screen.Trim -> stringResource(R.string.trim_title)
                            Screen.Shrink -> stringResource(R.string.shrink_title)
                            Screen.Tasks -> stringResource(R.string.tasks_title)
                            Screen.Gallery -> stringResource(R.string.gallery_title)
                            Screen.Player -> stringResource(R.string.player_title)
                            Screen.History -> stringResource(R.string.history_title)
                            Screen.Info -> stringResource(R.string.info_title)
                            Screen.Settings -> stringResource(R.string.settings_title)
                        },
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    if (screen != Screen.Menu) {
                        IconButton(onClick = { screen = Screen.Menu }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                        }
                    }
                },
                actions = { TopActions() },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                ),
            )
        },
        // المشغّلُ يبقى ظاهراً في كلِّ شاشةٍ ما دامَ فيه مقطع: الاستماعُ لا يُلغي
        // التصفُّحَ ولا التنزيل
        bottomBar = {
            val bar = player.current != null && screen != Screen.Player
            Column(if (bar) Modifier else Modifier.navigationBarsPadding()) {
                UndoDismiss()
                if (bar) PlayerBar(player) { screen = Screen.Player }
            }
        },
    ) { padding ->
        // لكلِّ قسمٍ تمريرُه فيُفتَحُ من أعلاه، وكانَ واحداً لها كلِّها فتُفتَحُ الإعداداتُ من منتصفِها
        // لمن نزلَ في القائمة. والقائمةُ وحدَها تعودُ إلى حيثُ تُرِكَت
        val menuScroll = rememberScrollState()
        val sectionScroll = key(screen) { rememberScrollState() }
        Column(
            Modifier.padding(padding).fillMaxSize().verticalScroll(if (screen == Screen.Menu) menuScroll else sectionScroll)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ToolsBanner(tools)

            AnimatedVisibility(update is UpdatePhase.Available && screen != Screen.Settings) {
                val info = (update as? UpdatePhase.Available)?.info
                if (info != null) {
                    ElevatedCard(Modifier.fillMaxWidth()) {
                        Row(
                            Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(Icons.Filled.SystemUpdateAlt, null, tint = MaterialTheme.colorScheme.primary)
                            Text(
                                stringResource(R.string.update_banner, info.version),
                                Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
                            )
                            TextButton(onClick = vm::showUpdate) {
                                Text(stringResource(R.string.update_now))
                            }
                        }
                    }
                }
            }

            when (screen) {
                Screen.Menu -> MenuScreen(
                    onPick = { screen = it },
                    running = progress.values.count { it is Progress.Running },
                    waiting = queued.size,
                    nowPlaying = player.current?.title?.takeIf { it.isNotBlank() },
                    square = squareCards,
                    onToggleShape = { vm.setSquareCards(!squareCards) },
                )
                Screen.Video -> DownloadScreen(
                    vm, progress[Downloader.Kind.VIDEO] ?: Progress.Idle,
                    isAudio = false, enabled = tools is ToolsState.Ready,
                    onOpenGallery = { screen = Screen.Gallery },
                )
                Screen.Audio -> DownloadScreen(
                    vm, progress[Downloader.Kind.AUDIO] ?: Progress.Idle,
                    isAudio = true, enabled = tools is ToolsState.Ready,
                    onOpenGallery = { screen = Screen.Gallery },
                )
                Screen.Extras -> ExtrasScreen(
                    vm, progress[Downloader.Kind.EXTRA] ?: Progress.Idle, enabled = tools is ToolsState.Ready,
                    onList = { url, audio ->
                        vm.section(audio).setUrl(url)
                        screen = if (audio) Screen.Audio else Screen.Video
                    },
                )
                // لا يُشترَطُ جاهزيّةُ الأدوات: الرابطُ المباشرُ لا يمرُّ بـyt-dlp
                Screen.Files -> FilesScreen(vm, progress[Downloader.Kind.FILE] ?: Progress.Idle)
                Screen.Trim -> TrimScreen(vm, trim, onOpenGallery = { screen = Screen.Gallery })
                Screen.Player -> PlayerScreen(player,
                    onOpenGallery = { screen = Screen.Gallery })
                Screen.Gallery -> GalleryScreen(
                    onPlay = { queue: List<MediaEntry>, index: Int ->
                        PlayerService.play(
                            context,
                            queue.map { Track(it.uri.toString(), it.name, it.durationMs) },
                            index,
                        )
                    },
                    onTrim = { entry: MediaEntry ->
                    // القصُّ من المعرضِ يبدأُ بالمادّةِ في اليد، فلا يُسأَلُ المستخدمُ
                    // عن ملفٍّ اختارَه لتوّه
                    // وتقليصٌ يجري لا تُمحى حالتُه من تحتِ شاشتِه
                    if (!TrimService.busy) TrimService.reset()
                    vm.setTrimSource(
                        Trimmer.Source(
                            uri = entry.uri,
                            displayName = entry.name,
                            isAudio = entry.isAudio,
                            durationMs = entry.durationMs,
                            sizeBytes = entry.sizeBytes,
                        )
                    )
                    screen = Screen.Trim
                })
                Screen.History -> HistoryScreen(
                    onPlay = playEntry,
                    onRetry = retry,
                )
                Screen.Tasks -> TasksScreen(onRetry = retry, onPlay = playEntry,
                    onOpenGallery = { screen = Screen.Gallery })
                Screen.Shrink -> ShrinkScreen(vm, trim, onOpenGallery = { screen = Screen.Gallery })
                Screen.Info -> InfoScreen(vm, enabled = tools is ToolsState.Ready)
                Screen.Settings -> SettingsScreen(vm)
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

/** اللغةُ والسمةُ بنقرةٍ من أيِّ شاشة. */
@Composable
private fun TopActions() {
    val context = LocalContext.current
    val mode by ThemePrefs.mode(context).collectAsStateWithLifecycle()
    val label = stringResource(themeLabel(mode))
    IconButton(onClick = {
        ThemePrefs.set(context, ThemeMode.entries[(mode.ordinal + 1) % ThemeMode.entries.size])
    }) {
        Icon(
            when (mode) {
                ThemeMode.SYSTEM -> Icons.Filled.BrightnessAuto
                ThemeMode.LIGHT -> Icons.Filled.LightMode
                ThemeMode.DARK -> Icons.Filled.DarkMode
            }, "${stringResource(R.string.theme_title)}: $label",
        )
    }
    // الزرُّ يعرضُ اللغةَ التي ينقلُ إليها
    val arabic = context.resources.configuration.locales[0].language == "ar"
    TextButton(onClick = {
        LocalePrefs.set(context, if (arabic) "en" else "ar")
        (context as? Activity)?.recreate()
    }) { Text(if (arabic) "EN" else "ع", style = MaterialTheme.typography.titleMedium) }
}

internal fun themeLabel(mode: ThemeMode) = when (mode) {
    ThemeMode.SYSTEM -> R.string.theme_system
    ThemeMode.LIGHT -> R.string.theme_light
    ThemeMode.DARK -> R.string.theme_dark
}

@Composable
private fun ToolsBanner(tools: ToolsState) {
    val context = LocalContext.current
    val copiedLabel = stringResource(R.string.error_copied)
    when (tools) {
        is ToolsState.Preparing -> Card(Modifier.fillMaxWidth()) {
            Row(
                Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                Text(stringResource(R.string.init_tools), style = MaterialTheme.typography.bodyMedium)
            }
        }
        is ToolsState.Failed -> Card(
            Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
        ) {
            Column(Modifier.padding(14.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(Icons.Filled.WarningAmber, null)
                    Text(
                        stringResource(R.string.init_failed),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                }
                // نصُّ الاستثناء كاملاً: بلا جهازٍ متّصلٍ بـlogcat هذه هي الطريقة
                // الوحيدة ليصل الخطأُ من جهاز المستخدم إلى المطوِّر.
                Text(
                    tools.message,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 6.dp),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { AppClass.instance.retryTools() }) {
                        Text(stringResource(R.string.retry))
                    }
                    TextButton(onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("GMD", tools.message))
                        Toast.makeText(context, copiedLabel, Toast.LENGTH_SHORT).show()
                    }) {
                        Text(stringResource(R.string.copy_error))
                    }
                }
            }
        }
        ToolsState.Ready -> Unit
    }
}

@Composable
private fun MenuScreen(
    onPick: (Screen) -> Unit,
    running: Int = 0,
    waiting: Int = 0,
    nowPlaying: String? = null,
    square: Boolean = true,
    onToggleShape: () -> Unit = {},
) {
    // البطاقاتُ والأيقوناتُ والألوانُ كنسخةِ الحاسوب، فيستوي وجهُ البرنامجِ على
    // الجهازَين: لكلِّ قسمٍ أيقونتُه في مربَّعٍ ملوَّنٍ ووصفٌ تحتَ اسمِه.
    data class Item(
        val screen: Screen,
        val icon: ImageVector,
        val label: Int,
        val desc: Int,
        val tint: Color,
    )
    // ثلاثُ مجموعاتٍ بحسبِ ما يقصدُه المستخدم، كنسخةِ الحاسوب: أن يُنزِّل، أو أن
    // يصلَ إلى ما نزّلَه، أو أن يعملَ في ملفٍّ أو يضبطَ البرنامج. وكانت ثمانيَ بطاقاتٍ
    // في شبكةٍ واحدةٍ لا يُعرَفُ أين يقعُ منها ما يُطلَب.
    // و«رابط مباشر» و«ملفّاتي» بابانِ إلى قسمٍ واحد: من يحملُ رابطاً يبحثُ عنه في
    // التنزيل، ومن يبحثُ عن ملفٍّ نزلَ يبحثُ عنه في مكتبتِه.
    data class Group(val title: Int, val items: List<Item>)
    val groups = listOf(
        Group(R.string.menu_group_download, listOf(
            Item(Screen.Files, Icons.Filled.Link, R.string.menu_direct, R.string.desc_direct,
                Color(0xFF2563EB)),
            Item(Screen.Video, Icons.Filled.LocalMovies, R.string.menu_video, R.string.desc_video,
                Color(0xFFDC2626)),
            Item(Screen.Audio, Icons.Filled.MusicNote, R.string.menu_audio, R.string.desc_audio,
                Color(0xFFEA580C)),
            Item(Screen.Extras, Icons.Filled.Bolt, R.string.menu_extra, R.string.desc_extra,
                Color(0xFFD97706)),
        )),
        Group(R.string.menu_group_library, listOf(
            Item(Screen.Gallery, Icons.Filled.VideoLibrary, R.string.menu_gallery, R.string.desc_gallery,
                Color(0xFF0D9488)),
            Item(Screen.Files, Icons.Filled.FolderOpen, R.string.menu_files, R.string.desc_files,
                Color(0xFF4F46E5)),
            // المشغّلُ بابٌ في القائمةِ لا شاشةٌ خلفَ شريطٍ سفليّ: كانَ لا يُبلَغُ إلّا
            // بتشغيلِ مقطعٍ من المعرضِ ثمّ النقرِ على الشريط، فمن أغلقَه لم يجد طريقاً
            // إلى ما كانَ يسمعُه
            Item(Screen.Player, Icons.Filled.GraphicEq, R.string.player_title, R.string.desc_player,
                Color(0xFFC026D3)),
            Item(Screen.History, Icons.Filled.History, R.string.menu_history, R.string.desc_history,
                Color(0xFF7C3AED)),
        )),
        Group(R.string.menu_group_tools, listOf(
            Item(Screen.Trim, Icons.Filled.ContentCut, R.string.menu_trim, R.string.desc_trim,
                Color(0xFF059669)),
            Item(Screen.Shrink, Icons.Filled.Compress, R.string.shrink_title, R.string.desc_shrink,
                Color(0xFFCA8A04)),
            Item(Screen.Info, Icons.Filled.Info, R.string.menu_info, R.string.desc_info,
                Color(0xFF0284C7)),
            Item(Screen.Settings, Icons.Filled.Settings, R.string.menu_settings, R.string.desc_settings,
                Color(0xFF52525B)),
        )),
    )

    /** مربَّعُ الأيقونةِ الملوَّن، مشترَكٌ بينَ الشكلَين. */
    @Composable
    fun IconTile(item: Item, size: Int) {
        Box(
            Modifier.size(size.dp).clip(RoundedCornerShape(12.dp))
                .background(
                    Brush.linearGradient(
                        listOf(item.tint, item.tint.copy(alpha = 0.75f))
                    )
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(item.icon, null, tint = Color.White,
                modifier = Modifier.size((size * 0.55f).dp))
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.welcome),
                Modifier.weight(1f),
                style = MaterialTheme.typography.headlineSmall,
            )
            // تبديلُ الشكل: مربَّعانِ في الصفِّ أو مستطيلٌ في عمود
            IconButton(onClick = onToggleShape) {
                Icon(
                    if (square) Icons.Filled.ViewAgenda else Icons.Filled.GridView,
                    stringResource(if (square) R.string.cards_list else R.string.cards_square),
                )
            }
        }
        Text(
            stringResource(R.string.share_hint),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(4.dp))

        // المهامُّ فوقَ المجموعاتِ لا فيها: ما يجري الآنَ أوّلُ ما يُسأَلُ عنه
        ElevatedCard(onClick = { onPick(Screen.Tasks) }, modifier = Modifier.fillMaxWidth()) {
            Row(
                Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                IconTile(Item(Screen.Tasks, Icons.Filled.Checklist, R.string.tasks_title,
                    R.string.desc_tasks, Color(0xFFB91C1C)), 40)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(stringResource(R.string.tasks_title), style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (running + waiting > 0) stringResource(R.string.tasks_summary, running, waiting)
                        else stringResource(R.string.desc_tasks),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (running > 0) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            }
        }

        groups.forEach { group ->
            val items = group.items
            // عنوانُ المجموعةِ وخطٌّ يمتدُّ بعدَه، كما في نسخةِ الحاسوب
            Row(
                Modifier.fillMaxWidth().padding(top = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    stringResource(group.title),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                HorizontalDivider(Modifier.weight(1f))
            }
            if (square) {
                // مربَّعانِ في كلِّ صفّ. والصفوفُ مبنيّةٌ باليدِ لا بشبكةٍ كسولة: الشاشةُ
                // داخلَ تمريرٍ واحدٍ في القشرة، وارتفاعُ الشبكةِ غيرُ محدودٍ فيه فينهارُ
                // قياسُها.
                items.chunked(2).forEach { pair ->
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        pair.forEach { item ->
                            ElevatedCard(
                                onClick = { onPick(item.screen) },
                                modifier = Modifier.weight(1f).aspectRatio(1f),
                            ) {
                                Column(
                                    Modifier.fillMaxSize().padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    IconTile(item, 44)
                                    Spacer(Modifier.weight(1f))
                                    Text(
                                        stringResource(item.label),
                                        style = MaterialTheme.typography.titleSmall,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        if (item.screen == Screen.Player && nowPlaying != null)
                                            nowPlaying else stringResource(item.desc),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2, overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                        // صفٌّ فيه عنصرٌ واحد: يبقى المربَّعُ مربَّعاً ولا يمتدُّ عرضَ الشاشة
                        if (pair.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
            } else {
                items.forEach { item ->
                    ElevatedCard(onClick = { onPick(item.screen) }, modifier = Modifier.fillMaxWidth()) {
                        Row(
                            Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            IconTile(item, 40)
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(stringResource(item.label),
                                    style = MaterialTheme.typography.titleMedium)
                                Text(
                                    if (item.screen == Screen.Player && nowPlaying != null)
                                        nowPlaying else stringResource(item.desc),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

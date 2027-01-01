@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package app.nasaqdeck.android.ui.screens

import android.Manifest
import android.app.Activity
import android.content.ContentUris
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.AudioAttributes as Media3AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import app.nasaqdeck.android.data.NasaqStorage
import app.nasaqdeck.android.data.ResumeCheckpoint
import app.nasaqdeck.android.diagnostics.TempDiagnosticsInspector
import app.nasaqdeck.android.service.LockHelper
import app.nasaqdeck.android.ui.theme.*
import coil.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

data class MediaEntry(
    val uri: Uri,
    val title: String,
    val isVideo: Boolean,
    val durationMs: Long = 0L,
    val sizeBytes: Long = 0L,
    val folder: String = ""
)

private const val PREF_PRIVATE_VAULT = "nasaq_private_vault_v1"
private const val KEY_VAULT_PIN = "vault_pin"

private val SPEED_OPTIONS = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f, 3.0f)

@Composable
fun MediaGalleryScreen(initialVideoUri: String? = null, initialPositionMs: Long = 0L) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val audioManager = remember { context.getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    val vaultPrefs = remember { context.getSharedPreferences(PREF_PRIVATE_VAULT, Context.MODE_PRIVATE) }

    var mode by remember { mutableStateOf("video") } // "video", "gallery", "private"
    var selectedVideoUri by remember { mutableStateOf(initialVideoUri?.let { Uri.parse(it) }) }
    var selectedVideoTitle by remember { mutableStateOf("") }
    var externalSubtitleUri by remember { mutableStateOf<Uri?>(null) }
    var externalSubtitleName by remember { mutableStateOf("") }
    var selectedPhotoUri by remember { mutableStateOf<Uri?>(null) }

    var sleepSecondsRemaining by remember { mutableIntStateOf(0) }
    var sleepTimerActive by remember { mutableStateOf(false) }
    var lockResultMessage by remember { mutableStateOf<String?>(null) }
    var customMinutesText by remember { mutableStateOf("30") }
    var mediaItems by remember { mutableStateOf<List<MediaEntry>>(emptyList()) }
    var videoSearchQuery by remember { mutableStateOf("") }

    // MX Player style controls
    var isFullscreen by remember { mutableStateOf(false) }
    var resizeMode by remember { mutableIntStateOf(AspectRatioFrameLayout.RESIZE_MODE_FIT) }
    var controlsLocked by remember { mutableStateOf(false) }
    var landscapeLocked by remember { mutableStateOf(true) }
    var desktopWideMode by remember { mutableStateOf(false) }
    var playbackSpeed by remember { mutableFloatStateOf(1.0f) }
    var isMuted by remember { mutableStateOf(false) }
    var nightModeEnabled by remember { mutableStateOf(false) }
    var keepPlayingInBackground by remember { mutableStateOf(true) }
    var seekToastText by remember { mutableStateOf<String?>(null) }
    var playerErrorText by remember { mutableStateOf<String?>(null) }

    // Track selector dialog state
    var showTracksDialog by remember { mutableStateOf(false) }
    var showSpeedDialog by remember { mutableStateOf(false) }
    var currentTracks by remember { mutableStateOf<Tracks>(Tracks.EMPTY) }

    // Delete confirmation
    var deleteCandidate by remember { mutableStateOf<MediaEntry?>(null) }

    // Private PIN-locked folder state
    var savedPin by remember { mutableStateOf(vaultPrefs.getString(KEY_VAULT_PIN, "") ?: "") }
    var vaultUnlocked by remember { mutableStateOf(false) }
    var pinInput by remember { mutableStateOf("") }
    var pinConfirmInput by remember { mutableStateOf("") }
    var pinError by remember { mutableStateOf<String?>(null) }
    var privateVideos by remember { mutableStateOf<List<File>>(emptyList()) }
    var importingPrivate by remember { mutableStateOf(false) }

    fun refreshPrivateVideos() {
        privateVideos = getPrivateVideosDir(context).listFiles()
            ?.filter { it.isFile }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
    }

    LaunchedEffect(Unit) {
        refreshPrivateVideos()
    }

    val requiredPermissions = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_IMAGES)
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }

    var hasMediaPerm by remember {
        mutableStateOf(
            requiredPermissions.all {
                ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
            }
        )
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        hasMediaPerm = grants.values.all { it }
        if (hasMediaPerm) {
            scope.launch { mediaItems = withContext(Dispatchers.IO) { queryDeviceMedia(context) } }
        }
    }

    val videoPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            val title = queryUriDisplayName(context, uri)
            selectedVideoUri = uri
            selectedVideoTitle = title
            externalSubtitleUri = null
            externalSubtitleName = ""
            playerErrorText = null
            mode = "video"
            NasaqStorage.saveCheckpoint(
                context,
                ResumeCheckpoint("video", title, uri.toString(), 0L)
            )
            TempDiagnosticsInspector.log("MEDIA", "Selected video: $title")
        }
    }

    val subtitlePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            externalSubtitleUri = uri
            externalSubtitleName = queryUriDisplayName(context, uri)
            seekToastText = "تم تحميل الترجمة: $externalSubtitleName"
        }
    }

    val privateVideoImporter = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            importingPrivate = true
            scope.launch {
                val copied = withContext(Dispatchers.IO) {
                    runCatching {
                        val safeName = queryUriDisplayName(context, uri).replace(Regex("[^a-zA-Z0-9._\\u0600-\\u06FF-]"), "_")
                        val dest = File(getPrivateVideosDir(context), "${System.currentTimeMillis()}_$safeName")
                        context.contentResolver.openInputStream(uri)?.use { inp ->
                            dest.outputStream().use { out -> inp.copyTo(out, 64 * 1024) }
                        }
                        dest
                    }.getOrNull()
                }
                importingPrivate = false
                if (copied != null) {
                    refreshPrivateVideos()
                    seekToastText = "تم حفظ الفيديو في المجلد الخاص المشفّر ✓"
                } else {
                    seekToastText = "تعذر استيراد الفيديو للمجلد الخاص"
                }
            }
        }
    }

    val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            selectedPhotoUri = uri
            mode = "gallery"
        }
    }

    LaunchedEffect(hasMediaPerm) {
        if (hasMediaPerm) {
            mediaItems = withContext(Dispatchers.IO) { queryDeviceMedia(context) }
        }
    }

    // Hardware-accelerated ExoPlayer with codec extension preference & proper audio focus
    val exoPlayer = remember {
        val renderersFactory = DefaultRenderersFactory(context).apply {
            setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
        }
        val audioAttrs = Media3AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
        ExoPlayer.Builder(context, renderersFactory)
            .setAudioAttributes(audioAttrs, true)
            .setHandleAudioBecomingNoisy(true)
            .build()
    }

    DisposableEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onTracksChanged(tracks: Tracks) {
                currentTracks = tracks
            }

            override fun onPlayerError(error: PlaybackException) {
                playerErrorText = "تعذر تشغيل هذه الصيغة على الجهاز (${error.errorCodeName}). جرّب ملفاً آخر."
                TempDiagnosticsInspector.logError("EXOPLAYER", "Playback error: ${error.errorCodeName}", error)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) playerErrorText = null
            }
        }
        exoPlayer.addListener(listener)
        onDispose {
            exoPlayer.removeListener(listener)
        }
    }

    // Respect background audio toggle on lifecycle stop
    DisposableEffect(lifecycleOwner, keepPlayingInBackground) {
        val obs = LifecycleEventObserver { _, ev ->
            if (ev == Lifecycle.Event.ON_STOP && !keepPlayingInBackground && !isFullscreen) {
                exoPlayer.pause()
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    DisposableEffect(Unit) {
        onDispose {
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            selectedVideoUri?.let { uri ->
                NasaqStorage.saveCheckpoint(
                    context,
                    ResumeCheckpoint(
                        type = "video",
                        title = selectedVideoTitle.ifBlank { uri.lastPathSegment ?: "آخر فيديو" },
                        uriString = uri.toString(),
                        positionMs = exoPlayer.currentPosition
                    )
                )
            }
            exoPlayer.release()
        }
    }

    // Periodically save per-video playback position for reliable resume from last point
    val videoPosPrefs = remember { context.getSharedPreferences("nasaq_video_resume_v1", Context.MODE_PRIVATE) }
    LaunchedEffect(selectedVideoUri) {
        val uri = selectedVideoUri ?: return@LaunchedEffect
        val key = "pos_" + uri.toString().hashCode()
        while (true) {
            delay(3500L)
            val pos = exoPlayer.currentPosition
            val dur = exoPlayer.duration
            if (pos > 2000L && (dur <= 0L || pos < dur - 3000L)) {
                videoPosPrefs.edit().putLong(key, pos).apply()
            } else if (dur > 0L && pos >= dur - 3000L) {
                videoPosPrefs.edit().remove(key).apply()
            }
        }
    }

    LaunchedEffect(selectedVideoUri, externalSubtitleUri) {
        selectedVideoUri?.let { uri ->
            runCatching {
                val savedPos = videoPosPrefs.getLong("pos_" + uri.toString().hashCode(), 0L)
                val resumePos = when {
                    externalSubtitleUri != null -> exoPlayer.currentPosition.coerceAtLeast(0L)
                    initialPositionMs > 0L && uri.toString() == initialVideoUri -> initialPositionMs
                    savedPos > 2000L -> savedPos
                    else -> 0L
                }

                val builder = MediaItem.Builder().setUri(uri)
                externalSubtitleUri?.let { subUri ->
                    val mime = guessSubtitleMimeType(externalSubtitleName.ifBlank { subUri.toString() })
                    val subCfg = MediaItem.SubtitleConfiguration.Builder(subUri)
                        .setMimeType(mime)
                        .setLanguage("ar")
                        .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                        .build()
                    builder.setSubtitleConfigurations(listOf(subCfg))
                }
                exoPlayer.setMediaItem(builder.build())
                exoPlayer.prepare()
                if (resumePos > 0L) {
                    exoPlayer.seekTo(resumePos)
                    val m = (resumePos / 60000L).toInt()
                    val s = ((resumePos / 1000L) % 60L).toInt()
                    seekToastText = "تم الاستئناف من %02d:%02d".format(m, s)
                }
                exoPlayer.setPlaybackSpeed(playbackSpeed)
                exoPlayer.volume = if (isMuted) 0f else 1f
                exoPlayer.playWhenReady = true
            }.onFailure { err ->
                TempDiagnosticsInspector.logError("EXOPLAYER", "Failed loading video URI", err)
            }
        }
    }

    LaunchedEffect(playbackSpeed) {
        exoPlayer.setPlaybackSpeed(playbackSpeed)
    }

    LaunchedEffect(isMuted) {
        exoPlayer.volume = if (isMuted) 0f else 1f
    }

    LaunchedEffect(seekToastText) {
        if (seekToastText != null) {
            delay(1100L)
            seekToastText = null
        }
    }

    // Countdown sleep lock timer
    LaunchedEffect(sleepTimerActive, sleepSecondsRemaining) {
        if (sleepTimerActive && sleepSecondsRemaining > 0) {
            delay(1000L)
            sleepSecondsRemaining -= 1
            if (sleepSecondsRemaining == 0) {
                sleepTimerActive = false
                isFullscreen = false
                exoPlayer.pause()
                val locked = LockHelper.lockPhoneNow(context)
                lockResultMessage = if (locked) {
                    "انتهى مؤقت المشاهدة: تم إيقاف الفيديو وقفل الهاتف تلقائياً."
                } else {
                    "انتهى المؤقت وتم إيقاف الفيديو. فعّل إذن القفل التلقائي لإغلاق الشاشة في المرات القادمة."
                }
            }
        }
    }

    // Delete confirmation dialog
    deleteCandidate?.let { candidate ->
        AlertDialog(
            onDismissRequest = { deleteCandidate = null },
            title = { Text("حذف الفيديو") },
            text = { Text("هل تريد حذف «${candidate.title}» من الجهاز؟") },
            confirmButton = {
                TextButton(
                    onClick = {
                        deleteCandidate = null
                        val deleted = runCatching {
                            context.contentResolver.delete(candidate.uri, null, null) > 0
                        }.getOrDefault(false)
                        if (deleted) {
                            mediaItems = mediaItems.filterNot { it.uri == candidate.uri }
                            if (selectedVideoUri == candidate.uri) {
                                exoPlayer.stop()
                                selectedVideoUri = null
                            }
                            seekToastText = "تم حذف الفيديو بنجاح"
                        } else {
                            seekToastText = "يتطلب النظام حذف هذا الملف من مدير الملفات"
                        }
                    }
                ) {
                    Text("حذف", color = Color(0xFFF87171))
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteCandidate = null }) { Text("إلغاء") }
            }
        )
    }

    // Playback speed selector dialog
    if (showSpeedDialog) {
        AlertDialog(
            onDismissRequest = { showSpeedDialog = false },
            title = { Text("سرعة التشغيل") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SPEED_OPTIONS.forEach { spd ->
                        val active = playbackSpeed == spd
                        Surface(
                            color = if (active) NasaqTeal.copy(alpha = 0.2f) else NasaqSurfaceAlt,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    playbackSpeed = spd
                                    seekToastText = "السرعة: ${spd}x"
                                    showSpeedDialog = false
                                }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text("${spd}x", fontWeight = if (active) FontWeight.Bold else FontWeight.Normal, color = Color.White)
                                if (active) Icon(Icons.Default.Check, null, tint = NasaqTeal, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showSpeedDialog = false }) { Text("إغلاق") }
            }
        )
    }

    // Audio & Subtitle track selector dialog
    if (showTracksDialog) {
        AlertDialog(
            onDismissRequest = { showTracksDialog = false },
            title = { Text("المسارات الصوتية والترجمة") },
            text = {
                val audioGroups = currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
                val textGroups = currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            showTracksDialog = false
                            subtitlePicker.launch(arrayOf("*/*"))
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.Subtitles, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("تحميل ملف ترجمة خارجي (.srt / .vtt)")
                    }
                    if (externalSubtitleName.isNotBlank()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("الترجمة الخارجية: $externalSubtitleName", fontSize = 11.sp, color = NasaqTeal, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            TextButton(onClick = {
                                externalSubtitleUri = null
                                externalSubtitleName = ""
                            }) { Text("إزالة", fontSize = 11.sp, color = Color(0xFFF87171)) }
                        }
                    }
                    if (audioGroups.isNotEmpty()) {
                        Text("مسارات الصوت:", fontWeight = FontWeight.Bold, fontSize = 12.sp, color = NasaqGold)
                        audioGroups.forEachIndexed { idx, g ->
                            val fmt = g.getTrackFormat(0)
                            val label = fmt.label ?: fmt.language ?: "مسار صوت ${idx + 1}"
                            val selected = g.isSelected
                            TextButton(
                                onClick = {
                                    exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
                                        .buildUpon()
                                        .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, 0))
                                        .build()
                                    showTracksDialog = false
                                    seekToastText = "تم اختيار صوت: $label"
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(if (selected) "✓ $label" else label, color = if (selected) NasaqTeal else Color.White)
                            }
                        }
                    }
                    if (textGroups.isNotEmpty()) {
                        Text("مسارات الترجمة:", fontWeight = FontWeight.Bold, fontSize = 12.sp, color = NasaqGold)
                        TextButton(
                            onClick = {
                                exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
                                    .buildUpon()
                                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                                    .build()
                                showTracksDialog = false
                                seekToastText = "تم إيقاف الترجمة"
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("إيقاف الترجمة", color = NasaqMuted)
                        }
                        textGroups.forEachIndexed { idx, g ->
                            val fmt = g.getTrackFormat(0)
                            val label = fmt.label ?: fmt.language ?: "ترجمة ${idx + 1}"
                            val selected = g.isSelected
                            TextButton(
                                onClick = {
                                    exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
                                        .buildUpon()
                                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                                        .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, 0))
                                        .build()
                                    showTracksDialog = false
                                    seekToastText = "تم اختيار ترجمة: $label"
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(if (selected) "✓ $label" else label, color = if (selected) NasaqTeal else Color.White)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showTracksDialog = false }) { Text("إغلاق") }
            }
        )
    }

    // Fullscreen MX-style player dialog with swipe gestures (brightness / volume / seek)
    if (isFullscreen && selectedVideoUri != null) {
        Dialog(
            onDismissRequest = { if (!controlsLocked) isFullscreen = false },
            properties = DialogProperties(
                usePlatformDefaultWidth = false,
                decorFitsSystemWindows = false
            )
        ) {
            BackHandler(enabled = true) {
                if (!controlsLocked) isFullscreen = false
            }

            val dialogView = LocalView.current
            val dialogWindow = (dialogView.parent as? DialogWindowProvider)?.window

            DisposableEffect(landscapeLocked) {
                activity?.requestedOrientation = if (landscapeLocked) {
                    ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                } else {
                    ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                }
                dialogWindow?.let { w ->
                    WindowCompat.setDecorFitsSystemWindows(w, false)
                    val ctrl = WindowInsetsControllerCompat(w, dialogView)
                    ctrl.systemBarsBehavior =
                        WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    ctrl.hide(WindowInsetsCompat.Type.systemBars())
                }
                onDispose {
                    activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    dialogWindow?.let { w ->
                        WindowInsetsControllerCompat(w, dialogView)
                            .show(WindowInsetsCompat.Type.systemBars())
                    }
                }
            }

            var dragBrightness by remember { mutableFloatStateOf(0.5f) }
            var dragVolumeFrac by remember {
                mutableFloatStateOf(
                    run {
                        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                        audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / max
                    }
                )
            }
            var seekAccumMs by remember { mutableLongStateOf(0L) }

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black)
                    .pointerInput(controlsLocked) {
                        detectTapGestures(
                            onDoubleTap = { offset ->
                                if (controlsLocked) return@detectTapGestures
                                val isRight = offset.x > size.width / 2f
                                val delta = if (isRight) 10_000L else -10_000L
                                val nextPos = (exoPlayer.currentPosition + delta)
                                    .coerceIn(0L, exoPlayer.duration.coerceAtLeast(0L))
                                exoPlayer.seekTo(nextPos)
                                seekToastText = if (isRight) "+10 ثوانٍ ⏩" else "⏪ -10 ثوانٍ"
                            }
                        )
                    }
                    .pointerInput(controlsLocked) {
                        var isLeftSide = true
                        detectVerticalDragGestures(
                            onDragStart = { start ->
                                isLeftSide = start.x < size.width / 2f
                                if (isLeftSide) {
                                    val lp = dialogWindow?.attributes?.screenBrightness ?: 0.5f
                                    dragBrightness = if (lp in 0f..1f) lp else 0.5f
                                } else {
                                    val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                                    dragVolumeFrac = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / max
                                }
                            },
                            onVerticalDrag = { _, dragAmount ->
                                if (controlsLocked) return@detectVerticalDragGestures
                                val delta = -dragAmount / (size.height.coerceAtLeast(1) * 0.75f)
                                if (isLeftSide) {
                                    dragBrightness = (dragBrightness + delta).coerceIn(0.05f, 1f)
                                    dialogWindow?.let { w ->
                                        val lp = w.attributes
                                        lp.screenBrightness = dragBrightness
                                        w.attributes = lp
                                    }
                                    seekToastText = "☀ السطوع ${(dragBrightness * 100).toInt()}%"
                                } else {
                                    val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                                    dragVolumeFrac = (dragVolumeFrac + delta).coerceIn(0f, 1f)
                                    val newVol = (dragVolumeFrac * max).toInt()
                                    audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, newVol, 0)
                                    seekToastText = "🔊 الصوت ${(dragVolumeFrac * 100).toInt()}%"
                                }
                            }
                        )
                    }
                    .pointerInput(controlsLocked) {
                        detectHorizontalDragGestures(
                            onDragStart = { seekAccumMs = 0L },
                            onHorizontalDrag = { _, dragAmount ->
                                if (controlsLocked) return@detectHorizontalDragGestures
                                val dur = exoPlayer.duration.coerceAtLeast(1L)
                                val deltaMs = ((dragAmount / size.width.coerceAtLeast(1)) * 90_000f).toLong()
                                seekAccumMs += deltaMs
                                val target = (exoPlayer.currentPosition + seekAccumMs).coerceIn(0L, dur)
                                seekToastText = "${if (seekAccumMs >= 0) "⏩ +" else "⏪ "}${seekAccumMs / 1000L}ث · ${formatDuration(target)}"
                            },
                            onDragEnd = {
                                if (!controlsLocked && seekAccumMs != 0L) {
                                    val dur = exoPlayer.duration.coerceAtLeast(1L)
                                    val target = (exoPlayer.currentPosition + seekAccumMs).coerceIn(0L, dur)
                                    exoPlayer.seekTo(target)
                                }
                                seekAccumMs = 0L
                            }
                        )
                    }
            ) {
                AndroidView(
                    factory = { ctx ->
                        PlayerView(ctx).apply {
                            player = exoPlayer
                            useController = !controlsLocked
                            this.resizeMode = resizeMode
                        }
                    },
                    update = { view ->
                        view.player = exoPlayer
                        view.useController = !controlsLocked
                        view.resizeMode = resizeMode
                    },
                    modifier = Modifier.fillMaxSize()
                )

                // Optional night-mode warm dim filter overlay
                if (nightModeEnabled) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color(0x552B1906))
                    )
                }

                // Top MX-style bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter)
                        .background(Color(0x99000000))
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (!controlsLocked) {
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.weight(1f)
                        ) {
                            item {
                                FilledTonalIconButton(onClick = { isFullscreen = false }) {
                                    Icon(Icons.Default.FullscreenExit, contentDescription = "تصغير")
                                }
                            }
                            item {
                                FilledTonalButton(
                                    onClick = {
                                        resizeMode = nextResizeMode(resizeMode)
                                        seekToastText = resizeModeLabel(resizeMode)
                                    },
                                    contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp)
                                ) {
                                    Icon(Icons.Default.AspectRatio, null, Modifier.size(15.dp))
                                    Spacer(Modifier.width(3.dp))
                                    Text(resizeModeLabel(resizeMode), fontSize = 11.sp)
                                }
                            }
                            item {
                                FilledTonalButton(
                                    onClick = { landscapeLocked = !landscapeLocked },
                                    contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp)
                                ) {
                                    Icon(Icons.Default.ScreenRotation, null, Modifier.size(15.dp))
                                    Spacer(Modifier.width(3.dp))
                                    Text(if (landscapeLocked) "أفقي" else "عمودي", fontSize = 11.sp)
                                }
                            }
                            item {
                                FilledTonalButton(
                                    onClick = { showSpeedDialog = true },
                                    contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp)
                                ) {
                                    Text("${playbackSpeed}x", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                            item {
                                FilledTonalIconButton(onClick = { isMuted = !isMuted }) {
                                    Icon(
                                        if (isMuted) Icons.Default.VolumeOff else Icons.Default.VolumeUp,
                                        contentDescription = "كتم الصوت",
                                        tint = if (isMuted) Color(0xFFF87171) else Color.White
                                    )
                                }
                            }
                            item {
                                FilledTonalIconButton(onClick = {
                                    nightModeEnabled = !nightModeEnabled
                                    seekToastText = if (nightModeEnabled) "الوضع الليلي: مفعّل" else "الوضع الليلي: متوقف"
                                }) {
                                    Icon(
                                        Icons.Default.DarkMode,
                                        contentDescription = "الوضع الليلي",
                                        tint = if (nightModeEnabled) NasaqGold else Color.White
                                    )
                                }
                            }
                            item {
                                FilledTonalIconButton(onClick = { showTracksDialog = true }) {
                                    Icon(Icons.Default.Subtitles, contentDescription = "الترجمة والصوت", tint = Color.White)
                                }
                            }
                        }
                    } else {
                        Spacer(Modifier.width(1.dp))
                    }

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (sleepTimerActive) {
                            Surface(color = Color(0xCC0F172A), shape = RoundedCornerShape(12.dp)) {
                                Text(
                                    text = String.format(Locale.US, "%02d:%02d", sleepSecondsRemaining / 60, sleepSecondsRemaining % 60),
                                    color = NasaqGold,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
                                )
                            }
                        }
                        FilledTonalIconButton(onClick = { controlsLocked = !controlsLocked }) {
                            Icon(
                                if (controlsLocked) Icons.Default.Lock else Icons.Default.LockOpen,
                                contentDescription = if (controlsLocked) "فك قفل الأزرار" else "قفل أزرار المشغل",
                                tint = if (controlsLocked) NasaqGold else Color.White
                            )
                        }
                    }
                }

                seekToastText?.let { toast ->
                    Surface(
                        color = Color(0xCC090F1A),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.align(Alignment.Center)
                    ) {
                        Text(
                            text = toast,
                            color = NasaqTeal,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp)
                        )
                    }
                }
            }
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val playerHeight = if (maxWidth >= 600.dp) 340.dp else 230.dp

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                Spacer(Modifier.height(6.dp))
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    item {
                        FilterChip(
                            selected = mode == "video",
                            onClick = { mode = "video" },
                            label = { Text("مشغل الفيديو") },
                            leadingIcon = { Icon(Icons.Default.VideoLibrary, null, Modifier.size(18.dp)) }
                        )
                    }
                    item {
                        FilterChip(
                            selected = mode == "private",
                            onClick = { mode = "private" },
                            label = { Text("المجلد الخاص") },
                            leadingIcon = { Icon(Icons.Default.Lock, null, Modifier.size(18.dp)) }
                        )
                    }
                    item {
                        FilterChip(
                            selected = mode == "gallery",
                            onClick = { mode = "gallery" },
                            label = { Text("معرض الصور") },
                            leadingIcon = { Icon(Icons.Default.PhotoLibrary, null, Modifier.size(18.dp)) }
                        )
                    }
                }
            }

            if (!hasMediaPerm && mode != "private") {
                item {
                    Card(colors = CardDefaults.cardColors(containerColor = NasaqSurface)) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("السماح بالوصول إلى الفيديوهات والصور", fontWeight = FontWeight.Bold)
                            Text(
                                "لعرض جميع فيديوهات الجهاز وبطاقة SD وتشغيلها بكل الصيغ (MKV/MP4/AVI/MOV/FLV/TS/WebM)، امنح صلاحية الوسائط.",
                                color = NasaqMuted,
                                fontSize = 13.sp
                            )
                            Button(onClick = { permLauncher.launch(requiredPermissions) }) {
                                Text("منح صلاحية الوسائط")
                            }
                        }
                    }
                }
            }

            when (mode) {
                "video" -> {
                    item {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(playerHeight)
                                .clip(RoundedCornerShape(18.dp))
                                .background(Color.Black)
                                .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(18.dp)),
                            contentAlignment = Alignment.Center
                        ) {
                            if (selectedVideoUri != null && !isFullscreen) {
                                AndroidView(
                                    factory = { ctx ->
                                        PlayerView(ctx).apply {
                                            player = exoPlayer
                                            useController = true
                                            this.resizeMode = resizeMode
                                            setFullscreenButtonClickListener { _ -> isFullscreen = true }
                                        }
                                    },
                                    update = { view ->
                                        view.player = exoPlayer
                                        view.resizeMode = resizeMode
                                    },
                                    modifier = Modifier.fillMaxSize()
                                )

                                if (nightModeEnabled) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .background(Color(0x552B1906))
                                    )
                                }

                                Row(
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .padding(8.dp),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    FilledTonalButton(
                                        onClick = { resizeMode = nextResizeMode(resizeMode) },
                                        colors = ButtonDefaults.filledTonalButtonColors(
                                            containerColor = Color(0xBB090F1A),
                                            contentColor = Color.White
                                        ),
                                        contentPadding = PaddingValues(horizontal = 9.dp, vertical = 3.dp),
                                        modifier = Modifier.height(32.dp)
                                    ) {
                                        Text(resizeModeLabel(resizeMode), fontSize = 11.sp)
                                    }
                                    FilledTonalButton(
                                        onClick = {
                                            desktopWideMode = !desktopWideMode
                                            if (desktopWideMode) {
                                                resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                                                landscapeLocked = true
                                                isFullscreen = true
                                                activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                                                seekToastText = "وضع سطح المكتب (سينمائي عريض) ✓"
                                            } else {
                                                resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                                                activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                                                seekToastText = "تم الرجوع للوضع العادي"
                                            }
                                        },
                                        colors = ButtonDefaults.filledTonalButtonColors(
                                            containerColor = if (desktopWideMode) NasaqGold else Color(0xBB090F1A),
                                            contentColor = if (desktopWideMode) Color(0xFF041311) else Color.White
                                        ),
                                        contentPadding = PaddingValues(horizontal = 9.dp, vertical = 3.dp),
                                        modifier = Modifier.height(32.dp)
                                    ) {
                                        Icon(Icons.Default.DesktopWindows, null, Modifier.size(14.dp))
                                        Spacer(Modifier.width(3.dp))
                                        Text("سطح المكتب", fontSize = 10.5.sp, fontWeight = FontWeight.Bold)
                                    }
                                    FilledTonalButton(
                                        onClick = { isFullscreen = true },
                                        colors = ButtonDefaults.filledTonalButtonColors(
                                            containerColor = Color(0xCC14B8A6),
                                            contentColor = Color(0xFF041311)
                                        ),
                                        contentPadding = PaddingValues(horizontal = 9.dp, vertical = 3.dp),
                                        modifier = Modifier.height(32.dp)
                                    ) {
                                        Icon(Icons.Default.Fullscreen, null, Modifier.size(15.dp))
                                        Spacer(Modifier.width(3.dp))
                                        Text("ملء الشاشة", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                    }
                                }
                            } else if (selectedVideoUri == null) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Icon(Icons.Default.VideoLibrary, null, tint = NasaqTeal, modifier = Modifier.size(40.dp))
                                    Spacer(Modifier.height(8.dp))
                                    Text("يدعم MKV • MP4 • AVI • MOV • FLV • TS • 4K", color = NasaqMuted, fontSize = 12.sp)
                                    Spacer(Modifier.height(8.dp))
                                    Button(onClick = { videoPicker.launch("video/*") }) {
                                        Text("اختيار فيديو")
                                    }
                                }
                            }
                        }

                        playerErrorText?.let { err ->
                            Text(err, color = Color(0xFFF87171), fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp))
                        }

                        // Compact MX-Player Quick Toolbar
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 8.dp)
                        ) {
                            item {
                                AssistChip(
                                    onClick = { showSpeedDialog = true },
                                    label = { Text("${playbackSpeed}x", fontSize = 11.sp) },
                                    leadingIcon = { Icon(Icons.Default.Speed, null, Modifier.size(15.dp)) }
                                )
                            }
                            item {
                                AssistChip(
                                    onClick = { isMuted = !isMuted },
                                    label = { Text(if (isMuted) "صامت" else "الصوت", fontSize = 11.sp) },
                                    leadingIcon = {
                                        Icon(
                                            if (isMuted) Icons.Default.VolumeOff else Icons.Default.VolumeUp,
                                            null,
                                            Modifier.size(15.dp),
                                            tint = if (isMuted) Color(0xFFF87171) else NasaqTeal
                                        )
                                    }
                                )
                            }
                            item {
                                AssistChip(
                                    onClick = { nightModeEnabled = !nightModeEnabled },
                                    label = { Text(if (nightModeEnabled) "ليلي ✓" else "الوضع الليلي", fontSize = 11.sp) },
                                    leadingIcon = {
                                        Icon(
                                            Icons.Default.DarkMode,
                                            null,
                                            Modifier.size(15.dp),
                                            tint = if (nightModeEnabled) NasaqGold else NasaqMuted
                                        )
                                    }
                                )
                            }
                            item {
                                AssistChip(
                                    onClick = { showTracksDialog = true },
                                    label = { Text("الترجمة والصوت", fontSize = 11.sp) },
                                    leadingIcon = { Icon(Icons.Default.Subtitles, null, Modifier.size(15.dp)) }
                                )
                            }
                            item {
                                AssistChip(
                                    onClick = {
                                        keepPlayingInBackground = !keepPlayingInBackground
                                        seekToastText = if (keepPlayingInBackground) "تشغيل الصوت بالخلفية: مفعّل" else "إيقاف عند التصغير: مفعّل"
                                    },
                                    label = { Text(if (keepPlayingInBackground) "بالخلفية ✓" else "بالخلفية", fontSize = 11.sp) },
                                    leadingIcon = { Icon(Icons.Default.Headphones, null, Modifier.size(15.dp)) }
                                )
                            }
                        }
                    }

                    // Sleep / Auto-Lock Timer Card
                    item {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = NasaqSurface),
                            shape = RoundedCornerShape(18.dp)
                        ) {
                            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Icon(Icons.Default.Timer, null, tint = NasaqGold)
                                        Spacer(Modifier.width(8.dp))
                                        Text("مؤقت إغلاق الهاتف التلقائي", fontWeight = FontWeight.Bold)
                                    }
                                    if (sleepTimerActive) {
                                        Text(
                                            String.format(Locale.US, "%02d:%02d", sleepSecondsRemaining / 60, sleepSecondsRemaining % 60),
                                            color = NasaqTeal,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 18.sp
                                        )
                                    }
                                }

                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    listOf(15, 30, 45, 60).forEach { mins ->
                                        OutlinedButton(
                                            onClick = {
                                                sleepSecondsRemaining = mins * 60
                                                sleepTimerActive = true
                                                lockResultMessage = null
                                            },
                                            modifier = Modifier.weight(1f),
                                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp)
                                        ) {
                                            Text("${mins}د", fontSize = 12.sp)
                                        }
                                    }
                                }

                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    OutlinedTextField(
                                        value = customMinutesText,
                                        onValueChange = { customMinutesText = it.filter(Char::isDigit).take(3) },
                                        label = { Text("دقائق مخصصة") },
                                        singleLine = true,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Button(
                                        onClick = {
                                            val mins = customMinutesText.toIntOrNull()?.coerceIn(1, 360) ?: 30
                                            sleepSecondsRemaining = mins * 60
                                            sleepTimerActive = true
                                            lockResultMessage = null
                                        }
                                    ) {
                                        Text(if (sleepTimerActive) "إعادة ضبط" else "تفعيل المؤقت")
                                    }
                                    if (sleepTimerActive) {
                                        TextButton(onClick = { sleepTimerActive = false; sleepSecondsRemaining = 0 }) {
                                            Text("إلغاء", color = Color(0xFFF87171))
                                        }
                                    }
                                }

                                val canLock = LockHelper.canLockAutomatically(context)
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        if (canLock) "صلاحية القفل التلقائي مفعّلة ✓" else "تفعيل صلاحية قفل الشاشة التلقائي",
                                        color = if (canLock) Color(0xFF34D399) else NasaqGold,
                                        fontSize = 12.sp
                                    )
                                    if (!canLock) {
                                        TextButton(onClick = { LockHelper.openLockPermissionSettings(context) }) {
                                            Text("تفعيل الآن")
                                        }
                                    }
                                }

                                lockResultMessage?.let { msg ->
                                    Text(msg, color = NasaqTeal, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                                }
                            }
                        }
                    }

                    // Device Videos Library with search, share & delete
                    val allVideos = mediaItems.filter { it.isVideo }
                    val filteredVideos = if (videoSearchQuery.isBlank()) allVideos
                    else allVideos.filter {
                        it.title.contains(videoSearchQuery, ignoreCase = true) ||
                            it.folder.contains(videoSearchQuery, ignoreCase = true)
                    }

                    if (allVideos.isNotEmpty()) {
                        item {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("فيديوهات الجهاز (${filteredVideos.size})", fontWeight = FontWeight.Bold)
                                TextButton(onClick = { videoPicker.launch("video/*") }) { Text("فتح ملف") }
                            }
                            OutlinedTextField(
                                value = videoSearchQuery,
                                onValueChange = { videoSearchQuery = it },
                                label = { Text("ابحث بالاسم أو المجلد...") },
                                leadingIcon = { Icon(Icons.Default.Search, null, Modifier.size(18.dp)) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }

                        items(filteredVideos.take(60), key = { it.uri.toString() }) { vid ->
                            Card(
                                colors = CardDefaults.cardColors(containerColor = NasaqSurfaceAlt),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        selectedVideoUri = vid.uri
                                        selectedVideoTitle = vid.title
                                        externalSubtitleUri = null
                                        externalSubtitleName = ""
                                        playerErrorText = null
                                        NasaqStorage.saveCheckpoint(
                                            context,
                                            ResumeCheckpoint("video", vid.title, vid.uri.toString(), 0L)
                                        )
                                    }
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(10.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(44.dp)
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(Color(0xFF0F172A)),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(Icons.Default.PlayArrow, null, tint = NasaqTeal)
                                    }
                                    Spacer(Modifier.width(10.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(vid.title, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = Color.White)
                                        val meta = buildString {
                                            if (vid.durationMs > 0L) append(formatDuration(vid.durationMs))
                                            if (vid.sizeBytes > 0L) {
                                                if (isNotEmpty()) append(" • ")
                                                append(formatFileSize(vid.sizeBytes))
                                            }
                                            if (vid.folder.isNotBlank()) {
                                                if (isNotEmpty()) append(" • ")
                                                append(vid.folder)
                                            }
                                        }
                                        if (meta.isNotBlank()) {
                                            Text(meta, fontSize = 11.sp, color = NasaqMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                    }
                                    IconButton(onClick = { shareMediaUri(context, vid.uri, "video/*") }) {
                                        Icon(Icons.Default.Share, contentDescription = "مشاركة", tint = NasaqMuted, modifier = Modifier.size(18.dp))
                                    }
                                    IconButton(onClick = { deleteCandidate = vid }) {
                                        Icon(Icons.Default.Delete, contentDescription = "حذف", tint = Color(0xFFF87171), modifier = Modifier.size(18.dp))
                                    }
                                }
                            }
                        }
                    }
                }

                "private" -> {
                    item {
                        Card(colors = CardDefaults.cardColors(containerColor = NasaqSurface), shape = RoundedCornerShape(18.dp)) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Default.Lock, null, tint = NasaqGold)
                                    Spacer(Modifier.width(8.dp))
                                    Text("المجلد الخاص المحمي برمز PIN", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                                }

                                if (savedPin.isBlank()) {
                                    Text("عيّن رمز PIN من 4 أرقام لقفل فيديوهاتك الخاصة داخل مساحة التطبيق المعزولة (لا تظهر في المعرض العام).", color = NasaqMuted, fontSize = 12.sp)
                                    OutlinedTextField(
                                        value = pinInput,
                                        onValueChange = { pinInput = it.filter(Char::isDigit).take(4) },
                                        label = { Text("رمز PIN جديد (4 أرقام)") },
                                        singleLine = true,
                                        visualTransformation = PasswordVisualTransformation(),
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    OutlinedTextField(
                                        value = pinConfirmInput,
                                        onValueChange = { pinConfirmInput = it.filter(Char::isDigit).take(4) },
                                        label = { Text("تأكيد رمز PIN") },
                                        singleLine = true,
                                        visualTransformation = PasswordVisualTransformation(),
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    pinError?.let { Text(it, color = Color(0xFFF87171), fontSize = 12.sp) }
                                    Button(
                                        onClick = {
                                            when {
                                                pinInput.length != 4 -> pinError = "أدخل 4 أرقام بالضبط."
                                                pinInput != pinConfirmInput -> pinError = "الرمزان غير متطابقين."
                                                else -> {
                                                    vaultPrefs.edit().putString(KEY_VAULT_PIN, pinInput).apply()
                                                    savedPin = pinInput
                                                    vaultUnlocked = true
                                                    pinInput = ""
                                                    pinConfirmInput = ""
                                                    pinError = null
                                                }
                                            }
                                        },
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text("تعيين الرمز وفتح المجلد الخاص")
                                    }
                                } else if (!vaultUnlocked) {
                                    Text("أدخل رمز PIN المكون من 4 أرقام للوصول إلى الفيديوهات الخاصة.", color = NasaqMuted, fontSize = 12.sp)
                                    OutlinedTextField(
                                        value = pinInput,
                                        onValueChange = { pinInput = it.filter(Char::isDigit).take(4) },
                                        label = { Text("رمز PIN") },
                                        singleLine = true,
                                        visualTransformation = PasswordVisualTransformation(),
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    pinError?.let { Text(it, color = Color(0xFFF87171), fontSize = 12.sp) }
                                    Button(
                                        onClick = {
                                            if (pinInput == savedPin) {
                                                vaultUnlocked = true
                                                pinInput = ""
                                                pinError = null
                                                refreshPrivateVideos()
                                            } else {
                                                pinError = "رمز PIN غير صحيح."
                                            }
                                        },
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text("فتح المجلد")
                                    }
                                } else {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Button(
                                            onClick = { privateVideoImporter.launch(arrayOf("video/*")) },
                                            enabled = !importingPrivate,
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Icon(Icons.Default.Add, null, Modifier.size(17.dp))
                                            Spacer(Modifier.width(6.dp))
                                            Text(if (importingPrivate) "جاري النسخ..." else "استيراد فيديو للخاص")
                                        }
                                        OutlinedButton(onClick = { vaultUnlocked = false }) {
                                            Text("قفل الآن")
                                        }
                                    }
                                    if (privateVideos.isEmpty()) {
                                        Text("المجلد الخاص فارغ. اضغط «استيراد فيديو للخاص» لإضافة ملف محمي.", color = NasaqMuted, fontSize = 12.sp)
                                    }
                                }
                            }
                        }
                    }

                    if (vaultUnlocked) {
                        items(privateVideos, key = { it.absolutePath }) { file ->
                            Card(
                                colors = CardDefaults.cardColors(containerColor = NasaqSurfaceAlt),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        selectedVideoUri = Uri.fromFile(file)
                                        selectedVideoTitle = file.name.substringAfter('_', file.name)
                                        externalSubtitleUri = null
                                        externalSubtitleName = ""
                                        mode = "video"
                                    }
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(Icons.Default.Lock, null, tint = NasaqGold, modifier = Modifier.size(20.dp))
                                    Spacer(Modifier.width(10.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(file.name.substringAfter('_', file.name), maxLines = 1, overflow = TextOverflow.Ellipsis, color = Color.White, fontSize = 13.sp)
                                        Text(formatFileSize(file.length()), color = NasaqMuted, fontSize = 11.sp)
                                    }
                                    IconButton(onClick = {
                                        runCatching {
                                            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                                            shareMediaUri(context, uri, "video/*")
                                        }
                                    }) {
                                        Icon(Icons.Default.Share, null, tint = NasaqMuted, modifier = Modifier.size(18.dp))
                                    }
                                    IconButton(onClick = {
                                        file.delete()
                                        refreshPrivateVideos()
                                    }) {
                                        Icon(Icons.Default.Delete, null, tint = Color(0xFFF87171), modifier = Modifier.size(18.dp))
                                    }
                                }
                            }
                        }
                    }
                }

                else -> {
                    // Photo Gallery Mode
                    item {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("معرض الصور", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                            Button(onClick = { photoPicker.launch("image/*") }) {
                                Text("فتح صورة")
                            }
                        }
                    }

                    selectedPhotoUri?.let { photoUri ->
                        item {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(260.dp)
                                    .clip(RoundedCornerShape(18.dp))
                                    .background(Color.Black)
                            ) {
                                AsyncImage(
                                    model = photoUri,
                                    contentDescription = "صورة محددة",
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier.fillMaxSize()
                                )
                            }
                        }
                    }

                    val photos = mediaItems.filter { !it.isVideo }
                    items(photos.chunked(3)) { rowPhotos ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            rowPhotos.forEach { photo ->
                                AsyncImage(
                                    model = photo.uri,
                                    contentDescription = photo.title,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(104.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .clickable { selectedPhotoUri = photo.uri }
                                )
                            }
                            repeat(3 - rowPhotos.size) {
                                Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                }
            }

            item { Spacer(Modifier.height(20.dp)) }
        }
    }
}

private fun nextResizeMode(current: Int): Int = when (current) {
    AspectRatioFrameLayout.RESIZE_MODE_FIT -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
    AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> AspectRatioFrameLayout.RESIZE_MODE_FILL
    else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
}

private fun resizeModeLabel(mode: Int): String = when (mode) {
    AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> "ملء كامل"
    AspectRatioFrameLayout.RESIZE_MODE_FILL -> "تمديد"
    else -> "تناسب"
}

private fun guessSubtitleMimeType(name: String): String {
    val lower = name.lowercase(Locale.US)
    return when {
        lower.endsWith(".vtt") -> MimeTypes.TEXT_VTT
        lower.endsWith(".ssa") || lower.endsWith(".ass") -> MimeTypes.TEXT_SSA
        else -> MimeTypes.APPLICATION_SUBRIP
    }
}

private fun formatDuration(ms: Long): String {
    if (ms <= 0L) return ""
    val totalSec = ms / 1000L
    val h = totalSec / 3600L
    val m = (totalSec % 3600L) / 60L
    val s = totalSec % 60L
    return if (h > 0L) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
    else String.format(Locale.US, "%02d:%02d", m, s)
}

private fun formatFileSize(bytes: Long): String {
    if (bytes <= 0L) return ""
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1024.0) String.format(Locale.US, "%.1f GB", mb / 1024.0)
    else String.format(Locale.US, "%.1f MB", mb)
}

private fun getPrivateVideosDir(context: Context): File =
    File(context.filesDir, "private_videos").apply { mkdirs() }

private fun shareMediaUri(context: Context, uri: Uri, mimeType: String) {
    runCatching {
        val share = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(share, "مشاركة الفيديو").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

private fun queryUriDisplayName(context: Context, uri: Uri): String {
    runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val n = c.getString(0)
                if (!n.isNullOrBlank()) return n
            }
        }
    }
    return uri.lastPathSegment?.substringAfterLast('/') ?: "فيديو محلي"
}

private fun Context.findActivity(): Activity? {
    var ctx: Context? = this
    while (ctx is ContextWrapper) {
        if (ctx is Activity) return ctx
        ctx = ctx.baseContext
    }
    return null
}

private fun queryDeviceMedia(context: Context): List<MediaEntry> {
    val result = mutableListOf<MediaEntry>()
    runCatching {
        val vidProjection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.BUCKET_DISPLAY_NAME
        )
        context.contentResolver.query(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            vidProjection,
            null,
            null,
            "${MediaStore.Video.Media.DATE_ADDED} DESC"
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
            val durCol = cursor.getColumnIndex(MediaStore.Video.Media.DURATION)
            val sizeCol = cursor.getColumnIndex(MediaStore.Video.Media.SIZE)
            val bucketCol = cursor.getColumnIndex(MediaStore.Video.Media.BUCKET_DISPLAY_NAME)
            var count = 0
            while (cursor.moveToNext() && count < 200) {
                val uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cursor.getLong(idCol))
                result.add(
                    MediaEntry(
                        uri = uri,
                        title = cursor.getString(nameCol) ?: "Video",
                        isVideo = true,
                        durationMs = if (durCol >= 0) cursor.getLong(durCol) else 0L,
                        sizeBytes = if (sizeCol >= 0) cursor.getLong(sizeCol) else 0L,
                        folder = if (bucketCol >= 0) cursor.getString(bucketCol).orEmpty() else ""
                    )
                )
                count++
            }
        }

        val imgProjection = arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME)
        context.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            imgProjection,
            null,
            null,
            "${MediaStore.Images.Media.DATE_ADDED} DESC"
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
            var count = 0
            while (cursor.moveToNext() && count < 60) {
                val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cursor.getLong(idCol))
                result.add(MediaEntry(uri, cursor.getString(nameCol) ?: "Image", false))
                count++
            }
        }
    }.onFailure { err ->
        TempDiagnosticsInspector.logError("MEDIA_QUERY", "Failed querying MediaStore", err)
    }
    return result
}

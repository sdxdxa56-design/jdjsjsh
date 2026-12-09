package app.nasaqdeck.android.ui.screens

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import app.nasaqdeck.android.data.NasaqStorage
import app.nasaqdeck.android.data.ResumeCheckpoint
import app.nasaqdeck.android.diagnostics.TempDiagnosticsInspector
import app.nasaqdeck.android.service.LockHelper
import app.nasaqdeck.android.ui.theme.*
import coil.compose.AsyncImage
import kotlinx.coroutines.delay
import java.util.Locale

data class MediaEntry(val uri: Uri, val title: String, val isVideo: Boolean)

@Composable
fun MediaGalleryScreen(initialVideoUri: String? = null, initialPositionMs: Long = 0L) {
    val context = LocalContext.current
    var mode by remember { mutableStateOf("video") }
    var selectedVideoUri by remember { mutableStateOf(initialVideoUri?.let { Uri.parse(it) }) }
    var selectedPhotoUri by remember { mutableStateOf<Uri?>(null) }
    var sleepSecondsRemaining by remember { mutableIntStateOf(0) }
    var sleepTimerActive by remember { mutableStateOf(false) }
    var lockResultMessage by remember { mutableStateOf<String?>(null) }
    var customMinutesText by remember { mutableStateOf("30") }
    var mediaItems by remember { mutableStateOf<List<MediaEntry>>(emptyList()) }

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
            mediaItems = queryDeviceMedia(context)
        }
    }

    val videoPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            selectedVideoUri = uri
            mode = "video"
            NasaqStorage.saveCheckpoint(
                context,
                ResumeCheckpoint("video", uri.lastPathSegment ?: "فيديو محلي", uri.toString(), 0L)
            )
            TempDiagnosticsInspector.log("MEDIA", "Selected video: $uri")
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
            mediaItems = queryDeviceMedia(context)
        }
    }

    val exoPlayer = remember {
        ExoPlayer.Builder(context).build()
    }

    DisposableEffect(Unit) {
        onDispose {
            selectedVideoUri?.let { uri ->
                NasaqStorage.saveCheckpoint(
                    context,
                    ResumeCheckpoint(
                        type = "video",
                        title = uri.lastPathSegment ?: "آخر فيديو",
                        uriString = uri.toString(),
                        positionMs = exoPlayer.currentPosition
                    )
                )
            }
            exoPlayer.release()
        }
    }

    LaunchedEffect(selectedVideoUri) {
        selectedVideoUri?.let { uri ->
            runCatching {
                exoPlayer.setMediaItem(MediaItem.fromUri(uri))
                exoPlayer.prepare()
                if (initialPositionMs > 0L && uri.toString() == initialVideoUri) {
                    exoPlayer.seekTo(initialPositionMs)
                }
                exoPlayer.playWhenReady = true
            }.onFailure { err ->
                TempDiagnosticsInspector.logError("EXOPLAYER", "Failed loading video URI", err)
            }
        }
    }

    // Countdown sleep lock timer
    LaunchedEffect(sleepTimerActive, sleepSecondsRemaining) {
        if (sleepTimerActive && sleepSecondsRemaining > 0) {
            delay(1000L)
            sleepSecondsRemaining -= 1
            if (sleepSecondsRemaining == 0) {
                sleepTimerActive = false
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

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                FilterChip(
                    selected = mode == "video",
                    onClick = { mode = "video" },
                    label = { Text("مشغل الفيديو والمؤقت") },
                    leadingIcon = { Icon(Icons.Default.VideoLibrary, null, Modifier.size(18.dp)) }
                )
                FilterChip(
                    selected = mode == "gallery",
                    onClick = { mode = "gallery" },
                    label = { Text("معرض الصور") },
                    leadingIcon = { Icon(Icons.Default.PhotoLibrary, null, Modifier.size(18.dp)) }
                )
            }
        }

        if (!hasMediaPerm) {
            item {
                Card(colors = CardDefaults.cardColors(containerColor = NasaqSurface)) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("السماح بالوصول إلى الفيديوهات والصور", fontWeight = FontWeight.Bold)
                        Text(
                            "لعرض معرض الجهاز وتشغيل ملفاتك مباشرة، امنح صلاحية الوسائط أو اختر ملفاً يدوياً.",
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

        if (mode == "video") {
            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(220.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .background(Color.Black)
                        .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(18.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    if (selectedVideoUri != null) {
                        AndroidView(
                            factory = { ctx ->
                                PlayerView(ctx).apply {
                                    player = exoPlayer
                                    useController = true
                                }
                            },
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(Icons.Default.VideoLibrary, null, tint = NasaqTeal, modifier = Modifier.size(40.dp))
                            Spacer(Modifier.height(8.dp))
                            Text("اختر فيديو من جهازك لتشغيله هنا", color = NasaqMuted, fontSize = 13.sp)
                            Spacer(Modifier.height(8.dp))
                            Button(onClick = { videoPicker.launch("video/*") }) {
                                Text("اختيار فيديو")
                            }
                        }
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

                        Text(
                            "حدد مدة المشاهدة (مثلاً 30 دقيقة)، وعند انتهائها يوقف الفيديو ويقفل شاشة الهاتف تلقائياً.",
                            color = NasaqMuted,
                            fontSize = 12.sp
                        )

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(15, 30, 45, 60).forEach { mins ->
                                OutlinedButton(
                                    onClick = {
                                        sleepSecondsRemaining = mins * 60
                                        sleepTimerActive = true
                                        lockResultMessage = null
                                        TempDiagnosticsInspector.log("SLEEP_TIMER", "Started $mins min auto-lock timer")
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

            // Device videos list
            val videos = mediaItems.filter { it.isVideo }
            if (videos.isNotEmpty()) {
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("فيديوهات الجهاز (${videos.size})", fontWeight = FontWeight.Bold)
                        TextButton(onClick = { videoPicker.launch("video/*") }) { Text("تصفح الكل") }
                    }
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        items(videos.take(20)) { vid ->
                            Card(
                                modifier = Modifier
                                    .width(150.dp)
                                    .clickable {
                                        selectedVideoUri = vid.uri
                                        NasaqStorage.saveCheckpoint(
                                            context,
                                            ResumeCheckpoint("video", vid.title, vid.uri.toString(), 0L)
                                        )
                                    },
                                colors = CardDefaults.cardColors(containerColor = NasaqSurfaceAlt)
                            ) {
                                Column(Modifier.padding(10.dp)) {
                                    Icon(Icons.Default.PlayArrow, null, tint = NasaqTeal)
                                    Spacer(Modifier.height(6.dp))
                                    Text(vid.title, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 12.sp)
                                }
                            }
                        }
                    }
                }
            }
        } else {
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
        item { Spacer(Modifier.height(20.dp)) }
    }
}

private fun queryDeviceMedia(context: Context): List<MediaEntry> {
    val result = mutableListOf<MediaEntry>()
    runCatching {
        val vidProjection = arrayOf(MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME)
        context.contentResolver.query(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            vidProjection,
            null,
            null,
            "${MediaStore.Video.Media.DATE_ADDED} DESC"
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
            while (cursor.moveToNext() && result.size < 30) {
                val uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cursor.getLong(idCol))
                result.add(MediaEntry(uri, cursor.getString(nameCol) ?: "Video", true))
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
            while (cursor.moveToNext() && count < 36) {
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

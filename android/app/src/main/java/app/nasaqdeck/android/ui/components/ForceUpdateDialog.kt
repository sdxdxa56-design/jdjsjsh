package app.nasaqdeck.android.ui.components

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.nasaqdeck.android.BuildConfig
import app.nasaqdeck.android.firebase.ForceUpdateConfig
import app.nasaqdeck.android.firebase.ForceUpdateManager
import app.nasaqdeck.android.ui.theme.*
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

@Composable
fun ForceUpdateBlockerDialog(config: ForceUpdateConfig) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var downloading by remember { mutableStateOf(false) }
    var percent by remember { mutableIntStateOf(0) }
    var downloadedBytes by remember { mutableLongStateOf(0L) }
    var totalBytes by remember { mutableLongStateOf(0L) }
    var downloadedApkFile by remember { mutableStateOf<File?>(null) }
    var statusMessage by remember { mutableStateOf<String?>(null) }

    Dialog(
        onDismissRequest = { /* Un-skippable mandatory update */ },
        properties = DialogProperties(
            dismissOnBackPress = false,
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        BackHandler(enabled = true) {
            // Consume Back key so user cannot bypass mandatory update
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(NasaqObsidian)
                .padding(24.dp),
            contentAlignment = Alignment.Center
        ) {
            Card(
                colors = CardDefaults.cardColors(containerColor = NasaqSurface),
                shape = RoundedCornerShape(24.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.5.dp, NasaqTeal, RoundedCornerShape(24.dp))
            ) {
                Column(
                    modifier = Modifier.padding(22.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(72.dp)
                            .clip(CircleShape)
                            .background(NasaqTeal.copy(alpha = 0.16f))
                            .border(2.dp, NasaqTeal, CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = if (downloadedApkFile != null) Icons.Default.InstallMobile else Icons.Default.ArrowDownward,
                            contentDescription = "تنزيل التحديث",
                            tint = NasaqTeal,
                            modifier = Modifier.size(36.dp)
                        )
                    }

                    Text(
                        text = "يتوفر تحديث إجباري جديد",
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                        textAlign = TextAlign.Center
                    )

                    Text(
                        text = "الإصدار الحالي: ${BuildConfig.VERSION_NAME} ← الإصدار المطلوب: ${config.latestVersionName}",
                        fontSize = 12.sp,
                        color = NasaqGold,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center
                    )

                    Text(
                        text = config.releaseNotes,
                        fontSize = 13.sp,
                        color = Color(0xFFCBD5E1),
                        textAlign = TextAlign.Center,
                        lineHeight = 20.sp
                    )

                    // Download Arrow Button OR Install Button
                    if (downloadedApkFile == null) {
                        Button(
                            onClick = {
                                if (downloading) return@Button
                                downloading = true
                                statusMessage = null
                                percent = 0
                                scope.launch {
                                    val result = ForceUpdateManager.downloadApkWithProgress(
                                        context = context,
                                        downloadUrl = config.apkDownloadUrl,
                                        onProgress = { pct, dl, tot ->
                                            percent = pct
                                            downloadedBytes = dl
                                            totalBytes = tot
                                        }
                                    )
                                    downloading = false
                                    result.onSuccess { file ->
                                        downloadedApkFile = file
                                        val started = ForceUpdateManager.installDownloadedApk(context, file)
                                        if (!started) {
                                            statusMessage = "اسمح لتطبيق نَسَق دِك بتثبيت التحديثات من الإعدادات ثم اضغط «تثبيت التحديث الجديد»."
                                        }
                                    }.onFailure { err ->
                                        statusMessage = "تعذر التنزيل المباشر (${err.message}). يمكنك التنزيل من متجر APKPure بالأسفل."
                                    }
                                }
                            },
                            enabled = !downloading,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = NasaqTeal,
                                contentColor = Color(0xFF041311)
                            ),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(52.dp)
                        ) {
                            Icon(Icons.Default.ArrowDownward, null, Modifier.size(20.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = if (downloading) "جاري تنزيل التحديث الجديد..." else "تنزيل التحديث الجديد",
                                fontWeight = FontWeight.Bold,
                                fontSize = 15.sp
                            )
                        }
                    } else {
                        Button(
                            onClick = {
                                val file = downloadedApkFile ?: return@Button
                                val ok = ForceUpdateManager.installDownloadedApk(context, file)
                                if (!ok) {
                                    statusMessage = "فعّل خيار «السماح بتثبيت التطبيقات من هذا المصدر» ثم اضغط تثبيت مجدداً."
                                }
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF10B981),
                                contentColor = Color(0xFF021F17)
                            ),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(52.dp)
                        ) {
                            Icon(Icons.Default.InstallMobile, null, Modifier.size(20.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("تثبيت التحديث الجديد الآن ✓", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                        }
                    }

                    // Percentage Progress Bar directly under Download Arrow
                    if (downloading || percent > 0 || downloadedApkFile != null) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(NasaqObsidian, RoundedCornerShape(12.dp))
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = if (downloadedApkFile != null) "اكتمل التنزيل وجاهز للتثبيت" else "نسبة التنزيل:",
                                    fontSize = 12.sp,
                                    color = NasaqMuted
                                )
                                Text(
                                    text = if (percent >= 0) "$percent%" else "جاري التحميل...",
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = NasaqTeal
                                )
                            }
                            if (percent >= 0) {
                                LinearProgressIndicator(
                                    progress = { (percent / 100f).coerceIn(0f, 1f) },
                                    color = NasaqTeal,
                                    trackColor = Color(0xFF1E293B),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(8.dp)
                                        .clip(RoundedCornerShape(4.dp))
                                )
                            } else {
                                LinearProgressIndicator(
                                    color = NasaqTeal,
                                    trackColor = Color(0xFF1E293B),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(8.dp)
                                        .clip(RoundedCornerShape(4.dp))
                                )
                            }
                            if (downloadedBytes > 0L) {
                                val dlMb = String.format(Locale.US, "%.1f MB", downloadedBytes / (1024f * 1024f))
                                val totMb = if (totalBytes > 0L) String.format(Locale.US, " / %.1f MB", totalBytes / (1024f * 1024f)) else ""
                                Text(
                                    text = "$dlMb$totMb",
                                    fontSize = 11.sp,
                                    color = NasaqGold,
                                    modifier = Modifier.align(Alignment.End)
                                )
                            }
                        }
                    }

                    statusMessage?.let { msg ->
                        Text(
                            text = msg,
                            color = NasaqGold,
                            fontSize = 12.sp,
                            textAlign = TextAlign.Center
                        )
                    }

                    HorizontalDivider(color = Color(0xFF1E293B))

                    // Direct Browser Download Button via APKPure Store
                    OutlinedButton(
                        onClick = {
                            runCatching {
                                context.startActivity(
                                    Intent(Intent.ACTION_VIEW, Uri.parse(config.apkpureStoreUrl))
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }
                        },
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.OpenInBrowser, null, tint = NasaqGold, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "التحميل من المتصفح عبر متجر APKPure",
                            color = NasaqGold,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 13.sp
                        )
                    }

                    TextButton(
                        onClick = {
                            runCatching {
                                context.startActivity(
                                    Intent(Intent.ACTION_VIEW, Uri.parse(ForceUpdateManager.DEVELOPER_APKPURE_URL))
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }
                        }
                    ) {
                        Text(
                            text = "صفحة المطور على developer.apkpure.com",
                            fontSize = 11.sp,
                            color = NasaqMuted
                        )
                    }
                }
            }
        }
    }
}

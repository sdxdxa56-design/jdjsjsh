package app.nasaqdeck.android.ui.screens

import android.Manifest
import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.nasaqdeck.android.diagnostics.TempDiagnosticsInspector
import app.nasaqdeck.android.firebase.NasaqFirebaseMessagingService
import app.nasaqdeck.android.service.LockHelper
import app.nasaqdeck.android.ui.theme.*

data class PermissionSnapshot(
    val mediaGranted: Boolean,
    val cameraGranted: Boolean,
    val microphoneGranted: Boolean,
    val notificationsGranted: Boolean,
    val overlayGranted: Boolean,
    val autoLockGranted: Boolean,
    val exactAlarmGranted: Boolean,
    val installPackagesGranted: Boolean,
    val batteryExempt: Boolean = true
) {
    val totalCount: Int = 8
    val grantedCount: Int
        get() = listOf(
            mediaGranted,
            cameraGranted,
            microphoneGranted,
            notificationsGranted,
            overlayGranted,
            autoLockGranted,
            exactAlarmGranted,
            installPackagesGranted
        ).count { it }

    // Mandatory core permissions required for every NasaqDeck feature to operate cleanly
    val allMandatoryGranted: Boolean
        get() = mediaGranted &&
            cameraGranted &&
            microphoneGranted &&
            notificationsGranted &&
            overlayGranted &&
            autoLockGranted &&
            exactAlarmGranted &&
            installPackagesGranted

    val runtimePermissionsMissing: Boolean
        get() = !mediaGranted || !cameraGranted || !microphoneGranted || !notificationsGranted
}

object PermissionsGateHelper {
    fun runtimePermissionsList(): Array<String> {
        val list = mutableListOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.READ_MEDIA_VIDEO)
            list.add(Manifest.permission.READ_MEDIA_IMAGES)
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            list.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        return list.toTypedArray()
    }

    fun inspect(context: Context): PermissionSnapshot {
        val mediaGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        }

        val cameraGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED

        val microphoneGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        val notificationsGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

        val overlayGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Settings.canDrawOverlays(context)
        } else {
            true
        }

        val autoLockGranted = LockHelper.canLockAutomatically(context)

        val exactAlarmGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            am.canScheduleExactAlarms()
        } else {
            true
        }

        val installPackagesGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }

        val batteryExempt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pm = context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            pm.isIgnoringBatteryOptimizations(context.packageName)
        } else true

        return PermissionSnapshot(
            mediaGranted = mediaGranted,
            cameraGranted = cameraGranted,
            microphoneGranted = microphoneGranted,
            notificationsGranted = notificationsGranted,
            overlayGranted = overlayGranted,
            autoLockGranted = autoLockGranted,
            exactAlarmGranted = exactAlarmGranted,
            installPackagesGranted = installPackagesGranted,
            batteryExempt = batteryExempt
        )
    }

    private const val PREF_GATE = "nasaq_permissions_gate_v1"
    private const val KEY_GATE_COMPLETED_ONCE = "gate_completed_once"

    fun markGateCompletedOnce(context: Context) {
        context.getSharedPreferences(PREF_GATE, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_GATE_COMPLETED_ONCE, true)
            .apply()
    }

    fun hasCompletedGateOnce(context: Context): Boolean {
        return context.getSharedPreferences(PREF_GATE, Context.MODE_PRIVATE)
            .getBoolean(KEY_GATE_COMPLETED_ONCE, false)
    }

    fun areAllMandatoryGranted(context: Context): Boolean {
        val snap = inspect(context)
        if (snap.allMandatoryGranted) {
            markGateCompletedOnce(context)
            return true
        }
        return false
    }

    /**
     * After initial setup completes once, do not block users out of the whole app after a phone reboot
     * if Xiaomi MIUI temporarily delayed rebinding Accessibility/DeviceAdmin or exact alarms.
     * Only re-open the gate when core runtime permissions (media/camera) were actually revoked.
     */
    fun canEnterApp(context: Context): Boolean {
        val snap = inspect(context)
        if (snap.allMandatoryGranted) {
            markGateCompletedOnce(context)
            return true
        }
        if (hasCompletedGateOnce(context) && snap.mediaGranted && snap.cameraGranted) {
            return true
        }
        return false
    }
}

private data class GatePermissionCardModel(
    val id: String,
    val title: String,
    val description: String,
    val icon: ImageVector,
    val granted: Boolean,
    val actionLabel: String,
    val secondaryLabel: String? = null,
    val xiaoMiHint: String? = null,
    val onGrant: () -> Unit,
    val onSecondary: (() -> Unit)? = null
)

@Composable
fun PermissionsGateScreen(
    onAllPermissionsVerified: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var snapshot by remember { mutableStateOf(PermissionsGateHelper.inspect(context)) }
    var feedbackBanner by remember { mutableStateOf<String?>(null) }

    fun refreshSnapshot() {
        val next = PermissionsGateHelper.inspect(context)
        snapshot = next
        if (next.notificationsGranted) {
            NasaqFirebaseMessagingService.subscribeAllUsersTopic(context)
        }
        TempDiagnosticsInspector.log(
            "PERMS_GATE",
            "Refreshed (${next.grantedCount}/${next.totalCount}, autoLock=${next.autoLockGranted})"
        )
    }

    // Re-evaluate automatically whenever user returns from Xiaomi / Android Settings screens
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshSnapshot()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    // Un-skippable until mandatory permissions are granted
    BackHandler(enabled = !snapshot.allMandatoryGranted) {
        feedbackBanner = "يرجى إكمال تفعيل جميع الصلاحيات الإلزامية لتشغيل ميزات نَسَق دِك كاملة دون أخطاء."
    }

    val batchRuntimeLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        refreshSnapshot()
    }

    val singleRuntimeLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        refreshSnapshot()
    }

    val cards = remember(snapshot) {
        listOf(
            GatePermissionCardModel(
                id = "auto_lock",
                title = "1. صلاحية القفل التلقائي للشاشة (مهم جداً)",
                description = "تسمح لمؤقت الفيديو والمؤقت العائم بإطفاء وقفل شاشة الهاتف تلقائياً عند انتهاء الوقت.",
                icon = Icons.Default.ScreenLockPortrait,
                granted = snapshot.autoLockGranted,
                actionLabel = if (snapshot.autoLockGranted) "مفعّل ✓" else "تفعيل القفل التلقائي (بضغطة واحدة)",
                secondaryLabel = if (!snapshot.autoLockGranted) "أو عبر إمكانية الوصول" else null,
                xiaoMiHint = "على هواتف شاومي MIUI: اضغط الزر الأخضر لتفعيل «مسؤول الجهاز» مرة واحدة — يبقى محفوظاً بعد إعادة التشغيل.",
                onGrant = { LockHelper.requestDeviceAdmin(context) },
                onSecondary = { LockHelper.openAccessibilitySettings(context) }
            ),
            GatePermissionCardModel(
                id = "media",
                title = "2. صلاحية الفيديوهات والصور والملفات",
                description = "مطلوبة لتشغيل الفيديوهات المحلية، عرض معرض الصور، ووسم لقطات الشاشة.",
                icon = Icons.Default.VideoLibrary,
                granted = snapshot.mediaGranted,
                actionLabel = if (snapshot.mediaGranted) "ممنوحة ✓" else "منح صلاحية الوسائط",
                secondaryLabel = if (!snapshot.mediaGranted) "إعدادات التطبيق" else null,
                onGrant = {
                    val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        arrayOf(Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_IMAGES)
                    } else {
                        arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
                    }
                    batchRuntimeLauncher.launch(perms)
                },
                onSecondary = { LockHelper.openAppDetailsSettings(context) }
            ),
            GatePermissionCardModel(
                id = "camera",
                title = "3. صلاحية الكاميرا (الماسح المباشر)",
                description = "لقراءة أرقام الشحنات والواي فاي والهواتف بالذاكرة المؤقتة دون حفظ أي صورة.",
                icon = Icons.Default.QrCodeScanner,
                granted = snapshot.cameraGranted,
                actionLabel = if (snapshot.cameraGranted) "ممنوحة ✓" else "منح صلاحية الكاميرا",
                secondaryLabel = if (!snapshot.cameraGranted) "إعدادات التطبيق" else null,
                onGrant = { singleRuntimeLauncher.launch(Manifest.permission.CAMERA) },
                onSecondary = { LockHelper.openAppDetailsSettings(context) }
            ),
            GatePermissionCardModel(
                id = "overlay",
                title = "4. الظهور فوق التطبيقات (المؤقت العائم)",
                description = "لإظهار نافذة المؤقت المصغر فوق جميع التطبيقات والفيديو دون انقطاع.",
                icon = Icons.Default.PictureInPictureAlt,
                granted = snapshot.overlayGranted,
                actionLabel = if (snapshot.overlayGranted) "مفعّلة ✓" else "تفعيل الظهور فوق التطبيقات",
                onGrant = {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        runCatching {
                            context.startActivity(
                                Intent(
                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:${context.packageName}")
                                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }
                    }
                }
            ),
            GatePermissionCardModel(
                id = "notifications",
                title = "5. صلاحية الإشعارات والتنبيهات المباشرة",
                description = "لاستقبال إشعارات الإدارة والتحديثات ورنين المهام المجدولة.",
                icon = Icons.Default.NotificationsActive,
                granted = snapshot.notificationsGranted,
                actionLabel = if (snapshot.notificationsGranted) "مفعّلة ✓" else "تفعيل الإشعارات",
                onGrant = {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        singleRuntimeLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }
            ),
            GatePermissionCardModel(
                id = "exact_alarm",
                title = "6. صلاحية منبه المهام الدقيق (رنين المكالمات)",
                description = "تضمن رنين منبه المهام في الثانية المحددة تماماً حتى مع إطفاء الشاشة.",
                icon = Icons.Default.Alarm,
                granted = snapshot.exactAlarmGranted,
                actionLabel = if (snapshot.exactAlarmGranted) "مفعّلة ✓" else "تفعيل المنبه الدقيق",
                onGrant = {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        runCatching {
                            context.startActivity(
                                Intent(
                                    Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                                    Uri.parse("package:${context.packageName}")
                                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }.onFailure {
                            LockHelper.openAppDetailsSettings(context)
                        }
                    }
                }
            ),
            GatePermissionCardModel(
                id = "install_updates",
                title = "7. صلاحية تثبيت التحديثات المباشرة",
                description = "تتيح تثبيت التحديثات الإجبارية الرسمية داخل التطبيق مباشرة بضغطة زر.",
                icon = Icons.Default.SystemUpdate,
                granted = snapshot.installPackagesGranted,
                actionLabel = if (snapshot.installPackagesGranted) "مفعّلة ✓" else "السماح بتثبيت التحديثات",
                onGrant = {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        runCatching {
                            context.startActivity(
                                Intent(
                                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    Uri.parse("package:${context.packageName}")
                                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }
                    }
                }
            ),
            GatePermissionCardModel(
                id = "microphone",
                title = "8. صلاحية الميكروفون (المذكرة الصوتية المحلية)",
                description = "تسمح بتسجيل المذكرات الصوتية محلياً (M4A) بدون إنترنت وتحويلها لنص.",
                icon = Icons.Default.Mic,
                granted = snapshot.microphoneGranted,
                actionLabel = if (snapshot.microphoneGranted) "ممنوحة ✓" else "منح صلاحية الميكروفون",
                secondaryLabel = if (!snapshot.microphoneGranted) "إعدادات التطبيق" else null,
                onGrant = { singleRuntimeLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                onSecondary = { LockHelper.openAppDetailsSettings(context) }
            ),
            GatePermissionCardModel(
                id = "battery_opt",
                title = "استثناء توفير البطارية (موصى به جداً)",
                description = "يمنع Android/MIUI من إغلاق المتصفح الذكي والمنبه العائم أثناء عملهما في الخلفية.",
                icon = Icons.Default.BatteryChargingFull,
                granted = snapshot.batteryExempt,
                actionLabel = if (snapshot.batteryExempt) "مستثنى ✓" else "فتح استثناء البطارية",
                onGrant = {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        runCatching {
                            context.startActivity(
                                Intent(
                                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                    Uri.parse("package:${context.packageName}")
                                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }.onFailure { LockHelper.openAppDetailsSettings(context) }
                    }
                }
            )
        )
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = NasaqObsidian
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = NasaqSurface),
                    shape = RoundedCornerShape(22.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.5.dp, if (snapshot.allMandatoryGranted) Color(0xFF10B981) else NasaqTeal, RoundedCornerShape(22.dp))
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(56.dp)
                                .clip(CircleShape)
                                .background(
                                    if (snapshot.allMandatoryGranted) Color(0xFF10B981).copy(alpha = 0.2f)
                                    else NasaqTeal.copy(alpha = 0.16f)
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = if (snapshot.allMandatoryGranted) Icons.Default.VerifiedUser else Icons.Default.Security,
                                contentDescription = null,
                                tint = if (snapshot.allMandatoryGranted) Color(0xFF34D399) else NasaqTeal,
                                modifier = Modifier.size(30.dp)
                            )
                        }

                        Text(
                            text = "تهيئة الصلاحيات الإلزامية — نَسَق دِك",
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White,
                            textAlign = TextAlign.Center
                        )

                        Text(
                            text = "تُمنح صلاحيات الكاميرا والوسائط والميكروفون والإشعارات بنافذة فورية داخل التطبيق، بينما يفرض نظام أندرويد فتح شاشة الإعدادات للصلاحيات الخاصة (الظهور العائم، إمكانية الوصول، المنبه الدقيق، وتثبيت التحديثات) لحماية المستخدم.",
                            fontSize = 11.5.sp,
                            color = NasaqMuted,
                            textAlign = TextAlign.Center,
                            lineHeight = 17.sp
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "التقدم: ${snapshot.grantedCount} من ${snapshot.totalCount} صلاحيات",
                                color = if (snapshot.allMandatoryGranted) Color(0xFF34D399) else NasaqGold,
                                fontWeight = FontWeight.Bold,
                                fontSize = 13.sp
                            )
                            Text(
                                text = "${((snapshot.grantedCount * 100f) / snapshot.totalCount).toInt()}%",
                                color = NasaqTeal,
                                fontWeight = FontWeight.Bold,
                                fontSize = 13.sp
                            )
                        }

                        LinearProgressIndicator(
                            progress = { (snapshot.grantedCount.toFloat() / snapshot.totalCount).coerceIn(0f, 1f) },
                            color = if (snapshot.allMandatoryGranted) Color(0xFF10B981) else NasaqTeal,
                            trackColor = Color(0xFF1E293B),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(8.dp)
                                .clip(RoundedCornerShape(4.dp))
                        )

                        if (snapshot.runtimePermissionsMissing) {
                            Button(
                                onClick = {
                                    batchRuntimeLauncher.launch(PermissionsGateHelper.runtimePermissionsList())
                                },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = NasaqTeal,
                                    contentColor = Color(0xFF041311)
                                ),
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(Icons.Default.DoneAll, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    "منح الكاميرا والوسائط والميكروفون والإشعارات دفعة واحدة",
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 11.5.sp
                                )
                            }
                        }

                        feedbackBanner?.let { msg ->
                            Text(
                                text = msg,
                                color = NasaqGold,
                                fontSize = 12.sp,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }
            }

            items(cards, key = { it.id }) { card ->
                val borderColor = if (card.granted) Color(0xFF10B981) else Color(0xFF334155)
                val containerColor = if (card.granted) Color(0xFF08221D) else NasaqSurface
                Card(
                    colors = CardDefaults.cardColors(containerColor = containerColor),
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, borderColor, RoundedCornerShape(18.dp))
                ) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                                Icon(
                                    imageVector = card.icon,
                                    contentDescription = null,
                                    tint = if (card.granted) Color(0xFF34D399) else NasaqGold,
                                    modifier = Modifier.size(22.dp)
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = card.title,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp,
                                    color = Color.White
                                )
                            }
                            if (card.granted) {
                                Icon(
                                    imageVector = Icons.Default.CheckCircle,
                                    contentDescription = "ممنوح",
                                    tint = Color(0xFF34D399),
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                        }

                        Text(
                            text = card.description,
                            fontSize = 12.sp,
                            color = Color(0xFFCBD5E1),
                            lineHeight = 17.sp
                        )

                        card.xiaoMiHint?.takeIf { !card.granted }?.let { hint ->
                            Text(
                                text = hint,
                                fontSize = 11.sp,
                                color = NasaqGold
                            )
                        }

                        if (!card.granted) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Button(
                                    onClick = card.onGrant,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = NasaqTeal,
                                        contentColor = Color(0xFF041311)
                                    ),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text(card.actionLabel, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                                }
                                if (card.secondaryLabel != null && card.onSecondary != null) {
                                    OutlinedButton(onClick = card.onSecondary) {
                                        Text(card.secondaryLabel, fontSize = 11.sp)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            item {
                Button(
                    onClick = {
                        refreshSnapshot()
                        if (snapshot.allMandatoryGranted) {
                            PermissionsGateHelper.markGateCompletedOnce(context)
                            onAllPermissionsVerified()
                        } else {
                            feedbackBanner = "متبقٍ ${snapshot.totalCount - snapshot.grantedCount} صلاحية غير مفعلة — فعّلها بالأعلى ثم اضغط متابعة."
                        }
                    },
                    enabled = snapshot.allMandatoryGranted,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (snapshot.allMandatoryGranted) Color(0xFF10B981) else Color(0xFF334155),
                        contentColor = Color(0xFF021F17),
                        disabledContainerColor = Color(0xFF1E293B),
                        disabledContentColor = Color(0xFF64748B)
                    ),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp)
                ) {
                    Icon(
                        imageVector = if (snapshot.allMandatoryGranted) Icons.Default.CheckCircle else Icons.Default.Lock,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = if (snapshot.allMandatoryGranted) "تم تفعيل جميع الصلاحيات — دخول إلى التطبيق ✓"
                        else "أكمل تفعيل الصلاحيات أعلاه للمتابعة (${snapshot.grantedCount}/${snapshot.totalCount})",
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp
                    )
                }
                if (!snapshot.allMandatoryGranted && !snapshot.autoLockGranted && snapshot.mediaGranted && snapshot.cameraGranted) {
                    Spacer(Modifier.height(8.dp))
                    TextButton(
                        onClick = {
                            PermissionsGateHelper.markGateCompletedOnce(context)
                            onAllPermissionsVerified()
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "متابعة مؤقتاً إلى التطبيق (القفل التلقائي فقط غير مفعّل)",
                            color = NasaqGold,
                            fontSize = 12.sp
                        )
                    }
                }
                Spacer(Modifier.height(20.dp))
            }
        }
    }
}

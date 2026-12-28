package app.nasaqdeck.android.ui.screens

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.provider.Settings
import android.telephony.TelephonyManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.nasaqdeck.android.ui.theme.*

data class NetworkSnapshotInfo(
    val operatorName: String,
    val simStateLabel: String,
    val transportLabel: String,
    val isRoaming: Boolean,
    val isAirplaneMode: Boolean
)

/**
 * Hidden Android Network Mode / Radio Info shortcut utility (4G / 5G / LTE).
 * Smart fallback chain across AOSP, Android 11-15, Xiaomi/MIUI, Samsung, and MediaTek paths.
 * Supports Arabic & English labels transparently.
 */
@Composable
fun NetworkModeScreen(onBack: (() -> Unit)? = null) {
    val context = LocalContext.current
    var englishMode by remember { mutableStateOf(false) }
    var statusMsg by remember { mutableStateOf<String?>(null) }
    var snapshot by remember { mutableStateOf(readNetworkSnapshot(context)) }

    fun t(ar: String, en: String) = if (englishMode) en else ar

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (onBack != null) {
                        IconButton(onClick = onBack) {
                            Icon(Icons.Default.ArrowBack, contentDescription = t("رجوع", "Back"), tint = Color.White)
                        }
                    }
                    Column {
                        Text(
                            t("تبديل وضع الشبكة (4G / 5G)", "Network Mode Switcher (4G / 5G)"),
                            fontWeight = FontWeight.Bold,
                            fontSize = 17.sp,
                            color = Color.White
                        )
                        Text(
                            t("الوصول الفوري لقوائم معلومات الراديو المخفية", "Direct access to hidden Radio Info menus"),
                            fontSize = 11.sp,
                            color = NasaqMuted
                        )
                    }
                }
                FilterChip(
                    selected = englishMode,
                    onClick = { englishMode = !englishMode },
                    label = { Text(if (englishMode) "العربية" else "EN", fontSize = 11.sp) }
                )
            }
        }

        // Live network snapshot card
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = NasaqSurface),
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, NasaqTeal.copy(alpha = 0.35f), RoundedCornerShape(18.dp))
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.SignalCellularAlt, null, tint = NasaqTeal)
                            Spacer(Modifier.width(8.dp))
                            Text(t("حالة الاتصال الحالية", "Current Connection"), fontWeight = FontWeight.Bold)
                        }
                        IconButton(onClick = {
                            snapshot = readNetworkSnapshot(context)
                            statusMsg = t("تم تحديث معلومات الشبكة ✓", "Network info refreshed ✓")
                        }) {
                            Icon(Icons.Default.Refresh, contentDescription = t("تحديث", "Refresh"), tint = NasaqGold, modifier = Modifier.size(18.dp))
                        }
                    }
                    InfoRow(t("المشغّل (Carrier):", "Carrier:"), snapshot.operatorName)
                    InfoRow(t("نوع الاتصال:", "Transport:"), snapshot.transportLabel)
                    InfoRow(t("حالة الشريحة (SIM):", "SIM State:"), snapshot.simStateLabel)
                    InfoRow(
                        t("التجوال / وضع الطيران:", "Roaming / Airplane:"),
                        "${if (snapshot.isRoaming) t("تجوال مفعّل", "Roaming ON") else t("محلي", "Domestic")} · " +
                            if (snapshot.isAirplaneMode) t("الطيران مفعّل", "Airplane ON") else t("الطيران متوقف", "Airplane OFF")
                    )
                }
            }
        }

        // Primary one-tap hidden Radio Info button
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF0C2633)),
                shape = RoundedCornerShape(20.dp)
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        t("فرض أوضاع الإشارة (LTE Only / NR / 5G)", "Force Signal Modes (LTE Only / NR / 5G)"),
                        fontWeight = FontWeight.Bold,
                        color = NasaqGold,
                        fontSize = 15.sp
                    )
                    Text(
                        t(
                            "يجرّب تلقائياً عدة مسارات نظام مخفية متوافقة مع هاتفك للوصول لقائمة Radio Info (تغيير Preferred Network Type).",
                            "Automatically cycles through multiple hidden Android Radio Info system paths compatible with your device."
                        ),
                        color = Color(0xFFCBD5E1),
                        fontSize = 12.sp,
                        lineHeight = 18.sp
                    )
                    Button(
                        onClick = {
                            val opened = launchHiddenRadioInfo(context)
                            statusMsg = if (opened != null) {
                                t("تم فتح القائمة عبر: $opened ✓", "Opened menu via: $opened ✓")
                            } else {
                                t(
                                    "الشركة المصنّعة لهذا الهاتف حجبت قائمة Radio Info المخفية. جرّب اختصار «إعدادات الشبكة الخلوية» أدناه.",
                                    "Your OEM/carrier hides the Radio Info activity. Try the Cellular Network shortcut below."
                                )
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = NasaqTeal, contentColor = Color(0xFF041311)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp)
                    ) {
                        Icon(Icons.Default.NetworkCell, null, Modifier.size(20.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            t("فتح قائمة Radio Info المخفية (4G / 5G)", "Open Hidden Radio Info (4G / 5G)"),
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp
                        )
                    }
                }
            }
        }

        // Additional smart hidden shortcuts
        item {
            Text(
                t("اختصارات النظام المتقدمة", "Advanced System Shortcuts"),
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp,
                color = Color.White,
                modifier = Modifier.padding(top = 4.dp)
            )
        }

        item {
            ShortcutActionCard(
                icon = Icons.Default.Tune,
                title = t("قائمة إعدادات الاختبار (Testing Settings)", "Testing Settings Menu"),
                subtitle = t("فتح شاشة الفحص المخفية (معلومات الهاتف / الاستخدام / الواي فاي)", "Open hidden Android Testing screen"),
                onClick = {
                    val ok = tryLaunchIntents(context, listOf(
                        Intent().setComponent(ComponentName("com.android.settings", "com.android.settings.TestingSettings")),
                        Intent("android.intent.action.MAIN").setClassName("com.android.settings", "com.android.settings.Settings\$TestingSettingsActivity"),
                        Intent("android.intent.action.MAIN").setClassName("com.android.settings", "com.android.settings.SubSettings")
                    ))
                    statusMsg = if (ok != null) t("تم فتح إعدادات الاختبار ✓", "Opened Testing Settings ✓")
                    else t("غير متاح على هذا الطراز — استخدم زر Radio Info.", "Unavailable on this ROM — try Radio Info.")
                }
            )
        }

        item {
            ShortcutActionCard(
                icon = Icons.Default.SimCard,
                title = t("إعدادات الشبكة الخلوية واختيار 4G/5G", "Mobile Network & Preferred Mode"),
                subtitle = t("الشاشة الرسمية لاختيار نوع الشبكة ومشغل الاتصالات", "Official mobile network operator & mode settings"),
                onClick = {
                    val ok = tryLaunchIntents(context, listOf(
                        Intent(Settings.ACTION_NETWORK_OPERATOR_SETTINGS),
                        Intent(Settings.ACTION_DATA_ROAMING_SETTINGS),
                        Intent(Settings.ACTION_WIRELESS_SETTINGS)
                    ))
                    statusMsg = if (ok != null) t("تم فتح إعدادات الشبكة الخلوية ✓", "Opened Mobile Network settings ✓")
                    else t("تعذر فتح إعدادات الشبكة على هذا الجهاز.", "Could not open network settings.")
                }
            )
        }

        item {
            ShortcutActionCard(
                icon = Icons.Default.Public,
                title = t("إعدادات تجوال البيانات (Data Roaming)", "Data Roaming Settings"),
                subtitle = t("وصول فوري لتفعيل أو ضبط تجوال البيانات اللاسلكية", "Instant shortcut to native data roaming settings"),
                onClick = {
                    val ok = tryLaunchIntents(context, listOf(
                        Intent(Settings.ACTION_DATA_ROAMING_SETTINGS),
                        Intent(Settings.ACTION_NETWORK_OPERATOR_SETTINGS)
                    ))
                    statusMsg = if (ok != null) t("تم فتح تجوال البيانات ✓", "Opened Data Roaming ✓")
                    else t("غير متاح على هذا الجهاز.", "Unavailable on this device.")
                }
            )
        }

        item {
            ShortcutActionCard(
                icon = Icons.Default.Router,
                title = t("نقاط الوصول (APN Settings)", "Access Point Names (APN)"),
                subtitle = t("ضبط أو إصلاح إعدادات الإنترنت وAPN الخاصة بالمشغل", "Configure carrier APN settings"),
                onClick = {
                    val ok = tryLaunchIntents(context, listOf(
                        Intent(Settings.ACTION_APN_SETTINGS),
                        Intent(Settings.ACTION_DATA_ROAMING_SETTINGS)
                    ))
                    statusMsg = if (ok != null) t("تم فتح إعدادات APN ✓", "Opened APN Settings ✓")
                    else t("غير متاح على هذا الجهاز.", "Unavailable on this device.")
                }
            )
        }

        statusMsg?.let { msg ->
            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF0E1B2E), RoundedCornerShape(14.dp))
                        .padding(12.dp)
                ) {
                    Text(msg, color = NasaqTeal, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }

        item {
            Text(
                t(
                    "ملاحظة: يعتمد توفر القوائم المخفية على الشركة المصنّعة للهاتف (Xiaomi / Samsung / Realme / Pixel)، إصدار أندرويد، وقيود شركة الاتصالات.",
                    "Note: Availability of hidden menus depends entirely on your device manufacturer, Android version, and carrier restrictions."
                ),
                color = NasaqMuted,
                fontSize = 11.sp,
                lineHeight = 16.sp,
                modifier = Modifier.padding(horizontal = 4.dp)
            )
            Spacer(Modifier.height(22.dp))
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, color = NasaqMuted, fontSize = 12.sp)
        Text(value, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun ShortcutActionCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = NasaqSurfaceAlt),
        shape = RoundedCornerShape(16.dp),
        onClick = onClick,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(icon, null, tint = NasaqTeal, modifier = Modifier.size(24.dp))
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(title, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                Text(subtitle, color = NasaqMuted, fontSize = 11.sp)
            }
            Icon(Icons.Default.ChevronLeft, null, tint = NasaqMuted)
        }
    }
}

private fun launchHiddenRadioInfo(context: Context): String? {
    val candidates = listOf(
        Intent(Intent.ACTION_MAIN).setComponent(ComponentName("com.android.phone", "com.android.phone.settings.RadioInfo")),
        Intent(Intent.ACTION_MAIN).setComponent(ComponentName("com.android.settings", "com.android.settings.RadioInfo")),
        Intent(Intent.ACTION_MAIN).setComponent(ComponentName("com.android.phone", "com.android.phone.RadioInfo")),
        Intent(Intent.ACTION_MAIN).setComponent(ComponentName("com.android.settings", "com.android.settings.TestingSettings")),
        Intent(Intent.ACTION_MAIN).setComponent(ComponentName("com.mediatek.engineermode", "com.mediatek.engineermode.EngineerMode")),
        Intent(Intent.ACTION_MAIN).setComponent(ComponentName("com.miui.cit", "com.miui.cit.home.HomeActivity")),
        Intent(Settings.ACTION_DATA_ROAMING_SETTINGS),
        Intent(Settings.ACTION_NETWORK_OPERATOR_SETTINGS)
    )
    return tryLaunchIntents(context, candidates)
}

private fun tryLaunchIntents(context: Context, intents: List<Intent>): String? {
    for (intent in intents) {
        val launched = runCatching {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        }.getOrDefault(false)
        if (launched) {
            return intent.component?.shortClassName ?: intent.action ?: "Settings"
        }
    }
    return null
}

private fun readNetworkSnapshot(context: Context): NetworkSnapshotInfo {
    val tm = runCatching { context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager }.getOrNull()
    val operator = tm?.networkOperatorName?.takeIf { it.isNotBlank() }
        ?: tm?.simOperatorName?.takeIf { it.isNotBlank() }
        ?: "غير متاح / غير متصل بشريحة"
    val simState = when (tm?.simState) {
        TelephonyManager.SIM_STATE_READY -> "جاهزة (Ready)"
        TelephonyManager.SIM_STATE_ABSENT -> "غير موجودة (Absent)"
        TelephonyManager.SIM_STATE_PIN_REQUIRED -> "مقفلة برمز PIN"
        TelephonyManager.SIM_STATE_NETWORK_LOCKED -> "مقفلة على الشبكة"
        else -> "غير محددة"
    }
    val cm = runCatching { context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager }.getOrNull()
    val transport = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && cm != null) {
        val net = cm.activeNetwork
        val caps = cm.getNetworkCapabilities(net)
        when {
            caps == null -> "غير متصل"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "بيانات خلوية (Cellular)"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            else -> "متصل"
        }
    } else {
        "نشط"
    }
    val roaming = runCatching { tm?.isNetworkRoaming == true }.getOrDefault(false)
    val airplane = runCatching {
        Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0
    }.getOrDefault(false)
    return NetworkSnapshotInfo(operator, simState, transport, roaming, airplane)
}

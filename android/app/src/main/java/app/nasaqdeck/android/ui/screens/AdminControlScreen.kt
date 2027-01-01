package app.nasaqdeck.android.ui.screens

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.nasaqdeck.android.admin.FirebaseAdminRestClient
import app.nasaqdeck.android.admin.RemoteForceUpdateState
import app.nasaqdeck.android.admin.ServiceAccountCredentials
import app.nasaqdeck.android.ui.theme.*
import kotlinx.coroutines.launch

private const val PREF_ADMIN_CONFIG = "nasaq_admin_secret_prefs_v1"
private const val KEY_SA_JSON = "service_account_json"
private const val KEY_BUCKET = "storage_bucket"

@Composable
fun AdminControlScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { context.getSharedPreferences(PREF_ADMIN_CONFIG, Context.MODE_PRIVATE) }

    var savedSaJson by remember { mutableStateOf(prefs.getString(KEY_SA_JSON, "") ?: "") }
    var saJsonDraft by remember { mutableStateOf(savedSaJson) }
    var bucketName by remember {
        mutableStateOf(
            prefs.getString(KEY_BUCKET, FirebaseAdminRestClient.DEFAULT_STORAGE_BUCKET)
                ?: FirebaseAdminRestClient.DEFAULT_STORAGE_BUCKET
        )
    }
    var showCredentialsEditor by remember { mutableStateOf(savedSaJson.isBlank()) }

    val parsedCreds: ServiceAccountCredentials? = remember(savedSaJson) {
        if (savedSaJson.isBlank()) null
        else FirebaseAdminRestClient.parseServiceAccount(savedSaJson).getOrNull()
    }

    var connectionStatus by remember { mutableStateOf<String?>(null) }
    var testingConn by remember { mutableStateOf(false) }

    // 1. Broadcast Notification State
    var notifTitle by remember { mutableStateOf("تحديث هام من نَسَق دِك") }
    var notifBody by remember { mutableStateOf("") }
    var notifTriggersForceUpdate by remember { mutableStateOf(false) }
    var sendingNotif by remember { mutableStateOf(false) }
    var notifResult by remember { mutableStateOf<String?>(null) }

    // 2. APK Upload & Force Update State
    var pickedApkUri by remember { mutableStateOf<Uri?>(null) }
    var pickedApkName by remember { mutableStateOf<String?>(null) }
    var uploadingApk by remember { mutableStateOf(false) }
    var uploadPercent by remember { mutableIntStateOf(0) }
    var uploadResult by remember { mutableStateOf<String?>(null) }

    var forceUpdateEnabled by remember { mutableStateOf(true) }
    var minVersionCodeText by remember { mutableStateOf("10023") }
    var latestVersionName by remember { mutableStateOf("1.9.10") }
    var apkDownloadUrl by remember {
        mutableStateOf("https://github.com/sdxdxa56-design/jdjsjsh/releases/latest/download/NasaqDeck-v1.9.5-release.apk")
    }
    var apkpureStoreUrl by remember { mutableStateOf("https://apkpure.com/ar/p/app.nasaqdeck.android") }
    var releaseNotes by remember {
        mutableStateOf("يتوفر إصدار جديد من نَسَق دِك يتضمن تحسينات مهمة وصلاحيات كاملة. يرجى التحديث للمتابعة.")
    }
    var publishingConfig by remember { mutableStateOf(false) }
    var configResult by remember { mutableStateOf<String?>(null) }

    val saJsonPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            }.getOrNull()?.let { text ->
                saJsonDraft = text
                FirebaseAdminRestClient.parseServiceAccount(text)
                    .onSuccess { creds ->
                        prefs.edit().putString(KEY_SA_JSON, text).apply()
                        savedSaJson = text
                        showCredentialsEditor = false
                        connectionStatus = "تم ربط مفتاح المطور بنجاح لمشروع: ${creds.projectId} ✓"
                    }
                    .onFailure { err ->
                        connectionStatus = "الملف غير صالح: ${err.message}"
                    }
            }
        }
    }

    val apkPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            pickedApkUri = uri
            pickedApkName = FirebaseAdminRestClient.queryDisplayName(context, uri)
            uploadResult = null
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Header & Firebase Connection Card
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = NasaqSurface),
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(
                        1.dp,
                        if (parsedCreds != null) Color(0xFF10B981) else NasaqGold,
                        RoundedCornerShape(20.dp)
                    )
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.AdminPanelSettings, null, tint = NasaqGold, modifier = Modifier.size(26.dp))
                            Spacer(Modifier.width(8.dp))
                            Column {
                                Text("لوحة تحكم المطور المستقلة", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                                Text(
                                    text = if (parsedCreds != null) {
                                        "متصل بمشروع: ${parsedCreds.projectId}"
                                    } else {
                                        "بانتظار ربط مفتاح Firebase Service Account"
                                    },
                                    color = if (parsedCreds != null) Color(0xFF34D399) else NasaqGold,
                                    fontSize = 12.sp
                                )
                            }
                        }
                        TextButton(onClick = { showCredentialsEditor = !showCredentialsEditor }) {
                            Text(if (showCredentialsEditor) "إخفاء" else "إعداد المفتاح", fontSize = 12.sp)
                        }
                    }

                    if (showCredentialsEditor || parsedCreds == null) {
                        Text(
                            text = "من console.firebase.google.com افتح إعدادات المشروع ← حسابات الخدمة (Service accounts) ← إنشاء مفتاح خاص جديد (Generate new private key) ثم اختر الملف أو الصقه هنا (يُحفظ داخل جهازك فقط):",
                            color = NasaqMuted,
                            fontSize = 12.sp,
                            lineHeight = 17.sp
                        )

                        OutlinedButton(
                            onClick = { saJsonPicker.launch(arrayOf("application/json", "*/*")) },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Default.FileOpen, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("اختيار ملف Service Account JSON من الهاتف")
                        }

                        OutlinedTextField(
                            value = saJsonDraft,
                            onValueChange = { saJsonDraft = it },
                            label = { Text("أو الصق محتوى ملف JSON هنا") },
                            minLines = 3,
                            maxLines = 5,
                            modifier = Modifier.fillMaxWidth()
                        )

                        OutlinedTextField(
                            value = bucketName,
                            onValueChange = { bucketName = it },
                            label = { Text("Firebase Storage Bucket") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    FirebaseAdminRestClient.parseServiceAccount(saJsonDraft)
                                        .onSuccess { creds ->
                                            prefs.edit()
                                                .putString(KEY_SA_JSON, saJsonDraft.trim())
                                                .putString(KEY_BUCKET, bucketName.trim())
                                                .apply()
                                            savedSaJson = saJsonDraft.trim()
                                            showCredentialsEditor = false
                                            connectionStatus = "تم حفظ وربط مشروع ${creds.projectId} ✓"
                                        }
                                        .onFailure { err ->
                                            connectionStatus = "خطأ في الملف: ${err.message}"
                                        }
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("حفظ وربط المفتاح")
                            }

                            if (parsedCreds != null) {
                                OutlinedButton(
                                    onClick = {
                                        prefs.edit().remove(KEY_SA_JSON).apply()
                                        savedSaJson = ""
                                        saJsonDraft = ""
                                        connectionStatus = "تم مسح المفتاح من الجهاز."
                                    }
                                ) {
                                    Text("مسح", color = Color(0xFFF87171))
                                }
                            }
                        }
                    } else {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = {
                                    val creds = parsedCreds ?: return@OutlinedButton
                                    testingConn = true
                                    connectionStatus = null
                                    scope.launch {
                                        val res = FirebaseAdminRestClient.fetchRemoteConfigState(creds)
                                        testingConn = false
                                        res.onSuccess { rc ->
                                            forceUpdateEnabled = rc.forceUpdateEnabled
                                            minVersionCodeText = rc.minRequiredVersionCode.toString()
                                            latestVersionName = rc.latestVersionName
                                            if (rc.updateApkUrl.isNotBlank()) apkDownloadUrl = rc.updateApkUrl
                                            if (rc.apkpureStoreUrl.isNotBlank()) apkpureStoreUrl = rc.apkpureStoreUrl
                                            if (rc.releaseNotes.isNotBlank()) releaseNotes = rc.releaseNotes
                                            connectionStatus = "الاتصال ممتاز ✓ تم جلب إعدادات Remote Config الحالية (${rc.latestVersionName})."
                                        }.onFailure { err ->
                                            connectionStatus = "تنبيه الاتصال: ${err.message}"
                                        }
                                    }
                                },
                                enabled = !testingConn,
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.Sync, null, Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(if (testingConn) "جاري الفحص..." else "مزامنة الإعدادات الحالية", fontSize = 12.sp)
                            }
                        }
                    }

                    connectionStatus?.let { msg ->
                        Text(msg, color = NasaqTeal, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }

        // Section 1: Send Broadcast Notification to All Users (topic: all_users)
        item {
            Card(colors = CardDefaults.cardColors(containerColor = NasaqSurface), shape = RoundedCornerShape(20.dp)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.NotificationsActive, null, tint = NasaqTeal)
                        Spacer(Modifier.width(8.dp))
                        Text("إرسال إشعار جماعي لجميع المستخدمين", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    }
                    Text(
                        "يصل الإشعار فوراً إلى جميع هواتف المستخدمين المشتركين في موضوع all_users عبر Firebase Cloud Messaging.",
                        color = NasaqMuted,
                        fontSize = 12.sp
                    )

                    OutlinedTextField(
                        value = notifTitle,
                        onValueChange = { notifTitle = it },
                        label = { Text("عنوان الإشعار") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    OutlinedTextField(
                        value = notifBody,
                        onValueChange = { notifBody = it },
                        label = { Text("نص الإشعار الذي سيظهر للمستخدمين") },
                        minLines = 3,
                        modifier = Modifier.fillMaxWidth()
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("إرفاق تنبيه فحص التحديث الإجباري فوراً", fontSize = 12.sp, color = NasaqGold)
                        Switch(
                            checked = notifTriggersForceUpdate,
                            onCheckedChange = { notifTriggersForceUpdate = it }
                        )
                    }

                    Button(
                        onClick = {
                            val creds = parsedCreds
                            if (creds == null) {
                                notifResult = "اربط ملف Service Account JSON أولاً بالأعلى."
                                return@Button
                            }
                            if (notifTitle.isBlank() || notifBody.isBlank()) {
                                notifResult = "اكتب عنوان ونص الإشعار قبل الإرسال."
                                return@Button
                            }
                            sendingNotif = true
                            notifResult = null
                            scope.launch {
                                val res = FirebaseAdminRestClient.sendBroadcastNotification(
                                    creds = creds,
                                    title = notifTitle.trim(),
                                    body = notifBody.trim(),
                                    triggerForceUpdateRefresh = notifTriggersForceUpdate
                                )
                                sendingNotif = false
                                res.onSuccess {
                                    notifResult = "تم إرسال الإشعار الجماعي بنجاح إلى جميع المستخدمين ✓"
                                    notifBody = ""
                                }.onFailure { err ->
                                    notifResult = err.message ?: "فشل الإرسال"
                                }
                            }
                        },
                        enabled = !sendingNotif,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = NasaqTeal,
                            contentColor = Color(0xFF041311)
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                    ) {
                        Icon(Icons.Default.Send, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            if (sendingNotif) "جاري الإرسال..." else "إرسال الإشعار لجميع المستخدمين الآن",
                            fontWeight = FontWeight.Bold
                        )
                    }

                    notifResult?.let { msg ->
                        Text(msg, color = NasaqGold, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }

        // Section 2: Upload APK to Firebase Storage + Trigger Mandatory Force Update
        item {
            Card(colors = CardDefaults.cardColors(containerColor = NasaqSurface), shape = RoundedCornerShape(20.dp)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.CloudUpload, null, tint = NasaqGold)
                        Spacer(Modifier.width(8.dp))
                        Text("رفع نسخة APK وتفعيل التحديث الإجباري", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    }
                    Text(
                        "ارفع ملف APK الجديد من هاتفك إلى Firebase Storage، وسيتم تعبئة رابطه تلقائياً لإلزام جميع المستخدمين بالتحديث بسهم التنزيل أو APKPure.",
                        color = NasaqMuted,
                        fontSize = 12.sp
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { apkPicker.launch(arrayOf("application/vnd.android.package-archive", "*/*")) },
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Default.AttachFile, null, Modifier.size(17.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(pickedApkName ?: "اختيار ملف APK من الهاتف", fontSize = 12.sp, maxLines = 1)
                        }

                        Button(
                            onClick = {
                                val creds = parsedCreds
                                val uri = pickedApkUri
                                if (creds == null || uri == null) {
                                    uploadResult = "اربط مفتاح Firebase واختر ملف APK أولاً."
                                    return@Button
                                }
                                uploadingApk = true
                                uploadPercent = 0
                                uploadResult = null
                                val cleanName = (pickedApkName ?: "NasaqDeck-update.apk").replace(" ", "_")
                                val objPath = "releases/$cleanName"
                                scope.launch {
                                    val res = FirebaseAdminRestClient.uploadApkToFirebaseStorage(
                                        context = context,
                                        creds = creds,
                                        bucketName = bucketName,
                                        apkUri = uri,
                                        objectPath = objPath,
                                        onProgress = { pct, _, _ -> uploadPercent = pct }
                                    )
                                    uploadingApk = false
                                    res.onSuccess { url ->
                                        apkDownloadUrl = url
                                        uploadResult = "تم رفع النسخة إلى Firebase Storage وتجهيز رابط التحميل المباشر ✓"
                                    }.onFailure { err ->
                                        uploadResult = err.message ?: "فشل رفع الملف"
                                    }
                                }
                            },
                            enabled = pickedApkUri != null && !uploadingApk
                        ) {
                            Text(if (uploadingApk) "جاري الرفع..." else "رفع APK")
                        }
                    }

                    if (uploadingApk || uploadPercent > 0) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("تقدم رفع ملف APK:", fontSize = 11.sp, color = NasaqMuted)
                                Text(
                                    if (uploadPercent >= 0) "$uploadPercent%" else "جاري الرفع...",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = NasaqTeal
                                )
                            }
                            LinearProgressIndicator(
                                progress = { if (uploadPercent >= 0) (uploadPercent / 100f).coerceIn(0f, 1f) else 0.5f },
                                color = NasaqTeal,
                                trackColor = Color(0xFF1E293B),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(7.dp)
                                    .clip(RoundedCornerShape(4.dp))
                            )
                        }
                    }

                    uploadResult?.let { msg ->
                        Text(msg, color = NasaqTeal, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }

                    HorizontalDivider(color = Color(0xFF1E293B))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("تفعيل التحديث الإجباري (يمنع التشغيل حتى التحديث)", fontWeight = FontWeight.Bold, fontSize = 13.sp, color = Color.White)
                        Switch(checked = forceUpdateEnabled, onCheckedChange = { forceUpdateEnabled = it })
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = minVersionCodeText,
                            onValueChange = { minVersionCodeText = it.filter(Char::isDigit) },
                            label = { Text("أقل versionCode مسموح") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = latestVersionName,
                            onValueChange = { latestVersionName = it },
                            label = { Text("اسم الإصدار (مثلاً 1.9.1)") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    val currentLatestKnown = 10018L
                    val parsedMinCode = minVersionCodeText.toLongOrNull() ?: 0L
                    if (forceUpdateEnabled && parsedMinCode <= currentLatestKnown) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                "⚠ سبب عدم ظهور شاشة التحديث: الرقم ($parsedMinCode) أقل من أو يساوي إصدار التطبيق المثبت حالياً ($currentLatestKnown — v1.9.5)! لإجبار المستخدمين على التحديث يجب أن يكون أقل versionCode أكبر من $currentLatestKnown (مثلاً 10019).",
                                color = Color(0xFFFBBF24),
                                fontSize = 11.sp,
                                lineHeight = 16.sp
                            )
                            OutlinedButton(
                                onClick = {
                                    minVersionCodeText = (currentLatestKnown + 1L).toString()
                                    if (latestVersionName == "1.9.5" || latestVersionName == "1.9.4" || latestVersionName == "1.9.2" || latestVersionName.isBlank()) {
                                        latestVersionName = "1.9.6"
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("ضبط تلقائي لإجبار جميع المستخدمين (10019 / v1.9.6)", color = Color(0xFFFBBF24), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }

                    OutlinedTextField(
                        value = apkDownloadUrl,
                        onValueChange = { apkDownloadUrl = it },
                        label = { Text("رابط تحميل APK المباشر (للسهم)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    OutlinedTextField(
                        value = apkpureStoreUrl,
                        onValueChange = { apkpureStoreUrl = it },
                        label = { Text("رابط متجر APKPure") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    OutlinedTextField(
                        value = releaseNotes,
                        onValueChange = { releaseNotes = it },
                        label = { Text("رسالة التحديث الإجباري للمستخدمين") },
                        minLines = 2,
                        modifier = Modifier.fillMaxWidth()
                    )

                    Button(
                        onClick = {
                            val creds = parsedCreds
                            if (creds == null) {
                                configResult = "اربط ملف Service Account JSON أولاً بالأعلى."
                                return@Button
                            }
                            publishingConfig = true
                            configResult = null
                            val state = RemoteForceUpdateState(
                                forceUpdateEnabled = forceUpdateEnabled,
                                minRequiredVersionCode = minVersionCodeText.toLongOrNull() ?: 10018L,
                                latestVersionName = latestVersionName.ifBlank { "1.9.5" },
                                updateApkUrl = apkDownloadUrl,
                                apkpureStoreUrl = apkpureStoreUrl,
                                releaseNotes = releaseNotes
                            )
                            scope.launch {
                                val res = FirebaseAdminRestClient.publishRemoteConfigForceUpdate(creds, state)
                                if (res.isSuccess && forceUpdateEnabled) {
                                    // Automatically push an FCM wake-up alert so active & background devices check immediately!
                                    val pushRes = FirebaseAdminRestClient.sendBroadcastNotification(
                                        creds = creds,
                                        title = "تحديث إجباري متاح — نَسَق دِك ${state.latestVersionName}",
                                        body = state.releaseNotes.ifBlank { "يتوفر إصدار جديد من نَسَق دِك. افتح التطبيق للتحديث الآن." },
                                        triggerForceUpdateRefresh = true,
                                        forceUpdateMinCode = state.minRequiredVersionCode
                                    )
                                    publishingConfig = false
                                    configResult = if (pushRes.isSuccess) {
                                        "تم نشر التحديث الإجباري وإرسال تنبيه فوري FCM لجميع المستخدمين ✓ (minCode=${state.minRequiredVersionCode})"
                                    } else {
                                        "تم نشر التحديث الإجباري على Remote Config ✓ لكن تعذر إرسال تنبيه FCM الفوري: ${pushRes.exceptionOrNull()?.message}"
                                    }
                                } else {
                                    publishingConfig = false
                                    res.onSuccess {
                                        configResult = "تم إيقاف التحديث الإجباري ونشر الإعدادات ✓"
                                    }.onFailure { err ->
                                        configResult = err.message ?: "فشل النشر"
                                    }
                                }
                            }
                        },
                        enabled = !publishingConfig,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (forceUpdateEnabled) Color(0xFFD97706) else Color(0xFF475569),
                            contentColor = Color.White
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(50.dp)
                    ) {
                        Icon(Icons.Default.SystemUpdate, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = if (publishingConfig) "جاري النشر إلى Firebase..."
                            else if (forceUpdateEnabled) "نشر وتفعيل التحديث الإجباري الآن"
                            else "حفظ وإيقاف التحديث الإجباري",
                            fontWeight = FontWeight.Bold
                        )
                    }

                    configResult?.let { msg ->
                        Text(msg, color = NasaqGold, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }

        // Quick Console Links
        item {
            Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF0E1B2E)), shape = RoundedCornerShape(18.dp)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("اختصارات لوحة Firebase على الويب (nsrdekeks)", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { openUrl(context, "https://console.firebase.google.com/project/nsrdekeks/messaging") },
                            modifier = Modifier.weight(1f)
                        ) { Text("الإشعارات", fontSize = 11.sp) }
                        OutlinedButton(
                            onClick = { openUrl(context, "https://console.firebase.google.com/project/nsrdekeks/config") },
                            modifier = Modifier.weight(1f)
                        ) { Text("Remote Config", fontSize = 11.sp) }
                        OutlinedButton(
                            onClick = { openUrl(context, "https://console.firebase.google.com/project/nsrdekeks/storage") },
                            modifier = Modifier.weight(1f)
                        ) { Text("Storage", fontSize = 11.sp) }
                    }
                    Text(
                        "تطبيق المستخدم: app.nasaqdeck.android | تطبيق الإدارة: app.nasaqdeck.admin",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        color = NasaqMuted
                    )
                }
            }
            Spacer(Modifier.height(20.dp))
        }
    }
}

private fun openUrl(context: Context, url: String) {
    runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

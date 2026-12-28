package app.nasaqdeck.android.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.nasaqdeck.android.cloud.CloudSyncManager
import app.nasaqdeck.android.ui.theme.*
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.common.api.ApiException
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun AccountSyncScreen(onBack: (() -> Unit)? = null) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var fbUser by remember { mutableStateOf(CloudSyncManager.currentFirebaseUser(context)) }
    var googleAcc by remember { mutableStateOf(CloudSyncManager.currentGoogleAccount(context)) }
    var lastSyncMs by remember { mutableLongStateOf(CloudSyncManager.getLastSyncTimestamp(context)) }

    var emailInput by remember { mutableStateOf("") }
    var passwordInput by remember { mutableStateOf("") }
    var showPass by remember { mutableStateOf(false) }
    var isRegisterMode by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf<String?>(null) }

    val appSha1 = remember { CloudSyncManager.getAppSha1Fingerprint(context) }
    val hasWebClientId = remember { !CloudSyncManager.getConfiguredWebClientId(context).isNullOrBlank() }

    LaunchedEffect(Unit) {
        if (googleAcc == null) {
            val silentAcc = CloudSyncManager.trySilentGoogleSignIn(context)
            if (silentAcc != null) {
                googleAcc = silentAcc
                if (fbUser == null) {
                    val linked = CloudSyncManager.linkGoogleAccountToFirebase(context, silentAcc)
                    fbUser = CloudSyncManager.currentFirebaseUser(context)
                    statusText = linked.message
                }
            }
        }
    }

    val driveConsentLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        statusText = "تم منح الإذن — اضغط «رفع نسخة» أو «استعادة» الآن."
    }

    val googleSignInLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        val task = GoogleSignIn.getSignedInAccountFromIntent(res.data)
        runCatching { task.getResult(ApiException::class.java) }
            .onSuccess { acc ->
                googleAcc = acc
                working = true
                scope.launch {
                    val linked = CloudSyncManager.linkGoogleAccountToFirebase(context, acc)
                    fbUser = CloudSyncManager.currentFirebaseUser(context)
                    working = false
                    statusText = linked.message
                }
            }
            .onFailure { err ->
                val apiCode = (err as? ApiException)?.statusCode
                statusText = if (apiCode == 10 || apiCode == 12500) {
                    "تعذر تسجيل الدخول بحساب Google (خطأ $apiCode: يجب إضافة بصمة SHA-1 الموضحة أدناه في Firebase Console ← Project Settings ثم تحديث google-services.json)."
                } else {
                    "تعذر ربط حساب Google: ${err.localizedMessage ?: "أعد المحاولة"}"
                }
            }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (onBack != null) {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "رجوع", tint = Color.White)
                    }
                }
                Column {
                    Text("حسابك ومزامنة Google Drive", fontWeight = FontWeight.Bold, fontSize = 17.sp, color = Color.White)
                    Text("دخول عبر البريد (Firebase Auth) + حفظ خاص داخل appDataFolder", fontSize = 11.sp, color = NasaqMuted)
                }
            }
        }

        // Card 0: One-Tap Automatic Google Sign-In
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF10243D)),
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(
                        1.dp,
                        if (googleAcc != null || fbUser != null) Color(0xFF10B981) else Color(0xFF38BDF8),
                        RoundedCornerShape(18.dp)
                    )
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.AccountCircle, null, tint = Color(0xFF38BDF8))
                        Spacer(Modifier.width(8.dp))
                        Text("تسجيل الدخول التلقائي بحساب Google", fontWeight = FontWeight.Bold, fontSize = 15.sp, color = Color.White)
                    }
                    Text(
                        if (googleAcc != null) {
                            "مسجّل تلقائياً بحساب: ${googleAcc?.email}"
                        } else {
                            "اضغط زراً واحداً للدخول بحساب Google على جهازك وربط النسخ الاحتياطي داخل Google Drive تلقائياً."
                        },
                        color = if (googleAcc != null) Color(0xFF34D399) else Color(0xFFCBD5E1),
                        fontSize = 12.sp
                    )
                    if (!hasWebClientId) {
                        Text(
                            "ملاحظة إعداد Firebase: ملف google-services.json الحالي لا يحتوي OAuth Web Client ID بعد. أضف بصمة SHA-1 بالأسفل إلى Firebase Console ثم فعّل مزوّد Google Sign-In ليتم الربط الكامل مع Firebase Auth.",
                            color = Color(0xFFFBBF24),
                            fontSize = 11.sp,
                            lineHeight = 16.sp
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            enabled = !working,
                            onClick = {
                                runCatching {
                                    googleSignInLauncher.launch(CloudSyncManager.getGoogleSignInIntent(context, requestDriveScope = true))
                                }.onFailure {
                                    statusText = "تعذر فتح نافذة Google Sign-In: ${it.localizedMessage}"
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0284C7), contentColor = Color.White),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Default.Login, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(if (googleAcc != null) "تبديل حساب Google" else "دخول تلقائي بـ Google", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                        }
                        if (googleAcc != null) {
                            OutlinedButton(
                                onClick = {
                                    CloudSyncManager.signOutAll(context)
                                    fbUser = null
                                    googleAcc = null
                                    statusText = "تم تسجيل الخروج من Google و Firebase."
                                }
                            ) {
                                Text("خروج", color = Color(0xFFF87171), fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        }

        // Card 1: Firebase Email Auth (Login only)
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = NasaqSurface),
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(
                        1.dp,
                        if (fbUser != null) Color(0xFF10B981) else Color(0xFF1E293B),
                        RoundedCornerShape(18.dp)
                    )
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Email, null, tint = NasaqTeal)
                        Spacer(Modifier.width(8.dp))
                        Text("تسجيل الدخول عبر البريد الإلكتروني", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    }

                    if (fbUser != null) {
                        Text("الحساب النشط: ${fbUser?.email ?: "مسجّل الدخول"}", color = Color(0xFF34D399), fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                        OutlinedButton(
                            onClick = {
                                CloudSyncManager.signOutAll(context)
                                fbUser = null
                                googleAcc = null
                                statusText = "تم تسجيل الخروج من الحساب."
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("تسجيل الخروج", color = Color(0xFFF87171))
                        }
                    } else {
                        if (!CloudSyncManager.isFirebaseReady(context)) {
                            Text(
                                "ملاحظة: أضف google-services.json وفعّل Email/Password في لوحة Firebase حتى يعمل الدخول بالبريد.",
                                color = Color(0xFFFBBF24),
                                fontSize = 11.sp
                            )
                        }
                        OutlinedTextField(
                            value = emailInput,
                            onValueChange = { emailInput = it },
                            label = { Text("البريد الإلكتروني") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = passwordInput,
                            onValueChange = { passwordInput = it },
                            label = { Text("كلمة المرور") },
                            singleLine = true,
                            visualTransformation = if (showPass) VisualTransformation.None else PasswordVisualTransformation(),
                            trailingIcon = {
                                IconButton(onClick = { showPass = !showPass }) {
                                    Icon(if (showPass) Icons.Default.VisibilityOff else Icons.Default.Visibility, null)
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Button(
                            enabled = !working && emailInput.isNotBlank() && passwordInput.length >= 6,
                            onClick = {
                                working = true
                                statusText = null
                                scope.launch {
                                    val res = if (isRegisterMode) {
                                        CloudSyncManager.registerWithEmail(context, emailInput, passwordInput)
                                    } else {
                                        CloudSyncManager.signInWithEmail(context, emailInput, passwordInput)
                                    }
                                    working = false
                                    fbUser = CloudSyncManager.currentFirebaseUser(context)
                                    statusText = res.message
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = NasaqTeal, contentColor = Color(0xFF041311)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                if (working) "جاري التحقق..." else if (isRegisterMode) "إنشاء حساب جديد" else "تسجيل الدخول",
                                fontWeight = FontWeight.Bold
                            )
                        }
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            TextButton(onClick = { isRegisterMode = !isRegisterMode }) {
                                Text(if (isRegisterMode) "لدي حساب بالفعل" else "إنشاء حساب جديد", fontSize = 12.sp)
                            }
                            TextButton(
                                onClick = {
                                    if (emailInput.isBlank()) {
                                        statusText = "أدخل بريدك الإلكتروني أولاً."
                                    } else {
                                        scope.launch {
                                            statusText = CloudSyncManager.sendPasswordReset(context, emailInput).message
                                        }
                                    }
                                }
                            ) {
                                Text("نسيت كلمة المرور؟", fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        }

        // Card 2: Google Drive appDataFolder Sync
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = NasaqSurface),
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.CloudDone, null, tint = NasaqGold)
                        Spacer(Modifier.width(8.dp))
                        Text("مساحة Google Drive الخاصة (appDataFolder)", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    }
                    Text(
                        "تُحفظ محادثات الذكاء الموحدة، الذاكرة المشتركة، التبويبات المحفوظة، والمنبهات داخل مساحة Drive الخاصة بكل مستخدم (بدون استهلاك أي تخزين من السيرفر).",
                        color = NasaqMuted,
                        fontSize = 12.sp,
                        lineHeight = 17.sp
                    )
                    Text(
                        "تنبيه أمني: لأسباب أمان Google والمواقع، لا يتم رفع كلمات السر أو ملفات تعريف ارتباط (Cookies) الجلسات الخاصة بالمواقع إلى السحابة؛ يتم استرجاع الروابط والتبويبات والمحادثات والذاكرة فقط.",
                        color = Color(0xFFFBBF24),
                        fontSize = 11.sp,
                        lineHeight = 16.sp
                    )

                    if (googleAcc == null) {
                        Button(
                            onClick = {
                                runCatching { googleSignInLauncher.launch(CloudSyncManager.getGoogleSignInIntent(context)) }
                                    .onFailure { statusText = "تعذر فتح تسجيل دخول Google: ${it.localizedMessage}" }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Default.AddToDrive, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("ربط Google Drive الشخصي")
                        }
                    } else {
                        Text("مرتبط بحساب Drive: ${googleAcc?.email}", color = Color(0xFF34D399), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        if (lastSyncMs > 0L) {
                            val fmt = remember { SimpleDateFormat("yyyy/MM/dd hh:mm a", Locale("ar")) }
                            Text("آخر مزامنة: ${fmt.format(Date(lastSyncMs))}", color = NasaqMuted, fontSize = 11.sp)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                enabled = !working,
                                onClick = {
                                    working = true
                                    statusText = "جاري حفظ البيانات في Google Drive..."
                                    scope.launch {
                                        val res = CloudSyncManager.backupToGoogleDrive(context)
                                        working = false
                                        statusText = res.message
                                        lastSyncMs = CloudSyncManager.getLastSyncTimestamp(context)
                                        res.recoveryIntent?.let { driveConsentLauncher.launch(it) }
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.CloudUpload, null, Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("رفع نسخة", fontSize = 12.sp)
                            }
                            OutlinedButton(
                                enabled = !working,
                                onClick = {
                                    working = true
                                    statusText = "جاري استعادة البيانات من Google Drive..."
                                    scope.launch {
                                        val res = CloudSyncManager.restoreFromGoogleDrive(context)
                                        working = false
                                        statusText = res.message
                                        lastSyncMs = CloudSyncManager.getLastSyncTimestamp(context)
                                        res.recoveryIntent?.let { driveConsentLauncher.launch(it) }
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.CloudDownload, null, Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("استعادة", fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        }

        statusText?.let { msg ->
            item {
                Text(msg, color = NasaqTeal, fontWeight = FontWeight.Bold, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 4.dp))
            }
        }
        // Card 3: APK Signing SHA-1 Fingerprint (for Firebase Console Google Sign-In setup)
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF1A1F2E)),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Fingerprint, null, tint = NasaqGold, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("بصمة توقيع التطبيق SHA-1 (لإعداد Firebase)", fontWeight = FontWeight.Bold, fontSize = 13.sp, color = Color.White)
                    }
                    Text(
                        appSha1,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = NasaqTeal,
                        lineHeight = 16.sp
                    )
                    OutlinedButton(
                        onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("NasaqDeck SHA-1", appSha1))
                            statusText = "تم نسخ بصمة SHA-1 للحافظة ✓"
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.ContentCopy, null, modifier = Modifier.size(16.dp), tint = NasaqGold)
                        Spacer(Modifier.width(6.dp))
                        Text("نسخ بصمة SHA-1 لإضافتها في Firebase", color = NasaqGold, fontSize = 12.sp)
                    }
                }
            }
        }

        item { Spacer(Modifier.height(20.dp)) }
    }
}

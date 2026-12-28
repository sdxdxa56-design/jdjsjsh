package app.nasaqdeck.android.ui.screens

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
                statusText = "تم ربط Google Drive بنجاح: ${acc.email} ✓"
            }
            .onFailure { err ->
                statusText = "تعذر ربط حساب Google: ${err.localizedMessage ?: "أعد المحاولة"}"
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
        item { Spacer(Modifier.height(20.dp)) }
    }
}

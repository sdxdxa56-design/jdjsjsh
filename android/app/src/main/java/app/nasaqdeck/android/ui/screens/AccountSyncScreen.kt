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
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.api.ApiException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val cloudRestoreAppScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

@Composable
fun AccountSyncScreen(onBack: (() -> Unit)? = null) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var fbUser by remember { mutableStateOf(CloudSyncManager.currentFirebaseUser(context)) }
    var googleAcc by remember { mutableStateOf(CloudSyncManager.currentGoogleAccount(context)) }
    var lastSyncMs by remember { mutableLongStateOf(CloudSyncManager.getLastSyncTimestamp(context)) }
    var includeSecrets by remember { mutableStateOf(CloudSyncManager.isIncludeSecretsEnabled(context)) }
    var backupPassphrase by remember { mutableStateOf("") }
    var showBackupPass by remember { mutableStateOf(false) }
    var linkedAccounts by remember { mutableStateOf(CloudSyncManager.loadLinkedGoogleAccounts(context)) }
    var newLinkedEmail by remember { mutableStateOf("") }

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
                silentAcc.email?.let { em ->
                    linkedAccounts = CloudSyncManager.addOrUpdateLinkedGoogleAccount(context, em)
                }
                if (fbUser == null) {
                    val linked = CloudSyncManager.linkGoogleAccountToFirebase(context, silentAcc)
                    fbUser = CloudSyncManager.currentFirebaseUser(context)
                    statusText = linked.message
                }
            }
        }
        // Automatically attempt restore once after reinstall on a detached scope (prevents LeftCompositionCancellationException)
        val signedEmail = googleAcc?.email.orEmpty()
        if (signedEmail.isNotBlank() && !CloudSyncManager.hasAutoRestoredFor(context, signedEmail)) {
            val appCtx = context.applicationContext
            val passCopy = backupPassphrase
            cloudRestoreAppScope.launch {
                val autoRes = CloudSyncManager.restoreFromGoogleDrive(appCtx, passCopy)
                if (autoRes.ok || autoRes.needsPassphrase) {
                    withContext(Dispatchers.Main) {
                        statusText = autoRes.message
                        lastSyncMs = CloudSyncManager.getLastSyncTimestamp(appCtx)
                        linkedAccounts = CloudSyncManager.loadLinkedGoogleAccounts(appCtx)
                    }
                }
            }
        }
    }

    val addLinkedGoogleLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        val task = GoogleSignIn.getSignedInAccountFromIntent(res.data)
        runCatching { task.getResult(ApiException::class.java) }
            .onSuccess { acc ->
                val em = acc.email.orEmpty()
                if (em.isNotBlank()) {
                    val label = acc.displayName?.takeIf { it.isNotBlank() } ?: em.substringBefore('@')
                    linkedAccounts = CloudSyncManager.addOrUpdateLinkedGoogleAccount(context, em, label)
                    statusText = "تمت إضافة حساب Google: $em ($label) ✓"
                } else {
                    statusText = "لم يُعد Google بريداً إلكترونياً — جرّب الإضافة اليدوية."
                }
            }
            .onFailure { err ->
                val apiCode = (err as? ApiException)?.statusCode
                statusText = "تعذر اختيار حساب Google (رمز ${apiCode ?: "?"}) — يمكنك إدخاله يدوياً أدناه."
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
                acc.email?.let { em ->
                    linkedAccounts = CloudSyncManager.addOrUpdateLinkedGoogleAccount(context, em)
                }
                working = true
                scope.launch {
                    val linked = CloudSyncManager.linkGoogleAccountToFirebase(context, acc)
                    fbUser = CloudSyncManager.currentFirebaseUser(context)
                    val autoMsg = acc.email?.let { em ->
                        if (!CloudSyncManager.hasAutoRestoredFor(context, em)) {
                            val r = CloudSyncManager.restoreFromGoogleDrive(context, backupPassphrase)
                            if (r.ok || r.needsPassphrase) {
                                lastSyncMs = CloudSyncManager.getLastSyncTimestamp(context)
                                linkedAccounts = CloudSyncManager.loadLinkedGoogleAccounts(context)
                                "\n${r.message}"
                            } else ""
                        } else ""
                    }.orEmpty()
                    working = false
                    statusText = linked.message + autoMsg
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

        // Card 1b: Multi-Account Google Manager (Saved Email List for 1-Tap Quick-Fill in Browser)
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF111C31)),
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, Color(0xFF334155), RoundedCornerShape(18.dp))
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.SwitchAccount, null, tint = Color(0xFF38BDF8))
                        Spacer(Modifier.width(8.dp))
                        Text("إدارة حسابات Google المتعددة (${linkedAccounts.size})", fontWeight = FontWeight.Bold, fontSize = 14.sp, color = Color.White)
                    }
                    Text(
                        "أضف عدة إيميلات Google لاستخدامها بسرعة بضغطة واحدة داخل المتصفح الذكي ونسخها احتياطياً مع حسابك. ملاحظة أمنية: تمنع Google تجاوز التحقق داخل WebView المدمج، لذا عند ظهور حظر تسجيل دخول Google نفتح لك Chrome الرسمي مباشرة.",
                        fontSize = 11.sp,
                        color = NasaqMuted,
                        lineHeight = 16.sp
                    )
                    Button(
                        onClick = {
                            val opts = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
                                .requestEmail()
                                .build()
                            val client = GoogleSignIn.getClient(context, opts)
                            // Sign out chooser-only client so Android always displays the account picker for adding another email
                            client.signOut().addOnCompleteListener {
                                runCatching { addLinkedGoogleLauncher.launch(client.signInIntent) }
                                    .onFailure { statusText = "تعذر فتح منتقي حسابات Google: ${it.localizedMessage}" }
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0EA5E9), contentColor = Color.White),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.PersonAdd, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("إضافة بريد عبر زر تسجيل دخول Google", fontWeight = FontWeight.Bold, fontSize = 11.5.sp)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = newLinkedEmail,
                            onValueChange = { newLinkedEmail = it },
                            placeholder = { Text("أو اكتب name@gmail.com يدوياً", fontSize = 11.sp) },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        Button(
                            enabled = newLinkedEmail.contains("@"),
                            onClick = {
                                linkedAccounts = CloudSyncManager.addOrUpdateLinkedGoogleAccount(context, newLinkedEmail)
                                newLinkedEmail = ""
                                statusText = "تمت إضافة الحساب لقائمة التعبئة السريعة ✓"
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0284C7))
                        ) {
                            Text("إضافة", fontSize = 11.5.sp)
                        }
                    }
                    linkedAccounts.forEach { acc ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .border(
                                    1.dp,
                                    if (acc.isDefault) NasaqTeal else Color(0xFF1E293B),
                                    RoundedCornerShape(10.dp)
                                )
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    acc.email,
                                    fontSize = 12.sp,
                                    color = if (acc.isDefault) NasaqTeal else Color.White,
                                    fontWeight = if (acc.isDefault) FontWeight.Bold else FontWeight.Normal
                                )
                                if (acc.isDefault) Text("الحساب الافتراضي", fontSize = 10.sp, color = Color(0xFF34D399))
                            }
                            Row {
                                if (!acc.isDefault) {
                                    TextButton(
                                        onClick = { linkedAccounts = CloudSyncManager.setDefaultLinkedGoogleAccount(context, acc.email) },
                                        contentPadding = PaddingValues(horizontal = 6.dp)
                                    ) { Text("افتراضي", fontSize = 10.5.sp, color = NasaqGold) }
                                }
                                IconButton(
                                    onClick = { linkedAccounts = CloudSyncManager.removeLinkedGoogleAccount(context, acc.email) },
                                    modifier = Modifier.size(28.dp)
                                ) {
                                    Icon(Icons.Default.Delete, null, tint = Color(0xFFF87171), modifier = Modifier.size(16.dp))
                                }
                            }
                        }
                    }
                }
            }
        }

        // Card 2: Google Drive appDataFolder Full Sync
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
                        "تُحفظ محادثات الذكاء، الذاكرة المشتركة، التبويبات، المهام، إعدادات النموذج، المذكرات النصية، قائمة حسابات Google، ومفاتيح API والخزنة (حسب اختيارك) داخل مساحة Drive الخاصة بك وحدك.",
                        color = NasaqMuted,
                        fontSize = 12.sp,
                        lineHeight = 17.sp
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            "تضمين مفاتيح API وكلمات السر المحفوظة",
                            fontSize = 12.sp,
                            color = Color.White,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f)
                        )
                        Switch(
                            checked = includeSecrets,
                            onCheckedChange = {
                                includeSecrets = it
                                CloudSyncManager.setIncludeSecretsEnabled(context, it)
                            }
                        )
                    }
                    OutlinedTextField(
                        value = backupPassphrase,
                        onValueChange = { backupPassphrase = it },
                        label = { Text("كلمة مرور تشفير النسخة (اختياري — AES-256-GCM)", fontSize = 11.sp) },
                        singleLine = true,
                        visualTransformation = if (showBackupPass) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = { showBackupPass = !showBackupPass }) {
                                Icon(if (showBackupPass) Icons.Default.VisibilityOff else Icons.Default.Visibility, null)
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        "ملاحظة صادقة: لأسباب أمان نظام أندرويد وGoogle، لا يمكن نسخ جلسات الكوكيز المسجّلة داخل مواقع الطرف الثالث أو تسجيل دخول Google عبر إعادة التثبيت؛ تُستعاد جميع مفاتيحك وإعداداتك ومحادثاتك وتبويباتك وحساباتك المحفوظة فوراً عند دخولك بنفس الحساب.",
                        color = Color(0xFFFBBF24),
                        fontSize = 10.5.sp,
                        lineHeight = 15.sp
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
                                    statusText = "جاري حفظ النسخة الكاملة في Google Drive..."
                                    scope.launch {
                                        val res = CloudSyncManager.backupToGoogleDrive(
                                            context = context,
                                            includeSecrets = includeSecrets,
                                            passphrase = backupPassphrase
                                        )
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
                                Text("رفع نسخة كاملة", fontSize = 11.5.sp)
                            }
                            OutlinedButton(
                                enabled = !working,
                                onClick = {
                                    working = true
                                    statusText = "جاري استعادة البيانات من Google Drive..."
                                    scope.launch {
                                        val res = CloudSyncManager.restoreFromGoogleDrive(
                                            context = context,
                                            passphrase = backupPassphrase
                                        )
                                        working = false
                                        statusText = res.message
                                        lastSyncMs = CloudSyncManager.getLastSyncTimestamp(context)
                                        linkedAccounts = CloudSyncManager.loadLinkedGoogleAccounts(context)
                                        res.recoveryIntent?.let { driveConsentLauncher.launch(it) }
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.CloudDownload, null, Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("استعادة", fontSize = 11.5.sp)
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

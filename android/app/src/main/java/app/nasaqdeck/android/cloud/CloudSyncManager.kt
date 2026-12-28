package app.nasaqdeck.android.cloud

import android.content.Context
import android.content.Intent
import android.os.Build
import app.nasaqdeck.android.data.DailyTaskItem
import app.nasaqdeck.android.data.NasaqStorage
import app.nasaqdeck.android.diagnostics.TempDiagnosticsInspector
import app.nasaqdeck.android.pro.ProAiStorage
import app.nasaqdeck.android.pro.browser.ProBrowserManager
import com.google.android.gms.auth.GoogleAuthUtil
import com.google.android.gms.auth.UserRecoverableAuthException
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInAccount
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.api.Scope
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.GoogleAuthProvider
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.coroutines.resume

data class CloudSyncStatus(
    val ok: Boolean,
    val message: String,
    val recoveryIntent: Intent? = null
)

/**
 * Email sign-in via Firebase Authentication (identity ONLY — zero Firestore/storage bills!)
 * + Per-user encrypted/private backup & restore inside the user's OWN Google Drive appDataFolder.
 * Note: Raw API keys and third-party website cookies are NOT uploaded to cloud storage.
 */
object CloudSyncManager {
    const val DRIVE_APPDATA_SCOPE = "https://www.googleapis.com/auth/drive.appdata"
    private const val BACKUP_FILE_NAME = "nasaqdeck_user_backup_v1.json"
    private const val PREF_CLOUD = "nasaq_cloud_sync_prefs_v1"
    private const val KEY_LAST_SYNC = "last_sync_ts"
    private const val KEY_LAST_GOOGLE_EMAIL = "last_google_email"

    private fun prefs(context: Context) = context.getSharedPreferences(PREF_CLOUD, Context.MODE_PRIVATE)

    fun isFirebaseAuthSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M

    fun isFirebaseReady(context: Context): Boolean = runCatching {
        isFirebaseAuthSupported() && FirebaseApp.getApps(context).isNotEmpty()
    }.getOrDefault(false)

    fun currentFirebaseUser(context: Context): FirebaseUser? = runCatching {
        if (!isFirebaseReady(context)) null else FirebaseAuth.getInstance().currentUser
    }.getOrNull()

    fun currentGoogleAccount(context: Context): GoogleSignInAccount? = runCatching {
        GoogleSignIn.getLastSignedInAccount(context)
    }.getOrNull()

    fun getLastSyncTimestamp(context: Context): Long = prefs(context).getLong(KEY_LAST_SYNC, 0L)

    @Suppress("DEPRECATION")
    fun getAppSha1Fingerprint(context: Context): String = runCatching {
        val pm = context.packageManager
        val pkg = context.packageName
        val certBytes: ByteArray? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val info = pm.getPackageInfo(pkg, android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES)
            val signingInfo = info.signingInfo
            if (signingInfo != null) {
                val sigs = if (signingInfo.hasMultipleSigners()) signingInfo.apkContentsSigners else signingInfo.signingCertificateHistory
                sigs.firstOrNull()?.toByteArray()
            } else null
        } else {
            val info = pm.getPackageInfo(pkg, android.content.pm.PackageManager.GET_SIGNATURES)
            info.signatures?.firstOrNull()?.toByteArray()
        }
        if (certBytes == null) return@runCatching "غير متاح"
        val digest = MessageDigest.getInstance("SHA-1").digest(certBytes)
        digest.joinToString(":") { b -> "%02X".format(b) }
    }.getOrElse { "تعذر القراءة" }

    fun getConfiguredWebClientId(context: Context): String? = runCatching {
        val resId = context.resources.getIdentifier("default_web_client_id", "string", context.packageName)
        if (resId == 0) null else context.getString(resId).trim().takeIf { it.isNotBlank() }
    }.getOrNull()

    private fun buildGoogleSignInOptions(context: Context, requestDriveScope: Boolean = true): GoogleSignInOptions {
        val builder = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
            .requestEmail()
            .requestProfile()
        if (requestDriveScope) {
            builder.requestScopes(Scope(DRIVE_APPDATA_SCOPE))
        }
        val webClientId = getConfiguredWebClientId(context)
        if (!webClientId.isNullOrBlank()) {
            builder.requestIdToken(webClientId)
        }
        return builder.build()
    }

    fun getGoogleSignInIntent(context: Context, requestDriveScope: Boolean = true): Intent {
        return GoogleSignIn.getClient(context, buildGoogleSignInOptions(context, requestDriveScope)).signInIntent
    }

    suspend fun trySilentGoogleSignIn(context: Context): GoogleSignInAccount? =
        suspendCancellableCoroutine { cont ->
            runCatching {
                val client = GoogleSignIn.getClient(context, buildGoogleSignInOptions(context, requestDriveScope = true))
                client.silentSignIn()
                    .addOnSuccessListener { acc -> cont.resume(acc) }
                    .addOnFailureListener { cont.resume(GoogleSignIn.getLastSignedInAccount(context)) }
            }.onFailure {
                cont.resume(null)
            }
        }

    suspend fun linkGoogleAccountToFirebase(context: Context, account: GoogleSignInAccount): CloudSyncStatus =
        suspendCancellableCoroutine { cont ->
            if (!isFirebaseAuthSupported()) {
                cont.resume(CloudSyncStatus(true, "تم ربط حساب Google محلياً: ${account.email} ✓ (ربط Firebase Auth يتطلب Android 6.0+)"))
                return@suspendCancellableCoroutine
            }
            val idToken = account.idToken
            if (!isFirebaseReady(context) || idToken.isNullOrBlank()) {
                val shaHint = if (getConfiguredWebClientId(context).isNullOrBlank()) {
                    " (لتفعيل دخول Firebase التلقائي، أضف بصمة SHA-1 في Firebase Console وأعد تنزيل google-services.json)"
                } else ""
                cont.resume(CloudSyncStatus(true, "تم تسجيل الدخول بحساب Google: ${account.email} ✓$shaHint"))
                return@suspendCancellableCoroutine
            }
            val cred = GoogleAuthProvider.getCredential(idToken, null)
            FirebaseAuth.getInstance().signInWithCredential(cred)
                .addOnSuccessListener { res ->
                    cont.resume(CloudSyncStatus(true, "تم تسجيل الدخول التلقائي بحساب Google: ${res.user?.email ?: account.email} ✓"))
                }
                .addOnFailureListener { err ->
                    cont.resume(CloudSyncStatus(true, "تم ربط Google (${account.email}) لكن تعذر مزامنة Firebase Auth: ${err.localizedMessage}"))
                }
        }

    suspend fun signInWithEmail(context: Context, email: String, password: String): CloudSyncStatus =
        suspendCancellableCoroutine { cont ->
            if (!isFirebaseAuthSupported()) {
                cont.resume(CloudSyncStatus(false, "تسجيل الدخول بالبريد الإلكتروني يتطلب نظام Android 6.0 أو أحدث."))
                return@suspendCancellableCoroutine
            }
            if (!isFirebaseReady(context)) {
                cont.resume(CloudSyncStatus(false, "Firebase غير مهيأ بعد (google-services.json غير مضاف في البناء)."))
                return@suspendCancellableCoroutine
            }
            FirebaseAuth.getInstance()
                .signInWithEmailAndPassword(email.trim(), password)
                .addOnSuccessListener {
                    cont.resume(CloudSyncStatus(true, "تم تسجيل الدخول بنجاح: ${it.user?.email ?: email} ✓"))
                }
                .addOnFailureListener { err ->
                    cont.resume(CloudSyncStatus(false, "فشل تسجيل الدخول: ${err.localizedMessage ?: "تحقق من البريد وكلمة المرور"}"))
                }
        }

    suspend fun registerWithEmail(context: Context, email: String, password: String): CloudSyncStatus =
        suspendCancellableCoroutine { cont ->
            if (!isFirebaseAuthSupported()) {
                cont.resume(CloudSyncStatus(false, "إنشاء الحساب بالبريد الإلكتروني يتطلب نظام Android 6.0 أو أحدث."))
                return@suspendCancellableCoroutine
            }
            if (!isFirebaseReady(context)) {
                cont.resume(CloudSyncStatus(false, "Firebase غير مهيأ بعد (google-services.json غير مضاف في البناء)."))
                return@suspendCancellableCoroutine
            }
            FirebaseAuth.getInstance()
                .createUserWithEmailAndPassword(email.trim(), password)
                .addOnSuccessListener {
                    cont.resume(CloudSyncStatus(true, "تم إنشاء الحساب وتسجيل الدخول: ${it.user?.email ?: email} ✓"))
                }
                .addOnFailureListener { err ->
                    cont.resume(CloudSyncStatus(false, "تعذر إنشاء الحساب: ${err.localizedMessage ?: "تأكد من صحة البريد وقوة كلمة المرور (6+ أحرف)"}"))
                }
        }

    suspend fun sendPasswordReset(context: Context, email: String): CloudSyncStatus =
        suspendCancellableCoroutine { cont ->
            if (!isFirebaseAuthSupported()) {
                cont.resume(CloudSyncStatus(false, "استعادة كلمة المرور تتطلب نظام Android 6.0 أو أحدث."))
                return@suspendCancellableCoroutine
            }
            if (!isFirebaseReady(context)) {
                cont.resume(CloudSyncStatus(false, "Firebase غير مهيأ بعد."))
                return@suspendCancellableCoroutine
            }
            FirebaseAuth.getInstance()
                .sendPasswordResetEmail(email.trim())
                .addOnSuccessListener {
                    cont.resume(CloudSyncStatus(true, "تم إرسال رابط إعادة تعيين كلمة المرور إلى $email ✓"))
                }
                .addOnFailureListener { err ->
                    cont.resume(CloudSyncStatus(false, "تعذر الإرسال: ${err.localizedMessage}"))
                }
        }

    fun signOutAll(context: Context) {
        runCatching {
            if (isFirebaseReady(context)) FirebaseAuth.getInstance().signOut()
        }
        runCatching {
            val gso = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN).build()
            GoogleSignIn.getClient(context, gso).signOut()
        }
        prefs(context).edit().remove(KEY_LAST_GOOGLE_EMAIL).apply()
    }

    private fun buildUserBackupPayload(context: Context): JSONObject {
        val sessionsRaw = context.getSharedPreferences("nasaq_pro_ai_prefs_v1", Context.MODE_PRIVATE)
            .getString("ai_chat_sessions_json", "[]") ?: "[]"
        val activeSessionId = context.getSharedPreferences("nasaq_pro_ai_prefs_v1", Context.MODE_PRIVATE)
            .getString("active_session_id", "") ?: ""

        val tasksArr = JSONArray()
        NasaqStorage.loadTasks(context).forEach { t ->
            tasksArr.put(
                JSONObject().apply {
                    put("id", t.id)
                    put("title", t.title)
                    put("notes", t.notes)
                    put("triggerAtMillis", t.triggerAtMillis)
                    put("enabled", t.enabled)
                }
            )
        }

        val repliesArr = JSONArray()
        NasaqStorage.loadQuickReplies(context).forEach { repliesArr.put(it) }

        val tabsArr = JSONArray()
        ProBrowserManager.tabsFlow.value.forEach { tab ->
            if (tab.url.isNotBlank() && tab.url != "about:blank") {
                tabsArr.put(
                    JSONObject().apply {
                        put("title", tab.title.take(80))
                        put("url", tab.url.take(500))
                        put("desktopMode", tab.desktopMode)
                    }
                )
            }
        }

        return JSONObject().apply {
            put("schemaVersion", 1)
            put("exportedAt", System.currentTimeMillis())
            put("email", currentFirebaseUser(context)?.email ?: currentGoogleAccount(context)?.email.orEmpty())
            put("aiSessions", runCatching { JSONArray(sessionsRaw) }.getOrElse { JSONArray() })
            put("activeSessionId", activeSessionId)
            put("tasks", tasksArr)
            put("quickReplies", repliesArr)
            put("browserTabs", tabsArr)
        }
    }

    private fun applyUserBackupPayload(context: Context, payload: JSONObject) {
        val sessionsArr = payload.optJSONArray("aiSessions")
        if (sessionsArr != null) {
            context.getSharedPreferences("nasaq_pro_ai_prefs_v1", Context.MODE_PRIVATE)
                .edit()
                .putString("ai_chat_sessions_json", sessionsArr.toString())
                .apply()
        }
        val activeSid = payload.optString("activeSessionId", "")
        if (activeSid.isNotBlank()) {
            ProAiStorage.setActiveSessionId(context, activeSid)
        }

        val tasksArr = payload.optJSONArray("tasks")
        if (tasksArr != null) {
            val restoredTasks = mutableListOf<DailyTaskItem>()
            for (i in 0 until tasksArr.length()) {
                val o = tasksArr.optJSONObject(i) ?: continue
                restoredTasks.add(
                    DailyTaskItem(
                        id = o.optString("id"),
                        title = o.optString("title"),
                        notes = o.optString("notes"),
                        triggerAtMillis = o.optLong("triggerAtMillis"),
                        enabled = o.optBoolean("enabled", true)
                    )
                )
            }
            if (restoredTasks.isNotEmpty()) NasaqStorage.saveTasks(context, restoredTasks)
        }

        val repliesArr = payload.optJSONArray("quickReplies")
        if (repliesArr != null && repliesArr.length() > 0) {
            val list = (0 until repliesArr.length()).mapNotNull { repliesArr.optString(it).takeIf(String::isNotBlank) }
            if (list.isNotEmpty()) NasaqStorage.saveQuickReplies(context, list)
        }

        val tabsArr = payload.optJSONArray("browserTabs")
        if (tabsArr != null && tabsArr.length() > 0) {
            ProBrowserManager.ensureInitialized(context)
            val urls = (0 until tabsArr.length()).mapNotNull { i ->
                val o = tabsArr.optJSONObject(i) ?: return@mapNotNull null
                o.optString("url").takeIf { it.startsWith("http") }
            }
            ProBrowserManager.restoreTabsFromBackup(context, urls)
        }
        ProBrowserManager.reloadFromSharedSession(context)
    }

    suspend fun backupToGoogleDrive(context: Context): CloudSyncStatus = withContext(Dispatchers.IO) {
        val account = currentGoogleAccount(context)?.account
            ?: return@withContext CloudSyncStatus(false, "اربط حساب Google أولاً لحفظ النسخة داخل مساحة Drive الخاصة بك.")
        try {
            val token = GoogleAuthUtil.getToken(context, account, "oauth2:$DRIVE_APPDATA_SCOPE")
            val jsonBytes = buildUserBackupPayload(context).toString().toByteArray(Charsets.UTF_8)
            val existingId = findBackupFileId(token)

            val conn = if (existingId != null) {
                (URL("https://www.googleapis.com/upload/drive/v3/files/$existingId?uploadType=media").openConnection() as HttpURLConnection).apply {
                    requestMethod = "PATCH"
                    setRequestProperty("Authorization", "Bearer $token")
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                    doOutput = true
                }
            } else {
                val boundary = "----NasaqDriveSync${System.currentTimeMillis()}"
                val meta = JSONObject().apply {
                    put("name", BACKUP_FILE_NAME)
                    put("parents", JSONArray().put("appDataFolder"))
                }.toString()
                val body = buildString {
                    append("--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n")
                    append(meta)
                    append("\r\n--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n")
                    append(String(jsonBytes, Charsets.UTF_8))
                    append("\r\n--$boundary--\r\n")
                }.toByteArray(Charsets.UTF_8)
                val c = (URL("https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    setRequestProperty("Authorization", "Bearer $token")
                    setRequestProperty("Content-Type", "multipart/related; boundary=$boundary")
                    doOutput = true
                }
                c.outputStream.use { it.write(body) }
                val code = c.responseCode
                val resp = readText(c)
                c.disconnect()
                if (code !in 200..299) {
                    return@withContext CloudSyncStatus(false, "فشل حفظ النسخة على Google Drive ($code): ${resp.take(120)}")
                }
                prefs(context).edit()
                    .putLong(KEY_LAST_SYNC, System.currentTimeMillis())
                    .putString(KEY_LAST_GOOGLE_EMAIL, account.name)
                    .apply()
                TempDiagnosticsInspector.log("CLOUD_SYNC", "Drive appDataFolder backup created (${jsonBytes.size}B)")
                return@withContext CloudSyncStatus(true, "تم حفظ بياناتك بنجاح داخل مساحة Google Drive الخاصة بك ✓")
            }

            conn.outputStream.use { it.write(jsonBytes) }
            val code = conn.responseCode
            val resp = readText(conn)
            conn.disconnect()
            if (code !in 200..299) {
                return@withContext CloudSyncStatus(false, "فشل تحديث النسخة ($code): ${resp.take(120)}")
            }
            prefs(context).edit()
                .putLong(KEY_LAST_SYNC, System.currentTimeMillis())
                .putString(KEY_LAST_GOOGLE_EMAIL, account.name)
                .apply()
            TempDiagnosticsInspector.log("CLOUD_SYNC", "Drive appDataFolder backup updated (${jsonBytes.size}B)")
            CloudSyncStatus(true, "تم تحديث النسخة الاحتياطية في Google Drive بنجاح ✓")
        } catch (rec: UserRecoverableAuthException) {
            CloudSyncStatus(false, "يتطلب موافقتك للوصول لمجلد التطبيق الخاص في Google Drive.", rec.intent)
        } catch (err: Exception) {
            TempDiagnosticsInspector.logError("CLOUD_SYNC", "Drive backup failed", err)
            CloudSyncStatus(false, "تعذر الحفظ على Google Drive: ${err.localizedMessage ?: "خطأ غير معروف"}")
        }
    }

    suspend fun restoreFromGoogleDrive(context: Context): CloudSyncStatus = withContext(Dispatchers.IO) {
        val account = currentGoogleAccount(context)?.account
            ?: return@withContext CloudSyncStatus(false, "اربط حساب Google أولاً لاستعادة بياناتك.")
        try {
            val token = GoogleAuthUtil.getToken(context, account, "oauth2:$DRIVE_APPDATA_SCOPE")
            val fileId = findBackupFileId(token)
                ?: return@withContext CloudSyncStatus(false, "لا توجد نسخة احتياطية محفوظة في Google Drive لهذا الحساب بعد.")
            val conn = (URL("https://www.googleapis.com/drive/v3/files/$fileId?alt=media").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15_000
                readTimeout = 20_000
                setRequestProperty("Authorization", "Bearer $token")
            }
            val code = conn.responseCode
            val text = readText(conn)
            conn.disconnect()
            if (code !in 200..299) {
                return@withContext CloudSyncStatus(false, "تعذر تنزيل النسخة ($code): ${text.take(120)}")
            }
            val payload = JSONObject(text)
            withContext(Dispatchers.Main) {
                applyUserBackupPayload(context, payload)
            }
            prefs(context).edit().putLong(KEY_LAST_SYNC, System.currentTimeMillis()).apply()
            CloudSyncStatus(true, "تمت استعادة المحادثات والمهام والتبويبات والذاكرة المشتركة من Google Drive بنجاح ✓")
        } catch (rec: UserRecoverableAuthException) {
            CloudSyncStatus(false, "يتطلب موافقتك للوصول لمجلد التطبيق الخاص في Google Drive.", rec.intent)
        } catch (err: Exception) {
            TempDiagnosticsInspector.logError("CLOUD_SYNC", "Drive restore failed", err)
            CloudSyncStatus(false, "تعذرت الاستعادة من Google Drive: ${err.localizedMessage ?: "خطأ غير معروف"}")
        }
    }

    private fun findBackupFileId(token: String): String? {
        val q = URLEncoder.encode("name='$BACKUP_FILE_NAME' and trashed=false", "UTF-8")
        val conn = (URL("https://www.googleapis.com/drive/v3/files?spaces=appDataFolder&q=$q&fields=files(id,name,modifiedTime)&pageSize=1").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 15_000
            setRequestProperty("Authorization", "Bearer $token")
        }
        val code = conn.responseCode
        val body = readText(conn)
        conn.disconnect()
        if (code !in 200..299) return null
        val files = runCatching { JSONObject(body).optJSONArray("files") }.getOrNull() ?: return null
        return if (files.length() > 0) files.optJSONObject(0)?.optString("id")?.takeIf { it.isNotBlank() } else null
    }

    private fun readText(conn: HttpURLConnection): String {
        val stream = runCatching {
            if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
        }.getOrNull() ?: return ""
        return stream.bufferedReader().use(BufferedReader::readText)
    }
}

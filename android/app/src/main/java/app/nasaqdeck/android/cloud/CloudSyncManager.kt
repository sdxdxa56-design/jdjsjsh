package app.nasaqdeck.android.cloud

import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Base64
import app.nasaqdeck.android.data.DailyTaskItem
import app.nasaqdeck.android.data.NasaqStorage
import app.nasaqdeck.android.diagnostics.TempDiagnosticsInspector
import app.nasaqdeck.android.pro.GeminiApiKeySlot
import app.nasaqdeck.android.pro.ProAiStorage
import app.nasaqdeck.android.pro.ProContextDriftInspector
import app.nasaqdeck.android.pro.ProSecretsVault
import app.nasaqdeck.android.pro.SecretEntry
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
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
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
    val recoveryIntent: Intent? = null,
    val needsPassphrase: Boolean = false
)

data class LinkedGoogleAccountItem(
    val email: String,
    val label: String = "",
    val isDefault: Boolean = false,
    val addedAt: Long = System.currentTimeMillis()
)

/**
 * Email sign-in via Firebase Authentication (identity ONLY — zero Firestore/storage bills!)
 * + Per-user private backup & restore inside the user's OWN Google Drive appDataFolder.
 * Supports backing up API keys, saved accounts/secrets, AI preferences, sessions, tasks,
 * browser tabs, voice memos metadata, and multi-Google account emails — with optional
 * AES-256-GCM passphrase encryption. Third-party WebView cookies are NOT synced for OS security.
 */
object CloudSyncManager {
    const val DRIVE_APPDATA_SCOPE = "https://www.googleapis.com/auth/drive.appdata"
    private const val BACKUP_FILE_NAME = "nasaqdeck_user_backup_v1.json"
    private const val PREF_CLOUD = "nasaq_cloud_sync_prefs_v1"
    private const val KEY_LAST_SYNC = "last_sync_ts"
    private const val KEY_LAST_GOOGLE_EMAIL = "last_google_email"
    private const val KEY_INCLUDE_SECRETS = "include_secrets_in_backup"
    private const val KEY_LINKED_ACCOUNTS = "linked_google_emails_v1"
    private const val KEY_AUTO_RESTORED_EMAIL = "auto_restored_once_email"
    private const val PBKDF2_ITERATIONS = 65_536

    private fun prefs(context: Context) = context.getSharedPreferences(PREF_CLOUD, Context.MODE_PRIVATE)

    fun isIncludeSecretsEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_INCLUDE_SECRETS, true)

    fun setIncludeSecretsEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_INCLUDE_SECRETS, enabled).apply()
    }

    fun hasAutoRestoredFor(context: Context, email: String): Boolean =
        email.isNotBlank() && prefs(context).getString(KEY_AUTO_RESTORED_EMAIL, null).equals(email, ignoreCase = true)

    fun markAutoRestoredFor(context: Context, email: String) {
        if (email.isNotBlank()) prefs(context).edit().putString(KEY_AUTO_RESTORED_EMAIL, email).apply()
    }

    // ---------- Multi-Account Google Manager (Saved Email List for 1-Tap Quick-Fill) ----------

    @Synchronized
    fun loadLinkedGoogleAccounts(context: Context): List<LinkedGoogleAccountItem> {
        val raw = prefs(context).getString(KEY_LINKED_ACCOUNTS, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val email = o.optString("email", "").trim()
                if (email.isBlank()) return@mapNotNull null
                LinkedGoogleAccountItem(
                    email = email,
                    label = o.optString("label", "").trim(),
                    isDefault = o.optBoolean("isDefault", false),
                    addedAt = o.optLong("addedAt", System.currentTimeMillis())
                )
            }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun saveLinkedGoogleAccounts(context: Context, list: List<LinkedGoogleAccountItem>) {
        val arr = JSONArray()
        list.distinctBy { it.email.lowercase() }.take(25).forEach { acc ->
            arr.put(
                JSONObject().apply {
                    put("email", acc.email.trim())
                    put("label", acc.label.trim())
                    put("isDefault", acc.isDefault)
                    put("addedAt", acc.addedAt)
                }
            )
        }
        prefs(context).edit().putString(KEY_LINKED_ACCOUNTS, arr.toString()).apply()
    }

    @Synchronized
    fun addOrUpdateLinkedGoogleAccount(
        context: Context,
        email: String,
        label: String = "",
        makeDefault: Boolean = false
    ): List<LinkedGoogleAccountItem> {
        val clean = email.trim()
        if (!clean.contains("@")) return loadLinkedGoogleAccounts(context)
        val current = loadLinkedGoogleAccounts(context).toMutableList()
        val idx = current.indexOfFirst { it.email.equals(clean, ignoreCase = true) }
        val shouldDefault = makeDefault || current.isEmpty()
        val mapped = if (shouldDefault) current.map { it.copy(isDefault = false) }.toMutableList() else current
        val item = LinkedGoogleAccountItem(
            email = clean,
            label = label.trim().ifBlank { clean.substringBefore('@') },
            isDefault = shouldDefault || (idx >= 0 && current[idx].isDefault),
            addedAt = System.currentTimeMillis()
        )
        if (idx >= 0) mapped[idx] = item else mapped.add(0, item)
        saveLinkedGoogleAccounts(context, mapped)
        return mapped
    }

    @Synchronized
    fun setDefaultLinkedGoogleAccount(context: Context, email: String): List<LinkedGoogleAccountItem> {
        val next = loadLinkedGoogleAccounts(context).map {
            it.copy(isDefault = it.email.equals(email, ignoreCase = true))
        }
        saveLinkedGoogleAccounts(context, next)
        return next
    }

    @Synchronized
    fun removeLinkedGoogleAccount(context: Context, email: String): List<LinkedGoogleAccountItem> {
        val remaining = loadLinkedGoogleAccounts(context)
            .filterNot { it.email.equals(email, ignoreCase = true) }
            .toMutableList()
        if (remaining.isNotEmpty() && remaining.none { it.isDefault }) {
            remaining[0] = remaining[0].copy(isDefault = true)
        }
        saveLinkedGoogleAccounts(context, remaining)
        return remaining
    }

    // ---------- Optional Passphrase Encryption (AES-256-GCM + PBKDF2) ----------

    private fun defaultKdfAlgorithm(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) "PBKDF2WithHmacSHA256" else "PBKDF2WithHmacSHA1"

    private fun deriveAesKey(
        passphrase: String,
        salt: ByteArray,
        algorithm: String = defaultKdfAlgorithm(),
        iterations: Int = PBKDF2_ITERATIONS
    ): SecretKeySpec {
        val safeIter = iterations.coerceIn(10_000, 300_000)
        val factory = SecretKeyFactory.getInstance(algorithm)
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, safeIter, 256)
        val keyBytes = factory.generateSecret(spec).encoded
        spec.clearPassword()
        return SecretKeySpec(keyBytes, "AES")
    }

    private fun wrapWithPassphrase(plainJson: String, passphrase: String): JSONObject {
        val rng = SecureRandom()
        val salt = ByteArray(16).also { rng.nextBytes(it) }
        val iv = ByteArray(12).also { rng.nextBytes(it) }
        val kdf = defaultKdfAlgorithm()
        val key = deriveAesKey(passphrase, salt, kdf, PBKDF2_ITERATIONS)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        val cipherBytes = cipher.doFinal(plainJson.toByteArray(Charsets.UTF_8))
        return JSONObject().apply {
            put("encrypted", true)
            put("kdf", kdf)
            put("iter", PBKDF2_ITERATIONS)
            put("salt", Base64.encodeToString(salt, Base64.NO_WRAP))
            put("iv", Base64.encodeToString(iv, Base64.NO_WRAP))
            put("data", Base64.encodeToString(cipherBytes, Base64.NO_WRAP))
            put("exportedAt", System.currentTimeMillis())
        }
    }

    private fun unwrapWithPassphrase(envelope: JSONObject, passphrase: String): JSONObject? {
        return runCatching {
            val salt = Base64.decode(envelope.getString("salt"), Base64.NO_WRAP)
            val iv = Base64.decode(envelope.getString("iv"), Base64.NO_WRAP)
            val data = Base64.decode(envelope.getString("data"), Base64.NO_WRAP)
            val kdf = envelope.optString("kdf", defaultKdfAlgorithm()).ifBlank { defaultKdfAlgorithm() }
            val iter = envelope.optInt("iter", PBKDF2_ITERATIONS)
            val key = deriveAesKey(passphrase, salt, kdf, iter)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            val plain = String(cipher.doFinal(data), Charsets.UTF_8)
            JSONObject(plain)
        }.getOrNull()
    }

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

    private fun buildUserBackupPayload(context: Context, includeSecrets: Boolean): JSONObject {
        val aiPrefs = context.getSharedPreferences("nasaq_pro_ai_prefs_v1", Context.MODE_PRIVATE)
        val sessionsRaw = aiPrefs.getString("ai_chat_sessions_json", "[]") ?: "[]"
        val activeSessionId = aiPrefs.getString("active_session_id", "") ?: ""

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

        val linkedArr = JSONArray()
        loadLinkedGoogleAccounts(context).forEach { acc ->
            linkedArr.put(
                JSONObject().apply {
                    put("email", acc.email)
                    put("label", acc.label)
                    put("isDefault", acc.isDefault)
                    put("addedAt", acc.addedAt)
                }
            )
        }

        val voiceMemosRaw = runCatching {
            val f = File(context.filesDir, "voice_memos_local_v1.json")
            if (f.exists()) f.readText(Charsets.UTF_8) else "[]"
        }.getOrDefault("[]")

        val aiSettingsObj = JSONObject().apply {
            put("selectedModel", ProAiStorage.getSelectedModel(context))
            put("includeScreenshot", ProAiStorage.isIncludeScreenshot(context))
            put("autoCaptureSecrets", ProSecretsVault.isAutoCaptureEnabled(context))
            put("linkedRepo", ProContextDriftInspector.getLinkedRepo(context).orEmpty())
            put("defaultIdentityId", ProBrowserManager.getDefaultIdentityId(context).orEmpty())
        }

        val secretsArr = JSONArray()
        val apiKeysArr = JSONArray()
        var activeKeyId = ""
        if (includeSecrets) {
            ProSecretsVault.loadSecrets(context).forEach { s ->
                secretsArr.put(
                    JSONObject().apply {
                        put("id", s.id)
                        put("title", s.title)
                        put("category", s.category)
                        put("siteOrPackage", s.siteOrPackage)
                        put("url", s.url)
                        put("email", s.email)
                        put("username", s.username)
                        put("password", s.password)
                        put("apiTokenOrKey", s.apiTokenOrKey)
                        put("notes", s.notes)
                        put("autoCaptured", s.autoCaptured)
                        put("createdAt", s.createdAt)
                        put("updatedAt", s.updatedAt)
                    }
                )
            }
            activeKeyId = ProSecretsVault.getActiveGeminiKeySlot(context)?.id.orEmpty()
            ProSecretsVault.loadGeminiKeys(context).forEach { k ->
                apiKeysArr.put(
                    JSONObject().apply {
                        put("id", k.id)
                        put("label", k.label)
                        put("apiKey", k.apiKey)
                        put("provider", k.provider)
                        put("baseUrl", k.baseUrl)
                        put("customModel", k.customModel)
                    }
                )
            }
        }

        return JSONObject().apply {
            put("schemaVersion", 2)
            put("includesSecrets", includeSecrets)
            put("exportedAt", System.currentTimeMillis())
            put("email", currentFirebaseUser(context)?.email ?: currentGoogleAccount(context)?.email.orEmpty())
            put("aiSessions", runCatching { JSONArray(sessionsRaw) }.getOrElse { JSONArray() })
            put("activeSessionId", activeSessionId)
            put("aiSettings", aiSettingsObj)
            put("tasks", tasksArr)
            put("quickReplies", repliesArr)
            put("browserTabs", tabsArr)
            put("linkedGoogleAccounts", linkedArr)
            put("voiceMemosMeta", runCatching { JSONArray(voiceMemosRaw) }.getOrElse { JSONArray() })
            if (includeSecrets) {
                put("secretsVault", secretsArr)
                put("apiKeySlots", apiKeysArr)
                put("activeApiKeyId", activeKeyId)
            }
        }
    }

    private fun applyUserBackupPayload(context: Context, payload: JSONObject): String {
        val restoredParts = mutableListOf<String>()

        val sessionsArr = payload.optJSONArray("aiSessions")
        if (sessionsArr != null && sessionsArr.length() > 0) {
            context.getSharedPreferences("nasaq_pro_ai_prefs_v1", Context.MODE_PRIVATE)
                .edit()
                .putString("ai_chat_sessions_json", sessionsArr.toString())
                .apply()
            restoredParts.add("المحادثات (${sessionsArr.length()})")
        }
        val activeSid = payload.optString("activeSessionId", "")
        if (activeSid.isNotBlank()) {
            ProAiStorage.setActiveSessionId(context, activeSid)
        }

        payload.optJSONObject("aiSettings")?.let { st ->
            st.optString("selectedModel").takeIf { it.isNotBlank() }?.let { ProAiStorage.saveSelectedModel(context, it) }
            if (st.has("includeScreenshot")) ProAiStorage.setIncludeScreenshot(context, st.optBoolean("includeScreenshot", true))
            if (st.has("autoCaptureSecrets")) ProSecretsVault.setAutoCaptureEnabled(context, st.optBoolean("autoCaptureSecrets", true))
            st.optString("defaultIdentityId").takeIf { it.isNotBlank() }?.let { ProBrowserManager.setDefaultIdentityId(context, it) }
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
            if (restoredTasks.isNotEmpty()) {
                NasaqStorage.saveTasks(context, restoredTasks)
                restoredParts.add("المهام (${restoredTasks.size})")
            }
        }

        val repliesArr = payload.optJSONArray("quickReplies")
        if (repliesArr != null && repliesArr.length() > 0) {
            val list = (0 until repliesArr.length()).mapNotNull { repliesArr.optString(it).takeIf(String::isNotBlank) }
            if (list.isNotEmpty()) NasaqStorage.saveQuickReplies(context, list)
        }

        val linkedArr = payload.optJSONArray("linkedGoogleAccounts")
        if (linkedArr != null && linkedArr.length() > 0) {
            val restoredAccs = (0 until linkedArr.length()).mapNotNull { i ->
                val o = linkedArr.optJSONObject(i) ?: return@mapNotNull null
                val email = o.optString("email", "").trim()
                if (email.isBlank()) return@mapNotNull null
                LinkedGoogleAccountItem(
                    email = email,
                    label = o.optString("label", "").trim(),
                    isDefault = o.optBoolean("isDefault", false),
                    addedAt = o.optLong("addedAt", System.currentTimeMillis())
                )
            }
            if (restoredAccs.isNotEmpty()) {
                saveLinkedGoogleAccounts(context, restoredAccs)
                restoredParts.add("الحسابات (${restoredAccs.size})")
            }
        }

        val voiceArr = payload.optJSONArray("voiceMemosMeta")
        if (voiceArr != null && voiceArr.length() > 0) {
            runCatching {
                val f = File(context.filesDir, "voice_memos_local_v1.json")
                f.writeText(voiceArr.toString(), Charsets.UTF_8)
                restoredParts.add("المذكرات (${voiceArr.length()})")
            }
        }

        // Restore API keys & Secrets Vault (if included in backup)
        val keysArr = payload.optJSONArray("apiKeySlots")
        if (keysArr != null && keysArr.length() > 0) {
            val restoredSlots = (0 until keysArr.length()).mapNotNull { i ->
                val o = keysArr.optJSONObject(i) ?: return@mapNotNull null
                val apiKey = o.optString("apiKey", "").trim()
                if (apiKey.isBlank()) return@mapNotNull null
                GeminiApiKeySlot(
                    id = o.optString("id", java.util.UUID.randomUUID().toString()),
                    label = o.optString("label", "مفتاح ${i + 1}"),
                    apiKey = apiKey,
                    provider = o.optString("provider", GeminiApiKeySlot.detectProviderFromKey(apiKey)),
                    baseUrl = o.optString("baseUrl", ""),
                    customModel = o.optString("customModel", "")
                )
            }
            if (restoredSlots.isNotEmpty()) {
                val activeKeyId = payload.optString("activeApiKeyId", "").takeIf { it.isNotBlank() }
                ProSecretsVault.saveGeminiKeys(context, restoredSlots, activeKeyId)
                restoredParts.add("مفاتيح AI (${restoredSlots.size})")
            }
        }

        val secretsArr = payload.optJSONArray("secretsVault")
        if (secretsArr != null && secretsArr.length() > 0) {
            val restoredSecrets = (0 until secretsArr.length()).mapNotNull { i ->
                val o = secretsArr.optJSONObject(i) ?: return@mapNotNull null
                SecretEntry(
                    id = o.optString("id", java.util.UUID.randomUUID().toString()),
                    title = o.optString("title", "حساب محفوظ"),
                    category = o.optString("category", SecretEntry.CATEGORY_ACCOUNT),
                    siteOrPackage = o.optString("siteOrPackage", ""),
                    url = o.optString("url", ""),
                    email = o.optString("email", ""),
                    username = o.optString("username", ""),
                    password = o.optString("password", ""),
                    apiTokenOrKey = o.optString("apiTokenOrKey", ""),
                    notes = o.optString("notes", ""),
                    autoCaptured = o.optBoolean("autoCaptured", false),
                    createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                    updatedAt = o.optLong("updatedAt", System.currentTimeMillis())
                )
            }
            if (restoredSecrets.isNotEmpty()) {
                ProSecretsVault.saveSecrets(context, restoredSecrets)
                restoredParts.add("الخزنة (${restoredSecrets.size})")
            }
        }

        val tabsArr = payload.optJSONArray("browserTabs")
        if (tabsArr != null && tabsArr.length() > 0) {
            ProBrowserManager.ensureInitialized(context)
            val urls = (0 until tabsArr.length()).mapNotNull { i ->
                val o = tabsArr.optJSONObject(i) ?: return@mapNotNull null
                o.optString("url").takeIf { it.startsWith("http") }
            }
            if (urls.isNotEmpty()) {
                ProBrowserManager.restoreTabsFromBackup(context, urls)
                restoredParts.add("التبويبات (${urls.size})")
            }
        }
        ProBrowserManager.reloadFromSharedSession(context)
        return if (restoredParts.isEmpty()) "تمت الاستعادة بنجاح." else "تمت استعادة: ${restoredParts.joinToString(" • ")} ✓"
    }

    suspend fun backupToGoogleDrive(
        context: Context,
        includeSecrets: Boolean = isIncludeSecretsEnabled(context),
        passphrase: String = ""
    ): CloudSyncStatus = withContext(Dispatchers.IO) {
        val account = currentGoogleAccount(context)?.account
            ?: return@withContext CloudSyncStatus(false, "اربط حساب Google أولاً لحفظ النسخة داخل مساحة Drive الخاصة بك.")
        try {
            val token = GoogleAuthUtil.getToken(context, account, "oauth2:$DRIVE_APPDATA_SCOPE")
            val rawPayload = buildUserBackupPayload(context, includeSecrets).toString()
            val cleanPass = passphrase.trim()
            val finalObj = if (cleanPass.isNotEmpty()) {
                wrapWithPassphrase(rawPayload, cleanPass)
            } else {
                JSONObject(rawPayload)
            }
            val jsonBytes = finalObj.toString().toByteArray(Charsets.UTF_8)
            val existingId = findBackupFileId(token)
            val encTag = if (cleanPass.isNotEmpty()) " (مشفّرة AES-256-GCM)" else ""
            val secTag = if (includeSecrets) " — تشمل المفاتيح والخزنة" else " — بدون مفاتيح"

            if (existingId != null) {
                val conn = (URL("https://www.googleapis.com/upload/drive/v3/files/$existingId?uploadType=media").openConnection() as HttpURLConnection).apply {
                    requestMethod = "PATCH"
                    setRequestProperty("Authorization", "Bearer $token")
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                    doOutput = true
                }
                conn.outputStream.use { it.write(jsonBytes) }
                val code = conn.responseCode
                val resp = readText(conn)
                conn.disconnect()
                if (code !in 200..299) {
                    return@withContext CloudSyncStatus(false, "فشل تحديث النسخة ($code): ${resp.take(120)}")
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
            }

            prefs(context).edit()
                .putLong(KEY_LAST_SYNC, System.currentTimeMillis())
                .putString(KEY_LAST_GOOGLE_EMAIL, account.name)
                .apply()
            TempDiagnosticsInspector.log("CLOUD_SYNC", "Drive backup ok (${jsonBytes.size}B, secrets=$includeSecrets, enc=${cleanPass.isNotEmpty()})")
            CloudSyncStatus(true, "تم حفظ نسختك الخاصة في Google Drive$encTag$secTag ✓")
        } catch (rec: UserRecoverableAuthException) {
            CloudSyncStatus(false, "يتطلب موافقتك للوصول لمجلد التطبيق الخاص في Google Drive.", rec.intent)
        } catch (err: Exception) {
            TempDiagnosticsInspector.logError("CLOUD_SYNC", "Drive backup failed", err)
            CloudSyncStatus(false, "تعذر الحفظ على Google Drive: ${err.localizedMessage ?: "خطأ غير معروف"}")
        }
    }

    suspend fun restoreFromGoogleDrive(
        context: Context,
        passphrase: String = ""
    ): CloudSyncStatus = withContext(Dispatchers.IO) {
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
            val rawObj = JSONObject(text)
            val payload = if (rawObj.optBoolean("encrypted", false)) {
                val cleanPass = passphrase.trim()
                if (cleanPass.isEmpty()) {
                    return@withContext CloudSyncStatus(
                        ok = false,
                        message = "هذه النسخة مشفّرة بكلمة مرور — أدخل كلمة المرور في خانة التشفير ثم اضغط «استعادة».",
                        needsPassphrase = true
                    )
                }
                unwrapWithPassphrase(rawObj, cleanPass)
                    ?: return@withContext CloudSyncStatus(
                        ok = false,
                        message = "كلمة مرور فك التشفير غير صحيحة — حاول مرة أخرى.",
                        needsPassphrase = true
                    )
            } else {
                rawObj
            }
            val summary = withContext(Dispatchers.Main) {
                applyUserBackupPayload(context, payload)
            }
            prefs(context).edit().putLong(KEY_LAST_SYNC, System.currentTimeMillis()).apply()
            account.name?.let { markAutoRestoredFor(context, it) }
            TempDiagnosticsInspector.log("CLOUD_SYNC", "Drive restore ok: $summary")
            CloudSyncStatus(true, summary)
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

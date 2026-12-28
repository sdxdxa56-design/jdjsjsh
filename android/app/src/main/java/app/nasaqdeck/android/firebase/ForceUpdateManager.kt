package app.nasaqdeck.android.firebase

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import app.nasaqdeck.android.BuildConfig
import app.nasaqdeck.android.diagnostics.TempDiagnosticsInspector
import com.google.firebase.FirebaseApp
import com.google.firebase.remoteconfig.FirebaseRemoteConfig
import com.google.firebase.remoteconfig.remoteConfigSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class ForceUpdateConfig(
    val required: Boolean = false,
    val minVersionCode: Long = BuildConfig.VERSION_CODE.toLong(),
    val latestVersionName: String = BuildConfig.VERSION_NAME,
    val apkDownloadUrl: String = ForceUpdateManager.DEFAULT_APK_URL,
    val apkpureStoreUrl: String = ForceUpdateManager.DEFAULT_APKPURE_URL,
    val releaseNotes: String = "يتوفر إصدار جديد من تطبيق نَسَق دِك يتضمن تحسينات مهمة ويجب التحديث للمتابعة."
)

object ForceUpdateManager {
    const val DEFAULT_APK_URL =
        "https://github.com/sdxdxa56-design/jdjsjsh/releases/latest/download/NasaqDeck-v1.9.5-release.apk"
    const val DEFAULT_APKPURE_URL =
        "https://apkpure.com/ar/p/app.nasaqdeck.android"
    const val DEVELOPER_APKPURE_URL =
        "https://developer.apkpure.com"
    private const val UPDATE_MANIFEST_URL =
        "https://raw.githubusercontent.com/sdxdxa56-design/jdjsjsh/main/update-manifest.json"

    private const val PREF_NAME = "nasaq_force_update_prefs"
    private const val KEY_REFRESH_NEEDED = "refresh_needed"
    private const val KEY_PENDING_MIN_CODE = "pending_min_code"
    const val ACTION_FORCE_UPDATE_REFRESH = "app.nasaqdeck.action.FORCE_UPDATE_REFRESH"

    fun markRemoteRefreshNeeded(context: Context, hintedMinCode: Long = 0L) {
        val ed = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_REFRESH_NEEDED, true)
        if (hintedMinCode > 0L) {
            ed.putLong(KEY_PENDING_MIN_CODE, hintedMinCode)
        }
        ed.apply()
    }

    private fun consumeRemoteRefreshNeeded(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val needed = prefs.getBoolean(KEY_REFRESH_NEEDED, false)
        if (needed) {
            prefs.edit().putBoolean(KEY_REFRESH_NEEDED, false).apply()
        }
        return needed
    }

    fun checkForceUpdate(
        context: Context,
        forceFresh: Boolean = false,
        onResult: (ForceUpdateConfig) -> Unit
    ) {
        if (BuildConfig.DEFAULT_MODULE == "admin") {
            onResult(ForceUpdateConfig(required = false))
            return
        }
        val remoteFlagged = consumeRemoteRefreshNeeded(context)
        val fetchNow = forceFresh || remoteFlagged

        if (FirebaseApp.getApps(context).isEmpty()) {
            checkRepoManifestFallback(onResult)
            return
        }

        runCatching {
            val rc = FirebaseRemoteConfig.getInstance()
            val settings = remoteConfigSettings {
                minimumFetchIntervalInSeconds = if (fetchNow) 0L else 30L
            }
            rc.setConfigSettingsAsync(settings)
            rc.setDefaultsAsync(
                mapOf(
                    "force_update_enabled" to false,
                    "min_required_version_code" to BuildConfig.VERSION_CODE.toLong(),
                    "latest_version_name" to BuildConfig.VERSION_NAME,
                    "update_apk_url" to DEFAULT_APK_URL,
                    "apkpure_store_url" to DEFAULT_APKPURE_URL,
                    "update_release_notes" to "يتوفر إصدار جديد من نَسَق دِك ويجب التحديث للاستمرار."
                )
            )
            val fetchTask = if (fetchNow) {
                rc.fetch(0L).continueWithTask { rc.activate() }
            } else {
                rc.fetchAndActivate()
            }
            fetchTask
                .addOnCompleteListener {
                    val enabled = rc.getBoolean("force_update_enabled")
                    val minCode = rc.getLong("min_required_version_code")
                    val versionName = rc.getString("latest_version_name").ifBlank { BuildConfig.VERSION_NAME }
                    val apkUrl = rc.getString("update_apk_url").ifBlank { DEFAULT_APK_URL }
                    val apkpureUrl = rc.getString("apkpure_store_url").ifBlank { DEFAULT_APKPURE_URL }
                    val notes = rc.getString("update_release_notes").ifBlank {
                        "يتوفر إصدار جديد من تطبيق نَسَق دِك ويجب التحديث للاستمرار."
                    }

                    val mustUpdate = enabled && minCode > BuildConfig.VERSION_CODE.toLong()
                    val reason = when {
                        !enabled -> "force_update_enabled=false"
                        minCode <= BuildConfig.VERSION_CODE.toLong() -> "minCode=$minCode <= current=${BuildConfig.VERSION_CODE} (ارفع min_required_version_code في Firebase)"
                        else -> "UPDATE_REQUIRED"
                    }
                    TempDiagnosticsInspector.log(
                        "FORCE_UPDATE",
                        "RemoteConfig checked (fresh=$fetchNow, enabled=$enabled, minCode=$minCode, current=${BuildConfig.VERSION_CODE}, required=$mustUpdate, reason=$reason)"
                    )
                    if (mustUpdate) {
                        onResult(
                            ForceUpdateConfig(
                                required = true,
                                minVersionCode = minCode,
                                latestVersionName = versionName,
                                apkDownloadUrl = apkUrl,
                                apkpureStoreUrl = apkpureUrl,
                                releaseNotes = notes
                            )
                        )
                    } else {
                        checkRepoManifestFallback(onResult)
                    }
                }
        }.onFailure { err ->
            TempDiagnosticsInspector.logError("FORCE_UPDATE", "Remote Config fetch failed", err)
            checkRepoManifestFallback(onResult)
        }
    }

    private fun checkRepoManifestFallback(onResult: (ForceUpdateConfig) -> Unit) {
        CoroutineScope(Dispatchers.IO).launch {
            val result = runCatching {
                val bustUrl = "$UPDATE_MANIFEST_URL?ts=${System.currentTimeMillis()}"
                val conn = (URL(bustUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8_000
                    readTimeout = 8_000
                    useCaches = false
                    setRequestProperty("Cache-Control", "no-cache, no-store, must-revalidate")
                    setRequestProperty("Pragma", "no-cache")
                }
                if (conn.responseCode !in 200..299) {
                    conn.disconnect()
                    return@runCatching ForceUpdateConfig(required = false)
                }
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                val json = JSONObject(body)
                val enabled = json.optBoolean("forceUpdate", false)
                val minCode = json.optLong("minRequiredVersionCode", BuildConfig.VERSION_CODE.toLong())
                val versionName = json.optString("latestVersionName", BuildConfig.VERSION_NAME)
                val apkUrl = json.optString("apkDownloadUrl", DEFAULT_APK_URL).ifBlank { DEFAULT_APK_URL }
                val apkpureUrl = json.optString("apkpureStoreUrl", DEFAULT_APKPURE_URL).ifBlank { DEFAULT_APKPURE_URL }
                val notes = json.optString(
                    "releaseNotes",
                    "يتوفر إصدار جديد من تطبيق نَسَق دِك ويجب التحديث للاستمرار."
                )
                val mustUpdate = enabled && minCode > BuildConfig.VERSION_CODE.toLong()
                ForceUpdateConfig(
                    required = mustUpdate,
                    minVersionCode = minCode,
                    latestVersionName = versionName,
                    apkDownloadUrl = apkUrl,
                    apkpureStoreUrl = apkpureUrl,
                    releaseNotes = notes
                )
            }.getOrElse { ForceUpdateConfig(required = false) }

            withContext(Dispatchers.Main) {
                onResult(result)
            }
        }
    }

    suspend fun downloadApkWithProgress(
        context: Context,
        downloadUrl: String,
        onProgress: (percent: Int, downloadedBytes: Long, totalBytes: Long) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
            val targetApk = File(updatesDir, "nasaqdeck-update.apk")
            if (targetApk.exists()) targetApk.delete()

            var currentUrl = downloadUrl
            var connection: HttpURLConnection? = null
            var redirects = 0
            while (redirects < 6) {
                val urlObj = URL(currentUrl)
                val conn = (urlObj.openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 20_000
                    readTimeout = 30_000
                    setRequestProperty("User-Agent", "NasaqDeck-Updater/${BuildConfig.VERSION_NAME}")
                }
                val code = conn.responseCode
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location") ?: break
                    conn.disconnect()
                    currentUrl = URL(urlObj, loc).toString()
                    redirects++
                    continue
                }
                connection = conn
                break
            }

            val conn = connection ?: error("تعذر الاتصال بخادم التحديث")
            if (conn.responseCode !in 200..299) {
                error("فشل تحميل التحديث (رمز HTTP ${conn.responseCode})")
            }

            val totalBytes = conn.contentLengthLong.coerceAtLeast(-1L)
            var downloaded = 0L
            val buf = ByteArray(16 * 1024)

            conn.inputStream.use { input ->
                FileOutputStream(targetApk).use { output ->
                    while (true) {
                        val read = input.read(buf)
                        if (read == -1) break
                        output.write(buf, 0, read)
                        downloaded += read
                        val pct = if (totalBytes > 0L) {
                            ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                        } else {
                            -1
                        }
                        withContext(Dispatchers.Main) {
                            onProgress(pct, downloaded, totalBytes)
                        }
                    }
                    output.flush()
                }
            }
            conn.disconnect()

            withContext(Dispatchers.Main) {
                onProgress(100, downloaded, if (totalBytes > 0) totalBytes else downloaded)
            }
            targetApk
        }
    }

    fun installDownloadedApk(context: Context, apkFile: File): Boolean {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                !context.packageManager.canRequestPackageInstalls()
            ) {
                val permIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(permIntent)
                return false
            }

            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(installIntent)
            true
        }.getOrElse { err ->
            TempDiagnosticsInspector.logError("FORCE_UPDATE", "Install APK failed", err)
            false
        }
    }
}

package app.nasaqdeck.android.service

import android.accessibilityservice.AccessibilityService
import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import app.nasaqdeck.android.BuildConfig
import app.nasaqdeck.android.diagnostics.TempDiagnosticsInspector
import app.nasaqdeck.android.pro.ProSecretsCaptureEngine

class SleepLockAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        TempDiagnosticsInspector.log("LOCK_SERVICE", "SleepLockAccessibilityService connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (BuildConfig.IS_PRO_EDITION) {
            ProSecretsCaptureEngine.onAccessibilityEvent(this, event)
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        super.onDestroy()
        if (instance == this) instance = null
    }

    fun lockScreenNow(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
        } else {
            false
        }
    }

    companion object {
        @Volatile
        var instance: SleepLockAccessibilityService? = null
    }
}

class NasaqDeviceAdminReceiver : DeviceAdminReceiver()

object LockHelper {
    fun isDeviceAdminActive(context: Context): Boolean {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val comp = ComponentName(context, NasaqDeviceAdminReceiver::class.java)
        return dpm.isAdminActive(comp)
    }

    fun isAccessibilityActive(): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            SleepLockAccessibilityService.instance != null
    }

    fun isAccessibilityEnabledInSettings(context: Context): Boolean {
        return runCatching {
            val enabled = Settings.Secure.getInt(
                context.contentResolver,
                Settings.Secure.ACCESSIBILITY_ENABLED,
                0
            )
            if (enabled != 1) return@runCatching false
            val raw = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty()
            val expectedFull = "${context.packageName}/${SleepLockAccessibilityService::class.java.name}"
            val expectedShort = "${context.packageName}/.service.SleepLockAccessibilityService"
            raw.split(':').any { entry ->
                entry.equals(expectedFull, ignoreCase = true) ||
                    entry.equals(expectedShort, ignoreCase = true) ||
                    (entry.contains(context.packageName, ignoreCase = true) &&
                        entry.contains("SleepLockAccessibilityService", ignoreCase = true))
            }
        }.getOrDefault(false)
    }

    fun canLockAutomatically(context: Context): Boolean {
        return isDeviceAdminActive(context) ||
            isAccessibilityActive() ||
            isAccessibilityEnabledInSettings(context)
    }

    fun lockPhoneNow(context: Context): Boolean {
        // 1. Prefer AccessibilityService GLOBAL_ACTION_LOCK_SCREEN on Android 9+ (API 28+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val acc = SleepLockAccessibilityService.instance
            if (acc != null && acc.lockScreenNow()) {
                TempDiagnosticsInspector.log("SLEEP_LOCK", "Screen locked via AccessibilityService")
                return true
            }
        }
        // 2. DevicePolicyManager.lockNow() (works 1-tap on Xiaomi MIUI & Android 5.0 - 15)
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val comp = ComponentName(context, NasaqDeviceAdminReceiver::class.java)
        if (dpm.isAdminActive(comp)) {
            dpm.lockNow()
            TempDiagnosticsInspector.log("SLEEP_LOCK", "Screen locked via DevicePolicyManager")
            return true
        }
        TempDiagnosticsInspector.logWarn("SLEEP_LOCK", "Auto lock requested but neither Accessibility nor Device Admin is enabled")
        return false
    }

    fun requestDeviceAdmin(context: Context) {
        val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
            putExtra(
                DevicePolicyManager.EXTRA_DEVICE_ADMIN,
                ComponentName(context, NasaqDeviceAdminReceiver::class.java)
            )
            putExtra(
                DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                "تفعيل القفل التلقائي لإغلاق شاشة الهاتف بعد انتهاء مؤقت الفيديو أو المؤقت العائم."
            )
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching {
            context.startActivity(intent)
        }.onFailure { err ->
            TempDiagnosticsInspector.logError("LOCK_PERM", "Failed launching Device Admin prompt", err)
            openAccessibilitySettings(context)
        }
    }

    fun openAccessibilitySettings(context: Context) {
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
    }

    fun openAppDetailsSettings(context: Context) {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            android.net.Uri.fromParts("package", context.packageName, null)
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
    }

    fun openLockPermissionSettings(context: Context) {
        // Prefer 1-tap Device Admin first (works cleanly on Xiaomi MIUI/HyperOS without Restricted Settings block)
        if (!isDeviceAdminActive(context)) {
            requestDeviceAdmin(context)
        } else {
            openAccessibilitySettings(context)
        }
    }
}

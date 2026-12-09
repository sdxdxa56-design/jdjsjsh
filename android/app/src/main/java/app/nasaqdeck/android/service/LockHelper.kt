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
import app.nasaqdeck.android.diagnostics.TempDiagnosticsInspector

class SleepLockAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        TempDiagnosticsInspector.log("LOCK_SERVICE", "SleepLockAccessibilityService connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Passive listener solely for GLOBAL_ACTION_LOCK_SCREEN invocation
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
    fun canLockAutomatically(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && SleepLockAccessibilityService.instance != null) {
            return true
        }
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val comp = ComponentName(context, NasaqDeviceAdminReceiver::class.java)
        return dpm.isAdminActive(comp)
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
        // 2. Fallback to DevicePolicyManager.lockNow() (works on Android 5.0 - 8.1 and newer if admin enabled)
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

    fun openLockPermissionSettings(context: Context) {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        } else {
            Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
                putExtra(
                    DevicePolicyManager.EXTRA_DEVICE_ADMIN,
                    ComponentName(context, NasaqDeviceAdminReceiver::class.java)
                )
                putExtra(
                    DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                    "تفعيل القفل التلقائي عند انتهاء مؤقت الفيديو"
                )
            }
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }
}

package app.nasaqdeck.android

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import androidx.multidex.MultiDexApplication
import app.nasaqdeck.android.diagnostics.TempDiagnosticsInspector
import app.nasaqdeck.android.firebase.NasaqFirebaseMessagingService
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader

class NasaqApplication : MultiDexApplication() {
    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.TEMP_DIAGNOSTICS_ENABLED) {
            TempDiagnosticsInspector.install(this)
            TempDiagnosticsInspector.log("APP", "NasaqApplication initialized (SDK ${Build.VERSION.SDK_INT})")
        }
        runCatching {
            PDFBoxResourceLoader.init(applicationContext)
        }.onFailure { err ->
            TempDiagnosticsInspector.logError("PDFBOX_INIT", "Failed to initialize PDFBoxResourceLoader", err)
        }
        createNotificationChannels()
        if (BuildConfig.DEFAULT_MODULE != "admin") {
            NasaqFirebaseMessagingService.subscribeAllUsersTopic(this)
        }
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

            val alarmSound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            val alarmAttrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .setFlags(AudioAttributes.FLAG_AUDIBILITY_ENFORCED)
                .build()

            val alarmChannel = NotificationChannel(
                CHANNEL_TASK_ALARM,
                "منبه المهام والمكالمات (يتخطى الصامت)",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "إشعارات المهام اليومية بملء الشاشة ونغمة الرنين حتى في وضع الصامت وعدم الإزعاج"
                enableVibration(true)
                setBypassDnd(true)
                setSound(alarmSound, alarmAttrs)
                lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
            }

            val timerChannel = NotificationChannel(
                CHANNEL_OVERLAY_TIMER,
                "المؤقت العائم ومؤقت الإغلاق",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "مؤقت المشاهدة والمؤقت العائم فوق التطبيقات"
            }

            val screenshotChannel = NotificationChannel(
                CHANNEL_SCREENSHOT_TAG,
                "منظم لقطات الشاشة الفوري",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "تنبيهات تسمية وجدولة حذف لقطات الشاشة"
            }

            val announcementsChannel = NotificationChannel(
                CHANNEL_ANNOUNCEMENTS,
                "إشعارات الإدارة والتحديثات",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "إشعارات عامة وتنبيهات التحديث الإجباري من المطور"
                enableVibration(true)
            }

            val aiAssistantChannel = NotificationChannel(
                CHANNEL_AI_ASSISTANT,
                "مساعد الذكاء الاصطناعي العائم Pro",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "الدائرة العائمة لقراءة الشاشة والتحكم الذكي عبر Gemini"
            }

            val browserStatusChannel = NotificationChannel(
                CHANNEL_BROWSER_AGENT_STATUS,
                "تشغيل المتصفح الذكي بالخلفية",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "إشعار دائم يظهر أثناء عمل الذكاء داخل المتصفح المدمج بالخلفية"
            }

            val browserAlertChannel = NotificationChannel(
                CHANNEL_BROWSER_AGENT_ALERTS,
                "تنبيهات اكتمال مهام المتصفح الذكي",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "إشعار صوتي فور انتهاء المهمة أو عند الحاجة لتدخل المستخدم (مثل CAPTCHA أو رمز تحقق)"
                enableVibration(true)
            }

            nm.createNotificationChannels(
                listOf(
                    alarmChannel,
                    timerChannel,
                    screenshotChannel,
                    announcementsChannel,
                    aiAssistantChannel,
                    browserStatusChannel,
                    browserAlertChannel
                )
            )
        }
    }

    companion object {
        const val CHANNEL_TASK_ALARM = "nasaq_task_alarm_v2"
        const val CHANNEL_OVERLAY_TIMER = "nasaq_overlay_timer_v1"
        const val CHANNEL_SCREENSHOT_TAG = "nasaq_screenshot_tag_v1"
        const val CHANNEL_ANNOUNCEMENTS = "nasaq_announcements_v1"
        const val CHANNEL_AI_ASSISTANT = "nasaq_ai_assistant_v1"
        const val CHANNEL_BROWSER_AGENT_STATUS = "nasaq_browser_agent_status_v1"
        const val CHANNEL_BROWSER_AGENT_ALERTS = "nasaq_browser_agent_alerts_v1"
    }
}

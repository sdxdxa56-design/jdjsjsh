package app.nasaqdeck.android.alarm

import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AlarmOff
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material3.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import app.nasaqdeck.android.MainActivity
import app.nasaqdeck.android.NasaqApplication
import app.nasaqdeck.android.data.DailyTaskItem
import app.nasaqdeck.android.data.NasaqStorage
import app.nasaqdeck.android.diagnostics.TempDiagnosticsInspector

private fun pendingUpdateFlags(): Int {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    } else {
        PendingIntent.FLAG_UPDATE_CURRENT
    }
}

private fun pendingNoCreateFlags(): Int {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
    } else {
        PendingIntent.FLAG_NO_CREATE
    }
}

object TaskAlarmScheduler {
    private fun scheduleWithAlarmClock(
        context: Context,
        triggerAtMillis: Long,
        operation: PendingIntent,
        requestCode: Int
    ) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val showIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("open_module", "tasks")
        }
        val showPi = PendingIntent.getActivity(context, requestCode + 7, showIntent, pendingUpdateFlags())

        // AlarmClock survives Doze, MIUI aggressive background throttling, and notification swipes
        val scheduledClock = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            runCatching {
                am.setAlarmClock(AlarmManager.AlarmClockInfo(triggerAtMillis, showPi), operation)
                true
            }.getOrDefault(false)
        } else false

        if (!scheduledClock) {
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
                    if (am.canScheduleExactAlarms()) {
                        am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, operation)
                    } else {
                        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, operation)
                    }
                }
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.M -> {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, operation)
                }
                else -> {
                    am.setExact(AlarmManager.RTC_WAKEUP, triggerAtMillis, operation)
                }
            }
        }
    }

    fun scheduleTask(context: Context, task: DailyTaskItem) {
        if (!task.enabled || task.triggerAtMillis <= System.currentTimeMillis()) return
        val intent = Intent(context, TaskAlarmReceiver::class.java).apply {
            putExtra("task_id", task.id)
            putExtra("task_title", task.title)
            putExtra("task_notes", task.notes)
            putExtra("mode", "task_alarm")
        }
        val reqCode = task.id.hashCode()
        val pi = PendingIntent.getBroadcast(context, reqCode, intent, pendingUpdateFlags())

        runCatching {
            scheduleWithAlarmClock(context, task.triggerAtMillis, pi, reqCode)
            TempDiagnosticsInspector.log("ALARM", "Scheduled AlarmClock task '${task.title}' at ${task.triggerAtMillis}")
        }.onFailure { err ->
            TempDiagnosticsInspector.logError("ALARM", "Failed scheduling task alarm", err)
        }
    }

    fun cancelTask(context: Context, taskId: String) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(context, TaskAlarmReceiver::class.java)
        val pi = PendingIntent.getBroadcast(
            context,
            taskId.hashCode(),
            intent,
            pendingNoCreateFlags()
        )
        if (pi != null) am.cancel(pi)
    }

    fun scheduleGracefulExitCall(context: Context, callerName: String, delaySeconds: Int) {
        val triggerAt = System.currentTimeMillis() + delaySeconds * 1000L
        val intent = Intent(context, TaskAlarmReceiver::class.java).apply {
            putExtra("task_id", "graceful_exit_${System.currentTimeMillis()}")
            putExtra("task_title", callerName)
            putExtra("task_notes", "مكالمة انسحاب أنيق مجدولة")
            putExtra("mode", "graceful_exit")
        }
        val pi = PendingIntent.getBroadcast(context, 889911, intent, pendingUpdateFlags())
        runCatching {
            scheduleWithAlarmClock(context, triggerAt, pi, 889911)
        }.onFailure { err ->
            TempDiagnosticsInspector.logError("GRACEFUL_EXIT", "Failed scheduling graceful exit alarm", err)
        }
    }

    fun canBypassDnd(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.isNotificationPolicyAccessGranted
        } else {
            true
        }
    }

    fun openDndPermissionSettings(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            runCatching {
                val intent = Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            }
        }
    }
}

class TaskAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val taskId = intent.getStringExtra("task_id") ?: "task"
        val title = intent.getStringExtra("task_title") ?: "مهمة مجدولة"
        val notes = intent.getStringExtra("task_notes") ?: ""
        val mode = intent.getStringExtra("mode") ?: "task_alarm"

        TempDiagnosticsInspector.log("ALARM_FIRE", "Alarm fired ($mode): $title")

        // Brief wake lock handoff so CPU does not sleep before AlarmRingingService starts
        runCatching {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nasaqdeck:alarm_receiver_handoff")
                .acquire(10_000L)
        }

        // Start foreground ringing service (guarantees loud ring even if notifications were swiped away
        // or Android 10-15 blocks direct background startActivity!)
        AlarmRingingService.startRinging(context, taskId, title, notes, mode)

        // Also attempt immediate full-screen UI launch
        val fullScreenIntent = Intent(context, FullScreenAlarmActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra("task_id", taskId)
            putExtra("task_title", title)
            putExtra("task_notes", notes)
            putExtra("mode", mode)
        }
        runCatching { context.startActivity(fullScreenIntent) }
    }
}

/**
 * Foreground Service keeping scheduled alarms & graceful-exit calls ringing loudly
 * regardless of notification dismissal, muted alarm volume, or background Activity limits.
 */
class AlarmRingingService : Service() {
    private var mediaPlayer: MediaPlayer? = null
    private var vibrator: Vibrator? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var savedAlarmVolume: Int? = null
    private var savedRingerMode: Int? = null
    private var savedInterruptionFilter: Int? = null
    private var audioRestored = false
    private var isRinging = false
    private val mainHandler = Handler(Looper.getMainLooper())

    private val volumeGuardRunnable = object : Runnable {
        override fun run() {
            if (!isRinging) return
            enforceMaxAlarmVolume()
            mainHandler.postDelayed(this, 1500L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopRingingAndRestore()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val taskId = intent.getStringExtra("task_id") ?: "task"
                val title = intent.getStringExtra("task_title") ?: "مهمة مجدولة"
                val notes = intent.getStringExtra("task_notes") ?: ""
                val mode = intent.getStringExtra("mode") ?: "task_alarm"

                promoteToForeground(taskId, title, notes, mode)
                if (!isRinging) {
                    startContinuousRingtone()
                }
            }
        }
        return START_STICKY
    }

    private fun promoteToForeground(taskId: String, title: String, notes: String, mode: String) {
        val fullScreenIntent = Intent(this, FullScreenAlarmActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra("task_id", taskId)
            putExtra("task_title", title)
            putExtra("task_notes", notes)
            putExtra("mode", mode)
        }
        val fullScreenPi = PendingIntent.getActivity(this, 99101, fullScreenIntent, pendingUpdateFlags())

        val stopIntent = Intent(this, AlarmRingingService::class.java).apply { action = ACTION_STOP }
        val stopPi = PendingIntent.getService(this, 99102, stopIntent, pendingUpdateFlags())

        val notif = NotificationCompat.Builder(this, NasaqApplication.CHANNEL_TASK_ALARM)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle(if (mode == "graceful_exit") "مكالمة واردة: $title" else "تنبيه مهمة: $title")
            .setContentText(notes.ifBlank { "يرن الآن — اضغط لإيقاف الرنين" })
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(if (mode == "graceful_exit") NotificationCompat.CATEGORY_CALL else NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(false)
            .setContentIntent(fullScreenPi)
            .setFullScreenIntent(fullScreenPi, true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "إيقاف الرنين", stopPi)
            .build()

        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        } else 0
        ServiceCompat.startForeground(this, NOTIF_ID, notif, fgsType)
    }

    private fun enforceMaxAlarmVolume() {
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && nm.isNotificationPolicyAccessGranted) {
                if (savedInterruptionFilter == null) savedInterruptionFilter = nm.currentInterruptionFilter
                if (nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL) {
                    nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
                }
                if (savedRingerMode == null) savedRingerMode = am.ringerMode
                if (am.ringerMode != AudioManager.RINGER_MODE_NORMAL) {
                    am.ringerMode = AudioManager.RINGER_MODE_NORMAL
                }
            }
            if (savedAlarmVolume == null) {
                savedAlarmVolume = am.getStreamVolume(AudioManager.STREAM_ALARM)
            }
            val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            if (maxVol > 0 && am.getStreamVolume(AudioManager.STREAM_ALARM) < maxVol) {
                am.setStreamVolume(AudioManager.STREAM_ALARM, maxVol, 0)
            }
        }
    }

    private fun startContinuousRingtone() {
        isRinging = true
        audioRestored = false

        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nasaqdeck:alarm_ringing").apply {
                acquire(10 * 60 * 1000L)
            }
        }

        enforceMaxAlarmVolume()
        mainHandler.removeCallbacks(volumeGuardRunnable)
        mainHandler.postDelayed(volumeGuardRunnable, 1500L)

        runCatching {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            mediaPlayer = MediaPlayer().apply {
                setDataSource(applicationContext, uri)
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .setFlags(AudioAttributes.FLAG_AUDIBILITY_ENFORCED)
                        .build()
                )
                setVolume(1.0f, 1.0f)
                isLooping = true
                prepare()
                start()
            }
        }.onFailure { err ->
            TempDiagnosticsInspector.logError("RINGTONE", "Unable to start alarm ringtone in service", err)
        }

        runCatching {
            vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            val pattern = longArrayOf(0, 700, 500, 700, 900)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator?.vibrate(
                    VibrationEffect.createWaveform(pattern, 0),
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build()
                )
            } else {
                @Suppress("DEPRECATION")
                vibrator?.vibrate(pattern, 0)
            }
        }
    }

    private fun stopRingingAndRestore() {
        isRinging = false
        mainHandler.removeCallbacks(volumeGuardRunnable)
        runCatching {
            mediaPlayer?.stop()
            mediaPlayer?.release()
        }
        mediaPlayer = null
        runCatching { vibrator?.cancel() }
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null

        if (!audioRestored) {
            audioRestored = true
            runCatching {
                val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                savedAlarmVolume?.let { am.setStreamVolume(AudioManager.STREAM_ALARM, it, 0) }
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && nm.isNotificationPolicyAccessGranted) {
                    savedRingerMode?.let { am.ringerMode = it }
                    savedInterruptionFilter?.let { nm.setInterruptionFilter(it) }
                }
            }
            savedAlarmVolume = null
            savedRingerMode = null
            savedInterruptionFilter = null
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onDestroy() {
        stopRingingAndRestore()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "app.nasaqdeck.alarm.ACTION_START"
        const val ACTION_STOP = "app.nasaqdeck.alarm.ACTION_STOP"
        private const val NOTIF_ID = 99100

        fun startRinging(context: Context, taskId: String, title: String, notes: String, mode: String) {
            val intent = Intent(context, AlarmRingingService::class.java).apply {
                action = ACTION_START
                putExtra("task_id", taskId)
                putExtra("task_title", title)
                putExtra("task_notes", notes)
                putExtra("mode", mode)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stopRinging(context: Context) {
            val intent = Intent(context, AlarmRingingService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
        }
    }
}

class BootRescheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED ||
            intent.action == Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            NasaqStorage.loadTasks(context).forEach { task ->
                TaskAlarmScheduler.scheduleTask(context, task)
            }
        }
    }
}

class FullScreenAlarmActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
            val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            km.requestDismissKeyguard(this, null)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            )
        }

        val taskId = intent.getStringExtra("task_id") ?: "task"
        val title = intent.getStringExtra("task_title") ?: "مهمة مجدولة"
        val notes = intent.getStringExtra("task_notes") ?: ""
        val mode = intent.getStringExtra("mode") ?: "task_alarm"

        // Ensure foreground ringing service is active (idempotent if already ringing)
        AlarmRingingService.startRinging(applicationContext, taskId, title, notes, mode)

        setContent {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(Color(0xFF07131E), Color(0xFF0F2936), Color(0xFF090D16))
                        )
                    )
                    .padding(24.dp)
            ) {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.SpaceBetween,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Spacer(Modifier.height(24.dp))

                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Surface(
                            shape = CircleShape,
                            color = Color(0xFF14B8A6).copy(alpha = 0.2f),
                            modifier = Modifier.size(96.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = if (mode == "graceful_exit") Icons.Default.Call else Icons.Default.NotificationsActive,
                                    contentDescription = null,
                                    tint = Color(0xFF5EEAD4),
                                    modifier = Modifier.size(44.dp)
                                )
                            }
                        }

                        Spacer(Modifier.height(24.dp))

                        Text(
                            text = if (mode == "graceful_exit") "مكالمة واردة..." else "حان موعد مهمتك الآن",
                            color = Color(0xFF5EEAD4),
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium
                        )

                        Spacer(Modifier.height(12.dp))

                        Text(
                            text = title,
                            color = Color.White,
                            fontSize = 30.sp,
                            fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.Center
                        )

                        if (notes.isNotBlank()) {
                            Spacer(Modifier.height(14.dp))
                            Surface(
                                color = Color.White.copy(alpha = 0.08f),
                                shape = RoundedCornerShape(16.dp)
                            ) {
                                Text(
                                    text = notes,
                                    color = Color(0xFFE2E8F0),
                                    fontSize = 16.sp,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.padding(16.dp)
                                )
                            }
                        }
                    }

                    Button(
                        onClick = {
                            AlarmRingingService.stopRinging(applicationContext)
                            finish()
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626)),
                        shape = RoundedCornerShape(20.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(64.dp)
                    ) {
                        Icon(Icons.Default.AlarmOff, contentDescription = null, tint = Color.White)
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = if (mode == "graceful_exit") "إنهاء المكالمة" else "إيقاف الرنين",
                            color = Color.White,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }
}

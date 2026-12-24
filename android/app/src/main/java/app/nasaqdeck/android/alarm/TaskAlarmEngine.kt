package app.nasaqdeck.android.alarm

import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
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
    fun scheduleTask(context: Context, task: DailyTaskItem) {
        if (!task.enabled || task.triggerAtMillis <= System.currentTimeMillis()) return
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(context, TaskAlarmReceiver::class.java).apply {
            putExtra("task_id", task.id)
            putExtra("task_title", task.title)
            putExtra("task_notes", task.notes)
            putExtra("mode", "task_alarm")
        }
        val pi = PendingIntent.getBroadcast(
            context,
            task.id.hashCode(),
            intent,
            pendingUpdateFlags()
        )

        runCatching {
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
                    if (am.canScheduleExactAlarms()) {
                        am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, task.triggerAtMillis, pi)
                    } else {
                        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, task.triggerAtMillis, pi)
                    }
                }
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.M -> {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, task.triggerAtMillis, pi)
                }
                else -> {
                    am.setExact(AlarmManager.RTC_WAKEUP, task.triggerAtMillis, pi)
                }
            }
            TempDiagnosticsInspector.log("ALARM", "Scheduled task '${task.title}' at ${task.triggerAtMillis}")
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
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(context, TaskAlarmReceiver::class.java).apply {
            putExtra("task_id", "graceful_exit_${System.currentTimeMillis()}")
            putExtra("task_title", callerName)
            putExtra("task_notes", "مكالمة انسحاب أنيق مجدولة")
            putExtra("mode", "graceful_exit")
        }
        val pi = PendingIntent.getBroadcast(
            context,
            889911,
            intent,
            pendingUpdateFlags()
        )
        runCatching {
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
                    if (am.canScheduleExactAlarms()) {
                        am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                    } else {
                        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                    }
                }
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.M -> {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                }
                else -> {
                    am.setExact(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                }
            }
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

        val fullScreenIntent = Intent(context, FullScreenAlarmActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra("task_title", title)
            putExtra("task_notes", notes)
            putExtra("mode", mode)
        }

        val fullScreenPi = PendingIntent.getActivity(
            context,
            taskId.hashCode(),
            fullScreenIntent,
            pendingUpdateFlags()
        )

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notification = NotificationCompat.Builder(context, NasaqApplication.CHANNEL_TASK_ALARM)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle(if (mode == "graceful_exit") "مكالمة واردة: $title" else "تنبيه مهمة: $title")
            .setContentText(notes.ifBlank { "اضغط لفتح التنبيه وإيقاف الرنين" })
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(if (mode == "graceful_exit") NotificationCompat.CATEGORY_CALL else NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setFullScreenIntent(fullScreenPi, true)
            .build()

        nm.notify(taskId.hashCode(), notification)
        runCatching { context.startActivity(fullScreenIntent) }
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
    private var mediaPlayer: MediaPlayer? = null
    private var vibrator: Vibrator? = null
    private var savedAlarmVolume: Int? = null
    private var savedRingerMode: Int? = null
    private var savedInterruptionFilter: Int? = null
    private var audioRestored = false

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

        val title = intent.getStringExtra("task_title") ?: "مهمة مجدولة"
        val notes = intent.getStringExtra("task_notes") ?: ""
        val mode = intent.getStringExtra("mode") ?: "task_alarm"

        startContinuousRingtone()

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
                            stopRingtone()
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

    private fun startContinuousRingtone() {
        audioRestored = false
        // Temporarily override DND, silent mode, and low alarm volume so scheduled alarms ALWAYS ring loudly
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && nm.isNotificationPolicyAccessGranted) {
                savedInterruptionFilter = nm.currentInterruptionFilter
                if (nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL) {
                    nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
                }
                savedRingerMode = am.ringerMode
                if (am.ringerMode != AudioManager.RINGER_MODE_NORMAL) {
                    am.ringerMode = AudioManager.RINGER_MODE_NORMAL
                }
            }
            savedAlarmVolume = am.getStreamVolume(AudioManager.STREAM_ALARM)
            val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            if (maxVol > 0) {
                am.setStreamVolume(AudioManager.STREAM_ALARM, maxVol, 0)
            }
        }.onFailure { err ->
            TempDiagnosticsInspector.logWarn("RINGTONE", "Volume/DND boost skipped: ${err.message}")
        }

        runCatching {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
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
            TempDiagnosticsInspector.logError("RINGTONE", "Unable to start alarm ringtone", err)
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

    private fun stopRingtone() {
        runCatching {
            mediaPlayer?.stop()
            mediaPlayer?.release()
        }
        mediaPlayer = null
        runCatching { vibrator?.cancel() }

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
    }

    override fun onDestroy() {
        stopRingtone()
        super.onDestroy()
    }
}

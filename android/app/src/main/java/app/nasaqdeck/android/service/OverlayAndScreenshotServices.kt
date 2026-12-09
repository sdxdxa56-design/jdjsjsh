package app.nasaqdeck.android.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.nasaqdeck.android.NasaqApplication
import app.nasaqdeck.android.data.NasaqStorage
import app.nasaqdeck.android.diagnostics.TempDiagnosticsInspector
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Feature 4d: Draggable Floating Mini Timer Window over ANY application.
 */
class FloatingTimerService : Service() {
    private var windowManager: WindowManager? = null
    private var rootView: LinearLayout? = null
    private var timerText: TextView? = null
    private val handler = Handler(Looper.getMainLooper())
    private var remainingSeconds = 1800
    private var paused = false

    private val ticker = object : Runnable {
        override fun run() {
            if (!paused && remainingSeconds > 0) {
                remainingSeconds--
            }
            val min = remainingSeconds / 60
            val sec = remainingSeconds % 60
            timerText?.text = String.format(Locale.US, "%02d:%02d", min, sec)
            if (remainingSeconds == 0) {
                timerText?.setTextColor(Color.parseColor("#F87171"))
            }
            handler.postDelayed(this, 1000L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        remainingSeconds = (intent?.getIntExtra(EXTRA_MINUTES, 25) ?: 25) * 60
        startForegroundCompat()
        showFloatingOverlay()
        handler.removeCallbacks(ticker)
        handler.post(ticker)
        return START_STICKY
    }

    private fun startForegroundCompat() {
        val notification = NotificationCompat.Builder(this, NasaqApplication.CHANNEL_OVERLAY_TIMER)
            .setSmallIcon(android.R.drawable.ic_menu_recent_history)
            .setContentTitle("المؤقت العائم نشط")
            .setContentText("يظهر فوق التطبيقات لمتابعة وقتك")
            .setOngoing(true)
            .build()
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else 0
        ServiceCompat.startForeground(this, 4041, notification, fgsType)
    }

    private fun showFloatingOverlay() {
        if (rootView != null) return
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 48
            y = 180
        }

        val bg = GradientDrawable().apply {
            setColor(Color.parseColor("#E60F172A"))
            cornerRadius = 40f
            setStroke(2, Color.parseColor("#14B8A6"))
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = bg
            setPadding(28, 16, 28, 16)
            gravity = Gravity.CENTER_VERTICAL
        }

        val tv = TextView(this).apply {
            text = "25:00"
            setTextColor(Color.parseColor("#5EEAD4"))
            textSize = 15f
        }
        val closeBtn = TextView(this).apply {
            text = "  ✕"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 15f
            setOnClickListener { stopSelf() }
        }

        container.addView(tv)
        container.addView(closeBtn)

        var initialX = 0
        var initialY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false

        container.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (kotlin.math.abs(dx) > 6 || kotlin.math.abs(dy) > 6) moved = true
                    params.x = initialX + dx
                    params.y = initialY + dy
                    windowManager?.updateViewLayout(container, params)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) paused = !paused
                    true
                }
                else -> false
            }
        }

        runCatching {
            windowManager?.addView(container, params)
            rootView = container
            timerText = tv
            TempDiagnosticsInspector.log("FLOATING_TIMER", "Floating overlay window attached")
        }.onFailure { err ->
            TempDiagnosticsInspector.logError("FLOATING_TIMER", "Failed attaching floating overlay", err)
            stopSelf()
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(ticker)
        rootView?.let { runCatching { windowManager?.removeView(it) } }
        rootView = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_MINUTES = "extra_minutes"
        const val ACTION_STOP = "app.nasaqdeck.STOP_FLOATING_TIMER"
    }
}

/**
 * Feature 4b: Screenshot ContentObserver + Auto-Delete WorkManager Worker.
 */
class ScreenshotDeleteWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val uriStr = inputData.getString("uri") ?: return Result.success()
        val id = inputData.getString("id") ?: ""
        runCatching {
            applicationContext.contentResolver.delete(Uri.parse(uriStr), null, null)
            val updated = NasaqStorage.loadTaggedScreenshots(applicationContext).filterNot { it.id == id }
            NasaqStorage.saveTaggedScreenshots(applicationContext, updated)
            TempDiagnosticsInspector.log("SCREENSHOT_PURGE", "Auto-deleted temporary screenshot $id")
        }.onFailure { err ->
            TempDiagnosticsInspector.logError("SCREENSHOT_PURGE", "Failed deleting scheduled screenshot", err)
        }
        return Result.success()
    }

    companion object {
        fun scheduleDeletion(context: Context, id: String, uriString: String, delayMinutes: Long) {
            val data = Data.Builder()
                .putString("id", id)
                .putString("uri", uriString)
                .build()
            val req = OneTimeWorkRequestBuilder<ScreenshotDeleteWorker>()
                .setInputData(data)
                .setInitialDelay(delayMinutes, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context).enqueue(req)
        }
    }
}

class ScreenshotWatcherService : Service() {
    private var observer: ContentObserver? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = NotificationCompat.Builder(this, NasaqApplication.CHANNEL_SCREENSHOT_TAG)
            .setSmallIcon(android.R.drawable.ic_menu_gallery)
            .setContentTitle("مراقب لقطات الشاشة نشط")
            .setContentText("جاهز لوسم وجدولة حذف اللقطات المؤقتة")
            .setOngoing(true)
            .build()
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else 0
        ServiceCompat.startForeground(this, 4042, notification, fgsType)

        if (observer == null) {
            observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean, uri: Uri?) {
                    super.onChange(selfChange, uri)
                    if (uri != null && uri.toString().contains("images")) {
                        TempDiagnosticsInspector.log("SCREENSHOT_WATCH", "Detected media image change: $uri")
                    }
                }
            }
            contentResolver.registerContentObserver(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                true,
                observer!!
            )
        }
        return START_STICKY
    }

    override fun onDestroy() {
        observer?.let { contentResolver.unregisterContentObserver(it) }
        super.onDestroy()
    }
}

package app.nasaqdeck.android.firebase

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import app.nasaqdeck.android.MainActivity
import app.nasaqdeck.android.NasaqApplication
import app.nasaqdeck.android.R
import app.nasaqdeck.android.diagnostics.TempDiagnosticsInspector
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

class NasaqFirebaseMessagingService : FirebaseMessagingService() {

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        TempDiagnosticsInspector.log("FCM", "FCM token refreshed (${token.take(10)}...)")
        subscribeAllUsersTopic(applicationContext)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        super.onMessageReceived(message)
        val title = message.notification?.title
            ?: message.data["title"]
            ?: "نَسَق دِك | إشعار هام"
        val body = message.notification?.body
            ?: message.data["body"]
            ?: ""

        if (message.data["force_update"] == "true") {
            val pushMinCode = message.data["force_update_min_code"]?.toLongOrNull() ?: 0L
            ForceUpdateManager.markRemoteRefreshNeeded(applicationContext, pushMinCode)
            sendBroadcast(
                Intent(ForceUpdateManager.ACTION_FORCE_UPDATE_REFRESH)
                    .setPackage(packageName)
            )
            TempDiagnosticsInspector.log("FCM", "force_update=true received (minCode=$pushMinCode) — broadcast sent")
        }

        if (body.isNotBlank() || message.notification != null) {
            showAnnouncementNotification(title, body)
        }
    }

    private fun showAnnouncementNotification(title: String, body: String) {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val pi = PendingIntent.getActivity(
            this,
            System.currentTimeMillis().toInt(),
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notification = NotificationCompat.Builder(this, NasaqApplication.CHANNEL_ANNOUNCEMENTS)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()

        nm.notify((System.currentTimeMillis() % 100000).toInt(), notification)
    }

    companion object {
        const val TOPIC_ALL_USERS = "all_users"

        fun subscribeAllUsersTopic(context: Context) {
            runCatching {
                if (FirebaseApp.getApps(context).isNotEmpty()) {
                    FirebaseMessaging.getInstance().subscribeToTopic(TOPIC_ALL_USERS)
                        .addOnSuccessListener {
                            TempDiagnosticsInspector.log("FCM", "Subscribed to topic: $TOPIC_ALL_USERS")
                        }
                }
            }
        }
    }
}

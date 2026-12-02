package com.example.emergencysoscommunicationapp

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

class FirebaseMessagingService : FirebaseMessagingService() {

    companion object {
        const val ACTIVE_SOS_NOTIFICATION_ID = 1001
        private const val PREFS_PROCESSED_SESSIONS = "PROCESSED_SOS_SESSIONS"

        internal fun buildDedupeKey(senderUserId: String, sosSessionId: String): String {
            return "${senderUserId}_${sosSessionId}"
        }

        internal fun shouldMarkSessionProcessed(sosSessionId: String, notificationPosted: Boolean): Boolean {
            return sosSessionId.isNotBlank() && notificationPosted
        }
    }

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        Log.d("SOS_FIREBASE", "New FCM token generated for device")
        val userId = SosStateManager.getUserId(this)
        val role = SosStateManager.getDeviceRole(this)
        FcmTokenManager.registerDeviceToken(this, userId = userId, role = role)

        if (role == SosStateManager.ROLE_GUARDIAN) {
            val linkedVictimId = SosStateManager.getLinkedVictimId(this)
            if (linkedVictimId.isNotBlank()) {
                FcmTokenManager.linkGuardianToken(
                    context = this,
                    victimUserId = linkedVictimId,
                    guardianUserId = userId
                )
            }
        }
    }

    override fun onMessageReceived(message: RemoteMessage) {
        val sosSessionId = message.data["sosSessionId"] ?: message.data["sessionId"] ?: ""
        val senderUserId = message.data["senderUserId"] ?: ""
        val role = message.data["role"] ?: "guardian"
        val eventType = message.data["eventType"] ?: "sos_active"

        Log.d("SOS_NOTIFICATION", "FCM received: senderUserId=$senderUserId, sosSessionId=$sosSessionId, eventType=$eventType")

        if (senderUserId.isBlank()) {
            Log.w("SOS_NAVIGATION", "Ignored FCM notification with missing senderUserId")
            return
        }

        // Exclude victim device: Do not notify the device that activated the SOS
        if (role.equals("victim", ignoreCase = true) || isCurrentDeviceSender(senderUserId)) {
            Log.d("SOS_NAVIGATION", "Ignored notification on sender device for user $senderUserId")
            return
        }

        // Deduplication check: Ignore if this sender + session + eventType notification was already processed
        val dedupeSessionKey = if (eventType == "audio_ready") "${sosSessionId}_audio" else sosSessionId
        val dedupeKey = buildDedupeKey(senderUserId, dedupeSessionKey)
        if (sosSessionId.isNotBlank() && isSessionAlreadyProcessed(dedupeKey)) {
            Log.d("SOS_NAVIGATION", "Duplicate FCM notification ignored for $dedupeKey")
            return
        }

        val title = message.notification?.title ?: message.data["title"] ?: "🚨 Emergency SOS Alert"
        val body = message.notification?.body ?: message.data["body"] ?: "Emergency SOS active. Tap to view live location."

        val posted = showSOSNotification(title, body, senderUserId, sosSessionId)
        if (shouldMarkSessionProcessed(sosSessionId, posted)) {
            markSessionProcessed(dedupeKey)
        }
    }

    private fun isCurrentDeviceSender(senderUserId: String): Boolean {
        val currentUserId = SosStateManager.getUserId(this)
        return senderUserId.equals(currentUserId, ignoreCase = true) && SosStateManager.isSosActive(this)
    }

    private fun isSessionAlreadyProcessed(sessionId: String): Boolean {
        val prefs = getSharedPreferences(PREFS_PROCESSED_SESSIONS, Context.MODE_PRIVATE)
        return prefs.contains(sessionId)
    }

    private fun markSessionProcessed(sessionId: String) {
        val prefs = getSharedPreferences(PREFS_PROCESSED_SESSIONS, Context.MODE_PRIVATE)
        prefs.edit().putLong(sessionId, System.currentTimeMillis()).apply()
    }

    private fun showSOSNotification(title: String, body: String, senderUserId: String, sosSessionId: String): Boolean {
        val channelId = "sos_alert_channel"

        val receiverIntent = Intent(this, ReceiverMapActivity::class.java).apply {
            action = "com.example.emergencysoscommunicationapp.OPEN_LIVE_TRACKING"
            data = Uri.parse(
                "emergencysos://livetrack" +
                "?senderUserId=${Uri.encode(senderUserId)}" +
                "&sosSessionId=${Uri.encode(sosSessionId)}"
            )
            putExtra("senderUserId", senderUserId)
            putExtra("sosSessionId", sosSessionId)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }

        val notificationId = if (sosSessionId.isNotBlank()) {
            (senderUserId + "_" + sosSessionId).hashCode()
        } else {
            ("fcm_" + senderUserId).hashCode()
        }

        val pendingIntent = PendingIntent.getActivity(
            this,
            notificationId,
            receiverIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val soundUri = Uri.parse("android.resource://$packageName/${R.raw.alert}")
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "SOS Guardian Alerts",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "High Priority Emergency SOS Notifications for Guardians"
                setSound(
                    soundUri,
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 500, 500, 500)
            }
            notificationManager.createNotificationChannel(channel)
        }

        val notification = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            Log.e("SOS_NOTIFICATION", "Cannot display SOS notification: POST_NOTIFICATIONS permission not granted")
            return false
        }

        return try {
            notificationManager.notify(notificationId, notification)
            Log.d("SOS_NAVIGATION", "Posted guardian notification (ID: $notificationId) targeting ReceiverMapActivity with data=${receiverIntent.data}")
            true
        } catch (e: SecurityException) {
            Log.e("SOS_NOTIFICATION", "SecurityException posting SOS notification: ${e.message}", e)
            false
        } catch (e: Exception) {
            Log.e("SOS_NOTIFICATION", "Failed to post SOS notification: ${e.message}", e)
            false
        }
    }
}

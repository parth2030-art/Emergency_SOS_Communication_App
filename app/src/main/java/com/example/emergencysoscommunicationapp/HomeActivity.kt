package com.example.emergencysoscommunicationapp

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.hardware.Sensor
import android.hardware.SensorManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CountDownTimer
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.telephony.SmsManager
import android.util.Log
import android.view.View
import android.view.animation.AlphaAnimation
import android.view.animation.Animation
import android.view.animation.AnimationSet
import android.view.animation.ScaleAnimation
import android.widget.Button
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import com.google.android.gms.location.*
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.firebase.database.FirebaseDatabase
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class HomeActivity : AppCompatActivity() {

    companion object {
        private const val PREFS_SOS_STATE = "SOS_STATE_PREFS"
        private const val KEY_IS_SOS_ACTIVE = "is_sos_active"
        private const val KEY_SESSION_ID = "active_session_id"
        private const val PERMISSION_REQUEST_SOS_RECORD_AUDIO = 301
        internal const val ASSISTANT_AUTO_LAUNCH_DELAY_MS = 10_000L

        internal fun shouldScheduleAssistantLaunch(
            sessionId: String?,
            alreadyScheduledSessionId: String?
        ): Boolean {
            val clean = sessionId?.trim().orEmpty()
            if (clean.isEmpty()) return false
            return clean != alreadyScheduledSessionId?.trim().orEmpty()
        }

        internal fun shouldLaunchAssistantForSession(
            scheduledSessionId: String?,
            isSosCurrentlyActive: Boolean,
            currentActiveSessionId: String?
        ): Boolean {
            if (!isSosCurrentlyActive) return false
            val scheduled = scheduledSessionId?.trim().orEmpty()
            val active = currentActiveSessionId?.trim().orEmpty()
            return scheduled.isNotEmpty() && scheduled == active
        }
    }

    private val fusedLocationClient by lazy {
        LocationServices.getFusedLocationProviderClient(this)
    }

    @Volatile
    private var isSosActive = false
    @Volatile
    private var isSosStarting = false
    private var currentSessionId: String = ""

    private var mediaPlayer: MediaPlayer? = null

    private var sensorManager: SensorManager? = null
    private var shakeDetector: ShakeDetector? = null
    private var countdownDialog: AlertDialog? = null
    private var countdownTimer: CountDownTimer? = null
    private var isReceiverRegistered = false
    private var isRecordingReceiverRegistered = false
    private var isDeliveryReceiverRegistered = false
    private var isSirenDuckReceiverRegistered = false

    private val sirenDuckReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AssistantVoiceManager.ACTION_VOICE_SIREN_DUCK) {
                val duck = intent.getBooleanExtra(AssistantVoiceManager.EXTRA_DUCK_SIREN, false)
                try {
                    val vol = if (duck) 0.08f else 1.0f
                    mediaPlayer?.setVolume(vol, vol)
                } catch (_: Exception) {
                    // Ignore if mediaPlayer is not initialized or released
                }
            }
        }
    }

    private val recordingCountdownHandler = Handler(Looper.getMainLooper())
    private val assistantLaunchHandler = Handler(Looper.getMainLooper())
    private var assistantLaunchRunnable: Runnable? = null
    private var scheduledAssistantSessionId: String? = null
    private val recordingCountdownRunnable = object : Runnable {
        override fun run() {
            if (AudioRecordingManager.isRecording) {
                val elapsed = (System.currentTimeMillis() - AudioRecordingManager.recordingStartTime) / 1000
                val remaining = (20 - elapsed).coerceAtLeast(0).toInt()
                val btnStop = findViewById<MaterialButton>(R.id.btnStopRecordingHome)
                btnStop?.text = "Stop Recording (${remaining}s)"
                if (remaining > 0) {
                    recordingCountdownHandler.postDelayed(this, 1000)
                }
            } else {
                hideStopRecordingButton()
            }
        }
    }

    private val sosStoppedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == SosStateManager.ACTION_SOS_STOPPED) {
                Log.d("HomeActivity", "Received ACTION_SOS_STOPPED broadcast. Restoring UI.")
                cancelScheduledAssistantLaunch()
                if (AudioRecordingManager.isRecording) {
                    val savedFile = AudioRecordingManager.stopRecording(this@HomeActivity)
                    if (savedFile != null) {
                        Toast.makeText(this@HomeActivity, "Emergency audio finalized & delivering to guardians...", Toast.LENGTH_SHORT).show()
                    }
                }
                hideStopRecordingButton()
                restoreSosStateUI()
                stopSosAlarm()
                updateAudioDeliveryUI()
            }
        }
    }

    private val recordingStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioRecordingManager.ACTION_RECORDING_STATE_CHANGED) {
                updateAudioDeliveryUI()
            }
        }
    }

    private val deliveryStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioDeliveryManager.ACTION_DELIVERY_STATE_CHANGED) {
                updateAudioDeliveryUI()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_home)

        AudioDeliveryManager.init(this)

        val requiredPermissions = mutableListOf(
            Manifest.permission.SEND_SMS,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requiredPermissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        val missingPermissions = requiredPermissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }

        if (missingPermissions.isNotEmpty()) {
            ActivityCompat.requestPermissions(
                this,
                missingPermissions.toTypedArray(),
                100
            )
        }

        // Initialize shake detector
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        shakeDetector = ShakeDetector {
            runOnUiThread {
                handleShakeTrigger()
            }
        }

        // Register multi-device FCM Token in Firebase Realtime Database with this device's actual role
        val userId = SosStateManager.getUserId(this)
        val role = SosStateManager.getDeviceRole(this)
        FcmTokenManager.registerDeviceToken(this, userId = userId, role = role)
        if (role == SosStateManager.ROLE_GUARDIAN) {
            val linkedVictimId = SosStateManager.getLinkedVictimId(this)
            if (linkedVictimId.isNotBlank()) {
                FcmTokenManager.linkGuardianToken(this, victimUserId = linkedVictimId, guardianUserId = userId)
            }
        }

        val btnSOS = findViewById<Button>(R.id.btnSOS)
        val btnContacts = findViewById<MaterialCardView>(R.id.btnContacts)
        val btnCall = findViewById<MaterialCardView>(R.id.btnCall)
        val btnSMS = findViewById<MaterialCardView>(R.id.btnSMS)
        val btnLocation = findViewById<MaterialCardView>(R.id.btnLocation)
        val btnStopSOS = findViewById<Button>(R.id.btnStopSOS)
        val btnSettings = findViewById<ImageButton>(R.id.btnSettings)
        val btnRecordings = findViewById<ImageButton>(R.id.btnRecordings)
        val btnStopRecordingHome = findViewById<MaterialButton>(R.id.btnStopRecordingHome)
        val audioDeliveryStatusContainer = findViewById<View>(R.id.audioDeliveryStatusContainer)

        btnSOS.setOnClickListener {
            Log.d("SOS_DEBUG", "SOS Button clicked by user")
            activateSosOnce()
        }

        btnStopRecordingHome?.setOnClickListener {
            stopSosAudioRecordingEarly()
        }

        btnSMS.setOnClickListener {
            startActivity(Intent(this, SMSActivity::class.java))
        }

        btnContacts.setOnClickListener {
            startActivity(Intent(this, ContactsActivity::class.java))
        }

        btnLocation.setOnClickListener {
            startActivity(Intent(this, LocationActivity::class.java))
        }

        btnCall.setOnClickListener {
            startActivity(Intent(this, CallContactsActivity::class.java))
        }

        btnStopSOS.setOnClickListener {
            stopLiveLocationTracking()
        }

        btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        btnRecordings.setOnClickListener {
            startActivity(Intent(this, AudioRecordingsActivity::class.java))
        }

        findViewById<MaterialButton>(R.id.btnEmergencyAssistant)?.setOnClickListener {
            openEmergencyAssistant(
                sessionId = if (SosStateManager.isSosActive(this)) SosStateManager.getActiveSessionId(this) else "",
                launchSource = EmergencyAssistantActivity.SOURCE_MANUAL
            )
        }

        audioDeliveryStatusContainer?.setOnClickListener {
            if (AudioDeliveryManager.currentState == AudioDeliveryManager.DeliveryState.FAILED ||
                AudioDeliveryManager.currentState == AudioDeliveryManager.DeliveryState.PENDING) {
                Toast.makeText(this, "Retrying recording upload to guardians...", Toast.LENGTH_SHORT).show()
                AudioDeliveryManager.retryPendingUpload(this)
            } else {
                startActivity(Intent(this, AudioRecordingsActivity::class.java))
            }
        }

        restoreSosStateUI()
        startPulseAnimation()
        updateLocationStatusUI()
        updateAudioDeliveryUI()

        try {
            ContextCompat.registerReceiver(
                this,
                sirenDuckReceiver,
                IntentFilter(AssistantVoiceManager.ACTION_VOICE_SIREN_DUCK),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            isSirenDuckReceiverRegistered = true
        } catch (_: Exception) {
            isSirenDuckReceiverRegistered = false
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 100) {
            updateLocationStatusUI()
        } else if (requestCode == PERMISSION_REQUEST_SOS_RECORD_AUDIO) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                Log.d("HomeActivity", "Microphone permission granted by user on SOS trigger. Starting 20s recording...")
                if (isSosActive) {
                    startSosAudioRecording(currentSessionId)
                }
            } else {
                Log.w("HomeActivity", "Microphone permission denied by user on SOS trigger.")
                AudioDeliveryManager.setMicrophoneDeniedState(this)
                updateAudioDeliveryUI()
                Toast.makeText(this, "Microphone permission denied. Emergency audio recording skipped.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        restoreSosStateUI()
        startPulseAnimation()
        updateLocationStatusUI()
        updateAudioDeliveryUI()

        // Register broadcast receiver to catch STOP SOS actions from the Foreground Service notification
        val filter = IntentFilter(SosStateManager.ACTION_SOS_STOPPED)
        try {
            ContextCompat.registerReceiver(
                this,
                sosStoppedReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            isReceiverRegistered = true
        } catch (e: Exception) {
            Log.e("HomeActivity", "Error registering sosStoppedReceiver: ${e.message}")
        }

        // Register broadcast receiver for audio recording state changes
        val recFilter = IntentFilter(AudioRecordingManager.ACTION_RECORDING_STATE_CHANGED)
        try {
            ContextCompat.registerReceiver(
                this,
                recordingStateReceiver,
                recFilter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            isRecordingReceiverRegistered = true
        } catch (e: Exception) {
            Log.e("HomeActivity", "Error registering recordingStateReceiver: ${e.message}")
        }

        // Register broadcast receiver for audio delivery state changes
        val delFilter = IntentFilter(AudioDeliveryManager.ACTION_DELIVERY_STATE_CHANGED)
        try {
            ContextCompat.registerReceiver(
                this,
                deliveryStateReceiver,
                delFilter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            isDeliveryReceiverRegistered = true
        } catch (e: Exception) {
            Log.e("HomeActivity", "Error registering deliveryStateReceiver: ${e.message}")
        }

        // If tracking was stopped from notification or LocationActivity, clean up siren
        if (!SosStateManager.isSosActive(this)) {
            stopSosAlarm()
        }

        // Register shake detector if enabled in settings
        val prefs = getSharedPreferences("SOS_SETTINGS", MODE_PRIVATE)
        val isShakeEnabled = prefs.getBoolean("shake_sos_enabled", false)
        val sensitivityStr = prefs.getString("shake_sensitivity", "Medium") ?: "Medium"
        shakeDetector?.setSensitivity(sensitivityStr)

        if (isShakeEnabled) {
            sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { sensor ->
                sensorManager?.registerListener(shakeDetector, sensor, SensorManager.SENSOR_DELAY_UI)
            }
        }

        // Sync pending offline locations if internet is available
        if (NetworkMonitor.isInternetAvailable(this)) {
            if (OfflineLocationQueue.hasQueuedLocations(this)) {
                Log.d("HomeActivity", "Pending offline locations detected on resume. Syncing to Firebase.")
                OfflineLocationQueue.syncQueueToFirebase(this)
            } else if (SosRouteHistoryManager.hasPendingStop(this)) {
                SosRouteHistoryManager.flushPendingStop(this)
            }
            // Also retry pending audio recording upload if available
            AudioDeliveryManager.retryPendingUpload(this)
        }
    }

    override fun onPause() {
        super.onPause()
        sensorManager?.unregisterListener(shakeDetector)
        shakeDetector?.reset()

        countdownTimer?.cancel()
        countdownTimer = null
        if (countdownDialog?.isShowing == true) {
            countdownDialog?.dismiss()
        }
        countdownDialog = null

        recordingCountdownHandler.removeCallbacks(recordingCountdownRunnable)

        if (isReceiverRegistered) {
            try {
                unregisterReceiver(sosStoppedReceiver)
                isReceiverRegistered = false
            } catch (e: Exception) {
                Log.w("HomeActivity", "sosStoppedReceiver was not registered: ${e.message}")
            }
        }

        if (isRecordingReceiverRegistered) {
            try {
                unregisterReceiver(recordingStateReceiver)
                isRecordingReceiverRegistered = false
            } catch (e: Exception) {
                Log.w("HomeActivity", "recordingStateReceiver was not registered: ${e.message}")
            }
        }

        if (isDeliveryReceiverRegistered) {
            try {
                unregisterReceiver(deliveryStateReceiver)
                isDeliveryReceiverRegistered = false
            } catch (e: Exception) {
                Log.w("HomeActivity", "deliveryStateReceiver was not registered: ${e.message}")
            }
        }
    }

    private fun restoreSosStateUI() {
        isSosActive = SosStateManager.isSosActive(this)
        currentSessionId = SosStateManager.getActiveSessionId(this)

        val btnSOS = findViewById<Button>(R.id.btnSOS)
        val btnStopSOS = findViewById<Button>(R.id.btnStopSOS)

        if (isSosActive) {
            btnStopSOS?.isVisible = true
            btnSOS?.isEnabled = false
        } else {
            btnStopSOS?.isVisible = false
            btnSOS?.isEnabled = true
        }
        updateAudioDeliveryUI()
    }

    private fun startSosAudioRecording(sessionId: String) {
        if (AudioRecordingManager.isRecording) {
            Log.d("HomeActivity", "Audio recording already active.")
            return
        }
        try {
            val result = AudioRecordingManager.startRecording(applicationContext, sessionId)
            result.onSuccess { file ->
                Log.d("HomeActivity", "Automatic 20s emergency recording started: ${file.name}")
                showStopRecordingButton()
                updateAudioDeliveryUI()
            }.onFailure { e ->
                Log.w("HomeActivity", "Failed to start 20s emergency recording: ${e.message}")
                updateAudioDeliveryUI()
                Toast.makeText(
                    this,
                    "Emergency audio unavailable: ${e.message ?: "Recorder error"}",
                    Toast.LENGTH_SHORT
                ).show()
            }
        } catch (e: Exception) {
            Log.e("HomeActivity", "Unexpected error starting emergency audio: ${e.message}", e)
            updateAudioDeliveryUI()
            Toast.makeText(this, "Emergency audio failed to start", Toast.LENGTH_SHORT).show()
        }
    }

    private fun stopSosAudioRecordingEarly() {
        Log.d("HomeActivity", "User pressed Stop Recording early directly above SOS button.")
        hideStopRecordingButton()
        val savedFile = AudioRecordingManager.stopRecording(this)
        if (savedFile != null) {
            Toast.makeText(this, "Recording finalized early & delivering to guardians...", Toast.LENGTH_SHORT).show()
        }
        updateAudioDeliveryUI()
    }

    private fun showStopRecordingButton() {
        val btnStop = findViewById<MaterialButton>(R.id.btnStopRecordingHome) ?: return
        btnStop.isVisible = true
        btnStop.text = "Stop Recording (20s)"
        recordingCountdownHandler.removeCallbacks(recordingCountdownRunnable)
        recordingCountdownHandler.postDelayed(recordingCountdownRunnable, 1000)
    }

    private fun hideStopRecordingButton() {
        recordingCountdownHandler.removeCallbacks(recordingCountdownRunnable)
        val btnStop = findViewById<MaterialButton>(R.id.btnStopRecordingHome) ?: return
        btnStop.isVisible = false
    }

    private fun updateAudioDeliveryUI() {
        val container = findViewById<View>(R.id.audioDeliveryStatusContainer) ?: return
        val txtStatus = findViewById<TextView>(R.id.txtDeliveryStatus) ?: return
        val imgStatus = findViewById<ImageView>(R.id.imgDeliveryStatus) ?: return

        val state = AudioDeliveryManager.currentState
        val message = AudioDeliveryManager.lastStatusMessage

        if (state == AudioDeliveryManager.DeliveryState.IDLE) {
            if (AudioRecordingManager.isRecording) {
                container.isVisible = true
                txtStatus.text = "🔴 Recording Emergency Audio (20s max)"
                imgStatus.setImageResource(R.drawable.ic_mic)
                imgStatus.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.error_red))
            } else {
                container.isVisible = false
            }
        } else {
            container.isVisible = true
            txtStatus.text = message
            when (state) {
                AudioDeliveryManager.DeliveryState.RECORDING -> {
                    imgStatus.setImageResource(R.drawable.ic_mic)
                    imgStatus.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.error_red))
                }
                AudioDeliveryManager.DeliveryState.UPLOADING -> {
                    imgStatus.setImageResource(R.drawable.ic_mic)
                    imgStatus.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.primary))
                }
                AudioDeliveryManager.DeliveryState.SENT -> {
                    imgStatus.setImageResource(R.drawable.ic_status_dot)
                    imgStatus.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.success_green))
                }
                AudioDeliveryManager.DeliveryState.PENDING -> {
                    imgStatus.setImageResource(R.drawable.ic_status_dot)
                    imgStatus.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.gold_warning))
                }
                AudioDeliveryManager.DeliveryState.FAILED -> {
                    imgStatus.setImageResource(R.drawable.ic_status_dot)
                    imgStatus.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.error_red))
                }
                else -> {
                    imgStatus.setImageResource(R.drawable.ic_mic)
                    imgStatus.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.white))
                }
            }
        }

        // Ensure Stop Recording button visibility reflects active recording
        if (AudioRecordingManager.isRecording) {
            val btnStop = findViewById<MaterialButton>(R.id.btnStopRecordingHome)
            if (btnStop?.isVisible != true) {
                showStopRecordingButton()
            }
        } else {
            hideStopRecordingButton()
        }
    }

    @Synchronized
    private fun activateSosOnce() {
        val activeInPrefs = SosStateManager.isSosActive(this)

        if (isSosActive || isSosStarting || activeInPrefs) {
            Log.w("SOS_DEBUG", "SOS Activation ignored: Already active or starting.")
            return
        }

        isSosStarting = true
        try {
            val btnSOS = findViewById<Button>(R.id.btnSOS)
            val btnStopSOS = findViewById<Button>(R.id.btnStopSOS)

            btnSOS?.isEnabled = false
            btnStopSOS?.isVisible = true

            currentSessionId = "sos_${System.currentTimeMillis()}"
            val userId = SosStateManager.getUserId(this)

            SosStateManager.setSosActive(this, currentSessionId, userId)
            isSosActive = true

            try {
                SosRouteHistoryManager.startRouteSession(this, userId, currentSessionId)
            } catch (e: Exception) {
                Log.e("SOS_DEBUG", "Route history start failed (continuing SOS): ${e.message}", e)
            }

            Log.d("SOS_DEBUG", "SOS session created: $currentSessionId for user $userId. Starting dispatch.")

            // 1. Send SMS to unique emergency contacts immediately
            try {
                sendEmergencySmsOnce()
            } catch (e: Exception) {
                Log.e("SOS_DEBUG", "Emergency SMS dispatch failed (continuing SOS): ${e.message}", e)
                Toast.makeText(this, "SMS alert failed: ${e.message}", Toast.LENGTH_SHORT).show()
            }

            // 1b. Trigger Worker-based FCM push notification to linked guardians
            FcmTokenManager.notifyGuardiansSosActive(applicationContext, userId, currentSessionId)

            // 2. Start local alarm sound ONCE on victim device
            startSosAlarmOnce()

            // 3. Start continuous location updates (uploads to Firebase, triggering Cloud Function for FCM notifications)
            try {
                startLiveLocationTracking()
            } catch (e: Exception) {
                Log.e("SOS_DEBUG", "Live location tracking start failed: ${e.message}", e)
                Toast.makeText(this, "Background location tracking unavailable", Toast.LENGTH_SHORT).show()
            }

            // 4. Automatically begin a single 20-second emergency audio recording without delaying SMS or location
            try {
                val hasMicPermission = ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                if (hasMicPermission) {
                    startSosAudioRecording(currentSessionId)
                } else {
                    Log.w("HomeActivity", "RECORD_AUDIO not granted. Prompting user foreground interaction while SOS dispatches...")
                    ActivityCompat.requestPermissions(
                        this,
                        arrayOf(Manifest.permission.RECORD_AUDIO),
                        PERMISSION_REQUEST_SOS_RECORD_AUDIO
                    )
                }
            } catch (e: Exception) {
                Log.e("SOS_DEBUG", "Audio recording setup failed (continuing SOS): ${e.message}", e)
                Toast.makeText(this, "Audio recording unavailable", Toast.LENGTH_SHORT).show()
            }

            // 5. Schedule Emergency Assistant to open automatically 10 seconds after SOS activation
            scheduleEmergencyAssistantLaunch(currentSessionId)
        } finally {
            isSosStarting = false
        }
    }

    private fun scheduleEmergencyAssistantLaunch(sessionId: String) {
        if (!shouldScheduleAssistantLaunch(sessionId, scheduledAssistantSessionId)) {
            return
        }
        cancelScheduledAssistantLaunch()
        scheduledAssistantSessionId = sessionId
        val runnable = Runnable {
            assistantLaunchRunnable = null
            scheduledAssistantSessionId = null
            if (isFinishing || isDestroyed) return@Runnable
            val stillActive = shouldLaunchAssistantForSession(
                scheduledSessionId = sessionId,
                isSosCurrentlyActive = SosStateManager.isSosActive(this@HomeActivity),
                currentActiveSessionId = SosStateManager.getActiveSessionId(this@HomeActivity)
            )
            if (stillActive) {
                openEmergencyAssistant(
                    sessionId = sessionId,
                    launchSource = EmergencyAssistantActivity.SOURCE_SOS_AUTO_TIMER
                )
            }
        }
        assistantLaunchRunnable = runnable
        assistantLaunchHandler.postDelayed(runnable, ASSISTANT_AUTO_LAUNCH_DELAY_MS)
        Log.d("SOS_DEBUG", "Scheduled Emergency Assistant launch in 10s for session $sessionId")
    }

    private fun cancelScheduledAssistantLaunch() {
        assistantLaunchRunnable?.let { assistantLaunchHandler.removeCallbacks(it) }
        assistantLaunchRunnable = null
        scheduledAssistantSessionId = null
    }

    private fun openEmergencyAssistant(sessionId: String, launchSource: String) {
        val intent = Intent(this, EmergencyAssistantActivity::class.java).apply {
            putExtra(EmergencyAssistantActivity.EXTRA_SOS_SESSION_ID, sessionId)
            putExtra(EmergencyAssistantActivity.EXTRA_LAUNCH_SOURCE, launchSource)
        }
        startActivity(intent)
    }

    private fun normalizePhone(phone: String): String {
        return phone.replace(Regex("[^0-9+]"), "")
    }

    private fun sendEmergencySmsOnce() {
        val contacts = ContactStorage.getContacts(this)

        if (contacts.isEmpty()) {
            Toast.makeText(this, "No Contacts Saved", Toast.LENGTH_SHORT).show()
            Log.w("SOS_NOTIFICATION", "No contacts available to send SMS")
            return
        }

        // Check SEND_SMS permission explicitly before proceeding
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "SMS Permission Required to Send SOS", Toast.LENGTH_LONG).show()
            Log.e("SOS_NOTIFICATION", "SEND_SMS permission not granted")
            return
        }

        val hasFineLocation = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val hasCoarseLocation = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

        val uniqueContacts = SosStateManager.filterValidUniqueContacts(contacts)
        if (uniqueContacts.isEmpty()) {
            Toast.makeText(this, "No valid emergency contact numbers saved", Toast.LENGTH_SHORT).show()
            Log.w("SOS_NOTIFICATION", "All saved contacts had invalid/empty phone numbers")
            return
        }
        val userId = SosStateManager.getUserId(this)

        val dispatchSmsWithLocation = { location: android.location.Location? ->
            val prefs = getSharedPreferences("SOS_SETTINGS", MODE_PRIVATE)
            val customMsg = prefs.getString("custom_msg", "I need help immediately.") ?: "I need help immediately."

            val cached = OfflineSosManager.getLastCachedLocation(this)
            val message = if (location != null) {
                OfflineSosManager.cacheLocation(this, location.latitude, location.longitude)
                uploadLocationToFirebase(location.latitude, location.longitude)
                """
🚨 EMERGENCY SOS 🚨

Sender: $userId
Session: $currentSessionId
$customMsg

Initial Location Pin:
https://maps.google.com/?q=${location.latitude},${location.longitude}

View Live Movement in App:
emergencysos://livetrack?senderUserId=$userId&sosSessionId=$currentSessionId
                """.trimIndent()
            } else if (cached != null) {
                val sdf = SimpleDateFormat("hh:mm:ss a, MMM dd", Locale.getDefault())
                val cachedTime = sdf.format(Date(cached.timestamp))
                """
🚨 EMERGENCY SOS 🚨

Sender: $userId
Session: $currentSessionId
$customMsg

Last Known Location [Cached at $cachedTime]:
https://maps.google.com/?q=${cached.latitude},${cached.longitude}

View Live Movement in App:
emergencysos://livetrack?senderUserId=$userId&sosSessionId=$currentSessionId
                """.trimIndent()
            } else {
                """
🚨 EMERGENCY SOS 🚨

Sender: $userId
Session: $currentSessionId
$customMsg

Location unavailable. View Live Track when online:
emergencysos://livetrack?senderUserId=$userId&sosSessionId=$currentSessionId
                """.trimIndent()
            }

            val smsManager = SosStateManager.getSmsManager(this)
            if (smsManager == null) {
                Log.e("SOS_NOTIFICATION", "SmsManager unavailable on this device")
                Toast.makeText(this, "SMS service unavailable on this device", Toast.LENGTH_SHORT).show()
            } else {
                var sentCount = 0
                for (contact in uniqueContacts) {
                    try {
                        SosStateManager.sendSmsSafely(smsManager, contact.phone, message)
                        sentCount++
                        Log.d("SOS_NOTIFICATION", "SMS sent successfully to unique contact: ${contact.phone}")
                    } catch (e: SecurityException) {
                        Log.e("SOS_NOTIFICATION", "SecurityException sending SMS to ${contact.phone}: ${e.message}")
                        Toast.makeText(this, "SMS Permission Denied", Toast.LENGTH_SHORT).show()
                    } catch (e: Exception) {
                        Log.e("SOS_NOTIFICATION", "Failed to send SMS to ${contact.phone}: ${e.message}")
                    }
                }

                if (sentCount > 0) {
                    Toast.makeText(this, "SOS Sent To $sentCount Contact(s)", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(this, "Unable to send SOS SMS", Toast.LENGTH_SHORT).show()
                }
            }
        }

        if (!hasFineLocation && !hasCoarseLocation) {
            Log.w("SOS_NOTIFICATION", "Location permission missing; sending emergency SMS with cached/unavailable location.")
            dispatchSmsWithLocation(null)
            return
        }

        try {
            fusedLocationClient.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, null)
                .addOnSuccessListener { location ->
                    dispatchSmsWithLocation(location)
                }
                .addOnFailureListener { e ->
                    Log.w("SOS_NOTIFICATION", "getCurrentLocation failed: ${e.message}. Falling back to cached/empty location.")
                    dispatchSmsWithLocation(null)
                }
        } catch (e: Exception) {
            Log.w("SOS_NOTIFICATION", "Exception requesting current location for SMS: ${e.message}")
            dispatchSmsWithLocation(null)
        }
    }

    private fun startPulseAnimation() {
        val pulseRing = findViewById<View>(R.id.sosPulseRing) ?: return
        val scaleX = ScaleAnimation(
            1f, 1.25f, 1f, 1.25f,
            Animation.RELATIVE_TO_SELF, 0.5f,
            Animation.RELATIVE_TO_SELF, 0.5f
        ).apply {
            duration = 1500
            repeatCount = Animation.INFINITE
            repeatMode = Animation.RESTART
        }
        val fade = AlphaAnimation(0.4f, 0f).apply {
            duration = 1500
            repeatCount = Animation.INFINITE
            repeatMode = Animation.RESTART
        }
        val animSet = AnimationSet(true).apply {
            addAnimation(scaleX)
            addAnimation(fade)
        }
        pulseRing.startAnimation(animSet)
    }

    private fun updateLocationStatusUI() {
        val txtLocationStatus = findViewById<TextView>(R.id.txtLocationStatus) ?: return
        val imgStatusDot = findViewById<ImageView>(R.id.imgStatusDot) ?: return

        val isGranted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

        if (isGranted) {
            txtLocationStatus.text = "Location Enabled"
            imgStatusDot.imageTintList = android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.success_green)
            )
        } else {
            txtLocationStatus.text = "Location Disabled"
            imgStatusDot.imageTintList = android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.error_red)
            )
        }
    }

    private fun startSosAlarmOnce() {
        if (mediaPlayer?.isPlaying == true) {
            Log.d("SOS_SOUND", "Alarm already playing. Skipping duplicate start.")
            return
        }

        try {
            mediaPlayer = MediaPlayer.create(applicationContext, R.raw.alert).apply {
                isLooping = false
                start()
            }
            Log.d("SOS_SOUND", "Started local SOS alarm sound once on victim device.")
        } catch (e: Exception) {
            Log.e("SOS_SOUND", "Error starting SOS alarm sound: ${e.message}")
        }
    }

    private fun stopSosAlarm() {
        try {
            mediaPlayer?.run {
                if (isPlaying) stop()
                release()
            }
        } catch (e: Exception) {
            Log.e("SOS_SOUND", "Error stopping SOS alarm sound: ${e.message}")
        }
        mediaPlayer = null
        Log.d("SOS_SOUND", "Stopped SOS alarm sound.")
    }

    /**
     * Silent location upload to Firebase Realtime Database.
     * Triggers Firebase Cloud Function to send FCM notifications to guardians.
     */
    private fun uploadLocationToFirebase(latitude: Double, longitude: Double) {
        val database = FirebaseDatabase.getInstance().reference
        val timestamp = System.currentTimeMillis()
        val userId = SosStateManager.getUserId(this)

        val batteryLevel = BatteryAlertManager.getBatteryLevel(this)
        val locationData = mutableMapOf<String, Any>(
            "latitude" to latitude,
            "longitude" to longitude,
            "time" to timestamp,
            "timestamp" to timestamp,
            "status" to if (isSosActive) "SOS_ACTIVE" else "SOS_STOPPED",
            "sessionId" to currentSessionId,
            "senderUserId" to userId
        )
        if (batteryLevel != null) {
            locationData["batteryLevel"] = batteryLevel
            locationData["batteryTimestamp"] = timestamp
        }

        Log.d("SOS_FIREBASE", "Sender location update to path=sos_locations/$userId: lat=$latitude, lng=$longitude, status=${locationData["status"]}")

        try {
            val database = FirebaseDatabase.getInstance().reference
            database.child("sos_locations")
                .child(userId)
                .updateChildren(locationData)
                .addOnSuccessListener {
                    Log.d("SOS_FIREBASE", "Firebase location update SUCCESS")
                }
                .addOnFailureListener { e ->
                    Log.e("SOS_FIREBASE", "Firebase location update FAILED: ${e.message}. Enqueueing locally.")
                    OfflineLocationQueue.enqueueLocation(
                        this,
                        OfflineLocationQueue.QueuedLocation(
                            latitude = latitude,
                            longitude = longitude,
                            timestamp = timestamp,
                            status = if (isSosActive) "SOS_ACTIVE" else "SOS_STOPPED",
                            sessionId = currentSessionId,
                            senderUserId = userId,
                            batteryLevel = batteryLevel
                        )
                    )
                }
        } catch (e: Exception) {
            Log.e("SOS_FIREBASE", "Exception uploading location to Firebase: ${e.message}", e)
            OfflineLocationQueue.enqueueLocation(
                this,
                OfflineLocationQueue.QueuedLocation(
                    latitude = latitude,
                    longitude = longitude,
                    timestamp = timestamp,
                    status = if (isSosActive) "SOS_ACTIVE" else "SOS_STOPPED",
                    sessionId = currentSessionId,
                    senderUserId = userId,
                    batteryLevel = batteryLevel
                )
            )
        }

        if (isSosActive && currentSessionId.isNotBlank()) {
            SosRouteHistoryManager.recordRoutePoint(
                context = this,
                userId = userId,
                sessionId = currentSessionId,
                latitude = latitude,
                longitude = longitude,
                timestamp = timestamp,
                enqueueOnFailure = false
            )
        }
    }

    private fun startLiveLocationTracking() {
        val hasFine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) {
            Log.w("SOS_DEBUG", "Cannot start SosTrackingService: location permission not granted.")
            Toast.makeText(this, "Grant location permission for live SOS tracking", Toast.LENGTH_LONG).show()
            return
        }
        val userId = SosStateManager.getUserId(this)
        SosStateManager.startSosService(this, currentSessionId, userId)
        Log.d("SOS_DEBUG", "Delegated live location tracking to SosTrackingService.")
    }

    private fun stopLiveLocationTracking() {
        cancelScheduledAssistantLaunch()

        // Stop and finalize emergency audio recording if active
        if (AudioRecordingManager.isRecording) {
            val savedFile = AudioRecordingManager.stopRecording(this)
            if (savedFile != null) {
                Toast.makeText(this, "Emergency audio finalized & delivering to guardians...", Toast.LENGTH_SHORT).show()
            }
        }
        hideStopRecordingButton()

        val userId = SosStateManager.getUserId(this)
        val stoppingSessionId = currentSessionId.ifBlank { SosStateManager.getActiveSessionId(this) }
        SosRouteHistoryManager.stopRouteSession(this, userId, stoppingSessionId)

        SosStateManager.stopSosService(this)

        isSosActive = false
        isSosStarting = false

        stopSosAlarm()

        SosStateManager.setSosInactive(this)
        SosStateManager.updateFirebaseStatus("SOS_STOPPED", userId, this)

        restoreSosStateUI()

        Log.d("SOS_DEBUG", "SOS session stopped successfully.")
        Toast.makeText(this, "SOS Stopped", Toast.LENGTH_SHORT).show()
    }

    private fun vibrateForShakeAlert() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vibratorManager = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vibratorManager?.defaultVibrator?.vibrate(
                    VibrationEffect.createOneShot(500, VibrationEffect.DEFAULT_AMPLITUDE)
                )
            } else {
                @Suppress("DEPRECATION")
                val vibrator = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vibrator?.vibrate(VibrationEffect.createOneShot(500, VibrationEffect.DEFAULT_AMPLITUDE))
                } else {
                    @Suppress("DEPRECATION")
                    vibrator?.vibrate(500)
                }
            }
        } catch (e: Exception) {
            Log.w("HomeActivity", "Vibration error: ${e.message}")
        }
    }

    private fun handleShakeTrigger() {
        if (isSosActive || isSosStarting || SosStateManager.isSosActive(this)) {
            Log.d("HomeActivity", "Shake detected but SOS is already active or starting.")
            return
        }

        if (countdownDialog?.isShowing == true) {
            Log.d("HomeActivity", "Countdown dialog already showing.")
            return
        }

        vibrateForShakeAlert()

        var secondsRemaining = 5

        val dialogBuilder = MaterialAlertDialogBuilder(this)
            .setTitle("⚠️ Shake Detected: Emergency SOS")
            .setMessage("Emergency SOS will activate in $secondsRemaining seconds.\n\nCancel if this was an accidental trigger.")
            .setCancelable(false)
            .setNegativeButton("CANCEL (False Alarm)") { dialog, _ ->
                countdownTimer?.cancel()
                countdownTimer = null
                dialog.dismiss()
                Toast.makeText(this, "SOS Cancelled", Toast.LENGTH_SHORT).show()
            }
            .setPositiveButton("ACTIVATE NOW") { dialog, _ ->
                countdownTimer?.cancel()
                countdownTimer = null
                dialog.dismiss()
                activateSosOnce()
            }

        countdownDialog = dialogBuilder.create()
        countdownDialog?.show()

        countdownTimer = object : CountDownTimer(5000, 1000) {
            override fun onTick(millisUntilFinished: Long) {
                secondsRemaining = (millisUntilFinished / 1000).toInt() + 1
                if (countdownDialog?.isShowing == true) {
                    countdownDialog?.setMessage("Emergency SOS will activate in $secondsRemaining seconds.\n\nCancel if this was an accidental trigger.")
                }
            }

            override fun onFinish() {
                if (countdownDialog?.isShowing == true) {
                    countdownDialog?.dismiss()
                }
                countdownDialog = null
                countdownTimer = null
                if (!isSosActive && !isSosStarting && !SosStateManager.isSosActive(this@HomeActivity)) {
                    activateSosOnce()
                }
            }
        }.start()
    }

    override fun onDestroy() {
        cancelScheduledAssistantLaunch()
        if (isSirenDuckReceiverRegistered) {
            try {
                unregisterReceiver(sirenDuckReceiver)
            } catch (_: Exception) {
                // Ignore
            }
            isSirenDuckReceiverRegistered = false
        }
        countdownTimer?.cancel()
        countdownTimer = null
        if (countdownDialog?.isShowing == true) {
            countdownDialog?.dismiss()
        }
        countdownDialog = null
        stopSosAlarm()
        super.onDestroy()
    }
}
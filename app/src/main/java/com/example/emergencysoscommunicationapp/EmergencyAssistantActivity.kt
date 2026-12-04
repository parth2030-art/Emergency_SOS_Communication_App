package com.example.emergencysoscommunicationapp

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import android.widget.GridLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import com.google.android.material.button.MaterialButton
import java.util.Locale

/**
 * Phase 1 Offline Multilingual Emergency Assistant.
 * Operates completely offline without microphone/SpeechRecognizer/TTS interference.
 */
class EmergencyAssistantActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_SOS_SESSION_ID = "extra_sos_session_id"
        const val EXTRA_LAUNCH_SOURCE = "extra_launch_source"
        const val SOURCE_SOS_AUTO_TIMER = "sos_auto_timer"
        const val SOURCE_MANUAL = "manual"
        private const val STATE_SELECTED_CATEGORY = "state_selected_category"
        private const val STATE_HAS_PROMPTED_VOICE = "state_has_prompted_voice"
        private const val STATE_LAST_SPOKEN_SIGNATURE = "state_last_spoken_signature"
        private const val PERMISSION_REQUEST_NEARBY_LOCATION = 402

        internal fun isAssociatedSessionCurrentlyActive(
            launchedSessionId: String?,
            isSosCurrentlyActive: Boolean,
            currentActiveSessionId: String?
        ): Boolean {
            if (!isSosCurrentlyActive) return false
            val active = currentActiveSessionId?.trim().orEmpty()
            if (active.isEmpty()) return false
            val launched = launchedSessionId?.trim().orEmpty()
            return launched.isEmpty() || launched == active
        }
    }

    private var launchedSessionId: String = ""
    private var launchSource: String = SOURCE_MANUAL
    private var selectedCategoryId: String =
        OfflineEmergencyGuidanceProvider.EmergencyCategory.OTHER_EMERGENCY.id
    private var selectedLanguagePref: String = OfflineEmergencyGuidanceProvider.LANGUAGE_AUTO
    private val categoryButtons = LinkedHashMap<String, MaterialButton>()
    private var isStoppedReceiverRegistered = false
    private var isRecordingReceiverRegistered = false
    private var activeManualServiceFilter: NearbyEmergencyServiceManager.ServiceFilter? = null
    private var nearbySearchGeneration = 0
    private var voiceManager: AssistantVoiceManager? = null
    private var hasPromptedVoiceForSession = false
    private var lastSpokenGuidanceSignature: String? = null
    private var activeFollowUpType: OfflineAssistantPrompts.FollowUpType? = null
    private val askedFollowUpKeys = HashSet<String>()

    private val sosStoppedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == SosStateManager.ACTION_SOS_STOPPED) {
                voiceManager?.stopAllVoiceActivity()
                updateSosStatusBanner()
                syncVoiceAvailabilityWithRecordingAndSession()
            }
        }
    }

    private val recordingStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioRecordingManager.ACTION_RECORDING_STATE_CHANGED) {
                syncVoiceAvailabilityWithRecordingAndSession()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_emergency_assistant)

        launchedSessionId = intent.getStringExtra(EXTRA_SOS_SESSION_ID)?.trim().orEmpty()
        launchSource = intent.getStringExtra(EXTRA_LAUNCH_SOURCE)?.trim().orEmpty().ifBlank { SOURCE_MANUAL }
        selectedCategoryId = savedInstanceState?.getString(STATE_SELECTED_CATEGORY)
            ?: OfflineEmergencyGuidanceProvider.EmergencyCategory.MEDICAL_EMERGENCY.id
        hasPromptedVoiceForSession = savedInstanceState?.getBoolean(STATE_HAS_PROMPTED_VOICE, false) ?: false
        lastSpokenGuidanceSignature = savedInstanceState?.getString(STATE_LAST_SPOKEN_SIGNATURE)
        selectedLanguagePref = OfflineEmergencyGuidanceProvider.getSavedLanguagePreference(this)

        findViewById<ImageButton>(R.id.btnBackToHome).setOnClickListener { finish() }
        findViewById<MaterialButton>(R.id.btnReturnToApp).setOnClickListener { finish() }
        findViewById<MaterialButton>(R.id.btnCall112).setOnClickListener { openEmergencyDialer() }

        setupVoiceAssistant()
        setupFollowUpControls()
        setupLanguageSelector()
        setupCategoryButtons()
        setupNearbyServicesControls()
        updateSosStatusBanner()
        renderGuidance()
        refreshNearbyServicesForSelectedCategory()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == PERMISSION_REQUEST_NEARBY_LOCATION) {
            val granted = grantResults.any { it == PackageManager.PERMISSION_GRANTED }
            if (granted) {
                refreshNearbyServicesForSelectedCategory()
            } else {
                Toast.makeText(
                    this,
                    "Location permission denied. Offline emergency guidance and Call 112 remain available.",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updateSosStatusBanner()
        val filter = IntentFilter(SosStateManager.ACTION_SOS_STOPPED)
        try {
            ContextCompat.registerReceiver(
                this,
                sosStoppedReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            isStoppedReceiverRegistered = true
        } catch (_: Exception) {
            isStoppedReceiverRegistered = false
        }

        val recFilter = IntentFilter(AudioRecordingManager.ACTION_RECORDING_STATE_CHANGED)
        try {
            ContextCompat.registerReceiver(
                this,
                recordingStateReceiver,
                recFilter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            isRecordingReceiverRegistered = true
        } catch (_: Exception) {
            isRecordingReceiverRegistered = false
        }

        syncVoiceAvailabilityWithRecordingAndSession()
    }

    override fun onPause() {
        super.onPause()
        voiceManager?.stopAllVoiceActivity()
        if (isStoppedReceiverRegistered) {
            try {
                unregisterReceiver(sosStoppedReceiver)
            } catch (_: Exception) {
                // Ignore if already unregistered
            }
            isStoppedReceiverRegistered = false
        }
        if (isRecordingReceiverRegistered) {
            try {
                unregisterReceiver(recordingStateReceiver)
            } catch (_: Exception) {
                // Ignore if already unregistered
            }
            isRecordingReceiverRegistered = false
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_SELECTED_CATEGORY, selectedCategoryId)
        outState.putBoolean(STATE_HAS_PROMPTED_VOICE, hasPromptedVoiceForSession)
        outState.putString(STATE_LAST_SPOKEN_SIGNATURE, lastSpokenGuidanceSignature)
    }

    override fun onDestroy() {
        voiceManager?.release()
        voiceManager = null
        super.onDestroy()
    }

    private fun openEmergencyDialer() {
        val dialIntent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:112"))
        try {
            startActivity(dialIntent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(
                this,
                "No phone dialer app available on this device. Dial 112 manually.",
                Toast.LENGTH_LONG
            ).show()
        } catch (_: Exception) {
            Toast.makeText(
                this,
                "Unable to open dialer. Please dial 112 manually.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun updateSosStatusBanner() {
        val txtBadge = findViewById<TextView>(R.id.txtSosStatusBadge)
        val txtSessionInfo = findViewById<TextView>(R.id.txtSessionInfo)

        val activeNow = SosStateManager.isSosActive(this)
        val activeSession = SosStateManager.getActiveSessionId(this)
        val isAssociatedActive = isAssociatedSessionCurrentlyActive(
            launchedSessionId = launchedSessionId,
            isSosCurrentlyActive = activeNow,
            currentActiveSessionId = activeSession
        )

        if (isAssociatedActive) {
            val displaySession = launchedSessionId.ifBlank { activeSession }
            txtBadge.text = "SOS ACTIVE"
            txtBadge.setBackgroundColor(ContextCompat.getColor(this, R.color.error_red))
            txtSessionInfo.text = "Active SOS Session: $displaySession"
        } else if (launchedSessionId.isNotBlank()) {
            txtBadge.text = "SOS STOPPED"
            txtBadge.setBackgroundColor(ContextCompat.getColor(this, R.color.medium_gray))
            txtSessionInfo.text = "SOS session ($launchedSessionId) is no longer active."
        } else {
            txtBadge.text = "SOS INACTIVE"
            txtBadge.setBackgroundColor(ContextCompat.getColor(this, R.color.medium_gray))
            txtSessionInfo.text = "Manual Mode • No SOS session active"
        }
    }

    private fun setupLanguageSelector() {
        val spinner = findViewById<AutoCompleteTextView>(R.id.spinnerAssistantLanguage)
        val deviceLangCode = OfflineEmergencyGuidanceProvider.resolveDeviceLanguageCode(Locale.getDefault())
        val deviceLangName = OfflineEmergencyGuidanceProvider.SUPPORTED_LANGUAGES
            .firstOrNull { it.code == deviceLangCode }?.englishName ?: "English"

        val optionCodes = mutableListOf(OfflineEmergencyGuidanceProvider.LANGUAGE_AUTO)
        val optionLabels = mutableListOf("Auto (Device: $deviceLangName)")

        for (lang in OfflineEmergencyGuidanceProvider.SUPPORTED_LANGUAGES) {
            optionCodes.add(lang.code)
            optionLabels.add("${lang.nativeName} (${lang.englishName})")
        }

        val adapter = ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, optionLabels)
        spinner.setAdapter(adapter)

        val currentIdx = optionCodes.indexOf(selectedLanguagePref).coerceAtLeast(0)
        spinner.setText(optionLabels[currentIdx], false)

        spinner.setOnItemClickListener { _, _, position, _ ->
            selectedLanguagePref = optionCodes.getOrElse(position) { OfflineEmergencyGuidanceProvider.LANGUAGE_AUTO }
            OfflineEmergencyGuidanceProvider.saveLanguagePreference(this, selectedLanguagePref)
            renderGuidance()
        }
    }

    private fun setupCategoryButtons() {
        val grid = findViewById<GridLayout>(R.id.categoryGrid)
        grid.removeAllViews()
        categoryButtons.clear()

        val categories = OfflineEmergencyGuidanceProvider.EmergencyCategory.entries
        for (category in categories) {
            val btn = MaterialButton(this).apply {
                text = category.defaultLabel
                textSize = 14f
                isAllCaps = false
                minHeight = resources.getDimensionPixelSize(android.R.dimen.app_icon_size)
                setPadding(20, 16, 20, 16)
                cornerRadius = 24
                setTextColor(ContextCompat.getColor(this@EmergencyAssistantActivity, R.color.white))
                setOnClickListener {
                    selectedCategoryId = category.id
                    activeManualServiceFilter = null
                    highlightSelectedCategory()
                    renderGuidance()
                    refreshNearbyServicesForSelectedCategory()
                }
            }
            val params = GridLayout.LayoutParams().apply {
                width = 0
                height = GridLayout.LayoutParams.WRAP_CONTENT
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                setMargins(6, 6, 6, 6)
            }
            btn.layoutParams = params
            grid.addView(btn)
            categoryButtons[category.id] = btn
        }
        highlightSelectedCategory()
    }

    private fun highlightSelectedCategory() {
        val selectedBg = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.primary))
        val defaultBg = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.dark_gray))
        for ((catId, button) in categoryButtons) {
            button.backgroundTintList = if (catId == selectedCategoryId) selectedBg else defaultBg
        }
    }

    private fun renderGuidance() {
        val effectiveLang = if (selectedLanguagePref == OfflineEmergencyGuidanceProvider.LANGUAGE_AUTO) {
            OfflineEmergencyGuidanceProvider.resolveDeviceLanguageCode(Locale.getDefault())
        } else {
            selectedLanguagePref
        }

        val result = OfflineEmergencyGuidanceProvider.getGuidance(
            context = this,
            categoryId = selectedCategoryId,
            languageCode = effectiveLang
        )

        val container = findViewById<LinearLayout>(R.id.guidanceContentContainer)
        val txtTitle = findViewById<TextView>(R.id.txtGuidanceCategoryTitle)
        val txtFallback = findViewById<TextView>(R.id.txtFallbackNotice)
        val txtSteps = findViewById<TextView>(R.id.txtGuidanceSteps)
        val txtRecognized = findViewById<TextView>(R.id.txtRecognizedSpeech)
        val followUpContainer = findViewById<LinearLayout>(R.id.followUpContentContainer)
        val txtFollowUp = findViewById<TextView>(R.id.txtFollowUpQuestion)

        val direction = if (result.isRtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        val textDirection = if (result.isRtl) View.TEXT_DIRECTION_RTL else View.TEXT_DIRECTION_LTR
        container.layoutDirection = direction
        txtTitle.textDirection = textDirection
        txtSteps.textDirection = textDirection
        txtRecognized.textDirection = textDirection
        followUpContainer.layoutDirection = direction
        txtFollowUp.textDirection = textDirection

        txtTitle.text = result.title
        txtFallback.isVisible = result.isFallbackToEnglish

        val numberedSteps = result.steps.mapIndexed { idx, step -> "${idx + 1}. $step" }
            .joinToString(separator = "\n\n")
        txtSteps.text = numberedSteps
    }

    private fun setupNearbyServicesControls() {
        findViewById<MaterialButton>(R.id.btnRetryNearby).setOnClickListener {
            refreshNearbyServicesForSelectedCategory()
        }
        findViewById<MaterialButton>(R.id.btnGrantLocationForNearby).setOnClickListener {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                ),
                PERMISSION_REQUEST_NEARBY_LOCATION
            )
        }
        findViewById<MaterialButton>(R.id.btnSelectHospital).setOnClickListener {
            activeManualServiceFilter = NearbyEmergencyServiceManager.ServiceFilter.HOSPITAL_CLINIC
            executeNearbySearch(NearbyEmergencyServiceManager.ServiceFilter.HOSPITAL_CLINIC)
        }
        findViewById<MaterialButton>(R.id.btnSelectPolice).setOnClickListener {
            activeManualServiceFilter = NearbyEmergencyServiceManager.ServiceFilter.POLICE
            executeNearbySearch(NearbyEmergencyServiceManager.ServiceFilter.POLICE)
        }
        findViewById<MaterialButton>(R.id.btnSelectFire).setOnClickListener {
            activeManualServiceFilter = NearbyEmergencyServiceManager.ServiceFilter.FIRE_STATION
            executeNearbySearch(NearbyEmergencyServiceManager.ServiceFilter.FIRE_STATION)
        }
    }

    private fun refreshNearbyServicesForSelectedCategory() {
        val mapping = NearbyEmergencyServiceManager.mapCategoryToServiceFilters(selectedCategoryId)
        val manualLayout = findViewById<LinearLayout>(R.id.manualServiceSelectorLayout)
        manualLayout.isVisible = mapping.requiresManualSelector

        if (mapping.requiresManualSelector) {
            val chosen = activeManualServiceFilter
            if (chosen == null) {
                findViewById<ProgressBar>(R.id.progressNearbyLoading).isVisible = false
                findViewById<MaterialButton>(R.id.btnRetryNearby).isVisible = false
                findViewById<MaterialButton>(R.id.btnGrantLocationForNearby).isVisible = false
                findViewById<LinearLayout>(R.id.nearbyServicesContainer).removeAllViews()
                findViewById<TextView>(R.id.txtNearbyStatus).text =
                    "Choose Hospitals, Police, or Fire above to search nearby services."
            } else {
                executeNearbySearch(chosen)
            }
            return
        }

        val filter = mapping.filters.firstOrNull() ?: return
        executeNearbySearch(filter)
    }

    private fun executeNearbySearch(filter: NearbyEmergencyServiceManager.ServiceFilter) {
        val generation = ++nearbySearchGeneration
        val progress = findViewById<ProgressBar>(R.id.progressNearbyLoading)
        val txtStatus = findViewById<TextView>(R.id.txtNearbyStatus)
        val btnRetry = findViewById<MaterialButton>(R.id.btnRetryNearby)
        val btnGrant = findViewById<MaterialButton>(R.id.btnGrantLocationForNearby)
        val container = findViewById<LinearLayout>(R.id.nearbyServicesContainer)

        progress.isVisible = true
        btnRetry.isVisible = false
        btnGrant.isVisible = false
        container.removeAllViews()
        txtStatus.text = "Searching nearby ${filter.displayLabel.lowercase(Locale.ROOT)}..."

        NearbyEmergencyServiceManager.searchNearbyServices(this, filter) { result ->
            runOnUiThread {
                if (isFinishing || isDestroyed || generation != nearbySearchGeneration) {
                    return@runOnUiThread
                }
                progress.isVisible = false

                when (result) {
                    is NearbyEmergencyServiceManager.SearchResult.Success -> {
                        if (result.facilities.isEmpty()) {
                            txtStatus.text =
                                "No mapped ${filter.displayLabel.lowercase(Locale.ROOT)} were found within 8 km. Call 112 in an emergency."
                            btnRetry.isVisible = true
                        } else {
                            val radiusKm = result.radiusMeters / 1000
                            val cacheSuffix = if (result.fromCache) " • Cached" else ""
                            txtStatus.text =
                                "Showing nearest ${result.facilities.size.coerceAtMost(10)} within $radiusKm km$cacheSuffix"
                            renderNearbyFacilities(result.facilities.take(10))
                        }
                    }
                    is NearbyEmergencyServiceManager.SearchResult.Error -> {
                        txtStatus.text = result.message
                        btnGrant.isVisible = result.isPermissionMissing
                        btnRetry.isVisible = !result.isPermissionMissing
                    }
                }
            }
        }
    }

    private fun renderNearbyFacilities(facilities: List<NearbyEmergencyServiceManager.NearbyFacility>) {
        val container = findViewById<LinearLayout>(R.id.nearbyServicesContainer)
        container.removeAllViews()
        val inflater = LayoutInflater.from(this)

        for (facility in facilities) {
            val itemView = inflater.inflate(R.layout.item_nearby_service, container, false)
            itemView.findViewById<TextView>(R.id.txtFacilityName).text = facility.name
            itemView.findViewById<TextView>(R.id.txtFacilityTypeAndDistance).text =
                "${facility.facilityType} • ${NearbyEmergencyServiceManager.formatDistance(facility.distanceMeters)}"
            itemView.findViewById<TextView>(R.id.txtFacilityHours).text =
                facility.openingHours ?: "Hours unverified"
            itemView.findViewById<MaterialButton>(R.id.btnDirections).setOnClickListener {
                openDirections(facility)
            }
            container.addView(itemView)
        }
    }

    private fun openDirections(facility: NearbyEmergencyServiceManager.NearbyFacility) {
        val encodedName = Uri.encode(facility.name)
        val geoUri = Uri.parse("geo:${facility.latitude},${facility.longitude}?q=${facility.latitude},${facility.longitude}($encodedName)")
        val intent = Intent(Intent.ACTION_VIEW, geoUri)
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(
                this,
                "No maps app found. Coordinates: ${facility.latitude}, ${facility.longitude}",
                Toast.LENGTH_LONG
            ).show()
        } catch (_: Exception) {
            Toast.makeText(
                this,
                "Unable to open navigation. Coordinates: ${facility.latitude}, ${facility.longitude}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun getEffectiveLanguageCode(): String {
        return if (selectedLanguagePref == OfflineEmergencyGuidanceProvider.LANGUAGE_AUTO) {
            OfflineEmergencyGuidanceProvider.resolveDeviceLanguageCode(Locale.getDefault())
        } else {
            selectedLanguagePref
        }
    }

    private fun setupVoiceAssistant() {
        val manager = AssistantVoiceManager(this, object : AssistantVoiceManager.VoiceEventListener {
            override fun onVoiceStateChanged(state: AssistantVoiceManager.VoiceState, statusMessage: String) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    val shouldDuckSiren = state == AssistantVoiceManager.VoiceState.LISTENING ||
                        state == AssistantVoiceManager.VoiceState.SPEAKING
                    voiceManager?.notifyVoiceActiveForSirenDuck(shouldDuckSiren)
                    findViewById<TextView>(R.id.txtVoiceStatus).text = statusMessage
                    val indicator = findViewById<ImageView>(R.id.voiceListeningIndicator)
                    val tintColor = when (state) {
                        AssistantVoiceManager.VoiceState.LISTENING -> R.color.error_red
                        AssistantVoiceManager.VoiceState.SPEAKING -> R.color.success_green
                        AssistantVoiceManager.VoiceState.PROCESSING -> R.color.primary_light
                        AssistantVoiceManager.VoiceState.WAITING_FOR_RECORDING -> R.color.gold_warning
                        AssistantVoiceManager.VoiceState.UNAVAILABLE -> R.color.medium_gray
                        AssistantVoiceManager.VoiceState.IDLE -> R.color.primary_light
                    }
                    indicator.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(this@EmergencyAssistantActivity, tintColor))
                }
            }

            override fun onPartialSpeechResult(partialText: String) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    findViewById<TextView>(R.id.txtRecognizedSpeech).text = "\"$partialText\""
                }
            }

            override fun onFinalSpeechResult(transcript: String) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    findViewById<TextView>(R.id.txtRecognizedSpeech).text = "\"$transcript\""
                    handleRecognizedEmergencySpeech(transcript)
                }
            }

            override fun onSpeechRecognitionError(errorMessage: String, isLanguageUnavailable: Boolean) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    val notice = findViewById<TextView>(R.id.txtVoiceLanguageNotice)
                    if (isLanguageUnavailable) {
                        notice.isVisible = true
                        notice.text = errorMessage
                    }
                }
            }

            override fun onTtsLanguageFallback(notice: String?) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    val txtNotice = findViewById<TextView>(R.id.txtVoiceLanguageNotice)
                    if (notice.isNullOrBlank()) {
                        txtNotice.isVisible = false
                    } else {
                        txtNotice.isVisible = true
                        txtNotice.text = notice
                    }
                }
            }
        })
        manager.initializeTts()
        voiceManager = manager

        findViewById<MaterialButton>(R.id.btnSpeakAgain).setOnClickListener {
            triggerManualVoiceInteraction()
        }
        findViewById<MaterialButton>(R.id.btnStopSpeaking).setOnClickListener {
            voiceManager?.stopSpeaking()
        }
        findViewById<MaterialButton>(R.id.btnRetryRecognition).setOnClickListener {
            triggerManualVoiceInteraction()
        }
    }

    private fun syncVoiceAvailabilityWithRecordingAndSession() {
        val btnSpeakAgain = findViewById<MaterialButton>(R.id.btnSpeakAgain)
        val btnRetry = findViewById<MaterialButton>(R.id.btnRetryRecognition)
        val txtStatus = findViewById<TextView>(R.id.txtVoiceStatus)

        if (AudioRecordingManager.isRecording) {
            btnSpeakAgain.isEnabled = false
            btnRetry.isEnabled = false
            txtStatus.text = "Voice interaction will be available after recording finishes."
            return
        }

        val sessionStillActive = isAssociatedSessionCurrentlyActive(
            launchedSessionId = launchedSessionId,
            isSosCurrentlyActive = SosStateManager.isSosActive(this),
            currentActiveSessionId = SosStateManager.getActiveSessionId(this)
        )
        val wasSosLaunchedAndStopped = launchedSessionId.isNotBlank() && !sessionStillActive

        if (wasSosLaunchedAndStopped) {
            btnSpeakAgain.isEnabled = false
            btnRetry.isEnabled = false
            voiceManager?.stopAllVoiceActivity()
            txtStatus.text = "SOS stopped. Voice interaction disabled."
            return
        }

        btnSpeakAgain.isEnabled = true
        btnRetry.isEnabled = true

        if (launchSource == SOURCE_SOS_AUTO_TIMER && sessionStillActive && !hasPromptedVoiceForSession) {
            hasPromptedVoiceForSession = true
            val lang = getEffectiveLanguageCode()
            val promptPack = OfflineAssistantPrompts.getPromptPack(lang)
            voiceManager?.speak(
                text = promptPack.initialVoicePrompt,
                languageCode = promptPack.languageCode
            ) {
                if (!isFinishing && !isDestroyed && !AudioRecordingManager.isRecording &&
                    isAssociatedSessionCurrentlyActive(
                        launchedSessionId,
                        SosStateManager.isSosActive(this),
                        SosStateManager.getActiveSessionId(this)
                    )
                ) {
                    voiceManager?.startListening(
                        languageCode = lang,
                        isSosSessionActive = true
                    )
                }
            }
        }
    }

    private fun triggerManualVoiceInteraction() {
        if (AudioRecordingManager.isRecording) {
            Toast.makeText(
                this,
                "Emergency audio recording is still active. Please wait until it finishes.",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        val sessionActive = isAssociatedSessionCurrentlyActive(
            launchedSessionId = launchedSessionId,
            isSosCurrentlyActive = SosStateManager.isSosActive(this),
            currentActiveSessionId = SosStateManager.getActiveSessionId(this)
        )
        if (launchedSessionId.isNotBlank() && !sessionActive) {
            Toast.makeText(this, "SOS session has been stopped.", Toast.LENGTH_SHORT).show()
            return
        }

        val lang = getEffectiveLanguageCode()
        voiceManager?.startListening(
            languageCode = lang,
            isSosSessionActive = sessionActive,
            allowManualWhenSosInactive = launchedSessionId.isBlank()
        )
    }

    private fun handleRecognizedEmergencySpeech(transcript: String) {
        val lang = getEffectiveLanguageCode()
        val promptPack = OfflineAssistantPrompts.getPromptPack(lang)
        val match = EmergencySpeechMatcher.matchTranscript(transcript)
        if (!match.matched || match.category == null) {
            findViewById<TextView>(R.id.txtVoiceStatus).text = promptPack.retryHintPrompt
            voiceManager?.speak(
                text = promptPack.unclearSpeechPrompt,
                languageCode = promptPack.languageCode
            )
            return
        }

        selectedCategoryId = match.category.id
        activeManualServiceFilter = null
        highlightSelectedCategory()
        renderGuidance()
        refreshNearbyServicesForSelectedCategory()
        maybeShowFollowUpQuestion(match.category, match.isAmbiguous)

        val result = OfflineEmergencyGuidanceProvider.getGuidance(
            context = this,
            categoryId = selectedCategoryId,
            languageCode = lang
        )
        val signature = "${result.categoryId}:${result.resolvedLanguage}"
        if (AssistantVoiceManager.shouldSpeakGuidanceOnce(signature, lastSpokenGuidanceSignature)) {
            lastSpokenGuidanceSignature = signature
            val spokenText = buildString {
                append(result.title)
                append(". ")
                append(result.steps.joinToString(separator = " "))
            }
            voiceManager?.speak(spokenText, result.resolvedLanguage)
        }
    }

    private fun setupFollowUpControls() {
        val btnYes = findViewById<MaterialButton>(R.id.btnFollowUpYes)
        val btnNo = findViewById<MaterialButton>(R.id.btnFollowUpNo)
        val btnSkip = findViewById<MaterialButton>(R.id.btnFollowUpSkip)

        btnYes.setOnClickListener {
            val type = activeFollowUpType ?: return@setOnClickListener
            hideFollowUpCard()
            when (type) {
                OfflineAssistantPrompts.FollowUpType.MEDICAL_OR_ACCIDENT_CHECK -> {
                    selectedCategoryId =
                        OfflineEmergencyGuidanceProvider.EmergencyCategory.SEVERE_BLEEDING.id
                    activeManualServiceFilter = null
                    highlightSelectedCategory()
                    renderGuidance()
                    refreshNearbyServicesForSelectedCategory()
                }
                OfflineAssistantPrompts.FollowUpType.FIRE_SAFETY_CHECK,
                OfflineAssistantPrompts.FollowUpType.THREAT_DANGER_CHECK,
                OfflineAssistantPrompts.FollowUpType.VAGUE_CLARIFY -> {
                    // Keep safety guidance and Call 112 prominent without approaching danger
                }
            }
        }

        btnNo.setOnClickListener {
            hideFollowUpCard()
        }

        btnSkip.setOnClickListener {
            hideFollowUpCard()
        }
    }

    private fun maybeShowFollowUpQuestion(
        category: OfflineEmergencyGuidanceProvider.EmergencyCategory,
        isAmbiguous: Boolean
    ) {
        val followUpType = OfflineAssistantPrompts.selectFollowUpType(category, isAmbiguous)
        if (followUpType == null) {
            hideFollowUpCard()
            return
        }
        val key = "${category.id}:${followUpType.name}"
        if (!askedFollowUpKeys.add(key)) {
            // Never repeat the same follow-up question indefinitely
            return
        }

        val pack = OfflineAssistantPrompts.getPromptPack(getEffectiveLanguageCode())
        activeFollowUpType = followUpType

        val card = findViewById<View>(R.id.cardFollowUpQuestion)
        val txtQuestion = findViewById<TextView>(R.id.txtFollowUpQuestion)
        val btnYes = findViewById<MaterialButton>(R.id.btnFollowUpYes)
        val btnNo = findViewById<MaterialButton>(R.id.btnFollowUpNo)
        val btnSkip = findViewById<MaterialButton>(R.id.btnFollowUpSkip)

        txtQuestion.text = OfflineAssistantPrompts.getFollowUpQuestionText(pack, followUpType)
        btnYes.text = pack.yesLabel
        btnNo.text = pack.noLabel
        btnSkip.text = pack.skipLabel

        val showYesNo = followUpType != OfflineAssistantPrompts.FollowUpType.VAGUE_CLARIFY
        btnYes.isVisible = showYesNo
        btnNo.isVisible = showYesNo
        btnSkip.isVisible = true
        card.isVisible = true
    }

    private fun hideFollowUpCard() {
        activeFollowUpType = null
        findViewById<View>(R.id.cardFollowUpQuestion).isVisible = false
    }
}

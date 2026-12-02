package com.example.emergencysoscommunicationapp

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.os.Looper
import android.util.Log
import android.widget.ImageButton
import android.widget.TextView
import android.view.View
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.gms.location.*
import com.google.firebase.database.*
import org.osmdroid.util.BoundingBox
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polyline
import android.media.MediaPlayer
import android.widget.Toast
import androidx.core.view.isVisible
import com.google.android.material.button.MaterialButton
import java.text.SimpleDateFormat
import java.util.*

class ReceiverMapActivity : AppCompatActivity() {

    private lateinit var mapView: MapView
    private lateinit var txtStatus: TextView
    private lateinit var txtBatteryStatus: TextView

    private lateinit var database: DatabaseReference
    private var locationListener: ValueEventListener? = null

    private var routeHistoryRef: DatabaseReference? = null
    private var routeHistoryListener: ValueEventListener? = null
    private var latestRouteQuery: Query? = null
    private var latestRouteQueryListener: ValueEventListener? = null
    private var activeObservedRouteSessionId: String = ""

    private var victimMarker: Marker? = null
    private var startMarker: Marker? = null
    private var endMarker: Marker? = null
    private var guardianMarker: Marker? = null
    private var routePolyline: Polyline? = null

    private var currentRoutePoints: List<GeoPoint> = emptyList()
    private var isRouteSessionStopped = false
    private var isFirstZoomDone = false
    private var isVictimZoomDone = false

    private val fusedLocationClient by lazy {
        LocationServices.getFusedLocationProviderClient(this)
    }

    private lateinit var guardianLocationCallback: LocationCallback
    private var isGuardianTrackingActive = false

    private var audioPlayer: MediaPlayer? = null
    private var isAudioPlaying = false

    private var senderUserId: String = "user_1"
    private var sosSessionId: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.d("SOS_NAVIGATION", "ReceiverMapActivity.onCreate() called with intent: $intent, data=${intent?.data}")

        setContentView(R.layout.activity_receiver_map)

        mapView = findViewById(R.id.mapView)
        txtStatus = findViewById(R.id.txtStatus)
        txtBatteryStatus = findViewById(R.id.txtBatteryStatus)

        val btnBack = findViewById<ImageButton>(R.id.btnBack)
        btnBack.setOnClickListener {
            Log.d("SOS_NAVIGATION", "btnBack clicked. Finishing ReceiverMapActivity intentionally.")
            finish()
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                Log.d("SOS_NAVIGATION", "User pressed system Back button. Finishing ReceiverMapActivity.")
                finish()
            }
        })

        txtStatus.text = "Waiting for live location..."

        findViewById<MaterialButton>(R.id.btnFitRoute)?.setOnClickListener {
            adjustMapZoomAndBounds(force = true)
        }

        readTrackingArguments(intent)
        setupMap()
        connectFirebaseListener()
        startGuardianLocationUpdates()
    }

    override fun onStart() {
        super.onStart()
        Log.d("SOS_NAVIGATION", "ReceiverMapActivity.onStart() called")
    }

    override fun onResume() {
        super.onResume()
        Log.d("SOS_NAVIGATION", "ReceiverMapActivity.onResume() called")
        mapView.onResume()
        if (locationListener == null && ::database.isInitialized) {
            connectFirebaseListener()
        }
        startGuardianLocationUpdates()
    }

    override fun onPause() {
        super.onPause()
        Log.d("SOS_NAVIGATION", "ReceiverMapActivity.onPause() called")
        mapView.onPause()
        stopGuardianLocationUpdates()
    }

    override fun onStop() {
        super.onStop()
        Log.d("SOS_NAVIGATION", "ReceiverMapActivity.onStop() called")
    }

    override fun onDestroy() {
        Log.e("SOS_NAVIGATION", "ReceiverMapActivity destroyed", Throwable())
        super.onDestroy()
        removeLocationListener()
        stopGuardianLocationUpdates()
    }

    override fun finish() {
        Log.e("SOS_NAVIGATION", "ReceiverMapActivity finishing. Call stack trace:", Throwable())
        super.finish()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        Log.d("SOS_NAVIGATION", "onNewIntent: uri=${intent.data}, extras=${intent.extras}")
        val prevUserId = senderUserId
        val prevSessionId = sosSessionId
        readTrackingArguments(intent)
        if (senderUserId != prevUserId || (sosSessionId.isNotBlank() && sosSessionId != prevSessionId)) {
            resetRouteOverlays()
        }
        connectFirebaseListener()
    }

    private fun resetRouteOverlays() {
        activeObservedRouteSessionId = ""
        currentRoutePoints = emptyList()
        isRouteSessionStopped = false
        isVictimZoomDone = false
        isFirstZoomDone = false
        routePolyline?.let { mapView.overlays.remove(it) }
        routePolyline = null
        startMarker?.let { mapView.overlays.remove(it) }
        startMarker = null
        endMarker?.let { mapView.overlays.remove(it) }
        endMarker = null
        victimMarker?.let { mapView.overlays.remove(it) }
        victimMarker = null
        findViewById<View>(R.id.layoutRouteSummary)?.isVisible = false
        mapView.invalidate()
    }

    private fun readTrackingArguments(intent: Intent?): Boolean {
        if (intent == null) {
            senderUserId = "user_1"
            Log.w("SOS_NAVIGATION", "readTrackingArguments: Intent is null. Using default senderUserId=user_1")
            return false
        }

        Log.d("SOS_NAVIGATION", "Intent extras=${intent.extras}")
        Log.d("SOS_NAVIGATION", "Intent URI=${intent.data}")

        val uri = intent.data
        val extraUser = intent.getStringExtra("senderUserId")
            ?: intent.getStringExtra("userId")
            ?: uri?.getQueryParameter("senderUserId")
            ?: uri?.getQueryParameter("userId")

        val extraSession = intent.getStringExtra("sosSessionId")
            ?: uri?.getQueryParameter("sosSessionId")

        senderUserId = if (!extraUser.isNullOrBlank()) extraUser.trim() else "user_1"
        sosSessionId = if (!extraSession.isNullOrBlank()) extraSession.trim() else ""

        findViewById<TextView>(R.id.txtTitle)?.text = "Tracking: $senderUserId"

        Log.d("SOS_NOTIFICATION", "senderUserId=$senderUserId")
        Log.d("SOS_NOTIFICATION", "sosSessionId=$sosSessionId")

        if (senderUserId.isBlank()) {
            txtStatus.text = "Waiting for live location..."
            return false
        }

        return true
    }

    private fun setupMap() {
        try {
            mapView.setTileSource(MapHelper.getOsmTileSource())
            mapView.setMultiTouchControls(true)
            mapView.controller.setZoom(17.0)
        } catch (e: Exception) {
            Log.e("SOS_NAVIGATION", "Error configuring OSMDroid MapView: ${e.message}", e)
        }
    }

    private fun connectFirebaseListener() {
        removeLocationListener()

        database = FirebaseDatabase.getInstance()
            .getReference("sos_locations")
            .child(senderUserId)

        Log.d("SOS_FIREBASE", "Listening path = ${database.path}")
        listenForLocation()

        if (sosSessionId.isNotBlank()) {
            attachRouteHistoryListener(sosSessionId)
        } else {
            findAndAttachLatestRouteSession()
        }
    }

    private fun findAndAttachLatestRouteSession() {
        removeLatestRouteQueryListener()
        val query = FirebaseDatabase.getInstance()
            .getReference(SosRouteHistoryManager.FIREBASE_PATH_ROUTE_HISTORY)
            .child(senderUserId)
            .orderByChild("startedAt")
            .limitToLast(1)

        latestRouteQuery = query
        latestRouteQueryListener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                if (isFinishing || isDestroyed) return
                val latestSessionSnap = snapshot.children.firstOrNull() ?: return
                val latestSessionId = latestSessionSnap.key?.trim().orEmpty()
                if (latestSessionId.isNotBlank() && activeObservedRouteSessionId.isBlank()) {
                    sosSessionId = latestSessionId
                    attachRouteHistoryListener(latestSessionId)
                }
            }

            override fun onCancelled(error: DatabaseError) {
                Log.w("SOS_FIREBASE", "Latest route query cancelled: ${error.message}")
            }
        }
        query.addValueEventListener(latestRouteQueryListener!!)
    }

    private fun attachRouteHistoryListener(sessionId: String) {
        if (sessionId.isBlank()) return
        if (activeObservedRouteSessionId == sessionId && routeHistoryListener != null) return

        removeRouteHistoryListener()
        activeObservedRouteSessionId = sessionId

        val ref = FirebaseDatabase.getInstance()
            .getReference(SosRouteHistoryManager.FIREBASE_PATH_ROUTE_HISTORY)
            .child(senderUserId)
            .child(sessionId)

        routeHistoryRef = ref
        routeHistoryListener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                if (isFinishing || isDestroyed) return
                handleRouteHistorySnapshot(snapshot)
            }

            override fun onCancelled(error: DatabaseError) {
                Log.w("SOS_FIREBASE", "Route history listener cancelled: ${error.message}")
            }
        }
        ref.addValueEventListener(routeHistoryListener!!)
        Log.d("SOS_FIREBASE", "Listening route history path = ${ref.path}")
    }

    private fun handleRouteHistorySnapshot(snapshot: DataSnapshot) {
        if (!snapshot.exists()) return

        val routeStatus = snapshot.child("status").getValue(String::class.java) ?: "ACTIVE"
        val isStopped = routeStatus.equals("STOPPED", ignoreCase = true) ||
            routeStatus.equals("SOS_STOPPED", ignoreCase = true)
        isRouteSessionStopped = isStopped

        val startSnap = snapshot.child("startLocation")
        val startPoint = parseGeoPoint(startSnap)
        val startPointTs = parseTimestamp(startSnap)

        val endSnap = snapshot.child("endLocation")
        val parsedEndPoint = parseGeoPoint(endSnap)
        val parsedEndTs = parseTimestamp(endSnap)

        val parsedRoutePoints = mutableListOf<Pair<Long, GeoPoint>>()
        for (pointSnap in snapshot.child("routePoints").children) {
            val pt = parseGeoPoint(pointSnap) ?: continue
            val ts = parseTimestamp(pointSnap)
                ?: pointSnap.key?.toLongOrNull()
                ?: 0L
            parsedRoutePoints.add(ts to pt)
        }
        parsedRoutePoints.sortBy { it.first }

        val orderedPoints = mutableListOf<GeoPoint>()
        if (startPoint != null) {
            orderedPoints.add(startPoint)
        }
        for ((_, pt) in parsedRoutePoints) {
            val last = orderedPoints.lastOrNull()
            if (last == null || last.latitude != pt.latitude || last.longitude != pt.longitude) {
                orderedPoints.add(pt)
            }
        }

        val resolvedEndPoint = if (isStopped) {
            parsedEndPoint ?: orderedPoints.lastOrNull()
        } else {
            null
        }
        if (resolvedEndPoint != null) {
            val last = orderedPoints.lastOrNull()
            if (last == null || last.latitude != resolvedEndPoint.latitude || last.longitude != resolvedEndPoint.longitude) {
                orderedPoints.add(resolvedEndPoint)
            }
        }

        currentRoutePoints = orderedPoints

        val startedAt = parseTimestamp(snapshot.child("startedAt"))
            ?: startPointTs
            ?: parsedRoutePoints.firstOrNull()?.first
        val stoppedAt = if (isStopped) {
            parseTimestamp(snapshot.child("stoppedAt"))
                ?: parsedEndTs
                ?: parsedRoutePoints.lastOrNull()?.first
        } else {
            null
        }

        updateRouteSummaryUI(
            isStopped = isStopped,
            points = orderedPoints,
            startedAt = startedAt,
            stoppedAt = stoppedAt
        )
        val sessionAudioSnap = snapshot.child("audioRecording")
        if (sessionAudioSnap.exists()) {
            renderAudioRecordingCard(sessionAudioSnap)
        }
        renderRouteOverlays(
            points = orderedPoints,
            startPoint = startPoint ?: orderedPoints.firstOrNull(),
            endPoint = resolvedEndPoint,
            isStopped = isStopped,
            startedAt = startedAt,
            stoppedAt = stoppedAt
        )
    }

    private fun parseGeoPoint(snapshot: DataSnapshot): GeoPoint? {
        if (!snapshot.exists()) return null
        val lat = parseDouble(snapshot.child("latitude").value) ?: return null
        val lng = parseDouble(snapshot.child("longitude").value) ?: return null
        if (!SosRouteHistoryManager.isValidCoordinate(lat, lng)) return null
        return GeoPoint(lat, lng)
    }

    private fun parseDouble(raw: Any?): Double? {
        return when (raw) {
            is Number -> raw.toDouble()
            is String -> raw.toDoubleOrNull()
            else -> null
        }
    }

    private fun parseTimestamp(snapshot: DataSnapshot): Long? {
        val raw = if (snapshot.hasChild("timestamp")) {
            snapshot.child("timestamp").value
        } else {
            snapshot.value
        }
        return when (raw) {
            is Number -> raw.toLong()
            is String -> raw.toLongOrNull()
            else -> null
        }?.takeIf { it > 0L }
    }

    private fun updateRouteSummaryUI(
        isStopped: Boolean,
        points: List<GeoPoint>,
        startedAt: Long?,
        stoppedAt: Long?
    ) {
        val layoutSummary = findViewById<View>(R.id.layoutRouteSummary) ?: return
        val txtBadge = findViewById<TextView>(R.id.txtRouteStatusBadge)
        val txtDistance = findViewById<TextView>(R.id.txtRouteDistance)
        val txtStartedAt = findViewById<TextView>(R.id.txtRouteStartedAt)
        val txtStoppedAt = findViewById<TextView>(R.id.txtRouteStoppedAt)

        layoutSummary.isVisible = true

        if (isStopped) {
            txtBadge?.text = "STOPPED"
            txtBadge?.setTextColor(ContextCompat.getColor(this, R.color.primary_dark))
            txtBadge?.backgroundTintList = ContextCompat.getColorStateList(this, R.color.error_red_bg)
        } else {
            txtBadge?.text = "ACTIVE"
            txtBadge?.setTextColor(ContextCompat.getColor(this, R.color.success_green))
            txtBadge?.backgroundTintList = ContextCompat.getColorStateList(this, R.color.success_green_bg)
        }

        val distanceMeters = MapHelper.calculateRouteDistanceMeters(points)
        val formattedDistance = MapHelper.formatDistance(distanceMeters)
        txtDistance?.text = "Approx. Distance: $formattedDistance (${points.size} pts)"

        val timeFormat = SimpleDateFormat("hh:mm:ss a", Locale.getDefault())
        txtStartedAt?.text = if (startedAt != null) {
            "Started: ${timeFormat.format(Date(startedAt))}"
        } else {
            "Started: --"
        }

        txtStoppedAt?.text = when {
            isStopped && stoppedAt != null -> "Stopped: ${timeFormat.format(Date(stoppedAt))}"
            isStopped -> "Stopped: --"
            else -> "Stopped: Ongoing"
        }
    }

    private fun renderRouteOverlays(
        points: List<GeoPoint>,
        startPoint: GeoPoint?,
        endPoint: GeoPoint?,
        isStopped: Boolean,
        startedAt: Long?,
        stoppedAt: Long?
    ) {
        try {
            if (points.size >= 2) {
                if (routePolyline == null) {
                    routePolyline = MapHelper.createRoutePolyline(
                        mapView = mapView,
                        points = points,
                        colorInt = ContextCompat.getColor(this, R.color.primary)
                    )
                    mapView.overlays.add(0, routePolyline)
                } else {
                    routePolyline?.setPoints(points)
                }
            } else if (routePolyline != null) {
                mapView.overlays.remove(routePolyline)
                routePolyline = null
            }

            val timeFormat = SimpleDateFormat("hh:mm:ss a", Locale.getDefault())

            if (startPoint != null) {
                val startSnippet = startedAt?.let { "Started at ${timeFormat.format(Date(it))}" }
                if (startMarker == null) {
                    startMarker = createMarker(
                        point = startPoint,
                        colorHex = "#2E7D32",
                        title = "SOS Start Location",
                        snippet = startSnippet
                    )
                    mapView.overlays.add(startMarker)
                } else {
                    startMarker?.position = startPoint
                    startMarker?.snippet = startSnippet
                }
            }

            if (isStopped && endPoint != null) {
                // Replace live red marker with dark red end marker so final stop location is clearly visible
                victimMarker?.let {
                    mapView.overlays.remove(it)
                    victimMarker = null
                }
                val stopSnippet = stoppedAt?.let { "Stopped at ${timeFormat.format(Date(it))}" }
                if (endMarker == null) {
                    endMarker = createMarker(
                        point = endPoint,
                        colorHex = "#8E0000",
                        title = "SOS Final Location",
                        snippet = stopSnippet
                    )
                    mapView.overlays.add(endMarker)
                } else {
                    endMarker?.position = endPoint
                    endMarker?.snippet = stopSnippet
                }
            } else {
                endMarker?.let {
                    mapView.overlays.remove(it)
                    endMarker = null
                }
            }

            mapView.invalidate()
            adjustMapZoomAndBounds(force = false)
        } catch (e: Exception) {
            Log.e("SOS_MARKER", "Failed rendering route overlays: ${e.message}", e)
        }
    }

    private fun createMarker(
        point: GeoPoint,
        colorHex: String,
        title: String,
        snippet: String? = null
    ): Marker {
        var iconDrawable = getColoredMarkerDrawable(colorHex)
        if (iconDrawable == null || iconDrawable.intrinsicWidth <= 0 || iconDrawable.intrinsicHeight <= 0) {
            iconDrawable = ContextCompat.getDrawable(this, org.osmdroid.library.R.drawable.marker_default)
        }
        return Marker(mapView).apply {
            position = point
            setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
            this.title = title
            if (!snippet.isNullOrBlank()) {
                this.snippet = snippet
            }
            if (iconDrawable != null) {
                icon = iconDrawable
            }
        }
    }

    private fun listenForLocation() {
        locationListener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                try {
                    if (isFinishing || isDestroyed) return

                    Log.d("SOS_FIREBASE", "Listening path = ${database.path}")
                    Log.d("SOS_FIREBASE", "Snapshot = ${snapshot.value}")

                    if (!snapshot.exists()) {
                        txtStatus.text = "Waiting for live location..."
                        Log.w("SOS_FIREBASE", "No Firebase data found at ${database.path}")
                        return
                    }

                    val latRaw = snapshot.child("latitude").value
                    val latitude = when (latRaw) {
                        is Number -> latRaw.toDouble()
                        is String -> latRaw.toDoubleOrNull()
                        else -> null
                    }

                    val lngRaw = snapshot.child("longitude").value
                    val longitude = when (lngRaw) {
                        is Number -> lngRaw.toDouble()
                        is String -> lngRaw.toDoubleOrNull()
                        else -> null
                    }

                    val timeRaw = snapshot.child("timestamp").value ?: snapshot.child("time").value
                    val timestamp = when (timeRaw) {
                        is Number -> timeRaw.toLong()
                        is String -> timeRaw.toLongOrNull() ?: System.currentTimeMillis()
                        else -> System.currentTimeMillis()
                    }

                    val status = snapshot.child("status").getValue(String::class.java) ?: "UNKNOWN"
                    val snapshotSessionId = snapshot.child("sessionId").getValue(String::class.java)?.trim().orEmpty()
                    if (snapshotSessionId.isNotBlank() && snapshotSessionId != activeObservedRouteSessionId) {
                        sosSessionId = snapshotSessionId
                        attachRouteHistoryListener(snapshotSessionId)
                    }

                    Log.d("SOS_FIREBASE", "Parsed location: latitude=$latitude, longitude=$longitude, status=$status, timestamp=$timestamp")

                    val validLocation = latitude != null && longitude != null
                            && latitude.isFinite() && longitude.isFinite()
                            && latitude in -90.0..90.0 && longitude in -180.0..180.0

                    if (!validLocation) {
                        txtStatus.text = "Waiting for live location..."
                        Log.e("SOS_FIREBASE", "Invalid coordinates: latRaw=$latRaw, lngRaw=$lngRaw")
                        return
                    }

                    val formatter = SimpleDateFormat("hh:mm:ss a", Locale.getDefault())
                    val lastUpdated = formatter.format(Date(timestamp))

                    if (status.equals("SOS_STOPPED", ignoreCase = true)) {
                        txtStatus.text = "🔴 Tracking Stopped | 🔵 Your Location\nLast Active: $lastUpdated"
                        txtStatus.setTextColor(ContextCompat.getColor(this@ReceiverMapActivity, R.color.error_red))
                        if (endMarker == null && !isRouteSessionStopped && SosRouteHistoryManager.isValidCoordinate(latitude, longitude)) {
                            updateVictimMarker(latitude = latitude, longitude = longitude, status = status)
                        }
                    } else {
                        txtStatus.text = "🔴 Victim Tracking Active | 🔵 Your Location\nUpdated: $lastUpdated"
                        txtStatus.setTextColor(ContextCompat.getColor(this@ReceiverMapActivity, R.color.success_green))
                        updateVictimMarker(latitude = latitude, longitude = longitude, status = status)
                    }

                    // Display victim phone battery level if reported
                    val batteryRaw = snapshot.child("batteryLevel").value
                    val batteryLevel = when (batteryRaw) {
                        is Number -> batteryRaw.toInt()
                        is String -> batteryRaw.toIntOrNull()
                        else -> null
                    }
                    val batteryTimeRaw = snapshot.child("batteryTimestamp").value
                    val batteryTimestamp = when (batteryTimeRaw) {
                        is Number -> batteryTimeRaw.toLong()
                        is String -> batteryTimeRaw.toLongOrNull()
                        else -> null
                    }

                    if (batteryLevel != null) {
                        txtBatteryStatus.visibility = View.VISIBLE
                        val batteryTimeStr = if (batteryTimestamp != null) {
                            " (Updated ${formatter.format(Date(batteryTimestamp))})"
                        } else {
                            ""
                        }
                        if (batteryLevel <= 15) {
                            txtBatteryStatus.text = "⚠️ Victim Phone Battery: $batteryLevel% (Critically Low!)$batteryTimeStr"
                            txtBatteryStatus.setTextColor(ContextCompat.getColor(this@ReceiverMapActivity, R.color.error_red))
                        } else {
                            txtBatteryStatus.text = "🔋 Victim Phone Battery: $batteryLevel%$batteryTimeStr"
                            txtBatteryStatus.setTextColor(ContextCompat.getColor(this@ReceiverMapActivity, R.color.primary))
                        }
                    } else {
                        txtBatteryStatus.visibility = View.GONE
                    }

                    // Parse Emergency Audio Recording if delivered to Firebase (preferring session-scoped metadata)
                    val audioSnap = snapshot.child("audioRecording")
                    val layoutAudio = findViewById<View>(R.id.layoutAudioRecording)
                    if (audioSnap.exists()) {
                        val audioSessionId = audioSnap.child("sessionId").getValue(String::class.java).orEmpty()
                        if (sosSessionId.isBlank() || audioSessionId.isBlank() || audioSessionId == sosSessionId) {
                            renderAudioRecordingCard(audioSnap)
                        }
                    } else if (routeHistoryRef == null) {
                        layoutAudio?.isVisible = false
                    }

                } catch (exception: Exception) {
                    Log.e("SOS_CRASH", "ReceiverMapActivity Firebase parsing failed", exception)
                    txtStatus.text = "Unable to display live location"
                }
            }

            override fun onCancelled(error: DatabaseError) {
                Log.e("SOS_FIREBASE", "Firebase listener cancelled: ${error.message}", error.toException())
                txtStatus.text = "Unable to display live location"
            }
        }

        database.addValueEventListener(locationListener!!)
    }

    private fun renderAudioRecordingCard(audioSnap: DataSnapshot) {
        val layoutAudio = findViewById<View>(R.id.layoutAudioRecording)
        val btnPlayAudio = findViewById<MaterialButton>(R.id.btnPlayAudio)
        val txtAudioTitle = findViewById<TextView>(R.id.txtAudioTitle)
        val txtAudioDetails = findViewById<TextView>(R.id.txtAudioDetails)

        val downloadUrl = audioSnap.child("downloadUrl").getValue(String::class.java)
        val audioStatus = audioSnap.child("status").getValue(String::class.java) ?: "SENT"
        val durationMs = audioSnap.child("durationMs").getValue(Long::class.java) ?: 0L
        val audioTimeRaw = audioSnap.child("timestamp").getValue(Long::class.java) ?: 0L

        val durationFormatted = if (durationMs > 0) {
            AudioRecordingManager.formatDuration(durationMs)
        } else "00:20"

        layoutAudio?.isVisible = true
        txtAudioTitle?.text = "🎙️ Emergency Audio Clip ($durationFormatted)"
        val formattedTime = if (audioTimeRaw > 0) {
            val sdf = SimpleDateFormat("hh:mm a", Locale.getDefault())
            "Received ${sdf.format(Date(audioTimeRaw))}"
        } else "Delivered to Guardian"
        txtAudioDetails?.text = "$formattedTime • Status: $audioStatus"

        btnPlayAudio?.setOnClickListener {
            toggleAudioPlayback(downloadUrl, btnPlayAudio)
        }
    }

    private fun toggleAudioPlayback(downloadUrl: String?, btnPlay: MaterialButton) {
        if (isAudioPlaying) {
            stopAudioPlayback(btnPlay)
            return
        }
        if (downloadUrl.isNullOrEmpty()) {
            Toast.makeText(this, "Audio recording URL unavailable or pending upload", Toast.LENGTH_SHORT).show()
            return
        }

        btnPlay.isEnabled = false
        btnPlay.text = "Loading..."

        AudioDeliveryManager.downloadAuthenticatedAudioToCache(this, downloadUrl) { cachedFile, errorMsg ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                btnPlay.isEnabled = true

                if (cachedFile == null || !cachedFile.exists()) {
                    btnPlay.text = "Play"
                    Toast.makeText(
                        this@ReceiverMapActivity,
                        errorMsg ?: "Failed to download emergency audio",
                        Toast.LENGTH_SHORT
                    ).show()
                    return@runOnUiThread
                }

                try {
                    audioPlayer?.release()
                    audioPlayer = MediaPlayer().apply {
                        setDataSource(cachedFile.absolutePath)
                        setOnPreparedListener {
                            start()
                            isAudioPlaying = true
                            btnPlay.text = "Stop"
                            btnPlay.setIconResource(R.drawable.ic_stop)
                        }
                        setOnCompletionListener {
                            stopAudioPlayback(btnPlay)
                        }
                        setOnErrorListener { _, _, _ ->
                            stopAudioPlayback(btnPlay)
                            Toast.makeText(
                                this@ReceiverMapActivity,
                                "Failed to play emergency audio",
                                Toast.LENGTH_SHORT
                            ).show()
                            true
                        }
                        prepareAsync()
                    }
                } catch (e: Exception) {
                    Log.e("ReceiverMapActivity", "Error playing emergency audio: ${e.message}", e)
                    Toast.makeText(this@ReceiverMapActivity, "Playback error: ${e.message}", Toast.LENGTH_SHORT).show()
                    stopAudioPlayback(btnPlay)
                }
            }
        }
    }

    private fun stopAudioPlayback(btnPlay: MaterialButton?) {
        try {
            if (audioPlayer?.isPlaying == true) {
                audioPlayer?.stop()
            }
            audioPlayer?.release()
        } catch (e: Exception) {
            // Ignore
        }
        audioPlayer = null
        isAudioPlaying = false
        btnPlay?.text = "Play"
        btnPlay?.setIconResource(R.drawable.ic_play)
    }

    private fun startGuardianLocationUpdates() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            Log.w("SOS_DEBUG", "Location permissions not granted for Guardian position tracking.")
            return
        }

        if (isGuardianTrackingActive) return
        isGuardianTrackingActive = true

        val locationRequest = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 5000L)
            .setMinUpdateIntervalMillis(3000L)
            .setMinUpdateDistanceMeters(2.0f)
            .build()

        guardianLocationCallback = object : LocationCallback() {
            override fun onLocationResult(locationResult: LocationResult) {
                val location = locationResult.lastLocation ?: return
                Log.d("SOS_DEBUG", "Guardian location update received: lat=${location.latitude}, lng=${location.longitude}")
                updateGuardianMarker(location.latitude, location.longitude)
            }
        }

        fusedLocationClient.requestLocationUpdates(
            locationRequest,
            guardianLocationCallback,
            Looper.getMainLooper()
        )
        Log.d("SOS_DEBUG", "FusedLocationProviderClient started Guardian continuous updates.")
    }

    private fun stopGuardianLocationUpdates() {
        if (::guardianLocationCallback.isInitialized && isGuardianTrackingActive) {
            fusedLocationClient.removeLocationUpdates(guardianLocationCallback)
            isGuardianTrackingActive = false
            Log.d("SOS_DEBUG", "Guardian location updates stopped.")
        }
    }

    private fun getColoredMarkerDrawable(colorHex: String): Drawable? {
        return try {
            val drawable = ContextCompat.getDrawable(this, R.drawable.ic_location)?.mutate()
            drawable?.setTint(Color.parseColor(colorHex))
            drawable
        } catch (e: Exception) {
            null
        }
    }

    private fun updateVictimMarker(latitude: Double, longitude: Double, status: String) {
        try {
            val point = GeoPoint(latitude, longitude)

            if (victimMarker == null) {
                var iconDrawable = getColoredMarkerDrawable("#D32F2F") // Red Emergency Marker
                if (iconDrawable == null || iconDrawable.intrinsicWidth <= 0 || iconDrawable.intrinsicHeight <= 0) {
                    iconDrawable = ContextCompat.getDrawable(this, org.osmdroid.library.R.drawable.marker_default)
                }

                victimMarker = Marker(mapView).apply {
                    position = point
                    setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
                    title = "Victim Live Location"
                    if (iconDrawable != null) {
                        icon = iconDrawable
                    }
                }
                mapView.overlays.add(victimMarker)
                Log.d("SOS_MARKER", "Created Red Victim Marker at $point")
            } else {
                victimMarker?.position = point
            }

            mapView.invalidate()
            adjustMapZoomAndBounds()
        } catch (exception: Exception) {
            Log.e("SOS_MARKER", "Victim marker creation/update failed", exception)
        }
    }

    private fun updateGuardianMarker(latitude: Double, longitude: Double) {
        try {
            val point = GeoPoint(latitude, longitude)

            if (guardianMarker == null) {
                var iconDrawable = getColoredMarkerDrawable("#1976D2") // Blue Guardian Location Marker
                if (iconDrawable == null || iconDrawable.intrinsicWidth <= 0 || iconDrawable.intrinsicHeight <= 0) {
                    iconDrawable = ContextCompat.getDrawable(this, org.osmdroid.library.R.drawable.marker_default)
                }

                guardianMarker = Marker(mapView).apply {
                    position = point
                    setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
                    title = "Your Location"
                    if (iconDrawable != null) {
                        icon = iconDrawable
                    }
                }
                mapView.overlays.add(guardianMarker)
                Log.d("SOS_MARKER", "Created Blue Guardian Marker at $point")
            } else {
                guardianMarker?.position = point
            }

            mapView.invalidate()
            adjustMapZoomAndBounds()
        } catch (exception: Exception) {
            Log.e("SOS_MARKER", "Guardian marker creation/update failed", exception)
        }
    }

    private fun adjustMapZoomAndBounds(force: Boolean = false) {
        if (!force && isVictimZoomDone) return

        val victimPos = victimMarker?.position
        val startPos = startMarker?.position
        val endPos = endMarker?.position
        val guardianPos = guardianMarker?.position

        val targetPoints = ArrayList<GeoPoint>()
        if (currentRoutePoints.isNotEmpty()) {
            targetPoints.addAll(currentRoutePoints)
        }
        startPos?.let { targetPoints.add(it) }
        victimPos?.let { targetPoints.add(it) }
        endPos?.let { targetPoints.add(it) }

        val hasVictimOrRouteData = targetPoints.isNotEmpty()
        guardianPos?.let { targetPoints.add(it) }

        try {
            if (targetPoints.size >= 2) {
                if (hasVictimOrRouteData) isVictimZoomDone = true
                isFirstZoomDone = true
                val boundingBox = BoundingBox.fromGeoPoints(targetPoints)
                mapView.zoomToBoundingBox(boundingBox, true, 120)
            } else if (targetPoints.size == 1) {
                val singlePoint = targetPoints.first()
                if (hasVictimOrRouteData) {
                    isVictimZoomDone = true
                } else if (isFirstZoomDone && !force) {
                    return
                }
                isFirstZoomDone = true
                mapView.controller.setZoom(17.0)
                mapView.controller.setCenter(singlePoint)
            }
        } catch (e: Exception) {
            Log.e("SOS_MARKER", "Error calculating BoundingBox or zooming: ${e.message}", e)
        }
    }

    private fun removeRouteHistoryListener() {
        val listener = routeHistoryListener ?: return
        routeHistoryRef?.removeEventListener(listener)
        routeHistoryListener = null
    }

    private fun removeLatestRouteQueryListener() {
        val listener = latestRouteQueryListener ?: return
        latestRouteQuery?.removeEventListener(listener)
        latestRouteQueryListener = null
    }

    private fun removeLocationListener() {
        val listener = locationListener
        if (listener != null && ::database.isInitialized) {
            Log.d("SOS_FIREBASE", "Removing listener from ${database.path}")
            database.removeEventListener(listener)
        }
        locationListener = null
        removeRouteHistoryListener()
        removeLatestRouteQueryListener()
    }
}

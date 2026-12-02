package com.example.emergencysoscommunicationapp

import android.content.Context
import android.location.Location
import android.util.Log
import com.google.firebase.database.FirebaseDatabase
import java.util.concurrent.atomic.AtomicInteger

/**
 * Manages SOS Route History recording, offline-safe session metadata, and Firebase sync
 * under `sos_route_history/{userId}/{sessionId}/` without overwriting existing nodes.
 */
object SosRouteHistoryManager {

    private const val TAG = "SosRouteHistoryManager"
    const val FIREBASE_PATH_ROUTE_HISTORY = "sos_route_history"

    private const val PREFS_NAME = "SOS_ROUTE_HISTORY_PREFS"
    private const val KEY_ACTIVE_SESSION_ID = "route_active_session_id"
    private const val KEY_ACTIVE_USER_ID = "route_active_user_id"
    private const val KEY_STARTED_AT = "route_started_at"

    private const val KEY_START_LOC_SESSION_ID = "route_start_loc_session_id"
    private const val KEY_START_LOC_SYNCED_SESSION_ID = "route_start_loc_synced_session_id"
    private const val KEY_START_LAT = "route_start_lat"
    private const val KEY_START_LNG = "route_start_lng"
    private const val KEY_START_TIME = "route_start_time"

    private const val KEY_LAST_LOC_SESSION_ID = "route_last_loc_session_id"
    private const val KEY_LAST_LAT = "route_last_lat"
    private const val KEY_LAST_LNG = "route_last_lng"
    private const val KEY_LAST_TIME = "route_last_time"

    private const val KEY_STOPPED_SESSION_ID = "route_stopped_session_id"
    private const val KEY_PENDING_STOP_USER_ID = "route_pending_stop_user_id"
    private const val KEY_PENDING_STOP_SESSION_ID = "route_pending_stop_session_id"
    private const val KEY_PENDING_STOP_AT = "route_pending_stop_at"
    private const val KEY_PENDING_STOP_LAT = "route_pending_stop_lat"
    private const val KEY_PENDING_STOP_LNG = "route_pending_stop_lng"

    private const val MIN_POINT_DISTANCE_METERS = 2.0f
    private const val MIN_DUPLICATE_TIME_MS = 4000L

    data class RoutePoint(
        val latitude: Double = 0.0,
        val longitude: Double = 0.0,
        val timestamp: Long = 0L
    )

    fun isValidCoordinate(latitude: Double, longitude: Double): Boolean {
        return latitude.isFinite() &&
            longitude.isFinite() &&
            latitude in -90.0..90.0 &&
            longitude in -180.0..180.0 &&
            !(latitude == 0.0 && longitude == 0.0)
    }

    fun distanceBetweenMeters(
        lat1: Double,
        lng1: Double,
        lat2: Double,
        lng2: Double
    ): Float {
        val results = FloatArray(1)
        Location.distanceBetween(lat1, lng1, lat2, lng2, results)
        return results[0]
    }

    private fun getPrefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Synchronized
    fun startRouteSession(
        context: Context,
        userId: String,
        sessionId: String,
        startedAt: Long = System.currentTimeMillis()
    ) {
        if (userId.isBlank() || sessionId.isBlank()) return

        val prefs = getPrefs(context)
        val existingSession = prefs.getString(KEY_ACTIVE_SESSION_ID, "")
        val resolvedStartedAt = if (existingSession == sessionId) {
            val saved = prefs.getLong(KEY_STARTED_AT, 0L)
            if (saved > 0L) saved else startedAt
        } else {
            startedAt
        }

        prefs.edit()
            .putString(KEY_ACTIVE_SESSION_ID, sessionId)
            .putString(KEY_ACTIVE_USER_ID, userId)
            .putLong(KEY_STARTED_AT, resolvedStartedAt)
            .apply()

        if (!NetworkMonitor.isInternetAvailable(context)) {
            Log.d(TAG, "Offline at SOS start; route session $sessionId metadata cached locally.")
            return
        }

        val updates = mapOf<String, Any>(
            "userId" to userId,
            "sessionId" to sessionId,
            "status" to "ACTIVE",
            "startedAt" to resolvedStartedAt
        )

        try {
            FirebaseDatabase.getInstance().reference
                .child(FIREBASE_PATH_ROUTE_HISTORY)
                .child(userId)
                .child(sessionId)
                .updateChildren(updates)
                .addOnSuccessListener {
                    Log.d(TAG, "Started route history session: $userId/$sessionId")
                }
                .addOnFailureListener { e ->
                    Log.w(TAG, "Failed to initialize route session in Firebase: ${e.message}")
                }
        } catch (e: Exception) {
            Log.e(TAG, "Exception starting route session: ${e.message}")
        }
    }

    /**
     * Caches startLocation and lastRecorded coordinates locally when offline so that
     * subsequent batch sync or offline stop has accurate session endpoints.
     */
    @Synchronized
    fun recordOfflinePointMetadata(
        context: Context,
        userId: String,
        sessionId: String,
        latitude: Double,
        longitude: Double,
        timestamp: Long = System.currentTimeMillis()
    ) {
        if (userId.isBlank() || sessionId.isBlank() || !isValidCoordinate(latitude, longitude)) return
        updateLocalPointState(context, userId, sessionId, latitude, longitude, timestamp)
    }

    @Synchronized
    fun recordRoutePoint(
        context: Context,
        userId: String,
        sessionId: String,
        latitude: Double,
        longitude: Double,
        timestamp: Long = System.currentTimeMillis(),
        enqueueOnFailure: Boolean = true
    ) {
        if (userId.isBlank() || sessionId.isBlank() || !isValidCoordinate(latitude, longitude)) return

        val prefs = getPrefs(context)
        if (prefs.getString(KEY_STOPPED_SESSION_ID, "") == sessionId) {
            Log.d(TAG, "Ignoring route point for already-stopped session $sessionId")
            return
        }

        val lastSession = prefs.getString(KEY_LAST_LOC_SESSION_ID, "")
        if (lastSession == sessionId) {
            val lastLat = prefs.getString(KEY_LAST_LAT, null)?.toDoubleOrNull()
            val lastLng = prefs.getString(KEY_LAST_LNG, null)?.toDoubleOrNull()
            val lastTime = prefs.getLong(KEY_LAST_TIME, 0L)
            if (lastLat != null && lastLng != null) {
                val dist = distanceBetweenMeters(lastLat, lastLng, latitude, longitude)
                if (dist < MIN_POINT_DISTANCE_METERS && (timestamp - lastTime) < MIN_DUPLICATE_TIME_MS) {
                    return
                }
            }
        }

        val startedAt = updateLocalPointState(context, userId, sessionId, latitude, longitude, timestamp)

        if (!NetworkMonitor.isInternetAvailable(context)) {
            if (enqueueOnFailure) {
                enqueuePointFallback(context, userId, sessionId, latitude, longitude, timestamp)
            }
            return
        }

        val pointMap = mapOf(
            "latitude" to latitude,
            "longitude" to longitude,
            "timestamp" to timestamp
        )

        val updates = mutableMapOf<String, Any>(
            "userId" to userId,
            "sessionId" to sessionId,
            "status" to "ACTIVE",
            "startedAt" to startedAt,
            "routePoints/$timestamp" to pointMap
        )

        val syncedStartSession = prefs.getString(KEY_START_LOC_SYNCED_SESSION_ID, "")
        var includesStartLocation = false
        if (syncedStartSession != sessionId) {
            val startLat = prefs.getString(KEY_START_LAT, null)?.toDoubleOrNull() ?: latitude
            val startLng = prefs.getString(KEY_START_LNG, null)?.toDoubleOrNull() ?: longitude
            val startTime = prefs.getLong(KEY_START_TIME, timestamp).let { if (it > 0L) it else timestamp }
            updates["startLocation"] = mapOf(
                "latitude" to startLat,
                "longitude" to startLng,
                "timestamp" to startTime
            )
            includesStartLocation = true
        }

        try {
            FirebaseDatabase.getInstance().reference
                .child(FIREBASE_PATH_ROUTE_HISTORY)
                .child(userId)
                .child(sessionId)
                .updateChildren(updates)
                .addOnSuccessListener {
                    if (includesStartLocation) {
                        getPrefs(context).edit()
                            .putString(KEY_START_LOC_SYNCED_SESSION_ID, sessionId)
                            .apply()
                    }
                    Log.d(TAG, "Route point recorded at $userId/$sessionId ($latitude, $longitude)")
                }
                .addOnFailureListener { e ->
                    Log.w(TAG, "Failed to record route point in Firebase: ${e.message}")
                    if (enqueueOnFailure) {
                        enqueuePointFallback(context, userId, sessionId, latitude, longitude, timestamp)
                    }
                }
        } catch (e: Exception) {
            Log.e(TAG, "Exception recording route point: ${e.message}")
            if (enqueueOnFailure) {
                enqueuePointFallback(context, userId, sessionId, latitude, longitude, timestamp)
            }
        }
    }

    @Synchronized
    fun stopRouteSession(
        context: Context,
        userId: String,
        sessionId: String,
        endLatitude: Double? = null,
        endLongitude: Double? = null,
        stoppedAt: Long = System.currentTimeMillis()
    ) {
        if (userId.isBlank() || sessionId.isBlank()) return

        val prefs = getPrefs(context)
        if (prefs.getString(KEY_STOPPED_SESSION_ID, "") == sessionId) {
            Log.d(TAG, "stopRouteSession already processed for $sessionId")
            return
        }

        val resolvedEnd = resolveBestEndCoordinate(context, sessionId, endLatitude, endLongitude)
        val startedAt = getSessionStartedAt(context, sessionId, stoppedAt)

        val editor = prefs.edit()
            .putString(KEY_STOPPED_SESSION_ID, sessionId)
            .putString(KEY_PENDING_STOP_USER_ID, userId)
            .putString(KEY_PENDING_STOP_SESSION_ID, sessionId)
            .putLong(KEY_PENDING_STOP_AT, stoppedAt)

        if (resolvedEnd != null) {
            editor.putString(KEY_PENDING_STOP_LAT, resolvedEnd.first.toString())
            editor.putString(KEY_PENDING_STOP_LNG, resolvedEnd.second.toString())
        } else {
            editor.remove(KEY_PENDING_STOP_LAT).remove(KEY_PENDING_STOP_LNG)
        }
        editor.apply()

        if (!NetworkMonitor.isInternetAvailable(context)) {
            Log.d(TAG, "Offline at SOS stop; pending stop saved for $userId/$sessionId")
            return
        }

        val updates = buildStopUpdates(context, userId, sessionId, startedAt, stoppedAt, resolvedEnd)

        try {
            FirebaseDatabase.getInstance().reference
                .child(FIREBASE_PATH_ROUTE_HISTORY)
                .child(userId)
                .child(sessionId)
                .updateChildren(updates)
                .addOnSuccessListener {
                    clearPendingStopIfMatches(context, sessionId)
                    Log.d(TAG, "Stopped route history session in Firebase: $userId/$sessionId")
                }
                .addOnFailureListener { e ->
                    Log.w(TAG, "Failed to finalize route stop in Firebase: ${e.message}. Will retry on reconnect.")
                }
        } catch (e: Exception) {
            Log.e(TAG, "Exception finalizing route stop: ${e.message}")
        }
    }

    @Synchronized
    fun hasPendingStop(context: Context): Boolean {
        val session = getPrefs(context).getString(KEY_PENDING_STOP_SESSION_ID, "") ?: ""
        return session.isNotBlank()
    }

    @Synchronized
    fun flushPendingStop(context: Context, onComplete: ((Boolean) -> Unit)? = null) {
        val prefs = getPrefs(context)
        val userId = prefs.getString(KEY_PENDING_STOP_USER_ID, "") ?: ""
        val sessionId = prefs.getString(KEY_PENDING_STOP_SESSION_ID, "") ?: ""
        val stoppedAt = prefs.getLong(KEY_PENDING_STOP_AT, 0L)
        if (userId.isBlank() || sessionId.isBlank() || stoppedAt <= 0L) {
            onComplete?.invoke(true)
            return
        }
        if (!NetworkMonitor.isInternetAvailable(context)) {
            onComplete?.invoke(false)
            return
        }

        val lat = prefs.getString(KEY_PENDING_STOP_LAT, null)?.toDoubleOrNull()
        val lng = prefs.getString(KEY_PENDING_STOP_LNG, null)?.toDoubleOrNull()
        val endCoord = if (lat != null && lng != null && isValidCoordinate(lat, lng)) Pair(lat, lng) else null
        val startedAt = getSessionStartedAt(context, sessionId, stoppedAt)
        val updates = buildStopUpdates(context, userId, sessionId, startedAt, stoppedAt, endCoord)

        try {
            FirebaseDatabase.getInstance().reference
                .child(FIREBASE_PATH_ROUTE_HISTORY)
                .child(userId)
                .child(sessionId)
                .updateChildren(updates)
                .addOnSuccessListener {
                    clearPendingStopIfMatches(context, sessionId)
                    Log.d(TAG, "Flushed pending route stop for $userId/$sessionId")
                    onComplete?.invoke(true)
                }
                .addOnFailureListener { e ->
                    Log.w(TAG, "Failed flushing pending route stop: ${e.message}")
                    onComplete?.invoke(false)
                }
        } catch (e: Exception) {
            Log.e(TAG, "Exception flushing pending route stop: ${e.message}")
            onComplete?.invoke(false)
        }
    }

    /**
     * Syncs all queued valid SOS_ACTIVE points into `sos_route_history/{userId}/{sessionId}/`
     * grouped by user and session, and finalizes any pending offline stop for those sessions.
     */
    @Synchronized
    fun syncRouteHistoryFromQueue(
        context: Context,
        queuedList: List<OfflineLocationQueue.QueuedLocation>,
        onComplete: (Boolean) -> Unit
    ) {
        if (!NetworkMonitor.isInternetAvailable(context)) {
            onComplete(false)
            return
        }

        val validRoutePoints = queuedList.filter { item ->
            item.senderUserId.isNotBlank() &&
                item.sessionId.isNotBlank() &&
                !item.status.equals("SOS_STOPPED", ignoreCase = true) &&
                isValidCoordinate(item.latitude, item.longitude)
        }

        val grouped = validRoutePoints.groupBy { Pair(it.senderUserId, it.sessionId) }
            .toMutableMap()

        val prefs = getPrefs(context)
        val pendingStopUser = prefs.getString(KEY_PENDING_STOP_USER_ID, "") ?: ""
        val pendingStopSession = prefs.getString(KEY_PENDING_STOP_SESSION_ID, "") ?: ""
        if (pendingStopUser.isNotBlank() && pendingStopSession.isNotBlank()) {
            val pendingKey = Pair(pendingStopUser, pendingStopSession)
            if (!grouped.containsKey(pendingKey)) {
                grouped[pendingKey] = emptyList()
            }
        }

        if (grouped.isEmpty()) {
            onComplete(true)
            return
        }

        val remaining = AtomicInteger(grouped.size)
        var allSucceeded = true
        val lock = Any()

        for ((key, points) in grouped) {
            val (userId, sessionId) = key
            val sortedPoints = points.sortedBy { it.timestamp }
            val isPendingStopForThis = pendingStopUser == userId && pendingStopSession == sessionId
            val isLocallyStopped = isPendingStopForThis ||
                prefs.getString(KEY_STOPPED_SESSION_ID, "") == sessionId

            val earliestTs = sortedPoints.firstOrNull()?.timestamp
            val startedAt = getSessionStartedAt(context, sessionId, earliestTs ?: System.currentTimeMillis())

            val updates = mutableMapOf<String, Any>(
                "userId" to userId,
                "sessionId" to sessionId,
                "startedAt" to startedAt,
                "status" to if (isLocallyStopped) "STOPPED" else "ACTIVE"
            )

            val syncedStartSession = prefs.getString(KEY_START_LOC_SYNCED_SESSION_ID, "")
            var includesStart = false
            if (syncedStartSession != sessionId) {
                val startLat = if (prefs.getString(KEY_START_LOC_SESSION_ID, "") == sessionId) {
                    prefs.getString(KEY_START_LAT, null)?.toDoubleOrNull()
                } else null
                val startLng = if (prefs.getString(KEY_START_LOC_SESSION_ID, "") == sessionId) {
                    prefs.getString(KEY_START_LNG, null)?.toDoubleOrNull()
                } else null
                val startTime = if (prefs.getString(KEY_START_LOC_SESSION_ID, "") == sessionId) {
                    prefs.getLong(KEY_START_TIME, 0L)
                } else 0L

                val resolvedStartLat = startLat ?: sortedPoints.firstOrNull()?.latitude
                val resolvedStartLng = startLng ?: sortedPoints.firstOrNull()?.longitude
                val resolvedStartTime = if (startTime > 0L) startTime else (earliestTs ?: startedAt)

                if (resolvedStartLat != null && resolvedStartLng != null &&
                    isValidCoordinate(resolvedStartLat, resolvedStartLng)
                ) {
                    updates["startLocation"] = mapOf(
                        "latitude" to resolvedStartLat,
                        "longitude" to resolvedStartLng,
                        "timestamp" to resolvedStartTime
                    )
                    includesStart = true
                }
            }

            var lastKeyTs = 0L
            for (pt in sortedPoints) {
                val keyTs = if (pt.timestamp > lastKeyTs) pt.timestamp else lastKeyTs + 1L
                lastKeyTs = keyTs
                updates["routePoints/$keyTs"] = mapOf(
                    "latitude" to pt.latitude,
                    "longitude" to pt.longitude,
                    "timestamp" to pt.timestamp
                )
            }

            if (isPendingStopForThis) {
                val stoppedAt = prefs.getLong(KEY_PENDING_STOP_AT, System.currentTimeMillis())
                val stopLat = prefs.getString(KEY_PENDING_STOP_LAT, null)?.toDoubleOrNull()
                    ?: sortedPoints.lastOrNull()?.latitude
                val stopLng = prefs.getString(KEY_PENDING_STOP_LNG, null)?.toDoubleOrNull()
                    ?: sortedPoints.lastOrNull()?.longitude
                updates["stoppedAt"] = stoppedAt
                if (stopLat != null && stopLng != null && isValidCoordinate(stopLat, stopLng)) {
                    updates["endLocation"] = mapOf(
                        "latitude" to stopLat,
                        "longitude" to stopLng,
                        "timestamp" to stoppedAt
                    )
                }
            }

            try {
                FirebaseDatabase.getInstance().reference
                    .child(FIREBASE_PATH_ROUTE_HISTORY)
                    .child(userId)
                    .child(sessionId)
                    .updateChildren(updates)
                    .addOnSuccessListener {
                        if (includesStart) {
                            getPrefs(context).edit()
                                .putString(KEY_START_LOC_SYNCED_SESSION_ID, sessionId)
                                .apply()
                        }
                        if (isPendingStopForThis) {
                            clearPendingStopIfMatches(context, sessionId)
                        }
                        Log.d(TAG, "Synced ${sortedPoints.size} queued route point(s) to $userId/$sessionId")
                        if (remaining.decrementAndGet() == 0) {
                            onComplete(allSucceeded)
                        }
                    }
                    .addOnFailureListener { e ->
                        Log.w(TAG, "Failed syncing route group $userId/$sessionId: ${e.message}")
                        synchronized(lock) { allSucceeded = false }
                        if (remaining.decrementAndGet() == 0) {
                            onComplete(allSucceeded)
                        }
                    }
            } catch (e: Exception) {
                Log.e(TAG, "Exception syncing route group $userId/$sessionId: ${e.message}")
                synchronized(lock) { allSucceeded = false }
                if (remaining.decrementAndGet() == 0) {
                    onComplete(allSucceeded)
                }
            }
        }
    }

    private fun updateLocalPointState(
        context: Context,
        userId: String,
        sessionId: String,
        latitude: Double,
        longitude: Double,
        timestamp: Long
    ): Long {
        val prefs = getPrefs(context)
        val activeSession = prefs.getString(KEY_ACTIVE_SESSION_ID, "")
        val startedAt = if (activeSession == sessionId) {
            val saved = prefs.getLong(KEY_STARTED_AT, 0L)
            if (saved > 0L) saved else timestamp
        } else {
            timestamp
        }

        val editor = prefs.edit()
            .putString(KEY_ACTIVE_SESSION_ID, sessionId)
            .putString(KEY_ACTIVE_USER_ID, userId)
            .putLong(KEY_STARTED_AT, startedAt)
            .putString(KEY_LAST_LOC_SESSION_ID, sessionId)
            .putString(KEY_LAST_LAT, latitude.toString())
            .putString(KEY_LAST_LNG, longitude.toString())
            .putLong(KEY_LAST_TIME, timestamp)

        if (prefs.getString(KEY_START_LOC_SESSION_ID, "") != sessionId) {
            editor
                .putString(KEY_START_LOC_SESSION_ID, sessionId)
                .putString(KEY_START_LAT, latitude.toString())
                .putString(KEY_START_LNG, longitude.toString())
                .putLong(KEY_START_TIME, timestamp)
        }
        editor.apply()
        return startedAt
    }

    private fun getSessionStartedAt(context: Context, sessionId: String, fallback: Long): Long {
        val prefs = getPrefs(context)
        if (prefs.getString(KEY_ACTIVE_SESSION_ID, "") == sessionId) {
            val saved = prefs.getLong(KEY_STARTED_AT, 0L)
            if (saved > 0L) return saved
        }
        val parsed = sessionId.removePrefix("sos_").toLongOrNull()
        return if (parsed != null && parsed > 0L) parsed else fallback
    }

    private fun resolveBestEndCoordinate(
        context: Context,
        sessionId: String,
        endLatitude: Double?,
        endLongitude: Double?
    ): Pair<Double, Double>? {
        if (endLatitude != null && endLongitude != null && isValidCoordinate(endLatitude, endLongitude)) {
            return Pair(endLatitude, endLongitude)
        }
        val prefs = getPrefs(context)
        if (prefs.getString(KEY_LAST_LOC_SESSION_ID, "") == sessionId) {
            val lastLat = prefs.getString(KEY_LAST_LAT, null)?.toDoubleOrNull()
            val lastLng = prefs.getString(KEY_LAST_LNG, null)?.toDoubleOrNull()
            if (lastLat != null && lastLng != null && isValidCoordinate(lastLat, lastLng)) {
                return Pair(lastLat, lastLng)
            }
        }
        val cached = OfflineSosManager.getLastCachedLocation(context)
        if (cached != null && isValidCoordinate(cached.latitude, cached.longitude)) {
            return Pair(cached.latitude, cached.longitude)
        }
        return null
    }

    private fun buildStopUpdates(
        context: Context,
        userId: String,
        sessionId: String,
        startedAt: Long,
        stoppedAt: Long,
        endCoord: Pair<Double, Double>?
    ): Map<String, Any> {
        val prefs = getPrefs(context)
        val updates = mutableMapOf<String, Any>(
            "userId" to userId,
            "sessionId" to sessionId,
            "status" to "STOPPED",
            "startedAt" to startedAt,
            "stoppedAt" to stoppedAt
        )

        if (endCoord != null) {
            val endMap = mapOf(
                "latitude" to endCoord.first,
                "longitude" to endCoord.second,
                "timestamp" to stoppedAt
            )
            updates["endLocation"] = endMap

            val lastLat = prefs.getString(KEY_LAST_LAT, null)?.toDoubleOrNull()
            val lastLng = prefs.getString(KEY_LAST_LNG, null)?.toDoubleOrNull()
            val lastSession = prefs.getString(KEY_LAST_LOC_SESSION_ID, "")
            val shouldAppendPoint = lastSession != sessionId ||
                lastLat == null ||
                lastLng == null ||
                distanceBetweenMeters(lastLat, lastLng, endCoord.first, endCoord.second) >= MIN_POINT_DISTANCE_METERS
            if (shouldAppendPoint) {
                updates["routePoints/$stoppedAt"] = endMap
            }
        }

        if (prefs.getString(KEY_START_LOC_SYNCED_SESSION_ID, "") != sessionId &&
            prefs.getString(KEY_START_LOC_SESSION_ID, "") == sessionId
        ) {
            val startLat = prefs.getString(KEY_START_LAT, null)?.toDoubleOrNull()
            val startLng = prefs.getString(KEY_START_LNG, null)?.toDoubleOrNull()
            val startTime = prefs.getLong(KEY_START_TIME, startedAt).let { if (it > 0L) it else startedAt }
            if (startLat != null && startLng != null && isValidCoordinate(startLat, startLng)) {
                updates["startLocation"] = mapOf(
                    "latitude" to startLat,
                    "longitude" to startLng,
                    "timestamp" to startTime
                )
            }
        }

        return updates
    }

    private fun clearPendingStopIfMatches(context: Context, sessionId: String) {
        val prefs = getPrefs(context)
        if (prefs.getString(KEY_PENDING_STOP_SESSION_ID, "") == sessionId) {
            prefs.edit()
                .remove(KEY_PENDING_STOP_USER_ID)
                .remove(KEY_PENDING_STOP_SESSION_ID)
                .remove(KEY_PENDING_STOP_AT)
                .remove(KEY_PENDING_STOP_LAT)
                .remove(KEY_PENDING_STOP_LNG)
                .apply()
        }
    }

    private fun enqueuePointFallback(
        context: Context,
        userId: String,
        sessionId: String,
        latitude: Double,
        longitude: Double,
        timestamp: Long
    ) {
        OfflineLocationQueue.enqueueLocation(
            context,
            OfflineLocationQueue.QueuedLocation(
                latitude = latitude,
                longitude = longitude,
                timestamp = timestamp,
                status = "SOS_ACTIVE",
                sessionId = sessionId,
                senderUserId = userId,
                batteryLevel = BatteryAlertManager.getBatteryLevel(context)
            )
        )
    }
}

package com.example.emergencysoscommunicationapp

import android.content.Context
import android.util.Log
import com.google.firebase.database.FirebaseDatabase
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight local queue for unsynced location updates during network or Firebase downtime.
 * Persists data locally in SharedPreferences using Gson without requiring Room or heavy databases.
 * Guarantees that older locations never overwrite newer state or reactivate a stopped SOS.
 */
object OfflineLocationQueue {

    private const val TAG = "OfflineLocationQueue"
    private const val PREF_NAME = "OFFLINE_LOCATION_QUEUE_PREFS"
    private const val KEY_QUEUED_LOCATIONS = "queued_locations"
    private const val MAX_QUEUE_SIZE = 500
    private val isSyncing = AtomicBoolean(false)

    data class QueuedLocation(
        val latitude: Double,
        val longitude: Double,
        val timestamp: Long,
        val status: String,
        val sessionId: String,
        val senderUserId: String,
        val batteryLevel: Int? = null
    )

    @Synchronized
    fun enqueueLocation(context: Context, location: QueuedLocation) {
        try {
            val list = getQueuedLocations(context).toMutableList()
            list.add(location)

            // Keep only the most recent MAX_QUEUE_SIZE records to prevent unbounded growth
            val trimmedList = if (list.size > MAX_QUEUE_SIZE) {
                list.takeLast(MAX_QUEUE_SIZE)
            } else {
                list
            }

            val json = Gson().toJson(trimmedList)
            context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_QUEUED_LOCATIONS, json)
                .apply()

            Log.d(TAG, "Enqueued location update (queue size: ${trimmedList.size})")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to enqueue location: ${e.message}")
        }
    }

    @Synchronized
    fun getQueuedLocations(context: Context): List<QueuedLocation> {
        return try {
            val json = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .getString(KEY_QUEUED_LOCATIONS, null) ?: return emptyList()
            val type = object : TypeToken<List<QueuedLocation>>() {}.type
            Gson().fromJson(json, type) ?: emptyList()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read queued locations: ${e.message}")
            emptyList()
        }
    }

    @Synchronized
    fun hasQueuedLocations(context: Context): Boolean {
        return getQueuedLocations(context).isNotEmpty()
    }

    @Synchronized
    fun clearQueue(context: Context) {
        try {
            context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_QUEUED_LOCATIONS)
                .apply()
            Log.d(TAG, "Offline location queue cleared")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to clear queue: ${e.message}")
        }
    }

    /**
     * Flushes all queued route points to `sos_route_history/{userId}/{sessionId}/`
     * and updates `sos_locations/{userId}` with the latest state.
     * Enforces safety invariants:
     * 1. Ensures Firebase Anonymous Auth and `/user_owners/{userId}` registration complete before writing.
     * 2. Never reactivates a stopped SOS session just because the device reconnects.
     * 3. Clears the queue only after both route history and live location Firebase writes succeed.
     */
    fun syncQueueToFirebase(
        context: Context,
        onComplete: ((Boolean) -> Unit)? = null
    ) {
        val appContext = context.applicationContext
        if (!NetworkMonitor.isInternetAvailable(appContext)) {
            Log.d(TAG, "Cannot sync offline queue: Internet unavailable")
            onComplete?.invoke(false)
            return
        }

        if (!isSyncing.compareAndSet(false, true)) {
            Log.d(TAG, "Offline queue sync already in progress")
            return
        }

        val queuedList = getQueuedLocations(appContext)
        val hasPendingStop = SosRouteHistoryManager.hasPendingStop(appContext)
        if (queuedList.isEmpty() && !hasPendingStop) {
            isSyncing.set(false)
            onComplete?.invoke(true)
            return
        }

        SosStateManager.ensureFirebaseAuth(appContext) { authUid ->
            if (authUid.isNullOrBlank() || !SosStateManager.isUserOwnershipRegistered(appContext, authUid)) {
                Log.w(TAG, "Deferring offline queue sync: Firebase auth or user_owners registration not ready.")
                isSyncing.set(false)
                onComplete?.invoke(false)
                return@ensureFirebaseAuth
            }

            if (queuedList.isEmpty()) {
                SosRouteHistoryManager.flushPendingStop(appContext) { stopSuccess ->
                    isSyncing.set(false)
                    onComplete?.invoke(stopSuccess)
                }
                return@ensureFirebaseAuth
            }

            // Identify the most recent location record by timestamp
            val latest = queuedList.maxByOrNull { it.timestamp } ?: run {
                isSyncing.set(false)
                onComplete?.invoke(true)
                return@ensureFirebaseAuth
            }

            val isSosCurrentlyActive = SosStateManager.isSosActive(appContext)
            val activeUserId = SosStateManager.getUserId(appContext)
            val targetUserId = if (latest.senderUserId.isNotEmpty()) latest.senderUserId else activeUserId

            // Safety invariant: If SOS has already been stopped, do NOT post SOS_ACTIVE to Firebase
            val resolvedStatus = if (isSosCurrentlyActive) {
                latest.status
            } else {
                "SOS_STOPPED"
            }

            val resolvedSessionId = latest.sessionId.ifBlank {
                SosStateManager.getActiveSessionId(appContext)
            }

            val locationData = mutableMapOf<String, Any>(
                "latitude" to latest.latitude,
                "longitude" to latest.longitude,
                "time" to latest.timestamp,
                "timestamp" to latest.timestamp,
                "status" to resolvedStatus,
                "senderUserId" to targetUserId
            )
            if (resolvedSessionId.isNotBlank()) {
                locationData["sessionId"] = resolvedSessionId
            }
            if (latest.batteryLevel != null) {
                locationData["batteryLevel"] = latest.batteryLevel
                locationData["batteryTimestamp"] = latest.timestamp
            }

            Log.d(TAG, "Attempting to sync ${queuedList.size} queued record(s) to Firebase for $targetUserId (status=$resolvedStatus)")

            SosRouteHistoryManager.syncRouteHistoryFromQueue(appContext, queuedList) { routeSynced ->
                try {
                    FirebaseDatabase.getInstance().reference
                        .child("sos_locations")
                        .child(targetUserId)
                        .updateChildren(locationData)
                        .addOnSuccessListener {
                            if (routeSynced) {
                                Log.d(TAG, "Successfully synced live location and route history to Firebase. Clearing queue.")
                                clearQueue(appContext)
                                isSyncing.set(false)
                                onComplete?.invoke(true)
                            } else {
                                Log.w(TAG, "Live location synced, but route history sync had failures. Keeping queue for retry.")
                                isSyncing.set(false)
                                onComplete?.invoke(false)
                            }
                        }
                        .addOnFailureListener { e ->
                            Log.w(TAG, "Failed to sync queued location to Firebase: ${e.message}. Keeping queue for retry.")
                            isSyncing.set(false)
                            onComplete?.invoke(false)
                        }
                } catch (e: Exception) {
                    Log.e(TAG, "Exception syncing queue to Firebase: ${e.message}")
                    isSyncing.set(false)
                    onComplete?.invoke(false)
                }
            }
        }
    }
}

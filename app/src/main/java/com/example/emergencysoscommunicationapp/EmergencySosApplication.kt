
package com.example.emergencysoscommunicationapp

import android.app.Application
import android.util.Log
import org.osmdroid.config.Configuration

class EmergencySosApplication : Application() {

    override fun onCreate() {
        super.onCreate()

        val sharedPrefs = getSharedPreferences("osmdroid", MODE_PRIVATE)
        val configuration = Configuration.getInstance()

        configuration.userAgentValue =
            "EmergencySOSCommunicationApp/1.0 (com.example.emergencysoscommunicationapp)"

        configuration.load(applicationContext, sharedPrefs)

        // Use the online Firebase project (no local emulator connection).

        // Initialize Firebase Authentication and ownership registration.
        SosStateManager.ensureFirebaseAuth(this) { authUid ->
            if (authUid != null) {
                Log.d("EmergencySosApp", "Firebase auth ready on startup")
            } else {
                Log.w("EmergencySosApp", "Firebase auth unavailable; will retry")
            }
        }

        // Sync pending offline locations.
        try {
            if (NetworkMonitor.isInternetAvailable(this) &&
                OfflineLocationQueue.hasQueuedLocations(this)
            ) {
                OfflineLocationQueue.syncQueueToFirebase(this)
            }
        } catch (e: Exception) {
            Log.e("EmergencySosApp", "Offline queue sync error", e)
        }
    }
}

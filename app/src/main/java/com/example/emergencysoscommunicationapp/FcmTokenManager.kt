package com.example.emergencysoscommunicationapp

import android.content.Context
import android.provider.Settings
import android.util.Log
import com.google.firebase.database.FirebaseDatabase
import com.google.firebase.messaging.FirebaseMessaging
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.util.Collections
import java.util.concurrent.Executors

object FcmTokenManager {

    private const val TAG = "SOS_FIREBASE"
    private const val PAIRING_CODE_VALIDITY_MS = 10 * 60 * 1000L // 10 minutes
    private const val PAIRING_CHARSET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    private const val PREFS_NOTIFIED = "SOS_WORKER_NOTIFIED_PREFS"
    private const val KEY_LAST_NOTIFIED_SESSION = "last_notified_session_id"

    private val networkExecutor = Executors.newCachedThreadPool()
    private val inFlightOrNotifiedSessions = Collections.synchronizedSet(HashSet<String>())

    fun getDeviceId(context: Context): String {
        return Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
            ?: "device_${System.currentTimeMillis()}"
    }

    fun getGuardianKey(guardianUserId: String, deviceId: String): String {
        return "${guardianUserId}_${deviceId}".replace(Regex("[.#$\\[\\]/\\s]"), "_")
    }

    fun registerDeviceToken(
        context: Context,
        userId: String = SosStateManager.getUserId(context),
        role: String = SosStateManager.getDeviceRole(context)
    ) {
        val appContext = context.applicationContext
        val deviceId = getDeviceId(appContext)
        val resolvedUserId = userId.trim().ifBlank { SosStateManager.getUserId(appContext) }
        val resolvedRole = if (role.equals(SosStateManager.ROLE_GUARDIAN, ignoreCase = true)) {
            SosStateManager.ROLE_GUARDIAN
        } else {
            SosStateManager.ROLE_VICTIM
        }

        SosStateManager.ensureFirebaseAuth(appContext) { authUid ->
            if (authUid.isNullOrBlank()) {
                Log.w(TAG, "Cannot register FCM token: Firebase auth unavailable")
                return@ensureFirebaseAuth
            }
            FirebaseMessaging.getInstance().token
                .addOnSuccessListener { token ->
                    if (token.isNullOrBlank()) {
                        Log.e(TAG, "Retrieved empty FCM token for device $deviceId")
                        return@addOnSuccessListener
                    }
                    Log.d(TAG, "FCM token retrieved for $resolvedUserId ($resolvedRole, device=$deviceId)")

                    val deviceData = mapOf<String, Any>(
                        "token" to token,
                        "role" to resolvedRole,
                        "deviceId" to deviceId,
                        "userId" to resolvedUserId,
                        "ownerAuthUid" to authUid,
                        "lastUpdated" to System.currentTimeMillis()
                    )

                    FirebaseDatabase.getInstance().reference
                        .child("users")
                        .child(resolvedUserId)
                        .child("devices")
                        .child(deviceId)
                        .setValue(deviceData)
                        .addOnSuccessListener {
                            Log.d(TAG, "FCM token registered under users/$resolvedUserId/devices/$deviceId (role=$resolvedRole)")
                        }
                        .addOnFailureListener { e ->
                            Log.e(TAG, "Failed to register FCM token under users/$resolvedUserId/devices/$deviceId: ${e.message}", e)
                        }
                }
                .addOnFailureListener { e ->
                    Log.e(TAG, "Failed to retrieve FCM token: ${e.message}", e)
                }
        }
    }

    /**
     * Generates a temporary 6-character pairing code for the victim and stores it under
     * `/pairing_codes/{victimUserId}` (readable only by the victim's authenticated UID and Worker).
     */
    fun generatePairingCode(
        context: Context,
        onResult: (Boolean, String, String?) -> Unit
    ) {
        val appContext = context.applicationContext
        val victimUserId = SosStateManager.getUserId(appContext)
        val random = SecureRandom()
        val code = buildString(6) {
            repeat(6) {
                append(PAIRING_CHARSET[random.nextInt(PAIRING_CHARSET.length)])
            }
        }
        val expiresAt = System.currentTimeMillis() + PAIRING_CODE_VALIDITY_MS

        SosStateManager.ensureFirebaseAuth(appContext) { authUid ->
            if (authUid.isNullOrBlank()) {
                onResult(false, "Firebase authentication unavailable. Check internet connection.", null)
                return@ensureFirebaseAuth
            }

            val payload = mapOf<String, Any>(
                "code" to code,
                "expiresAt" to expiresAt,
                "ownerAuthUid" to authUid,
                "createdAt" to System.currentTimeMillis()
            )

            FirebaseDatabase.getInstance().reference
                .child("pairing_codes")
                .child(victimUserId)
                .setValue(payload)
                .addOnSuccessListener {
                    Log.d(TAG, "Generated temporary pairing code for $victimUserId (expiresAt=$expiresAt)")
                    onResult(true, "Pairing code active for 10 minutes", code)
                }
                .addOnFailureListener { e ->
                    Log.e(TAG, "Failed to save pairing code: ${e.message}", e)
                    onResult(false, "Failed to generate pairing code: ${e.message}", null)
                }
        }
    }

    /**
     * Calls the Cloudflare Worker `POST /guardian/link` endpoint with a verified Firebase ID token
     * to validate the victim's pairing code and authorize this guardian device.
     */
    fun linkGuardianWithPairingCode(
        context: Context,
        victimUserId: String,
        pairingCode: String,
        guardianUserId: String = SosStateManager.getUserId(context),
        onResult: (Boolean, String) -> Unit
    ) {
        val appContext = context.applicationContext
        val cleanVictimId = victimUserId.trim().replace(Regex("[.#$\\[\\]/\\s]"), "_")
        val cleanCode = pairingCode.trim().uppercase()
        val cleanGuardianId = guardianUserId.trim().ifBlank { SosStateManager.getUserId(appContext) }

        if (cleanVictimId.isBlank()) {
            onResult(false, "Victim User ID is required.")
            return
        }
        if (cleanCode.length < 4) {
            onResult(false, "Enter the 6-character pairing code from the Victim phone.")
            return
        }
        if (cleanVictimId.equals(cleanGuardianId, ignoreCase = true)) {
            onResult(false, "Victim User ID cannot match this device's User ID.")
            return
        }

        val deviceId = getDeviceId(appContext)

        FirebaseMessaging.getInstance().token
            .addOnSuccessListener { token ->
                if (token.isNullOrBlank()) {
                    onResult(false, "FCM token unavailable on this device.")
                    return@addOnSuccessListener
                }

                val payload = JSONObject().apply {
                    put("victimUserId", cleanVictimId)
                    put("pairingCode", cleanCode)
                    put("guardianUserId", cleanGuardianId)
                    put("deviceId", deviceId)
                    put("token", token)
                }

                postToWorker(appContext, "/guardian/link", payload) { ok, json, errorMsg ->
                    if (ok) {
                        val msg = json?.optString("message")?.takeIf { it.isNotBlank() }
                            ?: "Linked as Guardian for $cleanVictimId"
                        Log.d(TAG, "Worker guardian pairing succeeded for $cleanVictimId")
                        onResult(true, msg)
                    } else {
                        Log.e(TAG, "Worker guardian pairing failed: $errorMsg")
                        onResult(false, errorMsg ?: "Pairing failed.")
                    }
                }
            }
            .addOnFailureListener { e ->
                Log.e(TAG, "Failed to retrieve FCM token for pairing: ${e.message}", e)
                onResult(false, "FCM token error: ${e.message}")
            }
    }

    /**
     * Triggers `POST /sos/notify` on the Cloudflare Worker once per SOS session
     * so linked guardians receive a high-priority FCM alert without waiting on Cloud Functions.
     */
    fun notifyGuardiansSosActive(
        context: Context,
        victimUserId: String,
        sessionId: String
    ) {
        val appContext = context.applicationContext
        if (victimUserId.isBlank() || sessionId.isBlank()) return
        if (!SosStateManager.isSosActive(appContext)) return
        if (!NetworkMonitor.isInternetAvailable(appContext)) return

        val lastNotified = appContext.getSharedPreferences(PREFS_NOTIFIED, Context.MODE_PRIVATE)
            .getString(KEY_LAST_NOTIFIED_SESSION, "")
        if (lastNotified == sessionId) return
        if (!inFlightOrNotifiedSessions.add(sessionId)) return

        val payload = JSONObject().apply {
            put("victimUserId", victimUserId)
            put("sessionId", sessionId)
            put("timestamp", System.currentTimeMillis())
        }

        Log.d(TAG, "Dispatching /sos/notify to Worker for victim=$victimUserId, session=$sessionId")
        postToWorker(appContext, "/sos/notify", payload) { ok, json, errorMsg ->
            val isPartial = json?.optBoolean("partial", false) == true
            val successCount = json?.optInt("successCount", 0) ?: 0
            val failureCount = json?.optInt("failureCount", 0) ?: 0
            if (ok && !isPartial) {
                appContext.getSharedPreferences(PREFS_NOTIFIED, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_LAST_NOTIFIED_SESSION, sessionId)
                    .apply()
                Log.d(TAG, "Worker SOS FCM notify completed for $victimUserId/$sessionId (sent=$successCount, failed=$failureCount)")
            } else {
                // Allow retry on next online location update if partial or transient failure
                inFlightOrNotifiedSessions.remove(sessionId)
                Log.w(TAG, "Worker SOS FCM notify incomplete for $victimUserId/$sessionId (partial=$isPartial, sent=$successCount, failed=$failureCount): $errorMsg")
            }
        }
    }

    /**
     * Notifies linked guardians that an emergency audio recording is ready for playback.
     * Deduplicated per `(sessionId)_audio` so each session's recording notifies at most once.
     */
    fun notifyGuardiansAudioReady(
        context: Context,
        victimUserId: String,
        sessionId: String
    ) {
        val appContext = context.applicationContext
        if (victimUserId.isBlank() || sessionId.isBlank()) return
        if (!NetworkMonitor.isInternetAvailable(appContext)) return

        val audioKey = "${sessionId}_audio"
        if (!inFlightOrNotifiedSessions.add(audioKey)) return

        val payload = JSONObject().apply {
            put("victimUserId", victimUserId)
            put("sessionId", sessionId)
            put("eventType", "audio_ready")
            put("timestamp", System.currentTimeMillis())
        }

        Log.d(TAG, "Dispatching /sos/notify (audio_ready) for victim=$victimUserId, session=$sessionId")
        postToWorker(appContext, "/sos/notify", payload) { ok, _, errorMsg ->
            if (!ok) {
                inFlightOrNotifiedSessions.remove(audioKey)
                Log.w(TAG, "Worker audio_ready notify failed for $victimUserId/$sessionId: $errorMsg")
            }
        }
    }

    /**
     * Refreshes an already-authorized guardian device's FCM token under
     * `guardians/{victimUserId}/{guardianUserId}_{deviceId}`.
     */
    fun linkGuardianToken(
        context: Context,
        victimUserId: String,
        guardianUserId: String = SosStateManager.getUserId(context),
        onResult: ((Boolean, String) -> Unit)? = null
    ) {
        val appContext = context.applicationContext
        val cleanVictimId = victimUserId.trim().replace(Regex("[.#$\\[\\]/\\s]"), "_")
        val cleanGuardianId = guardianUserId.trim().ifBlank { SosStateManager.getUserId(appContext) }

        if (cleanVictimId.isBlank() || cleanVictimId.equals(cleanGuardianId, ignoreCase = true)) {
            onResult?.invoke(false, "Invalid Victim User ID.")
            return
        }

        val deviceId = getDeviceId(appContext)
        val guardianKey = getGuardianKey(cleanGuardianId, deviceId)

        SosStateManager.ensureFirebaseAuth(appContext) { authUid ->
            if (authUid.isNullOrBlank()) {
                onResult?.invoke(false, "Firebase auth unavailable.")
                return@ensureFirebaseAuth
            }
            FirebaseMessaging.getInstance().token
                .addOnSuccessListener { token ->
                    if (token.isNullOrBlank()) {
                        onResult?.invoke(false, "FCM token unavailable.")
                        return@addOnSuccessListener
                    }

                    val guardianData = mapOf<String, Any>(
                        "guardianUserId" to cleanGuardianId,
                        "victimUserId" to cleanVictimId,
                        "deviceId" to deviceId,
                        "token" to token,
                        "ownerAuthUid" to authUid,
                        "linkedAt" to System.currentTimeMillis()
                    )

                    FirebaseDatabase.getInstance().reference
                        .child("guardians")
                        .child(cleanVictimId)
                        .child(guardianKey)
                        .setValue(guardianData)
                        .addOnSuccessListener {
                            Log.d(TAG, "Guardian token refreshed under guardians/$cleanVictimId/$guardianKey")
                            onResult?.invoke(true, "Linked as Guardian for $cleanVictimId")
                        }
                        .addOnFailureListener { e ->
                            Log.w(TAG, "Guardian token refresh rejected (pair with code in Settings): ${e.message}")
                            onResult?.invoke(false, "Pair with victim's code in Settings: ${e.message}")
                        }
                }
                .addOnFailureListener { e ->
                    Log.e(TAG, "Failed to retrieve FCM token for guardian refresh: ${e.message}", e)
                    onResult?.invoke(false, "FCM token error: ${e.message}")
                }
        }
    }

    /**
     * Calls the Cloudflare Worker `POST /guardian/revoke` endpoint so both
     * `/guardians/{victimUserId}/{guardianKey}` and `/authorized_guardians/{victimUserId}/{authUid}`
     * are removed, immediately blocking future Firebase reads.
     */
    fun unlinkGuardianToken(
        context: Context,
        victimUserId: String,
        guardianUserId: String = SosStateManager.getUserId(context),
        onResult: ((Boolean) -> Unit)? = null
    ) {
        val appContext = context.applicationContext
        val cleanVictimId = victimUserId.trim().replace(Regex("[.#$\\[\\]/\\s]"), "_")
        val cleanGuardianId = guardianUserId.trim().ifBlank { SosStateManager.getUserId(appContext) }
        if (cleanVictimId.isBlank() || cleanGuardianId.isBlank()) {
            onResult?.invoke(true)
            return
        }

        val payload = JSONObject().apply {
            put("victimUserId", cleanVictimId)
            put("guardianUserId", cleanGuardianId)
            put("deviceId", getDeviceId(appContext))
        }

        postToWorker(appContext, "/guardian/revoke", payload) { ok, _, errorMsg ->
            if (ok) {
                Log.d(TAG, "Worker guardian revocation succeeded for $cleanVictimId")
                onResult?.invoke(true)
            } else {
                Log.w(TAG, "Worker guardian revocation failed: $errorMsg")
                onResult?.invoke(false)
            }
        }
    }

    private fun postToWorker(
        context: Context,
        path: String,
        body: JSONObject,
        onComplete: (Boolean, JSONObject?, String?) -> Unit
    ) {
        val baseUrl = BuildConfig.SOS_WORKER_BASE_URL.trim().trimEnd('/')
        if (baseUrl.isBlank() || !baseUrl.startsWith("https://")) {
            onComplete(false, null, "Worker URL not configured. Set SOS_WORKER_BASE_URL in local.properties.")
            return
        }

        SosStateManager.getFirebaseIdToken(context, forceRefresh = false) { idToken ->
            if (idToken.isNullOrBlank()) {
                onComplete(false, null, "Firebase authentication failed. Check internet connection.")
                return@getFirebaseIdToken
            }

            networkExecutor.execute {
                var conn: HttpURLConnection? = null
                try {
                    val url = URL("$baseUrl$path")
                    conn = (url.openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        connectTimeout = 15_000
                        readTimeout = 15_000
                        doOutput = true
                        setRequestProperty("Authorization", "Bearer $idToken")
                        setRequestProperty("Content-Type", "application/json")
                    }

                    OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                        writer.write(body.toString())
                        writer.flush()
                    }

                    val statusCode = conn.responseCode
                    val stream = if (statusCode in 200..299) conn.inputStream else conn.errorStream
                    val responseText = stream?.let {
                        BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { r -> r.readText() }
                    }.orEmpty()

                    val json = try {
                        if (responseText.isNotBlank()) JSONObject(responseText) else null
                    } catch (_: Exception) {
                        null
                    }

                    val isSuccess = statusCode in 200..299 && (json?.optBoolean("success", true) ?: true)
                    if (isSuccess) {
                        onComplete(true, json, null)
                    } else {
                        val errMsg = json?.optString("message")?.takeIf { it.isNotBlank() }
                            ?: "Server error (HTTP $statusCode)"
                        onComplete(false, json, errMsg)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Worker HTTP call $path failed: ${e.message}", e)
                    onComplete(false, null, "Network error: ${e.localizedMessage ?: "Unable to reach server"}")
                } finally {
                    conn?.disconnect()
                }
            }
        }
    }
}

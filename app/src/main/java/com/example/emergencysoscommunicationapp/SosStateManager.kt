package com.example.emergencysoscommunicationapp

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.telephony.SmsManager
import android.util.Log
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.database.FirebaseDatabase
import java.util.UUID

/**
 * Centralized SOS State and Configuration Manager.
 * Ensures consistent SOS active state, session IDs, and user ID management
 * across all screens (HomeActivity, LocationActivity, Services, and Receivers).
 */
object SosStateManager {

    const val PREFS_SOS_STATE = "SOS_STATE_PREFS"
    const val KEY_IS_SOS_ACTIVE = "is_sos_active"
    const val KEY_SESSION_ID = "active_session_id"
    const val KEY_USER_ID = "active_user_id"
    const val KEY_DEVICE_ROLE = "device_role"
    const val KEY_LINKED_VICTIM_ID = "linked_victim_user_id"
    const val KEY_OWNER_SYNCED_KEY = "owner_synced_user_uid"
    const val ROLE_VICTIM = "victim"
    const val ROLE_GUARDIAN = "guardian"
    const val DEFAULT_USER_ID = "user_1"

    private fun getPrefs(context: Context): SharedPreferences {
        return context.getSharedPreferences(PREFS_SOS_STATE, Context.MODE_PRIVATE)
    }

    fun isSosActive(context: Context): Boolean {
        return getPrefs(context).getBoolean(KEY_IS_SOS_ACTIVE, false)
    }

    fun getActiveSessionId(context: Context): String {
        return getPrefs(context).getString(KEY_SESSION_ID, "") ?: ""
    }

    fun getUserId(context: Context): String {
        val prefs = getPrefs(context)
        val existing = prefs.getString(KEY_USER_ID, null)?.trim()
        if (!existing.isNullOrEmpty() && existing != DEFAULT_USER_ID) {
            return existing
        }
        val generated = "user_${UUID.randomUUID().toString().replace("-", "").take(8)}"
        prefs.edit().putString(KEY_USER_ID, generated).apply()
        return generated
    }

    fun setCustomUserId(context: Context, userId: String) {
        val sanitized = userId.trim().replace(Regex("[.#$\\[\\]/\\s]"), "_")
        if (sanitized.isNotEmpty()) {
            getPrefs(context).edit().putString(KEY_USER_ID, sanitized).apply()
        }
    }

    fun getDeviceRole(context: Context): String {
        val role = getPrefs(context).getString(KEY_DEVICE_ROLE, ROLE_VICTIM) ?: ROLE_VICTIM
        return if (role == ROLE_GUARDIAN) ROLE_GUARDIAN else ROLE_VICTIM
    }

    fun setDeviceRole(context: Context, role: String) {
        val normalized = if (role.equals(ROLE_GUARDIAN, ignoreCase = true)) ROLE_GUARDIAN else ROLE_VICTIM
        getPrefs(context).edit().putString(KEY_DEVICE_ROLE, normalized).apply()
    }

    fun getLinkedVictimId(context: Context): String {
        return getPrefs(context).getString(KEY_LINKED_VICTIM_ID, "")?.trim() ?: ""
    }

    fun setLinkedVictimId(context: Context, victimUserId: String) {
        val sanitized = victimUserId.trim().replace(Regex("[.#$\\[\\]/\\s]"), "_")
        getPrefs(context).edit().putString(KEY_LINKED_VICTIM_ID, sanitized).apply()
    }

    fun ensureFirebaseAuth(context: Context? = null, onReady: ((String?) -> Unit)? = null) {
        try {
            val auth = FirebaseAuth.getInstance()
            val current = auth.currentUser
            if (current != null) {
                if (context != null) {
                    registerUserOwnership(context, current.uid) {
                        onReady?.invoke(current.uid)
                    }
                } else {
                    onReady?.invoke(current.uid)
                }
                return
            }
            auth.signInAnonymously()
                .addOnSuccessListener { result ->
                    val uid = result.user?.uid
                    Log.d("SosStateManager", "Firebase anonymous auth succeeded: uid=$uid")
                    if (context != null && !uid.isNullOrBlank()) {
                        registerUserOwnership(context, uid) {
                            onReady?.invoke(uid)
                        }
                    } else {
                        onReady?.invoke(uid)
                    }
                }
                .addOnFailureListener { e ->
                    Log.e("SosStateManager", "Firebase anonymous auth failed: ${e.message}", e)
                    onReady?.invoke(null)
                }
        } catch (e: Exception) {
            Log.e("SosStateManager", "Exception in ensureFirebaseAuth: ${e.message}", e)
            onReady?.invoke(null)
        }
    }

    fun isUserOwnershipRegistered(context: Context, authUid: String): Boolean {
        if (authUid.isBlank()) return false
        val appContext = context.applicationContext
        val userId = getUserId(appContext)
        return getPrefs(appContext).getString(KEY_OWNER_SYNCED_KEY, null) == "${userId}_$authUid"
    }

    fun getFirebaseIdToken(
        context: Context,
        forceRefresh: Boolean = false,
        onResult: (String?) -> Unit
    ) {
        ensureFirebaseAuth(context) { authUid ->
            if (authUid.isNullOrBlank()) {
                onResult(null)
                return@ensureFirebaseAuth
            }
            try {
                val user = FirebaseAuth.getInstance().currentUser
                if (user == null) {
                    onResult(null)
                    return@ensureFirebaseAuth
                }
                user.getIdToken(forceRefresh)
                    .addOnSuccessListener { result ->
                        onResult(result.token)
                    }
                    .addOnFailureListener { e ->
                        Log.w("SosStateManager", "Failed to get Firebase ID token: ${e.message}")
                        onResult(null)
                    }
            } catch (e: Exception) {
                Log.e("SosStateManager", "Exception getting Firebase ID token: ${e.message}", e)
                onResult(null)
            }
        }
    }

    private fun registerUserOwnership(context: Context, authUid: String, onDone: () -> Unit) {
        val appContext = context.applicationContext
        val userId = getUserId(appContext)
        val syncPair = "${userId}_$authUid"
        if (getPrefs(appContext).getString(KEY_OWNER_SYNCED_KEY, null) == syncPair) {
            onDone()
            return
        }
        try {
            FirebaseDatabase.getInstance().reference
                .child("user_owners")
                .child(userId)
                .setValue(authUid)
                .addOnSuccessListener {
                    getPrefs(appContext).edit().putString(KEY_OWNER_SYNCED_KEY, syncPair).apply()
                    Log.d("SosStateManager", "Registered user_owners/$userId for authUid=$authUid")
                    onDone()
                }
                .addOnFailureListener { e ->
                    Log.w("SosStateManager", "Failed to register user_owners/$userId: ${e.message}")
                    onDone()
                }
        } catch (e: Exception) {
            Log.w("SosStateManager", "Exception registering user_owners/$userId: ${e.message}")
            onDone()
        }
    }

    fun setSosActive(context: Context, sessionId: String, userId: String = DEFAULT_USER_ID) {
        getPrefs(context).edit()
            .putBoolean(KEY_IS_SOS_ACTIVE, true)
            .putString(KEY_SESSION_ID, sessionId)
            .putString(KEY_USER_ID, userId)
            .apply()
    }

    fun setSosInactive(context: Context) {
        getPrefs(context).edit()
            .putBoolean(KEY_IS_SOS_ACTIVE, false)
            .remove(KEY_SESSION_ID)
            .apply()
    }

    fun updateFirebaseStatus(status: String, userId: String = DEFAULT_USER_ID, context: Context? = null) {
        try {
            val database = FirebaseDatabase.getInstance().reference
            database.child("sos_locations")
                .child(userId)
                .child("status")
                .setValue(status)
                .addOnSuccessListener {
                    Log.d("SosStateManager", "Firebase status updated to $status for user $userId")
                }
                .addOnFailureListener { e ->
                    Log.e("SosStateManager", "Failed to update Firebase status: ${e.message}")
                    if (context != null) {
                        val cached = OfflineSosManager.getLastCachedLocation(context)
                        OfflineLocationQueue.enqueueLocation(
                            context,
                            OfflineLocationQueue.QueuedLocation(
                                latitude = cached?.latitude ?: 0.0,
                                longitude = cached?.longitude ?: 0.0,
                                timestamp = System.currentTimeMillis(),
                                status = status,
                                sessionId = "",
                                senderUserId = userId
                            )
                        )
                    }
                }
        } catch (e: Exception) {
            Log.e("SosStateManager", "Exception updating Firebase status: ${e.message}")
            if (context != null) {
                val cached = OfflineSosManager.getLastCachedLocation(context)
                OfflineLocationQueue.enqueueLocation(
                    context,
                    OfflineLocationQueue.QueuedLocation(
                        latitude = cached?.latitude ?: 0.0,
                        longitude = cached?.longitude ?: 0.0,
                        timestamp = System.currentTimeMillis(),
                        status = status,
                        sessionId = "",
                        senderUserId = userId
                    )
                )
            }
        }
    }

    const val ACTION_SOS_STOPPED = "com.example.emergencysoscommunicationapp.ACTION_SOS_STOPPED"

    fun startSosService(context: Context, sessionId: String, userId: String = DEFAULT_USER_ID) {
        val intent = android.content.Intent(context, SosTrackingService::class.java).apply {
            action = SosTrackingService.ACTION_START_SOS
            putExtra("sessionId", sessionId)
            putExtra("userId", userId)
        }
        try {
            androidx.core.content.ContextCompat.startForegroundService(context, intent)
            Log.d("SosStateManager", "startSosService initiated for $userId, session $sessionId")
        } catch (e: Exception) {
            Log.e("SosStateManager", "Failed to start SosTrackingService: ${e.message}")
        }
    }

    fun stopSosService(context: Context) {
        val intent = android.content.Intent(context, SosTrackingService::class.java).apply {
            action = SosTrackingService.ACTION_STOP_SOS
        }
        try {
            context.startService(intent)
            Log.d("SosStateManager", "stopSosService initiated")
        } catch (e: Exception) {
            Log.e("SosStateManager", "Failed to stop SosTrackingService: ${e.message}")
        }
    }

    fun getSmsManager(context: Context): SmsManager? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(SmsManager::class.java)
                    ?: @Suppress("DEPRECATION") SmsManager.getDefault()
            } else {
                @Suppress("DEPRECATION")
                SmsManager.getDefault()
            }
        } catch (e: Exception) {
            Log.e("SosStateManager", "Unable to obtain SmsManager: ${e.message}", e)
            null
        }
    }

    /**
     * Normalizes a phone number for deduplication and filters out blank/invalid entries.
     */
    fun normalizePhoneNumber(phone: String): String {
        return phone.replace(Regex("[^0-9+]"), "")
    }

    fun filterValidUniqueContacts(contacts: List<Contact>): List<Contact> {
        return contacts
            .filter { contact ->
                val normalized = normalizePhoneNumber(contact.phone)
                val digitCount = normalized.count { it.isDigit() }
                digitCount >= 7
            }
            .distinctBy { normalizePhoneNumber(it.phone) }
    }

    /**
     * Safely divides and sends an SMS message.
     * Guards against `SecurityException: getGroupIdLevel1` thrown by SmsManager.divideMessage()
     * or sendMultipartTextMessage() on some Android 10-15 OEM/dual-SIM devices without READ_PHONE_STATE.
     */
    fun sendSmsSafely(smsManager: SmsManager, phoneNumber: String, message: String) {
        val parts: ArrayList<String> = try {
            smsManager.divideMessage(message)
        } catch (se: SecurityException) {
            Log.w("SosStateManager", "divideMessage threw SecurityException (${se.message}); using fallback splitter.")
            splitSmsFallback(message)
        } catch (e: Exception) {
            Log.w("SosStateManager", "divideMessage failed (${e.message}); using fallback splitter.")
            splitSmsFallback(message)
        }

        if (parts.size <= 1) {
            smsManager.sendTextMessage(phoneNumber, null, parts.firstOrNull() ?: message, null, null)
            return
        }

        try {
            smsManager.sendMultipartTextMessage(phoneNumber, null, parts, null, null)
        } catch (se: SecurityException) {
            Log.w("SosStateManager", "sendMultipartTextMessage threw SecurityException (${se.message}); sending sequentially.")
            for (part in parts) {
                smsManager.sendTextMessage(phoneNumber, null, part, null, null)
            }
        }
    }

    // Explicit GSM 03.38 basic 7-bit character set
    private val GSM_BASIC_CHARS: Set<Char> = (
        "@£\$¥èéùìòÇ\nØø\rÅåΔ_ΦΓΛΩΠΨΣΘΞÆæßÉ " +
            "!\"#¤%&'()*+,-./0123456789:;<=>?¡" +
            "ABCDEFGHIJKLMNOPQRSTUVWXYZÄÖÑÜ§¿" +
            "abcdefghijklmnopqrstuvwxyzäöñüà"
        ).toSet()

    // Explicit GSM 03.38 extension table (each character costs 2 septets: ESC + code)
    private val GSM_EXT_CHARS: Set<Char> = setOf('\u000C', '^', '{', '}', '\\', '[', '~', ']', '|', '€')

    internal fun isGsm7Char(c: Char): Boolean = c in GSM_BASIC_CHARS || c in GSM_EXT_CHARS

    internal fun gsm7SeptetCost(c: Char): Int = if (c in GSM_EXT_CHARS) 2 else 1

    internal fun splitSmsFallback(message: String): ArrayList<String> {
        if (message.isEmpty()) return arrayListOf("")

        val isGsm7 = message.all { isGsm7Char(it) }
        if (isGsm7) {
            val totalSeptets = message.sumOf { gsm7SeptetCost(it) }
            if (totalSeptets <= 160) return arrayListOf(message)

            val parts = ArrayList<String>()
            val current = StringBuilder()
            var septets = 0
            for (c in message) {
                val cost = gsm7SeptetCost(c)
                if (septets + cost > 153 && current.isNotEmpty()) {
                    parts.add(current.toString())
                    current.setLength(0)
                    septets = 0
                }
                current.append(c)
                septets += cost
            }
            if (current.isNotEmpty()) parts.add(current.toString())
            return parts
        }

        // Unicode (UTF-16): 70 code units single, 67 multipart, never splitting surrogate pairs
        if (message.length <= 70) return arrayListOf(message)

        val parts = ArrayList<String>()
        var index = 0
        while (index < message.length) {
            var end = (index + 67).coerceAtMost(message.length)
            if (end < message.length && end > index && Character.isHighSurrogate(message[end - 1])) {
                end -= 1
            }
            if (end == index) {
                end = (index + 2).coerceAtMost(message.length)
            }
            parts.add(message.substring(index, end))
            index = end
        }
        return parts
    }
}

package com.example.emergencysoscommunicationapp

import android.content.Context
import android.content.Intent
import android.util.Log
import com.google.firebase.database.FirebaseDatabase
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Manages the automatic, secure delivery of emergency audio recordings to guardians via the
 * authenticated Cloudflare Worker (D1 storage) and publishes delivery metadata to Firebase Realtime Database.
 * Handles offline pending queues, upload retry, and duplicate prevention.
 */
object AudioDeliveryManager {

    private const val TAG = "AudioDeliveryManager"
    const val ACTION_DELIVERY_STATE_CHANGED = "com.example.emergencysoscommunicationapp.ACTION_DELIVERY_STATE_CHANGED"

    enum class DeliveryState {
        IDLE,
        RECORDING,
        UPLOADING,
        SENT,
        PENDING,
        FAILED
    }

    private val PREFS_DELIVERY = "SOS_AUDIO_DELIVERY_PREFS"
    private val KEY_LAST_STATUS = "last_delivery_status"
    private val KEY_LAST_MESSAGE = "last_delivery_message"
    private val KEY_PENDING_FILE_PATH = "pending_file_path"
    private val KEY_PENDING_SESSION_ID = "pending_session_id"
    private val KEY_LAST_SENT_URL = "last_sent_url"

    @Volatile
    var currentState: DeliveryState = DeliveryState.IDLE
        private set

    @Volatile
    var lastStatusMessage: String = ""
        private set

    @Volatile
    var lastSentDownloadUrl: String? = null
        private set

    private val isUploading = AtomicBoolean(false)
    private val uploadedFiles = Collections.synchronizedSet(HashSet<String>())
    private val uploadExecutor = Executors.newCachedThreadPool()

    internal const val MAX_UPLOAD_BYTES = 1_500_000L

    internal data class UploadResult(
        val success: Boolean,
        val storagePath: String = "",
        val downloadUrl: String = "",
        val errorMessage: String? = null
    )

    fun init(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_DELIVERY, Context.MODE_PRIVATE)
        val savedStatus = prefs.getString(KEY_LAST_STATUS, DeliveryState.IDLE.name) ?: DeliveryState.IDLE.name
        currentState = try {
            DeliveryState.valueOf(savedStatus)
        } catch (e: Exception) {
            DeliveryState.IDLE
        }
        lastStatusMessage = prefs.getString(KEY_LAST_MESSAGE, "") ?: ""
        lastSentDownloadUrl = prefs.getString(KEY_LAST_SENT_URL, null)
    }

    fun setRecordingState(context: Context) {
        updateState(context, DeliveryState.RECORDING, "🎙️ Recording audio (up to 20s)...")
    }

    internal fun validateRecordingFile(file: File): Boolean {
        return file.exists() && file.isFile && file.length() > 0L
    }

    internal fun isAlreadyUploaded(filename: String): Boolean {
        return uploadedFiles.contains(filename)
    }

    /**
     * Called when a recording has been finalized.
     * Attempts immediate upload if online, or queues locally as PENDING if offline.
     */
    fun deliverRecording(context: Context, file: File, sessionId: String) {
        if (!validateRecordingFile(file)) {
            Log.w(TAG, "Cannot deliver empty or non-existent recording file: ${file.name}")
            updateState(context, DeliveryState.FAILED, "Recording file empty or corrupted.")
            return
        }

        if (isAlreadyUploaded(file.name)) {
            Log.d(TAG, "File ${file.name} was already uploaded. Skipping duplicate delivery.")
            return
        }

        val appContext = context.applicationContext
        val userId = SosStateManager.getUserId(appContext)

        // Save pending file info to disk so it survives app restarts
        savePendingFile(appContext, file.absolutePath, sessionId)

        if (!NetworkMonitor.isInternetAvailable(appContext)) {
            Log.w(TAG, "Device is offline. Queuing emergency audio recording as PENDING.")
            updateState(appContext, DeliveryState.PENDING, "⚠️ Audio saved locally (Offline • Pending upload)")
            return
        }

        uploadAudioFile(appContext, file, sessionId, userId)
    }

    internal fun buildAudioUploadUrl(baseUrl: String, userId: String, sessionId: String, filename: String): String {
        val cleanBase = baseUrl.trim().trimEnd('/')
        return "$cleanBase/audio/upload" +
            "?victimUserId=${URLEncoder.encode(userId, "UTF-8")}" +
            "&sessionId=${URLEncoder.encode(sessionId, "UTF-8")}" +
            "&filename=${URLEncoder.encode(filename, "UTF-8")}"
    }

    internal fun buildAudioDownloadUrl(baseUrl: String, userId: String, sessionId: String, filename: String): String {
        val cleanBase = baseUrl.trim().trimEnd('/')
        return "$cleanBase/audio/download" +
            "?victimUserId=${URLEncoder.encode(userId, "UTF-8")}" +
            "&sessionId=${URLEncoder.encode(sessionId, "UTF-8")}" +
            "&filename=${URLEncoder.encode(filename, "UTF-8")}"
    }

    private fun extractJsonStringField(json: String, key: String): String? {
        val pattern = Regex(""""${Regex.escape(key)}"\s*:\s*"((?:\\.|[^"\\])*)"""")
        return pattern.find(json)?.groupValues?.getOrNull(1)
            ?.replace("\\\"", "\"")
            ?.replace("\\\\", "\\")
            ?.takeIf { it.isNotBlank() }
    }

    private fun extractJsonBooleanField(json: String, key: String): Boolean {
        val pattern = Regex(""""${Regex.escape(key)}"\s*:\s*(true|false)""")
        return pattern.find(json)?.groupValues?.getOrNull(1) == "true"
    }

    internal fun parseUploadResponse(
        responseCode: Int,
        responseBody: String,
        defaultStoragePath: String,
        defaultDownloadUrl: String
    ): UploadResult {
        val ok = responseCode in 200..299 && extractJsonBooleanField(responseBody, "success")
        if (!ok) {
            val errMsg = extractJsonStringField(responseBody, "message")
                ?: "Server error (HTTP $responseCode)"
            return UploadResult(success = false, errorMessage = errMsg)
        }
        val storagePath = extractJsonStringField(responseBody, "storagePath") ?: defaultStoragePath
        val downloadPath = extractJsonStringField(responseBody, "downloadPath")
        val resolvedDownloadUrl = if (downloadPath != null) {
            val base = defaultDownloadUrl.substringBefore("/audio/download")
            "$base$downloadPath"
        } else {
            defaultDownloadUrl
        }
        return UploadResult(success = true, storagePath = storagePath, downloadUrl = resolvedDownloadUrl)
    }

    private fun uploadAudioFile(context: Context, file: File, sessionId: String, userId: String) {
        if (file.length() > MAX_UPLOAD_BYTES) {
            Log.e(TAG, "Recording file exceeds ${MAX_UPLOAD_BYTES} bytes limit (${file.length()} bytes)")
            updateState(context, DeliveryState.FAILED, "❌ Recording exceeds 1.5 MB upload limit")
            return
        }

        val baseUrl = BuildConfig.SOS_WORKER_BASE_URL.trim().trimEnd('/')
        if (baseUrl.isBlank() || !baseUrl.startsWith("https://")) {
            updateState(context, DeliveryState.FAILED, "❌ Worker URL not configured • Tap to retry")
            return
        }

        if (isUploading.getAndSet(true)) {
            Log.w(TAG, "Upload already in progress. Queued for retry.")
            return
        }

        updateState(context, DeliveryState.UPLOADING, "⏳ Uploading recording to guardians...")

        SosStateManager.getFirebaseIdToken(context, forceRefresh = false) { idToken ->
            if (idToken.isNullOrBlank()) {
                isUploading.set(false)
                updateState(context, DeliveryState.FAILED, "❌ Auth error • Tap to retry")
                return@getFirebaseIdToken
            }

            uploadExecutor.execute {
                var conn: HttpURLConnection? = null
                try {
                    val uploadUrl = buildAudioUploadUrl(baseUrl, userId, sessionId, file.name)
                    val defaultDownloadUrl = buildAudioDownloadUrl(baseUrl, userId, sessionId, file.name)
                    val defaultStoragePath = "d1://emergency_audio/$userId/$sessionId/${file.name}"
                    val totalBytes = file.length()

                    conn = (URL(uploadUrl).openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        connectTimeout = 15_000
                        readTimeout = 30_000
                        doOutput = true
                        setFixedLengthStreamingMode(totalBytes)
                        setRequestProperty("Authorization", "Bearer $idToken")
                        setRequestProperty("Content-Type", "audio/mp4")
                    }

                    FileInputStream(file).use { input ->
                        conn.outputStream.use { output ->
                            val buffer = ByteArray(8192)
                            var bytesSent = 0L
                            var lastReportedProgress = -1
                            while (true) {
                                val read = input.read(buffer)
                                if (read <= 0) break
                                output.write(buffer, 0, read)
                                bytesSent += read
                                if (totalBytes > 0) {
                                    val progress = ((bytesSent * 100) / totalBytes).toInt().coerceIn(0, 100)
                                    if (progress != lastReportedProgress && (progress % 25 == 0 || progress == 100)) {
                                        lastReportedProgress = progress
                                        lastStatusMessage = "⏳ Uploading recording ($progress%)..."
                                        broadcastStateChange(context)
                                    }
                                }
                            }
                            output.flush()
                        }
                    }

                    val statusCode = conn.responseCode
                    val stream = if (statusCode in 200..299) conn.inputStream else conn.errorStream
                    val responseText = stream?.let {
                        BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { r -> r.readText() }
                    }.orEmpty()

                    val parsed = parseUploadResponse(statusCode, responseText, defaultStoragePath, defaultDownloadUrl)
                    if (parsed.success) {
                        Log.d(TAG, "Worker D1 upload succeeded for ${file.name}")
                        publishAudioMetadata(context, file, sessionId, userId, parsed.storagePath, parsed.downloadUrl)
                    } else {
                        isUploading.set(false)
                        Log.e(TAG, "Worker D1 upload failed: ${parsed.errorMessage}")
                        updateState(
                            context,
                            DeliveryState.FAILED,
                            "❌ Upload failed (${parsed.errorMessage ?: "Server error"}) • Tap to retry"
                        )
                    }
                } catch (e: Exception) {
                    isUploading.set(false)
                    Log.e(TAG, "Exception during Worker D1 upload: ${e.message}", e)
                    updateState(context, DeliveryState.FAILED, "❌ Upload error • Tap to retry")
                } finally {
                    conn?.disconnect()
                }
            }
        }
    }

    internal fun buildSessionAudioMetadataPath(userId: String, sessionId: String): String {
        return "${SosRouteHistoryManager.FIREBASE_PATH_ROUTE_HISTORY}/$userId/$sessionId/audioRecording"
    }

    private fun publishAudioMetadata(
        context: Context,
        file: File,
        sessionId: String,
        userId: String,
        storagePath: String,
        downloadUrl: String?
    ) {
        val durationMs = AudioRecordingManager.getAudioDurationMs(file)
        val timestamp = System.currentTimeMillis()

        val audioData = mutableMapOf<String, Any>(
            "status" to "SENT",
            "sessionId" to sessionId,
            "filename" to file.name,
            "storagePath" to storagePath,
            "timestamp" to timestamp,
            "durationMs" to durationMs,
            "fileSizeBytes" to file.length()
        )
        if (downloadUrl != null) {
            audioData["downloadUrl"] = downloadUrl
        }

        try {
            val rootRef = FirebaseDatabase.getInstance().reference
            val updates = mutableMapOf<String, Any>(
                "sos_locations/$userId/audioRecording" to audioData
            )
            if (sessionId.isNotBlank()) {
                updates[buildSessionAudioMetadataPath(userId, sessionId)] = audioData
            }

            rootRef.updateChildren(updates)
                .addOnSuccessListener {
                    isUploading.set(false)
                    uploadedFiles.add(file.name)
                    clearPendingFile(context)
                    lastSentDownloadUrl = downloadUrl
                    context.getSharedPreferences(PREFS_DELIVERY, Context.MODE_PRIVATE)
                        .edit()
                        .putString(KEY_LAST_SENT_URL, downloadUrl)
                        .apply()

                    Log.d(TAG, "Emergency audio recording delivered successfully: ${file.name}")
                    updateState(context, DeliveryState.SENT, "✓ Recording Delivered to Guardians")
                    FcmTokenManager.notifyGuardiansAudioReady(context, userId, sessionId)
                }
                .addOnFailureListener { e ->
                    isUploading.set(false)
                    Log.e(TAG, "Failed to publish audio metadata to Realtime Database: ${e.message}")
                    updateState(context, DeliveryState.FAILED, "❌ Metadata sync failed • Tap to retry")
                }
        } catch (e: Exception) {
            isUploading.set(false)
            Log.e(TAG, "Exception publishing audio metadata: ${e.message}")
            updateState(context, DeliveryState.FAILED, "❌ Sync error • Tap to retry")
        }
    }

    /**
     * Retries any pending or failed upload, e.g. when network reconnects or user taps retry.
     */
    fun retryPendingUpload(context: Context) {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS_DELIVERY, Context.MODE_PRIVATE)
        val pendingPath = prefs.getString(KEY_PENDING_FILE_PATH, null) ?: return
        val pendingSession = prefs.getString(KEY_PENDING_SESSION_ID, "") ?: ""

        val file = File(pendingPath)
        if (file.exists() && file.length() > 0) {
            Log.d(TAG, "Retrying delivery of pending recording: ${file.name}")
            deliverRecording(appContext, file, pendingSession)
        } else {
            clearPendingFile(appContext)
            updateState(appContext, DeliveryState.IDLE, "")
        }
    }

    internal fun buildCacheAudioFile(cacheDir: File, downloadUrl: String): File {
        val audioCacheDir = File(cacheDir, "sos_audio_cache")
        if (!audioCacheDir.exists()) {
            audioCacheDir.mkdirs()
        }
        val safeKey = Integer.toHexString(downloadUrl.hashCode())
        return File(audioCacheDir, "guardian_audio_$safeKey.m4a")
    }

    fun downloadAuthenticatedAudioToCache(
        context: Context,
        downloadUrl: String,
        onComplete: (File?, String?) -> Unit
    ) {
        val appContext = context.applicationContext
        val cleanUrl = downloadUrl.trim()
        if (!cleanUrl.startsWith("https://")) {
            onComplete(null, "Invalid audio download URL")
            return
        }

        val cacheFile = buildCacheAudioFile(appContext.cacheDir, cleanUrl)
        if (cacheFile.exists() && cacheFile.length() > 0L) {
            onComplete(cacheFile, null)
            return
        }

        SosStateManager.getFirebaseIdToken(appContext, forceRefresh = false) { idToken ->
            if (idToken.isNullOrBlank()) {
                onComplete(null, "Firebase authentication failed")
                return@getFirebaseIdToken
            }

            uploadExecutor.execute {
                var conn: HttpURLConnection? = null
                val tempFile = File(cacheFile.parentFile, "${cacheFile.name}.tmp")
                try {
                    conn = (URL(cleanUrl).openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 15_000
                        readTimeout = 30_000
                        setRequestProperty("Authorization", "Bearer $idToken")
                    }

                    val statusCode = conn.responseCode
                    if (statusCode !in 200..299) {
                        val errBody = conn.errorStream?.let {
                            BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { r -> r.readText() }
                        }.orEmpty()
                        val msg = try {
                            JSONObject(errBody).optString("message").takeIf { it.isNotBlank() }
                        } catch (_: Exception) {
                            null
                        } ?: "Download failed (HTTP $statusCode)"
                        tempFile.delete()
                        onComplete(null, msg)
                        return@execute
                    }

                    conn.inputStream.use { input ->
                        tempFile.outputStream().use { output ->
                            val buffer = ByteArray(8192)
                            while (true) {
                                val read = input.read(buffer)
                                if (read <= 0) break
                                output.write(buffer, 0, read)
                            }
                            output.flush()
                        }
                    }

                    if (!tempFile.exists() || tempFile.length() <= 0L) {
                        tempFile.delete()
                        onComplete(null, "Downloaded audio file is empty")
                        return@execute
                    }

                    if (cacheFile.exists()) cacheFile.delete()
                    if (!tempFile.renameTo(cacheFile)) {
                        tempFile.copyTo(cacheFile, overwrite = true)
                        tempFile.delete()
                    }
                    onComplete(cacheFile, null)
                } catch (e: Exception) {
                    tempFile.delete()
                    Log.e(TAG, "Authenticated audio download failed: ${e.message}", e)
                    onComplete(null, "Network error: ${e.localizedMessage ?: "Download failed"}")
                } finally {
                    conn?.disconnect()
                }
            }
        }
    }

    fun setMicrophoneDeniedState(context: Context) {
        updateState(context, DeliveryState.FAILED, "⚠️ Mic Permission Denied • Audio Not Recorded")
    }

    fun setRecordingFailedState(context: Context, errorReason: String) {
        updateState(context, DeliveryState.FAILED, "⚠️ Recording Failed: $errorReason")
    }

    fun resetState(context: Context) {
        updateState(context, DeliveryState.IDLE, "")
    }

    private fun updateState(context: Context, state: DeliveryState, message: String) {
        currentState = state
        lastStatusMessage = message

        context.getSharedPreferences(PREFS_DELIVERY, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_STATUS, state.name)
            .putString(KEY_LAST_MESSAGE, message)
            .apply()

        broadcastStateChange(context)
    }

    private fun broadcastStateChange(context: Context) {
        val intent = Intent(ACTION_DELIVERY_STATE_CHANGED).apply {
            setPackage(context.packageName)
            putExtra("state", currentState.name)
            putExtra("message", lastStatusMessage)
        }
        context.sendBroadcast(intent)
    }

    private fun savePendingFile(context: Context, path: String, sessionId: String) {
        context.getSharedPreferences(PREFS_DELIVERY, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PENDING_FILE_PATH, path)
            .putString(KEY_PENDING_SESSION_ID, sessionId)
            .apply()
    }

    private fun clearPendingFile(context: Context) {
        context.getSharedPreferences(PREFS_DELIVERY, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_PENDING_FILE_PATH)
            .remove(KEY_PENDING_SESSION_ID)
            .apply()
    }
}

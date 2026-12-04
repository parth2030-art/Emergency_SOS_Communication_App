package com.example.emergencysoscommunicationapp

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.util.Log
import androidx.core.content.ContextCompat
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import javax.net.ssl.SSLException
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Discovers nearby emergency facilities (hospitals, clinics, police stations, fire stations)
 * via OpenStreetMap Overpass API using existing location permissions and cached/live GPS.
 */
object NearbyEmergencyServiceManager {

    private const val TAG = "NearbyEmergencySearch"
    const val PRIMARY_OVERPASS_URL = "https://overpass-api.de/api/interpreter"
    const val SECONDARY_OVERPASS_URL = "https://ovp.dresel.systems/api-as/interpreter"
    const val OVERPASS_URL = PRIMARY_OVERPASS_URL
    internal val OVERPASS_ENDPOINTS = listOf(PRIMARY_OVERPASS_URL, SECONDARY_OVERPASS_URL)
    const val INITIAL_RADIUS_METERS = 3000
    const val EXPANDED_RADIUS_METERS = 8000
    private const val CONNECT_TIMEOUT_MS = 9000
    private const val READ_TIMEOUT_MS = 9000
    private const val MAX_RETRY_AFTER_SECONDS = 300L
    internal const val CACHE_TTL_MS = 2 * 60 * 1000L // 2 minutes

    enum class ServiceFilter(val key: String, val displayLabel: String) {
        HOSPITAL_CLINIC("hospital_clinic", "Hospitals & Clinics"),
        POLICE("police", "Police Stations"),
        FIRE_STATION("fire_station", "Fire Stations"),
        ALL_EMERGENCY("all_emergency", "Hospitals, Police & Fire")
    }

    data class CategoryServiceMapping(
        val filters: List<ServiceFilter>,
        val requiresManualSelector: Boolean
    )

    data class NearbyFacility(
        val id: String,
        val name: String,
        val facilityType: String,
        val latitude: Double,
        val longitude: Double,
        val distanceMeters: Float,
        val openingHours: String?
    )

    sealed class SearchResult {
        data class Success(
            val facilities: List<NearbyFacility>,
            val radiusMeters: Int,
            val fromCache: Boolean
        ) : SearchResult()

        data class Error(
            val message: String,
            val isOffline: Boolean = false,
            val isLocationUnavailable: Boolean = false,
            val isPermissionMissing: Boolean = false
        ) : SearchResult()
    }

    private data class CacheEntry(
        val facilities: List<NearbyFacility>,
        val radiusMeters: Int,
        val cachedAtMs: Long
    )

    private val executor = Executors.newCachedThreadPool()
    private val cache = ConcurrentHashMap<String, CacheEntry>()
    private val inFlightKeys = Collections.synchronizedSet(HashSet<String>())
    private val endpointCooldownUntilMs = ConcurrentHashMap<String, Long>()

    internal enum class ErrorKind {
        TIMEOUT,
        DNS,
        SSL,
        CONNECTION,
        HTTP,
        JSON_PARSE
    }

    internal sealed class EndpointTransportResult {
        data class HttpResponse(
            val statusCode: Int,
            val body: String,
            val retryAfterSeconds: Long? = null
        ) : EndpointTransportResult()

        data class Failure(
            val errorKind: ErrorKind,
            val detail: String
        ) : EndpointTransportResult()
    }

    internal sealed class SingleQueryOutcome {
        data class Success(val facilities: List<NearbyFacility>) : SingleQueryOutcome()
        data class Error(val userMessage: String, val isRateLimited: Boolean = false) : SingleQueryOutcome()
    }

    fun mapCategoryToServiceFilters(categoryId: String?): CategoryServiceMapping {
        return when (categoryId?.trim()?.lowercase(Locale.ROOT)) {
            "medical_emergency", "severe_bleeding", "unconscious_person", "road_accident" ->
                CategoryServiceMapping(listOf(ServiceFilter.HOSPITAL_CLINIC), requiresManualSelector = false)
            "robbery_theft", "being_chased_threatened" ->
                CategoryServiceMapping(listOf(ServiceFilter.POLICE), requiresManualSelector = false)
            "fire_or_smoke" ->
                CategoryServiceMapping(listOf(ServiceFilter.FIRE_STATION), requiresManualSelector = false)
            "earthquake_flood" ->
                CategoryServiceMapping(listOf(ServiceFilter.ALL_EMERGENCY), requiresManualSelector = false)
            else ->
                CategoryServiceMapping(emptyList(), requiresManualSelector = true)
        }
    }

    fun hasLocationPermission(context: Context): Boolean {
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    internal fun isValidCoordinates(lat: Double, lng: Double): Boolean {
        if (lat.isNaN() || lng.isNaN() || lat.isInfinite() || lng.isInfinite()) return false
        if (lat !in -90.0..90.0 || lng !in -180.0..180.0) return false
        if (lat == 0.0 && lng == 0.0) return false
        return true
    }

    internal fun buildCacheKey(lat: Double, lng: Double, filter: ServiceFilter): String {
        val roundedLat = String.format(Locale.US, "%.3f", lat)
        val roundedLng = String.format(Locale.US, "%.3f", lng)
        return "${filter.key}_${roundedLat}_${roundedLng}"
    }

    internal fun getCachedResult(
        lat: Double,
        lng: Double,
        filter: ServiceFilter,
        nowMs: Long = System.currentTimeMillis()
    ): SearchResult.Success? {
        val key = buildCacheKey(lat, lng, filter)
        val entry = cache[key] ?: return null
        if (nowMs - entry.cachedAtMs > CACHE_TTL_MS) {
            cache.remove(key)
            return null
        }
        return SearchResult.Success(
            facilities = entry.facilities,
            radiusMeters = entry.radiusMeters,
            fromCache = true
        )
    }

    internal fun putCachedResult(
        lat: Double,
        lng: Double,
        filter: ServiceFilter,
        facilities: List<NearbyFacility>,
        radiusMeters: Int,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val key = buildCacheKey(lat, lng, filter)
        cache[key] = CacheEntry(facilities, radiusMeters, nowMs)
    }

    internal fun clearCache() {
        cache.clear()
    }

    internal fun buildOverpassQuery(
        lat: Double,
        lng: Double,
        radiusMeters: Int,
        filter: ServiceFilter
    ): String {
        val tagClauses = when (filter) {
            ServiceFilter.HOSPITAL_CLINIC -> listOf(
                """nwr["amenity"="hospital"](around:$radiusMeters,$lat,$lng);""",
                """nwr["amenity"="clinic"](around:$radiusMeters,$lat,$lng);"""
            )
            ServiceFilter.POLICE -> listOf(
                """nwr["amenity"="police"](around:$radiusMeters,$lat,$lng);"""
            )
            ServiceFilter.FIRE_STATION -> listOf(
                """nwr["emergency"="fire_station"](around:$radiusMeters,$lat,$lng);""",
                """nwr["amenity"="fire_station"](around:$radiusMeters,$lat,$lng);"""
            )
            ServiceFilter.ALL_EMERGENCY -> listOf(
                """nwr["amenity"="hospital"](around:$radiusMeters,$lat,$lng);""",
                """nwr["amenity"="police"](around:$radiusMeters,$lat,$lng);""",
                """nwr["emergency"="fire_station"](around:$radiusMeters,$lat,$lng);""",
                """nwr["amenity"="fire_station"](around:$radiusMeters,$lat,$lng);"""
            )
        }
        return buildString {
            append("[out:json][timeout:8];(")
            tagClauses.forEach { append(it) }
            append(");out center tags;")
        }
    }

    internal fun computeDistanceMeters(
        startLat: Double,
        startLng: Double,
        endLat: Double,
        endLng: Double
    ): Float {
        try {
            val results = FloatArray(1)
            Location.distanceBetween(startLat, startLng, endLat, endLng, results)
            return results[0]
        } catch (_: RuntimeException) {
            // Fallback for pure JVM unit tests where android.location.Location is a stub
            val earthRadiusMeters = 6_371_000.0
            val dLat = Math.toRadians(endLat - startLat)
            val dLng = Math.toRadians(endLng - startLng)
            val a = sin(dLat / 2).pow(2) +
                cos(Math.toRadians(startLat)) * cos(Math.toRadians(endLat)) *
                sin(dLng / 2).pow(2)
            val c = 2 * asin(sqrt(a))
            return (earthRadiusMeters * c).toFloat()
        }
    }

    fun formatDistance(distanceMeters: Float): String {
        return if (distanceMeters < 1000f) {
            "${distanceMeters.toInt()} m"
        } else {
            String.format(Locale.getDefault(), "%.1f km", distanceMeters / 1000f)
        }
    }

    internal fun parseOverpassResponse(
        rawJson: String,
        userLat: Double,
        userLng: Double
    ): List<NearbyFacility>? {
        if (rawJson.isBlank()) return null
        return try {
            val root = JsonParser.parseString(rawJson)
            if (!root.isJsonObject) return null
            val elements = root.asJsonObject.get("elements")?.takeIf { it.isJsonArray }?.asJsonArray
                ?: return null

            val seenIds = HashSet<String>()
            val list = ArrayList<NearbyFacility>()

            for (element in elements) {
                val obj = element.asJsonObjectOrNull() ?: continue
                val type = obj.getStringOrNull("type") ?: "node"
                val id = obj.get("id")?.takeIf { it.isJsonPrimitive }?.asString ?: continue
                val uniqueId = "${type}_$id"
                if (!seenIds.add(uniqueId)) continue

                val coords = extractCoordinates(obj) ?: continue
                val (facLat, facLng) = coords
                if (!isValidCoordinates(facLat, facLng)) continue

                val tags = obj.get("tags")?.asJsonObjectOrNull()
                val name = tags?.getStringOrNull("name")?.takeIf { it.isNotBlank() } ?: "Unnamed facility"
                val facilityType = resolveFacilityType(tags)
                val openingHours = tags?.getStringOrNull("opening_hours")?.takeIf { it.isNotBlank() }
                val distance = computeDistanceMeters(userLat, userLng, facLat, facLng)

                list.add(
                    NearbyFacility(
                        id = uniqueId,
                        name = name,
                        facilityType = facilityType,
                        latitude = facLat,
                        longitude = facLng,
                        distanceMeters = distance,
                        openingHours = openingHours
                    )
                )
            }

            list.sortedBy { it.distanceMeters }
        } catch (e: Exception) {
            runCatching { Log.e(TAG, "Failed to parse Overpass response: ${e.message}") }
            null
        }
    }

    private fun extractCoordinates(obj: JsonObject): Pair<Double, Double>? {
        val directLat = obj.getDoubleOrNull("lat")
        val directLon = obj.getDoubleOrNull("lon")
        if (directLat != null && directLon != null) {
            return directLat to directLon
        }
        val center = obj.get("center")?.asJsonObjectOrNull() ?: return null
        val centerLat = center.getDoubleOrNull("lat")
        val centerLon = center.getDoubleOrNull("lon")
        return if (centerLat != null && centerLon != null) {
            centerLat to centerLon
        } else {
            null
        }
    }

    private fun resolveFacilityType(tags: JsonObject?): String {
        if (tags == null) return "Emergency Facility"
        return when {
            tags.getStringOrNull("amenity") == "hospital" -> "Hospital"
            tags.getStringOrNull("amenity") == "clinic" -> "Clinic"
            tags.getStringOrNull("amenity") == "police" -> "Police Station"
            tags.getStringOrNull("emergency") == "fire_station" ||
                tags.getStringOrNull("amenity") == "fire_station" -> "Fire Station"
            else -> "Emergency Facility"
        }
    }

    internal fun tryAcquireInFlightKey(requestKey: String): Boolean = inFlightKeys.add(requestKey)

    internal fun releaseInFlightKey(requestKey: String) {
        inFlightKeys.remove(requestKey)
    }

    internal fun clearRateLimitCooldowns() {
        endpointCooldownUntilMs.clear()
    }

    internal fun parseRetryAfterSeconds(headerValue: String?): Long? {
        val raw = headerValue?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val parsed = raw.toLongOrNull() ?: return null
        return parsed.coerceIn(1L, MAX_RETRY_AFTER_SECONDS)
    }

    internal fun isFallbackEligibleStatus(statusCode: Int): Boolean {
        return statusCode in setOf(429, 502, 503, 504)
    }

    private fun safeLogDebug(message: String) {
        runCatching { Log.d(TAG, message) }
    }

    private fun safeLogWarn(message: String) {
        runCatching { Log.w(TAG, message) }
    }

    private fun endpointHostLabel(endpointUrl: String): String {
        return runCatching { URL(endpointUrl).host }.getOrDefault("overpass-endpoint")
    }

    fun searchNearbyServices(
        context: Context,
        filter: ServiceFilter,
        onResult: (SearchResult) -> Unit
    ) {
        val appContext = context.applicationContext
        if (!NetworkMonitor.isInternetAvailable(appContext)) {
            onResult(
                SearchResult.Error(
                    message = "Internet unavailable. Nearby search requires an internet connection.",
                    isOffline = true
                )
            )
            return
        }

        if (!hasLocationPermission(appContext)) {
            onResult(
                SearchResult.Error(
                    message = "Location permission is needed to find nearby emergency services.",
                    isPermissionMissing = true
                )
            )
            return
        }

        resolveLatestCoordinates(appContext) { lat, lng ->
            if (lat == null || lng == null || !isValidCoordinates(lat, lng)) {
                onResult(
                    SearchResult.Error(
                        message = "Location unavailable. Tap Retry to try again.",
                        isLocationUnavailable = true
                    )
                )
                return@resolveLatestCoordinates
            }

            getCachedResult(lat, lng, filter)?.let { cached ->
                onResult(cached)
                return@resolveLatestCoordinates
            }

            val requestKey = buildCacheKey(lat, lng, filter)
            if (!tryAcquireInFlightKey(requestKey)) {
                safeLogDebug("Skipping duplicate simultaneous Overpass request for filter=${filter.key}")
                return@resolveLatestCoordinates
            }

            executor.execute {
                try {
                    val result = executeOverpassSearchWithExpansion(lat, lng, filter)
                    if (result is SearchResult.Success) {
                        putCachedResult(lat, lng, filter, result.facilities, result.radiusMeters)
                    }
                    onResult(result)
                } finally {
                    releaseInFlightKey(requestKey)
                }
            }
        }
    }

    internal fun executeOverpassSearchWithExpansion(
        lat: Double,
        lng: Double,
        filter: ServiceFilter,
        nowMsProvider: () -> Long = { System.currentTimeMillis() },
        transport: (endpointUrl: String, formBody: String) -> EndpointTransportResult = ::executeHttpPost
    ): SearchResult {
        val firstTry = queryOverpassWithFallback(lat, lng, INITIAL_RADIUS_METERS, filter, nowMsProvider, transport)
        when (firstTry) {
            is SingleQueryOutcome.Error -> return SearchResult.Error(firstTry.userMessage)
            is SingleQueryOutcome.Success -> {
                if (firstTry.facilities.isNotEmpty()) {
                    return SearchResult.Success(firstTry.facilities, INITIAL_RADIUS_METERS, fromCache = false)
                }
            }
        }

        return when (val expandedTry = queryOverpassWithFallback(lat, lng, EXPANDED_RADIUS_METERS, filter, nowMsProvider, transport)) {
            is SingleQueryOutcome.Error -> SearchResult.Error(expandedTry.userMessage)
            is SingleQueryOutcome.Success ->
                SearchResult.Success(expandedTry.facilities, EXPANDED_RADIUS_METERS, fromCache = false)
        }
    }

    internal fun queryOverpassWithFallback(
        lat: Double,
        lng: Double,
        radiusMeters: Int,
        filter: ServiceFilter,
        nowMsProvider: () -> Long = { System.currentTimeMillis() },
        transport: (endpointUrl: String, formBody: String) -> EndpointTransportResult = ::executeHttpPost
    ): SingleQueryOutcome {
        val query = buildOverpassQuery(lat, lng, radiusMeters, filter)
        val formBody = "data=${URLEncoder.encode(query, "UTF-8")}"
        val nowMs = nowMsProvider()

        var sawRateLimit = false

        for ((index, endpointUrl) in OVERPASS_ENDPOINTS.withIndex()) {
            val host = endpointHostLabel(endpointUrl)
            val cooldownUntil = endpointCooldownUntilMs[endpointUrl] ?: 0L
            if (nowMs < cooldownUntil) {
                safeLogWarn("Skipping $host (respecting active Retry-After cooldown)")
                sawRateLimit = true
                continue
            }

            when (val response = transport(endpointUrl, formBody)) {
                is EndpointTransportResult.HttpResponse -> {
                    if (response.statusCode == 200) {
                        val parsed = parseOverpassResponse(response.body, lat, lng)
                        if (parsed != null) {
                            safeLogDebug("Success from $host (radius=${radiusMeters}m, filter=${filter.key}, count=${parsed.size})")
                            return SingleQueryOutcome.Success(parsed)
                        }
                        safeLogWarn("JSON parse failure from $host (HTTP 200, filter=${filter.key})")
                        // Malformed/invalid JSON on 200: allow fallback only if secondary exists
                        if (index < OVERPASS_ENDPOINTS.lastIndex) continue
                        return SingleQueryOutcome.Error("Directory temporarily unavailable. Tap Retry.")
                    }

                    safeLogWarn("HTTP ${response.statusCode} from $host (radius=${radiusMeters}m, filter=${filter.key})")

                    if (response.statusCode == 429) {
                        sawRateLimit = true
                        val retryAfter = response.retryAfterSeconds
                        if (retryAfter != null && retryAfter > 0L) {
                            endpointCooldownUntilMs[endpointUrl] = nowMs + (retryAfter * 1000L)
                            safeLogWarn("Respecting Retry-After=${retryAfter}s from $host; not rotating around explicit rate limit")
                            return SingleQueryOutcome.Error("Rate limited; try again later.", isRateLimited = true)
                        }
                        if (index < OVERPASS_ENDPOINTS.lastIndex) {
                            continue
                        }
                        return SingleQueryOutcome.Error("Rate limited; try again later.", isRateLimited = true)
                    }

                    if (isFallbackEligibleStatus(response.statusCode) && index < OVERPASS_ENDPOINTS.lastIndex) {
                        continue
                    }

                    return SingleQueryOutcome.Error("Directory temporarily unavailable. Tap Retry.")
                }

                is EndpointTransportResult.Failure -> {
                    safeLogWarn("${response.errorKind} failure from $host (radius=${radiusMeters}m, filter=${filter.key}): ${response.detail}")
                    if (index < OVERPASS_ENDPOINTS.lastIndex) {
                        continue
                    }
                    return if (sawRateLimit) {
                        SingleQueryOutcome.Error("Rate limited; try again later.", isRateLimited = true)
                    } else {
                        SingleQueryOutcome.Error("Directory temporarily unavailable. Tap Retry.")
                    }
                }
            }
        }

        return if (sawRateLimit) {
            SingleQueryOutcome.Error("Rate limited; try again later.", isRateLimited = true)
        } else {
            SingleQueryOutcome.Error("Directory temporarily unavailable. Tap Retry.")
        }
    }

    private fun executeHttpPost(endpointUrl: String, formBody: String): EndpointTransportResult {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(endpointUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                doOutput = true
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "EmergencySOSCommunicationApp/1.0")
            }

            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(formBody)
                writer.flush()
            }

            val code = conn.responseCode
            val retryAfter = parseRetryAfterSeconds(conn.getHeaderField("Retry-After"))
            val body = if (code == 200) {
                conn.inputStream.use { stream ->
                    BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
                }
            } else {
                ""
            }
            EndpointTransportResult.HttpResponse(
                statusCode = code,
                body = body,
                retryAfterSeconds = retryAfter
            )
        } catch (e: SocketTimeoutException) {
            EndpointTransportResult.Failure(ErrorKind.TIMEOUT, e.javaClass.simpleName)
        } catch (e: UnknownHostException) {
            EndpointTransportResult.Failure(ErrorKind.DNS, e.javaClass.simpleName)
        } catch (e: SSLException) {
            EndpointTransportResult.Failure(ErrorKind.SSL, e.javaClass.simpleName)
        } catch (e: IOException) {
            EndpointTransportResult.Failure(ErrorKind.CONNECTION, e.javaClass.simpleName)
        } catch (e: Exception) {
            EndpointTransportResult.Failure(ErrorKind.CONNECTION, e.javaClass.simpleName)
        } finally {
            conn?.disconnect()
        }
    }

    @Suppress("MissingPermission")
    private fun resolveLatestCoordinates(
        context: Context,
        onCoordinates: (Double?, Double?) -> Unit
    ) {
        try {
            val client = LocationServices.getFusedLocationProviderClient(context)
            client.lastLocation
                .addOnSuccessListener { lastLoc ->
                    if (lastLoc != null && isValidCoordinates(lastLoc.latitude, lastLoc.longitude)) {
                        onCoordinates(lastLoc.latitude, lastLoc.longitude)
                    } else {
                        val cts = CancellationTokenSource()
                        client.getCurrentLocation(Priority.PRIORITY_BALANCED_POWER_ACCURACY, cts.token)
                            .addOnSuccessListener { currentLoc ->
                                if (currentLoc != null && isValidCoordinates(currentLoc.latitude, currentLoc.longitude)) {
                                    onCoordinates(currentLoc.latitude, currentLoc.longitude)
                                } else {
                                    val cached = OfflineSosManager.getLastCachedLocation(context)
                                    if (cached != null && isValidCoordinates(cached.latitude, cached.longitude)) {
                                        onCoordinates(cached.latitude, cached.longitude)
                                    } else {
                                        onCoordinates(null, null)
                                    }
                                }
                            }
                            .addOnFailureListener {
                                val cached = OfflineSosManager.getLastCachedLocation(context)
                                if (cached != null && isValidCoordinates(cached.latitude, cached.longitude)) {
                                    onCoordinates(cached.latitude, cached.longitude)
                                } else {
                                    onCoordinates(null, null)
                                }
                            }
                    }
                }
                .addOnFailureListener {
                    val cached = OfflineSosManager.getLastCachedLocation(context)
                    if (cached != null && isValidCoordinates(cached.latitude, cached.longitude)) {
                        onCoordinates(cached.latitude, cached.longitude)
                    } else {
                        onCoordinates(null, null)
                    }
                }
        } catch (e: Exception) {
            Log.e(TAG, "Error resolving coordinates: ${e.message}")
            onCoordinates(null, null)
        }
    }

    private fun JsonElement.asJsonObjectOrNull(): JsonObject? = if (isJsonObject) asJsonObject else null

    private fun JsonObject.getStringOrNull(key: String): String? {
        val el = get(key) ?: return null
        return if (el.isJsonPrimitive) el.asString.trim() else null
    }

    private fun JsonObject.getDoubleOrNull(key: String): Double? {
        val el = get(key) ?: return null
        return try {
            if (el.isJsonPrimitive) el.asDouble else null
        } catch (_: Exception) {
            null
        }
    }
}

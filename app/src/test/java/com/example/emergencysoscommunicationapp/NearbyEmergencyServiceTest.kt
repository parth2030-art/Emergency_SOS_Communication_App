package com.example.emergencysoscommunicationapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NearbyEmergencyServiceTest {

    @Test
    fun `category to OSM service filter mapping covers all 9 categories`() {
        val hospitalCats = listOf("medical_emergency", "severe_bleeding", "unconscious_person", "road_accident")
        for (cat in hospitalCats) {
            val mapping = NearbyEmergencyServiceManager.mapCategoryToServiceFilters(cat)
            assertFalse(mapping.requiresManualSelector)
            assertEquals(listOf(NearbyEmergencyServiceManager.ServiceFilter.HOSPITAL_CLINIC), mapping.filters)
        }

        val policeCats = listOf("robbery_theft", "being_chased_threatened")
        for (cat in policeCats) {
            val mapping = NearbyEmergencyServiceManager.mapCategoryToServiceFilters(cat)
            assertFalse(mapping.requiresManualSelector)
            assertEquals(listOf(NearbyEmergencyServiceManager.ServiceFilter.POLICE), mapping.filters)
        }

        val fireMapping = NearbyEmergencyServiceManager.mapCategoryToServiceFilters("fire_or_smoke")
        assertFalse(fireMapping.requiresManualSelector)
        assertEquals(listOf(NearbyEmergencyServiceManager.ServiceFilter.FIRE_STATION), fireMapping.filters)

        val disasterMapping = NearbyEmergencyServiceManager.mapCategoryToServiceFilters("earthquake_flood")
        assertFalse(disasterMapping.requiresManualSelector)
        assertEquals(listOf(NearbyEmergencyServiceManager.ServiceFilter.ALL_EMERGENCY), disasterMapping.filters)

        val otherMapping = NearbyEmergencyServiceManager.mapCategoryToServiceFilters("other_emergency")
        assertTrue(otherMapping.requiresManualSelector)
        assertTrue(otherMapping.filters.isEmpty())
    }

    @Test
    fun `parseOverpassResponse handles nodes ways relations missing names missing hours and sorts nearest first`() {
        val userLat = 19.0760
        val userLng = 72.8777
        val json = """
            {
              "elements": [
                {
                  "type": "node",
                  "id": 101,
                  "lat": 19.0950,
                  "lon": 72.8900,
                  "tags": {
                    "amenity": "hospital",
                    "name": "Far General Hospital",
                    "opening_hours": "24/7"
                  }
                },
                {
                  "type": "way",
                  "id": 202,
                  "center": { "lat": 19.0770, "lon": 72.8780 },
                  "tags": {
                    "amenity": "clinic"
                  }
                },
                {
                  "type": "relation",
                  "id": 303,
                  "center": { "lat": 19.0820, "lon": 72.8810 },
                  "tags": {
                    "amenity": "hospital",
                    "name": "Mid City Care"
                  }
                }
              ]
            }
        """.trimIndent()

        val facilities = NearbyEmergencyServiceManager.parseOverpassResponse(json, userLat, userLng)
        assertNotNull(facilities)
        assertEquals(3, facilities!!.size)

        // Sorted nearest-first: way_202 -> relation_303 -> node_101
        assertEquals("way_202", facilities[0].id)
        assertEquals("Unnamed facility", facilities[0].name)
        assertEquals("Clinic", facilities[0].facilityType)
        assertNull(facilities[0].openingHours)

        assertEquals("relation_303", facilities[1].id)
        assertEquals("Mid City Care", facilities[1].name)
        assertEquals("Hospital", facilities[1].facilityType)
        assertNull(facilities[1].openingHours)

        assertEquals("node_101", facilities[2].id)
        assertEquals("Far General Hospital", facilities[2].name)
        assertEquals("24/7", facilities[2].openingHours)
        assertTrue(facilities[0].distanceMeters < facilities[1].distanceMeters)
        assertTrue(facilities[1].distanceMeters < facilities[2].distanceMeters)
    }

    @Test
    fun `parseOverpassResponse handles empty results malformed json and invalid element coordinates`() {
        val emptyJson = """{"elements": []}"""
        val emptyList = NearbyEmergencyServiceManager.parseOverpassResponse(emptyJson, 19.0760, 72.8777)
        assertNotNull(emptyList)
        assertTrue(emptyList!!.isEmpty())

        assertNull(NearbyEmergencyServiceManager.parseOverpassResponse("", 19.0760, 72.8777))
        assertNull(NearbyEmergencyServiceManager.parseOverpassResponse("{bad-json", 19.0760, 72.8777))

        val invalidCoordsJson = """
            {
              "elements": [
                { "type": "node", "id": 1, "lat": 95.0, "lon": 72.8, "tags": { "amenity": "hospital", "name": "Invalid Lat" } },
                { "type": "node", "id": 2, "lat": 0.0, "lon": 0.0, "tags": { "amenity": "hospital", "name": "Zero Zero" } },
                { "type": "way", "id": 3, "tags": { "amenity": "police", "name": "No Center" } }
              ]
            }
        """.trimIndent()
        val parsed = NearbyEmergencyServiceManager.parseOverpassResponse(invalidCoordsJson, 19.0760, 72.8777)
        assertNotNull(parsed)
        assertTrue(parsed!!.isEmpty())
    }

    @Test
    fun `isValidCoordinates and cache TTL behavior work as expected`() {
        assertFalse(NearbyEmergencyServiceManager.isValidCoordinates(Double.NaN, 72.8))
        assertFalse(NearbyEmergencyServiceManager.isValidCoordinates(91.0, 72.8))
        assertFalse(NearbyEmergencyServiceManager.isValidCoordinates(19.0, -181.0))
        assertFalse(NearbyEmergencyServiceManager.isValidCoordinates(0.0, 0.0))
        assertTrue(NearbyEmergencyServiceManager.isValidCoordinates(19.0760, 72.8777))

        NearbyEmergencyServiceManager.clearCache()
        val sample = listOf(
            NearbyEmergencyServiceManager.NearbyFacility(
                id = "node_1",
                name = "City Hospital",
                facilityType = "Hospital",
                latitude = 19.077,
                longitude = 72.878,
                distanceMeters = 120f,
                openingHours = null
            )
        )
        val t0 = 1_000_000L
        NearbyEmergencyServiceManager.putCachedResult(
            19.0761,
            72.8772,
            NearbyEmergencyServiceManager.ServiceFilter.HOSPITAL_CLINIC,
            sample,
            3000,
            nowMs = t0
        )

        val hit = NearbyEmergencyServiceManager.getCachedResult(
            19.0762,
            72.8771,
            NearbyEmergencyServiceManager.ServiceFilter.HOSPITAL_CLINIC,
            nowMs = t0 + 60_000L
        )
        assertNotNull(hit)
        assertTrue(hit!!.fromCache)
        assertEquals(1, hit.facilities.size)

        val expired = NearbyEmergencyServiceManager.getCachedResult(
            19.0762,
            72.8771,
            NearbyEmergencyServiceManager.ServiceFilter.HOSPITAL_CLINIC,
            nowMs = t0 + NearbyEmergencyServiceManager.CACHE_TTL_MS + 1L
        )
        assertNull(expired)
    }

    @Test
    fun `buildOverpassQuery includes nodes ways relations and center output`() {
        val query = NearbyEmergencyServiceManager.buildOverpassQuery(
            19.0760,
            72.8777,
            3000,
            NearbyEmergencyServiceManager.ServiceFilter.FIRE_STATION
        )
        assertTrue(query.contains("""nwr["emergency"="fire_station"](around:3000,19.076,72.8777)"""))
        assertTrue(query.contains("""nwr["amenity"="fire_station"](around:3000,19.076,72.8777)"""))
        assertTrue(query.contains("out center tags;"))
    }

    @Test
    fun `primary endpoint success does not call secondary endpoint`() {
        NearbyEmergencyServiceManager.clearRateLimitCooldowns()
        val calledEndpoints = mutableListOf<String>()
        val validBody = """
            {"elements":[{"type":"node","id":1,"lat":19.077,"lon":72.878,"tags":{"amenity":"hospital","name":"Primary Hosp"}}]}
        """.trimIndent()

        val result = NearbyEmergencyServiceManager.executeOverpassSearchWithExpansion(
            19.0760,
            72.8777,
            NearbyEmergencyServiceManager.ServiceFilter.HOSPITAL_CLINIC
        ) { endpoint, _ ->
            calledEndpoints.add(endpoint)
            NearbyEmergencyServiceManager.EndpointTransportResult.HttpResponse(200, validBody)
        }

        assertEquals(listOf(NearbyEmergencyServiceManager.PRIMARY_OVERPASS_URL), calledEndpoints)
        assertTrue(result is NearbyEmergencyServiceManager.SearchResult.Success)
        val success = result as NearbyEmergencyServiceManager.SearchResult.Success
        assertEquals(1, success.facilities.size)
        assertEquals("Primary Hosp", success.facilities[0].name)
    }

    @Test
    fun `primary HTTP 503 or timeout falls back to secondary endpoint`() {
        NearbyEmergencyServiceManager.clearRateLimitCooldowns()
        val validBody = """
            {"elements":[{"type":"node","id":2,"lat":19.078,"lon":72.879,"tags":{"amenity":"police","name":"Secondary Police"}}]}
        """.trimIndent()

        val calledOn503 = mutableListOf<String>()
        val resultAfter503 = NearbyEmergencyServiceManager.executeOverpassSearchWithExpansion(
            19.0760,
            72.8777,
            NearbyEmergencyServiceManager.ServiceFilter.POLICE
        ) { endpoint, _ ->
            calledOn503.add(endpoint)
            if (endpoint == NearbyEmergencyServiceManager.PRIMARY_OVERPASS_URL) {
                NearbyEmergencyServiceManager.EndpointTransportResult.HttpResponse(503, "")
            } else {
                NearbyEmergencyServiceManager.EndpointTransportResult.HttpResponse(200, validBody)
            }
        }
        assertEquals(
            listOf(
                NearbyEmergencyServiceManager.PRIMARY_OVERPASS_URL,
                NearbyEmergencyServiceManager.SECONDARY_OVERPASS_URL
            ),
            calledOn503
        )
        assertTrue(resultAfter503 is NearbyEmergencyServiceManager.SearchResult.Success)
        assertEquals(
            "Secondary Police",
            (resultAfter503 as NearbyEmergencyServiceManager.SearchResult.Success).facilities[0].name
        )

        val calledOnTimeout = mutableListOf<String>()
        val resultAfterTimeout = NearbyEmergencyServiceManager.executeOverpassSearchWithExpansion(
            19.0760,
            72.8777,
            NearbyEmergencyServiceManager.ServiceFilter.POLICE
        ) { endpoint, _ ->
            calledOnTimeout.add(endpoint)
            if (endpoint == NearbyEmergencyServiceManager.PRIMARY_OVERPASS_URL) {
                NearbyEmergencyServiceManager.EndpointTransportResult.Failure(
                    NearbyEmergencyServiceManager.ErrorKind.TIMEOUT,
                    "SocketTimeoutException"
                )
            } else {
                NearbyEmergencyServiceManager.EndpointTransportResult.HttpResponse(200, validBody)
            }
        }
        assertEquals(2, calledOnTimeout.size)
        assertTrue(resultAfterTimeout is NearbyEmergencyServiceManager.SearchResult.Success)
    }

    @Test
    fun `both endpoints failing returns temporary unavailability error`() {
        NearbyEmergencyServiceManager.clearRateLimitCooldowns()
        val result = NearbyEmergencyServiceManager.executeOverpassSearchWithExpansion(
            19.0760,
            72.8777,
            NearbyEmergencyServiceManager.ServiceFilter.HOSPITAL_CLINIC
        ) { _, _ ->
            NearbyEmergencyServiceManager.EndpointTransportResult.Failure(
                NearbyEmergencyServiceManager.ErrorKind.CONNECTION,
                "ConnectException"
            )
        }
        assertTrue(result is NearbyEmergencyServiceManager.SearchResult.Error)
        assertEquals(
            "Directory temporarily unavailable. Tap Retry.",
            (result as NearbyEmergencyServiceManager.SearchResult.Error).message
        )
    }

    @Test
    fun `HTTP 429 respects Retry-After and surfaces rate limit message`() {
        NearbyEmergencyServiceManager.clearRateLimitCooldowns()
        val called = mutableListOf<String>()
        val resultWithRetryAfter = NearbyEmergencyServiceManager.executeOverpassSearchWithExpansion(
            19.0760,
            72.8777,
            NearbyEmergencyServiceManager.ServiceFilter.HOSPITAL_CLINIC,
            nowMsProvider = { 10_000L }
        ) { endpoint, _ ->
            called.add(endpoint)
            NearbyEmergencyServiceManager.EndpointTransportResult.HttpResponse(
                statusCode = 429,
                body = "",
                retryAfterSeconds = 60L
            )
        }
        // Must respect explicit Retry-After and not rotate around explicit rate limit
        assertEquals(listOf(NearbyEmergencyServiceManager.PRIMARY_OVERPASS_URL), called)
        assertTrue(resultWithRetryAfter is NearbyEmergencyServiceManager.SearchResult.Error)
        assertEquals(
            "Rate limited; try again later.",
            (resultWithRetryAfter as NearbyEmergencyServiceManager.SearchResult.Error).message
        )
        NearbyEmergencyServiceManager.clearRateLimitCooldowns()
    }

    @Test
    fun `invalid JSON on HTTP 200 is treated as error while empty valid results expand radius`() {
        NearbyEmergencyServiceManager.clearRateLimitCooldowns()
        val invalidJsonResult = NearbyEmergencyServiceManager.executeOverpassSearchWithExpansion(
            19.0760,
            72.8777,
            NearbyEmergencyServiceManager.ServiceFilter.HOSPITAL_CLINIC
        ) { _, _ ->
            NearbyEmergencyServiceManager.EndpointTransportResult.HttpResponse(200, "<html>gateway error</html>")
        }
        assertTrue(invalidJsonResult is NearbyEmergencyServiceManager.SearchResult.Error)

        val emptyResult = NearbyEmergencyServiceManager.executeOverpassSearchWithExpansion(
            19.0760,
            72.8777,
            NearbyEmergencyServiceManager.ServiceFilter.HOSPITAL_CLINIC
        ) { _, _ ->
            NearbyEmergencyServiceManager.EndpointTransportResult.HttpResponse(200, """{"elements":[]}""")
        }
        assertTrue(emptyResult is NearbyEmergencyServiceManager.SearchResult.Success)
        val success = emptyResult as NearbyEmergencyServiceManager.SearchResult.Success
        assertTrue(success.facilities.isEmpty())
        assertEquals(NearbyEmergencyServiceManager.EXPANDED_RADIUS_METERS, success.radiusMeters)
    }

    @Test
    fun `in-flight deduplication prevents duplicate simultaneous requests`() {
        val key = "hospital_clinic_19.076_72.878"
        NearbyEmergencyServiceManager.releaseInFlightKey(key)
        assertTrue(NearbyEmergencyServiceManager.tryAcquireInFlightKey(key))
        assertFalse(NearbyEmergencyServiceManager.tryAcquireInFlightKey(key))
        NearbyEmergencyServiceManager.releaseInFlightKey(key)
        assertTrue(NearbyEmergencyServiceManager.tryAcquireInFlightKey(key))
        NearbyEmergencyServiceManager.releaseInFlightKey(key)
    }
}

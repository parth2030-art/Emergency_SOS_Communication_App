package com.example.emergencysoscommunicationapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Locale

class OfflineEmergencyGuidanceTest {

    private fun loadProjectGuidanceAsset(): OfflineEmergencyGuidanceProvider.GuidanceDataset {
        val candidates = listOf(
            File("src/main/assets/emergency_guidance.json"),
            File("app/src/main/assets/emergency_guidance.json")
        )
        val assetFile = candidates.firstOrNull { it.exists() }
            ?: throw IllegalStateException("Could not locate emergency_guidance.json from ${File(".").absolutePath}")
        return OfflineEmergencyGuidanceProvider.parseGuidanceJson(assetFile.readText(Charsets.UTF_8))
    }

    @Test
    fun `dataset contains all 9 categories and all 11 supported languages`() {
        val dataset = loadProjectGuidanceAsset()
        val categories = OfflineEmergencyGuidanceProvider.EmergencyCategory.entries
        val languages = OfflineEmergencyGuidanceProvider.SUPPORTED_LANGUAGES

        assertEquals(9, categories.size)
        assertEquals(11, languages.size)

        for (category in categories) {
            for (lang in languages) {
                val result = OfflineEmergencyGuidanceProvider.getGuidance(dataset, category.id, lang.code)
                assertEquals(category.id, result.categoryId)
                assertEquals(lang.code, result.resolvedLanguage)
                assertFalse("Expected direct translation for ${category.id}/${lang.code}", result.isFallbackToEnglish)
                assertEquals(lang.isRtl, result.isRtl)
                assertTrue(result.title.isNotBlank())
                assertTrue(result.steps.isNotEmpty())
            }
        }
    }

    @Test
    fun `missing translation falls back to English and marks fallback flag`() {
        val partialJson = """
            {
              "categories": {
                "fire_or_smoke": {
                  "en": {
                    "title": "Fire or Smoke",
                    "steps": ["Move away from smoke and call 112."]
                  }
                }
              }
            }
        """.trimIndent()
        val dataset = OfflineEmergencyGuidanceProvider.parseGuidanceJson(partialJson)
        val result = OfflineEmergencyGuidanceProvider.getGuidance(dataset, "fire_or_smoke", "ur")

        assertEquals("ur", result.requestedLanguage)
        assertEquals("en", result.resolvedLanguage)
        assertTrue(result.isFallbackToEnglish)
        assertFalse(result.isRtl)
        assertEquals("Fire or Smoke", result.title)
        assertEquals(listOf("Move away from smoke and call 112."), result.steps)
    }

    @Test
    fun `unsupported device language falls back to English`() {
        assertEquals("en", OfflineEmergencyGuidanceProvider.resolveDeviceLanguageCode(Locale("fr", "FR")))
        assertEquals("hi", OfflineEmergencyGuidanceProvider.resolveDeviceLanguageCode(Locale("hi", "IN")))
        assertEquals("ur", OfflineEmergencyGuidanceProvider.resolveDeviceLanguageCode(Locale("ur", "PK")))
    }

    @Test
    fun `invalid category resolves safely to other_emergency in requested language`() {
        val dataset = loadProjectGuidanceAsset()
        val result = OfflineEmergencyGuidanceProvider.getGuidance(dataset, "non_existent_cat", "hi")

        assertEquals("other_emergency", result.categoryId)
        assertEquals("hi", result.resolvedLanguage)
        assertFalse(result.isFallbackToEnglish)
        assertTrue(result.steps.isNotEmpty())
    }

    @Test
    fun `empty or malformed guidance json returns safe 112 fallback without throwing`() {
        val emptyDataset = OfflineEmergencyGuidanceProvider.parseGuidanceJson("")
        val malformedDataset = OfflineEmergencyGuidanceProvider.parseGuidanceJson("{not-valid-json")

        assertTrue(emptyDataset.categories.isEmpty())
        assertTrue(malformedDataset.categories.isEmpty())

        val fallback = OfflineEmergencyGuidanceProvider.getGuidance(malformedDataset, "medical_emergency", "ta")
        assertEquals("en", fallback.resolvedLanguage)
        assertTrue(fallback.isFallbackToEnglish)
        assertTrue(fallback.steps.any { it.contains("112") })
    }

    @Test
    fun `selected category and language return distinct localized instructions`() {
        val dataset = loadProjectGuidanceAsset()
        val enFire = OfflineEmergencyGuidanceProvider.getGuidance(dataset, "fire_or_smoke", "en")
        val hiFire = OfflineEmergencyGuidanceProvider.getGuidance(dataset, "fire_or_smoke", "hi")
        val urMedical = OfflineEmergencyGuidanceProvider.getGuidance(dataset, "medical_emergency", "ur")

        assertNotEquals(enFire.title, hiFire.title)
        assertTrue(enFire.steps.any { it.contains("112") })
        assertTrue(urMedical.isRtl)
        assertTrue(urMedical.steps.any { it.contains("112") })
    }

    @Test
    fun `SOS 10-second assistant launch logic prevents duplicates and stale sessions`() {
        assertEquals(10_000L, HomeActivity.ASSISTANT_AUTO_LAUNCH_DELAY_MS)

        // Duplicate SOS scheduling for the same session is prevented
        assertTrue(HomeActivity.shouldScheduleAssistantLaunch("sos_1001", null))
        assertFalse(HomeActivity.shouldScheduleAssistantLaunch("sos_1001", "sos_1001"))
        assertFalse(HomeActivity.shouldScheduleAssistantLaunch("", null))

        // Stopped SOS before 10s cannot launch
        assertFalse(HomeActivity.shouldLaunchAssistantForSession("sos_1001", isSosCurrentlyActive = false, currentActiveSessionId = "sos_1001"))

        // Stale session ID cannot launch
        assertFalse(HomeActivity.shouldLaunchAssistantForSession("sos_1001", isSosCurrentlyActive = true, currentActiveSessionId = "sos_1002"))

        // Matching active session is allowed to launch
        assertTrue(HomeActivity.shouldLaunchAssistantForSession("sos_1001", isSosCurrentlyActive = true, currentActiveSessionId = "sos_1001"))

        // Assistant banner accurately tracks associated session state
        assertTrue(EmergencyAssistantActivity.isAssociatedSessionCurrentlyActive("sos_1001", true, "sos_1001"))
        assertFalse(EmergencyAssistantActivity.isAssociatedSessionCurrentlyActive("sos_1001", true, "sos_1002"))
        assertFalse(EmergencyAssistantActivity.isAssociatedSessionCurrentlyActive("sos_1001", false, "sos_1001"))
    }
}

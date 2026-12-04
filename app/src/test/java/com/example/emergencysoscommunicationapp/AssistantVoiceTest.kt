package com.example.emergencysoscommunicationapp

import android.speech.tts.TextToSpeech
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class AssistantVoiceTest {

    @Test
    fun `EmergencySpeechMatcher maps clear descriptions across categories`() {
        assertEquals(
            OfflineEmergencyGuidanceProvider.EmergencyCategory.SEVERE_BLEEDING,
            EmergencySpeechMatcher.matchTranscript("Someone has severe bleeding from leg").category
        )
        assertEquals(
            OfflineEmergencyGuidanceProvider.EmergencyCategory.UNCONSCIOUS_PERSON,
            EmergencySpeechMatcher.matchTranscript("He fainted and is unconscious").category
        )
        assertEquals(
            OfflineEmergencyGuidanceProvider.EmergencyCategory.FIRE_OR_SMOKE,
            EmergencySpeechMatcher.matchTranscript("There is fire and heavy smoke in building").category
        )
        assertEquals(
            OfflineEmergencyGuidanceProvider.EmergencyCategory.ROBBERY_THEFT,
            EmergencySpeechMatcher.matchTranscript("I was robbed by a thief").category
        )
        assertEquals(
            OfflineEmergencyGuidanceProvider.EmergencyCategory.BEING_CHASED_THREATENED,
            EmergencySpeechMatcher.matchTranscript("Someone is chasing me and threatening").category
        )
        assertEquals(
            OfflineEmergencyGuidanceProvider.EmergencyCategory.ROAD_ACCIDENT,
            EmergencySpeechMatcher.matchTranscript("Bad car crash road accident on highway").category
        )
        assertEquals(
            OfflineEmergencyGuidanceProvider.EmergencyCategory.EARTHQUAKE_FLOOD,
            EmergencySpeechMatcher.matchTranscript("Flood water rising fast").category
        )
        assertEquals(
            OfflineEmergencyGuidanceProvider.EmergencyCategory.MEDICAL_EMERGENCY,
            EmergencySpeechMatcher.matchTranscript("Severe chest pain need ambulance").category
        )
        assertEquals(
            OfflineEmergencyGuidanceProvider.EmergencyCategory.FIRE_OR_SMOKE,
            EmergencySpeechMatcher.matchTranscript("यहाँ आग लगी है").category
        )
    }

    @Test
    fun `EmergencySpeechMatcher returns unmatched for unclear or unrelated speech`() {
        val empty = EmergencySpeechMatcher.matchTranscript("")
        assertFalse(empty.matched)
        assertNull(empty.category)

        val shortText = EmergencySpeechMatcher.matchTranscript("uh")
        assertFalse(shortText.matched)
        assertNull(shortText.category)

        val unclear = EmergencySpeechMatcher.matchTranscript("I am near the blue gate")
        assertFalse(unclear.matched)
        assertNull(unclear.category)
    }

    @Test
    fun `recording active blocks speech recognition and completion allows it`() {
        val blockedByRecording = AssistantVoiceManager.canStartSpeechRecognition(
            isRecordingActive = true,
            isSosSessionActive = true,
            isRecognitionAlreadyActive = false,
            hasMicPermission = true,
            isRecognizerAvailable = true
        )
        assertFalse(blockedByRecording.allowed)
        assertEquals(AssistantVoiceManager.StartBlockReason.RECORDING_ACTIVE, blockedByRecording.reason)

        val allowedAfterRecording = AssistantVoiceManager.canStartSpeechRecognition(
            isRecordingActive = false,
            isSosSessionActive = true,
            isRecognitionAlreadyActive = false,
            hasMicPermission = true,
            isRecognizerAvailable = true
        )
        assertTrue(allowedAfterRecording.allowed)
        assertEquals(AssistantVoiceManager.StartBlockReason.NONE, allowedAfterRecording.reason)
    }

    @Test
    fun `stopped SOS duplicate listening missing permission and unavailable recognizer are blocked`() {
        val stoppedSos = AssistantVoiceManager.canStartSpeechRecognition(
            isRecordingActive = false,
            isSosSessionActive = false,
            isRecognitionAlreadyActive = false,
            hasMicPermission = true,
            isRecognizerAvailable = true
        )
        assertFalse(stoppedSos.allowed)
        assertEquals(AssistantVoiceManager.StartBlockReason.SOS_NOT_ACTIVE, stoppedSos.reason)

        val duplicateListening = AssistantVoiceManager.canStartSpeechRecognition(
            isRecordingActive = false,
            isSosSessionActive = true,
            isRecognitionAlreadyActive = true,
            hasMicPermission = true,
            isRecognizerAvailable = true
        )
        assertFalse(duplicateListening.allowed)
        assertEquals(AssistantVoiceManager.StartBlockReason.ALREADY_LISTENING, duplicateListening.reason)

        val missingPerm = AssistantVoiceManager.canStartSpeechRecognition(
            isRecordingActive = false,
            isSosSessionActive = true,
            isRecognitionAlreadyActive = false,
            hasMicPermission = false,
            isRecognizerAvailable = true
        )
        assertFalse(missingPerm.allowed)
        assertEquals(AssistantVoiceManager.StartBlockReason.MIC_PERMISSION_MISSING, missingPerm.reason)

        val unavailable = AssistantVoiceManager.canStartSpeechRecognition(
            isRecordingActive = false,
            isSosSessionActive = true,
            isRecognitionAlreadyActive = false,
            hasMicPermission = true,
            isRecognizerAvailable = false
        )
        assertFalse(unavailable.allowed)
        assertEquals(AssistantVoiceManager.StartBlockReason.RECOGNIZER_UNAVAILABLE, unavailable.reason)
    }

    @Test
    fun `language tags and TTS fallback work for all 11 languages`() {
        assertEquals("en-IN", AssistantVoiceManager.toBcp47LanguageTag("en"))
        assertEquals("hi-IN", AssistantVoiceManager.toBcp47LanguageTag("hi"))
        assertEquals("ur-PK", AssistantVoiceManager.toBcp47LanguageTag("ur"))
        assertEquals("en-IN", AssistantVoiceManager.toBcp47LanguageTag("unknown"))

        // Requested language supported
        val (directLocale, usedFallback1) = AssistantVoiceManager.resolveTtsLocale("hi") {
            TextToSpeech.LANG_AVAILABLE
        }
        assertNotNull(directLocale)
        assertFalse(usedFallback1)

        // Requested language unavailable -> falls back to en-IN
        val (fallbackLocale, usedFallback2) = AssistantVoiceManager.resolveTtsLocale("ml") { locale ->
            if (locale.language == "en") TextToSpeech.LANG_AVAILABLE else TextToSpeech.LANG_MISSING_DATA
        }
        assertNotNull(fallbackLocale)
        assertEquals("en", fallbackLocale!!.language)
        assertTrue(usedFallback2)

        // All TTS languages unavailable -> returns null safely
        val (noneLocale, usedFallback3) = AssistantVoiceManager.resolveTtsLocale("ta") {
            TextToSpeech.LANG_NOT_SUPPORTED
        }
        assertNull(noneLocale)
        assertTrue(usedFallback3)
    }

    @Test
    fun `shouldSpeakGuidanceOnce prevents duplicate speech across refreshes`() {
        assertTrue(AssistantVoiceManager.shouldSpeakGuidanceOnce("fire_or_smoke:hi", null))
        assertFalse(AssistantVoiceManager.shouldSpeakGuidanceOnce("fire_or_smoke:hi", "fire_or_smoke:hi"))
        assertTrue(AssistantVoiceManager.shouldSpeakGuidanceOnce("road_accident:hi", "fire_or_smoke:hi"))
    }

    @Test
    fun `English synonyms Hindi Marathi Romanized and other configured languages match accurately`() {
        assertEquals(
            OfflineEmergencyGuidanceProvider.EmergencyCategory.MEDICAL_EMERGENCY,
            EmergencySpeechMatcher.matchTranscript("I think it is a heart attack and I can't breathe").category
        )
        assertEquals(
            OfflineEmergencyGuidanceProvider.EmergencyCategory.MEDICAL_EMERGENCY,
            EmergencySpeechMatcher.matchTranscript("साँस नहीं आ रही और दिल का दौरा").category
        )
        assertEquals(
            OfflineEmergencyGuidanceProvider.EmergencyCategory.MEDICAL_EMERGENCY,
            EmergencySpeechMatcher.matchTranscript("छातीत दुखतंय आणि चक्कर आली").category
        )
        assertEquals(
            OfflineEmergencyGuidanceProvider.EmergencyCategory.SEVERE_BLEEDING,
            EmergencySpeechMatcher.matchTranscript("khoon nikal raha hai").category
        )
        assertEquals(
            OfflineEmergencyGuidanceProvider.EmergencyCategory.SEVERE_BLEEDING,
            EmergencySpeechMatcher.matchTranscript("jakhm zali aahe").category
        )
        assertEquals(
            OfflineEmergencyGuidanceProvider.EmergencyCategory.FIRE_OR_SMOKE,
            EmergencySpeechMatcher.matchTranscript("aag lag gayi hai").category
        )
        assertEquals(
            OfflineEmergencyGuidanceProvider.EmergencyCategory.ROAD_ACCIDENT,
            EmergencySpeechMatcher.matchTranscript("gadi ne takkar mari").category
        )
        assertEquals(
            OfflineEmergencyGuidanceProvider.EmergencyCategory.ROAD_ACCIDENT,
            EmergencySpeechMatcher.matchTranscript("bike padli").category
        )
        assertEquals(
            OfflineEmergencyGuidanceProvider.EmergencyCategory.EARTHQUAKE_FLOOD,
            EmergencySpeechMatcher.matchTranscript("paani gharat yet aahe").category
        )
        assertEquals(
            OfflineEmergencyGuidanceProvider.EmergencyCategory.ROBBERY_THEFT,
            EmergencySpeechMatcher.matchTranscript("Someone snatched my phone").category
        )
        assertEquals(
            OfflineEmergencyGuidanceProvider.EmergencyCategory.BEING_CHASED_THREATENED,
            EmergencySpeechMatcher.matchTranscript("माझा पाठलाग करत आहेत").category
        )
        // Other configured languages
        assertEquals(
            OfflineEmergencyGuidanceProvider.EmergencyCategory.FIRE_OR_SMOKE,
            EmergencySpeechMatcher.matchTranscript("અહીં આગ લાગી છે").category
        )
        assertEquals(
            OfflineEmergencyGuidanceProvider.EmergencyCategory.SEVERE_BLEEDING,
            EmergencySpeechMatcher.matchTranscript("خون بہہ رہا ہے").category
        )
    }

    @Test
    fun `weighted scoring handles overlapping emergency descriptions safely`() {
        val knifeBleeding = EmergencySpeechMatcher.matchTranscript("knife cut with heavy bleeding")
        assertTrue(knifeBleeding.matched)
        assertEquals(OfflineEmergencyGuidanceProvider.EmergencyCategory.SEVERE_BLEEDING, knifeBleeding.category)

        val accidentUnconscious = EmergencySpeechMatcher.matchTranscript("road accident with unconscious person")
        assertTrue(accidentUnconscious.matched)
        assertEquals(OfflineEmergencyGuidanceProvider.EmergencyCategory.UNCONSCIOUS_PERSON, accidentUnconscious.category)

        val fireShortCircuit = EmergencySpeechMatcher.matchTranscript("fire after short circuit in kitchen")
        assertTrue(fireShortCircuit.matched)
        assertEquals(OfflineEmergencyGuidanceProvider.EmergencyCategory.FIRE_OR_SMOKE, fireShortCircuit.category)

        val robberyAssault = EmergencySpeechMatcher.matchTranscript("robbery with physical assault")
        assertTrue(robberyAssault.matched)
        assertEquals(OfflineEmergencyGuidanceProvider.EmergencyCategory.ROBBERY_THEFT, robberyAssault.category)
    }

    @Test
    fun `vague help triggers ambiguous flag and safe follow-up question selection`() {
        val vagueHelp = EmergencySpeechMatcher.matchTranscript("help")
        assertTrue(vagueHelp.matched)
        assertTrue(vagueHelp.isAmbiguous)
        assertEquals(OfflineEmergencyGuidanceProvider.EmergencyCategory.OTHER_EMERGENCY, vagueHelp.category)

        assertEquals(
            OfflineAssistantPrompts.FollowUpType.VAGUE_CLARIFY,
            OfflineAssistantPrompts.selectFollowUpType(
                OfflineEmergencyGuidanceProvider.EmergencyCategory.OTHER_EMERGENCY,
                isAmbiguous = true
            )
        )
        assertEquals(
            OfflineAssistantPrompts.FollowUpType.MEDICAL_OR_ACCIDENT_CHECK,
            OfflineAssistantPrompts.selectFollowUpType(
                OfflineEmergencyGuidanceProvider.EmergencyCategory.MEDICAL_EMERGENCY,
                isAmbiguous = false
            )
        )
        assertEquals(
            OfflineAssistantPrompts.FollowUpType.FIRE_SAFETY_CHECK,
            OfflineAssistantPrompts.selectFollowUpType(
                OfflineEmergencyGuidanceProvider.EmergencyCategory.FIRE_OR_SMOKE,
                isAmbiguous = false
            )
        )
        assertEquals(
            OfflineAssistantPrompts.FollowUpType.THREAT_DANGER_CHECK,
            OfflineAssistantPrompts.selectFollowUpType(
                OfflineEmergencyGuidanceProvider.EmergencyCategory.ROBBERY_THEFT,
                isAmbiguous = false
            )
        )
    }

    @Test
    fun `OfflineAssistantPrompts supports all 11 languages with Urdu RTL and English fallback`() {
        for (lang in OfflineEmergencyGuidanceProvider.SUPPORTED_LANGUAGES) {
            val pack = OfflineAssistantPrompts.getPromptPack(lang.code)
            assertEquals(lang.code, pack.languageCode)
            assertEquals(lang.isRtl, pack.isRtl)
            assertFalse(pack.isFallbackToEnglish)
            assertTrue(pack.initialVoicePrompt.isNotBlank())
            assertTrue(pack.unclearSpeechPrompt.isNotBlank())
            assertTrue(pack.yesLabel.isNotBlank())
            assertTrue(pack.noLabel.isNotBlank())
            assertTrue(pack.skipLabel.isNotBlank())
        }

        val fallback = OfflineAssistantPrompts.getPromptPack("fr")
        assertEquals("en", fallback.languageCode)
        assertTrue(fallback.isFallbackToEnglish)
        assertFalse(fallback.isRtl)
    }
}

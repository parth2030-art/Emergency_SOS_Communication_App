package com.example.emergencysoscommunicationapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SmsAndAudioTest {

    @Test
    fun `splitSmsFallback keeps short GSM7 message in single part`() {
        val msg = "EMERGENCY SOS: Need help at https://maps.google.com/?q=12.34,56.78"
        val parts = SosStateManager.splitSmsFallback(msg)
        assertEquals(1, parts.size)
        assertEquals(msg, parts[0])
    }

    @Test
    fun `splitSmsFallback accounts for 2-septet GSM7 extension characters`() {
        // 159 'a' + 1 '^' = 161 septets -> must split into 2 parts
        val msg = "a".repeat(159) + "^"
        val parts = SosStateManager.splitSmsFallback(msg)
        assertEquals(2, parts.size)
        assertEquals(msg, parts.joinToString(""))
    }

    @Test
    fun `splitSmsFallback never splits UTF16 surrogate pairs`() {
        // Place emoji 🚨 right across the 67-code-unit boundary (index 66 high surrogate, 67 low surrogate)
        val prefix = "a".repeat(66)
        val emoji = "\uD83D\uDEA8" // 🚨
        val msg = prefix + emoji + " EMERGENCY SOS NEED HELP"
        val parts = SosStateManager.splitSmsFallback(msg)
        assertTrue(parts.size >= 2)
        for (part in parts) {
            assertFalse("High surrogate orphaned at end of part", Character.isHighSurrogate(part.last()))
            assertFalse("Low surrogate orphaned at start of part", Character.isLowSurrogate(part.first()))
        }
        assertEquals(msg, parts.joinToString(""))
    }

    @Test
    fun `splitSmsFallback respects GSM7 160 and 153 septet boundaries`() {
        val exact160 = "a".repeat(160)
        assertEquals(1, SosStateManager.splitSmsFallback(exact160).size)

        val over160 = "a".repeat(161)
        val split161 = SosStateManager.splitSmsFallback(over160)
        assertEquals(2, split161.size)
        assertEquals(153, split161[0].length)
        assertEquals(8, split161[1].length)

        // 152 'a' + '^' (2 septets) = 154 septets -> wait: 152 + '^' fits in 154? Actually > 153!
        // With 160-char message where char 153 is '^' (septets 152 + 2 = 154 > 153):
        // Part 1 must stop at 152 chars so '^' is not split across parts.
        val boundaryMsg = "a".repeat(152) + "^" + "b".repeat(10)
        val boundaryParts = SosStateManager.splitSmsFallback(boundaryMsg)
        assertEquals(2, boundaryParts.size)
        assertEquals(152, boundaryParts[0].length)
        assertTrue(boundaryParts[1].startsWith("^"))
        assertEquals(boundaryMsg, boundaryParts.joinToString(""))
    }

    @Test
    fun `splitSmsFallback respects Unicode 70 and 67 UTF16 boundaries`() {
        val exact70 = "\uD83D\uDEA8" + "a".repeat(68) // 2 + 68 = 70 UTF-16 code units
        assertEquals(1, SosStateManager.splitSmsFallback(exact70).size)

        val over70 = "\uD83D\uDEA8" + "a".repeat(69) // 71 UTF-16 code units -> 67 + 4
        val split71 = SosStateManager.splitSmsFallback(over70)
        assertEquals(2, split71.size)
        assertEquals(67, split71[0].length)
        assertEquals(4, split71[1].length)
        assertEquals(over70, split71.joinToString(""))
    }

    @Test
    fun `splitSmsFallback treats non-GSM7 ASCII backtick as Unicode 70-char limit`() {
        // Backtick ` is ASCII 0x60 but NOT in GSM-7 basic or extension tables -> 71 chars must split
        val msg = "`" + "a".repeat(70)
        assertFalse(SosStateManager.isGsm7Char('`'))
        val parts = SosStateManager.splitSmsFallback(msg)
        assertEquals(2, parts.size)
        assertEquals(msg, parts.joinToString(""))
    }

    @Test
    fun `FirebaseMessagingService buildDedupeKey scopes by senderUserId and sessionId`() {
        val k1 = FirebaseMessagingService.buildDedupeKey("user_a", "sos_1001")
        val k2 = FirebaseMessagingService.buildDedupeKey("user_b", "sos_1001")
        assertEquals("user_a_sos_1001", k1)
        assertNotEquals(k1, k2)
    }

    @Test
    fun `FirebaseMessagingService shouldMarkSessionProcessed requires non-blank session and posted notification`() {
        assertFalse(FirebaseMessagingService.shouldMarkSessionProcessed("sos_1001", notificationPosted = false))
        assertFalse(FirebaseMessagingService.shouldMarkSessionProcessed("", notificationPosted = true))
        assertTrue(FirebaseMessagingService.shouldMarkSessionProcessed("sos_1001", notificationPosted = true))
    }

    @Test
    fun `buildSessionAudioMetadataPath separates recordings by sessionId`() {
        val path1 = AudioDeliveryManager.buildSessionAudioMetadataPath("user_abc12345", "sos_1001")
        val path2 = AudioDeliveryManager.buildSessionAudioMetadataPath("user_abc12345", "sos_1002")
        assertEquals("sos_route_history/user_abc12345/sos_1001/audioRecording", path1)
        assertEquals("sos_route_history/user_abc12345/sos_1002/audioRecording", path2)
        assertNotEquals(path1, path2)
    }
}

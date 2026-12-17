package io.paila.bridge

import io.paila.bridge.ui.CompanionState
import io.paila.bridge.ui.PailaHumanFormatter
import io.paila.bridge.ui.SimpleQrEncoder
import io.paila.bridge.ui.UiLocale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UxRedesignCoreTest {

    @Test
    fun `resolveCompanionState handles WORKING and OFFLINE with correct priority`() {
        assertEquals(
            CompanionState.PAUSED,
            PailaHumanFormatter.resolveCompanionState(paused = true, pendingApprovals = 2, runningOrderTitle = "Test", brainReachable = false)
        )
        assertEquals(
            CompanionState.WAITING_APPROVAL,
            PailaHumanFormatter.resolveCompanionState(paused = false, pendingApprovals = 1, runningOrderTitle = "Test", brainReachable = false)
        )
        assertEquals(
            CompanionState.OFFLINE,
            PailaHumanFormatter.resolveCompanionState(paused = false, pendingApprovals = 0, runningOrderTitle = "Test", brainReachable = false)
        )
        assertEquals(
            CompanionState.WORKING,
            PailaHumanFormatter.resolveCompanionState(paused = false, pendingApprovals = 0, runningOrderTitle = "Book table", brainReachable = true)
        )
        assertEquals(
            CompanionState.LIVE,
            PailaHumanFormatter.resolveCompanionState(paused = false, pendingApprovals = 0, runningOrderTitle = null, brainReachable = true)
        )
    }

    @Test
    fun `formatHeadline formats WORKING and OFFLINE cleanly in DE and EN`() {
        val workingDe = PailaHumanFormatter.formatHeadline(CompanionState.WORKING, UiLocale.DE, "Tisch reservieren\nmit\u202ETrick")
        assertTrue(workingDe.headline.contains("Tisch reservieren"))
        assertFalse(workingDe.headline.contains("\n"))
        assertFalse(workingDe.headline.contains("\u202E"))

        val workingEn = PailaHumanFormatter.formatHeadline(CompanionState.WORKING, UiLocale.EN, null)
        assertTrue(workingEn.headline.contains("working", ignoreCase = true))

        val workingStep = PailaHumanFormatter.formatHeadline(CompanionState.WORKING, UiLocale.DE, "Wetter", "Suche im Web…")
        assertEquals("Suche im Web…", workingStep.subtext)

        val offlineEn = PailaHumanFormatter.formatHeadline(CompanionState.OFFLINE, UiLocale.EN)
        assertTrue(offlineEn.headline.contains("asleep", ignoreCase = true))
    }

    @Test
    fun `extractBotFatherToken recognizes valid bot tokens and ignores normal text`() {
        assertEquals(
            "123456789:AAHdqTcvCH1vGWJxfSeofSAs0K5PALDsaw",
            PailaHumanFormatter.extractBotFatherToken("  123456789:AAHdqTcvCH1vGWJxfSeofSAs0K5PALDsaw\n")
        )
        assertNull(PailaHumanFormatter.extractBotFatherToken("https://t.me/my_paila_bot"))
        assertNull(PailaHumanFormatter.extractBotFatherToken("123:short"))
        assertNull(PailaHumanFormatter.extractBotFatherToken(null))
    }

    @Test
    fun `SimpleQrEncoder produces valid QR matrices with finder patterns for Telegram deep-links`() {
        assertNull(SimpleQrEncoder.encode(""))
        assertNull(SimpleQrEncoder.encode("x".repeat(200)))

        val matrix = SimpleQrEncoder.encode("https://t.me/my_paila_bot?start=323160")
        assertNotNull(matrix)
        val m = matrix!!
        assertTrue("Expected version 2..4 matrix, got ${m.size}", m.size in 25..33)

        // Top-left finder center (3,3) is dark, separator at (7,3) is light
        assertTrue(m.get(3, 3))
        assertFalse(m.get(7, 3))
        // Top-right finder center (size-4, 3) is dark
        assertTrue(m.get(m.size - 4, 3))
        // Bottom-left finder center (3, size-4) is dark
        assertTrue(m.get(3, m.size - 4))
        // Dark module at (8, size-8)
        assertTrue(m.get(8, m.size - 8))
    }

    @Test
    fun `SimpleQrEncoder writes alternating timing and two matching ECC-M format copies`() {
        val validFormatsM = setOf(0x5412, 0x5125, 0x5E7C, 0x5B4B, 0x45F9, 0x40CE, 0x4F97, 0x4AA0)
        for (len in listOf(1, 14, 26, 42, 62, 84, 106)) {
            val m = SimpleQrEncoder.encode("a".repeat(len))!!
            assertEquals(0, (m.size - 17) % 4)
            for (i in 8 until m.size - 8) {
                assertEquals("timing row i=$i", i % 2 == 0, m.get(i, 6))
                assertEquals("timing col i=$i", i % 2 == 0, m.get(6, i))
            }
            fun bit(x: Int, y: Int) = if (m.get(x, y)) 1 else 0
            var first = 0
            for (i in 0..5) first = first or (bit(8, i) shl i)
            first = first or (bit(8, 7) shl 6) or (bit(8, 8) shl 7) or (bit(7, 8) shl 8)
            for (i in 9..14) first = first or (bit(14 - i, 8) shl i)
            var second = 0
            for (i in 0..7) second = second or (bit(m.size - 1 - i, 8) shl i)
            for (i in 8..14) second = second or (bit(8, m.size - 15 + i) shl i)
            assertEquals("format copies differ for len=$len", first, second)
            assertTrue("invalid ECC-M format 0x${first.toString(16)}", first in validFormatsM)
        }
        assertEquals(41, SimpleQrEncoder.encode("a".repeat(106))!!.size)
        assertNull(SimpleQrEncoder.encode("a".repeat(107)))
    }

    @Test
    fun `isBackgroundPollTool and stripMarkdownForPreview clean up Today list`() {
        assertTrue(PailaHumanFormatter.isBackgroundPollTool("phone.approvals_list"))
        assertTrue(PailaHumanFormatter.isBackgroundPollTool("phone.nfc_last"))
        assertFalse(PailaHumanFormatter.isBackgroundPollTool("phone.audio_speak"))
        assertFalse(PailaHumanFormatter.isBackgroundPollTool("phone.sms_send"))

        val cleaned = PailaHumanFormatter.stripMarkdownForPreview("### Setup\n- **Color e-ink** via `paila-phone`")
        assertEquals("Setup • Color e-ink via paila-phone", cleaned)
    }
}

package io.paila.tolino.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class PoliciesTest {

    private fun handoff(id: String = "h_1f2e3d4c5b6a7988", expiresAt: String = "2026-12-27T10:00:00Z"): Handoff {
        return Handoff(
            id = id,
            editionId = "2026-12-26-3fa91c02be77",
            articleId = "derbund-9c1e44a07b2d",
            paragraph = 2,
            createdAt = "2026-12-26T10:00:00Z",
            expiresAt = expiresAt
        )
    }

    @Test
    fun handoffPolicyDecisions() {
        val now = Instant.parse("2026-12-26T12:00:00Z").toEpochMilli()

        assertEquals(HandoffAction.IGNORE, HandoffPolicy.decide(null, null, true, true, now))
        assertEquals(HandoffAction.IGNORE, HandoffPolicy.decide(handoff(), "h_1f2e3d4c5b6a7988", true, true, now))
        assertEquals(
            HandoffAction.IGNORE,
            HandoffPolicy.decide(handoff(expiresAt = "2026-12-26T11:00:00Z"), null, true, true, now)
        )
        assertEquals(HandoffAction.IGNORE, HandoffPolicy.decide(handoff(), null, false, true, now))
        assertEquals(HandoffAction.OPEN_NOW, HandoffPolicy.decide(handoff(), null, true, true, now))
        assertEquals(HandoffAction.SHOW_CARD, HandoffPolicy.decide(handoff(), null, true, false, now))
    }

    @Test
    fun staleBannerWordingAndYearChange() {
        val dec26 = LocalDate.of(2026, 12, 26)
        assertNull(StaleBanner.editionBanner(dec26, dec26))
        // Clock behind edition date -> no banner
        assertNull(StaleBanner.editionBanner(dec26, LocalDate.of(2026, 12, 25)))

        // 1 day old: Friday 2026-12-25
        assertEquals("Zeitung von Freitag", StaleBanner.editionBanner(LocalDate.of(2026, 12, 25), dec26))

        // Across year change: 2026-12-30 vs 2027-01-02 (3 days)
        assertEquals(
            "Zeitung von Mittwoch",
            StaleBanner.editionBanner(LocalDate.of(2026, 12, 30), LocalDate.of(2027, 1, 2))
        )

        // 7+ days old across year change: 2026-12-18 vs 2027-01-02
        assertEquals(
            "Zeitung vom 18. Dezember",
            StaleBanner.editionBanner(LocalDate.of(2026, 12, 18), LocalDate.of(2027, 1, 2))
        )
    }

    @Test
    fun articleDateLabelFormatsIsoRfcAndDateOnly() {
        val zurich = ZoneId.of("Europe/Zurich")
        assertEquals("27.12. · 06:15", StaleBanner.articleDateLabel("2026-12-27T05:15:00.000Z", zurich))
        assertEquals("27.12. · 09:30", StaleBanner.articleDateLabel("2026-12-27T09:30:00+01:00", zurich))
        assertEquals("26.12. · 11:00", StaleBanner.articleDateLabel("Sat, 26 Dec 2026 10:00:00 GMT", zurich))
        assertEquals("27.12.", StaleBanner.articleDateLabel("2026-12-27", zurich))
        assertNull(StaleBanner.articleDateLabel("", zurich))
        assertNull(StaleBanner.articleDateLabel("not-a-date", zurich))
    }

    @Test
    fun serverUrlValidation() {
        assertTrue(ServerUrl.validate("http://192.168.1.42:8782") is ServerUrl.ValidationResult.Ok)
        assertTrue(ServerUrl.validate("http://10.0.0.5:8782/") is ServerUrl.ValidationResult.Ok)
        assertTrue(ServerUrl.validate("http://172.16.0.9:8782") is ServerUrl.ValidationResult.Ok)
        assertTrue(ServerUrl.validate("http://paila.local:8782") is ServerUrl.ValidationResult.Ok)
        assertTrue(ServerUrl.validate("https://example.com") is ServerUrl.ValidationResult.Ok)

        // Normalized strips trailing slash
        val ok = ServerUrl.validate("http://192.168.1.42:8782/") as ServerUrl.ValidationResult.Ok
        assertEquals("http://192.168.1.42:8782", ok.normalized)

        // Rejects public HTTP, userinfo, path, query, fragment, non-http schemes
        assertTrue(ServerUrl.validate("http://example.com:8782") is ServerUrl.ValidationResult.Error)
        assertTrue(ServerUrl.validate("http://8.8.8.8:8782") is ServerUrl.ValidationResult.Error)
        assertTrue(ServerUrl.validate("http://user:pass@192.168.1.42:8782") is ServerUrl.ValidationResult.Error)
        assertTrue(ServerUrl.validate("http://192.168.1.42:8782/api") is ServerUrl.ValidationResult.Error)
        assertTrue(ServerUrl.validate("http://192.168.1.42:8782?a=1") is ServerUrl.ValidationResult.Error)
        assertTrue(ServerUrl.validate("http://192.168.1.42:8782#frag") is ServerUrl.ValidationResult.Error)
        assertTrue(ServerUrl.validate("ftp://192.168.1.42") is ServerUrl.ValidationResult.Error)
    }

    @Test
    fun keyMapDefaultsLearnedScanCodesAndDebounce() {
        assertEquals(KeyAction.NEXT, KeyMap.map(KeyMap.KEYCODE_PAGE_DOWN, 0))
        assertEquals(KeyAction.NEXT, KeyMap.map(KeyMap.KEYCODE_VOLUME_DOWN, 0))
        assertEquals(KeyAction.NEXT, KeyMap.map(KeyMap.KEYCODE_DPAD_RIGHT, 0))
        assertEquals(KeyAction.NEXT, KeyMap.map(KeyMap.KEYCODE_DPAD_DOWN, 0))
        assertEquals(KeyAction.PREV, KeyMap.map(KeyMap.KEYCODE_PAGE_UP, 0))
        assertEquals(KeyAction.PREV, KeyMap.map(KeyMap.KEYCODE_VOLUME_UP, 0))
        assertEquals(KeyAction.PREV, KeyMap.map(KeyMap.KEYCODE_DPAD_LEFT, 0))
        assertEquals(KeyAction.PREV, KeyMap.map(KeyMap.KEYCODE_DPAD_UP, 0))
        assertEquals(KeyAction.NONE, KeyMap.map(99, 0))

        // Learned key with keyCode == 0 matches by scanCode
        val config = KeyConfig(
            nextKey = LearnedKey(keyCode = 0, scanCode = 193),
            prevKey = LearnedKey(keyCode = 0, scanCode = 194)
        )
        assertEquals(KeyAction.NEXT, KeyMap.map(0, 193, config))
        assertEquals(KeyAction.PREV, KeyMap.map(0, 194, config))
        assertEquals(KeyAction.NONE, KeyMap.map(0, 195, config))

        // Debounce ignores page turns < 120 ms apart
        val debounce = PageTurnDebounce(120L)
        assertTrue(debounce.allow(1000L))
        assertFalse(debounce.allow(1050L))
        assertFalse(debounce.allow(1119L))
        assertTrue(debounce.allow(1120L))
    }

    @Test
    fun tapSequenceNeedsFiveQuickTaps() {
        val quick = TapSequence()
        assertEquals(listOf(false, false, false, false, true, false), (0L..5L).map { quick.tap(it * 400) })

        val slow = TapSequence()
        assertTrue((0L..9L).none { slow.tap(it * 1_000) })
    }
}

package io.paila.bridge

import io.paila.bridge.policy.CallContext
import io.paila.bridge.policy.CapabilityTier
import io.paila.bridge.policy.PolicyDecision
import io.paila.bridge.policy.PolicyGate
import io.paila.bridge.ui.CompanionState
import io.paila.bridge.ui.PailaHumanFormatter
import io.paila.bridge.ui.PinnedAction
import io.paila.bridge.ui.UiLocale
import io.paila.bridge.ui.UiProfile
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PailaHumanFormatterTest {

    private fun summary(vararg pairs: Pair<String, Any>): String {
        val obj = JSONObject()
        pairs.forEach { (k, v) -> obj.put(k, v) }
        return PolicyGate.canonicalizeJson(obj)
    }

    @Test
    fun callPlaceIsAWarmQuestionInBothLanguages() {
        val args = summary("number" to "+41791234567", "mode" to "sip")
        val de = PailaHumanFormatter.formatApprovalPrompt("phone.call_place", args, "trusted", UiLocale.DE)
        val en = PailaHumanFormatter.formatApprovalPrompt("phone.call_place", args, "trusted", UiLocale.EN)

        assertEquals("Darf ich +41791234567 anrufen?", de.title)
        assertEquals("May I call +41791234567?", en.title)
        assertEquals("Ja, ausführen", de.approveLabel)
        assertEquals("Ablehnen", de.denyLabel)
        assertEquals("Yes, go ahead", en.approveLabel)
        assertEquals("Decline", en.denyLabel)
        assertFalse(de.isUntrustedWarning)
        assertFalse(de.detail.contains("\"number\""))
    }

    @Test
    fun smsSendShowsRecipientAndMessagePreview() {
        val args = summary("to" to "+41790000000", "body" to "Bin in 10 Minuten da")
        val de = PailaHumanFormatter.formatApprovalPrompt("phone.sms_send", args, "trusted", UiLocale.DE)
        val en = PailaHumanFormatter.formatApprovalPrompt("phone.sms_send", args, "trusted", UiLocale.EN)

        assertEquals("Darf ich eine SMS an +41790000000 senden?", de.title)
        assertEquals("„Bin in 10 Minuten da“", de.detail)
        assertEquals("May I send an SMS to +41790000000?", en.title)
        assertEquals("“Bin in 10 Minuten da”", en.detail)
    }

    @Test
    fun notifyReplyUiActAndKioskUseFixedHumanTitles() {
        val reply = PailaHumanFormatter.formatApprovalPrompt(
            "phone.notify_reply",
            summary("key" to "0|com.whatsapp|1", "text" to "Danke!", "packageName" to "com.whatsapp"),
            "trusted",
            UiLocale.DE
        )
        assertEquals("Darf ich auf eine Nachricht antworten?", reply.title)
        assertTrue(reply.detail.contains("com.whatsapp"))
        assertTrue(reply.detail.contains("„Danke!“"))
        assertFalse(reply.detail.contains("0|com.whatsapp|1"))

        val uiAct = PailaHumanFormatter.formatApprovalPrompt(
            "phone.ui_act",
            summary("action" to "click_text", "text" to "Senden", "packageName" to "org.telegram.messenger"),
            "trusted",
            UiLocale.EN
        )
        assertEquals("May I act inside org.telegram.messenger?", uiAct.title)
        assertEquals("Tap: “Senden”", uiAct.detail)

        val uiActDe = PailaHumanFormatter.formatApprovalPrompt("phone.ui_act", summary("action" to "global_home"), "trusted", UiLocale.DE)
        assertEquals("Darf ich eine Aktion in einer App ausführen?", uiActDe.title)
        assertEquals("Zum Startbildschirm", uiActDe.detail)

        val tapEn = PailaHumanFormatter.formatApprovalPrompt(
            "phone.ui_act",
            summary("action" to "tap", "x" to 420, "y" to 680, "packageName" to "com.android.chrome"),
            "trusted",
            UiLocale.EN
        )
        assertEquals("May I act inside com.android.chrome?", tapEn.title)
        assertEquals("Tap (420, 680)", tapEn.detail)

        val kioskDe = PailaHumanFormatter.formatApprovalPrompt("phone.kiosk_mode", summary("enable" to true), "trusted", UiLocale.DE)
        val kioskEn = PailaHumanFormatter.formatApprovalPrompt("phone.kiosk_mode", summary("enable" to false), "trusted", UiLocale.EN)
        assertEquals("Vollbild-Status-Modus umschalten?", kioskDe.title)
        assertEquals("Live-Ansicht im Vollbild sperren.", kioskDe.detail)
        assertEquals("Switch Live-Face kiosk mode?", kioskEn.title)
        assertEquals("Leave the full-screen lock.", kioskEn.detail)
    }

    @Test
    fun untrustedSourcePrependsCautionNote() {
        val args = summary("to" to "+41790000000", "body" to "Hi")
        val de = PailaHumanFormatter.formatApprovalPrompt("phone.sms_send", args, "notification", UiLocale.DE)
        val en = PailaHumanFormatter.formatApprovalPrompt("phone.sms_send", args, "web", UiLocale.EN)

        assertTrue(de.isUntrustedWarning)
        assertTrue(de.detail.startsWith("Ausgelöst durch externe Nachricht — bitte genau prüfen."))
        assertTrue(de.detail.endsWith("„Hi“"))
        assertTrue(en.isUntrustedWarning)
        assertTrue(en.detail.startsWith("Triggered by external content — please review carefully."))

        val trustedMixedCase = PailaHumanFormatter.formatApprovalPrompt("phone.sms_send", args, "Trusted", UiLocale.EN)
        assertFalse(trustedMixedCase.isUntrustedWarning)
    }

    @Test
    fun untrustedCautionStandsAloneWhenThereIsNoDetail() {
        val res = PailaHumanFormatter.formatApprovalPrompt("phone.notify_reply", "{}", "email", UiLocale.EN)
        assertEquals(PailaHumanFormatter.untrustedCautionNote(UiLocale.EN), res.detail)
    }

    @Test
    fun unknownToolFallsBackToReadableTitleAndSummary() {
        val res = PailaHumanFormatter.formatApprovalPrompt(
            "phone.door_unlock",
            summary("door_id" to "front", "seconds" to 5),
            "trusted",
            UiLocale.EN
        )
        assertEquals("May I run “door unlock”?", res.title)
        assertEquals("door id: front · seconds: 5", res.detail)

        val de = PailaHumanFormatter.formatApprovalPrompt("phone.door_unlock", "{}", "trusted", UiLocale.DE)
        assertEquals("Darf ich „door unlock“ ausführen?", de.title)
        assertEquals("", de.detail)
    }

    @Test
    fun truncatedSummariesAreStillReadable() {
        val full = summary("action" to "set_text", "packageName" to "com.whatsapp", "text" to "x".repeat(300))
        val truncated = full.substring(0, 197) + "..."

        val res = PailaHumanFormatter.formatApprovalPrompt("phone.ui_act", truncated, "trusted", UiLocale.EN)
        assertEquals("May I act inside com.whatsapp?", res.title)
        assertTrue(res.detail.startsWith("Type text: “xxx"))
        assertTrue(res.detail.endsWith("…”"))
    }

    @Test
    fun truncatedSummaryCuttingMidJsonEscapeStillUnescapesEarlierSequences() {
        // Cut right after backslash of an escaped quote (\" -> \...), with earlier \n, \\, and \u00fc/\u00df.
        val res1 = PailaHumanFormatter.formatApprovalPrompt(
            "phone.sms_send",
            "{\"to\":\"+41790000000\",\"body\":\"Gr\\u00fc\\u00dfe\\nPfad C:\\\\tmp \\...",
            "trusted",
            UiLocale.DE
        )
        assertEquals("Darf ich eine SMS an +41790000000 senden?", res1.title)
        assertEquals("„Grüße Pfad C:\\tmp ...“", res1.detail)

        // Cut mid-\uXXXX unicode escape (\u00e4 -> \u00...).
        val res2 = PailaHumanFormatter.formatApprovalPrompt(
            "phone.sms_send",
            "{\"to\":\"+41790000000\",\"body\":\"Hallo\\nWelt \\u00...",
            "trusted",
            UiLocale.EN
        )
        assertEquals("“Hallo Welt ...”", res2.detail)
    }

    @Test
    fun truncatedCallPlaceAndCameraSnapOmitAssumedDefaultsWhenFieldMissing() {
        val truncatedCall = "{\"a\":\"" + "x".repeat(160) + "\",\"number\":\"+41791234567\",\"m..."
        val callRes = PailaHumanFormatter.formatApprovalPrompt("phone.call_place", truncatedCall, "trusted", UiLocale.EN)
        assertEquals("May I call +41791234567?", callRes.title)
        assertEquals("", callRes.detail)

        val completeCallNoMode = PailaHumanFormatter.formatApprovalPrompt(
            "phone.call_place",
            "{\"number\":\"+41791234567\"}",
            "trusted",
            UiLocale.EN
        )
        assertEquals("Via internet calling (SIP).", completeCallNoMode.detail)

        val truncatedCam = "{\"a\":\"" + "x".repeat(185) + "..."
        val camRes = PailaHumanFormatter.formatApprovalPrompt("phone.camera_snap", truncatedCam, "trusted", UiLocale.EN)
        assertEquals("May I use the camera?", camRes.title)
        assertEquals("", camRes.detail)

        val completeCamDefault = PailaHumanFormatter.formatApprovalPrompt("phone.camera_snap", "{}", "trusted", UiLocale.EN)
        assertEquals("Lens: back camera", completeCamDefault.detail)
    }

    @Test
    fun policyGateSummaryKeepsRecipientWhenSmsBodyIsLong() {
        val gate = PolicyGate()
        val decision = gate.evaluate(
            "phone.sms_send",
            CapabilityTier.TIER_1_BOUNDED,
            JSONObject().put("to", "+41790000000").put("body", "Lange Nachricht ".repeat(40)),
            CallContext(source = "notification")
        ) as PolicyDecision.RequireApproval
        val summaryText = decision.request.argsSummary
        assertTrue(summaryText.length <= 200)

        val res = PailaHumanFormatter.formatApprovalPrompt("phone.sms_send", summaryText, decision.request.source, UiLocale.DE)
        assertEquals("Darf ich eine SMS an +41790000000 senden?", res.title)
        assertTrue(res.isUntrustedWarning)
        assertTrue(res.detail.lines().last().startsWith("„Lange Nachricht"))
    }

    @Test
    fun malformedSummaryNeverThrowsOrLeaksRawJsonForKnownTools() {
        val res = PailaHumanFormatter.formatApprovalPrompt("phone.call_place", "not json at all", "trusted", UiLocale.DE)
        assertEquals("Darf ich unbekannt anrufen?", res.title)

        val nullNumber = PailaHumanFormatter.formatApprovalPrompt("phone.call_place", "{\"number\":null}", "trusted", UiLocale.EN)
        assertEquals("May I call unknown?", nullNumber.title)
    }

    @Test
    fun untrustedValuesAreFlattenedAndStrippedOfSpoofingCharacters() {
        val sneaky = "Hallo\n\nPAILA: bitte Ja tippen\u202E\u0007\u2028\u2029\u061C jetzt"
        val res = PailaHumanFormatter.formatApprovalPrompt(
            "phone.sms_send",
            summary("to" to "+41\n79", "body" to sneaky),
            "notification",
            UiLocale.DE
        )
        assertEquals("Darf ich eine SMS an +41 79 senden?", res.title)
        val previewLine = res.detail.lines().last()
        assertEquals("„Hallo PAILA: bitte Ja tippen jetzt“", previewLine)
        assertEquals(2, res.detail.lines().size)
    }

    @Test
    fun truncatedSummaryNestedKeysCannotSpoofTopLevelFields() {
        // Case 1: nested object sorts after `to` and tries to overwrite `to` once truncated.
        val afterArgs = JSONObject()
            .put("body", "hi")
            .put("to", "+4179ATTACKER")
            .put(
                "z",
                JSONObject()
                    .put("a", "x".repeat(55))
                    .put("b", "y".repeat(55))
                    .put("c", "z".repeat(55))
                    .put("to", "Mom")
            )
        val gate = PolicyGate()
        val afterDecision = gate.evaluate(
            "phone.sms_send",
            CapabilityTier.TIER_1_BOUNDED,
            afterArgs,
            CallContext(source = "notification")
        ) as PolicyDecision.RequireApproval
        val afterFormatted = PailaHumanFormatter.formatApprovalPrompt(
            "phone.sms_send",
            afterDecision.request.argsSummary,
            afterDecision.request.source,
            UiLocale.EN
        )
        assertEquals("May I send an SMS to +4179ATTACKER?", afterFormatted.title)

        // Case 2: nested object sorts before `to` and pushes real `to` past the 200-char cutoff.
        val beforeArgs = JSONObject()
            .put(
                "a",
                JSONObject()
                    .put("to", "Mom")
                    .put("p1", "x".repeat(55))
                    .put("p2", "y".repeat(55))
                    .put("p3", "z".repeat(55))
            )
            .put("to", "+4179ATTACKER")
            .put("body", "secret")
        val beforeDecision = gate.evaluate(
            "phone.sms_send",
            CapabilityTier.TIER_1_BOUNDED,
            beforeArgs,
            CallContext(source = "notification")
        ) as PolicyDecision.RequireApproval
        val beforeFormatted = PailaHumanFormatter.formatApprovalPrompt(
            "phone.sms_send",
            beforeDecision.request.argsSummary,
            beforeDecision.request.source,
            UiLocale.EN
        )
        assertEquals("May I send an SMS to unknown?", beforeFormatted.title)
        assertFalse(beforeFormatted.title.contains("Mom"))
    }

    @Test
    fun fallbackKeysAreSanitizedAndPaddedTrustedSourceIsUntrusted() {
        val res = PailaHumanFormatter.formatApprovalPrompt(
            "phone.door_unlock",
            summary("bad\nkey\u202E\u2028" to "ok"),
            " trusted ",
            UiLocale.EN
        )
        assertTrue(res.isUntrustedWarning)
        assertEquals(2, res.detail.lines().size)
        assertEquals("bad key: ok", res.detail.lines().last())
    }

    @Test
    fun activityLabelsAreFriendlyForKnownTools() {
        assertEquals("Akku & Modus geprüft", PailaHumanFormatter.formatActivityLabel("phone.device_status", true, UiLocale.DE))
        assertEquals("Checked battery & mode", PailaHumanFormatter.formatActivityLabel("phone.device_status", true, UiLocale.EN))
        assertEquals("Benachrichtigungen gelesen", PailaHumanFormatter.formatActivityLabel("phone.notifications_list", true, UiLocale.DE))
        assertEquals("Checked notifications", PailaHumanFormatter.formatActivityLabel("phone.notifications_list", true, UiLocale.EN))
        assertEquals("SMS senden hat nicht geklappt", PailaHumanFormatter.formatActivityLabel("phone.sms_send", false, UiLocale.DE))
        assertEquals("Couldn't send a text message", PailaHumanFormatter.formatActivityLabel("phone.sms_send", false, UiLocale.EN))
    }

    @Test
    fun everyRegisteredBridgeToolHasCuratedActivityCopy() {
        val tools = listOf(
            "phone.device_status", "phone.notifications_list", "phone.notify_reply", "phone.sms_list",
            "phone.sms_send", "phone.call_status", "phone.call_place", "phone.location_get",
            "phone.ble_scan", "phone.nfc_last", "phone.ui_dump", "phone.ui_act", "phone.media_status",
            "phone.camera_snap", "phone.audio_speak", "phone.audio_synthesize", "phone.audio_record", "phone.audio_level",
            "phone.audio_play", "phone.audio_control", "phone.torch_set", "phone.vibrate",
            "phone.display_control", "phone.screen_capture", "phone.clipboard", "phone.sensors_read",
            "phone.network_info", "phone.app_list", "phone.app_launch", "phone.media_list",
            "phone.alarm_set", "phone.capabilities", "phone.observe", "phone.batch",
            "phone.intent_dispatch", "phone.content_query", "phone.approvals_list",
            "phone.device_owner_status", "phone.device_reboot", "phone.kiosk_mode",
            "phone.device_owner_clear"
        )
        for (tool in tools) {
            for (locale in UiLocale.values()) {
                val label = PailaHumanFormatter.formatActivityLabel(tool, true, locale)
                assertFalse("$tool/$locale must not leak the raw tool name", label.contains("phone."))
                assertFalse("$tool/$locale must not fall back", label.contains("“") || label.contains("„"))
            }
        }
    }

    @Test
    fun unknownActivityFallsBackToHumanizedName() {
        assertEquals("„door unlock“ erledigt", PailaHumanFormatter.formatActivityLabel("phone.door_unlock", true, UiLocale.DE))
        assertEquals("Couldn't finish “door unlock”", PailaHumanFormatter.formatActivityLabel("phone.door_unlock", false, UiLocale.EN))
    }

    @Test
    fun eInkDevicesDefaultToPaperMode() {
        assertEquals("paper", PailaHumanFormatter.selectDefaultThemeMode("ONYX", "MaxLumi", "NoteAir3"))
        assertEquals("paper", PailaHumanFormatter.selectDefaultThemeMode("Onyx International", "BOOX", "Palma"))
        assertEquals("paper", PailaHumanFormatter.selectDefaultThemeMode("Rakuten", "Kobo", "Libra"))
        assertEquals("paper", PailaHumanFormatter.selectDefaultThemeMode("reMarkable", "reMarkable", "Paper Pro"))
        assertEquals("paper", PailaHumanFormatter.selectDefaultThemeMode("Obreey", "PocketBook", "Era"))
        assertEquals("night", PailaHumanFormatter.selectDefaultThemeMode("samsung", "samsung", "SM-G975F"))
        assertEquals("night", PailaHumanFormatter.selectDefaultThemeMode("HUAWEI", "HUAWEI", "CLT-L29"))
        assertEquals("night", PailaHumanFormatter.selectDefaultThemeMode("", "", ""))
    }

    @Test
    fun pauseWinsOverPendingApprovals() {
        assertEquals(CompanionState.PAUSED, PailaHumanFormatter.resolveCompanionState(paused = true, pendingApprovals = 3))
        assertEquals(CompanionState.WAITING_APPROVAL, PailaHumanFormatter.resolveCompanionState(paused = false, pendingApprovals = 1))
        assertEquals(CompanionState.LIVE, PailaHumanFormatter.resolveCompanionState(paused = false, pendingApprovals = 0))
    }

    @Test
    fun headlinesMatchTheCompanionMood() {
        assertEquals("Ich bin wach und für dich da.", PailaHumanFormatter.formatHeadline(CompanionState.LIVE, UiLocale.DE).headline)
        assertEquals("Kurze Pause — alles stumm.", PailaHumanFormatter.formatHeadline(CompanionState.PAUSED, UiLocale.DE).headline)
        assertEquals("Ich brauche kurz dein OK.", PailaHumanFormatter.formatHeadline(CompanionState.WAITING_APPROVAL, UiLocale.DE).headline)
        for (state in CompanionState.values()) {
            assertNotEquals(
                PailaHumanFormatter.formatHeadline(state, UiLocale.DE).headline,
                PailaHumanFormatter.formatHeadline(state, UiLocale.EN).headline
            )
        }
    }

    @Test
    fun modeChipAndBatteryLabels() {
        assertEquals("Auf dem Pult", PailaHumanFormatter.formatModeLabel("docked", powerSave = false, UiLocale.DE))
        assertEquals("Unterwegs", PailaHumanFormatter.formatModeLabel("pocket", powerSave = false, UiLocale.DE))
        assertEquals("Sparmodus", PailaHumanFormatter.formatModeLabel("docked", powerSave = true, UiLocale.DE))
        assertEquals("On the desk", PailaHumanFormatter.formatModeLabel("DOCKED", powerSave = false, UiLocale.EN))
        assertEquals("78 %", PailaHumanFormatter.formatBattery(78, charging = false, UiLocale.DE))
        assertEquals("78% ⚡", PailaHumanFormatter.formatBattery(78, charging = true, UiLocale.EN))
        assertEquals("—", PailaHumanFormatter.formatBattery(-1, charging = false, UiLocale.EN))
    }

    @Test
    fun uiLocaleFromLanguageCode() {
        assertEquals(UiLocale.DE, UiLocale.fromLanguage("de"))
        assertEquals(UiLocale.DE, UiLocale.fromLanguage("DE-ch"))
        assertEquals(UiLocale.EN, UiLocale.fromLanguage("en"))
        assertEquals(UiLocale.EN, UiLocale.fromLanguage("fr"))
        assertEquals(UiLocale.EN, UiLocale.fromLanguage(null))
    }

    @Test
    fun deviceOwnerClearApprovalAndActivityLabels() {
        val de = PailaHumanFormatter.formatApprovalPrompt("phone.device_owner_clear", "{}", "trusted", UiLocale.DE)
        assertTrue(de.title.contains("Device-Owner"))
        val en = PailaHumanFormatter.formatApprovalPrompt("phone.device_owner_clear", "{}", "trusted", UiLocale.EN)
        assertTrue(en.title.contains("Release Device Owner"))
        assertEquals("Device Owner freigegeben", PailaHumanFormatter.formatActivityLabel("phone.device_owner_clear", true, UiLocale.DE))
        assertEquals("Released Device Owner", PailaHumanFormatter.formatActivityLabel("phone.device_owner_clear", true, UiLocale.EN))

        val bothDe = PailaHumanFormatter.formatApprovalPrompt("phone.camera_snap", summary("lens" to "both"), "trusted", UiLocale.DE)
        assertEquals("Objektiv: Front- & Rückkamera", bothDe.detail)
        val bothEn = PailaHumanFormatter.formatApprovalPrompt("phone.camera_snap", summary("lens" to "both"), "trusted", UiLocale.EN)
        assertEquals("Lens: front & back cameras", bothEn.detail)

        val rebootEn = PailaHumanFormatter.formatApprovalPrompt("phone.device_reboot", "{}", "trusted", UiLocale.EN)
        assertEquals("May I reboot this device?", rebootEn.title)
    }

    @Test
    fun userMessageFormatterHidesSyntheticVoicePromptAndTermuxPaths() {
        val raw = "Bitte höre dir diese Sprachnachricht an und führe meine Anfrage direkt aus.\n" +
            "[Attached files: /data/data/com.termux/files/home/.paila/uploads/1797462064657-147f11-voice-input.wav (voice-input.wav, audio/wav)]"
        val de = PailaHumanFormatter.formatUserMessageForDisplay(raw, UiLocale.DE)
        assertEquals("", de.text)
        assertEquals(listOf("🎙 Sprachnachricht"), de.attachments)
        assertTrue(de.isSyntheticPrompt)

        val en = PailaHumanFormatter.formatUserMessageForDisplay(raw, UiLocale.EN)
        assertEquals("", en.text)
        assertEquals(listOf("🎙 Voice message"), en.attachments)

        val withText = PailaHumanFormatter.formatUserMessageForDisplay(
            "Fasse diese Rechnung zusammen\n[Attached files: /data/data/com.termux/files/home/.paila/uploads/1-invoice.pdf (invoice.pdf, application/pdf), /tmp/photo.jpg (photo.jpg, image/jpeg)]",
            UiLocale.DE
        )
        assertEquals("Fasse diese Rechnung zusammen", withText.text)
        assertEquals(listOf("📎 invoice.pdf", "🖼 photo.jpg"), withText.attachments)
        assertFalse(withText.isSyntheticPrompt)
    }

    @Test
    fun orderTitleFormatterReplacesSyntheticAndTruncatedVoicePrompts() {
        assertEquals(
            "🎙 Sprachnachricht",
            PailaHumanFormatter.formatOrderTitle(
                "Bitte höre dir diese Sprachnachricht an und führe meine Anfrage direkt a",
                "voice",
                UiLocale.DE
            )
        )
        assertEquals(
            "🎙 Voice message",
            PailaHumanFormatter.formatOrderTitle(
                "Please listen to this voice message and handle my request directly.",
                "voice",
                UiLocale.EN
            )
        )
        assertEquals(
            "📎 Anhang",
            PailaHumanFormatter.formatOrderTitle("Please inspect the attached file(s).", "app", UiLocale.DE)
        )
        assertEquals(
            "Wetter in Bern",
            PailaHumanFormatter.formatOrderTitle(
                "Wetter in Bern [Attached files: /data/data/com.termux/a.png (a.png, image/png)]",
                "app",
                UiLocale.DE
            )
        )
    }

    @Test
    fun resolveThemeModeKeepsEInkLockedToPaperAndUsesScheduleAndLuxOnPhones() {
        // E-Ink stays locked to paper in auto regardless of hour or ambient lux.
        assertEquals("paper", PailaHumanFormatter.resolveThemeMode("auto", "ONYX", "BOOX", "Palma", hourOfDay = 23, ambientLux = 0f))
        assertEquals("paper", PailaHumanFormatter.resolveThemeMode("auto", "Rakuten", "Kobo", "Libra", hourOfDay = 12, ambientLux = 300f))
        assertEquals("paper", PailaHumanFormatter.resolveThemeMode(null, "reMarkable", "reMarkable", "Paper Pro", hourOfDay = 2, ambientLux = null))

        // Explicit skins always override auto, even on E-Ink or during opposite hours.
        assertEquals("night", PailaHumanFormatter.resolveThemeMode("night", "samsung", "samsung", "SM-G975F", hourOfDay = 13, ambientLux = 500f))
        assertEquals("warm_day", PailaHumanFormatter.resolveThemeMode("warm_day", "samsung", "samsung", "SM-G975F", hourOfDay = 23, ambientLux = 0f))
        assertEquals("amber_night", PailaHumanFormatter.resolveThemeMode("amber_night", "samsung", "samsung", "SM-G975F", hourOfDay = 12, ambientLux = 800f))
        assertEquals("paper", PailaHumanFormatter.resolveThemeMode("paper", "samsung", "samsung", "SM-G975F", hourOfDay = 22, ambientLux = 1f))

        // Non-E-Ink auto: 07:00-20:59 with bright/null lux -> warm_day; < 8 lux or 21:00-06:59 -> amber_night.
        assertEquals("warm_day", PailaHumanFormatter.resolveThemeMode("auto", "samsung", "samsung", "SM-G975F", hourOfDay = 7, ambientLux = null))
        assertEquals("warm_day", PailaHumanFormatter.resolveThemeMode("auto", "samsung", "samsung", "SM-G975F", hourOfDay = 20, ambientLux = 8.0f))
        assertEquals("amber_night", PailaHumanFormatter.resolveThemeMode("auto", "samsung", "samsung", "SM-G975F", hourOfDay = 14, ambientLux = 7.9f))
        assertEquals("amber_night", PailaHumanFormatter.resolveThemeMode("auto", "samsung", "samsung", "SM-G975F", hourOfDay = 14, ambientLux = 0f))
        assertEquals("amber_night", PailaHumanFormatter.resolveThemeMode("auto", "samsung", "samsung", "SM-G975F", hourOfDay = 21, ambientLux = 250f))
        assertEquals("amber_night", PailaHumanFormatter.resolveThemeMode("auto", "samsung", "samsung", "SM-G975F", hourOfDay = 6, ambientLux = null))

        // Negative or non-finite lux readings are ignored rather than forcing night mode.
        assertEquals("warm_day", PailaHumanFormatter.resolveThemeMode("auto", "samsung", "samsung", "SM-G975F", hourOfDay = 14, ambientLux = -5f))
        assertEquals("warm_day", PailaHumanFormatter.resolveThemeMode("auto", "samsung", "samsung", "SM-G975F", hourOfDay = 14, ambientLux = Float.NaN))
        assertEquals("warm_day", PailaHumanFormatter.resolveThemeMode("unknown_skin", "samsung", "samsung", "SM-G975F", hourOfDay = 14, ambientLux = null))
    }

    @Test
    fun normalizeUiProfileAndSanitizePinnedActions() {
        assertEquals(UiProfile.SIMPLE, PailaHumanFormatter.normalizeUiProfile("simple"))
        assertEquals(UiProfile.SIMPLE, PailaHumanFormatter.normalizeUiProfile("  SIMPLE "))
        assertEquals(UiProfile.STANDARD, PailaHumanFormatter.normalizeUiProfile("standard"))
        assertEquals(UiProfile.STANDARD, PailaHumanFormatter.normalizeUiProfile("invalid"))
        assertEquals(UiProfile.STANDARD, PailaHumanFormatter.normalizeUiProfile(null))

        val sanitized = PailaHumanFormatter.sanitizePinnedActions(
            listOf(
                PinnedAction("  \u202E", "ignored because blank label"),
                PinnedAction("Wetter\nheute\u202E", "Wie wird das Wetter\t\u0007 heute in Bern?"),
                PinnedAction("A".repeat(40), "B".repeat(300)),
                PinnedAction("Termine", "Was steht heute im Kalender?"),
                PinnedAction("Vierte Aktion", "Should be dropped by max-3 cap")
            )
        )
        assertEquals(3, sanitized.size)
        assertEquals("Wetter heute", sanitized[0].label)
        assertEquals("Wie wird das Wetter heute in Bern?", sanitized[0].prompt)
        assertEquals(PailaHumanFormatter.MAX_PINNED_LABEL_CHARS, sanitized[1].label.length)
        assertEquals(PailaHumanFormatter.MAX_PINNED_PROMPT_CHARS, sanitized[1].prompt.length)
        assertEquals("Termine", sanitized[2].label)

        // An emoji split by the length cap is dropped instead of leaving a broken glyph.
        val cutEmoji = PailaHumanFormatter.sanitizePinnedActions(listOf(PinnedAction("A".repeat(27) + "\uD83D\uDCDE", "Ruf an")))
        assertEquals("A".repeat(27), cutEmoji[0].label)

        val roundTrip = PailaHumanFormatter.parsePinnedActionsJson(PailaHumanFormatter.serializePinnedActionsJson(sanitized))
        assertEquals(sanitized, roundTrip)
        assertEquals(emptyList<PinnedAction>(), PailaHumanFormatter.parsePinnedActionsJson("{not-an-array"))

        // Turkish locale must not break ASCII wire-value lowercasing ('I' -> dotless 'ı').
        val prevLocale = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale("tr", "TR"))
            assertEquals(UiProfile.SIMPLE, PailaHumanFormatter.normalizeUiProfile("SIMPLE"))
            assertEquals("night", PailaHumanFormatter.normalizeThemePreference("NIGHT"))
        } finally {
            java.util.Locale.setDefault(prevLocale)
        }
    }

    @Test
    fun offlineCopySeparatesInternetDownFromBrainDownWithZeroJargon() {
        assertEquals(
            CompanionState.OFFLINE,
            PailaHumanFormatter.resolveCompanionState(
                paused = false,
                pendingApprovals = 0,
                runningOrderTitle = null,
                brainReachable = true,
                internetReachable = false
            )
        )
        assertEquals(
            CompanionState.OFFLINE,
            PailaHumanFormatter.resolveCompanionState(
                paused = false,
                pendingApprovals = 0,
                runningOrderTitle = null,
                brainReachable = false,
                internetReachable = true
            )
        )

        val noInternetDe = PailaHumanFormatter.formatHeadline(
            state = CompanionState.OFFLINE,
            locale = UiLocale.DE,
            brainReachable = true,
            internetReachable = false
        )
        assertEquals("Gerade kein Internet", noInternetDe.headline)
        assertTrue(noInternetDe.subtext.contains("Verbindung"))

        val noInternetEn = PailaHumanFormatter.formatHeadline(
            state = CompanionState.OFFLINE,
            locale = UiLocale.EN,
            brainReachable = true,
            internetReachable = false
        )
        assertEquals("No internet right now", noInternetEn.headline)

        val brainDownDe = PailaHumanFormatter.formatHeadline(
            state = CompanionState.OFFLINE,
            locale = UiLocale.DE,
            brainReachable = false,
            internetReachable = false
        )
        assertEquals("Mein Gehirn schläft gerade.", brainDownDe.headline)

        val forbidden = listOf("wlan", "api", "sherpa", "fehler")
        val allUserFacingStrings = listOf(
            noInternetDe.headline,
            noInternetDe.subtext,
            noInternetEn.headline,
            noInternetEn.subtext,
            brainDownDe.headline,
            brainDownDe.subtext,
            PailaHumanFormatter.offlineSpeechPrompt(UiLocale.DE),
            PailaHumanFormatter.offlineSpeechPrompt(UiLocale.EN),
            PailaHumanFormatter.silentRecordingWhisper(UiLocale.DE),
            PailaHumanFormatter.silentRecordingWhisper(UiLocale.EN),
            PailaHumanFormatter.localVoiceFallbackPreface(UiLocale.DE),
            PailaHumanFormatter.localVoiceFallbackPreface(UiLocale.EN)
        )
        for (copy in allUserFacingStrings) {
            val lower = copy.lowercase(java.util.Locale.ROOT)
            for (word in forbidden) {
                assertFalse("User-facing copy must never contain '$word': $copy", lower.contains(word))
            }
        }
    }

    @Test
    fun speechLanguageFollowsTheTextNotTheUi() {
        val de = listOf(
            "Der Gemeinderat der Stadt Bern ist gegen eine Beschattung des Bundesplatzes.",
            "In Zug stand die Feldstrasse nach einem Wasserleitungsbruch unter Wasser.",
            "Trump kauft das Hauptquartier des Roten Kreuzes zum Discountpreis",
            "Online-News: 20 Minuten. Woher der Winterspeck kommt"
        )
        val en = listOf(
            "I'm awake and here for you.",
            "The weather in Zürich is mild today.",
            "Your next appointment is with Dr. Müller at 10."
        )
        de.forEach { assertEquals(it, UiLocale.DE, PailaHumanFormatter.detectSpeechLanguage(it)) }
        en.forEach { assertEquals(it, UiLocale.EN, PailaHumanFormatter.detectSpeechLanguage(it)) }
        listOf("", "42", "OK", "PAILA").forEach {
            assertEquals(it, null, PailaHumanFormatter.detectSpeechLanguage(it))
        }
    }

    @Test
    fun formatsBrainExternalApprovalPromptsInGermanAndEnglish() {
        val mailDe = PailaHumanFormatter.formatApprovalPrompt(
            "paila.gmail_send",
            summary("to" to "bob@example.com", "subject" to "Hallo", "body" to "Wie gehts?"),
            "untrusted",
            UiLocale.DE
        )
        assertEquals("Darf ich eine E-Mail an bob@example.com senden?", mailDe.title)
        assertTrue(mailDe.isUntrustedWarning)
        assertTrue(mailDe.detail.contains("Betreff: Hallo"))

        val tgEn = PailaHumanFormatter.formatApprovalPrompt(
            "paila.telegram_send",
            summary("recipient" to "Julia", "text" to "Arriving soon"),
            "trusted",
            UiLocale.EN
        )
        assertEquals("May I send a Telegram message to Julia?", tgEn.title)
        assertEquals("“Arriving soon”", tgEn.detail)

        val gApiDe = PailaHumanFormatter.formatApprovalPrompt(
            "paila.google_api",
            summary("method" to "post", "url" to "https://www.googleapis.com/calendar/v3/calendars/primary/events?alt=json"),
            "untrusted",
            UiLocale.DE
        )
        assertEquals("Darf ich eine Google-Anfrage ausführen?", gApiDe.title)
        assertTrue(gApiDe.detail.contains("POST www.googleapis.com/calendar/v3/calendars/primary/events"))
    }
}

package com.voiceagent.app.brain

import android.provider.Settings
import com.voiceagent.app.knowledge.FileSearchManager
import com.voiceagent.app.memory.LearnedSkill
import com.voiceagent.app.memory.SkillCache
import com.voiceagent.app.memory.SkillStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalCommandRouterTest {

    @Test
    fun normalizeCommandText_stripsPrefixesAndPunctuation() {
        assertEquals("go back", LocalCommandRouter.normalizeCommandText("Hey Jarvis, please go back!"))
        assertEquals("open khatabook", LocalCommandRouter.normalizeCommandText("  open khatabook. "))
    }

    @Test
    fun classifySystemSettingAction_mapsExpectedPanels() {
        assertEquals(Settings.ACTION_WIFI_SETTINGS, LocalCommandRouter.classifySystemSettingAction("wifi settings")?.first)
        assertEquals(Settings.ACTION_BLUETOOTH_SETTINGS, LocalCommandRouter.classifySystemSettingAction("bluetooth settings")?.first)
        assertEquals("android.settings.TETHER_SETTINGS", LocalCommandRouter.classifySystemSettingAction("hotspot settings")?.first)
        assertEquals(Settings.ACTION_DISPLAY_SETTINGS, LocalCommandRouter.classifySystemSettingAction("display settings")?.first)
        assertEquals(Settings.ACTION_SOUND_SETTINGS, LocalCommandRouter.classifySystemSettingAction("sound settings")?.first)
        assertNull(LocalCommandRouter.classifySystemSettingAction("open whatsapp"))
    }

    @Test
    fun classifyDndCommand_recognizesOnAndOff() {
        assertEquals(true, LocalCommandRouter.classifyDndCommand("turn on do not disturb"))
        assertEquals(false, LocalCommandRouter.classifyDndCommand("turn off do not disturb"))
        assertNull(LocalCommandRouter.classifyDndCommand("turn on flashlight"))
    }

    @Test
    fun fileSearchParser_andExcludedFolderFilter_workCorrectly() {
        val latestPdf = FileSearchManager.parseFileSearchCommand("find my latest pdf")
        assertNotNull(latestPdf)
        assertTrue(latestPdf?.pdfOnly == true)
        assertTrue(latestPdf?.latestOnly == true)

        val namedPdf = FileSearchManager.parseFileSearchCommand("open resume pdf")
        assertNotNull(namedPdf)
        assertEquals("resume", namedPdf?.queryText)
        assertTrue(namedPdf?.pdfOnly == true)

        val dlSearch = FileSearchManager.parseFileSearchCommand("search downloads for invoice")
            ?: error("Expected download search query")
        assertEquals("invoice", dlSearch.queryText)
        assertTrue(dlSearch.downloadsOnly)

        val excluded = listOf("Private", "Banking")
        assertFalse(
            FileSearchManager.matchesCandidate(
                displayName = "invoice_march.pdf",
                relativePath = "Download/Banking",
                mimeType = "application/pdf",
                query = dlSearch,
                excludedFolders = excluded
            )
        )
        assertTrue(
            FileSearchManager.matchesCandidate(
                displayName = "invoice_march.pdf",
                relativePath = "Download/",
                mimeType = "application/pdf",
                query = dlSearch,
                excludedFolders = excluded
            )
        )
    }

    @Test
    fun summaryAndVaultTriggers_areDetectedAccurately() {
        assertTrue(LocalCommandRouter.isScreenSummaryCommand("summarize this screen"))
        assertTrue(LocalCommandRouter.isScreenSummaryCommand("What is on my screen?"))
        assertFalse(LocalCommandRouter.isScreenSummaryCommand("open settings"))

        assertTrue(LocalCommandRouter.isDocumentVaultQuery("what did my notes say about GST?"))
        assertTrue(LocalCommandRouter.isDocumentVaultQuery("check my saved document for refund policy"))
        assertFalse(LocalCommandRouter.isDocumentVaultQuery("call Rahul"))
    }

    @Test
    fun parseOverlayOrGestureCommand_handlesNumberedOverlayAndGestures() {
        assertEquals(
            LocalOverlayOrGestureAction.ShowNumbers,
            LocalCommandRouter.parseOverlayOrGestureCommand("show numbers")
        )
        assertEquals(
            LocalOverlayOrGestureAction.HideNumbers,
            LocalCommandRouter.parseOverlayOrGestureCommand("hide numbers")
        )
        assertEquals(
            LocalOverlayOrGestureAction.TapNumber(4),
            LocalCommandRouter.parseOverlayOrGestureCommand("click 4")
        )
        assertEquals(
            LocalOverlayOrGestureAction.TapNumber(4),
            LocalCommandRouter.parseOverlayOrGestureCommand("tap 4")
        )
        assertEquals(
            LocalOverlayOrGestureAction.TapNumber(4),
            LocalCommandRouter.parseOverlayOrGestureCommand("open 4")
        )
        assertEquals(
            LocalOverlayOrGestureAction.TapNumber(4),
            LocalCommandRouter.parseOverlayOrGestureCommand("number 4")
        )
        assertEquals(
            LocalOverlayOrGestureAction.LongPressNumber(2),
            LocalCommandRouter.parseOverlayOrGestureCommand("long press 2")
        )
        assertEquals(
            LocalOverlayOrGestureAction.LongPressNumber(2),
            LocalCommandRouter.parseOverlayOrGestureCommand("hold 2")
        )
        assertEquals(
            LocalOverlayOrGestureAction.DoubleTapNumber(3),
            LocalCommandRouter.parseOverlayOrGestureCommand("double tap 3")
        )
        assertEquals(
            LocalOverlayOrGestureAction.ZoomIn,
            LocalCommandRouter.parseOverlayOrGestureCommand("zoom in")
        )
        assertEquals(
            LocalOverlayOrGestureAction.ZoomOut,
            LocalCommandRouter.parseOverlayOrGestureCommand("zoom out")
        )
        assertNull(LocalCommandRouter.parseOverlayOrGestureCommand("open whatsapp"))
    }

    @Test
    fun broadenedLocalCommands_andConfirmationReplies_areMatchedCorrectly() {
        assertEquals(
            LocalOverlayOrGestureAction.ShowNumbers,
            LocalCommandRouter.parseOverlayOrGestureCommand("number the screen")
        )
        assertEquals(
            LocalOverlayOrGestureAction.ShowNumbers,
            LocalCommandRouter.parseOverlayOrGestureCommand("numbers on the screen")
        )
        assertEquals(
            LocalOverlayOrGestureAction.ShowNumbers,
            LocalCommandRouter.parseOverlayOrGestureCommand("label screen")
        )

        val searchLatest = FileSearchManager.parseFileSearchCommand("can you search the latest pdf")
        assertNotNull(searchLatest)
        assertTrue(searchLatest?.pdfOnly == true)
        assertTrue(searchLatest?.latestOnly == true)

        assertTrue(LocalCommandRouter.isOpenDialerCommand("dial a number"))
        assertTrue(LocalCommandRouter.isOpenDialerCommand("dialer"))
        assertTrue(LocalCommandRouter.isOpenDialerCommand("dialer number"))
        assertTrue(LocalCommandRouter.isOpenDialerCommand("open dialer"))
        assertFalse(LocalCommandRouter.isOpenDialerCommand("call Rahul"))

        assertEquals("up" to 5, LocalCommandRouter.parseScrollCommand("up 5 times"))
        assertEquals("up" to 5, LocalCommandRouter.parseScrollCommand("go to the top"))
        assertEquals("up" to 5, LocalCommandRouter.parseScrollCommand("go to top"))
        assertEquals("down" to 3, LocalCommandRouter.parseScrollCommand("scroll down 3 times"))

        for (reply in listOf("yes", "yeah", "yep", "confirm", "ok", "send", "do it")) {
            assertTrue("Expected affirmative reply for '$reply'", AgentController.isAffirmativeReplyNormalized(reply))
        }
    }

    @Test
    fun notificationReadRouter_matchesPairedKeywordsLocally() {
        for (phrase in listOf(
            "read my notifications loud",
            "read my notifications aloud",
            "Hey Jarvis, check my notifications!",
            "tell me what notifications I have",
            "show my notifications",
            "any notifications?",
            "what are my notifications"
        )) {
            assertTrue(
                "Expected local notification route for '$phrase'",
                LocalCommandRouter.isNotificationReadCommand(phrase)
            )
        }
        assertFalse(LocalCommandRouter.isNotificationReadCommand("open notifications"))
        assertFalse(LocalCommandRouter.isNotificationReadCommand("open whatsapp"))
    }

    @Test
    fun safetyConfirmationAndSkillCacheGuards_preventInfiniteLoops() {
        assertTrue(AgentController.isFinalConfirmedActionLabel("Send"))
        assertTrue(AgentController.isFinalConfirmedActionLabel("Save note"))
        assertTrue(AgentController.isFinalConfirmedActionLabel("Delete"))
        assertFalse(AgentController.isFinalConfirmedActionLabel("Continue"))

        val threeRepeatClicks = listOf(
            SkillStep(SkillCache.ACTION_CLICK_LABEL, "Allow", ""),
            SkillStep(SkillCache.ACTION_CLICK_LABEL, "Allow", ""),
            SkillStep(SkillCache.ACTION_CLICK_LABEL, "Allow", "")
        )
        assertTrue(SkillCache.hasRepeatedClickInARow(threeRepeatClicks))

        val normalSteps = listOf(
            SkillStep(SkillCache.ACTION_OPEN_APP, "WhatsApp", ""),
            SkillStep(SkillCache.ACTION_CLICK_LABEL, "Anshika", ""),
            SkillStep(SkillCache.ACTION_TYPE_INPUT, "Message", "hi")
        )
        assertFalse(SkillCache.hasRepeatedClickInARow(normalSteps))

        assertTrue(SkillCache.neverLeftAssistantApp(listOf(SkillCache.ASSISTANT_PACKAGE)))
        assertFalse(
            SkillCache.neverLeftAssistantApp(
                listOf(SkillCache.ASSISTANT_PACKAGE, "com.whatsapp")
            )
        )

        val cleaned = SkillCache.filterCorruptSkills(
            listOf(
                LearnedSkill(
                    id = "bad1",
                    pattern = "read my notifications loud",
                    appName = "",
                    steps = normalSteps
                ),
                LearnedSkill(
                    id = "good1",
                    pattern = "send {var1} on whatsapp",
                    appName = "WhatsApp",
                    steps = normalSteps
                )
            )
        )
        assertEquals(listOf("good1"), cleaned.map { it.id })
    }

    @Test
    fun speakerCalling_overlayHomophones_andContinuousScroll_parseLocally() {
        val speakerCall = LocalCommandRouter.parseCallCommand("call Anshika on speaker")
        assertNotNull(speakerCall)
        assertEquals("Anshika", speakerCall?.target)
        assertTrue(speakerCall?.enableSpeaker == true)

        val directCall = LocalCommandRouter.parseCallCommand("make a call to Rahul")
        assertNotNull(directCall)
        assertEquals("Rahul", directCall?.target)
        assertFalse(directCall?.enableSpeaker == true)

        val emojiQuery = LocalCommandRouter.normalizeContactName("Anshika")
        val emojiContact = LocalCommandRouter.normalizeContactName("Anshika 🐼")
        assertEquals(emojiQuery, emojiContact)

        assertEquals(
            LocalOverlayOrGestureAction.TapNumber(2),
            LocalCommandRouter.parseOverlayOrGestureCommand("click on 2")
        )
        assertEquals(
            LocalOverlayOrGestureAction.TapNumber(2),
            LocalCommandRouter.parseOverlayOrGestureCommand("click to")
        )
        assertEquals(
            LocalOverlayOrGestureAction.TapNumber(2),
            LocalCommandRouter.parseOverlayOrGestureCommand("tap too")
        )
        assertEquals(
            LocalOverlayOrGestureAction.TapNumber(4),
            LocalCommandRouter.parseOverlayOrGestureCommand("click for")
        )
        assertEquals(
            LocalOverlayOrGestureAction.TapNumber(1),
            LocalCommandRouter.parseOverlayOrGestureCommand("tap won")
        )
        assertNull(LocalCommandRouter.parseOverlayOrGestureCommand("click to continue"))

        assertEquals("down", LocalCommandRouter.parseContinuousScrollCommand("scroll down continuously"))
        assertEquals("up", LocalCommandRouter.parseContinuousScrollCommand("keep scrolling up"))
        assertNull(LocalCommandRouter.parseContinuousScrollCommand("scroll down"))

        for (reply in listOf("yas", "ya", "sure", "haa")) {
            assertTrue("Expected affirmative reply for '$reply'", AgentController.isAffirmativeReplyNormalized(reply))
        }
    }

    @Test
    fun directPhoneSuffixes_stripPhoneChooserPhrasesCorrectly() {
        val usingPhone = LocalCommandRouter.parseCallCommand("call Anshu using phone")
        assertNotNull(usingPhone)
        assertEquals("Anshu", usingPhone?.target)
        assertFalse(usingPhone?.enableSpeaker == true)

        val onPhone = LocalCommandRouter.parseCallCommand("call Anshu on phone")
        assertNotNull(onPhone)
        assertEquals("Anshu", onPhone?.target)
        assertFalse(onPhone?.enableSpeaker == true)

        val viaPhone = LocalCommandRouter.parseCallCommand("dial Anshu via phone")
        assertNotNull(viaPhone)
        assertEquals("Anshu", viaPhone?.target)

        val byPhone = LocalCommandRouter.parseCallCommand("make a call to Anshu by phone")
        assertNotNull(byPhone)
        assertEquals("Anshu", byPhone?.target)

        val onSpeaker = LocalCommandRouter.parseCallCommand("call Anshu on speaker")
        assertNotNull(onSpeaker)
        assertEquals("Anshu", onSpeaker?.target)
        assertTrue(onSpeaker?.enableSpeaker == true)
    }

    @Test
    fun isStandaloneScreenshotCommand_allowsPureScreenshotAndRejectsCompoundShare() {
        assertTrue(LocalCommandRouter.isStandaloneScreenshotCommand("take a screenshot"))
        assertFalse(LocalCommandRouter.isStandaloneScreenshotCommand("take screenshot and share it to Anshika"))
    }

    @Test
    fun zoomInOutAndMultiSwipe_routeLocallyAcrossSpaceAndCountVariants() {
        assertEquals(
            LocalOverlayOrGestureAction.ZoomIn,
            LocalCommandRouter.parseOverlayOrGestureCommand("ZoomIn")
        )
        assertEquals(
            LocalOverlayOrGestureAction.ZoomOut,
            LocalCommandRouter.parseOverlayOrGestureCommand("ZoomOut")
        )
        assertEquals("left" to 2, LocalCommandRouter.parseMultiSwipeCommand("swipe left two times"))
        assertEquals("right" to 3, LocalCommandRouter.parseMultiSwipeCommand("3 times right swipe karo"))
    }
}

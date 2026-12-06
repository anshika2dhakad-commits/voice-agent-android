package com.voiceagent.app.brain

import android.provider.Settings
import com.voiceagent.app.knowledge.FileSearchManager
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
}

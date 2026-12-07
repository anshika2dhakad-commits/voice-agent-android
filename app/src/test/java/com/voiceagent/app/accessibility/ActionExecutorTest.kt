package com.voiceagent.app.accessibility

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionExecutorTest {

    @Test
    fun backupTapGuard_rejectsBackupLabelsWhenIntentIsShareOrSend() {
        assertTrue(ActionExecutor.isMismatchedBackupTap("Back up now", "Tapping share button"))
        assertTrue(ActionExecutor.isMismatchedBackupTap("Backing up…", "Send photo to Anshika"))
        assertTrue(ActionExecutor.isMismatchedBackupTap("Back up", "Share selected photo"))

        assertFalse(ActionExecutor.isMismatchedBackupTap("Share", "Tapping share button"))
        assertFalse(ActionExecutor.isMismatchedBackupTap("Send", "Send photo"))
        assertFalse(ActionExecutor.isMismatchedBackupTap("Back up now", "User asked to back up photos"))
    }

    @Test
    fun screenshotFallback_buildsSecondsBasedMediaStoreQuery_andMatchesSystemShareLabel() {
        val captureStartMs = 1_765_000_123_456L
        val expectedMinSec = (captureStartMs / 1000L) - 5L

        val api34Spec = AgentAccessibilityService.buildMediaStoreScreenshotQuerySpec(
            captureStartTimeMs = captureStartMs,
            sdkInt = 34
        )
        assertEquals(expectedMinSec, api34Spec.minEpochSec)
        assertTrue(api34Spec.selection.contains("date_added >= ?", ignoreCase = true))
        assertTrue(api34Spec.selection.contains("date_modified >= ?", ignoreCase = true))
        assertTrue(api34Spec.selection.contains("is_pending = 0", ignoreCase = true))
        assertArrayEquals(arrayOf(expectedMinSec.toString(), expectedMinSec.toString()), api34Spec.selectionArgs)
        assertTrue(api34Spec.sortOrder.contains("DESC"))

        val api28Spec = AgentAccessibilityService.buildMediaStoreScreenshotQuerySpec(
            captureStartTimeMs = captureStartMs,
            sdkInt = 28
        )
        assertFalse(api28Spec.selection.contains("is_pending", ignoreCase = true))

        assertTrue(AgentAccessibilityService.isSystemScreenshotShareLabel("Share"))
        assertTrue(AgentAccessibilityService.isSystemScreenshotShareLabel("Share screenshot"))
        assertFalse(AgentAccessibilityService.isSystemScreenshotShareLabel("Back up now"))
        assertFalse(AgentAccessibilityService.isSystemScreenshotShareLabel("Edit"))
    }

    @Test
    fun mediaTapGuard_blocksMediaClicksWhenAimingForMessageInput() {
        assertTrue(ActionExecutor.isMismatchedMediaTapForInput("Enlarge photo", "Tap message input box"))
        assertTrue(ActionExecutor.isMismatchedMediaTapForInput("Photo", "Focus text field to type message"))
        assertTrue(ActionExecutor.isMismatchedMediaTapForInput("Video", "Click input box"))

        assertFalse(ActionExecutor.isMismatchedMediaTapForInput("Message", "Tap message input box"))
        assertFalse(ActionExecutor.isMismatchedMediaTapForInput("Photo", "Open first photo to share"))
    }
}

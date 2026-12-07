package com.voiceagent.app.accessibility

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
}

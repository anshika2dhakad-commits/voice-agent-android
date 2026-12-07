package com.voiceagent.app.brain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskDecomposerTest {

    @Test
    fun decompose_splitsClearMultiStepCommandsLocally_andFallsBackOtherwise() {
        val decomposer = TaskDecomposer()

        val regexOutcome = decomposer.decompose("open YouTube and search for Kotlin tutorials")
        assertTrue(regexOutcome is DecompositionOutcome.RegexSplit)
        val regexTasks = (regexOutcome as DecompositionOutcome.RegexSplit).subTasks
        assertEquals(SubTaskType.OPEN_APP, regexTasks[0].type)
        assertEquals("YouTube", regexTasks[0].target)
        assertEquals(SubTaskType.SEARCH_AND_SELECT, regexTasks[1].type)
        assertEquals("Kotlin tutorials", regexTasks[1].query)

        val complexOutcome = decomposer.decompose("open Amazon and compare wireless mouse prices under 1000")
        assertTrue(complexOutcome is DecompositionOutcome.FallbackToCloud)
    }

    @Test
    fun decompose_andParseScreenshotShare_routesEnglishAndHinglishCommands() {
        val decomposer = TaskDecomposer()

        val outcome = decomposer.decompose("take screenshot and share it to Anshika")
        assertTrue(outcome is DecompositionOutcome.RegexSplit)
        val tasks = (outcome as DecompositionOutcome.RegexSplit).subTasks
        assertEquals(1, tasks.size)
        assertEquals(SubTaskType.SCREENSHOT_AND_SHARE, tasks[0].type)
        assertEquals("Anshika", tasks[0].target)
        assertEquals("WhatsApp", tasks[0].query)

        val telegramReq = TaskDecomposer.parseScreenshotAndShareCommand("take screenshot and send it to Anshu on Telegram")
        assertNotNull(telegramReq)
        assertEquals("Anshu", telegramReq?.contact)
        assertEquals("Telegram", telegramReq?.appName)

        val hinglishReq = TaskDecomposer.parseScreenshotAndShareCommand("screenshot lekar Anshika ko bhejo")
        assertNotNull(hinglishReq)
        assertEquals("Anshika", hinglishReq?.contact)
    }
}

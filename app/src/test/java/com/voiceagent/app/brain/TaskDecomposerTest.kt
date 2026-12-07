package com.voiceagent.app.brain

import org.junit.Assert.assertEquals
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
}

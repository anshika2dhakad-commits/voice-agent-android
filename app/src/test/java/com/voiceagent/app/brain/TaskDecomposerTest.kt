package com.voiceagent.app.brain

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskDecomposerTest {

    @Test
    fun whenOfflineChoiceIsNone_zeroOfflineEngineCallsOccur_andFallsBackCleanly() = runBlocking {
        var offlineCallCount = 0
        val decomposer = TaskDecomposer(
            selectedChoiceProvider = { OfflineModelChoice.NONE },
            isModelDownloadedProvider = { true },
            offlineDecomposeCall = {
                offlineCallCount++
                listOf(SubTask(SubTaskType.CUSTOM, target = "should_never_run"))
            }
        )

        val complexOutcome = decomposer.decompose("open Amazon and compare wireless mouse prices under 1000")
        assertTrue(complexOutcome is DecompositionOutcome.FallbackToCloud)
        assertEquals(0, offlineCallCount)

        val regexOutcome = decomposer.decompose("open YouTube and search for Kotlin tutorials")
        assertTrue(regexOutcome is DecompositionOutcome.RegexSplit)
        val regexTasks = (regexOutcome as DecompositionOutcome.RegexSplit).subTasks
        assertEquals(SubTaskType.OPEN_APP, regexTasks[0].type)
        assertEquals("YouTube", regexTasks[0].target)
        assertEquals(SubTaskType.SEARCH_AND_SELECT, regexTasks[1].type)
        assertEquals("Kotlin tutorials", regexTasks[1].query)
        assertEquals(0, offlineCallCount)
    }

    @Test
    fun whenOfflineChoiceEnabledAndDownloaded_usesOfflineParser_andFallsBackOnInvalidOutput() = runBlocking {
        var offlineCallCount = 0
        val offlineDecomposer = TaskDecomposer(
            selectedChoiceProvider = { OfflineModelChoice.QWEN_0_6B },
            isModelDownloadedProvider = { it == OfflineModelChoice.QWEN_0_6B },
            offlineDecomposeCall = {
                offlineCallCount++
                listOf(
                    SubTask(SubTaskType.OPEN_APP, target = "Photos"),
                    SubTask(SubTaskType.SELECT_ITEM, target = "latest photo"),
                    SubTask(SubTaskType.SHARE_TO, target = "WhatsApp")
                )
            }
        )

        val outcome = offlineDecomposer.decompose("send my last vacation photo to Mom on WhatsApp")
        assertTrue(outcome is DecompositionOutcome.OfflineLlm)
        assertEquals(1, offlineCallCount)
        assertEquals(3, (outcome as DecompositionOutcome.OfflineLlm).subTasks.size)

        val nullFallbackDecomposer = TaskDecomposer(
            selectedChoiceProvider = { OfflineModelChoice.GEMMA_4_E2B },
            isModelDownloadedProvider = { true },
            offlineDecomposeCall = { null }
        )
        val fallbackOutcome = nullFallbackDecomposer.decompose("find receipt from last Tuesday")
        assertTrue(fallbackOutcome is DecompositionOutcome.FallbackToCloud)
    }

    @Test
    fun parseSubTasksJson_handlesFencedJsonAndRejectsGarbage() {
        val fenced = """
            ```json
            [
              {"type":"open_app","target":"WhatsApp","query":"","text":""},
              {"type":"search_and_select","target":"Anshika","query":"Anshika","text":""}
            ]
            ```
        """.trimIndent()
        val parsed = TaskDecomposer.parseSubTasksJson(fenced)
        assertEquals(2, parsed?.size)
        assertEquals(SubTaskType.OPEN_APP, parsed?.get(0)?.type)
        assertEquals("Anshika", parsed?.get(1)?.query)

        assertNull(TaskDecomposer.parseSubTasksJson("not valid json"))
        assertNull(TaskDecomposer.parseSubTasksJson("[]"))
        assertEquals(OfflineModelChoice.NONE, OfflineModelChoice.fromPrefValue("unknown"))
        assertEquals("Qwen3-0.6B.litertlm", OfflineModelChoice.QWEN_0_6B.fileName)
        assertEquals("gemma-4-E2B-it.litertlm", OfflineModelChoice.GEMMA_4_E2B.fileName)
    }
}

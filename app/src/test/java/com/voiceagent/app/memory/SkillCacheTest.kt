package com.voiceagent.app.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SkillCacheTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun parameterizesPhotoAndContactSlots_replaysAcrossContacts_andIncrementsUseCount() {
        val dir = tempFolder.newFolder("skill_cache_test")
        val recordedSteps = listOf(
            SkillStep(SkillCache.ACTION_OPEN_APP, "Photos", ""),
            SkillStep(SkillCache.ACTION_CLICK_LABEL, "Photo taken on 24-Nov-2026, 09:15:30", ""),
            SkillStep(SkillCache.ACTION_CLICK_LABEL, "Share", ""),
            SkillStep(SkillCache.ACTION_CLICK_LABEL, "WhatsApp", ""),
            SkillStep(SkillCache.ACTION_CLICK_LABEL, "Anshika", ""),
            SkillStep(SkillCache.ACTION_CLICK_LABEL, "Send", "")
        )

        val saved = SkillCache.learnFromExecutionInDir(
            dir = dir,
            goal = "open photos and send the second photo to Anshika",
            steps = recordedSteps,
            visitedPackages = listOf("com.voiceagent.app", "com.google.android.apps.photos", "com.whatsapp")
        )
        assertNotNull(saved)
        val skill = saved ?: return
        assertTrue(skill.pattern.contains("{ordinal}"))
        assertTrue(skill.pattern.contains("{contact}"))
        assertEquals(1, skill.useCount)

        // Hardcoded photo timestamp must never be persisted as a literal click label
        assertFalse(skill.steps.any { it.targetLabel.contains("24-Nov-2026") })
        assertEquals(SkillCache.ACTION_SELECT_GRID_ITEM, skill.steps[1].action)
        assertEquals("{ordinal}", skill.steps[1].targetLabel)
        assertEquals("{contact}", skill.steps[4].targetLabel)

        // Match with a different ordinal ("third") and different contact ("Anshu") + omitted "and"
        val match = SkillCache.findMatchInDir(dir, "open photos send third photo to Anshu")
        assertNotNull(match)
        val found = match ?: return
        assertEquals("3", found.variables["{ordinal}"])
        assertEquals("Anshu", found.variables["{contact}"])
        assertEquals("3", found.resolveTemplate(found.skill.steps[1].targetLabel))
        assertEquals("Anshu", found.resolveTemplate(found.skill.steps[4].targetLabel))

        // Replay completion increments useCount from 1 to 2 and persists to disk
        val updatedCount = SkillCache.incrementUseCountInDir(dir, found.skill.id)
        assertEquals(2, updatedCount)
        val reloaded = SkillCache.loadSkillsFromDir(dir)
        assertEquals(1, reloaded.size)
        assertEquals(2, reloaded[0].useCount)
        assertTrue(reloaded[0].lastUsedAt > 0L)

        // Saving the same template again deduplicates instead of creating a duplicate 1-use entry
        SkillCache.learnFromExecutionInDir(
            dir = dir,
            goal = "please open photos and send first photo to Rahul",
            steps = listOf(
                SkillStep(SkillCache.ACTION_OPEN_APP, "Photos", ""),
                SkillStep(SkillCache.ACTION_CLICK_LABEL, "Photo taken on 25-Nov-2026, 12:00:00", ""),
                SkillStep(SkillCache.ACTION_CLICK_LABEL, "Share", ""),
                SkillStep(SkillCache.ACTION_CLICK_LABEL, "WhatsApp", ""),
                SkillStep(SkillCache.ACTION_CLICK_LABEL, "Rahul", ""),
                SkillStep(SkillCache.ACTION_CLICK_LABEL, "Send", "")
            ),
            visitedPackages = listOf("com.voiceagent.app", "com.whatsapp")
        )
        assertEquals(1, SkillCache.loadSkillsFromDir(dir).size)
    }

    @Test
    fun rejectsNoisyOrFailedWorkflows_andGeneralizesGenericAppSearch() {
        val dir = tempFolder.newFolder("skill_cache_search_test")

        // Rejects >= 2 failed steps or cancelled
        assertNull(
            SkillCache.learnFromExecutionInDir(
                dir = dir,
                goal = "open youtube search kotlin",
                steps = listOf(
                    SkillStep(SkillCache.ACTION_OPEN_APP, "YouTube", ""),
                    SkillStep(SkillCache.ACTION_TYPE_INPUT, "Search", "kotlin")
                ),
                failedStepCount = 2
            )
        )
        assertNull(
            SkillCache.learnFromExecutionInDir(
                dir = dir,
                goal = "open youtube search kotlin",
                steps = listOf(
                    SkillStep(SkillCache.ACTION_OPEN_APP, "YouTube", ""),
                    SkillStep(SkillCache.ACTION_TYPE_INPUT, "Search", "kotlin")
                ),
                wasCancelled = true
            )
        )

        // Generalizes generic app search into {app} + {query}
        val searchSkill = SkillCache.learnFromExecutionInDir(
            dir = dir,
            goal = "open YouTube and search for physics notes",
            steps = listOf(
                SkillStep(SkillCache.ACTION_OPEN_APP, "YouTube", ""),
                SkillStep(SkillCache.ACTION_CLICK_LABEL, "Search", ""),
                SkillStep(SkillCache.ACTION_TYPE_INPUT, "Search", "physics notes")
            ),
            visitedPackages = listOf("com.voiceagent.app", "com.google.android.youtube")
        )
        assertNotNull(searchSkill)
        assertEquals("open {app} and search for {query}", searchSkill?.pattern)

        val match = SkillCache.findMatchInDir(dir, "open Chrome search for weather")
        assertNotNull(match)
        assertEquals("Chrome", match?.variables?.get("{app}"))
        assertEquals("weather", match?.variables?.get("{query}"))
    }

    @Test
    fun parameterizesEmojiDecoratedContactLabel_intoOrdinalAndContactSlots() {
        val dir = tempFolder.newFolder("skill_cache_emoji_contact_test")
        val recordedSteps = listOf(
            SkillStep(SkillCache.ACTION_OPEN_APP, "Photos", ""),
            SkillStep(SkillCache.ACTION_CLICK_LABEL, "Screenshot taken on 07-Dec-2026, 11:20:00", ""),
            SkillStep(SkillCache.ACTION_CLICK_LABEL, "Share", ""),
            SkillStep(SkillCache.ACTION_CLICK_LABEL, "WhatsApp", ""),
            SkillStep(SkillCache.ACTION_CLICK_LABEL, "Anshika 🐼", ""),
            SkillStep(SkillCache.ACTION_CLICK_LABEL, "Send", "")
        )

        val saved = SkillCache.learnFromExecutionInDir(
            dir = dir,
            goal = "in photos select latest screenshot and send it to Anshika",
            steps = recordedSteps,
            visitedPackages = listOf("com.voiceagent.app", "com.google.android.apps.photos", "com.whatsapp")
        )
        assertNotNull(saved)
        val skill = saved ?: return
        assertTrue(skill.pattern.contains("{ordinal}"))
        assertTrue(skill.pattern.contains("{contact}"))
        assertEquals("in photos select {ordinal} screenshot and send it to {contact}", skill.pattern)
        assertEquals(SkillCache.ACTION_SELECT_GRID_ITEM, skill.steps[1].action)
        assertEquals("{ordinal}", skill.steps[1].targetLabel)
        assertEquals("{contact}", skill.steps[4].targetLabel)

        val match = SkillCache.findMatchInDir(dir, "in photos select second screenshot and send it to Rahul")
        assertNotNull(match)
        assertEquals("2", match?.variables?.get("{ordinal}"))
        assertEquals("Rahul", match?.variables?.get("{contact}"))
        assertEquals("Rahul", match?.resolveTemplate(skill.steps[4].targetLabel))
    }
}

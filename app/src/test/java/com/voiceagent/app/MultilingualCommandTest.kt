package com.voiceagent.app

import com.voiceagent.app.brain.AgentController
import com.voiceagent.app.brain.LocalCommandRouter
import com.voiceagent.app.brain.LocalOverlayOrGestureAction
import com.voiceagent.app.brain.MultilingualNormalizer
import com.voiceagent.app.brain.ScreenshotShareRequest
import com.voiceagent.app.brain.SubTaskType
import com.voiceagent.app.brain.TaskDecomposer
import com.voiceagent.app.brain.UserLanguage
import com.voiceagent.app.memory.SkillCache
import com.voiceagent.app.memory.SkillStep
import com.voiceagent.app.safety.GuardrailMode
import com.voiceagent.app.safety.SafetyGuard
import com.voiceagent.app.voice.SpeechLanguageMode
import com.voiceagent.app.voice.VoiceManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MultilingualCommandTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun normalizer_detectsLanguages_andResolvesTtsLocaleCorrectly() {
        assertEquals(UserLanguage.HINDI, MultilingualNormalizer.detectLanguage("नोटिफिकेशन पढ़ो"))
        assertEquals(UserLanguage.HINGLISH, MultilingualNormalizer.detectLanguage("WhatsApp kholo aur Anshika ko bhejo"))
        assertEquals(UserLanguage.ENGLISH, MultilingualNormalizer.detectLanguage("open WhatsApp and message Anshika"))

        assertEquals(
            VoiceManager.LOCALE_HI_IN,
            VoiceManager.resolveTtsLocaleForUtterance(
                "परो धर्मो: वर्णमाला कंप्लीट",
                SpeechLanguageMode.AUTO_HINGLISH
            )
        )
        assertEquals(
            VoiceManager.LOCALE_EN_IN,
            VoiceManager.resolveTtsLocaleForUtterance(
                "Opened WhatsApp.",
                SpeechLanguageMode.AUTO_HINGLISH
            )
        )
        assertEquals(
            VoiceManager.LOCALE_HI_IN,
            VoiceManager.resolveTtsLocaleForUtterance(
                "Opened WhatsApp.",
                SpeechLanguageMode.HINDI
            )
        )
    }

    @Test
    fun localRouter_andDecomposer_handleHinglishAndDevanagariZeroApiCommands() {
        // Open app
        assertEquals("WhatsApp", LocalCommandRouter.parseOpenAppTarget("WhatsApp kholo"))
        assertEquals("WhatsApp", LocalCommandRouter.parseOpenAppTarget("WhatsApp open karo"))
        assertEquals("यूट्यूब", LocalCommandRouter.parseOpenAppTarget("यूट्यूब खोलो"))

        // Calling with speaker & Devanagari
        val speakerCall = LocalCommandRouter.parseCallCommand("speaker par Anshika ko call karo")
        assertNotNull(speakerCall)
        assertEquals("Anshika", speakerCall?.target)
        assertTrue(speakerCall?.enableSpeaker == true)

        val hinglishCall = LocalCommandRouter.parseCallCommand("Anshika ko phone lagao")
        assertNotNull(hinglishCall)
        assertEquals("Anshika", hinglishCall?.target)
        assertFalse(hinglishCall?.enableSpeaker == true)

        val hindiCall = LocalCommandRouter.parseCallCommand("अंशिका को फोन लगाओ")
        assertNotNull(hindiCall)
        assertEquals("अंशिका", hindiCall?.target)
        assertFalse(hindiCall?.enableSpeaker == true)

        // Dialer
        assertTrue(LocalCommandRouter.isOpenDialerCommand("dialer kholo"))
        assertTrue(LocalCommandRouter.isOpenDialerCommand("फोन डायल करो"))

        // Back & multi-scroll & top
        assertTrue(LocalCommandRouter.isBackCommand("wapas jao"))
        assertTrue(LocalCommandRouter.isBackCommand("वापस जाओ"))
        assertEquals("down" to 3, LocalCommandRouter.parseScrollCommand("niche teen baar scroll karo"))
        assertEquals("down" to 3, LocalCommandRouter.parseScrollCommand("नीचे तीन बार स्क्रॉल करो"))
        assertEquals("up" to 5, LocalCommandRouter.parseScrollCommand("sabse upar jao"))
        assertEquals("down", LocalCommandRouter.parseSingleScrollDirection("niche scroll karo"))

        // Numbered overlay
        assertEquals(
            LocalOverlayOrGestureAction.ShowNumbers,
            LocalCommandRouter.parseOverlayOrGestureCommand("numbers dikhao")
        )
        assertEquals(
            LocalOverlayOrGestureAction.HideNumbers,
            LocalCommandRouter.parseOverlayOrGestureCommand("नंबर हटाओ")
        )
        assertEquals(
            LocalOverlayOrGestureAction.TapNumber(2),
            LocalCommandRouter.parseOverlayOrGestureCommand("do par click karo")
        )
        assertEquals(
            LocalOverlayOrGestureAction.TapNumber(3),
            LocalCommandRouter.parseOverlayOrGestureCommand("तीन दबाओ")
        )
        assertEquals(
            LocalOverlayOrGestureAction.LongPressNumber(4),
            LocalCommandRouter.parseOverlayOrGestureCommand("chaar ko hold karo")
        )

        // Notifications & Storage
        assertTrue(LocalCommandRouter.isNotificationReadCommand("notifications padho"))
        assertTrue(LocalCommandRouter.isNotificationReadCommand("नोटिफिकेशन पढ़ो"))
        assertTrue(LocalCommandRouter.isStandaloneScreenshotCommand("screenshot lo"))
        assertTrue(LocalCommandRouter.isStandaloneScreenshotCommand("स्क्रीनशॉट लो"))

        // Compound Screenshot + Share
        assertEquals(
            ScreenshotShareRequest(contact = "Anshika", appName = "WhatsApp"),
            TaskDecomposer.parseScreenshotAndShareCommand("screenshot lekar Anshika ko bhejo")
        )
        assertEquals(
            ScreenshotShareRequest(contact = "Anshika", appName = "WhatsApp"),
            TaskDecomposer.parseScreenshotAndShareCommand("स्क्रीनशॉट लेकर Anshika को भेजो")
        )

        // Compound photo share decomposition
        val outcome = TaskDecomposer().decompose("photos kholo aur pehla photo Anshika ko bhejo")
        assertTrue(outcome is com.voiceagent.app.brain.DecompositionOutcome.RegexSplit)
        val subTasks = (outcome as com.voiceagent.app.brain.DecompositionOutcome.RegexSplit).subTasks
        assertEquals(SubTaskType.OPEN_APP, subTasks[0].type)
        assertEquals("photos", subTasks[0].target)
        assertEquals(SubTaskType.SELECT_ITEM, subTasks[1].type)
        assertEquals("1", subTasks[1].target)
        assertEquals(SubTaskType.SHARE_TO, subTasks[2].type)
        assertEquals("Anshika", subTasks[2].target)
    }

    @Test
    fun safetyGuard_handlesHinglishBalancedBypass_financialAlwaysConfirm_andHindiReplies() {
        assertFalse(
            SafetyGuard.shouldConfirmAction(
                "Send",
                "is photo ko Anshika ko bhej do",
                GuardrailMode.BALANCED
            )
        )
        assertFalse(
            SafetyGuard.shouldConfirmAction(
                "Delete",
                "is note ko hata do",
                GuardrailMode.BALANCED
            )
        )
        assertTrue(
            SafetyGuard.shouldConfirmAction(
                "Send",
                "paise bhejo",
                GuardrailMode.BALANCED
            )
        )
        assertTrue(
            SafetyGuard.shouldConfirmAction(
                "Pay",
                "paise bhejo",
                GuardrailMode.BALANCED
            )
        )
        assertTrue(
            SafetyGuard.shouldConfirmAction(
                "Send",
                "is photo ko Anshika ko bhej do",
                GuardrailMode.STRICT
            )
        )

        assertTrue(AgentController.isAffirmativeReplyNormalized("haan"))
        assertTrue(AgentController.isAffirmativeReplyNormalized("हाँ"))
        assertTrue(AgentController.isAffirmativeReplyNormalized("theek hai"))
        assertTrue(AgentController.isAffirmativeReplyNormalized("भेज दो"))
        assertTrue(AgentController.isRefusalReplyNormalized("nahi"))
        assertTrue(AgentController.isRefusalReplyNormalized("मत करो"))
        assertTrue(AgentController.isRefusalReplyNormalized("रुक जाओ"))
    }

    @Test
    fun skillCache_matchesEnglishSavedSkillFromHinglishCommand() {
        val dir = tempFolder.newFolder("multilingual_skill_cache")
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

        val match = SkillCache.findMatchInDir(dir, "photos kholo aur teesri photo Priya ko bhejo")
        assertNotNull(match)
        assertEquals("3", match?.variables?.get("{ordinal}"))
        assertEquals("Priya", match?.variables?.get("{contact}"))
        assertEquals("3", match?.resolveTemplate(match.skill.steps[1].targetLabel))
        assertEquals("Priya", match?.resolveTemplate(match.skill.steps[4].targetLabel))
    }

    @Test
    fun logcatFixes_routeNumberPerClick_jarvisPostposition_stopAssistant_andRepeatedUparScroll() {
        assertEquals(
            LocalOverlayOrGestureAction.TapNumber(8),
            LocalCommandRouter.parseOverlayOrGestureCommand("8 per click karo")
        )
        assertEquals(
            LocalOverlayOrGestureAction.TapNumber(8),
            LocalCommandRouter.parseOverlayOrGestureCommand("click 8")
        )
        assertEquals(
            LocalOverlayOrGestureAction.TapNumber(8),
            LocalCommandRouter.parseOverlayOrGestureCommand("tap 8")
        )
        assertEquals(
            LocalOverlayOrGestureAction.TapNumber(8),
            LocalCommandRouter.parseOverlayOrGestureCommand("number 8")
        )

        val jarvisTarget = LocalCommandRouter.parseOpenAppTarget("Jarvis ko open karo")
        assertEquals("Jarvis", jarvisTarget)
        assertTrue(LocalCommandRouter.isSelfAssistantAlias(jarvisTarget.orEmpty()))
        assertTrue(LocalCommandRouter.isSelfAssistantAlias("Assistant"))

        assertTrue(LocalCommandRouter.isStopAssistantCommand("stop assistant karo"))
        assertTrue(LocalCommandRouter.isStopAssistantCommand("assistant band karo"))
        assertTrue(LocalCommandRouter.isStopAssistantCommand("jarvis band karo"))
        assertTrue(LocalCommandRouter.isStopAssistantCommand("stop listening"))

        assertEquals(
            "up",
            LocalCommandRouter.parseSingleScrollDirection("upar scroll karo upar kuchh scroll karo")
        )

        assertEquals("down" to 3, LocalCommandRouter.parseScrollCommand("teen bar niche scroll karo"))
        assertEquals("up" to 2, LocalCommandRouter.parseScrollCommand("do bar upar scroll karo"))
        assertEquals("up" to 2, LocalCommandRouter.parseScrollCommand("do bar upar call karo"))
        assertEquals("up" to 2, LocalCommandRouter.parseScrollCommand("upar 2 bar scroll karo"))
        assertEquals(null, LocalCommandRouter.parseCallCommand("do bar upar call karo"))

        assertEquals(
            LocalOverlayOrGestureAction.TapNumber(2),
            LocalCommandRouter.parseOverlayOrGestureCommand("to par click karo")
        )
        assertEquals(
            LocalOverlayOrGestureAction.TapNumber(2),
            LocalCommandRouter.parseOverlayOrGestureCommand("too per click karo")
        )
        assertEquals(
            LocalOverlayOrGestureAction.TapNumber(2),
            LocalCommandRouter.parseOverlayOrGestureCommand("super click karo")
        )
    }
}

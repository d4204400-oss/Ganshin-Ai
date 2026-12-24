package com.amgai.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GameConversationEngineTest {

    @Test
    fun arabicAndEnglishCommandsResolveToStableIntents() {
        val engine = GameConversationEngine()
        assertEquals(ConversationIntent.START_REAL_GAME, engine.interpret("شغّل جينشن"))
        assertEquals(ConversationIntent.STOP, engine.interpret("توقّف"))
        assertEquals(ConversationIntent.DIAGNOSTICS, engine.interpret("run diagnostics"))
    }

    @Test
    fun negatedStartPhrasesNeverLaunchARealGameOrSimulation() {
        val engine = GameConversationEngine()
        assertEquals(ConversationIntent.STATUS, engine.interpret("لا تشغل Genshin"))
        assertEquals(ConversationIntent.STATUS, engine.interpret("لا تبدأ اللعبة الحقيقية"))
        assertEquals(ConversationIntent.STATUS, engine.interpret("do not start the real game"))
    }

    @Test
    fun stopWinsWhenACommandAlsoMentionsTheGame() {
        val engine = GameConversationEngine()
        assertEquals(ConversationIntent.STOP, engine.interpret("stop Genshin"))
        assertEquals(ConversationIntent.STOP, engine.interpret("أوقف تشغيل اللعبة الحقيقية"))
    }

    @Test
    fun negatedStopDoesNotStopAnActiveSession() {
        val engine = GameConversationEngine()
        assertEquals(ConversationIntent.START_REAL_GAME, engine.interpret("Genshin"))
        assertEquals(ConversationIntent.STATUS, engine.interpret("لا توقف اللعبة"))
        assertEquals(ConversationIntent.CONTINUE, engine.interpret("اكمل"))
    }

    @Test
    fun commandWordsInsideUnrelatedWordsDoNotTriggerActions() {
        val engine = GameConversationEngine()
        assertEquals(ConversationIntent.UNKNOWN, engine.interpret("playback settings"))
        assertEquals(ConversationIntent.UNKNOWN, engine.interpret("unstoppable"))
    }

    @Test
    fun followUpContinueUsesThePreviousGameTopicAndCurrentRuntimeState() {
        val engine = GameConversationEngine()
        assertEquals(ConversationIntent.START_REAL_GAME, engine.interpret("Genshin"))
        assertEquals(ConversationIntent.STATUS, engine.interpret("ما الحالة؟"))
        assertEquals(ConversationIntent.CONTINUE, engine.interpret("اكمل"))

        val status = RobotStatus(
            engineReady = true,
            isRealGameMode = true,
            realGesturesDispatched = 18L,
            totalTrainSteps = 42L,
            lastActionAr = "تحرك أمام/شمال"
        )
        val reply = engine.continueReply(status)
        assertTrue(reply.contains("Genshin"))
        assertTrue(reply.contains("18"))
        assertTrue(reply.contains("42"))
    }

    @Test
    fun statusReplyUsesLiveRuntimeStateInsteadOfGenericFallback() {
        val engine = GameConversationEngine()
        engine.interpret("ما الحالة؟")
        val reply = engine.contextualStatus(RobotStatus(engineReady = false, isRunning = false))
        assertTrue(reply.contains("متوقف"))
        assertTrue(reply.contains("غير جاهز"))
    }
}

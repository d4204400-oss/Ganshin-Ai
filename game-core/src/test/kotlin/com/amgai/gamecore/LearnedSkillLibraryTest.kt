package com.amgai.gamecore

import com.amgai.aicore.ActionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LearnedSkillLibraryTest {
    @Test
    fun `successful experience becomes a reusable multi-step skill`() {
        val library = LearnedSkillLibrary()
        library.observe("game_a", 100L, ActionType.MOVE_NORTH, floatArrayOf(0.1f, 0.2f), 0.2, false)
        library.observe("game_a", 101L, ActionType.JUMP, floatArrayOf(0.3f, 0.4f), 0.2, false)
        library.observe("game_a", 102L, ActionType.ATTACK_SKILL, floatArrayOf(0.5f, 0.6f), 0.2, true)

        assertEquals(1, library.size())
        val first = library.nextStep("game_a", 100L)
        val second = library.nextStep("game_a", 100L)
        val third = library.nextStep("game_a", 100L)

        assertEquals(ActionType.MOVE_NORTH, first?.action)
        assertEquals(ActionType.JUMP, second?.action)
        assertEquals(ActionType.ATTACK_SKILL, third?.action)
        assertEquals(listOf(0.1f, 0.2f), first?.continuousAction)
        assertNull(library.nextStep("game_a", 100L))
        assertNull(library.nextStep("game_a", 100L))
    }

    @Test
    fun `distinct skills can share a trigger without replaying until the state changes`() {
        val library = LearnedSkillLibrary()
        library.restore(
            listOf(
                LearnedSkillProgram(
                    skillId = "skill_a",
                    gameId = "game_shared",
                    triggerSignature = 10L,
                    steps = listOf(LearnedSkillStep(ActionType.MOVE_NORTH)),
                    accumulatedOutcome = 2.0
                ),
                LearnedSkillProgram(
                    skillId = "skill_b",
                    gameId = "game_shared",
                    triggerSignature = 10L,
                    steps = listOf(LearnedSkillStep(ActionType.JUMP)),
                    accumulatedOutcome = 1.0
                )
            )
        )

        assertEquals(ActionType.MOVE_NORTH, library.nextStep("game_shared", 10L)?.action)
        assertEquals(ActionType.JUMP, library.nextStep("game_shared", 10L)?.action)
        assertNull(library.nextStep("game_shared", 10L))
        assertNull(library.nextStep("game_shared", 10L))

        // Leaving the trigger and later returning to it starts a fresh trigger visit.
        assertNull(library.nextStep("game_shared", 11L))
        assertEquals(ActionType.MOVE_NORTH, library.nextStep("game_shared", 10L)?.action)
    }

    @Test
    fun `flush preserves a partial sequence before a state transition`() {
        val library = LearnedSkillLibrary()
        library.observe("game_c", 77L, ActionType.MOVE_NORTH, floatArrayOf(0.2f), 0.15, false)
        library.observe("game_c", 78L, ActionType.JUMP, floatArrayOf(0.4f), 0.10, false)

        assertEquals(1, library.flushPending("game_c"))
        assertEquals(0, library.flushPending("game_c"))
        assertEquals(1, library.size())
        val restored = LearnedSkillLibrary().apply { restore(library.snapshot()) }
        assertEquals(ActionType.MOVE_NORTH, restored.nextStep("game_c", 77L)?.action)
        assertEquals(ActionType.JUMP, restored.nextStep("game_c", -1L)?.action)
    }

    @Test
    fun `learned programs can be restored after restart`() {
        val source = LearnedSkillLibrary()
        source.observe("game_b", 7L, ActionType.MOVE_EAST, floatArrayOf(0.2f), 0.1, false)
        source.observe("game_b", 8L, ActionType.CAM_RIGHT, floatArrayOf(0.3f), 0.1, false)
        source.observe("game_b", 9L, ActionType.INTERACT, floatArrayOf(0.4f), 0.1, true)

        val restored = LearnedSkillLibrary()
        restored.restore(source.snapshot())

        assertEquals(source.size(), restored.size())
        assertNotNull(restored.nextStep("game_b", 7L))
        assertTrue(restored.snapshot().single().steps.size == 3)
    }
    @Test
    fun `different continuous controls produce distinct learned skills`() {
        val library = LearnedSkillLibrary()
        library.observe("game_controls", 5L, ActionType.MOVE_NORTH, floatArrayOf(0.10f, 0.20f), 0.4, true)
        library.observe("game_controls", 5L, ActionType.MOVE_NORTH, floatArrayOf(0.80f, 0.90f), 0.6, true)

        assertEquals(2, library.size())
        val first = library.nextStep("game_controls", 5L)
        val second = library.nextStep("game_controls", 5L)
        assertNotNull(first)
        assertNotNull(second)
        assertTrue(first!!.continuousAction != second!!.continuousAction)
    }

    @Test
    fun `nearby continuous controls reuse a quantized skill signature`() {
        val library = LearnedSkillLibrary()
        library.observe("game_quantized", 6L, ActionType.MOVE_EAST, floatArrayOf(0.101f), 0.2, true)
        library.observe("game_quantized", 6L, ActionType.MOVE_EAST, floatArrayOf(0.102f), 0.3, true)

        assertEquals(1, library.size())
        assertEquals(0.5, library.snapshot().single().accumulatedOutcome, 1e-6)
    }
    @Test
    fun `learned sequence yields control when the next visual state diverges`() {
        val library = LearnedSkillLibrary()
        library.restore(
            listOf(
                LearnedSkillProgram(
                    skillId = "stateful", gameId = "game_stateful", triggerSignature = 10L,
                    steps = listOf(
                        LearnedSkillStep(ActionType.MOVE_NORTH, expectedStateSignature = 10L),
                        LearnedSkillStep(ActionType.JUMP, expectedStateSignature = 11L)
                    ), accumulatedOutcome = 2.0
                )
            )
        )

        assertEquals(ActionType.MOVE_NORTH, library.nextStep("game_stateful", 10L)?.action)
        assertNull(library.nextStep("game_stateful", 99L))
    }
}

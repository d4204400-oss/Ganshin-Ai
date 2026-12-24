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
        val second = library.nextStep("game_a", -1L)
        val third = library.nextStep("game_a", -1L)

        assertEquals(ActionType.MOVE_NORTH, first?.action)
        assertEquals(ActionType.JUMP, second?.action)
        assertEquals(ActionType.ATTACK_SKILL, third?.action)
        assertEquals(listOf(0.1f, 0.2f), first?.continuousAction)
        assertNull(library.nextStep("game_a", -1L))
        assertNull(library.nextStep("game_a", 100L))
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
}

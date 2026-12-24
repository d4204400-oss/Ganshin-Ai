package com.amgai.gamecore

import com.amgai.aicore.ActionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CombatControlsTest {
    @Test
    fun `genshin profile exposes independent combat and character switch controls`() {
        val controls = GenshinImpactPlugin().defaultControls
        val actions = listOf(
            ActionType.ATTACK_NORMAL,
            ActionType.ELEMENTAL_SKILL,
            ActionType.ELEMENTAL_BURST,
            ActionType.SWITCH_CHARACTER_1,
            ActionType.SWITCH_CHARACTER_2,
            ActionType.SWITCH_CHARACTER_3,
            ActionType.SWITCH_CHARACTER_4
        )
        actions.forEach { action ->
            assertTrue("Missing Genshin binding for $action", controls.containsKey(action))
            assertEquals(action, controls.getValue(action).action)
        }
        assertEquals(16, ActionType.ATTACK_NORMAL.index)
        assertEquals(22, ActionType.SWITCH_CHARACTER_4.index)
        assertEquals(23, ActionType.COUNT)
    }

    @Test
    fun `forward movement and climb assistance use the same joystick zone`() {
        val controls = GenshinImpactPlugin().defaultControls
        val forward = controls.getValue(ActionType.MOVE_NORTH)
        val climbAssist = controls.getValue(ActionType.CLIMB_VAULT)

        // Genshin climbing is entered by pushing the movement joystick into a wall;
        // CLIMB_VAULT is only a longer forward-stick suggestion, not a separate button.
        assertEquals(forward.normX, climbAssist.normX)
        assertEquals(forward.normY, climbAssist.normY)
        assertTrue(forward.swipeDy < 0f)
        assertTrue(climbAssist.swipeDy < 0f)
        assertTrue(climbAssist.holdMs >= forward.holdMs)
    }
}

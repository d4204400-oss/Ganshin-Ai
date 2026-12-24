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
}

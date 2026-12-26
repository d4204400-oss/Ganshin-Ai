package com.amgai.aicore

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CombatActionSpaceTest {
    @Test
    fun `legacy checkpoint expands action heads and preserves learned legacy weights`() {
        val legacy = AmgaiNetwork(config = AmgaiConfig(actionCount = 16), seed = 41L)
        legacy.generationTag = "legacy-combat-checkpoint"
        legacy.totalTrainSteps = 19L
        legacy.optimizer.stepCount = 19L
        legacy.actorDiscrete.weights.data.indices.forEach { legacy.actorDiscrete.weights.data[it] = (it % 17) / 17f }
        legacy.actorDiscrete.bias.data.indices.forEach { legacy.actorDiscrete.bias.data[it] = it / 10f }
        legacy.fwdHidden.weights.data.indices.forEach { legacy.fwdHidden.weights.data[it] = (it % 13) / 13f }

        val file = File.createTempFile("amgai_legacy_actions_", ".bin")
        try {
            CheckpointIO.save(legacy, file)
            val loaded = CheckpointIO.load(file)
            assertEquals(ActionType.COUNT, loaded.config.actionCount)
            assertEquals("legacy-combat-checkpoint", loaded.generationTag)
            assertEquals(19L, loaded.totalTrainSteps)
            assertEquals(19L, loaded.optimizer.stepCount)

            val oldRows = 16 * loaded.config.hiddenDim
            for (i in 0 until oldRows) {
                assertEquals(legacy.actorDiscrete.weights.data[i], loaded.actorDiscrete.weights.data[i], 0f)
                assertEquals(legacy.actorDiscrete.weights.m[i], loaded.actorDiscrete.weights.m[i], 0f)
            }
            for (i in 0 until 16) {
                assertEquals(legacy.actorDiscrete.bias.data[i], loaded.actorDiscrete.bias.data[i], 0f)
            }

            val oldInput = loaded.config.latentDim + 16
            val newInput = loaded.config.latentDim + ActionType.COUNT
            for (row in 0 until loaded.config.latentDim) {
                for (column in 0 until oldInput) {
                    assertEquals(
                        legacy.fwdHidden.weights.data[row * oldInput + column],
                        loaded.fwdHidden.weights.data[row * newInput + column],
                        0f
                    )
                }
                for (column in 16 until ActionType.COUNT) {
                    val index = row * newInput + loaded.config.latentDim + column
                    assertEquals(0f, loaded.fwdHidden.weights.data[index], 0f)
                    assertEquals(0f, loaded.fwdHidden.weights.m[index], 0f)
                    assertEquals(0f, loaded.fwdHidden.weights.v[index], 0f)
                }
            }
            assertTrue(loaded.actorDiscrete.bias.data[ActionType.ATTACK_NORMAL.index].isFinite())
        } finally {
            file.delete()
        }
    }
}

package com.amgai.evolution

import com.amgai.aicore.ActionType
import com.amgai.gamecore.LearnedSkillProgram
import com.amgai.gamecore.LearnedSkillStep
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Test

class ExperienceMemoryStoreTest {
    @Test
    fun `shared fragment contributor identities survive durable snapshots`() {
        val root = Files.createTempDirectory("amgai-skill-memory").toFile()
        try {
            val store = ExperienceMemoryStore(root)
            val original = LearnedSkillProgram(
                skillId = "fragment_shared_route",
                gameId = "genshin_impact",
                triggerSignature = 20L,
                steps = listOf(LearnedSkillStep(
                    action = ActionType.JUMP,
                    expectedStateSignature = 20L,
                    nextStateSignature = 30L,
                    measuredOutcomeSum = 1.5,
                    measuredOutcomeSamples = 2L,
                    delayedOutcomeSum = 0.8525,
                    delayedOutcomeSamples = 2L
                )),
                accumulatedOutcome = 0.0,
                inheritedPriorOutcome = 1.25,
                evidenceCount = 0L,
                derivedFromComposition = true,
                derivedFromSkillId = "parent_route_one",
                contributingSkillIds = linkedSetOf("parent_route_one", "parent_route_two")
            )

            store.saveLearnedSkillPrograms(listOf(original))
            val restored = store.loadLearnedSkillPrograms().single()

            assertEquals(original.skillId, restored.skillId)
            assertEquals(original.contributingSkillIds, restored.contributingSkillIds)
            assertEquals(2L, restored.steps.single().measuredOutcomeSamples)
            assertEquals(1.5, restored.steps.single().measuredOutcomeSum, 1e-9)
            assertEquals(0.8525, restored.steps.single().delayedOutcomeSum, 1e-9)
            assertEquals(2L, restored.steps.single().delayedOutcomeSamples)
        } finally {
            root.deleteRecursively()
        }
    }
    @Test
    fun `all fragment contributor identities survive snapshots beyond 64 entries`() {
        val root = Files.createTempDirectory("amgai-large-skill-memory").toFile()
        try {
            val store = ExperienceMemoryStore(root)
            val contributors = (0 until 300).map { "parent_route_$it" }.toSet()
            val original = LearnedSkillProgram(
                skillId = "fragment_many_parents",
                gameId = "genshin_impact",
                triggerSignature = 200L,
                steps = listOf(LearnedSkillStep(
                    action = ActionType.JUMP,
                    expectedStateSignature = 200L,
                    nextStateSignature = 201L
                )),
                accumulatedOutcome = 0.0,
                inheritedPriorOutcome = 3.0,
                evidenceCount = 0L,
                derivedFromComposition = true,
                derivedFromSkillId = "parent_route_0",
                contributingSkillIds = contributors
            )

            store.saveLearnedSkillPrograms(listOf(original))
            val restored = store.loadLearnedSkillPrograms().single()

            assertEquals(300, restored.contributingSkillIds.size)
            assertEquals(contributors, restored.contributingSkillIds)
        } finally {
            root.deleteRecursively()
        }
    }

}

package com.amgai.evolution

import com.amgai.aicore.ActionType
import com.amgai.aicore.AmgaiNetwork
import com.amgai.aicore.LearningEventType
import com.amgai.gamecore.OpenWorldArenaSim
import com.amgai.gamecore.PlatformPuzzleSim
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import kotlin.random.Random

class EvolutionCoreTest {

    @Test
    fun `experience memory isolates per game profiles and separates learning event types`() {
        val tmp = Files.createTempDirectory("amgai_mem_").toFile()
        try {
            val store = ExperienceMemoryStore(tmp)
            store.recordEpisode(
                EpisodeRecord(100L, "game_a", 1, 5.0, 4.0, 1.0, 0.5f, 2, 3, 1, 0, 50, 0.2, 0.05, LearningEventType.WEIGHT_TRAINING),
                listOf(1 to 2, 2 to 2)
            )
            store.recordEpisode(
                EpisodeRecord(101L, "game_b", 1, 2.0, 1.5, 0.5, 0.2f, 0, 1, 0, 15, 40, 0.0, 0.0, LearningEventType.EXPERIENCE_STORAGE)
            )
            store.adaptPolicyBias("game_a", ActionType.JUMP, 0.1f, "تجاوز عائق")

            val profA = store.loadOrCreateProfile("game_a")
            val profB = store.loadOrCreateProfile("game_b")
            assertEquals(1, profA.episodesPlayed)
            assertEquals(1, profB.episodesPlayed)
            assertEquals(0.1f, profA.actionBias[ActionType.JUMP.index], 1e-4f)
            assertEquals(0.0f, profB.actionBias[ActionType.JUMP.index], 1e-4f)
            assertTrue(profB.recordedMistakes.isNotEmpty())

            val counts = store.summaryCount()
            assertEquals(1, counts[LearningEventType.WEIGHT_TRAINING])
            assertEquals(1, counts[LearningEventType.EXPERIENCE_STORAGE])
            assertEquals(1, counts[LearningEventType.POLICY_ADAPTATION])

            // Reload fresh store from disk to verify persistence
            val reloaded = ExperienceMemoryStore(tmp)
            assertEquals(listOf("game_a", "game_b"), reloaded.listKnownGames())
            assertEquals(5.0, reloaded.loadOrCreateProfile("game_a").bestReward, 1e-4)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `autonomous evolution promotes or rolls back cleanly without corrupting weights`() {
        val tmp = Files.createTempDirectory("amgai_evo_").toFile()
        try {
            val mem = ExperienceMemoryStore(tmp.resolve("mem"))
            val evo = AutonomousEvolutionSystem(mem, tmp.resolve("ckpts"))
            val net = AmgaiNetwork(seed = 55L)
            val snapBefore = net.snapshotWeights()
            val envs = listOf({ OpenWorldArenaSim(maxSteps = 40) }, { PlatformPuzzleSim(maxSteps = 40) })

            val res = evo.evolveOneGeneration(
                activeNetwork = net,
                envFactories = envs,
                mutationStd = 0.04f,
                evalSeeds = listOf(1L, 2L),
                rng = Random(9L),
                allowCandidateTraining = true
            )
            assertEquals(1, res.generation)
            assertTrue(res.promoted xor res.rolledBack)
            if (res.rolledBack) {
                assertEquals(0.0, net.totalDistanceTo(snapBefore), 1e-12)
            } else {
                assertTrue(net.totalDistanceTo(snapBefore) > 0.0)
                assertTrue(res.checkpointPath != null && java.io.File(res.checkpointPath!!).exists())
            }
            assertTrue(res.proposedBlueprint.isNotBlank())
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `persists per-game control bindings and restores evolution generation counter`() {
        val tmp = Files.createTempDirectory("amgai_persist_").toFile()
        try {
            val memDir = tmp.resolve("mem")
            val ckptDir = tmp.resolve("ckpts")
            val mem = ExperienceMemoryStore(memDir)
            mem.saveControlBindings(
                "genshin_impact",
                mapOf(
                    ActionType.JUMP to com.amgai.gamecore.ControlBinding(
                        ActionType.JUMP, 0.89f, 0.61f, 0f, 0f, 95L, 0.123f, 7
                    )
                )
            )
            val reloadedMem = ExperienceMemoryStore(memDir)
            val loaded = reloadedMem.loadControlBindings("genshin_impact")
            assertEquals(0.89f, loaded[ActionType.JUMP]!!.normX, 1e-4f)
            assertEquals(7, loaded[ActionType.JUMP]!!.trials)

            val evo1 = AutonomousEvolutionSystem(mem, ckptDir)
            val net = AmgaiNetwork(seed = 21L)
            val envs = listOf({ OpenWorldArenaSim(maxSteps = 30) })
            val g1 = evo1.evolveOneGeneration(net, envs, evalSeeds = listOf(1L), rng = Random(3L))
            assertEquals(1, g1.generation)

            // Simulate app restart with fresh instance pointing to the same directories
            val evo2 = AutonomousEvolutionSystem(reloadedMem, ckptDir)
            assertEquals(1, evo2.currentGeneration())
            val g2 = evo2.evolveOneGeneration(net, envs, evalSeeds = listOf(1L), rng = Random(4L))
            assertEquals(2, g2.generation)
        } finally {
            tmp.deleteRecursively()
        }
    }
}

package com.amgai.evolution

import com.amgai.aicore.ActionType
import com.amgai.aicore.AmgaiNetwork
import com.amgai.aicore.LearningEventType
import com.amgai.gamecore.OpenWorldArenaSim
import com.amgai.gamecore.LearnedSkillProgram
import com.amgai.gamecore.LearnedSkillLibrary
import com.amgai.gamecore.LearnedSkillStep
import com.amgai.gamecore.PlatformPuzzleSim
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import kotlin.random.Random

class EvolutionCoreTest {

    @Test
    fun `device memory storage verifies durable app-private file access`() {
        val tmp = Files.createTempDirectory("amgai_device_memory_").toFile()
        try {
            val store = ExperienceMemoryStore(tmp.resolve("experience_memory"))
            assertTrue(store.verifyStorageWritable())
            store.saveLearnedSkillPrograms(
                listOf(
                    LearnedSkillProgram(
                        skillId = "phone_saved_skill",
                        gameId = "genshin_impact",
                        triggerSignature = 9L,
                        steps = listOf(LearnedSkillStep(ActionType.MOVE_NORTH)),
                        accumulatedOutcome = 0.5,
                        evidenceCount = 1L
                    )
                )
            )
            assertTrue(store.storageBytes() > 0L)
            val restored = ExperienceMemoryStore(store.rootDir).loadLearnedSkillPrograms()
            assertEquals("phone_saved_skill", restored.single().skillId)
            assertTrue(store.verifyStorageWritable())
        } finally {
            tmp.deleteRecursively()
        }
    }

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
    fun `policy priors retain recent feedback and profile histories stay bounded`() {
        val tmp = Files.createTempDirectory("amgai_bias_retention_").toFile()
        try {
            val store = ExperienceMemoryStore(tmp)
            repeat(200) {
                store.adaptPolicyBias(
                    "game_adaptive_bias",
                    ActionType.MOVE_NORTH,
                    0.008f,
                    "recent_live_feedback"
                )
            }

            val profile = store.loadOrCreateProfile("game_adaptive_bias")
            val bias = profile.actionBias[ActionType.MOVE_NORTH.index]
            assertTrue("Recent feedback should keep a positive prior", bias > 0f)
            assertTrue("Old evidence should fade instead of saturating", bias < 0.11f)
            assertEquals(64, profile.learnedStrategies.size)

            val restored = ExperienceMemoryStore(tmp)
                .loadOrCreateProfile("game_adaptive_bias")
            assertEquals(64, restored.learnedStrategies.size)
            assertEquals(bias, restored.actionBias[ActionType.MOVE_NORTH.index], 1e-5f)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `real gameplay curiosity adapts action priors without fixed task scoring`() {
        val tmp = Files.createTempDirectory("amgai_live_evo_").toFile()
        try {
            val store = ExperienceMemoryStore(tmp.resolve("mem"))
            val evolution = AutonomousEvolutionSystem(store, tmp.resolve("ckpts"))

            repeat(7) {
                assertEquals(
                    0f,
                    evolution.observeRealGameplay(
                        "game_live", ActionType.MOVE_NORTH, 0.2f, 1f, true
                    ),
                    1e-6f
                )
            }
            assertEquals(0f, store.loadOrCreateProfile("game_live").actionBias[ActionType.MOVE_NORTH.index], 1e-6f)

            val positiveDelta = evolution.observeRealGameplay(
                "game_live", ActionType.MOVE_NORTH, 0.2f, 1f, true
            )
            assertTrue(positiveDelta > 0f)
            assertEquals(
                positiveDelta,
                ExperienceMemoryStore(tmp.resolve("mem"))
                    .loadOrCreateProfile("game_live").actionBias[ActionType.MOVE_NORTH.index],
                1e-6f
            )

            repeat(8) {
                evolution.observeRealGameplay(
                    "game_live", ActionType.MOVE_SOUTH, -1f, 0f, false
                )
            }
            assertTrue(
                store.loadOrCreateProfile("game_live").actionBias[ActionType.MOVE_SOUTH.index] < 0f
            )
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `recovers learned skill programs from the previous durable generation`() {
        val tmp = Files.createTempDirectory("amgai_skill_backup_").toFile()
        try {
            val store = ExperienceMemoryStore(tmp)
            val original = LearnedSkillProgram(
                skillId = "durable_previous_generation",
                gameId = "genshin_impact",
                triggerSignature = 41L,
                steps = listOf(LearnedSkillStep(ActionType.MOVE_NORTH)),
                accumulatedOutcome = 0.75
            )
            store.saveLearnedSkillPrograms(listOf(original))
            store.saveLearnedSkillPrograms(
                listOf(original.copy(skillId = "newer_generation", accumulatedOutcome = 1.25))
            )

            val primary = tmp.resolve("shared/learned_programs.tsv")
            primary.writeText("corrupt\tpartial\tdata\n", Charsets.UTF_8)

            val restored = ExperienceMemoryStore(tmp).loadLearnedSkillPrograms()
            assertEquals(1, restored.size)
            assertEquals(original.skillId, restored.single().skillId)
            assertEquals(original.accumulatedOutcome, restored.single().accumulatedOutcome, 1e-6)
            assertTrue(primary.readText(Charsets.UTF_8).contains(
                java.util.Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(original.skillId.toByteArray(Charsets.UTF_8))
            ))
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `persists learned skill programs across memory store reload`() {
        val tmp = Files.createTempDirectory("amgai_skills_").toFile()
        try {
            val store = ExperienceMemoryStore(tmp)
            val program = LearnedSkillProgram(
                skillId = "game_x_123",
                gameId = "game_x",
                triggerSignature = 123L,
                steps = listOf(
                    LearnedSkillStep(
                        ActionType.MOVE_NORTH, listOf(0.1f, 0.2f), 100L, 101L,
                        measuredOutcomeSum = -0.75, measuredOutcomeSamples = 3L
                    ),
                    LearnedSkillStep(
                        ActionType.JUMP, listOf(0.3f, 0.4f), 101L, 102L,
                        measuredOutcomeSum = 1.25, measuredOutcomeSamples = 5L
                    ),
                    LearnedSkillStep(ActionType.INTERACT, listOf(0.5f), 102L, 103L)
                ),
                accumulatedOutcome = 1.25,
                uses = 2L,
                updatedAtMs = 456L,
                sourceSkillId = "origin_skill",
                sourceGameId = "origin_game",
                inheritedPriorOutcome = 1.75,
                localOutcomeSamples = 3L,
                evidenceCount = 0L,
                targetCalibrationSamples = 4L,
                derivedFromComposition = true,
                derivedFromSkillId = "prefix_origin",
                secondaryDerivedFromSkillId = "continuation_origin"
            )
            store.saveLearnedSkillPrograms(listOf(program))

            val restored = ExperienceMemoryStore(tmp).loadLearnedSkillPrograms()
            assertEquals(1, restored.size)
            assertEquals(program.skillId, restored.single().skillId)
            assertEquals(program.triggerSignature, restored.single().triggerSignature)
            assertEquals(program.steps, restored.single().steps)
            assertEquals(101L, restored.single().steps.first().nextStateSignature)
            assertEquals(program.accumulatedOutcome, restored.single().accumulatedOutcome, 1e-6)
            assertEquals(program.sourceSkillId, restored.single().sourceSkillId)
            assertEquals(program.sourceGameId, restored.single().sourceGameId)
            assertEquals(program.inheritedPriorOutcome, restored.single().inheritedPriorOutcome, 1e-6)
            assertEquals(program.localOutcomeSamples, restored.single().localOutcomeSamples)
            assertEquals(program.evidenceCount, restored.single().evidenceCount)
            assertEquals(program.targetCalibrationSamples, restored.single().targetCalibrationSamples)
            assertEquals(program.derivedFromComposition, restored.single().derivedFromComposition)
            assertEquals(program.derivedFromSkillId, restored.single().derivedFromSkillId)
            assertEquals(program.secondaryDerivedFromSkillId, restored.single().secondaryDerivedFromSkillId)
            assertEquals(-0.75, restored.single().steps[0].measuredOutcomeSum, 1e-6)
            assertEquals(3L, restored.single().steps[0].measuredOutcomeSamples)
            assertEquals(1.25, restored.single().steps[1].measuredOutcomeSum, 1e-6)
            assertEquals(5L, restored.single().steps[1].measuredOutcomeSamples)

            // Exercise the full durable-store -> runtime-library recovery boundary.
            val recoveredLibrary = LearnedSkillLibrary().apply { restore(restored) }
            val recoveredProgram = recoveredLibrary.snapshot().single()
            assertEquals(program.skillId, recoveredProgram.skillId)
            assertEquals(0L, recoveredProgram.evidenceCount)
            assertEquals(3L, recoveredProgram.localOutcomeSamples)
            assertEquals(4L, recoveredProgram.targetCalibrationSamples)
            assertEquals(program.sourceSkillId, recoveredProgram.sourceSkillId)
            assertEquals(program.sourceGameId, recoveredProgram.sourceGameId)
            assertTrue(recoveredProgram.derivedFromComposition)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `active replay cursor survives durable skill and session journal reload`() {
        val tmp = Files.createTempDirectory("amgai_replay_recovery_").toFile()
        try {
            val library = LearnedSkillLibrary()
            library.restore(listOf(
                LearnedSkillProgram(
                    skillId = "recovery_route",
                    gameId = "game_recovery",
                    triggerSignature = 10L,
                    steps = listOf(
                        LearnedSkillStep(ActionType.MOVE_EAST, expectedStateSignature = 10L, nextStateSignature = 11L),
                        LearnedSkillStep(ActionType.JUMP, expectedStateSignature = 11L, nextStateSignature = 12L)
                    ),
                    accumulatedOutcome = 0.5
                )
            ))
            assertEquals(ActionType.MOVE_EAST, library.nextStep("game_recovery", 10L)?.action)
            library.recordReplayOutcome("game_recovery", 0.25, nextStateSignature = 11L)

            val store = ExperienceMemoryStore(tmp)
            store.saveLearnedSkillPrograms(library.snapshot())
            val session = ActiveGameSessionSnapshot(
                gameId = "game_recovery",
                pendingExtrinsicReward = 0.4,
                pendingIntrinsicReward = 0.1,
                pendingSteps = 1,
                pendingStuckEvents = 0,
                sessionId = "recovery-session-1"
            )
            store.saveActiveSession(session)

            val reloaded = ExperienceMemoryStore(tmp)
            val recoveredSession = reloaded.loadActiveSession()
            assertEquals("game_recovery", recoveredSession?.gameId)
            assertEquals("recovery-session-1", recoveredSession?.sessionId)
            assertEquals(1, recoveredSession?.pendingSteps)
            assertEquals(0.4, recoveredSession?.pendingExtrinsicReward ?: 0.0, 1e-6)
            assertEquals(0.1, recoveredSession?.pendingIntrinsicReward ?: 0.0, 1e-6)
            assertEquals(0, recoveredSession?.pendingStuckEvents)
            val recoveredLibrary = LearnedSkillLibrary().apply {
                restore(reloaded.loadLearnedSkillPrograms())
            }
            assertEquals(ActionType.JUMP, recoveredLibrary.nextStep("game_recovery", 11L)?.action)
            recoveredLibrary.recordReplayOutcome("game_recovery", 0.3, nextStateSignature = 12L)
            val completed = recoveredLibrary.snapshot().single { it.skillId == "recovery_route" }
            assertEquals(1.05, completed.accumulatedOutcome, 1e-6)
            assertEquals(1L, completed.uses)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `discovered visual states survive experience memory reload`() {
        val tmp = Files.createTempDirectory("amgai_discovered_states_").toFile()
        try {
            val store = ExperienceMemoryStore(tmp)
            val expected = listOf(11L, 22L, 33L, 22L)
            store.saveDiscoveredStates("game_exploration", expected)

            val restored = ExperienceMemoryStore(tmp).loadDiscoveredStates("game_exploration")
            assertEquals(listOf(11L, 22L, 33L), restored)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `learned skill persistence reads legacy seven column records`() {
        val tmp = Files.createTempDirectory("amgai_legacy_skill_").toFile()
        try {
            val shared = tmp.resolve("shared")
            shared.mkdirs()
            shared.resolve("learned_programs.tsv").writeText(
                "legacy_skill\tlegacy_game\t77\tJUMP:::\t2.5\t1\t456\n"
            )
            val restored = ExperienceMemoryStore(tmp).loadLearnedSkillPrograms().single()
            assertEquals("legacy_skill", restored.skillId)
            assertEquals(77L, restored.triggerSignature)
            assertEquals(null, restored.sourceSkillId)
            assertEquals(0.0, restored.inheritedPriorOutcome, 1e-9)
            assertEquals(0L, restored.localOutcomeSamples)
            assertEquals(1L, restored.evidenceCount)
            assertEquals(0L, restored.targetCalibrationSamples)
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
            assertEquals(1, evo2.history().size)
            val g2 = evo2.evolveOneGeneration(net, envs, evalSeeds = listOf(1L), rng = Random(4L))
            assertEquals(2, g2.generation)
            assertEquals(2, evo2.history().size)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `rejects incomplete or non finite episodes preserves negative best reward and persists discovered states`() {
        val tmp = Files.createTempDirectory("amgai_integrity_").toFile()
        try {
            val mem = ExperienceMemoryStore(tmp.resolve("mem"))
            // Zero-step & NaN episodes must be rejected
            val badZero = EpisodeRecord(1L, "neg_game", 1, 1.0, 1.0, 0.0, 0.1f, 0, 0, 0, 0, 0, 0.0, 0.0, LearningEventType.EXPERIENCE_STORAGE)
            val badNan = EpisodeRecord(2L, "neg_game", 1, Double.NaN, 1.0, 0.0, 0.1f, 0, 0, 0, 0, 10, 0.0, 0.0, LearningEventType.WEIGHT_TRAINING)
            assertTrue(!mem.recordEpisode(badZero))
            assertTrue(!mem.recordEpisode(badNan))
            assertEquals(0, mem.loadOrCreateProfile("neg_game").episodesPlayed)

            // Negative real reward must remain bestReward after reload (not masked by 0.0)
            val negEp = EpisodeRecord(3L, "neg_game", 1, -2.5, -2.5, 0.0, 0.2f, 0, 0, 0, 1, 20, 0.1, 0.02, LearningEventType.WEIGHT_TRAINING)
            assertTrue(mem.recordEpisode(negEp))
            val sigs = listOf(11L, 22L, 33L)
            mem.saveDiscoveredStates("neg_game", sigs)

            // Corrupted NaN control line should be ignored safely on reload
            val controlsFile = tmp.resolve("mem/games/neg_game/controls.tsv")
            controlsFile.parentFile?.mkdirs()
            controlsFile.writeText("action\tnormX\tnormY\tswipeDx\tswipeDy\tholdMs\teffectScore\ttrials\nJUMP\tNaN\t0.5\t0.0\t0.0\t90\t0.1\t2\n")

            val reloaded = ExperienceMemoryStore(tmp.resolve("mem"))
            val prof = reloaded.loadOrCreateProfile("neg_game")
            assertEquals(1, prof.episodesPlayed)
            assertEquals(-2.5, prof.bestReward, 1e-6)
            assertEquals(sigs, reloaded.loadDiscoveredStates("neg_game"))
            assertTrue(reloaded.loadControlBindings("neg_game").isEmpty())
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `evolution rollback does not pollute active game episode count`() {
        val tmp = Files.createTempDirectory("amgai_rollback_").toFile()
        try {
            val mem = ExperienceMemoryStore(tmp.resolve("mem"))
            val evo = AutonomousEvolutionSystem(mem, tmp.resolve("ckpts"))
            val net = AmgaiNetwork(seed = 88L)
            val envs = listOf({ OpenWorldArenaSim(maxSteps = 25) })

            // A zero-mutation, evaluation-only candidate must tie the baseline exactly.
            // Promotion requires strict improvement, so this deterministically exercises rollback.
            val res = evo.evolveOneGeneration(
                activeNetwork = net,
                envFactories = envs,
                mutationStd = 0f,
                evalSeeds = listOf(11L, 22L),
                rng = Random(7L),
                allowCandidateTraining = false
            )
            assertTrue("A non-improving candidate should roll back", res.rolledBack)
            assertTrue(!res.promoted)
            assertEquals(0, mem.loadOrCreateProfile("sandbox_open_world").episodesPlayed)
            assertTrue(tmp.resolve("ckpts/amgai_baseline_best.bin").exists())
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `learned skill composition provenance persists and legacy rows remain readable`() {
        val tmp = Files.createTempDirectory("amgai_skill_provenance_").toFile()
        try {
            tmp.resolve("shared").mkdirs()
            val legacy = listOf(
                "legacy_skill",
                "legacy_game",
                "10",
                "JUMP:0.2:10:11",
                "2.0",
                "1",
                "100"
            ).joinToString("\t")
            tmp.resolve("shared/learned_programs.tsv").writeText("$legacy\n")

            val legacyLoaded = ExperienceMemoryStore(tmp).loadLearnedSkillPrograms().single()
            assertTrue(!legacyLoaded.derivedFromComposition)
            assertEquals(1L, legacyLoaded.evidenceCount)

            val composed = LearnedSkillProgram(
                skillId = "compose_new",
                gameId = "target_game",
                triggerSignature = 20L,
                steps = listOf(LearnedSkillStep(ActionType.JUMP, listOf(0.3f), 20L, 21L)),
                accumulatedOutcome = 0.4,
                evidenceCount = 0L,
                inheritedPriorOutcome = 1.5,
                derivedFromComposition = true
            )
            val store = ExperienceMemoryStore(tmp)
            store.saveLearnedSkillPrograms(listOf(composed))
            val reloaded = ExperienceMemoryStore(tmp).loadLearnedSkillPrograms().single()
            assertTrue(reloaded.derivedFromComposition)
            assertEquals(0L, reloaded.evidenceCount)
            assertEquals(1.5, reloaded.inheritedPriorOutcome, 1e-6)
            assertEquals(0L, reloaded.localOutcomeSamples)

            // Zero is a meaningful direct-evidence count for a derived hypothesis.
            val rawLine = tmp.resolve("shared/learned_programs.tsv").readLines().single()
            assertEquals("0", rawLine.split('\t')[11])
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `legacy learned skill rows remain readable after persistence extensions`() {
        val tmp = Files.createTempDirectory("amgai_legacy_skills_").toFile()
        try {
            val shared = tmp.resolve("shared")
            shared.mkdirs()
            // Historical 13-column row: no composition-lineage columns and no per-step
            // measured-outcome suffix. The loader must retain its original defaults.
            shared.resolve("learned_programs.tsv").writeText(
                "legacy_skill\tgame_legacy\t9\tMOVE_NORTH:0.1:9:10\t1.0\t2\t123\t\t\t0.0\t0\t3\t4\n"
            )

            val restored = ExperienceMemoryStore(tmp).loadLearnedSkillPrograms()
            assertEquals(1, restored.size)
            assertEquals("legacy_skill", restored.single().skillId)
            assertEquals(ActionType.MOVE_NORTH, restored.single().steps.single().action)
            assertEquals(0.0, restored.single().steps.single().measuredOutcomeSum, 1e-6)
            assertEquals(0L, restored.single().steps.single().measuredOutcomeSamples)
            assertEquals(3L, restored.single().evidenceCount)
            assertEquals(4L, restored.single().targetCalibrationSamples)
            assertEquals(null, restored.single().derivedFromSkillId)
            assertEquals(null, restored.single().secondaryDerivedFromSkillId)
        } finally {
            tmp.deleteRecursively()
        }
    }


    @Test
    fun `learned program recovery skips malformed steps and keeps valid route actions`() {
        val tmp = Files.createTempDirectory("amgai_skill_recovery_").toFile()
        try {
            val store = ExperienceMemoryStore(tmp)
            store.saveLearnedSkillPrograms(
                listOf(
                    LearnedSkillProgram(
                        skillId = "recoverable_route",
                        gameId = "game_recovery",
                        triggerSignature = 77L,
                        steps = listOf(
                            LearnedSkillStep(ActionType.MOVE_NORTH),
                            LearnedSkillStep(ActionType.JUMP)
                        ),
                        accumulatedOutcome = 0.8,
                        evidenceCount = 2L
                    )
                )
            )
            val persisted = tmp.resolve("shared/learned_programs.tsv")
            val damaged = persisted.readText().replaceFirst(
                "MOVE_NORTH:",
                "UNKNOWN_ACTION:"
            )
            persisted.writeText(damaged)

            val recovered = ExperienceMemoryStore(tmp).loadLearnedSkillPrograms()
                .single { it.skillId == "recoverable_route" }
            assertEquals(1, recovered.steps.size)
            assertEquals(ActionType.JUMP, recovered.steps.single().action)
            assertEquals(0.8, recovered.accumulatedOutcome, 1e-6)
        } finally {
            tmp.deleteRecursively()
        }
    }

}

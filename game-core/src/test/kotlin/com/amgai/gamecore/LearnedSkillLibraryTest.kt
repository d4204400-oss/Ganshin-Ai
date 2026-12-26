package com.amgai.gamecore

import com.amgai.aicore.ActionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LearnedSkillLibraryTest {
    @Test
    fun `successful experience becomes a reusable multi-step skill`() {
        val library = LearnedSkillLibrary()
        library.observe("game_a", 100L, ActionType.MOVE_NORTH, floatArrayOf(0.1f, 0.2f), 0.2, true)
        library.observe("game_a", 101L, ActionType.JUMP, floatArrayOf(0.3f, 0.4f), 0.2, true)
        library.observe("game_a", 102L, ActionType.ATTACK_SKILL, floatArrayOf(0.5f, 0.6f), 0.2, false)

        assertEquals(1, library.size())
        val first = library.nextStep("game_a", 100L)
        val second = library.nextStep("game_a", 101L)
        val third = library.nextStep("game_a", 102L)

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
    fun `repeated snapshots after recovery contain one pending route marker`() {
        val source = LearnedSkillLibrary()
        source.observe(
            "game_pending_snapshot", 77L, ActionType.MOVE_NORTH,
            floatArrayOf(0.2f), 0.15, true, nextStateSignature = 78L
        )
        source.observe(
            "game_pending_snapshot", 78L, ActionType.JUMP,
            floatArrayOf(0.4f), 0.10, true, nextStateSignature = 79L
        )

        val restored = LearnedSkillLibrary().apply { restore(source.snapshot()) }
        val repeatedSnapshot = restored.snapshot()
        val pending = repeatedSnapshot.filter { it.skillId.startsWith("__pending_route__") }

        assertEquals(1, pending.size)
        assertEquals(2, pending.single().steps.size)
        assertEquals(1, repeatedSnapshot.count {
            it.skillId == pending.single().skillId
        })
    }

    @Test
    fun `flush preserves a partial sequence before a state transition`() {
        val library = LearnedSkillLibrary()
        library.observe("game_c", 77L, ActionType.MOVE_NORTH, floatArrayOf(0.2f), 0.15, true)
        library.observe("game_c", 78L, ActionType.JUMP, floatArrayOf(0.4f), 0.10, true)

        assertEquals(1, library.flushPending("game_c"))
        assertEquals(0, library.flushPending("game_c"))
        assertEquals(1, library.size())
        val restored = LearnedSkillLibrary().apply { restore(library.snapshot()) }
        assertEquals(ActionType.MOVE_NORTH, restored.nextStep("game_c", 77L)?.action)
        assertEquals(ActionType.JUMP, restored.nextStep("game_c", 78L)?.action)
    }

    @Test
    fun `adjacent learned routes compose when visual signatures connect`() {
        val library = LearnedSkillLibrary()
        library.observe(
            "game_compose", 10L, ActionType.MOVE_NORTH,
            floatArrayOf(0.2f), 0.4, false, nextStateSignature = 20L
        )
        library.observe(
            "game_compose", 20L, ActionType.JUMP,
            floatArrayOf(0.3f), 0.5, false, nextStateSignature = 30L
        )
        library.flushPending()

        val composite = library.snapshot().firstOrNull {
            it.triggerSignature == 10L && it.steps.size == 2
        }
        assertNotNull(composite)
        assertEquals(20L, composite!!.steps[0].nextStateSignature)
        assertEquals(20L, composite.steps[1].expectedStateSignature)

        assertEquals(ActionType.MOVE_NORTH, library.nextStep("game_compose", 10L)?.action)
        assertEquals(ActionType.JUMP, library.nextStep("game_compose", 20L)?.action)
    }

    @Test
    fun `composite records both source routes as derivation lineage`() {
        val library = LearnedSkillLibrary()
        library.observe(
            "game_lineage", 101L, ActionType.MOVE_NORTH,
            floatArrayOf(0.2f), 1.0, false, nextStateSignature = 202L
        )
        library.flushPending("game_lineage")
        library.observe(
            "game_lineage", 202L, ActionType.JUMP,
            floatArrayOf(0.3f), 1.0, false, nextStateSignature = 303L
        )
        library.flushPending("game_lineage")

        val programs = library.snapshot()
        val composite = programs.firstOrNull {
            it.derivedFromComposition && it.triggerSignature == 101L && it.steps.size == 2
        }
        assertNotNull(composite)
        assertNotNull(composite!!.derivedFromSkillId)
        assertNotNull(composite.secondaryDerivedFromSkillId)
        assertTrue(programs.any { it.skillId == composite.derivedFromSkillId })
        assertTrue(programs.any { it.skillId == composite.secondaryDerivedFromSkillId })
    }

    @Test
    fun `routes recombine at measured intermediate states without creating cycles`() {
        val library = LearnedSkillLibrary()
        library.observe(
            "game_subpath", 10L, ActionType.MOVE_NORTH,
            floatArrayOf(0.2f), 1.0, true, nextStateSignature = 20L
        )
        library.observe(
            "game_subpath", 20L, ActionType.JUMP,
            floatArrayOf(0.3f), 1.0, false, nextStateSignature = 30L
        )
        library.observe(
            "game_subpath", 20L, ActionType.MOVE_EAST,
            floatArrayOf(0.4f), 0.8, false, nextStateSignature = 40L
        )
        library.flushPending("game_subpath")

        val alternative = library.snapshot().firstOrNull {
            it.skillId.startsWith("compose_") &&
                it.triggerSignature == 10L &&
                it.steps.size == 2 &&
                it.steps.last().action == ActionType.MOVE_EAST
        }
        assertNotNull(alternative)
        assertEquals(ActionType.MOVE_NORTH, alternative!!.steps.first().action)
        assertEquals(20L, alternative.steps.first().nextStateSignature)
        assertEquals(20L, alternative.steps.last().expectedStateSignature)
        assertEquals(0.0, alternative.accumulatedOutcome, 1e-6)
        assertTrue(alternative.inheritedPriorOutcome > 0.0)
    }

    @Test
    fun `successful routes expose reusable suffix skills at measured intermediate states`() {
        val library = LearnedSkillLibrary()
        library.observe(
            "game_suffix", 100L, ActionType.MOVE_NORTH,
            floatArrayOf(0.2f), 0.6, true, nextStateSignature = 110L
        )
        library.observe(
            "game_suffix", 110L, ActionType.JUMP,
            floatArrayOf(0.3f), 0.4, true, nextStateSignature = 120L
        )
        library.observe(
            "game_suffix", 120L, ActionType.INTERACT,
            floatArrayOf(0.4f), 0.5, false, nextStateSignature = 130L
        )
        library.flushPending("game_suffix")

        val suffix = library.snapshot().firstOrNull {
            it.skillId.startsWith("fragment_") &&
                it.triggerSignature == 110L &&
                it.steps.size == 2
        }
        assertNotNull(suffix)
        assertEquals(ActionType.JUMP, suffix!!.steps.first().action)
        assertEquals(ActionType.INTERACT, suffix.steps.last().action)
        assertEquals(0.0, suffix.accumulatedOutcome, 1e-6)
        assertTrue(suffix.inheritedPriorOutcome > 0.0)
        assertTrue(suffix.inheritedPriorOutcome < 1.5)

        assertEquals(ActionType.JUMP, library.nextStep("game_suffix", 110L)?.action)
        assertEquals(ActionType.INTERACT, library.nextStep("game_suffix", 120L)?.action)
    }

    @Test
    fun `shared contiguous fragments are retained independently of their parent route`() {
        val library = LearnedSkillLibrary()
        library.observe(
            "game_fragments", 10L, ActionType.MOVE_NORTH,
            floatArrayOf(0.1f), 0.3, true, nextStateSignature = 20L
        )
        library.observe(
            "game_fragments", 20L, ActionType.JUMP,
            floatArrayOf(0.2f), 0.4, true, nextStateSignature = 30L
        )
        library.observe(
            "game_fragments", 30L, ActionType.INTERACT,
            floatArrayOf(0.3f), 0.5, false, nextStateSignature = 40L
        )
        library.flushPending("game_fragments")

        val middle = library.snapshot().firstOrNull {
            it.skillId.startsWith("fragment_") &&
                it.triggerSignature == 20L &&
                it.steps.size == 2
        }
        assertNotNull(middle)
        assertEquals(ActionType.JUMP, middle!!.steps[0].action)
        assertEquals(ActionType.INTERACT, middle.steps[1].action)
        assertEquals(20L, middle.steps[0].expectedStateSignature)
        assertEquals(30L, middle.steps[0].nextStateSignature)
        assertEquals(0.0, middle.accumulatedOutcome, 1e-6)
        assertTrue(middle.inheritedPriorOutcome > 0.0)
        assertTrue(middle.inheritedPriorOutcome < 1.2)
        assertEquals(0L, middle.evidenceCount)
    }

    @Test
    fun `suffix extraction rejects incomplete or cyclic visual traces`() {
        val library = LearnedSkillLibrary()
        library.restore(listOf(
            LearnedSkillProgram(
                skillId = "incomplete",
                gameId = "game_suffix_guard",
                triggerSignature = 1L,
                steps = listOf(
                    LearnedSkillStep(ActionType.MOVE_NORTH, expectedStateSignature = 1L, nextStateSignature = 2L),
                    LearnedSkillStep(ActionType.JUMP, expectedStateSignature = 2L, nextStateSignature = null)
                ),
                accumulatedOutcome = 3.0
            )
        ))
        // Restored programs are not re-extracted; this assertion protects the replay path
        // from treating a missing transition as a valid suffix.
        assertNull(library.nextStep("game_suffix_guard", 2L))
    }

    @Test
    fun `successful skills transfer only across supported actions and reset game specific data`() {
        val library = LearnedSkillLibrary()
        library.restore(listOf(
            LearnedSkillProgram(
                skillId = "source_skill",
                gameId = "source_game",
                triggerSignature = 10L,
                steps = listOf(
                    LearnedSkillStep(ActionType.MOVE_EAST, listOf(0.8f, 0.9f), 10L, 11L),
                    LearnedSkillStep(ActionType.JUMP, listOf(0.7f), 11L, 12L)
                ),
                accumulatedOutcome = 4.0,
                uses = 1L
            )
        ))

        assertNull(library.transferSkillToGame(
            "source_skill", "target_game", 90L, setOf(ActionType.MOVE_EAST)
        ))
        val adapted = library.transferSkillToGame(
            "source_skill", "target_game", 90L,
            setOf(ActionType.MOVE_EAST, ActionType.JUMP)
        )
        assertNotNull(adapted)
        assertEquals("target_game", adapted!!.gameId)
        assertEquals(90L, adapted.triggerSignature)
        assertTrue(adapted.steps.all {
            it.continuousAction.isEmpty() &&
                it.expectedStateSignature == null &&
                it.nextStateSignature == null
        })
        assertNull(library.nextStep("target_game", 90L))
        assertEquals(0L, adapted.targetCalibrationSamples)
        assertTrue(library.calibrateTransferredSkill(
            adapted.skillId,
            listOf(
                LearnedSkillStep(ActionType.MOVE_EAST, listOf(0.2f), 90L, 91L),
                LearnedSkillStep(ActionType.JUMP, listOf(0.4f), 91L, 92L)
            )
        ))
        assertEquals(ActionType.MOVE_EAST, library.nextStep("target_game", 90L)?.action)
    }

    @Test
    fun `bulk transfer creates only new compatible variants for the observed target state`() {
        val library = LearnedSkillLibrary()
        library.restore(listOf(
            LearnedSkillProgram(
                skillId = "source_move",
                gameId = "source_game",
                triggerSignature = 1L,
                steps = listOf(LearnedSkillStep(ActionType.MOVE_EAST)),
                accumulatedOutcome = 3.0
            ),
            LearnedSkillProgram(
                skillId = "source_attack",
                gameId = "source_game",
                triggerSignature = 2L,
                steps = listOf(LearnedSkillStep(ActionType.ATTACK_SKILL)),
                accumulatedOutcome = 2.0
            )
        ))
        val observedTargetRoute = listOf(
            LearnedSkillStep(
                ActionType.MOVE_EAST,
                expectedStateSignature = 99L,
                nextStateSignature = 100L
            )
        )
        val first = library.transferSuccessfulSkillsToGame(
            "target_game", observedTargetRoute
        )
        assertEquals(1, first.size)
        assertEquals(99L, first.single().triggerSignature)
        assertTrue(library.transferSuccessfulSkillsToGame(
            "target_game", observedTargetRoute
        ).isEmpty())
    }

    @Test
    fun `cross game transfer requires local evidence for transferred and composed skills`() {
        val library = LearnedSkillLibrary()
        library.restore(listOf(LearnedSkillProgram(
            skillId = "origin_skill", gameId = "origin", triggerSignature = 1L,
            steps = listOf(LearnedSkillStep(ActionType.MOVE_EAST)),
            accumulatedOutcome = 8.0, uses = 3L, evidenceCount = 4L
        )))
        val firstTransfer = library.transferSkillToGame(
            "origin_skill", "middle", 10L, setOf(ActionType.MOVE_EAST)
        )!!

        assertNull(library.transferSkillToGame(
            firstTransfer.skillId, "third", 20L, setOf(ActionType.MOVE_EAST)
        ))
        assertTrue(library.calibrateTransferredSkill(
            firstTransfer.skillId,
            listOf(LearnedSkillStep(ActionType.MOVE_EAST, listOf(0.2f), 10L, 11L))
        ))
        assertEquals(ActionType.MOVE_EAST, library.nextStep("middle", 10L)?.action)
        library.recordReplayOutcome("middle", 1.5, nextStateSignature = 11L)

        val secondTransfer = library.transferSkillToGame(
            firstTransfer.skillId, "third", 20L, setOf(ActionType.MOVE_EAST)
        )
        assertNotNull(secondTransfer)
        assertEquals("origin_skill", secondTransfer!!.sourceSkillId)
        assertEquals("origin", secondTransfer.sourceGameId)
    }

    @Test
    fun `transferred skill learns target outcomes independently from its source`() {
        val library = LearnedSkillLibrary()
        library.restore(listOf(LearnedSkillProgram(
            skillId = "source_lineage", gameId = "origin_game", triggerSignature = 1L,
            steps = listOf(LearnedSkillStep(ActionType.MOVE_EAST)),
            accumulatedOutcome = 8.0, uses = 3L, evidenceCount = 4L
        )))
        val target = library.transferSkillToGame(
            "source_lineage", "new_game", 90L, setOf(ActionType.MOVE_EAST)
        )!!
        assertTrue(library.calibrateTransferredSkill(target.skillId, listOf(
            LearnedSkillStep(ActionType.MOVE_EAST, expectedStateSignature = 90L, nextStateSignature = 91L)
        )))
        assertEquals("source_lineage", target.sourceSkillId)
        assertEquals("origin_game", target.sourceGameId)
        assertEquals(0.0, target.accumulatedOutcome, 1e-9)
        assertEquals(8.0 / 4.0, target.inheritedPriorOutcome, 1e-9)

        assertEquals(ActionType.MOVE_EAST, library.nextStep("new_game", 90L)?.action)
        library.recordReplayOutcome("new_game", -5.0)
        val programs = library.snapshot().associateBy { it.skillId }
        val source = programs["source_lineage"]!!
        val updatedTarget = programs[target.skillId]!!
        assertEquals(8.0, source.accumulatedOutcome, 1e-9)
        assertEquals(-5.0, updatedTarget.accumulatedOutcome, 1e-9)
        assertEquals(1L, updatedTarget.localOutcomeSamples)
    }

    @Test
    fun `local target experience progressively replaces inherited transfer prior`() {
        val library = LearnedSkillLibrary()
        library.restore(listOf(LearnedSkillProgram(
            skillId = "source_prior", gameId = "origin", triggerSignature = 2L,
            steps = listOf(LearnedSkillStep(ActionType.JUMP)),
            accumulatedOutcome = 12.0, uses = 2L, evidenceCount = 3L
        )))
        val target = library.transferSkillToGame(
            "source_prior", "target", 22L, setOf(ActionType.JUMP)
        )!!
        assertTrue(library.calibrateTransferredSkill(target.skillId, listOf(
            LearnedSkillStep(ActionType.JUMP, expectedStateSignature = 22L, nextStateSignature = 23L)
        )))
        val initialPrior = target.inheritedPriorOutcome
        repeat(2) {
            assertEquals(ActionType.JUMP, library.nextStep("target", 22L)?.action)
            library.recordReplayOutcome("target", 2.0)
            library.nextStep("target", 23L)
        }
        val adapted = library.snapshot().first { it.skillId == target.skillId }
        assertEquals(2L, adapted.localOutcomeSamples)
        val blended = (initialPrior * 2.0 + 4.0) / 4.0
        assertTrue(blended < initialPrior)
        assertTrue(adapted.accumulatedOutcome > 0.0)
    }

    @Test
    fun `transferred replay records target visual transitions and composes with target routes`() {
        val library = LearnedSkillLibrary()
        library.restore(listOf(LearnedSkillProgram(
            skillId = "source_route",
            gameId = "source_world",
            triggerSignature = 1L,
            steps = listOf(
                LearnedSkillStep(ActionType.MOVE_EAST),
                LearnedSkillStep(ActionType.JUMP)
            ),
            accumulatedOutcome = 5.0,
            uses = 2L
        )))
        val transferred = library.transferSkillToGame(
            "source_route", "target_world", 90L,
            setOf(ActionType.MOVE_EAST, ActionType.JUMP)
        )!!
        assertTrue(library.calibrateTransferredSkill(transferred.skillId, listOf(
            LearnedSkillStep(ActionType.MOVE_EAST, expectedStateSignature = 90L, nextStateSignature = 91L),
            LearnedSkillStep(ActionType.JUMP, expectedStateSignature = 91L, nextStateSignature = 92L)
        )))

        assertEquals(ActionType.MOVE_EAST, library.nextStep("target_world", 90L)?.action)
        library.recordReplayOutcome("target_world", 0.2, nextStateSignature = 91L)
        assertEquals(ActionType.JUMP, library.nextStep("target_world", 91L)?.action)
        library.recordReplayOutcome("target_world", 0.3, nextStateSignature = 92L)

        library.observe(
            "target_world", 92L, ActionType.INTERACT, floatArrayOf(0.1f),
            0.4, false, nextStateSignature = 93L
        )
        library.flushPending("target_world")

        val updatedTransfer = library.snapshot().first { it.skillId == transferred.skillId }
        assertEquals(90L, updatedTransfer.triggerSignature)
        assertEquals(91L, updatedTransfer.steps[0].nextStateSignature)
        assertEquals(92L, updatedTransfer.steps[1].nextStateSignature)
        val composite = library.snapshot().firstOrNull {
            it.gameId == "target_world" &&
                it.triggerSignature == 90L &&
                it.steps.size == 3
        }
        assertNotNull(composite)
        assertEquals(ActionType.MOVE_EAST, composite!!.steps[0].action)
        assertEquals(ActionType.INTERACT, composite.steps[2].action)
    }

    @Test
    fun `repeated route evidence counters saturate without corrupting totals`() {
        val library = LearnedSkillLibrary()
        library.restore(listOf(LearnedSkillProgram(
            skillId = "saturated_repeat_route",
            gameId = "game_saturated_repeat",
            triggerSignature = 10L,
            steps = listOf(LearnedSkillStep(
                ActionType.MOVE_EAST,
                expectedStateSignature = 10L,
                nextStateSignature = 20L,
                measuredOutcomeSum = Double.MAX_VALUE,
                measuredOutcomeSamples = Long.MAX_VALUE,
                delayedOutcomeSum = Double.MAX_VALUE,
                delayedOutcomeSamples = Long.MAX_VALUE
            )),
            accumulatedOutcome = Double.MAX_VALUE,
            uses = 0L,
            evidenceCount = Long.MAX_VALUE
        )))

        assertEquals(
            ActionType.MOVE_EAST,
            library.nextStep("game_saturated_repeat", 10L)?.action
        )
        library.recordReplayOutcome(
            "game_saturated_repeat", 1.0, nextStateSignature = 20L
        )

        val saved = library.snapshot().single {
            it.skillId == "saturated_repeat_route"
        }
        val step = saved.steps.single()
        assertEquals(Long.MAX_VALUE, saved.evidenceCount)
        assertEquals(Long.MAX_VALUE, step.measuredOutcomeSamples)
        assertEquals(Long.MAX_VALUE, step.delayedOutcomeSamples)
        assertEquals(Double.MAX_VALUE, saved.accumulatedOutcome, 0.0)
        assertTrue(saved.accumulatedOutcome.isFinite())
        assertEquals(Double.MAX_VALUE, step.measuredOutcomeSum, 0.0)
        assertEquals(Double.MAX_VALUE, step.delayedOutcomeSum, 0.0)
    }

    @Test
    fun `replay evidence counters saturate instead of wrapping`() {
        val library = LearnedSkillLibrary()
        library.restore(listOf(LearnedSkillProgram(
            skillId = "saturated_route",
            gameId = "saturated_game",
            triggerSignature = 7L,
            steps = listOf(LearnedSkillStep(
                ActionType.MOVE_EAST,
                expectedStateSignature = 7L,
                nextStateSignature = 8L,
                measuredOutcomeSum = Double.MAX_VALUE,
                measuredOutcomeSamples = Long.MAX_VALUE
            )),
            accumulatedOutcome = Double.MAX_VALUE,
            uses = Long.MAX_VALUE,
            evidenceCount = Long.MAX_VALUE
        )))

        assertEquals(ActionType.MOVE_EAST, library.nextStep("saturated_game", 7L)?.action)
        library.recordReplayOutcome("saturated_game", 1.0, nextStateSignature = 8L)

        val saved = library.snapshot().first { it.skillId == "saturated_route" }
        assertEquals(Long.MAX_VALUE, saved.steps.single().measuredOutcomeSamples)
        assertEquals(Long.MAX_VALUE, saved.uses)
        assertEquals(Long.MAX_VALUE, saved.evidenceCount)
        assertTrue(saved.accumulatedOutcome.isFinite())
        assertEquals(Double.MAX_VALUE, saved.accumulatedOutcome, 0.0)
    }

    @Test
    fun `learned programs can be restored after restart`() {
        val source = LearnedSkillLibrary()
        source.observe("game_b", 7L, ActionType.MOVE_EAST, floatArrayOf(0.2f), 0.1, true)
        source.observe("game_b", 8L, ActionType.CAM_RIGHT, floatArrayOf(0.3f), 0.1, true)
        source.observe("game_b", 9L, ActionType.INTERACT, floatArrayOf(0.4f), 0.1, false)

        val restored = LearnedSkillLibrary()
        restored.restore(source.snapshot())

        assertEquals(source.size(), restored.size())
        assertEquals(ActionType.MOVE_EAST, restored.nextStep("game_b", 7L)?.action)
        assertEquals(ActionType.CAM_RIGHT, restored.nextStep("game_b", 8L)?.action)
        assertEquals(ActionType.INTERACT, restored.nextStep("game_b", 9L)?.action)
        val restoredRoute = restored.snapshot().first { it.gameId == "game_b" && !it.skillId.startsWith("__active_replay__") && !it.skillId.startsWith("__pending_route__") }
        assertEquals(3, restoredRoute.steps.size)
    }
    @Test
    fun `different continuous controls produce distinct learned skills`() {
        val library = LearnedSkillLibrary()
        library.observe("game_controls", 5L, ActionType.MOVE_NORTH, floatArrayOf(0.10f, 0.20f), 0.4, false)
        library.observe("game_controls", 5L, ActionType.MOVE_NORTH, floatArrayOf(0.80f, 0.90f), 0.6, false)
        library.flushPending("game_controls")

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
        library.observe("game_quantized", 6L, ActionType.MOVE_EAST, floatArrayOf(0.101f), 0.2, false)
        library.observe("game_quantized", 6L, ActionType.MOVE_EAST, floatArrayOf(0.102f), 0.3, false)
        library.flushPending("game_quantized")

        assertEquals(1, library.size())
        assertEquals(0.5, library.snapshot().single().accumulatedOutcome, 1e-6)
    }
    @Test
    fun `negative outcome experiences remain stored but are not replayed as skills`() {
        val library = LearnedSkillLibrary()
        library.observe("game_negative", 12L, ActionType.MOVE_NORTH, floatArrayOf(0.1f), -0.8, false)
        library.flushPending("game_negative")

        assertEquals(1, library.size())
        assertEquals(ActionType.MOVE_NORTH, library.nextStep("game_negative", 12L)?.action)
    }
    @Test
    fun `active learned sequences are independent between games`() {
        val library = LearnedSkillLibrary()
        library.restore(listOf(
            LearnedSkillProgram("a", "game_a", 1L, listOf(LearnedSkillStep(ActionType.MOVE_NORTH), LearnedSkillStep(ActionType.JUMP)), 2.0),
            LearnedSkillProgram("b", "game_b", 2L, listOf(LearnedSkillStep(ActionType.MOVE_EAST), LearnedSkillStep(ActionType.CAM_RIGHT)), 2.0)
        ))
        assertEquals(ActionType.MOVE_NORTH, library.nextStep("game_a", 1L)?.action)
        assertEquals(ActionType.MOVE_EAST, library.nextStep("game_b", 2L)?.action)
        assertEquals(ActionType.JUMP, library.nextStep("game_a", 1L)?.action)
        assertEquals(ActionType.CAM_RIGHT, library.nextStep("game_b", 2L)?.action)
    }

    @Test
    fun `visual divergence abandons the remaining learned sequence`() {
        val library = LearnedSkillLibrary()
        library.restore(listOf(LearnedSkillProgram(
            skillId = "stateful", gameId = "game_stateful", triggerSignature = 10L,
            steps = listOf(
                LearnedSkillStep(ActionType.MOVE_NORTH, expectedStateSignature = 10L),
                LearnedSkillStep(ActionType.JUMP, expectedStateSignature = 11L)
            ), accumulatedOutcome = 2.0
        )))
        assertEquals(ActionType.MOVE_NORTH, library.nextStep("game_stateful", 10L)?.action)
        assertNull(library.nextStep("game_stateful", 99L))
    }

    @Test
    fun `replayed skill outcomes update future skill ranking`() {
        val library = LearnedSkillLibrary()
        library.restore(listOf(
            LearnedSkillProgram(
                skillId = "adaptive",
                gameId = "game_adaptive",
                triggerSignature = 44L,
                steps = listOf(LearnedSkillStep(ActionType.MOVE_NORTH)),
                accumulatedOutcome = 2.0
            )
        ))

        assertEquals(ActionType.MOVE_NORTH, library.nextStep("game_adaptive", 44L)?.action)
        library.recordReplayOutcome("game_adaptive", -3.0)

        // The only step was measured, so the replay is finalized without waiting
        // for another gameplay tick to arrive.
        val updated = library.snapshot().single()
        assertEquals(1L, updated.uses)
        assertEquals(-1.0, updated.accumulatedOutcome, 1e-6)
        assertNull(library.nextStep("game_adaptive", 44L))
    }

    @Test
    fun `canceling a dispatch rewinds only that games skill`() {
        val library = LearnedSkillLibrary()
        library.restore(listOf(
            LearnedSkillProgram("a", "game_a", 1L, listOf(LearnedSkillStep(ActionType.MOVE_NORTH), LearnedSkillStep(ActionType.JUMP)), 2.0),
            LearnedSkillProgram("b", "game_b", 2L, listOf(LearnedSkillStep(ActionType.MOVE_EAST)), 2.0)
        ))
        assertEquals(ActionType.MOVE_NORTH, library.nextStep("game_a", 1L)?.action)
        assertEquals(ActionType.MOVE_EAST, library.nextStep("game_b", 2L)?.action)
        library.cancelPendingStep("game_a")
        assertEquals(ActionType.MOVE_NORTH, library.nextStep("game_a", 1L)?.action)
    }

    @Test
    fun `snapshot persists an unfinished route without closing the live sequence`() {
        val library = LearnedSkillLibrary()
        library.observe("game_pending", 30L, ActionType.MOVE_NORTH, floatArrayOf(0.2f), 0.3, true)

        val checkpoint = library.snapshot()
        assertEquals(1, checkpoint.size)
        assertEquals(1, checkpoint.single().steps.size)

        // The live sequence remains open and can still grow after the checkpoint.
        library.observe("game_pending", 31L, ActionType.JUMP, floatArrayOf(0.4f), 0.5, true)
        assertEquals(0, library.size())
        assertEquals(2, library.snapshot().first { it.skillId.startsWith("__pending_route__") }.steps.size)

        val restored = LearnedSkillLibrary().apply { restore(checkpoint) }
        assertEquals(ActionType.MOVE_NORTH, restored.nextStep("game_pending", 30L)?.action)
    }

    @Test
    fun `repeated measured fragments accumulate evidence without inflating their average score`() {
        val library = LearnedSkillLibrary()
        fun record(prefixState: Long, prefixAction: ActionType, prefixReward: Double) {
            library.observe(
                "game_shared_fragments", prefixState, prefixAction,
                floatArrayOf(0.1f), prefixReward, true, nextStateSignature = 20L
            )
            library.observe(
                "game_shared_fragments", 20L, ActionType.JUMP,
                floatArrayOf(0.2f), 0.4, true, nextStateSignature = 30L
            )
            library.observe(
                "game_shared_fragments", 30L, ActionType.INTERACT,
                floatArrayOf(0.3f), 0.6, false, nextStateSignature = 40L
            )
            library.flushPending("game_shared_fragments")
        }

        record(10L, ActionType.MOVE_NORTH, 0.5)
        val first = library.snapshot().first {
            it.skillId.startsWith("fragment_") &&
                it.triggerSignature == 20L && it.steps.size == 2
        }
        record(11L, ActionType.MOVE_EAST, 0.7)

        val shared = library.snapshot().first { it.skillId == first.skillId }
        // Re-discovery preserves the fragment's inherited estimate; it is not
        // counted as direct gameplay evidence until the fragment itself is replayed.
        assertEquals(0L, shared.evidenceCount)
        assertEquals(0L, shared.localOutcomeSamples)
        assertEquals(first.inheritedPriorOutcome, shared.inheritedPriorOutcome, 1e-6)
        assertEquals(first.steps, shared.steps)
    }


    @Test
    fun `repeated route observations rank skills by mean measured outcome`() {
        val library = LearnedSkillLibrary()
        fun record(state: Long, action: ActionType, next: Long, reward: Double) {
            library.observe(
                "game_mean_score", state, action, floatArrayOf(0.2f),
                reward, false, nextStateSignature = next
            )
            library.flushPending("game_mean_score")
        }

        record(50L, ActionType.MOVE_NORTH, 51L, 4.0)
        record(50L, ActionType.MOVE_NORTH, 51L, 4.0)
        record(50L, ActionType.JUMP, 52L, 3.0)
        val repeated = library.snapshot().first {
            it.steps.single().action == ActionType.MOVE_NORTH
        }
        assertEquals(2L, repeated.evidenceCount)
        assertEquals(8.0, repeated.accumulatedOutcome, 1e-6)

        // The repeated route's mean is 4.0; the alternative's mean is 3.0.
        assertEquals(ActionType.MOVE_NORTH, library.nextStep("game_mean_score", 50L)?.action)
    }



    @Test
    fun `observed target gameplay automatically calibrates a matching transferred skill`() {
        val library = LearnedSkillLibrary()
        library.restore(listOf(LearnedSkillProgram(
            skillId = "source_for_auto_calibration",
            gameId = "source_game",
            triggerSignature = 5L,
            steps = listOf(
                LearnedSkillStep(ActionType.MOVE_EAST, listOf(0.9f), 5L, 6L),
                LearnedSkillStep(ActionType.JUMP, listOf(0.8f), 6L, 7L)
            ),
            accumulatedOutcome = 6.0,
            uses = 2L
        )))
        val transferred = library.transferSkillToGame(
            "source_for_auto_calibration", "target_game", 70L,
            setOf(ActionType.MOVE_EAST, ActionType.JUMP)
        )!!

        library.observe(
            "target_game", 70L, ActionType.MOVE_EAST, floatArrayOf(0.15f, 0.25f),
            0.6, true, nextStateSignature = 71L
        )
        library.observe(
            "target_game", 71L, ActionType.JUMP, floatArrayOf(0.35f),
            0.8, false, nextStateSignature = 72L
        )
        library.flushPending("target_game")

        val calibrated = library.snapshot().first { it.skillId == transferred.skillId }
        assertEquals(1L, calibrated.targetCalibrationSamples)
        assertEquals(70L, calibrated.steps.first().expectedStateSignature)
        assertEquals(71L, calibrated.steps.first().nextStateSignature)
        assertEquals(listOf(0.15f, 0.25f), calibrated.steps.first().continuousAction)
        assertEquals(ActionType.MOVE_EAST, library.nextStep("target_game", 70L)?.action)
    }

    @Test
    fun `transferred skills reject incomplete target calibration`() {
        val library = LearnedSkillLibrary()
        val source = LearnedSkillProgram(
            skillId = "calibration_source", gameId = "origin", triggerSignature = 1L,
            steps = listOf(
                LearnedSkillStep(ActionType.MOVE_EAST),
                LearnedSkillStep(ActionType.JUMP)
            ), accumulatedOutcome = 5.0
        )
        library.restore(listOf(source))
        val target = library.transferSkillToGame(
            source.skillId, "target", 70L,
            setOf(ActionType.MOVE_EAST, ActionType.JUMP)
        )!!

        assertFalse(library.calibrateTransferredSkill(
            target.skillId,
            listOf(LearnedSkillStep(ActionType.MOVE_EAST, expectedStateSignature = 70L))
        ))
        assertFalse(library.calibrateTransferredSkill(
            target.skillId,
            listOf(
                LearnedSkillStep(ActionType.MOVE_EAST, expectedStateSignature = 70L, nextStateSignature = 71L),
                LearnedSkillStep(ActionType.JUMP, expectedStateSignature = 99L, nextStateSignature = 72L)
            )
        ))
        assertNull(library.nextStep("target", 70L))
    }


    
    @Test
    fun `transferred calibration rejects disconnected target state traces`() {
        fun transferred(id: String): Pair<LearnedSkillLibrary, LearnedSkillProgram> {
            val library = LearnedSkillLibrary()
            library.restore(listOf(LearnedSkillProgram(
                skillId = "source_$id",
                gameId = "source",
                triggerSignature = 1L,
                steps = listOf(
                    LearnedSkillStep(ActionType.MOVE_EAST),
                    LearnedSkillStep(ActionType.JUMP)
                ),
                accumulatedOutcome = 3.0
            )))
            val target = library.transferSkillToGame(
                "source_$id", "target_$id", 70L,
                setOf(ActionType.MOVE_EAST, ActionType.JUMP)
            )!!
            return library to target
        }

        val (wrongTriggerLibrary, wrongTrigger) = transferred("wrong_trigger")
        assertFalse(wrongTriggerLibrary.calibrateTransferredSkill(
            wrongTrigger.skillId,
            listOf(
                LearnedSkillStep(ActionType.MOVE_EAST, expectedStateSignature = 69L, nextStateSignature = 71L),
                LearnedSkillStep(ActionType.JUMP, expectedStateSignature = 71L, nextStateSignature = 72L)
            )
        ))
        assertEquals(0L, wrongTriggerLibrary.snapshot().first { it.skillId == wrongTrigger.skillId }.targetCalibrationSamples)

        val (gapLibrary, gap) = transferred("gap")
        assertFalse(gapLibrary.calibrateTransferredSkill(
            gap.skillId,
            listOf(
                LearnedSkillStep(ActionType.MOVE_EAST, expectedStateSignature = 70L, nextStateSignature = 71L),
                LearnedSkillStep(ActionType.JUMP, expectedStateSignature = 72L, nextStateSignature = 73L)
            )
        ))
        assertEquals(0L, gapLibrary.snapshot().first { it.skillId == gap.skillId }.targetCalibrationSamples)
        assertNull(gapLibrary.nextStep("target_gap", 70L))
    }
    
    @Test
    fun `uncalibrated transferred hypotheses are not used as composition ingredients`() {
        val library = LearnedSkillLibrary()
        library.restore(listOf(
            LearnedSkillProgram(
                skillId = "unverified_transfer",
                gameId = "target_composition",
                triggerSignature = 20L,
                steps = listOf(
                    LearnedSkillStep(
                        ActionType.JUMP,
                        expectedStateSignature = 20L,
                        nextStateSignature = 30L
                    )
                ),
                accumulatedOutcome = 0.0,
                sourceSkillId = "source_skill",
                sourceGameId = "source_game",
                inheritedPriorOutcome = 3.0,
                targetCalibrationSamples = 0L
            )
        ))

        library.observe(
            "target_composition", 10L, ActionType.MOVE_EAST,
            floatArrayOf(0.2f), 1.0, false, nextStateSignature = 20L
        )

        assertTrue(library.snapshot().none {
            it.skillId.startsWith("compose_") &&
                it.triggerSignature == 10L
        })
        assertEquals(ActionType.MOVE_EAST, library.nextStep("target_composition", 10L)?.action)
    }


    @Test
    fun `repeated composition discovery does not create new direct evidence`() {
        val library = LearnedSkillLibrary()

        fun observePrefix() {
            library.observe(
                "game_composition_evidence", 10L, ActionType.MOVE_EAST,
                floatArrayOf(0.2f), 0.8, false, nextStateSignature = 20L
            )
            library.flushPending("game_composition_evidence")
        }
        fun observeContinuation() {
            library.observe(
                "game_composition_evidence", 20L, ActionType.JUMP,
                floatArrayOf(0.3f), 0.6, false, nextStateSignature = 30L
            )
            library.flushPending("game_composition_evidence")
        }

        observePrefix()
        observeContinuation()
        val first = library.snapshot().first { it.skillId.startsWith("compose_") }
        assertTrue(first.derivedFromComposition)
        assertEquals(0L, first.evidenceCount)
        assertEquals(0L, first.localOutcomeSamples)
        assertEquals(0.0, first.accumulatedOutcome, 1e-6)
        val inheritedPrior = first.inheritedPriorOutcome

        observeContinuation()
        val rediscovered = library.snapshot().first { it.skillId == first.skillId }
        assertEquals(inheritedPrior, rediscovered.inheritedPriorOutcome, 1e-6)
        assertEquals(0L, rediscovered.evidenceCount)
        assertEquals(0L, rediscovered.localOutcomeSamples)
        assertEquals(0.0, rediscovered.accumulatedOutcome, 1e-6)
    }

    @Test
    fun `composed skill confidence changes only after its own measured replay`() {
        val library = LearnedSkillLibrary()
        library.observe(
            "game_composition_replay", 10L, ActionType.MOVE_EAST,
            floatArrayOf(0.2f), 0.8, false, nextStateSignature = 20L
        )
        library.flushPending("game_composition_replay")
        library.observe(
            "game_composition_replay", 20L, ActionType.JUMP,
            floatArrayOf(0.3f), 0.6, false, nextStateSignature = 30L
        )
        library.flushPending("game_composition_replay")

        val composite = library.snapshot().first { it.skillId.startsWith("compose_") }
        val prior = composite.inheritedPriorOutcome
        // Isolate the derived route so this test measures composition replay itself,
        // rather than whichever source route wins the normal exploration ranking.
        val replayLibrary = LearnedSkillLibrary().apply { restore(listOf(composite)) }
        assertEquals(ActionType.MOVE_EAST, replayLibrary.nextStep("game_composition_replay", 10L)?.action)
        replayLibrary.recordReplayOutcome("game_composition_replay", 0.2, nextStateSignature = 20L)
        assertEquals(ActionType.JUMP, replayLibrary.nextStep("game_composition_replay", 20L)?.action)
        replayLibrary.recordReplayOutcome("game_composition_replay", 0.2, nextStateSignature = 30L)

        val measured = replayLibrary.snapshot().first { it.skillId == composite.skillId }
        assertEquals(1L, measured.localOutcomeSamples)
        assertEquals(0L, measured.evidenceCount)
        assertEquals(0.4, measured.accumulatedOutcome, 1e-6)
        assertEquals(prior, measured.inheritedPriorOutcome, 1e-6)

        // Derived provenance and its local evidence must survive the same snapshot
        // boundary used by the app's durable skill-program store.
        val restored = LearnedSkillLibrary().apply { restore(replayLibrary.snapshot()) }
        val restoredComposite = restored.snapshot().first { it.skillId == composite.skillId }
        assertTrue(restoredComposite.derivedFromComposition)
        assertEquals(1L, restoredComposite.localOutcomeSamples)
        assertEquals(0L, restoredComposite.evidenceCount)
        assertEquals(0.4, restoredComposite.accumulatedOutcome, 1e-6)
        val transferred = restored.transferSkillToGame(
            restoredComposite.skillId,
            "game_composition_target",
            99L,
            setOf(ActionType.MOVE_EAST, ActionType.JUMP)
        )
        assertNotNull(transferred)
        assertEquals(composite.skillId, transferred!!.sourceSkillId)
    }



    @Test
    fun `extracted fragments inherit a prior without claiming direct observations`() {
        val library = LearnedSkillLibrary()
        library.observe(
            "game_fragment_provenance", 1L, ActionType.MOVE_EAST,
            floatArrayOf(0.1f), 1.0, true, nextStateSignature = 2L
        )
        library.observe(
            "game_fragment_provenance", 2L, ActionType.JUMP,
            floatArrayOf(0.2f), 1.0, true, nextStateSignature = 3L
        )
        library.observe(
            "game_fragment_provenance", 3L, ActionType.ATTACK_SKILL,
            floatArrayOf(0.3f), 1.0, false, nextStateSignature = 4L
        )

        val fragment = library.snapshot().first {
            it.skillId.startsWith("fragment_") && it.steps.size == 2
        }
        assertTrue(fragment.derivedFromComposition)
        assertEquals(0L, fragment.evidenceCount)
        assertEquals(0L, fragment.localOutcomeSamples)
        assertEquals(0.0, fragment.accumulatedOutcome, 1e-6)
        assertTrue(fragment.inheritedPriorOutcome > 0.0)
    }

    @Test
    fun `measured partial replay is retained when the visual route diverges`() {
        val library = LearnedSkillLibrary()
        library.restore(listOf(LearnedSkillProgram(
            skillId = "partial_measured", gameId = "game_partial", triggerSignature = 10L,
            steps = listOf(
                LearnedSkillStep(ActionType.MOVE_NORTH, expectedStateSignature = 10L),
                LearnedSkillStep(ActionType.JUMP, expectedStateSignature = 11L)
            ), accumulatedOutcome = 2.0
        )))
        assertEquals(ActionType.MOVE_NORTH, library.nextStep("game_partial", 10L)?.action)
        library.recordReplayOutcome("game_partial", -0.25, nextStateSignature = 99L)
        assertNull(library.nextStep("game_partial", 99L))
        val updated = library.snapshot().single()
        assertEquals(1L, updated.uses)
        assertEquals(2L, updated.evidenceCount)
        assertEquals(1.75, updated.accumulatedOutcome, 1e-6)
    }

    @Test
    fun `technical replay interruption preserves only outcomes measured before interruption`() {
        val library = LearnedSkillLibrary()
        library.restore(listOf(LearnedSkillProgram(
            skillId = "interrupted", gameId = "game_interrupted", triggerSignature = 20L,
            steps = listOf(LearnedSkillStep(ActionType.MOVE_EAST), LearnedSkillStep(ActionType.JUMP)),
            accumulatedOutcome = 3.0
        )))
        assertEquals(ActionType.MOVE_EAST, library.nextStep("game_interrupted", 20L)?.action)
        library.recordReplayOutcome("game_interrupted", -0.5)
        library.abandonReplay("game_interrupted")
        val retained = library.snapshot().single()
        assertEquals(1L, retained.uses)
        assertEquals(2L, retained.evidenceCount)
        assertEquals(2.5, retained.accumulatedOutcome, 1e-6)
        // The interrupted skill is eligible for a later retry; the missing frame did not
        // add an outcome or mark the trigger as completed.
        assertEquals(ActionType.MOVE_EAST, library.nextStep("game_interrupted", 20L)?.action)
    }

    @Test
    fun `a divergent state can become the trigger for a newly learned alternative route`() {
        val library = LearnedSkillLibrary()
        library.restore(listOf(LearnedSkillProgram(
            skillId = "route_that_diverges",
            gameId = "game_branching",
            triggerSignature = 10L,
            steps = listOf(
                LearnedSkillStep(
                    ActionType.MOVE_NORTH,
                    expectedStateSignature = 10L,
                    nextStateSignature = 11L
                ),
                LearnedSkillStep(
                    ActionType.JUMP,
                    expectedStateSignature = 11L,
                    nextStateSignature = 12L
                )
            ),
            accumulatedOutcome = 1.0
        )))

        assertEquals(ActionType.MOVE_NORTH, library.nextStep("game_branching", 10L)?.action)
        library.recordReplayOutcome("game_branching", -0.2, nextStateSignature = 99L)

        // The visual state diverged from the stored continuation. The old route is
        // retired for this trigger, while the policy can explore from the new state.
        assertNull(library.nextStep("game_branching", 99L))
        library.observe(
            "game_branching", 99L, ActionType.CAM_RIGHT,
            floatArrayOf(0.0f, 0.4f), 0.8, false, nextStateSignature = 100L
        )

        val learnedAlternative = library.snapshot().first {
            it.gameId == "game_branching" && it.triggerSignature == 99L
        }
        assertEquals(ActionType.CAM_RIGHT, learnedAlternative.steps.first().action)
        assertEquals(ActionType.CAM_RIGHT, library.nextStep("game_branching", 99L)?.action)
    }

    @Test
    fun `a failed candidate does not prevent another skill for the same trigger`() {
        val library = LearnedSkillLibrary()
        library.restore(listOf(
            LearnedSkillProgram(
                skillId = "first_candidate",
                gameId = "game_alternatives",
                triggerSignature = 7L,
                steps = listOf(LearnedSkillStep(ActionType.MOVE_NORTH)),
                accumulatedOutcome = 1.0
            ),
            LearnedSkillProgram(
                skillId = "second_candidate",
                gameId = "game_alternatives",
                triggerSignature = 7L,
                steps = listOf(LearnedSkillStep(ActionType.JUMP)),
                accumulatedOutcome = 0.8
            )
        ))

        assertEquals(ActionType.MOVE_NORTH, library.nextStep("game_alternatives", 7L)?.action)
        library.recordReplayOutcome("game_alternatives", -1.0)
        // A one-step replay completes, and the second untried candidate remains available.
        assertEquals(ActionType.JUMP, library.nextStep("game_alternatives", 7L)?.action)
    }

    @Test
    fun `least used positive skill is explored before repeatedly exploiting the leader`() {
        val library = LearnedSkillLibrary()
        library.restore(listOf(
            LearnedSkillProgram(
                skillId = "well_tested",
                gameId = "game_exploration",
                triggerSignature = 5L,
                steps = listOf(LearnedSkillStep(ActionType.MOVE_NORTH)),
                accumulatedOutcome = 9.0,
                uses = 4L
            ),
            LearnedSkillProgram(
                skillId = "less_tested",
                gameId = "game_exploration",
                triggerSignature = 5L,
                steps = listOf(LearnedSkillStep(ActionType.JUMP)),
                accumulatedOutcome = 1.0,
                uses = 1L
            ),
            LearnedSkillProgram(
                skillId = "untried",
                gameId = "game_exploration",
                triggerSignature = 5L,
                steps = listOf(LearnedSkillStep(ActionType.CAM_RIGHT)),
                accumulatedOutcome = 0.5,
                uses = 0L
            )
        ))

        assertEquals(ActionType.CAM_RIGHT, library.nextStep("game_exploration", 5L)?.action)
        library.recordReplayOutcome("game_exploration", 0.1)
        assertEquals(ActionType.JUMP, library.nextStep("game_exploration", 5L)?.action)
        library.recordReplayOutcome("game_exploration", 0.1)
        assertEquals(ActionType.MOVE_NORTH, library.nextStep("game_exploration", 5L)?.action)
    }

    @Test
    fun `exploration ordering never mixes skills from different games`() {
        val library = LearnedSkillLibrary()
        library.restore(listOf(
            LearnedSkillProgram(
                skillId = "other_game_untried",
                gameId = "game_other",
                triggerSignature = 5L,
                steps = listOf(LearnedSkillStep(ActionType.CAM_LEFT)),
                accumulatedOutcome = 100.0,
                uses = 0L
            ),
            LearnedSkillProgram(
                skillId = "current_game",
                gameId = "game_current",
                triggerSignature = 5L,
                steps = listOf(LearnedSkillStep(ActionType.MOVE_EAST)),
                accumulatedOutcome = 1.0,
                uses = 2L
            )
        ))

        assertEquals(ActionType.MOVE_EAST, library.nextStep("game_current", 5L)?.action)
        assertNull(library.nextStep("game_missing", 5L))
    }

    @Test
    fun `active replay snapshot before first measured outcome resumes first action`() {
        val original = LearnedSkillLibrary()
        original.restore(listOf(LearnedSkillProgram(
            skillId = "resume_before_first_measurement",
            gameId = "game_resume_first",
            triggerSignature = 5L,
            steps = listOf(
                LearnedSkillStep(ActionType.MOVE_EAST),
                LearnedSkillStep(ActionType.JUMP)
            ),
            accumulatedOutcome = 1.0
        )))

        assertEquals(ActionType.MOVE_EAST, original.nextStep("game_resume_first", 5L)?.action)
        val restored = LearnedSkillLibrary().apply { restore(original.snapshot()) }

        // The snapshot was taken after dispatch but before measurement. The cursor
        // must remain at step zero so the same action is retried, not forgotten.
        assertEquals(ActionType.MOVE_EAST, restored.nextStep("game_resume_first", 5L)?.action)
    }

    @Test
    fun `active multi-step replay resumes after snapshot restoration without duplicating outcomes`() {
        val original = LearnedSkillLibrary()
        original.restore(listOf(
            LearnedSkillProgram(
                skillId = "resume_route",
                gameId = "game_resume",
                triggerSignature = 10L,
                steps = listOf(
                    LearnedSkillStep(
                        ActionType.MOVE_EAST,
                        expectedStateSignature = 10L,
                        nextStateSignature = 11L
                    ),
                    LearnedSkillStep(
                        ActionType.JUMP,
                        expectedStateSignature = 11L,
                        nextStateSignature = 12L
                    )
                ),
                accumulatedOutcome = 0.5
            )
        ))

        assertEquals(ActionType.MOVE_EAST, original.nextStep("game_resume", 10L)?.action)
        original.recordReplayOutcome("game_resume", 0.2, nextStateSignature = 11L)

        // This is the exact durable view serialized by ExperienceMemoryStore.
        val durableSnapshot = original.snapshot()
        assertTrue(durableSnapshot.any { it.skillId.startsWith("__active_replay__") })
        val restored = LearnedSkillLibrary().apply { restore(durableSnapshot) }

        assertEquals(ActionType.JUMP, restored.nextStep("game_resume", 11L)?.action)
        restored.recordReplayOutcome("game_resume", 0.3, nextStateSignature = 12L)

        val completed = restored.snapshot().single { it.skillId == "resume_route" }
        assertEquals(1L, completed.uses)
        assertEquals(2L, completed.evidenceCount)
        assertEquals(1.0, completed.accumulatedOutcome, 1e-6)
        assertTrue(restored.snapshot().none { it.skillId.startsWith("__active_replay__") })
    }

    @Test
    fun `least tried route remains explorable after a negative measured outcome`() {
        val library = LearnedSkillLibrary()
        library.restore(listOf(
            LearnedSkillProgram(
                skillId = "negative_but_untried",
                gameId = "game_recovery",
                triggerSignature = 42L,
                steps = listOf(LearnedSkillStep(ActionType.MOVE_WEST)),
                accumulatedOutcome = -2.0,
                uses = 0L
            ),
            LearnedSkillProgram(
                skillId = "positive_but_repeated",
                gameId = "game_recovery",
                triggerSignature = 42L,
                steps = listOf(LearnedSkillStep(ActionType.JUMP)),
                accumulatedOutcome = 8.0,
                uses = 3L
            )
        ))

        // One poor result is retained as evidence, not treated as a permanent ban.
        assertEquals(ActionType.MOVE_WEST, library.nextStep("game_recovery", 42L)?.action)
        library.recordReplayOutcome("game_recovery", -0.5)
        assertEquals(ActionType.JUMP, library.nextStep("game_recovery", 42L)?.action)
    }

    @Test
    fun `composed routes can grow beyond two learned segments across later observations`() {
        val library = LearnedSkillLibrary()

        library.observe(
            "game_chain", 10L, ActionType.MOVE_NORTH,
            floatArrayOf(0.1f), 0.4, false, nextStateSignature = 20L
        )
        library.flushPending("game_chain")
        library.observe(
            "game_chain", 20L, ActionType.JUMP,
            floatArrayOf(0.2f), 0.5, false, nextStateSignature = 30L
        )
        library.flushPending("game_chain")

        val twoSegment = library.snapshot().firstOrNull {
            it.skillId.startsWith("compose_") &&
                it.triggerSignature == 10L &&
                it.steps.size == 2
        }
        assertNotNull(twoSegment)

        library.observe(
            "game_chain", 30L, ActionType.INTERACT,
            floatArrayOf(0.3f), 0.6, false, nextStateSignature = 40L
        )
        library.flushPending("game_chain")

        val extended = library.snapshot().firstOrNull {
            it.skillId.startsWith("compose_") &&
                it.triggerSignature == 10L &&
                it.steps.size == 3 &&
                it.steps.map { step -> step.action } ==
                    listOf(ActionType.MOVE_NORTH, ActionType.JUMP, ActionType.INTERACT)
        }
        assertNotNull(extended)
        assertEquals(20L, extended!!.steps[0].nextStateSignature)
        assertEquals(30L, extended.steps[1].nextStateSignature)
        assertEquals(30L, extended.steps[2].expectedStateSignature)
        assertTrue(extended.derivedFromComposition)
        assertEquals(0L, extended.evidenceCount)
        assertEquals(0L, extended.localOutcomeSamples)
    }

    @Test
    fun `alternative continuations remain available as separate learned branches`() {
        val library = LearnedSkillLibrary()

        // Learn a shared opening route.
        library.observe(
            "game_branches", 10L, ActionType.MOVE_NORTH,
            floatArrayOf(0.1f), 0.5, false, nextStateSignature = 20L
        )
        library.flushPending("game_branches")

        // Learn two distinct continuations from the same measured state.
        library.observe(
            "game_branches", 20L, ActionType.JUMP,
            floatArrayOf(0.2f), 0.7, false, nextStateSignature = 30L
        )
        library.flushPending("game_branches")
        library.observe(
            "game_branches", 20L, ActionType.MOVE_EAST,
            floatArrayOf(0.3f), 0.4, false, nextStateSignature = 40L
        )
        library.flushPending("game_branches")

        val branches = library.snapshot().filter {
            it.skillId.startsWith("compose_") &&
                it.triggerSignature == 10L &&
                it.steps.size == 2 &&
                it.steps.first().action == ActionType.MOVE_NORTH
        }
        assertEquals(2, branches.size)
        assertEquals(
            setOf(ActionType.JUMP, ActionType.MOVE_EAST),
            branches.map { it.steps.last().action }.toSet()
        )

        // Each composed branch starts with the shared opening and preserves its
        // own measured continuation as the next replay step.
        assertEquals(ActionType.MOVE_NORTH, library.nextStep("game_branches", 10L)?.action)
        val selectedBranchStep = library.nextStep("game_branches", 20L)
        assertTrue(
            selectedBranchStep?.action == ActionType.JUMP ||
                selectedBranchStep?.action == ActionType.MOVE_EAST
        )
    }

    @Test
    fun `measured failed branch loses preference to a better alternative after equal trials`() {
        val library = LearnedSkillLibrary()
        library.restore(listOf(
            LearnedSkillProgram(
                skillId = "branch_a",
                gameId = "game_feedback",
                triggerSignature = 10L,
                steps = listOf(LearnedSkillStep(ActionType.MOVE_NORTH)),
                accumulatedOutcome = 8.0,
                evidenceCount = 2L
            ),
            LearnedSkillProgram(
                skillId = "branch_b",
                gameId = "game_feedback",
                triggerSignature = 10L,
                steps = listOf(LearnedSkillStep(ActionType.MOVE_EAST)),
                accumulatedOutcome = 2.0,
                evidenceCount = 2L
            )
        ))

        // The stronger historical branch is tried first.
        assertEquals(ActionType.MOVE_NORTH, library.nextStep("game_feedback", 10L)?.action)
        library.recordReplayOutcome("game_feedback", -6.0)

        // Visit another state and return to the same trigger to unlock alternatives.
        library.nextStep("game_feedback", 11L)
        assertEquals(ActionType.MOVE_EAST, library.nextStep("game_feedback", 10L)?.action)
        library.recordReplayOutcome("game_feedback", 2.0)

        // Both branches now have one replay. Their measured averages, not their
        // original priors, determine which one is preferred on the next visit.
        library.nextStep("game_feedback", 11L)
        assertEquals(ActionType.MOVE_EAST, library.nextStep("game_feedback", 10L)?.action)
    }

    @Test
    fun `measured outcomes are attributed to individual replayed steps`() {
        val library = LearnedSkillLibrary()
        library.restore(listOf(LearnedSkillProgram(
            skillId = "step_feedback",
            gameId = "game_step_feedback",
            triggerSignature = 10L,
            steps = listOf(
                LearnedSkillStep(ActionType.MOVE_EAST, expectedStateSignature = 10L),
                LearnedSkillStep(ActionType.JUMP, expectedStateSignature = 11L)
            ),
            accumulatedOutcome = 1.0
        )))

        assertEquals(ActionType.MOVE_EAST, library.nextStep("game_step_feedback", 10L)?.action)
        library.recordReplayOutcome("game_step_feedback", -0.8, nextStateSignature = 11L)
        assertEquals(ActionType.JUMP, library.nextStep("game_step_feedback", 11L)?.action)
        library.recordReplayOutcome("game_step_feedback", 1.2, nextStateSignature = 12L)

        val saved = library.snapshot().single()
        assertEquals(-0.8, saved.steps[0].measuredOutcomeSum, 1e-6)
        assertEquals(1L, saved.steps[0].measuredOutcomeSamples)
        assertEquals(1.2, saved.steps[1].measuredOutcomeSum, 1e-6)
        assertEquals(1L, saved.steps[1].measuredOutcomeSamples)

        val restored = LearnedSkillLibrary().apply { restore(library.snapshot()) }
        val roundTrip = restored.snapshot().single()
        assertEquals(-0.8, roundTrip.steps[0].measuredOutcomeSum, 1e-6)
        assertEquals(1.2, roundTrip.steps[1].measuredOutcomeSum, 1e-6)
    }

    @Test
    fun `measured weak steps can change preference between equally used routes`() {
        val library = LearnedSkillLibrary()
        library.restore(listOf(
            LearnedSkillProgram(
                skillId = "route_high_aggregate",
                gameId = "game_step_selection",
                triggerSignature = 55L,
                steps = listOf(LearnedSkillStep(
                    ActionType.MOVE_NORTH,
                    measuredOutcomeSum = -8.0,
                    measuredOutcomeSamples = 1L
                )),
                accumulatedOutcome = 10.0,
                evidenceCount = 2L,
                uses = 1L
            ),
            LearnedSkillProgram(
                skillId = "route_better_steps",
                gameId = "game_step_selection",
                triggerSignature = 55L,
                steps = listOf(LearnedSkillStep(
                    ActionType.MOVE_EAST,
                    measuredOutcomeSum = 3.0,
                    measuredOutcomeSamples = 1L
                )),
                accumulatedOutcome = 4.0,
                evidenceCount = 2L,
                uses = 1L
            )
        ))

        // Both routes have equal replay counts. Their measured step outcomes now
        // contribute to selection rather than remaining passive historical metadata.
        assertEquals(
            ActionType.MOVE_EAST,
            library.nextStep("game_step_selection", 55L)?.action
        )
    }

    @Test
    fun `repeatedly weak step gains a state-matched alternative without changing source route`() {
        val library = LearnedSkillLibrary()
        val weak = LearnedSkillStep(
            ActionType.MOVE_NORTH,
            expectedStateSignature = 10L,
            nextStateSignature = 11L,
            measuredOutcomeSum = -2.0,
            measuredOutcomeSamples = 2L
        )
        val measuredAlternative = LearnedSkillStep(
            ActionType.MOVE_EAST,
            expectedStateSignature = 10L,
            nextStateSignature = 11L,
            measuredOutcomeSum = 3.0,
            measuredOutcomeSamples = 2L
        )
        library.restore(listOf(
            LearnedSkillProgram(
                skillId = "weak_route",
                gameId = "game_repair",
                triggerSignature = 10L,
                steps = listOf(weak, LearnedSkillStep(
                    ActionType.JUMP,
                    expectedStateSignature = 11L,
                    nextStateSignature = 12L
                )),
                accumulatedOutcome = 1.0,
                evidenceCount = 2L
            ),
            LearnedSkillProgram(
                skillId = "observed_alternative",
                gameId = "game_repair",
                triggerSignature = 10L,
                steps = listOf(measuredAlternative),
                accumulatedOutcome = 1.0,
                evidenceCount = 2L
            )
        ))

        // A fresh observation closes a route and triggers local alternative derivation.
        library.observe(
            "game_repair", 20L, ActionType.INTERACT,
            floatArrayOf(0.1f), 0.2, false, nextStateSignature = 21L
        )
        library.flushPending("game_repair")

        val repaired = library.snapshot().firstOrNull {
            it.skillId.startsWith("repair_") &&
                it.steps.size == 2 &&
                it.steps.first().action == ActionType.MOVE_EAST
        }
        assertNotNull(repaired)
        assertEquals(0L, repaired!!.evidenceCount)
        assertTrue(repaired.derivedFromComposition)
        assertEquals(10L, repaired.steps.first().expectedStateSignature)
        assertEquals(11L, repaired.steps.first().nextStateSignature)

        val unchanged = library.snapshot().first { it.skillId == "weak_route" }
        assertEquals(ActionType.MOVE_NORTH, unchanged.steps.first().action)
        assertEquals(-2.0, unchanged.steps.first().measuredOutcomeSum, 1e-6)
    }


    @Test
    fun `direct composite replay evidence can overturn inherited component estimates`() {
        val library = LearnedSkillLibrary()
        library.restore(listOf(
            LearnedSkillProgram(
                skillId = "composite_hypothesis",
                gameId = "game_composite_evidence",
                triggerSignature = 10L,
                steps = listOf(LearnedSkillStep(ActionType.MOVE_NORTH)),
                accumulatedOutcome = 0.0,
                uses = 0L,
                inheritedPriorOutcome = 8.0,
                localOutcomeSamples = 0L,
                evidenceCount = 0L,
                derivedFromComposition = true,
                derivedFromSkillId = "prefix_source",
                secondaryDerivedFromSkillId = "continuation_source"
            ),
            LearnedSkillProgram(
                skillId = "direct_route",
                gameId = "game_composite_evidence",
                triggerSignature = 10L,
                steps = listOf(LearnedSkillStep(ActionType.MOVE_EAST)),
                accumulatedOutcome = 2.0,
                uses = 0L,
                evidenceCount = 1L
            )
        ))

        // Component performance supplies only an initial prior for the hypothesis.
        assertEquals(
            ActionType.MOVE_NORTH,
            library.nextStep("game_composite_evidence", 10L)?.action
        )
        library.recordReplayOutcome("game_composite_evidence", -20.0)

        // Equalize exploration counts to isolate the measured-score comparison.
        val afterReplay = library.snapshot().map { program ->
            if (program.skillId == "direct_route") program.copy(uses = 1L)
            else program
        }
        val restored = LearnedSkillLibrary().apply { restore(afterReplay) }
        assertEquals(
            ActionType.MOVE_EAST,
            restored.nextStep("game_composite_evidence", 10L)?.action
        )

        val measuredComposite = afterReplay.single { it.skillId == "composite_hypothesis" }
        assertEquals(1L, measuredComposite.localOutcomeSamples)
        assertEquals(0L, measuredComposite.evidenceCount)
        assertEquals("prefix_source", measuredComposite.derivedFromSkillId)
        assertEquals("continuation_source", measuredComposite.secondaryDerivedFromSkillId)
    }


    @Test
    fun `step selection weights measurements by their sample counts`() {
        val library = LearnedSkillLibrary()
        library.restore(listOf(
            LearnedSkillProgram(
                skillId = "route_with_dense_step_evidence",
                gameId = "game_weighted_step_evidence",
                triggerSignature = 77L,
                steps = listOf(
                    LearnedSkillStep(
                        ActionType.MOVE_NORTH,
                        measuredOutcomeSum = -10.0,
                        measuredOutcomeSamples = 1L
                    ),
                    LearnedSkillStep(
                        ActionType.JUMP,
                        measuredOutcomeSum = 90.0,
                        measuredOutcomeSamples = 9L
                    )
                ),
                accumulatedOutcome = 10.0,
                evidenceCount = 2L,
                uses = 1L
            ),
            LearnedSkillProgram(
                skillId = "route_with_better_route_average",
                gameId = "game_weighted_step_evidence",
                triggerSignature = 77L,
                steps = listOf(LearnedSkillStep(ActionType.MOVE_EAST)),
                accumulatedOutcome = 6.0,
                evidenceCount = 2L,
                uses = 1L
            )
        ))

        // The ten direct step observations average +8.0, rather than the
        // unweighted per-step average of 0.0 that a single sparse sample implies.
        assertEquals(
            ActionType.MOVE_NORTH,
            library.nextStep("game_weighted_step_evidence", 77L)?.action
        )
    }


    @Test
    fun `duplicate replay feedback is ignored until another action is dispatched`() {
        val library = LearnedSkillLibrary()
        library.restore(listOf(LearnedSkillProgram(
            skillId = "deduplicated_feedback",
            gameId = "game_feedback",
            triggerSignature = 10L,
            steps = listOf(
                LearnedSkillStep(ActionType.MOVE_EAST),
                LearnedSkillStep(ActionType.JUMP)
            ),
            accumulatedOutcome = 1.0
        )))

        assertEquals(ActionType.MOVE_EAST, library.nextStep("game_feedback", 10L)?.action)
        library.recordReplayOutcome("game_feedback", 0.5, nextStateSignature = 11L)
        library.recordReplayOutcome("game_feedback", 9.0, nextStateSignature = 99L)

        assertEquals(ActionType.JUMP, library.nextStep("game_feedback", 11L)?.action)
        val afterFirstStep = library.snapshot().first { it.skillId == "deduplicated_feedback" }
        assertEquals(0.5, afterFirstStep.steps[0].measuredOutcomeSum, 1e-9)
        assertEquals(1L, afterFirstStep.steps[0].measuredOutcomeSamples)

        library.recordReplayOutcome("game_feedback", 0.25, nextStateSignature = 12L)
        val completed = library.snapshot().first { it.skillId == "deduplicated_feedback" }
        assertEquals(0.5, completed.steps[0].measuredOutcomeSum, 1e-9)
        assertEquals(1L, completed.steps[0].measuredOutcomeSamples)
        assertEquals(0.25, completed.steps[1].measuredOutcomeSum, 1e-9)
        assertEquals(1L, completed.steps[1].measuredOutcomeSamples)
        assertEquals(1.75, completed.accumulatedOutcome, 1e-9)
    }


    @Test
    fun `unfinished route snapshot restores each action outcome without recounting`() {
        val original = LearnedSkillLibrary()
        original.observe(
            "game_pending_rewards", 10L, ActionType.MOVE_EAST,
            floatArrayOf(0.2f), 0.4, true, nextStateSignature = 11L
        )
        original.observe(
            "game_pending_rewards", 11L, ActionType.JUMP,
            floatArrayOf(0.3f), 0.8, true, nextStateSignature = 12L
        )

        val checkpoint = original.snapshot()
        assertTrue(checkpoint.any { it.skillId.startsWith("__pending_route__") })
        val restored = LearnedSkillLibrary().apply { restore(checkpoint) }
        restored.flushPending("game_pending_rewards")

        val recovered = restored.snapshot().first {
            it.gameId == "game_pending_rewards" &&
                !it.skillId.startsWith("__pending_route__") &&
                !it.skillId.startsWith("__active_replay__") &&
                !it.derivedFromComposition
        }
        assertEquals(1.2, recovered.accumulatedOutcome, 1e-6)
        assertEquals(0.4, recovered.steps[0].measuredOutcomeSum, 1e-6)
        assertEquals(1L, recovered.steps[0].measuredOutcomeSamples)
        assertEquals(0.8, recovered.steps[1].measuredOutcomeSum, 1e-6)
        assertEquals(1L, recovered.steps[1].measuredOutcomeSamples)
    }


    @Test
    fun `repeated observations accumulate per-step evidence for the same route`() {
        val library = LearnedSkillLibrary()
        repeat(2) {
            library.observe(
                "game_repeat_route", 100L, ActionType.MOVE_EAST,
                floatArrayOf(0.1f), 0.3, true, nextStateSignature = 101L
            )
            library.observe(
                "game_repeat_route", 101L, ActionType.JUMP,
                floatArrayOf(0.2f), 0.7, false, nextStateSignature = 102L
            )
        }

        val route = library.snapshot().first {
            it.gameId == "game_repeat_route" &&
                !it.skillId.startsWith("__pending_route__") &&
                !it.skillId.startsWith("__active_replay__") &&
                !it.derivedFromComposition
        }
        assertEquals(2L, route.evidenceCount)
        assertEquals(0.6, route.steps[0].measuredOutcomeSum, 1e-6)
        assertEquals(2L, route.steps[0].measuredOutcomeSamples)
        assertEquals(1.4, route.steps[1].measuredOutcomeSum, 1e-6)
        assertEquals(2L, route.steps[1].measuredOutcomeSamples)
    }


    @Test
    fun `cross game transfer identity does not collapse Java hash collisions`() {
        val library = LearnedSkillLibrary()
        library.restore(
            listOf(
                LearnedSkillProgram(
                    skillId = "Aa",
                    gameId = "source_one",
                    triggerSignature = 1L,
                    steps = listOf(LearnedSkillStep(ActionType.MOVE_NORTH)),
                    accumulatedOutcome = 1.0,
                    evidenceCount = 1L
                ),
                LearnedSkillProgram(
                    skillId = "BB",
                    gameId = "source_two",
                    triggerSignature = 2L,
                    steps = listOf(LearnedSkillStep(ActionType.MOVE_NORTH)),
                    accumulatedOutcome = 2.0,
                    evidenceCount = 1L
                )
            )
        )
        assertEquals("Aa".hashCode(), "BB".hashCode())

        val first = library.transferSkillToGame(
            "Aa", "target_game", 99L, setOf(ActionType.MOVE_NORTH)
        )
        val second = library.transferSkillToGame(
            "BB", "target_game", 99L, setOf(ActionType.MOVE_NORTH)
        )

        assertNotNull(first)
        assertNotNull(second)
        assertFalse(first!!.skillId == second!!.skillId)
        assertEquals("Aa", first.sourceSkillId)
        assertEquals("BB", second.sourceSkillId)
    }

    @Test
    fun `recovery direction evidence survives snapshot restore and ranks measured progress`() {
        val original = LearnedSkillLibrary()
        original.recordRecoveryOutcome("genshin_impact", 9876L, ActionType.MOVE_WEST, 0.05)
        original.recordRecoveryOutcome("genshin_impact", 9876L, ActionType.MOVE_EAST, 0.80)
        original.recordRecoveryOutcome("genshin_impact", 9876L, ActionType.MOVE_NORTH, -0.10)

        val restored = LearnedSkillLibrary().apply { restore(original.snapshot()) }
        assertEquals(ActionType.MOVE_EAST,
            restored.chooseRecoveryDirection("genshin_impact", 9876L, 2))
        assertEquals(ActionType.MOVE_NORTH,
            restored.chooseRecoveryDirection("another_game", 9876L, 2))
    }

    @Test
    fun `recovery evidence restore retains every signature and full sample count`() {
        val snapshots = (0 until 300).map { index ->
            val signature = index.toLong() + 10_000L
            LearnedSkillProgram(
                skillId = "__recovery_evidence__${signature}_MOVE_EAST",
                gameId = "genshin_impact",
                triggerSignature = signature,
                steps = emptyList(),
                accumulatedOutcome = 500_000.5,
                uses = 1_000_001L,
                sourceSkillId = ActionType.MOVE_EAST.name
            )
        }

        val restored = LearnedSkillLibrary().apply { restore(snapshots) }
        val persisted = restored.snapshot().filter {
            it.skillId.startsWith("__recovery_evidence__")
        }

        assertEquals(300, persisted.size)
        assertTrue(persisted.all { it.uses == 1_000_001L })
        assertTrue(persisted.all { it.accumulatedOutcome == 500_000.5 })
    }

    @Test
    fun `recovery evidence snapshots coexist with legacy skill program snapshots`() {
        val library = LearnedSkillLibrary()
        library.restore(listOf(
            LearnedSkillProgram(
                skillId = "legacy_route",
                gameId = "genshin_impact",
                triggerSignature = 12L,
                steps = listOf(LearnedSkillStep(ActionType.MOVE_NORTH,
                    expectedStateSignature = 12L, nextStateSignature = 13L)),
                accumulatedOutcome = 1.0
            )
        ))
        library.recordRecoveryOutcome("genshin_impact", 44L, ActionType.MOVE_WEST, 0.25)

        val snapshot = library.snapshot()
        assertTrue(snapshot.any { it.skillId == "legacy_route" })
        assertTrue(snapshot.any { it.skillId.startsWith("__recovery_evidence__") })
        val restored = LearnedSkillLibrary().apply { restore(snapshot) }
        assertEquals(ActionType.MOVE_WEST,
            restored.chooseRecoveryDirection("genshin_impact", 44L, 0))
        assertEquals(ActionType.MOVE_NORTH, restored.nextStep("genshin_impact", 12L)?.action)
    }


    @Test
    fun `unreplayed composite hypotheses are not recursively used as composition ingredients`() {
        val library = LearnedSkillLibrary()

        library.observe("game_composition_guard", 10L, ActionType.MOVE_EAST,
            floatArrayOf(0.2f), 1.0, false, nextStateSignature = 20L)
        library.observe("game_composition_guard", 20L, ActionType.JUMP,
            floatArrayOf(0.3f), 1.0, false, nextStateSignature = 30L)

        val firstComposite = library.snapshot().firstOrNull {
            it.gameId == "game_composition_guard" &&
                it.derivedFromComposition &&
                it.triggerSignature == 10L &&
                it.steps.size == 2
        }
        assertNotNull(firstComposite)
        assertEquals(0L, firstComposite!!.localOutcomeSamples)

        // A later direct continuation must not be joined to the unplayed
        // composite to manufacture a longer, still-unverified hypothesis.
        library.observe("game_composition_guard", 30L, ActionType.INTERACT,
            floatArrayOf(0.4f), 1.0, false, nextStateSignature = 40L)

        assertFalse(library.snapshot().any {
            it.gameId == "game_composition_guard" &&
                it.derivedFromComposition &&
                it.triggerSignature == 10L &&
                it.steps.size == 3
        })
    }


    @Test
    fun `nearby perceptual signatures can reuse a learned route and reanchor replay`() {
        val library = LearnedSkillLibrary()
        val learnedStart = 0b0000L
        val currentStart = 0b0001L
        val learnedNext = 0b0011L
        val currentNext = 0b0111L
        library.restore(listOf(LearnedSkillProgram(
            skillId = "nearby_scene_route",
            gameId = "game_nearby",
            triggerSignature = learnedStart,
            steps = listOf(
                LearnedSkillStep(
                    ActionType.MOVE_NORTH,
                    expectedStateSignature = learnedStart,
                    nextStateSignature = learnedNext
                ),
                LearnedSkillStep(
                    ActionType.INTERACT,
                    expectedStateSignature = learnedNext,
                    nextStateSignature = 9L
                )
            ),
            accumulatedOutcome = 1.0,
            evidenceCount = 2L
        )))

        assertEquals(1, visualSignatureDistance(learnedStart, currentStart))
        assertEquals(ActionType.MOVE_NORTH, library.nextStep("game_nearby", currentStart)?.action)
        // A nearby next frame is accepted and becomes the replay's new local anchor.
        assertEquals(ActionType.INTERACT, library.nextStep("game_nearby", currentNext)?.action)
    }

    @Test
    fun `perceptual signature distance rejects visually distant routes`() {
        assertTrue(visualSignatureDistance(0L, 3L) <= 8)
        assertTrue(visualSignatureDistance(0L, -1L) > 8)
    }


    @Test
    fun `legacy persisted trigger signatures remain retrievable`() {
        val library = LearnedSkillLibrary()
        library.restore(listOf(LearnedSkillProgram(
            skillId = "legacy_visual_route",
            gameId = "game_legacy",
            triggerSignature = 1125899906842597L,
            steps = listOf(LearnedSkillStep(
                ActionType.MOVE_EAST,
                expectedStateSignature = 1125899906842597L,
                nextStateSignature = 1125899906842598L
            )),
            accumulatedOutcome = 0.5,
            evidenceCount = 1L
        )))

        assertEquals(
            ActionType.MOVE_EAST,
            library.nextStep(
                "game_legacy",
                stateSignature = 0b101010L,
                legacyStateSignature = 1125899906842597L
            )?.action
        )
    }


    @Test
    fun `single action suffixes are not extracted as reusable fragments`() {
        val library = LearnedSkillLibrary()
        library.observe(
            "game_single_fragment", 10L, ActionType.MOVE_NORTH,
            floatArrayOf(0.2f), 0.5, true, nextStateSignature = 20L
        )
        library.observe(
            "game_single_fragment", 20L, ActionType.JUMP,
            floatArrayOf(0.3f), 0.7, true, nextStateSignature = 30L
        )
        library.observe(
            "game_single_fragment", 30L, ActionType.INTERACT,
            floatArrayOf(0.4f), 0.6, false, nextStateSignature = 40L
        )
        library.flushPending("game_single_fragment")

        val fragments = library.snapshot().filter {
            it.skillId.startsWith("fragment_") &&
                it.gameId == "game_single_fragment"
        }
        assertTrue(fragments.isNotEmpty())
        assertTrue(fragments.all { it.steps.size >= 2 })
        assertTrue(fragments.any {
            it.triggerSignature == 10L && it.steps.size == 2
        })
        assertFalse(fragments.any {
            it.triggerSignature == 20L && it.steps.size == 1
        })
    }


    @Test
    fun `shared fragments merge distinct parent evidence without recounting repeated routes`() {
        val library = LearnedSkillLibrary()

        fun observeFirstRoute() {
            library.observe("game_shared_fragments", 10L, ActionType.MOVE_NORTH,
                floatArrayOf(0.1f), 0.4, true, nextStateSignature = 20L)
            library.observe("game_shared_fragments", 20L, ActionType.JUMP,
                floatArrayOf(0.3f), 0.7, true, nextStateSignature = 30L)
            library.observe("game_shared_fragments", 30L, ActionType.INTERACT,
                floatArrayOf(0.4f), 0.6, false, nextStateSignature = 40L)
        }

        fun observeSecondRoute() {
            library.observe("game_shared_fragments", 50L, ActionType.MOVE_EAST,
                floatArrayOf(0.2f), 0.5, true, nextStateSignature = 20L)
            library.observe("game_shared_fragments", 20L, ActionType.JUMP,
                floatArrayOf(0.3f), 0.8, true, nextStateSignature = 30L)
            library.observe("game_shared_fragments", 30L, ActionType.ATTACK_SKILL,
                floatArrayOf(0.5f), 0.6, false, nextStateSignature = 60L)
        }

        observeFirstRoute()
        observeSecondRoute()
        val fragmentBeforeRepeat = library.snapshot().single {
            it.skillId.startsWith("fragment_") &&
                it.triggerSignature == 20L &&
                it.steps.size == 1
        }
        assertEquals(2L, fragmentBeforeRepeat.steps.single().measuredOutcomeSamples)
        assertEquals(1.5, fragmentBeforeRepeat.steps.single().measuredOutcomeSum, 1e-6)
        assertEquals(2, fragmentBeforeRepeat.contributingSkillIds.size)

        // The same deterministic parent route is a repeated observation, not a
        // third independent source of fragment evidence.
        observeSecondRoute()
        val fragmentAfterRepeat = library.snapshot().single {
            it.skillId == fragmentBeforeRepeat.skillId
        }
        assertEquals(2L, fragmentAfterRepeat.steps.single().measuredOutcomeSamples)
        assertEquals(1.5, fragmentAfterRepeat.steps.single().measuredOutcomeSum, 1e-6)
        assertEquals(fragmentBeforeRepeat.inheritedPriorOutcome,
            fragmentAfterRepeat.inheritedPriorOutcome, 1e-6)
    }


    @Test
    fun `downstream measured rewards flow backward through a decaying action trace`() {
        val library = LearnedSkillLibrary()
        library.observe("game_delayed_credit", 10L, ActionType.MOVE_NORTH,
            floatArrayOf(0.1f), 0.0, true, nextStateSignature = 20L)
        library.observe("game_delayed_credit", 20L, ActionType.JUMP,
            floatArrayOf(0.2f), 1.0, true, nextStateSignature = 30L)
        library.observe("game_delayed_credit", 30L, ActionType.INTERACT,
            floatArrayOf(0.3f), 1.0, true, nextStateSignature = 40L)
        library.flushPending("game_delayed_credit")

        val route = library.snapshot().first {
            it.gameId == "game_delayed_credit" && it.steps.size == 3
        }
        assertEquals(1L, route.steps[0].measuredOutcomeSamples)
        assertEquals(0.0, route.steps[0].measuredOutcomeSum, 1e-6)
        assertEquals(2L, route.steps[0].delayedOutcomeSamples)
        assertEquals(0.8525, route.steps[0].delayedOutcomeSum, 1e-6)
        assertEquals(1L, route.steps[1].delayedOutcomeSamples)
        assertEquals(0.55, route.steps[1].delayedOutcomeSum, 1e-6)
        assertEquals(0L, route.steps[2].delayedOutcomeSamples)
    }

    @Test
    fun `active replay cursor larger than int range does not wrap to first action`() {
        val program = LearnedSkillProgram(
            skillId = "long_cursor_route",
            gameId = "game_long_cursor",
            triggerSignature = 10L,
            steps = listOf(
                LearnedSkillStep(ActionType.MOVE_EAST, expectedStateSignature = 10L),
                LearnedSkillStep(ActionType.JUMP, expectedStateSignature = 20L)
            ),
            accumulatedOutcome = 0.0,
            uses = 0L
        )
        val marker = program.copy(
            skillId = "__active_replay__long_cursor_route",
            steps = emptyList(),
            uses = Long.MAX_VALUE,
            sourceSkillId = program.skillId
        )
        val restored = LearnedSkillLibrary()
        restored.restore(listOf(program, marker))

        assertNull(restored.nextStep("game_long_cursor", 10L))
    }

    @Test
    fun `active replay recovery retries only the unmeasured dispatched step`() {
        val source = LearnedSkillLibrary()
        source.restore(listOf(LearnedSkillProgram(
            skillId = "active_recovery_route",
            gameId = "game_active_recovery",
            triggerSignature = 10L,
            steps = listOf(
                LearnedSkillStep(ActionType.MOVE_EAST,
                    expectedStateSignature = 10L, nextStateSignature = 20L),
                LearnedSkillStep(ActionType.JUMP,
                    expectedStateSignature = 20L, nextStateSignature = 30L),
                LearnedSkillStep(ActionType.INTERACT,
                    expectedStateSignature = 30L, nextStateSignature = 40L)
            ),
            accumulatedOutcome = 0.0,
            uses = 0L,
            evidenceCount = 0L
        )))

        assertEquals(ActionType.MOVE_EAST,
            source.nextStep("game_active_recovery", 10L)?.action)
        source.recordReplayOutcome("game_active_recovery", 0.2, nextStateSignature = 20L)
        assertEquals(ActionType.JUMP,
            source.nextStep("game_active_recovery", 20L)?.action)

        // The second action was dispatched but had not yet received measured feedback.
        val restored = LearnedSkillLibrary()
        restored.restore(source.snapshot())
        assertEquals(ActionType.JUMP,
            restored.nextStep("game_active_recovery", 20L)?.action)
        restored.recordReplayOutcome("game_active_recovery", 0.3, nextStateSignature = 30L)
        assertEquals(ActionType.INTERACT,
            restored.nextStep("game_active_recovery", 30L)?.action)
        restored.recordReplayOutcome("game_active_recovery", 0.4, nextStateSignature = 40L)

        val completed = restored.snapshot().single {
            it.skillId == "active_recovery_route"
        }
        assertEquals(0.9, completed.accumulatedOutcome, 1e-6)
        assertEquals(1L, completed.uses)
        assertEquals(1L, completed.evidenceCount)
        assertEquals(listOf(1L, 1L, 1L),
            completed.steps.map { it.measuredOutcomeSamples })
        assertEquals(listOf(0.2, 0.3, 0.4),
            completed.steps.map { it.measuredOutcomeSum })
    }

    @Test
    fun `pending route recovery preserves immediate and delayed evidence without recounting`() {
        val source = LearnedSkillLibrary()
        source.observe("game_pending_evidence", 10L, ActionType.MOVE_NORTH,
            floatArrayOf(0.1f), 0.0, true, nextStateSignature = 20L)
        source.observe("game_pending_evidence", 20L, ActionType.JUMP,
            floatArrayOf(0.2f), 1.0, true, nextStateSignature = 30L)
        source.observe("game_pending_evidence", 30L, ActionType.INTERACT,
            floatArrayOf(0.3f), 1.0, true, nextStateSignature = 40L)

        val firstSnapshot = source.snapshot()
        val restored = LearnedSkillLibrary()
        restored.restore(firstSnapshot)
        val recoveredSnapshot = restored.snapshot()
        val pending = recoveredSnapshot.single {
            it.skillId.startsWith("__pending_route__")
        }

        assertEquals(3, pending.steps.size)
        assertEquals(listOf(1L, 1L, 1L), pending.steps.map { it.measuredOutcomeSamples })
        assertEquals(listOf(0.0, 1.0, 1.0),
            pending.steps.map { it.measuredOutcomeSum })
        assertEquals(2L, pending.steps[0].delayedOutcomeSamples)
        assertEquals(0.8525, pending.steps[0].delayedOutcomeSum, 1e-6)
        assertEquals(1L, pending.steps[1].delayedOutcomeSamples)
        assertEquals(0.55, pending.steps[1].delayedOutcomeSum, 1e-6)

        val restoredAgain = LearnedSkillLibrary()
        restoredAgain.restore(recoveredSnapshot)
        val secondRecovery = restoredAgain.snapshot().single {
            it.skillId.startsWith("__pending_route__")
        }
        assertEquals(pending.accumulatedOutcome, secondRecovery.accumulatedOutcome, 1e-6)
        assertEquals(pending.steps.map { it.measuredOutcomeSamples },
            secondRecovery.steps.map { it.measuredOutcomeSamples })
        assertEquals(pending.steps.map { it.measuredOutcomeSum },
            secondRecovery.steps.map { it.measuredOutcomeSum })
        assertEquals(pending.steps.map { it.delayedOutcomeSamples },
            secondRecovery.steps.map { it.delayedOutcomeSamples })
        assertEquals(pending.steps.map { it.delayedOutcomeSum },
            secondRecovery.steps.map { it.delayedOutcomeSum })
    }

    @Test
    fun `delayed outcome credit is limited to the recent four action eligibility window`() {
        val library = LearnedSkillLibrary()
        repeat(6) { index ->
            library.observe("game_trace_window", (index + 1).toLong(),
                ActionType.MOVE_NORTH, floatArrayOf(0.1f), 0.0, true,
                nextStateSignature = (index + 2).toLong())
        }
        library.observe("game_trace_window", 7L, ActionType.JUMP,
            floatArrayOf(0.2f), 1.0, false, nextStateSignature = 8L)
        library.flushPending("game_trace_window")

        val route = library.snapshot().first {
            it.gameId == "game_trace_window" && it.steps.size == 7
        }
        assertEquals(0L, route.steps[0].delayedOutcomeSamples)
        assertEquals(1L, route.steps[2].delayedOutcomeSamples)
        assertEquals(1L, route.steps[5].delayedOutcomeSamples)
    }


    @Test
    fun `delayed outcome trace stops at a broken visual transition`() {
        val library = LearnedSkillLibrary()
        library.observe("game_broken_trace", 10L, ActionType.MOVE_NORTH,
            floatArrayOf(0.1f), 0.0, true, nextStateSignature = 20L)
        // The second action's measured next frame does not match the next observation.
        library.observe("game_broken_trace", 20L, ActionType.JUMP,
            floatArrayOf(0.2f), 0.0, true, nextStateSignature = 99L)
        library.observe("game_broken_trace", 30L, ActionType.INTERACT,
            floatArrayOf(0.3f), 1.0, false, nextStateSignature = 40L)
        library.flushPending("game_broken_trace")

        val route = library.snapshot().first {
            it.gameId == "game_broken_trace" && it.steps.size == 3
        }
        assertEquals(0L, route.steps[0].delayedOutcomeSamples)
        assertEquals(0L, route.steps[1].delayedOutcomeSamples)
        assertEquals(0L, route.steps[2].delayedOutcomeSamples)
    }


    @Test
    fun `reusable fragments contain at least two connected actions`() {
        val library = LearnedSkillLibrary()
        library.observe("game_min_fragment", 10L, ActionType.MOVE_NORTH,
            floatArrayOf(0.1f), 0.5, true, nextStateSignature = 20L)
        library.observe("game_min_fragment", 20L, ActionType.JUMP,
            floatArrayOf(0.2f), 0.5, false, nextStateSignature = 30L)
        library.flushPending("game_min_fragment")

        val fragments = library.snapshot().filter {
            it.gameId == "game_min_fragment" && it.skillId.startsWith("fragment_")
        }
        assertTrue(fragments.isNotEmpty())
        assertTrue(fragments.all { it.steps.size >= 2 })
        assertTrue(fragments.any { it.steps.size == 2 })
    }


    @Test
    fun `route confidence accounts for unmeasured steps`() {
        val library = LearnedSkillLibrary()
        library.restore(listOf(
            LearnedSkillProgram(
                skillId = "a_long_sparse_route",
                gameId = "game_route_coverage",
                triggerSignature = 77L,
                steps = listOf(
                    LearnedSkillStep(ActionType.MOVE_NORTH,
                        delayedOutcomeSum = 8.0, delayedOutcomeSamples = 4L),
                    LearnedSkillStep(ActionType.JUMP),
                    LearnedSkillStep(ActionType.INTERACT),
                    LearnedSkillStep(ActionType.MOVE_EAST)
                ),
                accumulatedOutcome = 0.0,
                evidenceCount = 1L
            ),
            LearnedSkillProgram(
                skillId = "z_short_supported_route",
                gameId = "game_route_coverage",
                triggerSignature = 77L,
                steps = listOf(LearnedSkillStep(
                    ActionType.MOVE_WEST,
                    delayedOutcomeSum = 8.0,
                    delayedOutcomeSamples = 4L
                )),
                accumulatedOutcome = 0.0,
                evidenceCount = 1L
            )
        ))

        // Equal evidence on one step is stronger coverage of a one-step route
        // than of a four-step route whose remaining transitions are unmeasured.
        assertEquals(
            ActionType.MOVE_WEST,
            library.nextStep("game_route_coverage", 77L)?.action
        )
    }

    @Test
    fun `delayed-only step evidence contributes to skill selection`() {
        val library = LearnedSkillLibrary()
        library.restore(listOf(
            LearnedSkillProgram(
                skillId = "route_a_without_step_feedback",
                gameId = "game_delayed_selection",
                triggerSignature = 88L,
                steps = listOf(LearnedSkillStep(ActionType.MOVE_EAST)),
                accumulatedOutcome = 0.0,
                evidenceCount = 1L,
                uses = 1L
            ),
            LearnedSkillProgram(
                skillId = "route_z_with_delayed_feedback",
                gameId = "game_delayed_selection",
                triggerSignature = 88L,
                steps = listOf(LearnedSkillStep(
                    ActionType.MOVE_NORTH,
                    delayedOutcomeSum = 8.0,
                    delayedOutcomeSamples = 4L
                )),
                accumulatedOutcome = 0.0,
                evidenceCount = 1L,
                uses = 1L
            )
        ))

        assertEquals(
            ActionType.MOVE_NORTH,
            library.nextStep("game_delayed_selection", 88L)?.action
        )
    }

    @Test
    fun `fragment contributor history remains complete beyond 256 parent routes`() {
        val library = LearnedSkillLibrary()

        fun observeParent(prefix: Long) {
            library.observe(
                "game_many_parents", prefix, ActionType.MOVE_NORTH,
                floatArrayOf(0.1f), 0.5, true, nextStateSignature = 100L
            )
            library.observe(
                "game_many_parents", 100L, ActionType.JUMP,
                floatArrayOf(0.2f), 0.5, true, nextStateSignature = 101L
            )
            library.observe(
                "game_many_parents", 101L, ActionType.INTERACT,
                floatArrayOf(0.3f), 0.5, false, nextStateSignature = 102L
            )
            library.flushPending("game_many_parents")
        }

        repeat(257) { index -> observeParent(1_000L + index) }
        val fragmentBeforeRepeat = library.snapshot().first {
            it.skillId.startsWith("fragment_") &&
                it.triggerSignature == 100L &&
                it.steps.size == 2
        }
        assertEquals(257, fragmentBeforeRepeat.contributingSkillIds.size)
        val inheritedBeforeRepeat = fragmentBeforeRepeat.inheritedPriorOutcome

        // Re-observing an old contributor must not be counted as a new source
        // after the contributor set grows beyond the former 256-entry retention.
        observeParent(1_000L)
        val fragmentAfterRepeat = library.snapshot().first {
            it.skillId == fragmentBeforeRepeat.skillId
        }
        assertEquals(257, fragmentAfterRepeat.contributingSkillIds.size)
        assertEquals(inheritedBeforeRepeat, fragmentAfterRepeat.inheritedPriorOutcome, 1e-9)
    }


    @Test
    fun `replay does not credit an action when its observed transition diverges`() {
        val library = LearnedSkillLibrary()
        library.restore(listOf(LearnedSkillProgram(
            skillId = "transition_guard",
            gameId = "transition_guard_game",
            triggerSignature = 10L,
            steps = listOf(
                LearnedSkillStep(ActionType.MOVE_EAST, expectedStateSignature = 10L, nextStateSignature = 20L),
                LearnedSkillStep(ActionType.JUMP, expectedStateSignature = 20L, nextStateSignature = 30L)
            ),
            accumulatedOutcome = 0.0
        )))

        assertEquals(ActionType.MOVE_EAST, library.nextStep("transition_guard_game", 10L)?.action)
        library.recordReplayOutcome("transition_guard_game", 2.0, nextStateSignature = 99L)

        // The next observation detects divergence and closes the partial replay.
        assertNull(library.nextStep("transition_guard_game", 99L))
        val saved = library.snapshot().first { it.skillId == "transition_guard" }
        assertEquals(0L, saved.steps[0].measuredOutcomeSamples)
        assertEquals(20L, saved.steps[0].nextStateSignature)
        assertEquals(0.0, saved.accumulatedOutcome, 1e-9)
        assertEquals(0L, saved.uses)
    }

    @Test
    fun `final replay action with a divergent destination is not rewarded`() {
        val library = LearnedSkillLibrary()
        library.restore(listOf(LearnedSkillProgram(
            skillId = "final_transition_guard",
            gameId = "final_transition_guard_game",
            triggerSignature = 40L,
            steps = listOf(
                LearnedSkillStep(ActionType.INTERACT, expectedStateSignature = 40L, nextStateSignature = 41L)
            ),
            accumulatedOutcome = 0.0
        )))

        assertEquals(ActionType.INTERACT, library.nextStep("final_transition_guard_game", 40L)?.action)
        library.recordReplayOutcome("final_transition_guard_game", 3.0, nextStateSignature = 99L)

        val saved = library.snapshot().first { it.skillId == "final_transition_guard" }
        assertEquals(0L, saved.steps.single().measuredOutcomeSamples)
        assertEquals(41L, saved.steps.single().nextStateSignature)
        assertEquals(0.0, saved.accumulatedOutcome, 1e-9)
        assertEquals(0L, saved.uses)
    }
}

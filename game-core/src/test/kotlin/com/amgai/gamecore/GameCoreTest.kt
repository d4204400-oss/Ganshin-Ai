package com.amgai.gamecore

import com.amgai.aicore.ActionType
import com.amgai.aicore.AmgaiConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GameCoreTest {

    @Test
    fun `scene analyzer detects frame changes entities and health bar`() {
        val env = OpenWorldArenaSim()
        val analyzer = SceneAnalyzer()
        val s0 = env.reset(10L)
        val a0 = analyzer.analyze(s0.frame, s0.telemetry)
        assertTrue("Initial health bar should be mostly full", a0.estimatedHealthBarRatio > 0.7f)
        assertTrue("Should detect salient entities", a0.detectedEntities.isNotEmpty())

        val s1 = env.step(ActionType.MOVE_EAST)
        val a1 = analyzer.analyze(s1.frame, s1.telemetry)
        val diff = analyzer.measureActionEffect(a0.observation, a1.observation)
        assertTrue("Action must produce measurable visual diff (diff=$diff)", diff > 0f)
    }

    @Test
    fun `action effect ignores HUD and virtual control corner changes`() {
        val env = OpenWorldArenaSim()
        val analyzer = SceneAnalyzer()
        val initial = analyzer.analyze(env.reset(21L).frame).observation
        val width = AmgaiConfig().gridW
        val height = AmgaiConfig().gridH
        val plane = width * height
        val hudOnly = initial.visualGrid.copyOf()
        for (channel in 0 until 3) {
            for (x in 0 until width) {
                hudOnly[channel * plane + x] = (hudOnly[channel * plane + x] + 0.4f).coerceAtMost(1f)
            }
        }
        assertEquals(0f, analyzer.measureActionEffect(initial, initial.copy(visualGrid = hudOnly)), 0.0001f)

        val worldChanged = initial.visualGrid.copyOf()
        val centerCell = (height / 2) * width + width / 2
        for (channel in 0 until 3) {
            val index = channel * plane + centerCell
            worldChanged[index] = if (worldChanged[index] > 0.5f) 0.05f else 0.95f
        }
        assertTrue(
            "Changes in the central world view should remain measurable",
            analyzer.measureActionEffect(initial, initial.copy(visualGrid = worldChanged)) > 0f
        )
    }

    @Test
    fun `visual state signature ignores temporal and salience channels`() {
        val analyzer = SceneAnalyzer()
        val config = AmgaiConfig()
        val plane = config.gridW * config.gridH
        val visual = FloatArray(plane * 6)
        for (i in 0 until plane) {
            val x = i % config.gridW
            val y = i / config.gridW
            val value = ((x * 7 + y * 11) % 31) / 30f
            visual[i] = value
            visual[plane + i] = value * 0.8f
            visual[2 * plane + i] = value * 0.6f
        }
        val baseline = analyzer.visualStateSignature(visual)
        val transientChanged = visual.copyOf()
        for (i in plane * 3 until plane * 6) {
            transientChanged[i] = if (i % 2 == 0) 1f else 0f
        }
        assertEquals(
            "Motion and salience channels must not change stable scene identity",
            baseline,
            analyzer.visualStateSignature(transientChanged)
        )
        assertEquals("Identical stable scene planes must have deterministic signatures",
            baseline, analyzer.visualStateSignature(visual.copyOf()))
    }

    @Test
    fun `visual state signature distinguishes spatially rearranged luminance structure`() {
        val analyzer = SceneAnalyzer()
        val config = AmgaiConfig()
        val plane = config.gridW * config.gridH
        val first = FloatArray(plane * 6)
        val second = FloatArray(plane * 6)
        for (y in 0 until config.gridH) {
            for (x in 0 until config.gridW) {
                val left = if (x < config.gridW / 2) 0.15f else 0.85f
                val right = if (x < config.gridW / 2) 0.85f else 0.15f
                val index = y * config.gridW + x
                for (channel in 0 until 3) {
                    first[channel * plane + index] = left
                    second[channel * plane + index] = right
                }
            }
        }
        assertTrue(
            "Mirrored spatial layouts should not collapse to one scene signature",
            analyzer.visualStateSignature(first) != analyzer.visualStateSignature(second)
        )
    }

    @Test
    fun `entity tracker merges adjacent detections and preserves identity across frames`() {
        val tracker = SceneEntityTracker()
        val first = tracker.update(listOf(
            NormalizedBox(0.20f, 0.30f, 0.05f, 0.05f, "enemy_or_hazard", 0.8f),
            NormalizedBox(0.25f, 0.30f, 0.05f, 0.05f, "enemy_or_hazard", 0.7f)
        ))
        assertEquals("Adjacent grid cells should form one region", 1, first.size)
        val id = first.single().id
        val next = tracker.update(listOf(
            NormalizedBox(0.22f, 0.31f, 0.10f, 0.05f, "enemy_or_hazard", 0.9f)
        ))
        assertEquals(id, next.single().id)
        assertEquals(2, next.single().ageFrames)
        assertTrue(tracker.update(emptyList()).isEmpty())
    }

    @Test
    fun `global scene motion does not count as independent hostile movement`() {
        val tracker = SceneEntityTracker()
        tracker.updateWithEvents(listOf(
            NormalizedBox(0.20f, 0.30f, 0.10f, 0.10f, "enemy_or_hazard", 0.58f)
        ))
        val panned = tracker.updateWithEvents(listOf(
            NormalizedBox(0.25f, 0.30f, 0.10f, 0.10f, "enemy_or_hazard", 0.58f)
        ), sceneMotionEnergy = 0.10f)
        assertEquals("Camera-like global motion must not strengthen hostile motion evidence", 0, panned.tracks.single().motionEvidence)
        assertTrue("Camera-like global motion must not emit independent movement evidence",
            panned.events.none { it.transition == "moved" })
    }

    @Test
    fun `coherent landmark translation exposes camera motion classification`() {
        val tracker = SceneEntityTracker()
        val before = listOf(
            NormalizedBox(0.10f, 0.20f, 0.06f, 0.06f, "landmark", 0.90f),
            NormalizedBox(0.42f, 0.30f, 0.06f, 0.06f, "landmark", 0.90f),
            NormalizedBox(0.72f, 0.62f, 0.06f, 0.06f, "landmark", 0.90f)
        )
        tracker.updateWithEvents(before)
        val shifted = tracker.updateWithEvents(before.map {
            it.copy(x = it.x + 0.04f, y = it.y + 0.01f)
        }, sceneMotionEnergy = 0f)
        assertTrue(shifted.cameraMotionLikely)
    }

    @Test
    fun `coherent landmark translation is treated as camera motion without pixel energy cue`() {
        val tracker = SceneEntityTracker()
        val before = listOf(
            NormalizedBox(0.10f, 0.20f, 0.06f, 0.06f, "landmark", 0.90f),
            NormalizedBox(0.42f, 0.30f, 0.06f, 0.06f, "landmark", 0.90f),
            NormalizedBox(0.72f, 0.62f, 0.06f, 0.06f, "landmark", 0.90f)
        )
        tracker.updateWithEvents(before)
        val after = before.map {
            it.copy(x = it.x + 0.04f, y = it.y + 0.01f)
        }
        val shifted = tracker.updateWithEvents(after, sceneMotionEnergy = 0f)
        assertTrue(
            "A shared landmark shift should not be counted as independent actor motion",
            shifted.tracks.all { it.motionEvidence == 0 }
        )
        assertTrue(shifted.events.none { it.transition == "moved" })
    }

    @Test
    fun `camera pan does not emit false entity disappearance events`() {
        val tracker = SceneEntityTracker(maxMissedFrames = 0)
        tracker.updateWithEvents(listOf(
            NormalizedBox(0.20f, 0.30f, 0.10f, 0.10f, "enemy_or_hazard", 0.72f)
        ))
        val pannedOut = tracker.updateWithEvents(
            emptyList(),
            sceneMotionEnergy = 0.10f
        )
        assertTrue(pannedOut.tracks.isEmpty())
        assertTrue(
            "A camera pan must not be interpreted as an entity disappearing from the world",
            pannedOut.events.none { it.transition == "disappeared" }
        )
    }

    @Test
    fun `single cell color proposals stay weak until spatially supported`() {
        val single = SceneEntityTracker().update(listOf(
            NormalizedBox(0.20f, 0.30f, 0.05f, 0.05f, "enemy_or_hazard", 0.58f)
        )).single()
        assertTrue("A lone color cell must not qualify as a reliable hostile", single.box.confidence < 0.54f)

        val supported = SceneEntityTracker().update(listOf(
            NormalizedBox(0.20f, 0.30f, 0.05f, 0.05f, "enemy_or_hazard", 0.58f),
            NormalizedBox(0.25f, 0.30f, 0.05f, 0.05f, "enemy_or_hazard", 0.58f),
            NormalizedBox(0.20f, 0.35f, 0.05f, 0.05f, "enemy_or_hazard", 0.58f),
            NormalizedBox(0.25f, 0.35f, 0.05f, 0.05f, "enemy_or_hazard", 0.58f)
        )).single()
        assertTrue("Spatially supported regions may accumulate stronger evidence", supported.box.confidence > single.box.confidence)
    }

    @Test
    fun `entity tracker expires objects after bounded missed frames`() {
        val tracker = SceneEntityTracker(maxMissedFrames = 1)
        tracker.update(listOf(NormalizedBox(0.2f, 0.2f, 0.1f, 0.1f, "chest_or_reward", 0.9f)))
        assertTrue(tracker.update(emptyList()).isEmpty())
        tracker.update(emptyList())
        assertTrue(tracker.update(listOf(
            NormalizedBox(0.2f, 0.2f, 0.1f, 0.1f, "chest_or_reward", 0.9f)
        )).single().ageFrames == 1)
    }

    @Test
    fun `plugin registry identifies genshin and creates adaptive profile for unknown games`() {
        val reg = GamePluginRegistry()
        val g = reg.detectOrCreate("com.miHoYo.GenshinImpact")
        assertEquals("genshin_impact", g.gameId)
        assertFalse("Genshin Impact mod must be disallowed", g.modAllowed)

        val unknown = reg.detectOrCreate("com.studio.newadventure.rpg")
        assertEquals(GameGenre.UNKNOWN_ADAPTIVE, unknown.genre)
        assertTrue(unknown.defaultControls.isNotEmpty())
        assertEquals(unknown.gameId, reg.detectOrCreate("com.studio.newadventure.rpg").gameId)
    }

    @Test
    fun `registry transfers a skill only through target calibrated action support`() {
        val registry = GamePluginRegistry()
        val library = LearnedSkillLibrary()
        library.restore(listOf(
            LearnedSkillProgram(
                skillId = "move_and_jump",
                gameId = "sandbox_open_world",
                triggerSignature = 1L,
                steps = listOf(
                    LearnedSkillStep(ActionType.MOVE_EAST),
                    LearnedSkillStep(ActionType.JUMP)
                ),
                accumulatedOutcome = 2.0
            )
        ))

        val transferred = registry.transferSkill(
            library, "move_and_jump", "sandbox_platform_puzzle", 500L
        )
        assertTrue(transferred != null)
        assertEquals("sandbox_platform_puzzle", transferred!!.gameId)
        assertEquals(500L, transferred.triggerSignature)
    }

    @Test
    fun `registry bulk adapts only skills supported by target controls`() {
        val registry = GamePluginRegistry()
        val library = LearnedSkillLibrary()
        library.restore(listOf(
            LearnedSkillProgram(
                skillId = "source_jump_move",
                gameId = "sandbox_open_world",
                triggerSignature = 10L,
                steps = listOf(
                    LearnedSkillStep(ActionType.MOVE_EAST),
                    LearnedSkillStep(ActionType.JUMP)
                ),
                accumulatedOutcome = 2.5,
                evidenceCount = 1L
            )
        ))
        val transferred = registry.transferSkill(
            library, "source_jump_move", "sandbox_platform_puzzle", 777L
        )
        assertNotNull(transferred)
        val adapted = checkNotNull(transferred)
        assertEquals(777L, adapted.triggerSignature)
        assertTrue(adapted.steps.isNotEmpty())
        assertTrue(adapted.steps.all {
            it.action in registry.getById("sandbox_platform_puzzle")!!.defaultControls.keys
        })
    }

    @Test
    fun `all three simulated games run distinct mechanics and produce valid observations`() {
        val envs = listOf(OpenWorldArenaSim(), PlatformPuzzleSim(), TacticalArenaSim())
        val analyzer = SceneAnalyzer()
        for (env in envs) {
            analyzer.reset()
            val start = env.reset(77L)
            val a0 = analyzer.analyze(start.frame, start.telemetry)
            assertEquals(env.width * env.height, start.frame.pixelsArgb.size)
            assertEquals(16, start.telemetry.size)
            assertTrue(a0.observation.visualGrid.all { it.isFinite() })
            repeat(15) { i ->
                val action = when (i % 5) {
                    0 -> ActionType.MOVE_EAST
                    1 -> ActionType.JUMP
                    2 -> ActionType.ATTACK_SKILL
                    3 -> ActionType.INTERACT
                    else -> ActionType.EXPLORE_BURST
                }
                val res = env.step(action)
                assertTrue(res.reward.isFinite())
            }
            assertEquals(15, env.currentMetrics().step)
        }
    }

    @Test
    fun `mod sandbox verifies edits on owned game and refuses protected games`() {
        val reg = GamePluginRegistry()
        val sandbox = GameModSandbox(reg)

        val ownedEnv = OpenWorldArenaSim()
        val res = sandbox.applyAndVerify(
            ownedEnv,
            GameModConfig(
                gameId = ownedEnv.gameId,
                startingGems = 500,
                maxHealth = 250f,
                attackDamage = 50f,
                infiniteResources = true,
                infiniteHealth = true
            )
        )
        assertTrue(res.allowed)
        assertTrue(res.verified)
        assertTrue(res.afterGems >= 9999)
        assertEquals(250f, res.afterHealth, 1e-3f)
        assertTrue(sandbox.rollback(ownedEnv, res.backupId!!))
        assertEquals(100f, ownedEnv.currentModConfig().maxHealth, 1e-3f)

        // Protected game refusal test
        val protectedEnv = object : GameEnvironment by OpenWorldArenaSim() {
            override val gameId = "genshin_impact"
        }
        val denied = sandbox.applyAndVerify(protectedEnv, GameModConfig("genshin_impact", startingGems = 999999))
        assertFalse("Modification of protected game must be blocked", denied.allowed)
        assertFalse(denied.verified)
    }

    @Test
    fun `control effect tracker saturates trial count without corrupting score`() {
        val action = ActionType.MOVE_EAST
        val tracker = ControlEffectTracker(
            mapOf(action to ControlBinding(
                action = action,
                normX = 0.5f,
                normY = 0.5f,
                observedEffectScore = 0.2f,
                trials = Int.MAX_VALUE
            ))
        )

        tracker.recordOutcome(action, Float.MAX_VALUE, stateChanged = true)

        val updated = checkNotNull(tracker.getBinding(action))
        assertEquals(Int.MAX_VALUE, updated.trials)
        assertTrue(updated.observedEffectScore.isFinite())
        assertTrue(updated.observedEffectScore >= 0f)
    }

    @Test
    fun `control effect tracker recovers from negative persisted trial count`() {
        val action = ActionType.JUMP
        val tracker = ControlEffectTracker(
            mapOf(action to ControlBinding(
                action = action,
                normX = 0.5f,
                normY = 0.5f,
                observedEffectScore = Float.NaN,
                trials = -1
            ))
        )

        tracker.recordOutcome(action, 0.4f, stateChanged = false)

        val updated = checkNotNull(tracker.getBinding(action))
        assertEquals(1, updated.trials)
        assertEquals(0.4f, updated.observedEffectScore, 1e-6f)
    }

    @Test
    fun `control responsiveness ignores invalid persisted scores`() {
        val tracker = ControlEffectTracker(
            mapOf(
                ActionType.MOVE_EAST to ControlBinding(
                    action = ActionType.MOVE_EAST,
                    normX = 0.5f,
                    normY = 0.5f,
                    observedEffectScore = Float.NaN,
                    trials = 5
                ),
                ActionType.JUMP to ControlBinding(
                    action = ActionType.JUMP,
                    normX = 0.5f,
                    normY = 0.5f,
                    observedEffectScore = 0.1f,
                    trials = 2
                )
            )
        )

        val responsiveness = tracker.overallResponsiveness()

        assertTrue(responsiveness.isFinite())
        assertEquals(0.4f, responsiveness, 1e-6f)
    }
}

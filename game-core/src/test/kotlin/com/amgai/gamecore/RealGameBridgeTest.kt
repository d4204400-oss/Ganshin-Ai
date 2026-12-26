package com.amgai.gamecore

import com.amgai.aicore.ActionType
import com.amgai.aicore.AmgaiNetwork
import com.amgai.aicore.LearningEventType
import com.amgai.aicore.AmgaiConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class RealGameBridgeTest {

    @Test
    fun `novelty requires the same new scene across two fresh observations`() {
        val tracker = NoveltyConfirmationTracker()
        assertFalse(tracker.observe(101L, true, 0.08f, alreadyVisited = false))
        assertTrue(tracker.observe(101L, true, 0.004f, alreadyVisited = false))
        assertFalse(tracker.observe(101L, true, 0.08f, alreadyVisited = true))
    }

    @Test
    fun `stale frames and changing signatures cannot confirm novelty`() {
        val tracker = NoveltyConfirmationTracker()
        assertFalse(tracker.observe(201L, true, 0.08f, alreadyVisited = false))
        assertFalse(tracker.observe(201L, false, 0.08f, alreadyVisited = false))
        assertFalse(tracker.observe(202L, true, 0.08f, alreadyVisited = false))
        assertFalse(tracker.observe(203L, true, 0.08f, alreadyVisited = false))
        assertTrue(tracker.observe(203L, true, 0.001f, alreadyVisited = false))
    }

    @Test
    fun `small first frame changes do not start a novelty candidate`() {
        val tracker = NoveltyConfirmationTracker()
        assertFalse(tracker.observe(301L, true, 0.020f, alreadyVisited = false))
        assertFalse(tracker.observe(301L, true, Float.NaN, alreadyVisited = false))
        assertFalse(tracker.observe(301L, true, 0.08f, alreadyVisited = true))
    }

    @Test
    fun `context discourages combat without a confirmed target and favors interaction cues softly`() {
        val frame = FrameBuffer(24, 16, IntArray(24 * 16))
        val scene = SceneAnalyzer().analyze(frame)
        val prompt = RecognizedText(
            "Interact",
            NormalizedBox(0.55f, 0.50f, 0.20f, 0.05f, "recognized_text", 0.95f),
            0.95f
        )

        val coordinator = ProgressionExplorationCoordinator()
        coordinator.observe(listOf(prompt), 1_000L, scene, null)
        val guidance = coordinator.observe(listOf(prompt), 2_200L, scene, null)
        val bias = contextualGameplayBias(scene, guidance)
        assertTrue(bias[ActionType.ATTACK_NORMAL.index] < 0f)
        assertTrue(bias[ActionType.ATTACK_SKILL.index] < 0f)
        assertTrue(bias[ActionType.EXPLORE_BURST.index] > 0f)
    }

    @Test
    fun `stationary hostile color proposal is treated as an empty combat scene by contextual guidance`() {
        val scene = SceneAnalyzer().analyze(FrameBuffer(24, 16, IntArray(24 * 16))).copy(
            trackedEntities = listOf(
                EntityTrack(
                    id = 91L,
                    box = NormalizedBox(0.40f, 0.40f, 0.22f, 0.22f, "enemy_or_hazard", 0.82f),
                    ageFrames = 8,
                    missedFrames = 0,
                    motionEvidence = 0
                )
            )
        )
        val stationaryBias = contextualGameplayBias(scene)
        val movingScene = scene.copy(
            trackedEntities = scene.trackedEntities.map { it.copy(motionEvidence = 2) }
        )
        val movingBias = contextualGameplayBias(movingScene)

        assertTrue(stationaryBias[ActionType.ATTACK_NORMAL.index] < 0f)
        assertTrue(stationaryBias[ActionType.ATTACK_SKILL.index] < 0f)
        assertTrue(movingBias[ActionType.ATTACK_NORMAL.index] > stationaryBias[ActionType.ATTACK_NORMAL.index])
        assertTrue(movingBias[ActionType.ATTACK_SKILL.index] > stationaryBias[ActionType.ATTACK_SKILL.index])
    }

    @Test
    fun `defeat objective softens combat discouragement without causing empty-scene attack spam`() {
        val frame = FrameBuffer(24, 16, IntArray(24 * 16))
        val scene = SceneAnalyzer().analyze(frame)
        val baseline = contextualGameplayBias(scene)
        val guidance = GameplayGuidance(
            activeObjective = QuestObjectiveKind.DEFEAT,
            objectiveConfidence = 0.85f
        )

        val guided = contextualGameplayBias(scene, guidance)
        assertTrue(guided[ActionType.ATTACK_NORMAL.index] < 0f)
        assertTrue(guided[ActionType.ATTACK_SKILL.index] < 0f)
        assertTrue(guided[ActionType.ATTACK_NORMAL.index] > baseline[ActionType.ATTACK_NORMAL.index])
        assertTrue(guided[ActionType.ATTACK_SKILL.index] > baseline[ActionType.ATTACK_SKILL.index])
    }

    @Test
    fun `completed objective counter no longer softens empty-scene combat discouragement`() {
        val scene = SceneAnalyzer().analyze(FrameBuffer(24, 16, IntArray(24 * 16)))
        val baseline = contextualGameplayBias(scene)
        val incomplete = contextualGameplayBias(
            scene,
            GameplayGuidance(
                activeObjective = QuestObjectiveKind.DEFEAT,
                objectiveConfidence = 0.85f,
                objectiveProgress = QuestProgressSnapshot(1, 2)
            )
        )
        val complete = contextualGameplayBias(
            scene,
            GameplayGuidance(
                activeObjective = QuestObjectiveKind.DEFEAT,
                objectiveConfidence = 0.85f,
                objectiveProgress = QuestProgressSnapshot(2, 2)
            )
        )

        assertTrue(incomplete[ActionType.ATTACK_NORMAL.index] > baseline[ActionType.ATTACK_NORMAL.index])
        assertEquals(baseline[ActionType.ATTACK_NORMAL.index], complete[ActionType.ATTACK_NORMAL.index], 1e-6f)
        assertEquals(baseline[ActionType.ATTACK_SKILL.index], complete[ActionType.ATTACK_SKILL.index], 1e-6f)
        assertEquals(ActionType.COUNT, complete.size)
        assertTrue(complete.all { it.isFinite() })
    }

    @Test
    fun `open empty scenes softly discourage context-free jump and climb repetition`() {
        val scene = SceneAnalyzer().analyze(FrameBuffer(24, 16, IntArray(24 * 16)))
        val bias = contextualGameplayBias(scene)

        assertTrue(bias[ActionType.JUMP.index] < 0f)
        assertTrue(bias[ActionType.CLIMB_VAULT.index] < 0f)
        assertEquals(ActionType.COUNT, bias.size)
        assertTrue("Soft guidance must not mask or invalidate any action", bias.all { it.isFinite() })
    }

    @Test
    fun `repeated unproductive action receives a growing soft penalty without masking it`() {
        val base = FloatArray(ActionType.COUNT) { 0f }
        val once = discourageRepeatedUnproductiveAction(base, ActionType.JUMP, 1)
        val repeated = discourageRepeatedUnproductiveAction(base, ActionType.JUMP, 3)
        val capped = discourageRepeatedUnproductiveAction(base, ActionType.JUMP, 20)

        assertEquals(-0.35f, once[ActionType.JUMP.index], 1e-6f)
        assertEquals(-1.05f, repeated[ActionType.JUMP.index], 1e-6f)
        assertEquals(-1.40f, capped[ActionType.JUMP.index], 1e-6f)
        assertEquals(0f, repeated[ActionType.MOVE_NORTH.index], 1e-6f)
        assertEquals(ActionType.COUNT, repeated.size)
        assertTrue(repeated.all { it.isFinite() })
    }

    @Test
    fun `tracked distant hostile increases attack preference before contact range`() {
        val frame = FrameBuffer(24, 16, IntArray(24 * 16))
        val distant = SceneAnalyzer().analyze(frame).copy(
            trackedEntities = listOf(
                EntityTrack(
                    id = 19L,
                    box = NormalizedBox(0.82f, 0.18f, 0.10f, 0.12f, "enemy_or_hazard", 0.80f),
                    ageFrames = 4,
                    missedFrames = 0,
                    motionEvidence = 2
                )
            )
        )
        val nearby = distant.copy(
            trackedEntities = listOf(
                EntityTrack(
                    id = 20L,
                    box = NormalizedBox(0.47f, 0.43f, 0.08f, 0.12f, "enemy_or_hazard", 0.80f),
                    ageFrames = 4,
                    missedFrames = 0,
                    motionEvidence = 2
                )
            )
        )

        val distantBias = contextualGameplayBias(distant)
        val nearbyBias = contextualGameplayBias(nearby)
        assertTrue(distantBias[ActionType.ATTACK_NORMAL.index] > nearbyBias[ActionType.ATTACK_NORMAL.index])
        assertTrue(distantBias[ActionType.ATTACK_SKILL.index] > nearbyBias[ActionType.ATTACK_SKILL.index])
        assertEquals(ActionType.COUNT, distantBias.size)
    }

    @Test
    fun `repeated hostile hypothesis and quest text influence policy without masking actions`() {
        val frame = FrameBuffer(24, 16, IntArray(24 * 16))
        val scene = SceneAnalyzer().analyze(frame).copy(
            trackedEntities = listOf(
                EntityTrack(
                    id = 7L,
                    box = NormalizedBox(0.62f, 0.42f, 0.12f, 0.16f, "enemy_or_hazard", 0.72f),
                    ageFrames = 3,
                    missedFrames = 0,
                    motionEvidence = 2
                )
            )
        )
        val quest = RecognizedText(
            "Quest: Go to the statue",
            NormalizedBox(0.05f, 0.10f, 0.40f, 0.05f, "recognized_text", 0.92f),
            0.92f
        )

        val coordinator = ProgressionExplorationCoordinator()
        coordinator.observe(listOf(quest), 1_000L, scene, null)
        val guidance = coordinator.observe(listOf(quest), 2_200L, scene, null)
        val bias = contextualGameplayBias(scene, guidance)
        assertTrue(bias[ActionType.ATTACK_NORMAL.index] > 0f)
        assertTrue(bias[ActionType.MOVE_NORTH.index] > 0f)
        // The contextual layer emits preferences only; no action is removed from the policy.
        assertEquals(ActionType.COUNT, bias.size)
    }

    @Test
    fun `closed loop reads frames dispatches gestures updates weights and pauses on self package`() {
        val env = OpenWorldArenaSim(maxSteps = 80)
        val start = env.reset(31L)
        var currentFrame = start.frame
        var ts = 100L
        var activePkg = "com.miHoYo.GenshinImpact"
        val dispatchedActions = mutableListOf<ActionType>()

        val frameSource = object : RealGameFrameSource {
            override fun isActive(): Boolean = true
            override fun latestFrame(): FrameBuffer? = currentFrame
            override fun latestFrameTimestampMs(): Long = ts
        }
        val dispatcher = object : RealGameActionDispatcher {
            override fun isReady(): Boolean = true
            override fun activePackageName(): String? = activePkg
            override fun dispatch(action: ActionType, binding: ControlBinding, continuousAction: FloatArray): Boolean {
                dispatchedActions.add(action)
                val next = env.step(action, continuousAction)
                currentFrame = next.frame
                ts += 150L
                return true
            }
        }

        val net = AmgaiNetwork(seed = 77L)
        val snapBefore = net.snapshotWeights()
        val tracker = ControlEffectTracker(GenshinImpactPlugin().defaultControls)
        val controller = RealGameController(
            controlTracker = tracker,
            // This test verifies that an eligible policy action can update weights;
            // it must not assume eight non-overridden policy actions within 32 game ticks.
            batchTrainSize = 1
        )
        controller.resetSession(net)

        // 1) Self-package safety pause
        activePkg = "com.amgai.core"
        val paused = controller.stepOnce(
            gameId = "genshin_impact",
            selfPackageName = "com.amgai.core",
            network = net,
            frameSource = frameSource,
            dispatcher = dispatcher,
            trainWhilePlaying = true,
            rng = Random(5)
        )
        assertFalse(paused.dispatched)
        assertNotNull(paused.skippedReason)

        // 2) Continue the live loop until a full policy-action training batch is available.
        activePkg = "com.miHoYo.GenshinImpact"
        var trainedCount = 0
        var lastObservedSignature: Long? = null
        repeat(32) {
            val res = controller.stepOnce(
                gameId = "genshin_impact",
                selfPackageName = "com.amgai.core",
                network = net,
                frameSource = frameSource,
                dispatcher = dispatcher,
                trainWhilePlaying = true,
                rng = Random(10L + it)
            )
            if (res.stateSignature != null) lastObservedSignature = res.stateSignature
            if (res.trainedNow) {
                trainedCount++
                assertEquals(LearningEventType.WEIGHT_TRAINING, res.learningType)
                assertTrue("Weight L2 delta must be positive", res.weightL2Delta > 0.0)
            }
        }

        assertTrue("Expected at least one completed online training batch", trainedCount >= 1)
        assertTrue("Expected real gestures dispatched", dispatchedActions.isNotEmpty())
        assertTrue("Model weights must actually move", net.totalDistanceTo(snapBefore) > 0.001)
        assertTrue(controller.totalOnlineTrainBatches >= 1L)
        // A signature is produced for each fresh observation; novelty itself depends on
        // measurable visual change and must not be forced by a fixed tick count.
        assertNotNull("Expected a visual state signature from the live observation", lastObservedSignature)
    }

    @Test
    fun `journal callback failure keeps the transition and prevents optimizer update`() {
        val env = OpenWorldArenaSim(maxSteps = 100)
        var currentFrame = env.reset(913L).frame
        var timestamp = 100L
        val frameSource = object : RealGameFrameSource {
            override fun isActive(): Boolean = true
            override fun latestFrame(): FrameBuffer? = currentFrame
            override fun latestFrameTimestampMs(): Long = timestamp
        }
        val dispatcher = object : RealGameActionDispatcher {
            override fun isReady(): Boolean = true
            override fun activePackageName(): String? = "com.miHoYo.GenshinImpact"
            override fun dispatch(action: ActionType, binding: ControlBinding, continuousAction: FloatArray): Boolean {
                currentFrame = env.step(action, continuousAction).frame
                timestamp += 100L
                return true
            }
        }
        val network = AmgaiNetwork(seed = 914L)
        val controller = RealGameController(batchTrainSize = 64)
        controller.resetSession(network)
        var journalAttempts = 0
        val result = runCatching {
            repeat(40) { index ->
                controller.stepOnce(
                    gameId = "genshin_impact",
                    selfPackageName = "com.amgai.core",
                    network = network,
                    frameSource = frameSource,
                    dispatcher = dispatcher,
                    trainWhilePlaying = true,
                    rng = Random(915L + index),
                    onPendingTransitionsChanged = { _, _ ->
                        journalAttempts++
                        error("simulated durable journal write failure")
                    }
                )
            }
        }

        assertTrue("A measured policy transition should exercise the journal callback", result.isFailure)
        assertEquals(1, journalAttempts)
        assertEquals(1, controller.pendingTransitionsCount())
        assertEquals(0L, network.totalTrainSteps)
        assertEquals(1, controller.exportPendingTransitions().size)
    }

    @Test
    fun `disabling training logs storage only and does not modify weights`() {
        val env = PlatformPuzzleSim(maxSteps = 40)
        var currentFrame = env.reset(12L).frame
        var ts = 1L

        val frameSource = object : RealGameFrameSource {
            override fun isActive(): Boolean = true
            override fun latestFrame(): FrameBuffer? = currentFrame
            override fun latestFrameTimestampMs(): Long = ts
        }
        val dispatcher = object : RealGameActionDispatcher {
            override fun isReady(): Boolean = true
            override fun activePackageName(): String? = "com.amgai.sandbox.platformer"
            override fun dispatch(action: ActionType, binding: ControlBinding, continuousAction: FloatArray): Boolean {
                currentFrame = env.step(action, continuousAction).frame
                ts += 100L
                return true
            }
        }

        val net = AmgaiNetwork(seed = 15L)
        val snapBefore = net.snapshotWeights()
        val controller = RealGameController(batchTrainSize = 4)
        controller.resetSession(net)

        repeat(4) {
            val res = controller.stepOnce(
                gameId = "sandbox_platform_puzzle",
                selfPackageName = "com.amgai.core",
                network = net,
                frameSource = frameSource,
                dispatcher = dispatcher,
                trainWhilePlaying = false,
                rng = Random(2L + it)
            )
            assertFalse(res.trainedNow)
            assertEquals(LearningEventType.EXPERIENCE_STORAGE, res.learningType)
        }

        assertEquals(0.0, net.totalDistanceTo(snapBefore), 1e-12)
        assertEquals(0L, net.totalTrainSteps)
    }

    @Test
    fun `pausing training preserves pending transitions and blocks destructive session reset`() {
        val env = PlatformPuzzleSim(maxSteps = 40)
        var currentFrame = env.reset(44L).frame
        var ts = 1L
        val frameSource = object : RealGameFrameSource {
            override fun isActive(): Boolean = true
            override fun latestFrame(): FrameBuffer? = currentFrame
            override fun latestFrameTimestampMs(): Long = ts
        }
        val dispatcher = object : RealGameActionDispatcher {
            override fun isReady(): Boolean = true
            override fun activePackageName(): String? = "com.amgai.sandbox.platformer"
            override fun dispatch(action: ActionType, binding: ControlBinding, continuousAction: FloatArray): Boolean {
                currentFrame = env.step(action, continuousAction).frame
                ts += 100L
                return true
            }
        }
        val net = AmgaiNetwork(seed = 45L)
        val controller = RealGameController(batchTrainSize = 64)
        controller.resetSession(net)
        repeat(8) {
            controller.stepOnce(
                gameId = "sandbox_platform_puzzle",
                selfPackageName = "com.amgai.core",
                network = net,
                frameSource = frameSource,
                dispatcher = dispatcher,
                trainWhilePlaying = true,
                rng = Random(50L + it)
            )
        }
        val pending = controller.pendingTransitionsCount()
        assertTrue("Expected measured policy transitions to accumulate", pending > 0)
        val pausedFlush = controller.flushTrainingBatch(net, trainEnabled = false)
        assertFalse(pausedFlush.first)
        assertEquals(pending, controller.pendingTransitionsCount())
        assertTrue(runCatching { controller.resetSession(net) }.isFailure)
        assertEquals(pending, controller.pendingTransitionsCount())
    }

    @Test
    fun `skips stale frames before acting and skips unmeasured rewards when frame does not advance`() {
        val env = OpenWorldArenaSim(maxSteps = 30)
        val frame = env.reset(5L).frame
        var ts = 1000L
        var nowMs = 5000L // frame age = 4000ms > 1500ms limit
        var dispatchCount = 0

        val frameSource = object : RealGameFrameSource {
            override fun isActive(): Boolean = true
            override fun latestFrame(): FrameBuffer? = frame
            override fun latestFrameTimestampMs(): Long = ts
        }
        val dispatcher = object : RealGameActionDispatcher {
            override fun isReady(): Boolean = true
            override fun activePackageName(): String? = "com.miHoYo.GenshinImpact"
            override fun dispatch(action: ActionType, binding: ControlBinding, continuousAction: FloatArray): Boolean {
                dispatchCount++
                // Deliberately do NOT advance ts so post-action outcome stays unmeasured/stale
                return true
            }
        }

        val tracker = ControlEffectTracker(GenshinImpactPlugin().defaultControls)
        val controller = RealGameController(
            controlTracker = tracker,
            batchTrainSize = 2,
            maxFrameAgeMs = 1500L,
            clockMs = { nowMs }
        )
        val net = AmgaiNetwork(seed = 8L)
        controller.resetSession(net)

        // 1) Stale pre-action frame -> must NOT dispatch
        val stalePre = controller.stepOnce("genshin_impact", "com.amgai.core", net, frameSource, dispatcher, rng = Random(1))
        assertFalse(stalePre.dispatched)
        assertFalse(stalePre.outcomeMeasured)
        assertNotNull(stalePre.skippedReason)
        assertEquals(0, dispatchCount)

        // 2) Fresh pre-action frame, stale post-action frame -> must NOT record fake reward/outcome or train
        nowMs = 1200L
        val stalePost = controller.stepOnce("genshin_impact", "com.amgai.core", net, frameSource, dispatcher, rng = Random(2))
        assertFalse(stalePost.outcomeMeasured)
        assertEquals(0f, stalePost.extrinsicReward, 1e-6f)
        assertEquals(0, controller.pendingTransitionsCount())
        assertEquals(1L, controller.totalStaleOutcomesSkipped)
        assertTrue(tracker.allBindings().values.all { it.trials == 0 })
    }

    @Test
    fun `control adaptation resets trials and plugin registry rejects spoofed substring packages`() {
        val reg = GamePluginRegistry()
        assertEquals("genshin_impact", reg.detectOrCreate("com.miHoYo.GenshinImpact").gameId)
        assertEquals("genshin_impact", reg.detectOrCreate("com.miHoYo.GenshinImpact.beta").gameId)
        val spoofed = reg.detectOrCreate("com.fake.com.miHoYo.ys.clone")
        assertEquals(GameGenre.UNKNOWN_ADAPTIVE, spoofed.genre)

        val tracker = ControlEffectTracker(mapOf(ActionType.ATTACK_SKILL to ControlBinding(ActionType.ATTACK_SKILL, 0.85f, 0.75f)))
        repeat(5) { tracker.recordOutcome(ActionType.ATTACK_SKILL, 0.001f, false) }
        assertEquals(5, tracker.getBinding(ActionType.ATTACK_SKILL)!!.trials)
        tracker.adaptUnresponsiveControl(ActionType.ATTACK_SKILL, 0.90f, 0.78f)
        val adapted = tracker.getBinding(ActionType.ATTACK_SKILL)!!
        assertEquals(0, adapted.trials)
        assertEquals(0f, adapted.observedEffectScore, 1e-6f)
        assertEquals(0.90f, adapted.normX, 1e-4f)

        val net = AmgaiNetwork(seed = 3L)
        val ctrl = RealGameController()
        ctrl.resetSession(net)
        ctrl.restoreDiscoveredSignatures(listOf(101L, 202L, 303L))
        assertEquals(3, ctrl.discoveredStatesCount())
        assertEquals(listOf(101L, 202L, 303L), ctrl.exportDiscoveredSignatures())
    }

    @Test
    fun `climb assist triggers after repeated stuck moves against an obstacle`() {
        val env = OpenWorldArenaSim(maxSteps = 40)
        val frame = env.reset(21L).frame
        val frame2 = FrameBuffer(frame.width, frame.height, frame.pixelsArgb.copyOf())
        var ts = 100L
        var useFrame2 = false
        val dispatched = mutableListOf<ActionType>()

        val frameSource = object : RealGameFrameSource {
            override fun isActive(): Boolean = true
            override fun latestFrame(): FrameBuffer? = if (useFrame2) frame2 else frame
            override fun latestFrameTimestampMs(): Long = ts
        }
        val dispatcher = object : RealGameActionDispatcher {
            override fun isReady(): Boolean = true
            override fun activePackageName(): String? = "com.miHoYo.GenshinImpact"
            override fun dispatch(action: ActionType, binding: ControlBinding, continuousAction: FloatArray): Boolean {
                dispatched.add(action)
                // Advance timestamp with identical pixels to simulate being blocked by a wall/cliff
                ts += 200L
                useFrame2 = !useFrame2
                return true
            }
        }

        val net = AmgaiNetwork(seed = 11L)
        // Strongly bias network toward MOVE_NORTH to simulate holding forward against a wall
        val moveBias = FloatArray(ActionType.COUNT)
        moveBias[ActionType.MOVE_NORTH.index] = 8.0f

        val ctrl = RealGameController(
            controlTracker = ControlEffectTracker(GenshinImpactPlugin().defaultControls),
            batchTrainSize = 16,
            enableClimbAssist = true
        )
        ctrl.resetSession(net)

        var sawClimbAssist = false
        repeat(4) {
            val r = ctrl.stepOnce(
                gameId = "genshin_impact",
                selfPackageName = "com.amgai.core",
                network = net,
                frameSource = frameSource,
                dispatcher = dispatcher,
                actionBias = moveBias,
                trainWhilePlaying = false,
                rng = Random(10L + it)
            )
            if (r.climbAssistTriggered &&
                (r.action == ActionType.MOVE_NORTH || r.action == ActionType.EXPLORE_BURST)
            ) {
                sawClimbAssist = true
            }
        }
        // Genshin starts climbing when forward movement is held against a climbable wall;
        // there is no separate climb-button action in this controller.
        assertTrue("Expected forward movement to remain active for native wall climbing", sawClimbAssist)
        assertTrue("Wall obstruction should trigger the climb assist promptly", ctrl.totalClimbAssists >= 1)
        assertTrue(ctrl.totalClimbAssists >= 1)
        assertTrue(dispatched.any {
            it == ActionType.MOVE_NORTH || it == ActionType.EXPLORE_BURST
        })
    }
    @Test
    fun `accepted gesture without Android completion is not measured or credited`() {
        val env = OpenWorldArenaSim(maxSteps = 30)
        var currentFrame = env.reset(16L).frame
        var timestamp = 100L
        val frameSource = object : RealGameFrameSource {
            override fun isActive(): Boolean = true
            override fun latestFrame(): FrameBuffer? = currentFrame
            override fun latestFrameTimestampMs(): Long = timestamp
        }
        val dispatcher = object : RealGameActionDispatcher {
            override fun isReady(): Boolean = true
            override fun activePackageName(): String? = "com.miHoYo.GenshinImpact"
            override fun dispatch(action: ActionType, binding: ControlBinding, continuousAction: FloatArray): Boolean {
                currentFrame = env.step(action, continuousAction).frame
                timestamp += 100L
                return true // accepted by Android, but completion callback has not arrived
            }
            override fun isLastDispatchCompleted(): Boolean = false
        }
        val tracker = ControlEffectTracker(GenshinImpactPlugin().defaultControls)
        val controller = RealGameController(controlTracker = tracker, batchTrainSize = 2)
        val network = AmgaiNetwork(seed = 17L)
        controller.resetSession(network)
        val dispatchActionBias = FloatArray(ActionType.COUNT) { index ->
            if (index == ActionType.MOVE_NORTH.index) 10f else -10f
        }
        val result = controller.stepOnce(
            "genshin_impact", "com.amgai.core", network, frameSource, dispatcher,
            actionBias = dispatchActionBias,
            waitAfterAction = {},
            rng = Random(17L)
        )
        assertTrue(result.dispatched)
        assertFalse(result.outcomeMeasured)
        assertFalse("An accepted but incomplete gesture is not reported as executed", result.policyActionExecuted)
        assertEquals(0, controller.pendingTransitionsCount())
        assertTrue(result.skippedReason!!.contains("لم يؤكد Android"))
        assertTrue(tracker.allBindings().values.all { it.trials == 0 })
    }

    @Test
    fun `controller never dispatches gestures to a foreground app outside the selected game profile`() {
        val env = OpenWorldArenaSim(maxSteps = 20)
        val frame = env.reset(731L).frame
        var dispatchCount = 0
        val frameSource = object : RealGameFrameSource {
            override fun isActive(): Boolean = true
            override fun latestFrame(): FrameBuffer? = frame
            override fun latestFrameTimestampMs(): Long = 1_000L
        }
        val dispatcher = object : RealGameActionDispatcher {
            override fun isReady(): Boolean = true
            override fun activePackageName(): String? = "com.android.permissioncontroller"
            override fun isTargetGameForeground(): Boolean = false
            override fun dispatch(action: ActionType, binding: ControlBinding, continuousAction: FloatArray): Boolean {
                dispatchCount++
                return true
            }
        }
        val controller = RealGameController()
        val network = AmgaiNetwork(seed = 732L)
        controller.resetSession(network)

        val result = controller.stepOnce(
            gameId = "genshin_impact",
            selfPackageName = "com.amgai.core",
            network = network,
            frameSource = frameSource,
            dispatcher = dispatcher,
            rng = Random(733L)
        )

        assertFalse(result.dispatched)
        assertFalse(result.outcomeMeasured)
        assertEquals(0, dispatchCount)
        assertTrue(result.skippedReason!!.contains("لا يطابق ملف اللعبة"))
    }

    @Test
    fun `fresh ambient frames are not credited as outcomes when no gesture was dispatched`() {
        assertFalse(hasMeasuredActionOutcome(dispatched = false, frameAdvanced = false))
        assertFalse(hasMeasuredActionOutcome(dispatched = false, frameAdvanced = true))
        assertFalse(hasMeasuredActionOutcome(dispatched = true, frameAdvanced = false))
        assertTrue(hasMeasuredActionOutcome(dispatched = true, frameAdvanced = true))
    }

    @Test
    fun `recovery reward requires measurable forward obstacle relief not general pixel motion`() {
        assertEquals(0.40f, recoveryProgressReward(0.40f, 0.30f)!!, 1e-6f)
        assertEquals(null, recoveryProgressReward(0.40f, 0.40f))
        assertEquals(null, recoveryProgressReward(0.40f, 0.39f))
        assertEquals(null, recoveryProgressReward(0.10f, 0.00f))
        assertEquals(null, recoveryProgressReward(Float.NaN, 0.10f))
    }

    @Test
    fun `combat approaches small targets and increases attacks as tracked target grows`() {
        fun target(size: Float) = EntityTrack(
            id = 77L,
            box = NormalizedBox(
                x = 0.5f - size / 2f,
                y = 0.5f - size / 2f,
                w = size,
                h = size,
                label = "enemy_candidate",
                confidence = 0.82f
            ),
            ageFrames = 4,
            missedFrames = 0,
            motionEvidence = 2
        )

        val distant = combatEngagementBias(listOf(target(0.06f)))
        val approached = combatEngagementBias(listOf(target(0.22f)))
        assertTrue(distant[ActionType.MOVE_NORTH.index] > approached[ActionType.MOVE_NORTH.index])
        assertTrue(distant[ActionType.ATTACK_NORMAL.index] < approached[ActionType.ATTACK_NORMAL.index])
        assertTrue(distant[ActionType.ATTACK_SKILL.index] < approached[ActionType.ATTACK_SKILL.index])
    }

    @Test
    fun `camera motion suppresses stale hostile combat preference`() {
        val scene = SceneAnalyzer().analyze(FrameBuffer(24, 16, IntArray(24 * 16))).copy(
            cameraMotionLikely = true,
            trackedEntities = listOf(
                EntityTrack(
                    id = 88L,
                    box = NormalizedBox(0.40f, 0.40f, 0.22f, 0.22f, "enemy_or_hazard", 0.90f),
                    ageFrames = 8,
                    missedFrames = 0,
                    motionEvidence = 3
                )
            )
        )
        val bias = contextualGameplayBias(scene)
        assertTrue(bias[ActionType.ATTACK_NORMAL.index] < 0f)
        assertTrue(bias[ActionType.ATTACK_SKILL.index] < 0f)
    }

    @Test
    fun `combat attack preference is softer until target is centered`() {
        val centered = EntityTrack(
            id = 89L,
            box = NormalizedBox(0.43f, 0.43f, 0.14f, 0.14f, "enemy_candidate", 0.86f),
            ageFrames = 6,
            missedFrames = 0,
            motionEvidence = 3
        )
        val offCenter = centered.copy(
            box = centered.box.copy(x = 0.78f)
        )
        val centeredBias = combatEngagementBias(listOf(centered))
        val offCenterBias = combatEngagementBias(listOf(offCenter))
        assertTrue(centeredBias[ActionType.ATTACK_NORMAL.index] > offCenterBias[ActionType.ATTACK_NORMAL.index])
        assertTrue(offCenterBias[ActionType.CAM_RIGHT.index] > 0f)
    }

    @Test
    fun `stationary color proposals do not create combat preference`() {
        val stationary = EntityTrack(
            id = 783L,
            box = NormalizedBox(0.40f, 0.40f, 0.22f, 0.22f, "enemy_or_hazard", 0.62f),
            ageFrames = 8,
            missedFrames = 0,
            motionEvidence = 0
        )
        val moving = stationary.copy(motionEvidence = 2)

        val stationaryBias = combatEngagementBias(listOf(stationary))
        val movingBias = combatEngagementBias(listOf(moving))

        assertTrue(stationaryBias[ActionType.MOVE_NORTH.index] > 0f)
        assertEquals(0f, stationaryBias[ActionType.ATTACK_NORMAL.index], 1e-6f)
        assertEquals(0f, stationaryBias[ActionType.ATTACK_SKILL.index], 1e-6f)
        assertTrue(movingBias[ActionType.ATTACK_NORMAL.index] > 0f)
        assertTrue(movingBias[ActionType.ATTACK_SKILL.index] > 0f)
    }

    @Test
    fun `combat target selection prefers corroborated evidence over a larger weak color proposal`() {
        val weakLargeTarget = EntityTrack(
            id = 781L,
            box = NormalizedBox(0.40f, 0.40f, 0.20f, 0.20f, "enemy_or_hazard", 0.58f),
            ageFrames = 2,
            missedFrames = 0,
            motionEvidence = 0
        )
        val corroboratedDistantTarget = EntityTrack(
            id = 782L,
            box = NormalizedBox(0.72f, 0.35f, 0.08f, 0.10f, "enemy_or_hazard", 0.82f),
            ageFrames = 6,
            missedFrames = 0,
            motionEvidence = 3
        )

        val bias = combatEngagementBias(listOf(weakLargeTarget, corroboratedDistantTarget))
        assertTrue(bias[ActionType.CAM_RIGHT.index] > 0f)
        assertTrue(bias[ActionType.MOVE_EAST.index] > 0f)
    }

    @Test
    fun `combat engagement preference begins before the target fills a large screen area`() {
        fun target(width: Float, height: Float) = EntityTrack(
            id = 780L,
            box = NormalizedBox(0.5f - width / 2f, 0.5f - height / 2f, width, height, "enemy_or_hazard", 0.82f),
            ageFrames = 5,
            missedFrames = 0,
            motionEvidence = 2
        )

        val distant = combatEngagementBias(listOf(target(0.06f, 0.06f)))
        val mediumRange = combatEngagementBias(listOf(target(0.10f, 0.12f)))
        val close = combatEngagementBias(listOf(target(0.18f, 0.20f)))

        assertTrue(mediumRange[ActionType.ATTACK_NORMAL.index] > distant[ActionType.ATTACK_NORMAL.index])
        assertTrue(close[ActionType.ATTACK_NORMAL.index] > mediumRange[ActionType.ATTACK_NORMAL.index])
        assertTrue(mediumRange[ActionType.MOVE_NORTH.index] > close[ActionType.MOVE_NORTH.index])
    }

    @Test
    fun `weak color-like hostile proposals receive less attack bias than corroborated tracks`() {
        val weakProposal = EntityTrack(
            id = 79L,
            box = NormalizedBox(0.40f, 0.40f, 0.22f, 0.22f, "enemy_or_hazard", 0.58f),
            ageFrames = 2,
            missedFrames = 0,
            motionEvidence = 0
        )
        val corroborated = weakProposal.copy(
            ageFrames = 6,
            motionEvidence = 3,
            box = weakProposal.box.copy(confidence = 0.82f)
        )

        assertTrue(combatEvidenceStrength(weakProposal) < combatEvidenceStrength(corroborated))
        val weakBias = combatEngagementBias(listOf(weakProposal))
        val corroboratedBias = combatEngagementBias(listOf(corroborated))
        assertTrue(weakBias[ActionType.ATTACK_NORMAL.index] < corroboratedBias[ActionType.ATTACK_NORMAL.index])
        assertTrue(weakBias[ActionType.ATTACK_SKILL.index] < corroboratedBias[ActionType.ATTACK_SKILL.index])
        // A color-only proposal does not steer combat approach; every action remains represented.
        assertEquals(0f, weakBias[ActionType.MOVE_NORTH.index], 1e-6f)
        assertEquals(ActionType.COUNT, weakBias.size)
    }

    @Test
    fun `combat alignment combines camera and lateral movement for off-center target`() {
        val target = EntityTrack(
            id = 78L,
            box = NormalizedBox(0.72f, 0.42f, 0.10f, 0.12f, "enemy_or_hazard", 0.80f),
            ageFrames = 3,
            missedFrames = 0,
            motionEvidence = 2
        )
        val bias = combatEngagementBias(listOf(target))
        assertTrue(bias[ActionType.CAM_RIGHT.index] > 0f)
        assertTrue(bias[ActionType.MOVE_EAST.index] > 0f)
    }


    @Test
    fun `learned skills and recovery remain soft preferences for the neural policy`() {
        val base = FloatArray(ActionType.COUNT) { index -> index * 0.01f }
        val result = policyActionBiasWithSuggestions(
            base = base,
            learnedSkillAction = ActionType.INTERACT,
            recoveryAction = ActionType.MOVE_NORTH
        )

        assertEquals(ActionType.COUNT, result.size)
        for (action in ActionType.values()) {
            val expected = base[action.index] +
                (if (action == ActionType.INTERACT) 0.45f else 0f) +
                (if (action == ActionType.MOVE_NORTH) 0.55f else 0f)
            assertEquals(expected, result[action.index], 1e-6f)
        }
        // The actor still receives a finite logit for every action, including IDLE.
        assertTrue(result.all { it.isFinite() })
        assertEquals(base[ActionType.IDLE.index], result[ActionType.IDLE.index], 1e-6f)
    }
    @Test
    fun `spatial scene signature ignores temporal and salience channels`() {
        val config = AmgaiConfig()
        val plane = config.gridW * config.gridH
        val analyzer = SceneAnalyzer()
        val first = FloatArray(config.gridChannels * plane)
        val second = FloatArray(config.gridChannels * plane)
        for (y in 0 until config.gridH) {
            for (x in 0 until config.gridW) {
                val index = y * config.gridW + x
                val value = x.toFloat() / (config.gridW - 1).coerceAtLeast(1)
                for (channel in 0 until 3) {
                    first[channel * plane + index] = value
                    second[channel * plane + index] = value
                }
                second[3 * plane + index] = 1f - value
                second[4 * plane + index] = (index % 3) / 2f
                second[5 * plane + index] = 1f
            }
        }
        assertEquals(
            "Animation, edge, and salience channels must not redefine scene identity",
            analyzer.visualStateSignature(first),
            analyzer.visualStateSignature(second)
        )
    }

    @Test
    fun `spatial scene signature distinguishes reversed visual structure`() {
        val config = AmgaiConfig()
        val plane = config.gridW * config.gridH
        val analyzer = SceneAnalyzer()
        val leftToRight = FloatArray(config.gridChannels * plane)
        val rightToLeft = FloatArray(config.gridChannels * plane)
        for (y in 0 until config.gridH) {
            for (x in 0 until config.gridW) {
                val index = y * config.gridW + x
                val value = x.toFloat() / (config.gridW - 1).coerceAtLeast(1)
                for (channel in 0 until 3) {
                    leftToRight[channel * plane + index] = value
                    rightToLeft[channel * plane + index] = 1f - value
                }
            }
        }
        assertTrue(
            "Spatially reversed scenes should not share the same signature",
            analyzer.visualStateSignature(leftToRight) !=
                analyzer.visualStateSignature(rightToLeft)
        )
    }

}

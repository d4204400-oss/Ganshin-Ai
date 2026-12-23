package com.amgai.gamecore

import com.amgai.aicore.ActionType
import com.amgai.aicore.AmgaiNetwork
import com.amgai.aicore.LearningEventType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class RealGameBridgeTest {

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
            batchTrainSize = 8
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

        // 2) Active game loop runs and executes online WEIGHT_TRAINING batch at step 8
        activePkg = "com.miHoYo.GenshinImpact"
        var trainedCount = 0
        repeat(8) {
            val res = controller.stepOnce(
                gameId = "genshin_impact",
                selfPackageName = "com.amgai.core",
                network = net,
                frameSource = frameSource,
                dispatcher = dispatcher,
                trainWhilePlaying = true,
                rng = Random(10L + it)
            )
            if (res.trainedNow) {
                trainedCount++
                assertEquals(LearningEventType.WEIGHT_TRAINING, res.learningType)
                assertTrue("Weight L2 delta must be positive", res.weightL2Delta > 0.0)
            }
        }

        assertEquals(1, trainedCount)
        assertTrue("Expected real gestures dispatched", dispatchedActions.isNotEmpty())
        assertTrue("Model weights must actually move", net.totalDistanceTo(snapBefore) > 0.001)
        assertEquals(1L, controller.totalOnlineTrainBatches)
        assertTrue(controller.discoveredStatesCount() >= 1)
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
}

package com.amgai.aicore

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.random.Random

class AmgaiCoreTest {

    @Test
    fun `conv2d analytical gradients match finite differences`() {
        val rng = Random(7)
        val conv = Conv2d3x3Stride2Pad1("test", inC = 2, inH = 6, inW = 6, outC = 3, rng = rng)
        val input = FloatArray(2 * 6 * 6) { (rng.nextFloat() - 0.5f) }
        val target = FloatArray(3 * conv.outH * conv.outW) { (rng.nextFloat() - 0.5f) }

        fun lossFn(): Double {
            val out = conv.forward(input)
            var s = 0.0
            for (i in out.indices) {
                val d = (out[i] - target[i]).toDouble()
                s += 0.5 * d * d
            }
            return s
        }

        val out = conv.forward(input)
        val gradOut = FloatArray(out.size) { i -> out[i] - target[i] }
        conv.backward(gradOut)

        val eps = 1e-3f
        // Check a representative spread of weights
        for (idx in listOf(0, 5, 17, conv.weights.size / 2, conv.weights.size - 1)) {
            val orig = conv.weights.data[idx]
            conv.weights.data[idx] = orig + eps
            val lp = lossFn()
            conv.weights.data[idx] = orig - eps
            val lm = lossFn()
            conv.weights.data[idx] = orig
            val num = (lp - lm) / (2.0 * eps)
            val ana = conv.weights.grad[idx].toDouble()
            assertEquals("conv weight grad mismatch at $idx", num, ana, 2e-2)
        }
    }

    @Test
    fun `gru analytical gradients match finite differences`() {
        val rng = Random(11)
        val gru = GRUCellLayer("gru", inputDim = 4, hiddenDim = 5, rng = rng)
        val x = FloatArray(4) { rng.nextFloat() - 0.5f }
        val hPrev = FloatArray(5) { rng.nextFloat() - 0.5f }
        val target = FloatArray(5) { rng.nextFloat() - 0.5f }

        fun lossFn(): Double {
            val (h, _) = gru.forward(x, hPrev)
            var s = 0.0
            for (i in h.indices) {
                val d = (h[i] - target[i]).toDouble()
                s += 0.5 * d * d
            }
            return s
        }

        val (h, cache) = gru.forward(x, hPrev)
        val dH = FloatArray(h.size) { i -> h[i] - target[i] }
        gru.backward(cache, dH)

        val eps = 1e-3f
        for (p in gru.parameters()) {
            val orig = p.data[0]
            p.data[0] = orig + eps
            val lp = lossFn()
            p.data[0] = orig - eps
            val lm = lossFn()
            p.data[0] = orig
            val num = (lp - lm) / (2.0 * eps)
            val ana = p.grad[0].toDouble()
            assertEquals("GRU grad mismatch for ${p.name}[0]", num, ana, 1e-2)
        }
    }

    @Test
    fun `layer norm analytical gradients match finite differences`() {
        val rng = Random(19)
        val ln = LayerNormLayer("ln", dim = 6)
        for (i in 0 until 6) {
            ln.gamma.data[i] = 0.5f + rng.nextFloat()
            ln.beta.data[i] = rng.nextFloat() - 0.5f
        }
        val x = FloatArray(6) { rng.nextFloat() * 2f - 1f }
        val target = FloatArray(6) { rng.nextFloat() - 0.5f }

        fun lossFn(): Double {
            val (out, _) = ln.forward(x)
            var s = 0.0
            for (i in out.indices) {
                val d = (out[i] - target[i]).toDouble()
                s += 0.5 * d * d
            }
            return s
        }

        val (out, cache) = ln.forward(x)
        val dOut = FloatArray(out.size) { i -> out[i] - target[i] }
        val dX = ln.backward(cache, dOut)

        val eps = 1e-3f
        for (i in x.indices) {
            val orig = x[i]
            x[i] = orig + eps
            val lp = lossFn()
            x[i] = orig - eps
            val lm = lossFn()
            x[i] = orig
            val num = (lp - lm) / (2.0 * eps)
            assertEquals("LayerNorm dx mismatch at $i", num, dX[i].toDouble(), 2e-2)
        }
    }

    @Test
    fun `real training updates weights and reduces value and curiosity error`() {
        val net = AmgaiNetwork(seed = 123L)
        val initSnap = net.snapshotWeights()
        val rng = Random(456L)

        val obs1 = NetworkObservation(
            FloatArray(net.config.visualInputSize) { rng.nextFloat() },
            FloatArray(net.config.telemetryDim) { rng.nextFloat() - 0.5f }
        )
        val obs2 = NetworkObservation(
            FloatArray(net.config.visualInputSize) { rng.nextFloat() },
            FloatArray(net.config.telemetryDim) { rng.nextFloat() - 0.5f }
        )

        val losses = mutableListOf<Double>()
        val curiosities = mutableListOf<Double>()
        repeat(25) {
            val out = net.act(obs1, net.newHiddenState(), rng)
            val tr = Transition(
                obs = obs1,
                actionIndex = ActionType.MOVE_NORTH.index,
                logProb = out.logProb,
                continuousAction = out.continuousAction,
                value = out.value,
                extrinsicReward = 2.0f,
                intrinsicReward = 0.1f,
                done = true,
                nextObs = obs2,
                hiddenIn = net.newHiddenState()
            )
            val res = net.trainOnTrajectory(listOf(tr))
            assertTrue("weightL2Delta must be > 0", res.weightL2Delta > 0.0)
            losses.add(res.valueLoss)
            curiosities.add(res.curiosityLoss)
        }

        val moved = net.totalDistanceTo(initSnap)
        assertTrue("Network weights must move significantly during training (delta=$moved)", moved > 0.01)
        assertTrue("Curiosity MSE should decrease (${curiosities.first()} -> ${curiosities.last()})", curiosities.last() < curiosities.first())
        assertTrue("Value loss should decrease (${losses.first()} -> ${losses.last()})", losses.last() < losses.first())
        assertEquals(25L, net.totalTrainSteps)
        assertTrue("Parameter count should be substantial", net.parameterCount() > 35_000)
    }

    @Test
    fun `checkpoint roundtrip preserves exact weights and rejects corruption`() {
        val net = AmgaiNetwork(seed = 99L)
        net.generationTag = "gen-test-verified"
        val obs = NetworkObservation(
            FloatArray(net.config.visualInputSize) { 0.2f },
            FloatArray(net.config.telemetryDim) { 0.1f }
        )
        val out = net.act(obs, net.newHiddenState(), Random(1))
        net.trainOnTrajectory(
            listOf(Transition(obs, out.actionIndex, out.logProb, out.continuousAction, out.value, 1f, 0.2f, true, obs, net.newHiddenState()))
        )

        val tmp = File.createTempFile("amgai_ckpt_", ".bin")
        try {
            val summary = CheckpointIO.save(net, tmp)
            assertTrue(summary.bytesWritten > 100_000L)
            val loaded = CheckpointIO.load(tmp)
            assertEquals("gen-test-verified", loaded.generationTag)
            assertEquals(net.totalTrainSteps, loaded.totalTrainSteps)
            assertEquals(net.optimizer.stepCount, loaded.optimizer.stepCount)
            assertEquals(net.optimizer.learningRate, loaded.optimizer.learningRate, 0f)
            assertEquals(net.optimizer.weightDecay, loaded.optimizer.weightDecay, 0f)
            assertEquals(net.optimizer.maxGradNorm, loaded.optimizer.maxGradNorm, 0f)
            val originalParams = net.allParameters()
            val restoredParams = loaded.allParameters()
            assertEquals(originalParams.size, restoredParams.size)
            originalParams.indices.forEach { index ->
                assertTrue("Adam first moment must survive checkpoint for ${originalParams[index].name}",
                    originalParams[index].m.contentEquals(restoredParams[index].m))
                assertTrue("Adam second moment must survive checkpoint for ${originalParams[index].name}",
                    originalParams[index].v.contentEquals(restoredParams[index].v))
            }
            assertEquals(0.0, loaded.totalDistanceTo(net.snapshotWeights()), 1e-12)

            // Corrupt a payload byte and assert CRC32 catches it
            val bytes = tmp.readBytes()
            bytes[bytes.size - 10] = (bytes[bytes.size - 10].toInt() xor 0xFF).toByte()
            tmp.writeBytes(bytes)
            var failed = false
            try {
                CheckpointIO.load(tmp)
            } catch (_: IllegalArgumentException) {
                failed = true
            }
            assertTrue("Corrupted checkpoint must fail CRC32 validation", failed)
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun `singleton engine registry prevents double loading core and optional qwen3 vl`() {
        ModelEngineRegistry.unloadCoreNetwork()
        ModelEngineRegistry.unloadOptionalEngine(ModelEngineRegistry.OPTIONAL_QWEN3_VL_ID)

        val pool = Executors.newFixedThreadPool(6)
        val coreRefs = mutableListOf<AmgaiNetwork>()
        val optRefs = mutableListOf<String>()
        val tasks = (0 until 6).map {
            pool.submit {
                val c = ModelEngineRegistry.acquireCoreNetwork { AmgaiNetwork(seed = 1L) }
                synchronized(coreRefs) { coreRefs.add(c) }
                val q = ModelEngineRegistry.acquireOptionalEngine(
                    ModelEngineRegistry.OPTIONAL_QWEN3_VL_ID,
                    estimatedRamMb = 512
                ) { "qwen-instance-${System.nanoTime()}" }
                synchronized(optRefs) { optRefs.add(q) }
            }
        }
        tasks.forEach { it.get(5, TimeUnit.SECONDS) }
        pool.shutdown()

        assertEquals(6, coreRefs.size)
        assertTrue(coreRefs.all { it === coreRefs.first() })
        assertTrue(optRefs.all { it === optRefs.first() })

        val snap = ModelEngineRegistry.snapshot().associateBy { it.engineId }
        val coreSlot = snap[ModelEngineRegistry.CORE_ENGINE_ID]!!
        val qwenSlot = snap[ModelEngineRegistry.OPTIONAL_QWEN3_VL_ID]!!
        assertEquals(1, coreSlot.loadCount)
        assertEquals(5, coreSlot.duplicateAttemptsBlocked)
        assertEquals(1, qwenSlot.loadCount)
        assertEquals(5, qwenSlot.duplicateAttemptsBlocked)
        assertTrue(abs(coreRefs.first().parameterCount()) > 35_000)

        ModelEngineRegistry.unloadOptionalEngine(ModelEngineRegistry.OPTIONAL_QWEN3_VL_ID)
        ModelEngineRegistry.unloadCoreNetwork()
    }

    @Test
    fun `encoder transfer copies shared weights without overwriting actor head`() {
        val src = AmgaiNetwork(seed = 1L)
        val dst = AmgaiNetwork(seed = 2L)
        val dstActorBefore = dst.actorDiscrete.weights.cloneWeights()
        dst.transferEncoderFrom(src)
        assertEquals(0.0, dst.conv.weights.distanceTo(src.conv.weights.data), 1e-12)
        assertEquals(0.0, dst.trunk.weights.distanceTo(src.trunk.weights.data), 1e-12)
        assertTrue(dst.actorDiscrete.weights.distanceTo(dstActorBefore) == 0.0)
        assertNotSame(src.conv.weights, dst.conv.weights)
        assertSame(dst, dst)
    }

    @Test
    fun `checkpoint load rejects non finite weights even with valid crc32`() {
        val net = AmgaiNetwork(seed = 7L)
        net.actorDiscrete.weights.data[0] = Float.NaN
        val tmp = File.createTempFile("amgai_nan_", ".bin")
        try {
            CheckpointIO.save(net, tmp)
            var rejected = false
            try {
                CheckpointIO.load(tmp)
            } catch (_: IllegalArgumentException) {
                rejected = true
            }
            assertTrue("CheckpointIO.load must reject NaN weights even when CRC32 matches", rejected)
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun `non terminal trajectory updates continuous actor and restores optimizer params`() {
        val net = AmgaiNetwork(seed = 31L)
        net.optimizer.weightDecay = 5e-4f
        net.optimizer.maxGradNorm = 2.0f
        val obs1 = NetworkObservation(FloatArray(net.config.visualInputSize) { 0.1f }, FloatArray(net.config.telemetryDim) { 0.2f })
        val obs2 = NetworkObservation(FloatArray(net.config.visualInputSize) { 0.3f }, FloatArray(net.config.telemetryDim) { 0.4f })
        val contBefore = net.actorContinuous.weights.cloneWeights()

        val traj = (0 until 4).map { idx ->
            val h = net.newHiddenState()
            val out = net.act(obs1, h, Random(idx + 1))
            Transition(obs1, out.actionIndex, out.logProb, floatArrayOf(0.8f, -0.6f, 0.2f, 0.0f), out.value, if (idx == 3) 2.5f else 0.1f, 0.1f, false, obs2, h)
        }
        val res = net.trainOnTrajectory(traj)
        assertTrue(res.weightL2Delta > 0.0)
        assertTrue(res.totalLoss.isFinite())
        assertTrue("Continuous actor weights must update", net.actorContinuous.weights.distanceTo(contBefore) > 0.0)

        val other = AmgaiNetwork(seed = 99L)
        other.restoreFrom(net)
        assertEquals(5e-4f, other.optimizer.weightDecay, 1e-7f)
        assertEquals(2.0f, other.optimizer.maxGradNorm, 1e-6f)
    }
    @Test
    fun `checkpoint recovery falls back to last valid backup when active file is corrupt`() {
        val dir = Files.createTempDirectory("amgai_ckpt_recovery_").toFile()
        val file = File(dir, "active.bin")
        try {
            val older = AmgaiNetwork(seed = 41L).apply { generationTag = "known-good-backup" }
            CheckpointIO.save(older, file)
            val newer = AmgaiNetwork(seed = 42L).apply { generationTag = "new-primary" }
            CheckpointIO.save(newer, file)

            val bytes = file.readBytes()
            bytes[bytes.size - 8] = (bytes[bytes.size - 8].toInt() xor 0x3f).toByte()
            file.writeBytes(bytes)

            val recovered = CheckpointIO.loadWithBackup(file)
            assertEquals("known-good-backup", recovered.generationTag)
        } finally {
            dir.deleteRecursively()
        }
    }


    @Test
    fun `legacy sixteen action checkpoint expands without losing learned rows`() {
        val legacyConfig = AmgaiConfig(actionCount = 16, version = "amgai-v1.0")
        val legacy = AmgaiNetwork(config = legacyConfig, seed = 91L)
        legacy.generationTag = "legacy-sixteen-action"
        val oldActorWeights = legacy.actorDiscrete.weights.data.copyOf()
        val oldActorFirstMoment = legacy.actorDiscrete.weights.m.copyOf()
        val oldActorSecondMoment = legacy.actorDiscrete.weights.v.copyOf()
        val oldActorBias = legacy.actorDiscrete.bias.data.copyOf()
        val oldActorBiasFirstMoment = legacy.actorDiscrete.bias.m.copyOf()
        val oldActorBiasSecondMoment = legacy.actorDiscrete.bias.v.copyOf()
        val oldCuriosityWeights = legacy.fwdHidden.weights.data.copyOf()
        val oldCuriosityFirstMoment = legacy.fwdHidden.weights.m.copyOf()
        val oldCuriositySecondMoment = legacy.fwdHidden.weights.v.copyOf()
        val oldInputWidth = legacy.config.latentDim + legacy.config.actionCount

        val tmp = File.createTempFile("amgai_legacy_actions_", ".bin")
        try {
            CheckpointIO.save(legacy, tmp)
            val expanded = CheckpointIO.load(tmp)

            assertEquals(ActionType.COUNT, expanded.config.actionCount)
            assertEquals("amgai-v1.0-actions${ActionType.COUNT}", expanded.config.version)
            assertEquals("legacy-sixteen-action", expanded.generationTag)

            val rowWidth = legacy.config.hiddenDim
            for (row in 0 until legacy.config.actionCount) {
                val start = row * rowWidth
                for (column in 0 until rowWidth) {
                    assertEquals(
                        oldActorWeights[start + column],
                        expanded.actorDiscrete.weights.data[start + column],
                        0f
                    )
                    assertEquals(oldActorFirstMoment[start + column], expanded.actorDiscrete.weights.m[start + column], 0f)
                    assertEquals(oldActorSecondMoment[start + column], expanded.actorDiscrete.weights.v[start + column], 0f)
                }
                assertEquals(oldActorBias[row], expanded.actorDiscrete.bias.data[row], 0f)
                assertEquals(oldActorBiasFirstMoment[row], expanded.actorDiscrete.bias.m[row], 0f)
                assertEquals(oldActorBiasSecondMoment[row], expanded.actorDiscrete.bias.v[row], 0f)
            }

            val expandedInputWidth = expanded.config.latentDim + expanded.config.actionCount
            for (row in 0 until expanded.config.latentDim) {
                val oldOffset = row * oldInputWidth
                val newOffset = row * expandedInputWidth
                for (column in 0 until oldInputWidth) {
                    assertEquals(
                        oldCuriosityWeights[oldOffset + column],
                        expanded.fwdHidden.weights.data[newOffset + column],
                        0f
                    )
                    assertEquals(oldCuriosityFirstMoment[oldOffset + column], expanded.fwdHidden.weights.m[newOffset + column], 0f)
                    assertEquals(oldCuriositySecondMoment[oldOffset + column], expanded.fwdHidden.weights.v[newOffset + column], 0f)
                }
                for (column in oldInputWidth until expandedInputWidth) {
                    assertEquals(0f, expanded.fwdHidden.weights.data[newOffset + column], 0f)
                }
            }
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun `optional engine memory budget rejects allocations beyond the exact limit`() {
        val firstId = "test-budget-engine-first"
        val secondId = "test-budget-engine-second"
        ModelEngineRegistry.unloadOptionalEngine(firstId)
        ModelEngineRegistry.unloadOptionalEngine(secondId)
        try {
            ModelEngineRegistry.acquireOptionalEngine(firstId, estimatedRamMb = 1024, maxBudgetMb = 1024) {
                "first"
            }
            var secondFactoryCalled = false
            val rejected = runCatching {
                ModelEngineRegistry.acquireOptionalEngine(secondId, estimatedRamMb = 1, maxBudgetMb = 1024) {
                    secondFactoryCalled = true
                    "second"
                }
            }.isFailure

            assertEquals(true, rejected)
            assertEquals(false, secondFactoryCalled)
            assertEquals(1024, ModelEngineRegistry.totalEstimatedRamMb())
        } finally {
            ModelEngineRegistry.unloadOptionalEngine(secondId)
            ModelEngineRegistry.unloadOptionalEngine(firstId)
        }
    }
}

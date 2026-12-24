package com.amgai.aicore

import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sqrt
import kotlin.math.tanh
import kotlin.random.Random

/**
 * Raw observation fed to the custom AMGAI neural network.
 */
data class NetworkObservation(
    /** Visual CHW feature grid of size [config.gridChannels * config.gridH * config.gridW]. */
    val visualGrid: FloatArray,
    /** Normalized game-state telemetry vector of size [config.telemetryDim]. */
    val telemetry: FloatArray
)

/**
 * Forward output produced at a single decision tick.
 */
data class PolicyOutput(
    val action: ActionType,
    val actionIndex: Int,
    val logits: FloatArray,
    val probs: FloatArray,
    val logProb: Float,
    val continuousAction: FloatArray,
    val value: Float,
    val latent: FloatArray,
    val hiddenOut: FloatArray,
    val temperature: Float = 1.0f
)

/**
 * Single environment transition used for genuine backpropagation + weight updates.
 */
data class Transition(
    val obs: NetworkObservation,
    val actionIndex: Int,
    val logProb: Float,
    val continuousAction: FloatArray,
    val value: Float,
    val extrinsicReward: Float,
    val intrinsicReward: Float,
    val done: Boolean,
    val nextObs: NetworkObservation,
    val hiddenIn: FloatArray,
    /** Exact behavior-policy distribution used when this action was sampled. */
    val behaviorProbs: FloatArray = FloatArray(0),
    /** Temperature applied to logits when behaviorProbs was produced. */
    val policyTemperature: Float = 1.0f,
    /** Whether this action actually consumed the continuous movement/camera head. */
    val continuousControlActive: Boolean = true
) {
    val totalReward: Float get() = extrinsicReward + intrinsicReward
}

data class TrainStepResult(
    val totalLoss: Double,
    val policyLoss: Double,
    val valueLoss: Double,
    val curiosityLoss: Double,
    val entropy: Double,
    val meanReturn: Double,
    val weightL2Delta: Double,
    val stepCount: Long,
    val optimizerStep: Long
)

/**
 * Custom Autonomous Multi-Game AI neural network built and initialized from scratch.
 * Contains:
 *  - 2D Spatial Visual Encoder (Conv2d 3x3 stride 2 + SiLU + AvgPool 2x2)
 *  - State Fusion Trunk (Linear + LayerNorm + Tanh)
 *  - Recurrent Working Memory (GRU cell)
 *  - Discrete Policy Actor Head (16 core actions)
 *  - Continuous Control Actor Head (moveDx, moveDy, camDx, camDy)
 *  - Value Critic Head V(s_t)
 *  - Forward Dynamics Curiosity World Model f(z_t, a_t) -> z_hat_{t+1}
 */
class AmgaiNetwork(
    val config: AmgaiConfig = AmgaiConfig(),
    seed: Long = 42L
) {
    private val rng = Random(seed)

    private fun sampleStandardNormal(random: Random): Float {
        val u1 = random.nextFloat().coerceAtLeast(1e-7f)
        val u2 = random.nextFloat()
        return (sqrt(-2.0 * ln(u1.toDouble())) * kotlin.math.cos(2.0 * Math.PI * u2)).toFloat()
    }

    val conv = Conv2d3x3Stride2Pad1(
        name = "visual.conv1",
        inC = config.gridChannels,
        inH = config.gridH,
        inW = config.gridW,
        outC = config.convOutChannels,
        rng = rng
    )
    val pool = AvgPool2x2(config.convOutChannels, conv.outH, conv.outW)
    val trunk = LinearLayer("trunk.fc", config.combinedInputDim, config.latentDim, rng)
    val trunkNorm = LayerNormLayer("trunk.ln", config.latentDim)
    val memory = GRUCellLayer("memory.gru", config.latentDim, config.hiddenDim, rng)

    val actorDiscrete = LinearLayer("actor.discrete", config.hiddenDim, config.actionCount, rng, initScale = 0.1f)
    val actorContinuous = LinearLayer("actor.continuous", config.hiddenDim, config.continuousActionDim, rng, initScale = 0.1f)
    val critic = LinearLayer("critic.value", config.hiddenDim, 1, rng, initScale = 0.5f)

    // Forward dynamics curiosity head: [z_t, actionOneHot] -> hidden -> predicted z_{t+1}
    val fwdHidden = LinearLayer("curiosity.fc1", config.latentDim + config.actionCount, config.latentDim, rng)
    val fwdOut = LinearLayer("curiosity.fc2", config.latentDim, config.latentDim, rng, initScale = 0.25f)

    val optimizer = AdamOptimizer(learningRate = 1.5e-3f, weightDecay = 1e-4f, maxGradNorm = 1.0f)

    init {
        require(config.gridH >= 3 && config.gridW >= 3) {
            "Visual grid dimensions must be at least 3x3 for convolution and pooling."
        }
        require(config.gridChannels > 0 && config.convOutChannels > 0) {
            "Visual channel counts must be positive."
        }
        require(config.telemetryDim > 0 && config.latentDim > 0 && config.hiddenDim > 0) {
            "Telemetry, latent, and hidden dimensions must be positive."
        }
        require(config.actionCount > 0 && config.continuousActionDim >= 0) {
            "Action dimensions are invalid."
        }
        require(config.version.isNotBlank()) { "Model version must not be blank." }
    }

    var totalTrainSteps: Long = 0L
    var totalEnvironmentSteps: Long = 0L
    var cumulativeWeightDelta: Double = 0.0
    var lastLoss: Double = 0.0
    var generationTag: String = "gen-0-scratch"

    companion object {
        private const val CONTINUOUS_POLICY_STD = 0.20f
    }

    fun allParameters(): List<Parameter> = buildList {
        addAll(conv.parameters())
        addAll(trunk.parameters())
        addAll(trunkNorm.parameters())
        addAll(memory.parameters())
        addAll(actorDiscrete.parameters())
        addAll(actorContinuous.parameters())
        addAll(critic.parameters())
        addAll(fwdHidden.parameters())
        addAll(fwdOut.parameters())
    }

    fun encoderParameters(): List<Parameter> = buildList {
        addAll(conv.parameters())
        addAll(trunk.parameters())
        addAll(trunkNorm.parameters())
    }

    fun parameterCount(): Int = allParameters().sumOf { it.size }

    fun zeroGrad() {
        for (p in allParameters()) p.zeroGrad()
    }

    fun newHiddenState(): FloatArray = FloatArray(config.hiddenDim)

    private fun validateObservation(obs: NetworkObservation) {
        require(obs.visualGrid.size == config.visualInputSize) {
            "Visual grid size mismatch: ${obs.visualGrid.size} != ${config.visualInputSize}"
        }
        require(obs.telemetry.size == config.telemetryDim) {
            "Telemetry size mismatch: ${obs.telemetry.size} != ${config.telemetryDim}"
        }
        require(obs.visualGrid.all { it.isFinite() } && obs.telemetry.all { it.isFinite() }) {
            "Observation values must all be finite."
        }
    }

    data class ForwardCache(
        val obs: NetworkObservation,
        val convOut: FloatArray,
        val poolOut: FloatArray,
        val combined: FloatArray,
        val normCache: LayerNormLayer.Cache,
        val latent: FloatArray,
        val gruCache: GRUCellLayer.Cache,
        val hiddenOut: FloatArray,
        val logits: FloatArray,
        val probs: FloatArray,
        val contPre: FloatArray,
        val contOut: FloatArray,
        val value: Float
    )

    fun forwardWithCache(obs: NetworkObservation, hiddenIn: FloatArray): ForwardCache {
        validateObservation(obs)
        require(hiddenIn.size == config.hiddenDim) {
            "Hidden state size mismatch: ${hiddenIn.size} != ${config.hiddenDim}"
        }
        require(hiddenIn.all { it.isFinite() }) { "Hidden state values must all be finite." }
        val convOut = conv.forward(obs.visualGrid)
        val poolOut = pool.forward(convOut)
        val combined = FloatArray(config.combinedInputDim)
        System.arraycopy(poolOut, 0, combined, 0, poolOut.size)
        System.arraycopy(obs.telemetry, 0, combined, poolOut.size, obs.telemetry.size)

        val trunkPre = trunk.forward(combined)
        val (normOut, normCache) = trunkNorm.forward(trunkPre)
        val latent = FloatArray(config.latentDim) { i -> tanh(normOut[i].toDouble()).toFloat() }

        val (hiddenOut, gruCache) = memory.forward(latent, hiddenIn)
        val logits = actorDiscrete.forward(hiddenOut)
        val probs = TensorMath.softmax(logits)
        val contPre = actorContinuous.forward(hiddenOut)
        val contOut = FloatArray(config.continuousActionDim) { i -> tanh(contPre[i].toDouble()).toFloat() }
        val value = critic.forward(hiddenOut)[0]

        return ForwardCache(
            obs = obs,
            convOut = convOut,
            poolOut = poolOut,
            combined = combined,
            normCache = normCache,
            latent = latent,
            gruCache = gruCache,
            hiddenOut = hiddenOut,
            logits = logits,
            probs = probs,
            contPre = contPre,
            contOut = contOut,
            value = value
        )
    }

    /**
     * Encodes an observation into the latent vector z_t without updating GRU memory.
     */
    fun encodeLatent(obs: NetworkObservation): FloatArray {
        validateObservation(obs)
        val convOut = conv.forward(obs.visualGrid)
        val poolOut = pool.forward(convOut)
        val combined = FloatArray(config.combinedInputDim)
        System.arraycopy(poolOut, 0, combined, 0, poolOut.size)
        System.arraycopy(obs.telemetry, 0, combined, poolOut.size, obs.telemetry.size)
        val (normOut, _) = trunkNorm.forward(trunk.forward(combined))
        return FloatArray(config.latentDim) { i -> tanh(normOut[i].toDouble()).toFloat() }
    }

    /**
     * Predicts next latent embedding given current latent embedding and discrete action index.
     */
    fun predictNextLatent(latent: FloatArray, actionIndex: Int): FloatArray {
        require(latent.size == config.latentDim && latent.all { it.isFinite() }) {
            "Latent vector has an invalid size or non-finite values."
        }
        require(actionIndex in 0 until config.actionCount) { "Invalid action index: $actionIndex" }
        val inp = FloatArray(config.latentDim + config.actionCount)
        System.arraycopy(latent, 0, inp, 0, config.latentDim)
        if (actionIndex in 0 until config.actionCount) inp[config.latentDim + actionIndex] = 1f
        val hPre = fwdHidden.forward(inp)
        val h = FloatArray(config.latentDim) { i -> tanh(hPre[i].toDouble()).toFloat() }
        return fwdOut.forward(h)
    }

    /**
     * Computes intrinsic curiosity reward from the world model prediction error.
     */
    fun computeIntrinsicReward(
        latent: FloatArray,
        actionIndex: Int,
        nextObs: NetworkObservation,
        curiosityScale: Float = 0.25f
    ): Float {
        require(curiosityScale.isFinite() && curiosityScale >= 0f) {
            "Curiosity scale must be finite and non-negative."
        }
        val pred = predictNextLatent(latent, actionIndex)
        val target = encodeLatent(nextObs)
        var mse = 0.0
        for (i in pred.indices) {
            val d = (pred[i] - target[i]).toDouble()
            mse += d * d
        }
        mse /= pred.size
        return (mse * curiosityScale).toFloat().coerceIn(0f, 1.5f)
    }

    /**
     * Selects an action stochastically (exploration) or greedily (evaluation).
     */
    fun act(
        obs: NetworkObservation,
        hiddenIn: FloatArray,
        actionRng: Random = Random.Default,
        deterministic: Boolean = false,
        temperature: Float = 1.0f,
        actionBias: FloatArray? = null
    ): PolicyOutput {
        val cache = forwardWithCache(obs, hiddenIn)
        val safeTemperature = temperature.takeIf { it.isFinite() && it >= 0.15f } ?: 1.0f
        val adjustedLogits = FloatArray(config.actionCount) { i ->
            val bias = actionBias?.getOrNull(i)?.takeIf { it.isFinite() }?.coerceIn(-10f, 10f) ?: 0f
            (cache.logits[i] + bias) / safeTemperature
        }
        val probs = TensorMath.softmax(adjustedLogits)
        val chosenIdx = if (deterministic) {
            var best = 0
            for (i in 1 until probs.size) if (probs[i] > probs[best]) best = i
            best
        } else {
            val u = actionRng.nextFloat()
            var acc = 0f
            var pick = probs.lastIndex
            for (i in probs.indices) {
                acc += probs[i]
                if (u <= acc) {
                    pick = i
                    break
                }
            }
            pick
        }
        val logProb = ln(probs[chosenIdx].toDouble().coerceAtLeast(1e-8)).toFloat()
        // A fixed-variance Gaussian in pre-tanh space gives continuous controls
        // a real score-function learning signal instead of training toward their own output.
        val continuousAction = FloatArray(config.continuousActionDim) { i ->
            val pre = if (deterministic) cache.contPre[i]
            else cache.contPre[i] + CONTINUOUS_POLICY_STD * sampleStandardNormal(actionRng)
            tanh(pre.toDouble()).toFloat()
        }
        totalEnvironmentSteps++
        return PolicyOutput(
            action = ActionType.fromIndex(chosenIdx),
            actionIndex = chosenIdx,
            logits = adjustedLogits,
            probs = probs,
            logProb = logProb,
            continuousAction = continuousAction,
            value = cache.value,
            latent = cache.latent,
            hiddenOut = cache.hiddenOut,
            temperature = safeTemperature
        )
    }

    /**
     * Executes genuine Actor-Critic + GAE + Entropy + Forward-Dynamics Curiosity backpropagation
     * and updates all network weights with Adam.
     */
    fun trainOnTrajectory(
        trajectory: List<Transition>,
        gamma: Float = 0.96f,
        gaeLambda: Float = 0.92f,
        entropyCoef: Float = 0.025f,
        valueCoef: Float = 0.5f,
        curiosityCoef: Float = 0.2f
    ): TrainStepResult {
        if (trajectory.isEmpty()) {
            return TrainStepResult(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, totalTrainSteps, optimizer.stepCount)
        }

        require(gamma.isFinite() && gamma in 0f..1f) { "Gamma must be finite and within [0, 1]." }
        require(gaeLambda.isFinite() && gaeLambda in 0f..1f) { "GAE lambda must be finite and within [0, 1]." }
        require(entropyCoef.isFinite() && entropyCoef >= 0f) { "Entropy coefficient must be finite and non-negative." }
        require(valueCoef.isFinite() && valueCoef >= 0f) { "Value coefficient must be finite and non-negative." }
        require(curiosityCoef.isFinite() && curiosityCoef >= 0f) { "Curiosity coefficient must be finite and non-negative." }
        trajectory.forEachIndexed { index, transition ->
            require(transition.actionIndex in 0 until config.actionCount) {
                "Transition $index has invalid action index ${transition.actionIndex}."
            }
            require(transition.hiddenIn.size == config.hiddenDim) {
                "Transition $index has an invalid recurrent hidden-state size."
            }
            require(transition.continuousAction.size <= config.continuousActionDim &&
                transition.continuousAction.all { it.isFinite() }) {
                "Transition $index has invalid continuous-action values."
            }
            require(
                transition.extrinsicReward.isFinite() &&
                transition.intrinsicReward.isFinite() &&
                transition.value.isFinite()
            ) { "Transition $index contains non-finite training values." }
        }

        val n = trajectory.size
        // Compute GAE advantages and returns
        val advantages = FloatArray(n)
        val returns = FloatArray(n)
        var lastGae = 0f
        val bootstrapValue = if (trajectory.last().done) {
            0f
        } else {
            val lastTr = trajectory.last()
            val lastHidden = forwardWithCache(lastTr.obs, lastTr.hiddenIn).hiddenOut
            forwardWithCache(lastTr.nextObs, lastHidden).value
        }
        for (t in n - 1 downTo 0) {
            val tr = trajectory[t]
            val nextVal = if (tr.done) 0f else if (t == n - 1) bootstrapValue else trajectory[t + 1].value
            val nonTerminal = if (tr.done) 0f else 1f
            val delta = tr.totalReward + gamma * nextVal * nonTerminal - tr.value
            lastGae = delta + gamma * gaeLambda * nonTerminal * lastGae
            advantages[t] = lastGae
            returns[t] = advantages[t] + tr.value
        }

        // Normalize advantages for stable policy gradient updates
        var advMean = 0.0
        for (a in advantages) advMean += a
        advMean /= n
        var advVar = 0.0
        for (a in advantages) {
            val d = a - advMean
            advVar += d * d
        }
        val advStd = sqrt(advVar / n + 1e-6).toFloat()
        val normAdv = FloatArray(n) { i -> ((advantages[i] - advMean) / advStd).toFloat() }

        zeroGrad()
        var policyLossAcc = 0.0
        var valueLossAcc = 0.0
        var curiosityLossAcc = 0.0
        var entropyAcc = 0.0
        var returnAcc = 0.0

        val invN = 1f / n
        // Precompute stop-gradient next-state latent targets for the forward-dynamics curiosity model
        val nextLatents = ArrayList<FloatArray>(n)
        for (t in 0 until n) {
            nextLatents.add(encodeLatent(trajectory[t].nextObs))
        }

        // Accumulate gradients backward through time (truncated BPTT across trajectory)
        var gradHCarry = FloatArray(config.hiddenDim)
        for (t in n - 1 downTo 0) {
            val tr = trajectory[t]
            // Re-run forward so conv's cached activations match step t before backward
            val cache = forwardWithCache(tr.obs, tr.hiddenIn)
            if (tr.done) gradHCarry.fill(0f)

            val behaviorProbabilitySum = tr.behaviorProbs.sum()
            val probs = if (tr.behaviorProbs.size == config.actionCount &&
                tr.behaviorProbs.all { it.isFinite() && it >= 0f } &&
                behaviorProbabilitySum.isFinite() && behaviorProbabilitySum > 0f
            ) {
                val total = behaviorProbabilitySum
                FloatArray(config.actionCount) { i -> tr.behaviorProbs[i] / total }
            } else {
                cache.probs
            }
            val policyTemperature = tr.policyTemperature.takeIf { it.isFinite() && it >= 0.15f } ?: 1.0f
            val a = tr.actionIndex.coerceIn(0, config.actionCount - 1)
            val pA = probs[a].coerceAtLeast(1e-8f)
            val logPA = ln(pA.toDouble()).toFloat()

            var ent = 0.0
            for (p in probs) {
                val pc = p.coerceAtLeast(1e-8f)
                ent -= pc * ln(pc.toDouble())
            }
            entropyAcc += ent
            returnAcc += returns[t]

            // Policy loss: -normAdv * log(p_a) - entropyCoef * entropy
            policyLossAcc += (-normAdv[t] * logPA)
            val dLogits = FloatArray(config.actionCount)
            for (i in 0 until config.actionCount) {
                val oneHot = if (i == a) 1f else 0f
                val dPolicy = (probs[i] - oneHot) * normAdv[t]
                val logPi = ln(probs[i].toDouble().coerceAtLeast(1e-8)).toFloat()
                // d(-entropy)/d(logit_i) = p_i * (log p_i + H)
                val dEntropy = probs[i] * (logPi + ent.toFloat())
                dLogits[i] = ((dPolicy + entropyCoef * dEntropy) / policyTemperature) * invN
            }

            // Critic value loss: 0.5 * (V - R)^2
            val vErr = cache.value - returns[t]
            valueLossAcc += 0.5 * vErr * vErr
            val dValue = floatArrayOf(valueCoef * vErr * invN)

            // Gaussian policy-gradient for continuous controls. The stored action is the
            // sampled tanh-space value; invert tanh to recover its pre-activation sample.
            // d(-A log pi)/d(mean) = A * (mean - sample) / sigma^2.
            val dContPre = FloatArray(config.continuousActionDim)
            val variance = CONTINUOUS_POLICY_STD * CONTINUOUS_POLICY_STD
            if (tr.continuousControlActive) {
                for (c in 0 until config.continuousActionDim) {
                    val sampled = tr.continuousAction.getOrElse(c) { 0f }.coerceIn(-0.999f, 0.999f)
                    val sampledPre = 0.5f * ln(((1f + sampled) / (1f - sampled)).toDouble()).toFloat()
                    dContPre[c] = normAdv[t] * (cache.contPre[c] - sampledPre) / variance * invN
                }
            }

            val dHFromDiscrete = actorDiscrete.backward(cache.hiddenOut, dLogits)
            val dHFromCont = actorContinuous.backward(cache.hiddenOut, dContPre)
            val dHFromCritic = critic.backward(cache.hiddenOut, dValue)

            val dHOut = FloatArray(config.hiddenDim) { i ->
                dHFromDiscrete[i] + dHFromCont[i] + dHFromCritic[i] + gradHCarry[i]
            }

            val (dLatentFromGru, dHPrev) = memory.backward(cache.gruCache, dHOut)
            gradHCarry = dHPrev

            // Forward dynamics curiosity head loss: MSE(pred(z_t, a_t), stop_grad(z_{t+1}))
            val fwdInp = FloatArray(config.latentDim + config.actionCount)
            System.arraycopy(cache.latent, 0, fwdInp, 0, config.latentDim)
            fwdInp[config.latentDim + a] = 1f
            val fwdHPre = fwdHidden.forward(fwdInp)
            val fwdH = FloatArray(config.latentDim) { i -> tanh(fwdHPre[i].toDouble()).toFloat() }
            val predNext = fwdOut.forward(fwdH)
            val targetNext = nextLatents[t]

            val dPred = FloatArray(config.latentDim)
            var mse = 0.0
            for (i in 0 until config.latentDim) {
                val diff = predNext[i] - targetNext[i]
                mse += diff * diff
                dPred[i] = (curiosityCoef * 2f / config.latentDim) * diff * invN
            }
            curiosityLossAcc += mse / config.latentDim

            val dFwdH = fwdOut.backward(fwdH, dPred)
            val dFwdHPre = FloatArray(config.latentDim) { i -> dFwdH[i] * (1f - fwdH[i] * fwdH[i]) }
            val dFwdInp = fwdHidden.backward(fwdInp, dFwdHPre)

            // Combine trunk gradient from GRU + Curiosity encoder pathway
            val dLatentTotal = FloatArray(config.latentDim) { i ->
                dLatentFromGru[i] + dFwdInp[i]
            }
            val dNormOut = FloatArray(config.latentDim) { i ->
                dLatentTotal[i] * (1f - cache.latent[i] * cache.latent[i])
            }
            val dTrunkPre = trunkNorm.backward(cache.normCache, dNormOut)
            val dCombined = trunk.backward(cache.combined, dTrunkPre)
            val dPoolOut = FloatArray(config.visualFlatDim) { i -> dCombined[i] }
            val dConvOut = pool.backward(dPoolOut)
            conv.backward(dConvOut)
        }

        val weightDelta = optimizer.step(allParameters())
        totalTrainSteps++
        cumulativeWeightDelta += weightDelta

        val pLoss = policyLossAcc / n
        val vLoss = valueLossAcc / n
        val cLoss = curiosityLossAcc / n
        val avgEnt = entropyAcc / n
        val avgRet = returnAcc / n
        val totalLoss = pLoss + valueCoef * vLoss + curiosityCoef * cLoss - entropyCoef * avgEnt
        lastLoss = totalLoss

        return TrainStepResult(
            totalLoss = totalLoss,
            policyLoss = pLoss,
            valueLoss = vLoss,
            curiosityLoss = cLoss,
            entropy = avgEnt,
            meanReturn = avgRet,
            weightL2Delta = weightDelta,
            stepCount = totalTrainSteps,
            optimizerStep = optimizer.stepCount
        )
    }

    /**
     * Deep-clones the entire network (weights + optimizer moments + metadata) for safe isolated evolution testing.
     */
    fun deepCopy(newTag: String = "$generationTag-copy"): AmgaiNetwork {
        val copy = AmgaiNetwork(config = config, seed = 0L)
        val srcParams = allParameters()
        val dstParams = copy.allParameters()
        for (i in srcParams.indices) {
            dstParams[i].copyFrom(srcParams[i])
        }
        copy.optimizer.learningRate = optimizer.learningRate
        copy.optimizer.weightDecay = optimizer.weightDecay
        copy.optimizer.maxGradNorm = optimizer.maxGradNorm
        copy.optimizer.stepCount = optimizer.stepCount
        copy.totalTrainSteps = totalTrainSteps
        copy.totalEnvironmentSteps = totalEnvironmentSteps
        copy.cumulativeWeightDelta = cumulativeWeightDelta
        copy.lastLoss = lastLoss
        copy.generationTag = newTag
        return copy
    }

    /**
     * Copies only the trainable weights & moments from another compatible network (for rollback/promotion).
     */
    fun restoreFrom(source: AmgaiNetwork) {
        require(source.config == config) { "Cannot restore from incompatible architecture" }
        val srcParams = source.allParameters()
        val dstParams = allParameters()
        for (i in srcParams.indices) {
            dstParams[i].copyFrom(srcParams[i])
        }
        optimizer.learningRate = source.optimizer.learningRate
        optimizer.weightDecay = source.optimizer.weightDecay
        optimizer.maxGradNorm = source.optimizer.maxGradNorm
        optimizer.stepCount = source.optimizer.stepCount
        totalTrainSteps = source.totalTrainSteps
        totalEnvironmentSteps = source.totalEnvironmentSteps
        cumulativeWeightDelta = source.cumulativeWeightDelta
        lastLoss = source.lastLoss
        generationTag = source.generationTag
    }

    /**
     * Transfers shared visual encoder weights from a source model (multi-game transfer learning).
     */
    fun transferEncoderFrom(source: AmgaiNetwork) {
        val srcEnc = source.encoderParameters()
        val dstEnc = encoderParameters()
        for (i in srcEnc.indices) {
            System.arraycopy(srcEnc[i].data, 0, dstEnc[i].data, 0, srcEnc[i].size)
        }
    }

    /**
     * Captures a snapshot of all weight values to verify training truly moved parameters.
     */
    fun snapshotWeights(): Map<String, FloatArray> =
        allParameters().associate { it.name to it.cloneWeights() }

    /**
     * Computes total L2 distance between current weights and an earlier snapshot.
     */
    fun totalDistanceTo(snapshot: Map<String, FloatArray>): Double {
        var sumSq = 0.0
        for (p in allParameters()) {
            val prev = snapshot[p.name] ?: continue
            val d = p.distanceTo(prev)
            sumSq += d * d
        }
        return sqrt(sumSq)
    }

    /**
     * Applies a small controlled Gaussian mutation to a cloned candidate for Autonomous Evolution.
     */
    fun mutateWeights(std: Float, mutationRng: Random): Double {
        var deltaSq = 0.0
        for (p in allParameters()) {
            if (p.name.endsWith(".gamma") || p.name.endsWith(".beta")) continue
            for (i in p.data.indices) {
                // Box-Muller approximate Gaussian
                val u1 = mutationRng.nextDouble().coerceAtLeast(1e-7)
                val u2 = mutationRng.nextDouble()
                val z = sqrt(-2.0 * ln(u1)) * kotlin.math.cos(2.0 * Math.PI * u2)
                val d = (z * std).toFloat()
                p.data[i] += d
                deltaSq += d.toDouble() * d.toDouble()
            }
        }
        return sqrt(deltaSq)
    }
}

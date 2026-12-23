package com.amgai.gamecore

import com.amgai.aicore.ActionType
import com.amgai.aicore.AmgaiNetwork
import com.amgai.aicore.LearningEventType
import com.amgai.aicore.Transition
import kotlin.math.hypot
import kotlin.random.Random

/**
 * Abstract frame source decoupled from Android MediaProjection so the real-game loop
 * can be thoroughly unit-tested on the JVM as well as driven by ScreenCaptureService on Android.
 */
interface RealGameFrameSource {
    fun isActive(): Boolean
    fun latestFrame(): FrameBuffer?
    fun latestFrameTimestampMs(): Long
}

/**
 * Abstract gesture/control dispatcher decoupled from Android AccessibilityService so the
 * real-game loop can be unit-tested on the JVM and driven by GameAccessibilityService on Android.
 */
interface RealGameActionDispatcher {
    fun isReady(): Boolean
    fun activePackageName(): String?
    fun isBusy(): Boolean = false
    fun dispatch(
        action: ActionType,
        binding: ControlBinding,
        continuousAction: FloatArray
    ): Boolean
}

data class RealGameStepResult(
    val gameId: String,
    val action: ActionType,
    val binding: ControlBinding,
    val dispatched: Boolean,
    val skippedReason: String? = null,
    val visualDelta: Float = 0f,
    val stateChanged: Boolean = false,
    val estimatedHealthRatio: Float = 1f,
    val extrinsicReward: Float = 0f,
    val intrinsicReward: Float = 0f,
    val noveltyScore: Float = 0f,
    val adaptedBinding: ControlBinding? = null,
    val frameTimestampMs: Long = 0L,
    val frame: FrameBuffer? = null,
    val analysis: SceneAnalysis? = null,
    val trainedNow: Boolean = false,
    val trainLoss: Double = 0.0,
    val weightL2Delta: Double = 0.0,
    val learningType: LearningEventType = LearningEventType.EXPERIENCE_STORAGE
)

/**
 * Connects real-screen frames (MediaProjection), SceneAnalyzer, AmgaiNetwork, ControlEffectTracker,
 * and Accessibility gesture dispatch into a single closed-loop autonomous gameplay controller.
 *
 * Strictly uses visual screen input + Accessibility gestures only — NEVER touches protected game
 * memory or external game servers.
 */
class RealGameController(
    val sceneAnalyzer: SceneAnalyzer = SceneAnalyzer(),
    val controlTracker: ControlEffectTracker = ControlEffectTracker(),
    private val batchTrainSize: Int = 16,
    private val curiosityScale: Float = 0.30f,
    private val adaptThresholdTrials: Int = 5,
    private val adaptMinEffectScore: Float = 0.015f
) {
    private var hiddenState: FloatArray? = null
    private var prevHealthRatio: Float? = null
    private var prevFrameTimestampMs: Long = -1L
    private var consecutiveStuckCount: Int = 0
    private var recentVisualDeltaAvg: Float = 0f
    private var adaptiveCandidateCursor: Int = 0

    private val trajectoryBuffer = mutableListOf<Transition>()
    private val visitedSignatures = LinkedHashSet<Long>()
    private val maxVisitedSignatures = 512

    var totalTicks: Long = 0L
        private set
    var totalDispatchedGestures: Long = 0L
        private set
    var totalAdaptations: Int = 0
        private set
    var totalOnlineTrainBatches: Long = 0L
        private set

    fun resetSession(network: AmgaiNetwork) {
        sceneAnalyzer.reset()
        hiddenState = network.newHiddenState()
        prevHealthRatio = null
        prevFrameTimestampMs = -1L
        consecutiveStuckCount = 0
        recentVisualDeltaAvg = 0f
        trajectoryBuffer.clear()
        visitedSignatures.clear()
    }

    fun pendingTransitionsCount(): Int = trajectoryBuffer.size

    fun discoveredStatesCount(): Int = visitedSignatures.size

    /**
     * Builds a 16-dimensional purely visual telemetry vector from SceneAnalysis
     * when no privileged internal game telemetry exists.
     */
    fun buildVisualTelemetry(analysis: SceneAnalysis, stuckCount: Int, responsiveness: Float): FloatArray {
        val out = FloatArray(16)
        var enemyCount = 0
        var enemyX = 0f
        var enemyY = 0f
        var rewardCount = 0
        var rewardX = 0f
        var rewardY = 0f
        var portalCount = 0
        var playerCount = 0

        for (e in analysis.detectedEntities) {
            when (e.label) {
                "enemy_or_hazard" -> {
                    enemyCount++
                    enemyX += e.centerX
                    enemyY += e.centerY
                }
                "chest_or_reward" -> {
                    rewardCount++
                    rewardX += e.centerX
                    rewardY += e.centerY
                }
                "energy_or_portal" -> portalCount++
                "player_or_safe" -> playerCount++
            }
        }
        val totalCells = (12 * 8).toFloat()
        out[0] = analysis.estimatedHealthBarRatio.coerceIn(0f, 1f)
        out[1] = analysis.motionEnergy.coerceIn(0f, 1f)
        out[2] = analysis.edgeDensity.coerceIn(0f, 1f)
        out[3] = analysis.brightness.coerceIn(0f, 1f)
        out[4] = analysis.uiOverlayRatio.coerceIn(0f, 1f)
        out[5] = (enemyCount / totalCells).coerceIn(0f, 1f)
        out[6] = (rewardCount / totalCells).coerceIn(0f, 1f)
        out[7] = (portalCount / totalCells).coerceIn(0f, 1f)
        out[8] = (playerCount / totalCells).coerceIn(0f, 1f)
        out[9] = if (enemyCount > 0) (enemyX / enemyCount).coerceIn(0f, 1f) else 0.5f
        out[10] = if (enemyCount > 0) (enemyY / enemyCount).coerceIn(0f, 1f) else 0.5f
        out[11] = if (rewardCount > 0) (rewardX / rewardCount).coerceIn(0f, 1f) else 0.5f
        out[12] = if (rewardCount > 0) (rewardY / rewardCount).coerceIn(0f, 1f) else 0.5f
        out[13] = (stuckCount / 10f).coerceIn(0f, 1f)
        out[14] = recentVisualDeltaAvg.coerceIn(0f, 1f)
        out[15] = responsiveness.coerceIn(0f, 1f)
        return out
    }

    /**
     * Executes one full real-game control cycle:
     *  frame capture -> SceneAnalyzer -> AmgaiNetwork.act -> gesture dispatch
     *  -> post-action frame -> visual delta + control tracking + adaptation
     *  -> curiosity + visual reward -> optional online Backprop + Adam weight update.
     */
    fun stepOnce(
        gameId: String,
        selfPackageName: String,
        network: AmgaiNetwork,
        frameSource: RealGameFrameSource,
        dispatcher: RealGameActionDispatcher,
        actionBias: FloatArray? = null,
        trainWhilePlaying: Boolean = true,
        waitAfterAction: () -> Unit = {},
        rng: Random = Random.Default
    ): RealGameStepResult {
        if (!frameSource.isActive()) {
            return RealGameStepResult(
                gameId = gameId,
                action = ActionType.IDLE,
                binding = ControlBinding(ActionType.IDLE, 0.5f, 0.5f),
                dispatched = false,
                skippedReason = "التقاط الشاشة (MediaProjection) غير نشط"
            )
        }
        if (!dispatcher.isReady()) {
            return RealGameStepResult(
                gameId = gameId,
                action = ActionType.IDLE,
                binding = ControlBinding(ActionType.IDLE, 0.5f, 0.5f),
                dispatched = false,
                skippedReason = "خدمة إمكانية الوصول (Accessibility) غير مفعّلة"
            )
        }
        val fgPkg = dispatcher.activePackageName()
        if (fgPkg != null && fgPkg == selfPackageName) {
            return RealGameStepResult(
                gameId = gameId,
                action = ActionType.IDLE,
                binding = ControlBinding(ActionType.IDLE, 0.5f, 0.5f),
                dispatched = false,
                skippedReason = "موقوف مؤقتاً لأن تطبيق AMGAI نفسه في الواجهة"
            )
        }
        if (dispatcher.isBusy()) {
            return RealGameStepResult(
                gameId = gameId,
                action = ActionType.IDLE,
                binding = ControlBinding(ActionType.IDLE, 0.5f, 0.5f),
                dispatched = false,
                skippedReason = "إيماءة سابقة قيد التنفيذ"
            )
        }

        val frameBefore = frameSource.latestFrame()
            ?: return RealGameStepResult(
                gameId = gameId,
                action = ActionType.IDLE,
                binding = ControlBinding(ActionType.IDLE, 0.5f, 0.5f),
                dispatched = false,
                skippedReason = "بانتظار أول إطار من الشاشة"
            )
        val tsBefore = frameSource.latestFrameTimestampMs()

        // Run first pass to compute pure visual telemetry, then feed cleanly into network
        val preliminary = sceneAnalyzer.analyze(frameBefore)
        val telemetry = buildVisualTelemetry(
            preliminary,
            consecutiveStuckCount,
            controlTracker.overallResponsiveness()
        )
        val obsBefore = preliminary.observation.copy(telemetry = telemetry)

        val curHidden = hiddenState ?: network.newHiddenState().also { hiddenState = it }
        val policy = network.act(
            obs = obsBefore,
            hiddenIn = curHidden,
            actionRng = rng,
            deterministic = false,
            temperature = if (trainWhilePlaying) 1.0f else 0.75f,
            actionBias = actionBias
        )

        val baseBinding = controlTracker.getBinding(policy.action) ?: ControlBinding(
            action = policy.action,
            normX = defaultNormXForAction(policy.action),
            normY = defaultNormYForAction(policy.action)
        )
        val modulatedBinding = modulateBinding(baseBinding, policy.continuousAction)

        val dispatched = if (policy.action == ActionType.IDLE) {
            false
        } else {
            dispatcher.dispatch(policy.action, modulatedBinding, policy.continuousAction)
        }
        if (dispatched) totalDispatchedGestures++

        waitAfterAction()

        val frameAfter = frameSource.latestFrame() ?: frameBefore
        val tsAfter = frameSource.latestFrameTimestampMs()
        val afterPreliminary = sceneAnalyzer.analyze(frameAfter)
        val visualDelta = sceneAnalyzer.measureActionEffect(preliminary.observation, afterPreliminary.observation)
        val stateChanged = visualDelta > 0.012f || afterPreliminary.frameChanged

        if (policy.action != ActionType.IDLE && dispatched) {
            controlTracker.recordOutcome(policy.action, visualDelta, stateChanged)
        }

        // Adapt unresponsive control bindings automatically using detected UI controls
        var adapted: ControlBinding? = null
        val updatedBinding = controlTracker.getBinding(policy.action) ?: baseBinding
        if (dispatched && updatedBinding.trials >= adaptThresholdTrials &&
            updatedBinding.observedEffectScore < adaptMinEffectScore &&
            preliminary.detectedControls.isNotEmpty()
        ) {
            val pick = preliminary.detectedControls[adaptiveCandidateCursor % preliminary.detectedControls.size]
            adaptiveCandidateCursor++
            controlTracker.adaptUnresponsiveControl(policy.action, pick.centerX, pick.centerY)
            adapted = controlTracker.getBinding(policy.action)
            totalAdaptations++
        }

        if (stateChanged) {
            consecutiveStuckCount = 0
        } else if (tsAfter == tsBefore || tsAfter == prevFrameTimestampMs || visualDelta <= 0.012f) {
            consecutiveStuckCount++
        }
        prevFrameTimestampMs = tsAfter
        recentVisualDeltaAvg = recentVisualDeltaAvg * 0.8f + visualDelta * 0.2f

        val afterTelemetry = buildVisualTelemetry(
            afterPreliminary,
            consecutiveStuckCount,
            controlTracker.overallResponsiveness()
        )
        val obsAfter = afterPreliminary.observation.copy(telemetry = afterTelemetry)

        // Track visual state novelty for exploration & autonomous reward shaping
        val sig = computeVisualSignature(obsAfter.visualGrid)
        val isNovel = visitedSignatures.add(sig)
        if (visitedSignatures.size > maxVisitedSignatures) {
            val it = visitedSignatures.iterator()
            if (it.hasNext()) {
                it.next()
                it.remove()
            }
        }
        val noveltyScore = if (isNovel) 1.0f else 0.0f

        val hpNow = afterPreliminary.estimatedHealthBarRatio
        val hpPrev = prevHealthRatio ?: hpNow
        prevHealthRatio = hpNow
        val hpDelta = hpNow - hpPrev

        // Honest, strictly visual reward signal (no fabricated game-internal rewards)
        var extReward = 0f
        if (stateChanged) extReward += (visualDelta * 2.5f).coerceAtMost(0.45f)
        if (isNovel) extReward += 0.35f
        if (hpDelta > 0.05f) extReward += hpDelta * 1.5f
        if (hpDelta < -0.05f) extReward += hpDelta * 2.0f
        if (consecutiveStuckCount >= 3) extReward -= 0.15f
        if (dispatched) extReward += 0.02f

        val intrinsic = network.computeIntrinsicReward(
            latent = policy.latent,
            actionIndex = policy.actionIndex,
            nextObs = obsAfter,
            curiosityScale = curiosityScale
        )

        trajectoryBuffer.add(
            Transition(
                obs = obsBefore,
                actionIndex = policy.actionIndex,
                logProb = policy.logProb,
                continuousAction = policy.continuousAction,
                value = policy.value,
                extrinsicReward = extReward,
                intrinsicReward = intrinsic,
                done = false,
                nextObs = obsAfter,
                hiddenIn = curHidden
            )
        )
        hiddenState = policy.hiddenOut
        totalTicks++

        var trainedNow = false
        var loss = 0.0
        var wDelta = 0.0
        var eventType = LearningEventType.EXPERIENCE_STORAGE

        if (trajectoryBuffer.size >= batchTrainSize) {
            if (trainWhilePlaying) {
                val res = network.trainOnTrajectory(trajectoryBuffer.toList())
                trainedNow = true
                loss = res.totalLoss
                wDelta = res.weightL2Delta
                eventType = LearningEventType.WEIGHT_TRAINING
                totalOnlineTrainBatches++
            }
            trajectoryBuffer.clear()
        }

        return RealGameStepResult(
            gameId = gameId,
            action = policy.action,
            binding = modulatedBinding,
            dispatched = dispatched,
            visualDelta = visualDelta,
            stateChanged = stateChanged,
            estimatedHealthRatio = hpNow,
            extrinsicReward = extReward,
            intrinsicReward = intrinsic,
            noveltyScore = noveltyScore,
            adaptedBinding = adapted,
            frameTimestampMs = tsAfter,
            frame = frameAfter,
            analysis = afterPreliminary,
            trainedNow = trainedNow,
            trainLoss = loss,
            weightL2Delta = wDelta,
            learningType = eventType
        )
    }

    /**
     * Flushes any buffered transitions into a real weight update if training is enabled.
     */
    fun flushTrainingBatch(network: AmgaiNetwork, trainEnabled: Boolean): Triple<Boolean, Double, Double> {
        if (trajectoryBuffer.isEmpty()) return Triple(false, 0.0, 0.0)
        val batch = trajectoryBuffer.toList()
        trajectoryBuffer.clear()
        if (!trainEnabled) return Triple(false, 0.0, 0.0)
        val res = network.trainOnTrajectory(batch)
        totalOnlineTrainBatches++
        return Triple(true, res.totalLoss, res.weightL2Delta)
    }

    private fun modulateBinding(base: ControlBinding, continuousAction: FloatArray): ControlBinding {
        val isMove = base.action in setOf(
            ActionType.MOVE_NORTH, ActionType.MOVE_SOUTH, ActionType.MOVE_WEST, ActionType.MOVE_EAST,
            ActionType.EXPLORE_BURST
        )
        val isCam = base.action in setOf(
            ActionType.CAM_LEFT, ActionType.CAM_RIGHT, ActionType.CAM_UP, ActionType.CAM_DOWN
        )
        if (!isMove && !isCam) return base
        val cx = continuousAction.getOrElse(0) { 0f }
        val cy = continuousAction.getOrElse(1) { 0f }
        val mag = hypot(cx.toDouble(), cy.toDouble()).toFloat()
        if (mag < 0.05f) return base
        val scale = if (isMove) 0.025f else 0.03f
        return base.copy(
            swipeDx = (base.swipeDx + cx * scale).coerceIn(-0.22f, 0.22f),
            swipeDy = (base.swipeDy + cy * scale).coerceIn(-0.22f, 0.22f)
        )
    }

    private fun computeVisualSignature(visualGrid: FloatArray): Long {
        // Coarse quantized perceptual hash over RGB channels to recognize novel vs repeated screens
        var hash = 1125899906842597L
        val step = (visualGrid.size / 32).coerceAtLeast(1)
        var i = 0
        while (i < visualGrid.size) {
            val q = (visualGrid[i] * 7f).toInt().coerceIn(0, 7)
            hash = 31L * hash + q
            i += step
        }
        return hash
    }

    private fun defaultNormXForAction(action: ActionType): Float = when (action) {
        ActionType.MOVE_NORTH, ActionType.MOVE_SOUTH, ActionType.MOVE_WEST, ActionType.MOVE_EAST,
        ActionType.CLIMB_VAULT, ActionType.EXPLORE_BURST -> 0.16f
        ActionType.CAM_LEFT, ActionType.CAM_RIGHT, ActionType.CAM_UP, ActionType.CAM_DOWN -> 0.62f
        ActionType.JUMP -> 0.90f
        ActionType.ATTACK_SKILL -> 0.88f
        ActionType.DODGE_DASH -> 0.80f
        ActionType.INTERACT -> 0.70f
        ActionType.HEAL_USE -> 0.93f
        ActionType.IDLE -> 0.50f
    }

    private fun defaultNormYForAction(action: ActionType): Float = when (action) {
        ActionType.MOVE_NORTH, ActionType.MOVE_SOUTH, ActionType.MOVE_WEST, ActionType.MOVE_EAST,
        ActionType.CLIMB_VAULT, ActionType.EXPLORE_BURST -> 0.72f
        ActionType.CAM_LEFT, ActionType.CAM_RIGHT, ActionType.CAM_UP, ActionType.CAM_DOWN -> 0.42f
        ActionType.JUMP -> 0.60f
        ActionType.ATTACK_SKILL -> 0.76f
        ActionType.DODGE_DASH -> 0.82f
        ActionType.INTERACT -> 0.56f
        ActionType.HEAL_USE -> 0.34f
        ActionType.IDLE -> 0.50f
    }
}

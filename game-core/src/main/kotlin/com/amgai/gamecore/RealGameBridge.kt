package com.amgai.gamecore

import com.amgai.aicore.ActionType
import com.amgai.aicore.AmgaiNetwork
import com.amgai.aicore.LearningEventType
import com.amgai.aicore.Transition
import kotlin.math.hypot
import kotlin.random.Random

/**
 * Converts tracked scene changes into a bounded novelty/activity observation.
 * Only tracker-confirmed transitions with adequate visual confidence contribute.
 */
internal fun sceneTemporalSignal(events: List<SceneTemporalEvent>): Float {
    val transitionWeights = mapOf(
        "appeared" to 0.35f,
        "moved" to 0.55f,
        "disappeared" to 0.75f
    )
    val signals = events
        .filter { it.confidence >= 0.54f }
        .mapNotNull { event ->
            transitionWeights[event.transition]?.let { weight ->
                Triple(
                    event.trackId,
                    event.transition,
                    weight * event.confidence.coerceIn(0f, 1f)
                )
            }
        }
        .distinctBy { it.first to it.second }
        .map { it.third }
    return if (signals.isEmpty()) 0f else signals.average().toFloat().coerceIn(0f, 1f)
}

/**
 * Recovery memory is updated only when the forward obstacle field measurably clears.
 * Whole-frame pixel changes are intentionally excluded because camera rotation alone
 * can create a large visual delta without moving the character around the obstacle.
 */
internal fun recoveryProgressReward(
    frontObstacleBefore: Float,
    frontObstacleAfter: Float
): Float? {
    if (!frontObstacleBefore.isFinite() || !frontObstacleAfter.isFinite()) return null
    if (frontObstacleBefore < 0.20f) return null
    val obstacleRelief = frontObstacleBefore - frontObstacleAfter
    if (obstacleRelief < 0.025f) return null
    return (obstacleRelief * 4.0f).coerceIn(0.0f, 0.8f)
}

internal fun hudSemanticSignal(recognizedText: List<RecognizedText>): Float {
    val categoryWeights = mapOf(
        "interaction_prompt" to 0.25f,
        "quest_objective" to 0.40f,
        "resource_objective" to 0.42f,
        "combat_status" to 0.50f,
        "numeric_hud" to 0.75f,
        "numeric_percent" to 1.0f
    )
    // Ignore weak OCR detections and let recognizer confidence scale each category.
    // Multiple lines of the same category contribute only their strongest observation.
    val signals = recognizedText
        .filter { it.confidence >= 0.45f }
        .mapNotNull { line ->
            categoryWeights[line.semanticTag]?.let { weight ->
                line.semanticTag to (weight * line.confidence.coerceIn(0f, 1f))
            }
        }
        .groupBy({ it.first }, { it.second })
        .values
        .map { values -> values.maxOrNull() ?: 0f }
    return if (signals.isEmpty()) 0f else signals.average().toFloat().coerceIn(0f, 1f)
}

/**
 * Scores independent evidence for a hostile hypothesis. Color-derived proposals have
 * low confidence; persistence and repeated motion can strengthen the hypothesis without
 * turning any single visual cue into a hard action gate.
 */
internal fun combatEvidenceStrength(target: EntityTrack): Float {
    val confidenceEvidence = (
        (target.box.confidence - 0.54f) / (0.82f - 0.54f)
    ).coerceIn(0f, 1f)
    val persistenceEvidence = (
        (target.ageFrames - 2).toFloat() / 4f
    ).coerceIn(0f, 1f)
    val motionEvidence = (target.motionEvidence / 3f).coerceIn(0f, 1f)
    return (
        0.55f * confidenceEvidence +
            0.25f * persistenceEvidence +
            0.20f * motionEvidence
        ).coerceIn(0f, 1f)
}

/**
 * Coordinates target approach and combat timing from tracked screen evidence.
 * Apparent box area is a rough proximity cue; it never removes actions from the policy.
 */
internal fun combatEngagementBias(hostiles: List<EntityTrack>): FloatArray {
    val bias = FloatArray(ActionType.COUNT)
    val target = hostiles.asSequence()
        .filter {
            it.ageFrames >= 2 && it.missedFrames == 0 && it.box.confidence >= 0.54f &&
                (it.box.label == "enemy_or_hazard" || it.box.label == "enemy_candidate")
        }
        .maxByOrNull { (it.box.w * it.box.h).coerceAtLeast(0f) }
        ?: return bias

    val area = (target.box.w * target.box.h).coerceAtLeast(0f)
    val approach = ((area - 0.006f) / 0.030f).coerceIn(0f, 1f)
    val evidenceStrength = combatEvidenceStrength(target)
    val horizontalOffset = target.box.centerX - 0.5f
    val verticalOffset = target.box.centerY - 0.5f

    // Small targets are approached before attack preferences become strong.
    bias[ActionType.MOVE_NORTH.index] += 0.42f * (1f - approach)
    if (horizontalOffset > 0.12f) {
        bias[ActionType.CAM_RIGHT.index] += 0.10f
        bias[ActionType.MOVE_EAST.index] += 0.08f
    } else if (horizontalOffset < -0.12f) {
        bias[ActionType.CAM_LEFT.index] += 0.10f
        bias[ActionType.MOVE_WEST.index] += 0.08f
    }
    if (verticalOffset > 0.14f) bias[ActionType.CAM_DOWN.index] += 0.06f
    else if (verticalOffset < -0.14f) bias[ActionType.CAM_UP.index] += 0.06f

    // Proximity alone must not turn a weak color proposal into a strong combat cue.
    // Keep attack actions available to the learned policy, but scale their preference
    // by confidence, persistence, and independently observed target motion.
    bias[ActionType.ATTACK_NORMAL.index] += (0.08f + 0.62f * approach) * evidenceStrength
    bias[ActionType.ATTACK_SKILL.index] += (0.03f + 0.28f * approach) * evidenceStrength
    return bias
}

/**
 * Adds soft gameplay context to the learned policy without masking actions.
 * Repeated, tracked hostile hypotheses can support combat; absent a confirmed
 * target, unnecessary attacks are discouraged while movement/interaction remain learnable.
 */
internal fun contextualGameplayBias(
    analysis: SceneAnalysis,
    gameplayGuidance: GameplayGuidance = GameplayGuidance()
): FloatArray {
    val bias = FloatArray(ActionType.COUNT)
    val trackedHostiles = analysis.trackedEntities.filter {
        it.ageFrames >= 2 &&
            it.missedFrames == 0 &&
            it.box.confidence >= 0.54f &&
            (it.box.label == "enemy_or_hazard" || it.box.label == "enemy_candidate")
    }
    val trackedHostile = trackedHostiles.isNotEmpty()

    // Approach small tracked targets and reserve stronger attack preference for
    // targets whose apparent size suggests that the character has closed distance.
    val engagementBias = combatEngagementBias(trackedHostiles)
    for (index in bias.indices) bias[index] += engagementBias[index]

    // A quest objective is contextual evidence, not proof that an enemy is
    // currently visible. Keep combat learnable, but do not let a stale "defeat"
    // prompt turn every empty scene into repeated attacks.
    val objectiveSuggestsCombat =
        gameplayGuidance.activeObjective == QuestObjectiveKind.DEFEAT &&
            gameplayGuidance.objectiveConfidence >= 0.60f
    if (!trackedHostile) {
        val penaltyScale = if (objectiveSuggestsCombat) 0.55f else 1.0f
        bias[ActionType.ATTACK_NORMAL.index] -= 1.10f * penaltyScale
        bias[ActionType.ATTACK_SKILL.index] -= 0.85f * penaltyScale
        bias[ActionType.ELEMENTAL_SKILL.index] -= 0.55f * penaltyScale
        bias[ActionType.ELEMENTAL_BURST.index] -= 0.70f * penaltyScale
    } else {
        val evidenceStrength = trackedHostiles.maxOfOrNull(::combatEvidenceStrength) ?: 0f
        bias[ActionType.ATTACK_NORMAL.index] += 0.20f * evidenceStrength
        bias[ActionType.ATTACK_SKILL.index] += 0.12f * evidenceStrength
    }

    // Soft preferences only: the policy retains every action and can discover
    // different responses from visual input and its own learned experience.
    for (index in bias.indices) {
        bias[index] += gameplayGuidance.actionBias.getOrElse(index) { 0f }
    }
    return bias
}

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
    val learningType: LearningEventType = LearningEventType.EXPERIENCE_STORAGE,
    val outcomeMeasured: Boolean = true,
    val climbAssistTriggered: Boolean = false,
    val frameAgeMs: Long = 0L,
    val policyAction: ActionType? = null,
    val policyActionExecuted: Boolean = false,
    val stateSignature: Long? = null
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
    private val adaptMinEffectScore: Float = 0.015f,
    private val maxFrameAgeMs: Long = 0L,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val enableClimbAssist: Boolean = true,
    private val learnedSkillLibrary: LearnedSkillLibrary = LearnedSkillLibrary()
) {
    private var hiddenState: FloatArray? = null
    private var prevHealthRatio: Float? = null
    private var prevFrameTimestampMs: Long = -1L
    private var consecutiveStuckCount: Int = 0
    private var recentVisualDeltaAvg: Float = 0f
    private var adaptiveCandidateCursor: Int = 0

    private val trajectoryBuffer = mutableListOf<Transition>()
    private val visitedSignatures = LinkedHashSet<Long>()
    private val fallbackControls = GenshinImpactPlugin().defaultControls

    var totalTicks: Long = 0L
        private set
    var totalDispatchedGestures: Long = 0L
        private set
    var totalAdaptations: Int = 0
        private set
    var totalClimbAssists: Int = 0
        private set
    var totalStaleOutcomesSkipped: Long = 0L
        private set
    var totalOnlineTrainBatches: Long = 0L
        private set

    fun resetSession(network: AmgaiNetwork, preserveDiscoveredStates: Boolean = true) {
        sceneAnalyzer.reset()
        hiddenState = network.newHiddenState()
        prevHealthRatio = null
        prevFrameTimestampMs = -1L
        consecutiveStuckCount = 0
        recentVisualDeltaAvg = 0f
        trajectoryBuffer.clear()
        if (!preserveDiscoveredStates) {
            visitedSignatures.clear()
        }
    }

    fun pendingTransitionsCount(): Int = trajectoryBuffer.size

    fun discoveredStatesCount(): Int = visitedSignatures.size

    fun exportDiscoveredSignatures(): List<Long> = visitedSignatures.toList()

    fun restoreDiscoveredSignatures(signatures: Collection<Long>) {
        visitedSignatures.clear()
        signatures.forEach { visitedSignatures.add(it) }
    }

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

        // Do not fall back to raw one-frame color proposals: an entity must persist
        // across at least two observations before entering semantic telemetry.
        val entitiesForTelemetry = analysis.trackedEntities
            .filter { it.ageFrames >= 2 && it.box.confidence >= 0.54f }
            .map { it.box }
        for (e in entitiesForTelemetry) {
            // Labels remain coarse visual hypotheses, not verified game-object classes.
            if (e.confidence < 0.54f) continue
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
        val totalCells = (analysis.observation.visualGrid.size / 6).coerceAtLeast(1).toFloat()
        out[0] = if (analysis.healthBarConfidence >= 0.45f) {
            analysis.estimatedHealthBarRatio.coerceIn(0f, 1f)
        } else {
            0f
        }
        out[1] = analysis.motionEnergy.coerceIn(0f, 1f)
        out[2] = analysis.edgeDensity.coerceIn(0f, 1f)
        out[3] = analysis.brightness.coerceIn(0f, 1f)
        // OCR contributes only conservative HUD-category metadata; recognized words
        // never become direct action or reward commands.
        val meaningfulHudLines = analysis.recognizedText.count { it.semanticTag != "unknown" }
        val textUiDensity = (meaningfulHudLines / 12f).coerceIn(0f, 1f)
        val hudMeaning = hudSemanticSignal(analysis.recognizedText)
        val sceneChangeMeaning = sceneTemporalSignal(analysis.temporalEvents)
        out[4] = maxOf(
            analysis.uiOverlayRatio,
            textUiDensity,
            hudMeaning,
            sceneChangeMeaning
        ).coerceIn(0f, 1f)
        out[5] = (enemyCount / totalCells).coerceIn(0f, 1f)
        out[6] = (rewardCount / totalCells).coerceIn(0f, 1f)
        out[7] = (portalCount / totalCells).coerceIn(0f, 1f)
        out[8] = (playerCount / totalCells).coerceIn(0f, 1f)
        out[9] = if (enemyCount > 0) (enemyX / enemyCount).coerceIn(0f, 1f) else 0.5f
        out[10] = if (enemyCount > 0) (enemyY / enemyCount).coerceIn(0f, 1f) else 0.5f
        out[11] = if (rewardCount > 0) (rewardX / rewardCount).coerceIn(0f, 1f) else 0.5f
        out[12] = if (rewardCount > 0) (rewardY / rewardCount).coerceIn(0f, 1f) else 0.5f
        out[13] = (stuckCount / 10f).coerceIn(0f, 1f)
        out[14] = analysis.frontObstacleDensity.coerceIn(0f, 1f)
        out[15] = responsiveness.coerceIn(0f, 1f)
        return out
    }

    /**
     * Executes one full real-game control cycle:
     *  frame freshness check -> SceneAnalyzer -> AmgaiNetwork.act -> climb-assist/escape if blocked
     *  -> gesture dispatch -> wait for new post-action frame -> measure real visual delta
     *  -> control tracking + zone-safe adaptation -> honest reward + curiosity
     *  -> optional online Backprop + Adam weight update.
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
        rng: Random = Random.Default,
        recognizedText: List<RecognizedText> = emptyList(),
        gameplayGuidance: GameplayGuidance = GameplayGuidance()
    ): RealGameStepResult {
        if (!frameSource.isActive()) {
            return RealGameStepResult(
                gameId = gameId,
                action = ActionType.IDLE,
                binding = ControlBinding(ActionType.IDLE, 0.5f, 0.5f),
                dispatched = false,
                skippedReason = "التقاط الشاشة (MediaProjection) غير نشط",
                outcomeMeasured = false
            )
        }
        if (!dispatcher.isReady()) {
            return RealGameStepResult(
                gameId = gameId,
                action = ActionType.IDLE,
                binding = ControlBinding(ActionType.IDLE, 0.5f, 0.5f),
                dispatched = false,
                skippedReason = "خدمة إمكانية الوصول (Accessibility) غير مفعّلة",
                outcomeMeasured = false
            )
        }
        val fgPkg = dispatcher.activePackageName()
        if (fgPkg != null && fgPkg == selfPackageName) {
            return RealGameStepResult(
                gameId = gameId,
                action = ActionType.IDLE,
                binding = ControlBinding(ActionType.IDLE, 0.5f, 0.5f),
                dispatched = false,
                skippedReason = "موقوف مؤقتاً لأن تطبيق AMGAI نفسه في الواجهة",
                outcomeMeasured = false
            )
        }
        if (dispatcher.isBusy()) {
            return RealGameStepResult(
                gameId = gameId,
                action = ActionType.IDLE,
                binding = ControlBinding(ActionType.IDLE, 0.5f, 0.5f),
                dispatched = false,
                skippedReason = "إيماءة سابقة قيد التنفيذ",
                outcomeMeasured = false
            )
        }

        val frameBefore = frameSource.latestFrame()
            ?: return RealGameStepResult(
                gameId = gameId,
                action = ActionType.IDLE,
                binding = ControlBinding(ActionType.IDLE, 0.5f, 0.5f),
                dispatched = false,
                skippedReason = "بانتظار أول إطار من الشاشة",
                outcomeMeasured = false
            )
        val tsBefore = frameSource.latestFrameTimestampMs()
        if (tsBefore <= 0L) {
            return RealGameStepResult(
                gameId = gameId,
                action = ActionType.IDLE,
                binding = ControlBinding(ActionType.IDLE, 0.5f, 0.5f),
                dispatched = false,
                skippedReason = "توقيت الإطار غير صالح — بانتظار إطار محدّث",
                frameTimestampMs = tsBefore,
                outcomeMeasured = false
            )
        }
        val frameAgeMs = (clockMs() - tsBefore).coerceAtLeast(0L)
        if (maxFrameAgeMs > 0L && frameAgeMs > maxFrameAgeMs) {
            return RealGameStepResult(
                gameId = gameId,
                action = ActionType.IDLE,
                binding = ControlBinding(ActionType.IDLE, 0.5f, 0.5f),
                dispatched = false,
                skippedReason = "الإطار قديم (${frameAgeMs}ms) — بانتظار إطار أحدث قبل اتخاذ القرار",
                frameTimestampMs = tsBefore,
                outcomeMeasured = false,
                frameAgeMs = frameAgeMs
            )
        }

        // Run first pass to compute pure visual telemetry, then feed cleanly into network
        val preliminary = sceneAnalyzer.analyze(frameBefore).copy(recognizedText = recognizedText)
        val telemetry = buildVisualTelemetry(
            preliminary,
            consecutiveStuckCount,
            controlTracker.overallResponsiveness()
        )
        val obsBefore = preliminary.observation.copy(telemetry = telemetry)

        val curHidden = hiddenState ?: network.newHiddenState().also { hiddenState = it }
        val contextualBias = contextualGameplayBias(preliminary, gameplayGuidance)
        val combinedActionBias = FloatArray(ActionType.COUNT) { index ->
            (actionBias?.getOrNull(index) ?: 0f) + contextualBias[index]
        }
        val policy = network.act(
            obs = obsBefore,
            hiddenIn = curHidden,
            actionRng = rng,
            deterministic = false,
            temperature = if (trainWhilePlaying) 1.0f else 0.75f,
            actionBias = combinedActionBias
        )

        // Obstacle/wall climb-assist & stuck recovery during continuous open-world movement
        val beforeSignature = computeVisualSignature(obsBefore.visualGrid)
        var learnedStep = learnedSkillLibrary.nextStep(
            gameId,
            beforeSignature,
            legacyStateSignature = computeLegacyVisualSignature(obsBefore.visualGrid)
        )
        // A replayed route is a suggestion from prior experience, not a reason to
        // remain trapped in a transition that has stopped producing visual progress.
        // Release its cursor when the live controller has detected a sustained stall,
        // then let the ordinary policy and movement recovery choose a fresh response.
        if (learnedStep != null && consecutiveStuckCount >= 4) {
            learnedSkillLibrary.abandonReplay(gameId)
            learnedStep = null
        }
        var effectiveAction = learnedStep?.action ?: policy.action
        val effectiveContinuousAction = learnedStep?.continuousAction?.toFloatArray() ?: policy.continuousAction
        var climbAssistTriggered = false
        if (learnedStep == null && enableClimbAssist) {
            val isForwardMove = effectiveAction == ActionType.MOVE_NORTH || effectiveAction == ActionType.EXPLORE_BURST
            val blockedFront = preliminary.frontObstacleDensity > 0.34f
            if (blockedFront && consecutiveStuckCount >= 2) {
                // A repeated stall directly in front of a dense obstacle is stronger
                // evidence than the sampled action: resume forward pressure so the game
                // can enter its native climbing state, rather than cycling combat/jump.
                effectiveAction = ActionType.MOVE_NORTH
                climbAssistTriggered = true
                totalClimbAssists++
            } else if (isForwardMove && (blockedFront || consecutiveStuckCount >= 2)) {
                // Climbing is forward joystick movement into the wall; the game enters its
                // native climbing state automatically. No separate climb-button action.
                climbAssistTriggered = true
                totalClimbAssists++
            } else if (consecutiveStuckCount >= 4 && effectiveAction != ActionType.IDLE) {
                // When the visual front is blocked, deliberately keep forward pressure
                // so Genshin can enter its native wall-climbing state. In open space,
                // alternate camera search with lateral escape instead of jump-spamming.
                effectiveAction = if (preliminary.frontObstacleDensity > 0.34f) {
                    ActionType.MOVE_NORTH
                } else {
                    // Prioritize an actual movement probe on most recovery ticks.
                    // Camera-only turns can change pixels without escaping the obstacle,
                    // which previously delayed useful movement during repeated stalls.
                    if (consecutiveStuckCount % 4 == 3) {
                        ActionType.CAM_RIGHT
                    } else {
                        learnedSkillLibrary.chooseRecoveryDirection(gameId, beforeSignature, consecutiveStuckCount)
                    }
                }
                climbAssistTriggered = effectiveAction == ActionType.MOVE_NORTH
                if (climbAssistTriggered) totalClimbAssists++
            }
        }

        val baseBinding = controlTracker.getBinding(effectiveAction) ?: defaultBindingForAction(effectiveAction)
        val modulatedBinding = modulateBinding(baseBinding, effectiveContinuousAction, climbAssistTriggered)

        val dispatched = if (effectiveAction == ActionType.IDLE) {
            false
        } else {
            dispatcher.dispatch(effectiveAction, modulatedBinding, effectiveContinuousAction)
        }
        if (dispatched) totalDispatchedGestures++
        if (learnedStep != null && !dispatched) learnedSkillLibrary.cancelPendingStep(gameId)

        waitAfterAction()

        val frameAfter = frameSource.latestFrame()
        val tsAfter = frameSource.latestFrameTimestampMs()
        val outcomeFrameFresh = frameAfter != null && tsAfter > tsBefore

        // If we dispatched a real gesture but no new frame arrived afterward, do NOT fabricate
        // rewards, penalize button calibration, or train on an unmeasured stale outcome.
        if (dispatched && !outcomeFrameFresh) {
            // A stale/missing frame is a technical interruption, not negative game evidence.
            if (learnedStep != null) learnedSkillLibrary.abandonReplay(gameId)
            totalStaleOutcomesSkipped++
            return RealGameStepResult(
                gameId = gameId,
                action = effectiveAction,
                binding = modulatedBinding,
                dispatched = true,
                skippedReason = "لم يصل إطار جديد بعد الإجراء — لم تُحتسب مكافأة أو معايرة",
                frameTimestampMs = tsAfter,
                frame = frameAfter ?: frameBefore,
                analysis = preliminary,
                outcomeMeasured = false,
                climbAssistTriggered = climbAssistTriggered,
                frameAgeMs = frameAgeMs
            )
        }

        val measuredFrame = frameAfter ?: frameBefore
        val afterPreliminary = if (outcomeFrameFresh) {
            sceneAnalyzer.analyze(measuredFrame).copy(recognizedText = recognizedText)
        } else preliminary
        val visualDelta = if (outcomeFrameFresh) {
            sceneAnalyzer.measureActionEffect(preliminary.observation, afterPreliminary.observation)
        } else 0f
        val stateChanged = outcomeFrameFresh && (visualDelta > 0.012f || afterPreliminary.frameChanged)

        if (effectiveAction != ActionType.IDLE && dispatched && outcomeFrameFresh) {
            controlTracker.recordOutcome(effectiveAction, visualDelta, stateChanged)
        }

        // Adapt unresponsive control bindings automatically using zone-matching detected UI controls
        var adapted: ControlBinding? = null
        val updatedBinding = controlTracker.getBinding(effectiveAction) ?: baseBinding
        if (dispatched && outcomeFrameFresh &&
            updatedBinding.trials >= adaptThresholdTrials &&
            updatedBinding.observedEffectScore < adaptMinEffectScore &&
            preliminary.detectedControls.isNotEmpty()
        ) {
            val wantedLabel = if (isMoveZoneAction(effectiveAction)) "joystick_or_move" else "action_button"
            val zoneCandidates = preliminary.detectedControls.filter { it.label == wantedLabel }
            if (zoneCandidates.isNotEmpty()) {
                val pick = zoneCandidates[adaptiveCandidateCursor % zoneCandidates.size]
                adaptiveCandidateCursor++
                controlTracker.adaptUnresponsiveControl(effectiveAction, pick.centerX, pick.centerY)
                adapted = controlTracker.getBinding(effectiveAction)
                totalAdaptations++
            }
        }

        if (outcomeFrameFresh) {
            if (consecutiveStuckCount >= 4 && dispatched && effectiveAction in setOf(
                    ActionType.MOVE_WEST, ActionType.MOVE_EAST, ActionType.MOVE_NORTH
                )
            ) {
                // Reward only a measured reduction in the forward obstruction field.
                // Camera pans and unrelated animation can change the RGB signature,
                // but cannot by themselves teach this recovery-direction preference.
                val recoveryReward = recoveryProgressReward(
                    preliminary.frontObstacleDensity,
                    afterPreliminary.frontObstacleDensity
                )
                if (recoveryReward != null) {
                    learnedSkillLibrary.recordRecoveryOutcome(
                        gameId = gameId,
                        signature = beforeSignature,
                        action = effectiveAction,
                        reward = recoveryReward.toDouble()
                    )
                }
            }
            if (stateChanged) {
                consecutiveStuckCount = 0
            } else if (dispatched && effectiveAction != ActionType.IDLE) {
                consecutiveStuckCount++
            }
            prevFrameTimestampMs = tsAfter
            recentVisualDeltaAvg = recentVisualDeltaAvg * 0.8f + visualDelta * 0.2f
        }

        val afterTelemetry = buildVisualTelemetry(
            afterPreliminary,
            consecutiveStuckCount,
            controlTracker.overallResponsiveness()
        )
        val obsAfter = afterPreliminary.observation.copy(telemetry = afterTelemetry)

        // Track stable RGB structural state novelty (only reward genuinely new screens after real motion)
        val sig = computeVisualSignature(obsAfter.visualGrid)
        val isNovel = outcomeFrameFresh && visualDelta > 0.020f && visitedSignatures.add(sig)
        val noveltyScore = if (isNovel) 1.0f else 0.0f

        // Only let a candidate HUD bar influence reward when its visual confidence is
        // sufficient; ambiguous colored scenery must not be learned as player health.
        val measuredHp = afterPreliminary.estimatedHealthBarRatio
        val hpNow = if (afterPreliminary.healthBarConfidence >= 0.45f) {
            measuredHp
        } else {
            prevHealthRatio ?: measuredHp
        }
        val hpPrev = prevHealthRatio ?: hpNow
        if (afterPreliminary.healthBarConfidence >= 0.45f) prevHealthRatio = hpNow
        val hpDelta = if (afterPreliminary.healthBarConfidence >= 0.45f) hpNow - hpPrev else 0f

        // Honest, strictly visual progress reward (never rewards merely dispatching a touch)
        var extReward = 0f
        if (outcomeFrameFresh) {
            if (stateChanged) extReward += (visualDelta * 2.5f).coerceAtMost(0.45f)
            if (isNovel) extReward += 0.35f
            if (hpDelta > 0.05f) extReward += hpDelta * 1.5f
            if (hpDelta < -0.05f) extReward += hpDelta * 2.0f
            if (consecutiveStuckCount >= 2) extReward -= (0.12f + 0.03f * (consecutiveStuckCount - 2).coerceAtMost(5))
            if (dispatched && !stateChanged) extReward -= 0.03f
        }

        // Curiosity belongs only to the sampled policy action when that exact action
        // was actually dispatched. Never credit a learned-skill or climb override.
        val intrinsic = if (
            outcomeFrameFresh && dispatched && learnedStep == null &&
            !climbAssistTriggered && effectiveAction == policy.action
        ) {
            network.computeIntrinsicReward(
                latent = policy.latent,
                actionIndex = policy.actionIndex,
                nextObs = obsAfter,
                curiosityScale = curiosityScale
            )
        } else 0f

        if (outcomeFrameFresh && dispatched) {
            if (learnedStep == null) {
                learnedSkillLibrary.observe(
                    gameId = gameId,
                    stateSignature = beforeSignature,
                    action = effectiveAction,
                    continuousAction = effectiveContinuousAction,
                    measuredOutcome = (extReward + intrinsic).toDouble(),
                    stateChanged = stateChanged,
                    nextStateSignature = computeVisualSignature(obsAfter.visualGrid)
                )
            } else {
                learnedSkillLibrary.recordReplayOutcome(
                    gameId = gameId,
                    // Replay outcomes use the measured environmental reward only;
                    // policy curiosity is not evidence for a different learned action.
                    measuredOutcome = extReward.toDouble(),
                    nextStateSignature = computeVisualSignature(obsAfter.visualGrid)
                )
            }
            // Do not pair an overridden action with the sampled policy's log probability.
            if (trainWhilePlaying && learnedStep == null && !climbAssistTriggered && effectiveAction == policy.action) {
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
                        hiddenIn = curHidden,
                        behaviorProbs = policy.probs.copyOf(),
                        policyTemperature = policy.temperature,
                        continuousControlActive = isMoveZoneAction(effectiveAction) ||
                            effectiveAction in setOf(
                                ActionType.CAM_LEFT, ActionType.CAM_RIGHT,
                                ActionType.CAM_UP, ActionType.CAM_DOWN
                            )
                    )
                )
            }
        }
        hiddenState = policy.hiddenOut
        totalTicks++

        var trainedNow = false
        var loss = 0.0
        var wDelta = 0.0
        var eventType = LearningEventType.EXPERIENCE_STORAGE

        if (trajectoryBuffer.size >= batchTrainSize && trainWhilePlaying) {
            val res = network.trainOnTrajectory(trajectoryBuffer.toList())
            trainedNow = true
            loss = res.totalLoss
            wDelta = res.weightL2Delta
            eventType = LearningEventType.WEIGHT_TRAINING
            totalOnlineTrainBatches++
            trajectoryBuffer.clear()
        }

        return RealGameStepResult(
            gameId = gameId,
            action = effectiveAction,
            policyAction = policy.action,
            policyActionExecuted = learnedStep == null && effectiveAction == policy.action && !climbAssistTriggered,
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
            frame = measuredFrame,
            analysis = afterPreliminary,
            trainedNow = trainedNow,
            trainLoss = loss,
            weightL2Delta = wDelta,
            learningType = eventType,
            outcomeMeasured = outcomeFrameFresh,
            climbAssistTriggered = climbAssistTriggered,
            frameAgeMs = frameAgeMs,
            stateSignature = computeVisualSignature(obsAfter.visualGrid)
        )
    }

    /**
     * Flushes any buffered transitions into a real weight update if training is enabled.
     */
    fun flushTrainingBatch(network: AmgaiNetwork, trainEnabled: Boolean): Triple<Boolean, Double, Double> {
        if (trajectoryBuffer.isEmpty()) return Triple(false, 0.0, 0.0)
        if (!trainEnabled) {
            trajectoryBuffer.clear()
            return Triple(false, 0.0, 0.0)
        }
        // Keep the transitions available if validation/training throws; only commit
        // their removal after the optimizer step has completed successfully.
        val batch = trajectoryBuffer.toList()
        val res = network.trainOnTrajectory(batch)
        trajectoryBuffer.clear()
        totalOnlineTrainBatches++
        return Triple(true, res.totalLoss, res.weightL2Delta)
    }

    private fun isMoveZoneAction(action: ActionType): Boolean = action in setOf(
        ActionType.MOVE_NORTH, ActionType.MOVE_SOUTH, ActionType.MOVE_WEST, ActionType.MOVE_EAST,
        ActionType.CLIMB_VAULT, ActionType.EXPLORE_BURST
    )

    private fun modulateBinding(
        base: ControlBinding,
        continuousAction: FloatArray,
        boostClimbHold: Boolean = false
    ): ControlBinding {
        val isMove = isMoveZoneAction(base.action)
        val isCam = base.action in setOf(
            ActionType.CAM_LEFT, ActionType.CAM_RIGHT, ActionType.CAM_UP, ActionType.CAM_DOWN
        )
        var out = base
        if (boostClimbHold && isMove) {
            out = out.copy(
                swipeDx = base.swipeDx,
                swipeDy = if (base.swipeDy < -0.10f) base.swipeDy else -0.13f,
                holdMs = maxOf(base.holdMs, 420L)
            )
        }
        if (!isMove && !isCam) return out
        val cx = continuousAction.getOrElse(0) { 0f }
        val cy = continuousAction.getOrElse(1) { 0f }
        val mag = hypot(cx.toDouble(), cy.toDouble()).toFloat()
        if (mag < 0.05f) return out
        val scale = if (isMove) 0.028f else 0.035f
        val newDx = (out.swipeDx + cx * scale).coerceIn(-0.24f, 0.24f)
        val newDy = (out.swipeDy + cy * scale).coerceIn(-0.24f, 0.24f)
        return out.copy(swipeDx = newDx, swipeDy = newDy)
    }

    /** Compatibility signature used to retrieve skills persisted before perceptual hashing. */
    private fun computeLegacyVisualSignature(visualGrid: FloatArray): Long {
        val rgbSize = (visualGrid.size / 2).coerceAtLeast(1)
        var hash = 1125899906842597L
        val step = (rgbSize / 48).coerceAtLeast(1)
        var i = 0
        while (i < rgbSize) {
            val q = (visualGrid[i] * 5f).toInt().coerceIn(0, 5)
            hash = 31L * hash + q
            i += step
        }
        return hash
    }

    private fun computeVisualSignature(visualGrid: FloatArray): Long {
        // 64-bit difference hash over the stable visual plane. Adjacent comparisons
        // are less sensitive to uniform brightness shifts than a raw-value hash.
        // The motion channel is excluded to avoid treating animation as a new scene.
        val stableSize = (visualGrid.size / 2).coerceAtLeast(1)
        val samples = FloatArray(65) { index ->
            val position = if (stableSize <= 1) 0 else
                ((index.toLong() * (stableSize - 1)) / 64L).toInt()
            visualGrid.getOrElse(position) { 0f }.takeIf { it.isFinite() } ?: 0f
        }
        var signature = 0L
        for (index in 0 until 64) {
            if (samples[index] >= samples[index + 1]) {
                signature = signature or (1L shl index)
            }
        }
        return signature
    }

    private fun defaultBindingForAction(action: ActionType): ControlBinding {
        fallbackControls[action]?.let { return it }
        return ControlBinding(action = action, normX = 0.50f, normY = 0.50f)
    }
}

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
/** A fresh frame is an action outcome only when the requested gesture was dispatched. */
internal fun hasMeasuredActionOutcome(dispatched: Boolean, frameAdvanced: Boolean): Boolean =
    dispatched && frameAdvanced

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

/**
 * Confirms a newly reached visual state across consecutive fresh observations before
 * granting novelty credit. A single changed frame can be an animation or camera effect;
 * a repeated coarse signature is stronger evidence that the scene actually settled.
 */
internal class NoveltyConfirmationTracker(
    private val requiredObservations: Int = 2,
    private val minimumInitialVisualDelta: Float = 0.020f
) {
    private var candidateSignature: Long? = null
    private var candidateObservations = 0

    init {
        require(requiredObservations >= 2) { "Novelty confirmation requires at least two observations." }
        require(minimumInitialVisualDelta.isFinite() && minimumInitialVisualDelta >= 0f) {
            "Minimum novelty visual delta must be finite and non-negative."
        }
    }

    @Synchronized
    fun reset() {
        candidateSignature = null
        candidateObservations = 0
    }

    @Synchronized
    fun observe(
        signature: Long,
        frameFresh: Boolean,
        visualDelta: Float,
        alreadyVisited: Boolean
    ): Boolean {
        if (!frameFresh || alreadyVisited) {
            reset()
            return false
        }

        if (candidateSignature == signature) {
            candidateObservations++
        } else {
            if (!visualDelta.isFinite() || visualDelta <= minimumInitialVisualDelta) {
                reset()
                return false
            }
            candidateSignature = signature
            candidateObservations = 1
        }

        if (candidateObservations < requiredObservations) return false
        reset()
        return true
    }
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
        .maxByOrNull {
            val area = (it.box.w * it.box.h).coerceAtLeast(0f)
            val approach = ((area - 0.0025f) / 0.0155f).coerceIn(0f, 1f)
            // Select by corroborated evidence first, while allowing proximity to
            // break ties. A large color-like false positive must not eclipse a
            // smaller, persistent and independently moving hostile track.
            combatEvidenceStrength(it) * (0.35f + 0.65f * approach)
        }
        ?: return bias

    val area = (target.box.w * target.box.h).coerceAtLeast(0f)
    // Begin shifting from approach to engagement while the target is still
    // comfortably visible; the previous 0.036 area ceiling delayed attack
    // preference until the target occupied an unusually large screen region.
    // This remains a soft preference scaled by independent hostile evidence.
    val approach = ((area - 0.0025f) / 0.0155f).coerceIn(0f, 1f)
    val evidenceStrength = combatEvidenceStrength(target)
    val horizontalOffset = target.box.centerX - 0.5f
    val verticalOffset = target.box.centerY - 0.5f

    // A stationary color proposal is not combat evidence, but its location can
    // still inform gentle approach/exploration instead of leaving movement neutral.
    // A stationary proposal may guide approach only when confidence and
    // persistence independently support it; weak color-like blobs stay neutral.
    val stationaryApproach = if (
        target.motionEvidence <= 0 && evidenceStrength >= 0.40f
    ) 0.10f else 0f
    bias[ActionType.MOVE_NORTH.index] += 0.42f * (1f - approach) + stationaryApproach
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
    // A persistent red effect can look like a hostile even when the scene is empty.
    // Require at least one independently observed target-motion step before adding
    // combat preference. This is a soft bias only: the neural policy still retains
    // every action and may learn other valid evidence for stationary encounters.
    val combatMotionConfidence = (target.motionEvidence / 2f).coerceIn(0f, 1f)
    // Prefer centering the target before committing to attacks. A large target
    // near the screen edge may still be poorly aligned with the character's aim.
    val horizontalAlignment = (1f - (kotlin.math.abs(horizontalOffset) / 0.30f))
        .coerceIn(0f, 1f)
    val verticalAlignment = (1f - (kotlin.math.abs(verticalOffset) / 0.34f))
        .coerceIn(0f, 1f)
    // Keep alignment as a modest modifier rather than letting an off-center
    // distant target lose all attack preference before the policy can correct aim.
    val aimAlignment = (0.80f + 0.20f * horizontalAlignment * verticalAlignment)
    val attackEvidence = evidenceStrength * combatMotionConfidence * aimAlignment
    // Small targets are still being approached; attack preference is strongest
    // while a corroborated target remains at range and tapers as it fills the view.
    val engagementReadiness = approach
    bias[ActionType.ATTACK_NORMAL.index] += (0.08f + 0.62f * engagementReadiness) * attackEvidence
    bias[ActionType.ATTACK_SKILL.index] += (0.03f + 0.28f * engagementReadiness) * attackEvidence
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
        !analysis.cameraMotionLikely &&
            it.ageFrames >= 2 &&
            it.missedFrames == 0 &&
            it.box.confidence >= 0.54f &&
            it.motionEvidence > 0 &&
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
    // A confirmed completed counter means this objective stage has ended.
    // Do not let stale "defeat" text keep softening combat discouragement after
    // the HUD has confirmed completion; fresh tracked-hostile evidence still wins.
    val objectiveProgressComplete = gameplayGuidance.objectiveProgress?.isComplete == true
    val objectiveSuggestsCombat =
        !objectiveProgressComplete &&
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

    // In a visually open scene, repeated jumping/climbing is usually unproductive.
    // Keep both actions available to the actor, but require stronger contextual evidence
    // before they become preferred over deliberate movement and camera exploration.
    val hasTraversalObstacle = analysis.frontObstacleDensity >= 0.16f
    if (!trackedHostile && !hasTraversalObstacle) {
        bias[ActionType.JUMP.index] -= 0.30f
        bias[ActionType.CLIMB_VAULT.index] -= 0.22f
    }

    // Soft preferences only: the policy retains every action and can discover
    // different responses from visual input and its own learned experience.
    for (index in bias.indices) {
        bias[index] += gameplayGuidance.actionBias.getOrElse(index) { 0f }
    }
    return bias
}

/**
 * Applies a temporary soft penalty to the same action when repeated measured attempts
 * produced no visible progress. This encourages policy exploration without masking
 * the action or imposing a fixed action sequence.
 */
internal fun discourageRepeatedUnproductiveAction(
    base: FloatArray,
    action: ActionType?,
    noProgressCount: Int
): FloatArray {
    val result = FloatArray(ActionType.COUNT) { index ->
        base.getOrNull(index)?.takeIf { it.isFinite() } ?: 0f
    }
    if (action != null && action != ActionType.IDLE && noProgressCount > 0) {
        val penalty = 0.35f * noProgressCount.coerceAtMost(4)
        result[action.index] -= penalty
    }
    return result
}

/**
 * Adds learned-skill and recovery hints as finite logit preferences. No action is
 * masked or forced: the actor samples from the complete action distribution.
 */
internal fun policyActionBiasWithSuggestions(
    base: FloatArray,
    learnedSkillAction: ActionType?,
    recoveryAction: ActionType?
): FloatArray {
    val result = FloatArray(ActionType.COUNT) { index ->
        base.getOrNull(index)?.takeIf { it.isFinite() } ?: 0f
    }
    learnedSkillAction?.takeIf { it != ActionType.IDLE }?.let {
        result[it.index] += 0.45f
    }
    recoveryAction?.takeIf { it != ActionType.IDLE }?.let {
        result[it.index] += 0.55f
    }
    return result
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
/**
 * Pure description of the secondary camera stroke that can accompany a movement gesture.
 * Both strokes are added to one Android GestureDescription with the same start offset.
 */
internal data class ConcurrentCameraStrokePlan(
    val action: ActionType,
    val startTimeMs: Long,
    val durationMs: Long,
    val swipeDx: Float,
    val swipeDy: Float
)

internal fun concurrentCameraAction(
    movementAction: Boolean,
    cameraX: Float,
    cameraY: Float
): ActionType? {
    if (!movementAction || !cameraX.isFinite() || !cameraY.isFinite() ||
        kotlin.math.abs(cameraX) + kotlin.math.abs(cameraY) <= 0.20f
    ) return null
    return if (kotlin.math.abs(cameraX) >= kotlin.math.abs(cameraY)) {
        if (cameraX < 0f) ActionType.CAM_LEFT else ActionType.CAM_RIGHT
    } else {
        if (cameraY < 0f) ActionType.CAM_UP else ActionType.CAM_DOWN
    }
}

internal fun buildConcurrentCameraStrokePlan(
    action: ActionType,
    cameraX: Float,
    cameraY: Float,
    binding: ControlBinding
): ConcurrentCameraStrokePlan? {
    if (action !in setOf(ActionType.CAM_LEFT, ActionType.CAM_RIGHT, ActionType.CAM_UP, ActionType.CAM_DOWN) ||
        !cameraX.isFinite() || !cameraY.isFinite() ||
        !binding.normX.isFinite() || !binding.normY.isFinite() ||
        !binding.swipeDx.isFinite() || !binding.swipeDy.isFinite()
    ) return null
    return ConcurrentCameraStrokePlan(
        action = action,
        startTimeMs = 0L,
        durationMs = binding.holdMs.coerceIn(40L, 650L),
        swipeDx = (binding.swipeDx + cameraX.coerceIn(-1f, 1f) * 0.10f).coerceIn(-0.24f, 0.24f),
        swipeDy = (binding.swipeDy + cameraY.coerceIn(-1f, 1f) * 0.10f).coerceIn(-0.24f, 0.24f)
    )
}

interface RealGameActionDispatcher {
    fun isReady(): Boolean
    fun activePackageName(): String?
    /** True only when the foreground package belongs to the selected game profile. */
    fun isTargetGameForeground(): Boolean = true
    fun isBusy(): Boolean = false
    /** True only after Android reports completion of the most recently accepted gesture. */
    fun isLastDispatchCompleted(): Boolean = true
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
    private var lastUnproductiveAction: ActionType? = null
    private var sameActionNoProgressCount: Int = 0
    private var recentVisualDeltaAvg: Float = 0f
    private var adaptiveCandidateCursor: Int = 0

    private val trajectoryBuffer = mutableListOf<Transition>()
    private val visitedSignatures = LinkedHashSet<Long>()
    private val noveltyConfirmationTracker = NoveltyConfirmationTracker()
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
        check(trajectoryBuffer.isEmpty()) {
            "Cannot reset the game controller while untrained transitions are pending; flush them first."
        }
        sceneAnalyzer.reset()
        hiddenState = network.newHiddenState()
        prevHealthRatio = null
        prevFrameTimestampMs = -1L
        consecutiveStuckCount = 0
        lastUnproductiveAction = null
        sameActionNoProgressCount = 0
        recentVisualDeltaAvg = 0f
        noveltyConfirmationTracker.reset()
        trajectoryBuffer.clear()
        if (!preserveDiscoveredStates) {
            visitedSignatures.clear()
        }
    }

    /** Returns a detached snapshot for crash-safe persistence by the runtime. */
    fun exportPendingTransitions(): List<Transition> = trajectoryBuffer.map { transition ->
        transition.copy(
            obs = transition.obs.copy(
                visualGrid = transition.obs.visualGrid.copyOf(),
                telemetry = transition.obs.telemetry.copyOf()
            ),
            continuousAction = transition.continuousAction.copyOf(),
            nextObs = transition.nextObs.copy(
                visualGrid = transition.nextObs.visualGrid.copyOf(),
                telemetry = transition.nextObs.telemetry.copyOf()
            ),
            hiddenIn = transition.hiddenIn.copyOf(),
            behaviorProbs = transition.behaviorProbs.copyOf()
        )
    }

    /**
     * Restores a previously persisted policy batch before gameplay resumes.
     * The caller must validate dimensions against the active network configuration.
     */
    fun restorePendingTransitions(transitions: Collection<Transition>, network: AmgaiNetwork) {
        check(trajectoryBuffer.isEmpty()) {
            "Cannot restore pending transitions into a non-empty controller buffer."
        }
        require(transitions.size <= batchTrainSize) {
            "Persisted pending trajectory must be smaller than the configured training batch."
        }
        transitions.forEachIndexed { index, transition ->
            require(transition.actionIndex in 0 until network.config.actionCount) {
                "Persisted transition $index has an invalid action index."
            }
            require(transition.obs.visualGrid.size == network.config.visualInputSize &&
                transition.nextObs.visualGrid.size == network.config.visualInputSize &&
                transition.obs.telemetry.size == network.config.telemetryDim &&
                transition.nextObs.telemetry.size == network.config.telemetryDim &&
                transition.hiddenIn.size == network.config.hiddenDim &&
                transition.continuousAction.size == network.config.continuousActionDim) {
                "Persisted transition $index does not match the active network dimensions."
            }
            require(
                transition.obs.visualGrid.all { it.isFinite() } &&
                transition.obs.telemetry.all { it.isFinite() } &&
                transition.nextObs.visualGrid.all { it.isFinite() } &&
                transition.nextObs.telemetry.all { it.isFinite() } &&
                transition.hiddenIn.all { it.isFinite() } &&
                transition.continuousAction.all { it.isFinite() } &&
                transition.behaviorProbs.all { it.isFinite() } &&
                transition.logProb.isFinite() && transition.value.isFinite() &&
                transition.extrinsicReward.isFinite() && transition.intrinsicReward.isFinite() &&
                transition.policyTemperature.isFinite() && transition.policyTemperature > 0f
            ) { "Persisted transition $index contains invalid numeric values." }
        }
        trajectoryBuffer.addAll(transitions)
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
        gameplayGuidance: GameplayGuidance = GameplayGuidance(),
        onPendingTransitionsChanged: ((Long, List<Transition>) -> Unit)? = null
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
        if (!dispatcher.isTargetGameForeground()) {
            return RealGameStepResult(
                gameId = gameId,
                action = ActionType.IDLE,
                binding = ControlBinding(ActionType.IDLE, 0.5f, 0.5f),
                dispatched = false,
                skippedReason = "موقوف مؤقتاً لأن التطبيق الظاهر لا يطابق ملف اللعبة المحدد",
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
        val beforeSignature = sceneAnalyzer.visualStateSignature(obsBefore.visualGrid)
        var learnedStep = learnedSkillLibrary.nextStep(
            gameId,
            beforeSignature,
            legacyStateSignature = computeLegacyVisualSignature(obsBefore.visualGrid)
        )
        // A stale replay is released on a sustained stall. Otherwise its next action
        // becomes a soft policy preference; the neural policy still makes the decision.
        if (learnedStep != null && consecutiveStuckCount >= 4) {
            learnedSkillLibrary.abandonReplay(gameId)
            learnedStep = null
        }

        // Recovery and climbing are also suggestions to the actor, never hard action
        // substitutions. The game performs its native climb when forward movement meets
        // a wall; this layer only prefers that movement when visual evidence supports it.
        val blockedFront = preliminary.frontObstacleDensity > 0.34f
        val recoverySuggestion = if (!enableClimbAssist) {
            null
        } else if (blockedFront && consecutiveStuckCount >= 2) {
            ActionType.MOVE_NORTH
        } else if (lastUnproductiveAction == ActionType.MOVE_NORTH && consecutiveStuckCount >= 3) {
            // Repeated forward input with no measured progress is itself evidence of
            // a possible wall/climbable obstacle, even when pixel obstacle density is weak.
            // Keep forward pressure available so the game's native climbing can engage.
            ActionType.MOVE_NORTH
        } else if (consecutiveStuckCount >= 4) {
            if (consecutiveStuckCount % 4 == 3) ActionType.CAM_RIGHT
            else learnedSkillLibrary.chooseRecoveryDirection(gameId, beforeSignature, consecutiveStuckCount)
        } else {
            null
        }
        val contextualBias = contextualGameplayBias(preliminary, gameplayGuidance)
        val baseActionBias = FloatArray(ActionType.COUNT) { index ->
            (actionBias?.getOrNull(index) ?: 0f) + contextualBias[index]
        }
        val combinedActionBias = policyActionBiasWithSuggestions(
            base = baseActionBias,
            learnedSkillAction = learnedStep?.action,
            recoveryAction = recoverySuggestion
        )
        val progressAwareBias = discourageRepeatedUnproductiveAction(
            combinedActionBias,
            lastUnproductiveAction,
            sameActionNoProgressCount
        )
        val policy = network.act(
            obs = obsBefore,
            hiddenIn = curHidden,
            actionRng = rng,
            deterministic = false,
            temperature = if (trainWhilePlaying) 1.0f else 0.75f,
            actionBias = progressAwareBias
        )

        var effectiveAction = policy.action
        // A learned route is reusable evidence, not an instruction. Credit its replay
        // only when the policy independently selects the suggested action.
        if (learnedStep != null && learnedStep.action != effectiveAction) {
            learnedSkillLibrary.cancelPendingStep(gameId)
            learnedStep = null
        }
        // Continuous control remains the actor's output as well; a replay cannot replace
        // the network's camera/movement parameters.
        val effectiveContinuousAction = policy.continuousAction
        val climbAssistTriggered = recoverySuggestion == effectiveAction &&
            effectiveAction == ActionType.MOVE_NORTH
        if (climbAssistTriggered) totalClimbAssists++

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
        val gestureCompleted = !dispatched || dispatcher.isLastDispatchCompleted()
        val outcomeFrameFresh = frameAfter != null && tsAfter > tsBefore && gestureCompleted
        val actionOutcomeMeasured = hasMeasuredActionOutcome(dispatched, outcomeFrameFresh)

        // If we dispatched a real gesture but no new frame arrived afterward, do NOT fabricate
        // rewards, penalize button calibration, or train on an unmeasured stale outcome.
        if (dispatched && !outcomeFrameFresh) {
            // A stale/missing frame is a technical interruption, not negative game evidence.
            if (learnedStep != null) learnedSkillLibrary.abandonReplay(gameId)
            totalStaleOutcomesSkipped++
            return RealGameStepResult(
                gameId = gameId,
                action = effectiveAction,
                policyAction = policy.action,
                policyActionExecuted = false,
                binding = modulatedBinding,
                dispatched = true,
                skippedReason = if (!gestureCompleted) {
                    "لم يؤكد Android اكتمال الإيماءة — لم تُحتسب مكافأة أو معايرة"
                } else {
                    "لم يصل إطار جديد بعد الإجراء — لم تُحتسب مكافأة أو معايرة"
                },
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
                lastUnproductiveAction = null
                sameActionNoProgressCount = 0
            } else if (dispatched && effectiveAction != ActionType.IDLE) {
                consecutiveStuckCount++
                if (lastUnproductiveAction == effectiveAction) {
                    sameActionNoProgressCount = (sameActionNoProgressCount + 1).coerceAtMost(4)
                } else {
                    lastUnproductiveAction = effectiveAction
                    sameActionNoProgressCount = 1
                }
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
        val sig = sceneAnalyzer.visualStateSignature(obsAfter.visualGrid)
        val isNovel = noveltyConfirmationTracker.observe(
            signature = sig,
            frameFresh = outcomeFrameFresh,
            visualDelta = visualDelta,
            alreadyVisited = sig in visitedSignatures
        )
        if (isNovel) visitedSignatures.add(sig)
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
        if (actionOutcomeMeasured) {
            if (stateChanged) extReward += (visualDelta * 2.5f).coerceAtMost(0.45f)
            if (isNovel) extReward += 0.35f
            if (hpDelta > 0.05f) extReward += hpDelta * 1.5f
            if (hpDelta < -0.05f) extReward += hpDelta * 2.0f
            if (consecutiveStuckCount >= 2) extReward -= (0.12f + 0.03f * (consecutiveStuckCount - 2).coerceAtMost(5))
            if (dispatched && !stateChanged) extReward -= 0.03f
        }

        // The policy remains the action source even when a learned skill or recovery
        // hint influenced its logits, so measured curiosity belongs to this policy action.
        val intrinsic = if (
            outcomeFrameFresh && dispatched && effectiveAction == policy.action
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
                    nextStateSignature = sceneAnalyzer.visualStateSignature(obsAfter.visualGrid)
                )
            } else {
                learnedSkillLibrary.recordReplayOutcome(
                    gameId = gameId,
                    // Replay outcomes use the measured environmental reward only;
                    // policy curiosity is not evidence for a different learned action.
                    measuredOutcome = extReward.toDouble(),
                    nextStateSignature = sceneAnalyzer.visualStateSignature(obsAfter.visualGrid)
                )
            }
            // Suggestions only alter logits; the dispatched action is still the sampled
            // policy action, so its own log probability remains valid for actor-critic training.
            if (trainWhilePlaying && effectiveAction == policy.action) {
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
                // Persist the complete batch before a threshold-triggered optimizer update.
                onPendingTransitionsChanged?.invoke(network.totalTrainSteps, exportPendingTransitions())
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
            policyActionExecuted = actionOutcomeMeasured && effectiveAction == policy.action,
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
            outcomeMeasured = actionOutcomeMeasured,
            climbAssistTriggered = climbAssistTriggered,
            frameAgeMs = frameAgeMs,
            stateSignature = sceneAnalyzer.visualStateSignature(obsAfter.visualGrid)
        )
    }

    /**
     * Flushes any buffered transitions into a real weight update if training is enabled.
     */
    fun flushTrainingBatch(network: AmgaiNetwork, trainEnabled: Boolean): Triple<Boolean, Double, Double> {
        if (trajectoryBuffer.isEmpty()) return Triple(false, 0.0, 0.0)
        if (!trainEnabled) {
            // Keep measured transitions in memory until training is re-enabled.
            // Clearing here silently discards valid policy experience.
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

    private fun defaultBindingForAction(action: ActionType): ControlBinding {
        fallbackControls[action]?.let { return it }
        return ControlBinding(action = action, normX = 0.50f, normY = 0.50f)
    }
}

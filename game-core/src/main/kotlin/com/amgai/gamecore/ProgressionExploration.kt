package com.amgai.gamecore

import com.amgai.aicore.ActionType
import java.util.Locale

/**
 * Flexible objective categories inferred from repeated on-screen text.
 * These are hints for the learned policy, never a fixed route or action mask.
 */
enum class QuestObjectiveKind {
    NAVIGATE, DEFEAT, INTERACT, COLLECT, INVESTIGATE, UNLOCK, PREREQUISITE, EXPLORE
}

/**
 * Keep a previously selected visual track while it remains in the best semantic
 * tier and is not materially worse aligned than the nearest candidate. This
 * prevents target identity from oscillating between adjacent detections.
 */
internal fun chooseStableTarget(
    candidates: List<EntityTrack>,
    previousTargetId: Long?,
    preferenceRank: (EntityTrack) -> Int,
    centerDistance: (EntityTrack) -> Float,
    hysteresis: Float = 0.10f
): EntityTrack? {
    val best = candidates.minWithOrNull(
        compareBy<EntityTrack> { preferenceRank(it) }.thenBy { centerDistance(it) }
    ) ?: return null
    val previous = candidates.firstOrNull { it.id == previousTargetId } ?: return best
    if (preferenceRank(previous) != preferenceRank(best)) return best
    val bestDistance = centerDistance(best)
    val previousDistance = centerDistance(previous)
    return if (
        bestDistance.isFinite() && previousDistance.isFinite() &&
        previousDistance <= bestDistance + hysteresis.coerceAtLeast(0f)
    ) previous else best
}

/**
 * Target apparent size normalized by the median size of stable scene landmarks.
 * This ratio cancels much of the apparent scale change caused by camera zoom.
 * At least two landmarks are required; otherwise distance progress is unknown.
 */
internal fun normalizedApparentTargetScale(
    targetArea: Float,
    referenceAreas: List<Float>
): Float? {
    if (!targetArea.isFinite() || targetArea <= 0f) return null
    val validReferences = referenceAreas.filter { it.isFinite() && it > 0f }.sorted()
    if (validReferences.size < 2) return null
    val middle = validReferences.size / 2
    val median = if (validReferences.size % 2 == 0) {
        (validReferences[middle - 1] + validReferences[middle]) * 0.5f
    } else validReferences[middle]
    if (!median.isFinite() || median <= 0f) return null
    return (targetArea / median).takeIf { it.isFinite() && it > 0f }
}

/**
 * Softly scales forward movement as measured approach progress increases.
 * It never disables movement: the learned policy remains free to continue,
 * pause, or discover a different response from its own observations.
 */
internal fun approachMovementPreference(
    approachTrend: Float,
    apparentArea: Float,
    readyArea: Float
): Float {
    val trend = if (approachTrend.isFinite()) approachTrend.coerceIn(0f, 0.5f) else 0f
    val area = if (apparentArea.isFinite()) apparentArea.coerceAtLeast(0f) else 0f
    val ready = if (readyArea.isFinite()) readyArea.coerceAtLeast(0f) else 0f
    val progressScale = 1f - (trend / 0.5f)
    val rangeScale = if (ready <= 0f) 1f else (1f - area / ready).coerceIn(0f, 1f)
    return (0.06f + 0.22f * progressScale * rangeScale).coerceIn(0.06f, 0.28f)
}

/**
 * Lateral movement preference for bringing an off-center target toward the
 * useful view area. It fades near the target to avoid circling at close range.
 */
internal fun stalledApproachPreference(stallFrames: Int): Float {
    if (stallFrames < 3) return 0f
    return (0.04f + (stallFrames - 3).coerceAtMost(4) * 0.02f).coerceAtMost(0.12f)
}

internal fun lateralAlignmentPreference(
    horizontalOffset: Float,
    apparentArea: Float,
    nearArea: Float
): Float {
    if (!horizontalOffset.isFinite()) return 0f
    val offsetStrength = ((kotlin.math.abs(horizontalOffset) - 0.08f) / 0.32f)
        .coerceIn(0f, 1f)
    val area = apparentArea.takeIf { it.isFinite() }?.coerceAtLeast(0f) ?: 0f
    val near = nearArea.takeIf { it.isFinite() && it > 0f } ?: return 0f
    val distanceScale = (1f - area / near).coerceIn(0f, 1f)
    return (0.12f * offsetStrength * distanceScale).coerceIn(0f, 0.12f)
}

/** Soft preferences and descriptive state supplied to the gameplay policy. */
data class GameplayGuidance(
    val actionBias: FloatArray = FloatArray(ActionType.COUNT),
    val activeObjective: QuestObjectiveKind? = null,
    val objectiveConfidence: Float = 0f,
    val explorationEnabled: Boolean = true,
    val objectiveProgress: QuestProgressSnapshot? = null
)

/**
 * On-device progression and exploration memory.
 *
 * OCR cues must be observed on two distinct recognition frames before they alter
 * the active objective. World discoveries are visual signatures and coarse landmark
 * labels, not fabricated map coordinates. All policy preferences remain soft.
 */
class ProgressionExplorationCoordinator(
    private val maxRememberedSignatures: Int = 512
) {
    private val seenSignatures = linkedSetOf<Long>()
    private val landmarkMarkers = linkedSetOf<String>()
    private val questMarkers = linkedSetOf<String>()
    private val discoveredResourceMarkers = linkedSetOf<String>()
    private val likelyCollectedResourceMarkers = linkedSetOf<String>()
    private data class RouteKey(val from: Long, val action: ActionType, val to: Long)
    private data class SequenceKey(
        val from: Long, val firstAction: ActionType, val middle: Long,
        val secondAction: ActionType, val to: Long
    )
    private data class RouteEvidence(var samples: Int = 0, var rewardSum: Double = 0.0)
    private data class MeasuredRouteStep(val from: Long, val action: ActionType, val to: Long, val reward: Float)
    private val routeEvidence = linkedMapOf<RouteKey, RouteEvidence>()
    private val sequenceEvidence = linkedMapOf<SequenceKey, RouteEvidence>()
    private var previousMeasuredRouteStep: MeasuredRouteStep? = null
    private val candidateFrames = linkedMapOf<String, Int>()
    private var lastTextFrameTimestamp = Long.MIN_VALUE
    private var lastWorldSignature: Long? = null
    private var repeatedWorldFrames = 0
    private var activeObjective: QuestObjectiveKind? = null
    private var activeObjectiveKey: String? = null
    private val objectiveProgressTracker = QuestProgressTracker()
    private var objectiveProgress: QuestProgressSnapshot? = null
    private var objectiveEpoch = 0
    private var objectiveConfidence = 0f
    private var targetHorizontalOffset: Float? = null
    private var targetVerticalOffset: Float? = null
    private var targetInteractionAligned = false
    private var combatTargetVisible = false
    private var targetApparentArea = 0f
    private var previousTargetId: Long? = null
    private var selectedTargetId: Long? = null
    private var previousTargetArea = 0f
    private var previousTargetResourceMarker: String? = null
    private var previousTargetInteractionAligned = false
    private var pendingResourceInteractionTrackId: Long? = null
    private var pendingResourceInteractionMarker: String? = null
    private var pendingResourceInteractionAge = 0
    private var targetApproachTrend = 0f
    private var targetStallFrames = 0
    private var objectiveStableFrames = 0
    private var activeObjectiveMissingFrames = 0

    @Synchronized
    fun restore(questHistory: Collection<String>, worldHistory: Collection<String>) {
        val questEvents = questHistory.asSequence()
            .filter { it.startsWith(QUEST_PREFIX) }
            .mapNotNull { marker ->
                val value = marker.removePrefix(QUEST_PREFIX)
                val parts = value.split(':')
                when {
                    parts.firstOrNull() == "observed_completion" -> {
                        val epoch = parts.getOrNull(1)?.toIntOrNull() ?: 0
                        Triple(epoch, true, null as QuestObjectiveKind?)
                    }
                    parts.firstOrNull() == "active" -> {
                        val epoch = parts.getOrNull(1)?.toIntOrNull() ?: return@mapNotNull null
                        val kind = parts.lastOrNull()?.let { raw ->
                            runCatching { QuestObjectiveKind.valueOf(raw.uppercase(Locale.ROOT)) }.getOrNull()
                        } ?: return@mapNotNull null
                        Triple(epoch, false, kind)
                    }
                    else -> {
                        // Backward compatibility for older snapshots that stored
                        // only the objective enum name without an epoch.
                        val kind = runCatching {
                            QuestObjectiveKind.valueOf(value.uppercase(Locale.ROOT))
                        }.getOrNull() ?: return@mapNotNull null
                        Triple(0, false, kind)
                    }
                }
            }
            .toList()
        objectiveEpoch = maxOf(objectiveEpoch, questEvents.maxOfOrNull { it.first } ?: 0)
        val latestQuestEvent = questEvents.maxWithOrNull(
            compareBy<Triple<Int, Boolean, QuestObjectiveKind?>> { it.first }
                .thenBy { it.second }
        )
        if (latestQuestEvent != null && !latestQuestEvent.second) {
            activeObjective = latestQuestEvent.third
            activeObjectiveKey = null
            objectiveProgressTracker.reset()
            val restoredProgress = questHistory.asSequence()
                .mapNotNull { marker ->
                    val parts = marker.removePrefix(QUEST_PREFIX).split(':')
                    if (parts.size != 4 || parts[0] != "progress") return@mapNotNull null
                    val epoch = parts[1].toIntOrNull() ?: return@mapNotNull null
                    val current = parts[2].toIntOrNull() ?: return@mapNotNull null
                    val target = parts[3].toIntOrNull() ?: return@mapNotNull null
                    if (epoch != latestQuestEvent.first) return@mapNotNull null
                    runCatching { QuestProgressSnapshot(current, target) }.getOrNull()
                }
                .lastOrNull()
            objectiveProgress = restoredProgress
            objectiveProgressTracker.restore(restoredProgress)
            objectiveConfidence = 0.68f
            objectiveStableFrames = REQUIRED_TEXT_FRAMES
        } else {
            activeObjective = null
            activeObjectiveKey = null
            objectiveProgressTracker.reset()
            objectiveProgress = null
            objectiveConfidence = 0f
            objectiveStableFrames = 0
        }
        questHistory.filter { it.startsWith(QUEST_PREFIX) }.forEach(questMarkers::add)
        worldHistory.filter { it.startsWith(WORLD_PREFIX) }.forEach { marker ->
            landmarkMarkers.add(marker)
            when {
                marker.startsWith(WORLD_PREFIX + "path_edge:") -> restoreRouteEvidence(marker)
                marker.startsWith(WORLD_PREFIX + "path_sequence:") -> restoreSequenceEvidence(marker)
            }
            when {
                marker.startsWith(WORLD_PREFIX + "resource:seen:") ->
                    discoveredResourceMarkers.add(marker)
                marker.startsWith(WORLD_PREFIX + "resource:likely_collected:") -> {
                    likelyCollectedResourceMarkers.add(marker)
                    discoveredResourceMarkers.add(
                        marker.replace(":likely_collected:", ":seen:")
                    )
                }
            }
            if (marker.startsWith(WORLD_PREFIX + "scene:")) {
                // Restored discoveries are historical knowledge, not proof of the
                // player's current location. The live frame must establish the route
                // context before any location-specific preference is applied.
                marker.substringAfterLast(':').toLongOrNull()?.let(seenSignatures::add)
            }
        }
        trimSignatures()
        trimMarkerSets()
    }

    @Synchronized
    fun observe(
        recognizedText: List<RecognizedText>,
        textFrameTimestampMs: Long,
        scene: SceneAnalysis?,
        stateSignature: Long?,
        lastAction: ActionType? = null,
        actionDispatched: Boolean = false,
        outcomeMeasured: Boolean = false,
        stateChanged: Boolean = false,
        routeOutcome: Float = 0f
    ): GameplayGuidance {
        if (textFrameTimestampMs > 0L && textFrameTimestampMs != lastTextFrameTimestamp) {
            lastTextFrameTimestamp = textFrameTimestampMs
            observeTextFrame(recognizedText)
        }
        observeWorld(
            scene, stateSignature, lastAction, actionDispatched, outcomeMeasured,
            stateChanged, routeOutcome
        )
        return guidance()
    }

    @Synchronized
    fun guidance(): GameplayGuidance {
        val bias = FloatArray(ActionType.COUNT)
        applyRememberedRouteBias(bias)
        when (activeObjective) {
            QuestObjectiveKind.NAVIGATE -> {
                bias[ActionType.MOVE_NORTH.index] += 0.18f
                bias[ActionType.EXPLORE_BURST.index] += 0.16f
                bias[ActionType.CAM_UP.index] += 0.04f
            }
            QuestObjectiveKind.DEFEAT -> {
                // The objective guides search and positioning, but never adds an attack
                // preference until a reliable hostile target is actually tracked.
                bias[ActionType.EXPLORE_BURST.index] += 0.10f
                bias[ActionType.MOVE_NORTH.index] += 0.06f
                if (combatTargetVisible && targetApparentArea < COMBAT_APPROACH_AREA) {
                    // Reduce forward pressure as measured approach succeeds, rather
                    // than repeatedly closing distance after the target is near.
                    bias[ActionType.MOVE_NORTH.index] += approachMovementPreference(
                        targetApproachTrend,
                        targetApparentArea,
                        COMBAT_APPROACH_AREA
                    )
                }
            }
            QuestObjectiveKind.INTERACT, QuestObjectiveKind.UNLOCK -> {
                // A prompt alone is not an interaction target. Alignment and range
                // evidence below are required before interaction becomes preferred.
                bias[ActionType.MOVE_NORTH.index] += 0.08f
                bias[ActionType.EXPLORE_BURST.index] += 0.08f
            }
            QuestObjectiveKind.COLLECT -> {
                // Search/move toward a visually tracked collectible first. Interaction
                // is added only below when a reliable target is actually centered.
                bias[ActionType.EXPLORE_BURST.index] += 0.12f
                bias[ActionType.MOVE_NORTH.index] += 0.06f
            }
            QuestObjectiveKind.INVESTIGATE -> {
                bias[ActionType.EXPLORE_BURST.index] += 0.18f
                bias[ActionType.MOVE_NORTH.index] += 0.05f
            }
            QuestObjectiveKind.PREREQUISITE -> {
                // A locked area or rank gate is remembered as a blocker; favor
                // finding an available prerequisite rather than repeating interaction.
                bias[ActionType.EXPLORE_BURST.index] += 0.22f
                bias[ActionType.MOVE_WEST.index] += 0.05f
            }
            QuestObjectiveKind.EXPLORE -> {
                bias[ActionType.EXPLORE_BURST.index] += 0.14f
                bias[ActionType.MOVE_NORTH.index] += 0.05f
            }
            null -> {
                // With no active objective or selected target, explore without
                // repeatedly biasing forward movement as a default response.
                bias[ActionType.EXPLORE_BURST.index] += 0.14f
            }
        }
        targetHorizontalOffset?.let { offset ->
            when {
                offset > 0.12f -> {
                    // Camera alignment and lateral movement work together. Fade
                    // strafing as the target grows near to avoid circling around it.
                    bias[ActionType.CAM_RIGHT.index] += 0.10f
                    bias[ActionType.MOVE_EAST.index] += lateralAlignmentPreference(
                        offset, targetApparentArea, INTERACTION_READY_AREA
                    )
                }
                offset < -0.12f -> {
                    bias[ActionType.CAM_LEFT.index] += 0.10f
                    bias[ActionType.MOVE_WEST.index] += lateralAlignmentPreference(
                        offset, targetApparentArea, INTERACTION_READY_AREA
                    )
                }
                else -> bias[ActionType.MOVE_NORTH.index] += 0.04f
            }
        }
        // Horizontal-only alignment leaves targets above/below the reticle unresolved.
        // Add a small vertical camera preference while preserving the policy's full action set.
        targetVerticalOffset?.let { offset ->
            when {
                offset > 0.12f -> bias[ActionType.CAM_DOWN.index] += 0.08f
                offset < -0.12f -> bias[ActionType.CAM_UP.index] += 0.08f
            }
        }
        val stallPreference = stalledApproachPreference(targetStallFrames)
        if (stallPreference > 0f) {
            // After several stable, fresh observations without scale progress, suggest
            // a different viewing/movement angle. This is a soft nudge, not a route lock.
            val turnLeft = ((lastWorldSignature ?: 0L) and 1L) == 0L
            val lateralAction = if (turnLeft) ActionType.MOVE_WEST else ActionType.MOVE_EAST
            val cameraAction = if (turnLeft) ActionType.CAM_LEFT else ActionType.CAM_RIGHT
            bias[lateralAction.index] += stallPreference
            bias[cameraAction.index] += stallPreference * 0.55f
            bias[ActionType.EXPLORE_BURST.index] += stallPreference * 0.35f
        }
        // Durable scene signatures let exploration distinguish a newly discovered
        // view from repeatedly observing the same place after a restart. On repeated
        // views, softly rotate the search direction instead of replaying the same
        // forward exploration preference indefinitely.
        if ((activeObjective == QuestObjectiveKind.EXPLORE || activeObjective == null) &&
            repeatedWorldFrames >= REVISIT_NUDGE_AFTER_FRAMES
        ) {
            bias[ActionType.EXPLORE_BURST.index] =
                (bias[ActionType.EXPLORE_BURST.index] - REVISIT_EXPLORE_REDUCTION).coerceAtLeast(0f)
            val turnLeft = ((lastWorldSignature ?: 0L) and 1L) == 0L
            if (turnLeft) {
                bias[ActionType.MOVE_WEST.index] += REVISIT_LATERAL_BIAS
                bias[ActionType.CAM_LEFT.index] += REVISIT_CAMERA_BIAS
            } else {
                bias[ActionType.MOVE_EAST.index] += REVISIT_LATERAL_BIAS
                bias[ActionType.CAM_RIGHT.index] += REVISIT_CAMERA_BIAS
            }
        }
        if (targetInteractionAligned) {
            // Apparent target size is a rough visual distance cue. Its change across
            // fresh observations provides feedback about whether the approach is
            // making visual progress, without assuming a particular joystick result.
            if (targetApparentArea >= INTERACTION_READY_AREA) {
                bias[ActionType.INTERACT.index] += 0.30f
            } else {
                val progressBias = when {
                    targetApproachTrend > APPROACH_PROGRESS_EPSILON -> 0.22f
                    targetApproachTrend < -APPROACH_PROGRESS_EPSILON -> 0.10f
                    else -> 0.16f
                }
                bias[ActionType.MOVE_NORTH.index] += progressBias
            }
        }
        return GameplayGuidance(
            actionBias = bias,
            activeObjective = activeObjective,
            objectiveConfidence = objectiveConfidence.coerceIn(0f, 1f),
            explorationEnabled = true,
            objectiveProgress = objectiveProgress
        )
    }

    @Synchronized
    fun drainNewQuestMarkers(): List<String> {
        val result = pendingQuestMarkers.toList()
        pendingQuestMarkers.clear()
        return result
    }

    @Synchronized
    fun drainNewWorldMarkers(): List<String> {
        val result = pendingWorldMarkers.toList()
        pendingWorldMarkers.clear()
        return result
    }

    private val pendingQuestMarkers = linkedSetOf<String>()
    private val pendingWorldMarkers = linkedSetOf<String>()

    private fun observeTextFrame(lines: List<RecognizedText>) {
        // One OCR result may contain duplicate blocks for the same HUD line.
        // Count each objective at most once per distinct recognition frame, and do
        // not let stale evidence from a disappeared prompt accumulate indefinitely.
        val candidates = lines.asSequence()
            .filter { it.confidence >= MIN_TEXT_CONFIDENCE }
            .mapNotNull { line ->
                val normalized = normalizeQuestText(line.text)
                if (normalized.isBlank()) null else objectiveFrom(normalized)?.let { it to normalized }
            }
            .distinctBy { (kind, normalized) -> "${kind}:${normalized}" }
            .toList()
        val observedKeys = candidates.mapTo(linkedSetOf()) { (kind, normalized) ->
            "${kind}:${normalized.take(72)}"
        }
        candidateFrames.keys.retainAll(observedKeys)

        // The objective prompt can disappear when a quest is completed, the HUD
        // changes, or the player enters another screen. Do not keep steering toward
        // an objective that has vanished from several distinct fresh OCR frames.
        if (activeObjective != null &&
            (activeObjectiveKey == null || activeObjectiveKey !in observedKeys)
        ) {
            activeObjectiveMissingFrames++
            if (activeObjectiveMissingFrames >= OBJECTIVE_MISSING_FRAMES_TO_CLEAR) {
                activeObjective = null
                activeObjectiveKey = null
                objectiveProgressTracker.reset()
                objectiveProgress = null
                objectiveConfidence = 0f
                objectiveStableFrames = 0
                activeObjectiveMissingFrames = 0
            }
        } else if (activeObjectiveKey != null) {
            activeObjectiveMissingFrames = 0
        }

        for ((kind, normalized) in candidates) {
            val key = "${kind.name}:${normalized.take(72)}"
            val count = (candidateFrames[key] ?: 0) + 1
            candidateFrames[key] = count
            if (count < REQUIRED_TEXT_FRAMES) continue
            if (activeObjective != kind || activeObjectiveKey != key) {
                objectiveEpoch++
                activeObjective = kind
                activeObjectiveKey = key
                objectiveProgressTracker.reset()
                objectiveProgress = null
                activeObjectiveMissingFrames = 0
                val marker = QUEST_PREFIX + "active:" + objectiveEpoch + ":" + kind.name.lowercase(Locale.ROOT)
                if (questMarkers.add(marker)) pendingQuestMarkers.add(marker)
            }
            objectiveStableFrames = count
            objectiveConfidence = (0.58f + count.coerceAtMost(5) * 0.07f).coerceAtMost(0.93f)
        }

        if (activeObjective != null) {
            val previousProgress = objectiveProgress
            objectiveProgress = objectiveProgressTracker.observe(lines)
            if (objectiveProgress != null && objectiveProgress != previousProgress) {
                val marker = QUEST_PREFIX + "progress:" + objectiveEpoch + ":" +
                    objectiveProgress!!.current + ":" + objectiveProgress!!.target
                if (questMarkers.add(marker)) pendingQuestMarkers.add(marker)
            }
        }

        val completed = lines.any { line ->
            line.confidence >= MIN_TEXT_CONFIDENCE && isCompletionCue(normalizeQuestText(line.text))
        }
        if (completed && activeObjective != null) {
            val marker = QUEST_PREFIX + "observed_completion:" + objectiveEpoch + ":" + activeObjective!!.name.lowercase(Locale.ROOT)
            if (questMarkers.add(marker)) pendingQuestMarkers.add(marker)
            activeObjective = null
            activeObjectiveKey = null
            objectiveProgressTracker.reset()
            objectiveProgress = null
            objectiveConfidence = 0f
            objectiveStableFrames = 0
            activeObjectiveMissingFrames = 0
            candidateFrames.clear()
        }
        while (candidateFrames.size > 32) {
            val oldest = candidateFrames.keys.firstOrNull() ?: break
            candidateFrames.remove(oldest)
        }
        trimMarkerSets()
    }

    private fun observeWorld(
        scene: SceneAnalysis?,
        stateSignature: Long?,
        lastAction: ActionType?,
        actionDispatched: Boolean,
        outcomeMeasured: Boolean,
        stateChanged: Boolean,
        routeOutcome: Float
    ) {
        pendingResourceInteractionAge++
        val routeObservationReliable = scene?.cameraMotionLikely != true
        if (!routeObservationReliable) {
            // A camera shift can change the coarse visual signature without moving
            // the player. Drop the route origin so the next stable frame establishes
            // a fresh baseline instead of learning a false edge across the shift.
            lastWorldSignature = null
            repeatedWorldFrames = 0
        }
        if (stateSignature == null || !routeObservationReliable ||
            !actionDispatched || !outcomeMeasured || lastAction == null
        ) {
            previousMeasuredRouteStep = null
        }
        targetInteractionAligned = false
        combatTargetVisible = false
        targetApparentArea = 0f
        targetApproachTrend *= 0.65f
        if (stateSignature != null && routeObservationReliable) {
            val previous = lastWorldSignature
            val wasKnownScene = stateSignature in seenSignatures
            if (seenSignatures.add(stateSignature)) {
                val marker = WORLD_PREFIX + "scene:" + stateSignature
                if (landmarkMarkers.add(marker)) pendingWorldMarkers.add(marker)
                trimSignatures()
            }
            if (previous == null && wasKnownScene) {
                // A restored landmark is already a revisit even though this process
                // has no previous in-memory frame to compare against.
                repeatedWorldFrames = 1
            }
            if (previous != null && previous != stateSignature) {
                val edge = WORLD_PREFIX + "edge:" + previous + ">" + stateSignature
                if (landmarkMarkers.add(edge)) pendingWorldMarkers.add(edge)
                if (routeObservationReliable && actionDispatched && outcomeMeasured && lastAction != null) {
                    recordRouteEvidence(
                        previous, lastAction, stateSignature,
                        routeOutcome, stateChanged
                    )
                }
                repeatedWorldFrames = 0
            } else if (previous == stateSignature) {
                repeatedWorldFrames = (repeatedWorldFrames + 1).coerceAtMost(MAX_REPEATED_WORLD_FRAMES)
                // A measured action can still teach the policy when the coarse scene
                // signature remains unchanged. Keep this evidence tied to the action
                // actually dispatched and its measured outcome; no visual change alone
                // is never treated as a failure.
                if (routeObservationReliable && actionDispatched && outcomeMeasured && lastAction != null) {
                    recordRouteEvidence(
                        previous, lastAction, stateSignature,
                        routeOutcome, stateChanged
                    )
                }
            }
            lastWorldSignature = stateSignature
        }
        val trackedEntities = scene?.trackedEntities.orEmpty()
        val reliable = trackedEntities.filter {
            it.missedFrames == 0 && it.ageFrames >= 2 && it.box.confidence >= 0.54f
        }
        val cameraMotionLikely = scene?.cameraMotionLikely == true ||
            (scene?.motionEnergy?.let { it.isFinite() && it >= 0.045f } == true)
        val hostileEntities = reliable.filter {
            // Ignore apparent actor motion on frames classified as camera movement.
            !cameraMotionLikely && it.motionEvidence > 0 &&
                (it.box.label == "enemy_or_hazard" || it.box.label == "enemy_candidate")
        }
        combatTargetVisible = hostileEntities.isNotEmpty()
        val desiredLabels = when (activeObjective) {
            QuestObjectiveKind.DEFEAT -> setOf("enemy_or_hazard", "enemy_candidate")
            QuestObjectiveKind.COLLECT -> setOf(
                "chest_or_reward", "resource_candidate", "collectible_candidate", "salient_object"
            )
            QuestObjectiveKind.UNLOCK -> setOf("energy_or_portal", "salient_object", "chest_or_reward")
            QuestObjectiveKind.NAVIGATE -> setOf("energy_or_portal", "salient_object")
            QuestObjectiveKind.INVESTIGATE -> setOf("salient_object", "chest_or_reward", "energy_or_portal")
            else -> KNOWN_LANDMARK_LABELS + setOf("resource_candidate", "collectible_candidate")
        }
        val targetCandidates = if (activeObjective == QuestObjectiveKind.DEFEAT) {
            hostileEntities
        } else {
            reliable.filter { it.box.label in desiredLabels }
        }
        // Resource discovery is a background world-learning signal, not something
        // that should depend on the current quest text. Keep it independent from
        // target selection so exploration can remember harvestables before a
        // collection objective appears.
        val resourceCandidates = reliable.filter {
            it.box.label == "resource_candidate" || it.box.label == "collectible_candidate"
        }
        val target = chooseStableTarget(
            candidates = targetCandidates,
            previousTargetId = selectedTargetId,
            preferenceRank = { candidate ->
                if (activeObjective == QuestObjectiveKind.COLLECT) {
                    when (candidate.box.label) {
                        "resource_candidate", "collectible_candidate" -> 0
                        "chest_or_reward" -> 1
                        else -> 2
                    }
                } else 0
            },
            centerDistance = { candidate ->
                kotlin.math.hypot(
                    (candidate.box.centerX - 0.5f).toDouble(),
                    (candidate.box.centerY - 0.5f).toDouble()
                ).toFloat()
            }
        )
        selectedTargetId = target?.id
        targetHorizontalOffset = target?.box?.centerX?.minus(0.5f)
        targetVerticalOffset = target?.box?.centerY?.minus(0.5f)
        targetApparentArea = target?.box?.let { (it.w * it.h).coerceAtLeast(0f) } ?: 0f
        if (
            actionDispatched && outcomeMeasured && lastAction == ActionType.INTERACT &&
            previousTargetId != null && previousTargetResourceMarker != null &&
            previousTargetInteractionAligned
        ) {
            pendingResourceInteractionTrackId = previousTargetId
            pendingResourceInteractionMarker = previousTargetResourceMarker
            pendingResourceInteractionAge = 0
        }
        val disappearanceEvents = scene?.temporalEvents.orEmpty()
            .filter { it.transition == "disappeared" }
        // A lone target disappearance after an aligned interaction is useful evidence.
        // Multiple simultaneous disappearances are more consistent with a camera pan,
        // scene transition, or broad occlusion, so they must not be credited as collection.
        val disappearedResource = disappearanceEvents
            // A single disappearance is not sufficient when broad frame motion
            // suggests a camera pan or transition; retain the pending interaction
            // until its normal confirmation window expires.
            .takeIf { it.size == 1 && !cameraMotionLikely }
            ?.firstOrNull { event ->
                event.trackId == pendingResourceInteractionTrackId &&
                    event.confidence >= RESOURCE_EVIDENCE_CONFIDENCE
            }
        if (disappearedResource != null && pendingResourceInteractionAge <= RESOURCE_CONFIRMATION_WINDOW) {
            pendingResourceInteractionMarker?.let { seenMarker ->
                val collectedMarker = seenMarker.replace(":resource:seen:", ":resource:likely_collected:")
                if (landmarkMarkers.add(collectedMarker)) pendingWorldMarkers.add(collectedMarker)
                likelyCollectedResourceMarkers.add(collectedMarker)
            }
            pendingResourceInteractionTrackId = null
            pendingResourceInteractionMarker = null
            pendingResourceInteractionAge = 0
        } else if (pendingResourceInteractionAge > RESOURCE_CONFIRMATION_WINDOW) {
            pendingResourceInteractionTrackId = null
            pendingResourceInteractionMarker = null
            pendingResourceInteractionAge = 0
        }
        resourceCandidates.forEach { candidate ->
            val marker = resourceMarkerFor(candidate, stateSignature)
            if (landmarkMarkers.add(marker)) {
                pendingWorldMarkers.add(marker)
                discoveredResourceMarkers.add(marker)
            }
        }
        val landmarkReferenceAreas = reliable.asSequence()
            .filter { it.box.label in KNOWN_LANDMARK_LABELS }
            .map { it.box.w * it.box.h }
            .toList()
        val normalizedTargetScale = target?.let {
            normalizedApparentTargetScale(targetApparentArea, landmarkReferenceAreas)
        }
        // Prefer landmark-normalized scale when available to discount camera zoom.
        // If the scene has too few landmarks, use the same target's raw apparent area
        // as a conservative fallback so approach progress is still learnable.
        val measuredTargetScale = normalizedTargetScale ?: targetApparentArea
        if (target != null && measuredTargetScale.isFinite() &&
            measuredTargetScale > 0f && !cameraMotionLikely
        ) {
            if (previousTargetId == target.id && previousTargetArea > 0f) {
                val relativeScaleChange = (measuredTargetScale - previousTargetArea) /
                    previousTargetArea.coerceAtLeast(MIN_TARGET_AREA)
                targetApproachTrend = (
                    targetApproachTrend * 0.35f +
                        relativeScaleChange.coerceIn(-1f, 1f) * 0.65f
                    )
                targetStallFrames = when {
                    relativeScaleChange > APPROACH_PROGRESS_EPSILON -> 0
                    relativeScaleChange.isFinite() && kotlin.math.abs(relativeScaleChange) <= APPROACH_PROGRESS_EPSILON ->
                        (targetStallFrames + 1).coerceAtMost(MAX_TARGET_STALL_FRAMES)
                    else -> 0
                }
            } else {
                targetApproachTrend = 0f
                targetStallFrames = 0
            }
            previousTargetId = target.id
            previousTargetArea = measuredTargetScale
        } else {
            previousTargetId = target?.id
            previousTargetArea = if (target == null) 0f else measuredTargetScale
            targetApproachTrend = 0f
            targetStallFrames = 0
        }
        previousTargetResourceMarker = target?.takeIf {
            it.box.label == "resource_candidate" || it.box.label == "collectible_candidate"
        }?.let { resourceMarkerFor(it, stateSignature) }
        if (target != null &&
            target.box.label in setOf(
                "resource_candidate", "collectible_candidate", "chest_or_reward",
                "energy_or_portal", "salient_object"
            ) &&
            kotlin.math.abs(targetHorizontalOffset ?: 1f) <= 0.12f &&
            kotlin.math.abs(targetVerticalOffset ?: 1f) <= 0.16f
        ) {
            // Do not spam interact while the objective is only textual or off-target.
            targetInteractionAligned = true
        }
        previousTargetInteractionAligned = targetInteractionAligned

        reliable.asSequence()
            .filter { it.box.label in KNOWN_LANDMARK_LABELS }
            .distinctBy { it.box.label to
                ((it.box.centerX * 10f).toInt().coerceIn(0, 10)) to
                ((it.box.centerY * 10f).toInt().coerceIn(0, 10))
            }
            .forEach { entity ->
                val x = (entity.box.centerX * 10f).toInt().coerceIn(0, 10)
                val y = (entity.box.centerY * 10f).toInt().coerceIn(0, 10)
                val marker = WORLD_PREFIX + "landmark:" + entity.box.label + ":$x:$y"
                if (landmarkMarkers.add(marker)) pendingWorldMarkers.add(marker)
            }
        trimMarkerSets()
    }

    private fun recordRouteEvidence(
        from: Long,
        action: ActionType,
        to: Long,
        measuredOutcome: Float,
        stateChanged: Boolean
    ) {
        val key = RouteKey(from, action, to)
        val evidence = routeEvidence.getOrPut(key) { RouteEvidence() }
        val normalizedReward = (measuredOutcome.takeIf { it.isFinite() } ?: 0f)
            .coerceIn(-1f, 1f)
        val adjustedReward = (normalizedReward + if (stateChanged) ROUTE_STATE_CHANGE_BONUS else 0f)
            .coerceIn(-1f, 1f)
        if (evidence.samples < Int.MAX_VALUE) evidence.samples += 1
        evidence.rewardSum += adjustedReward.toDouble()
        val cumulativeBucket = (evidence.rewardSum * ROUTE_REWARD_SCALE).toInt()
        val marker = WORLD_PREFIX + "path_edge:" + from + ":" + action.index + ":" +
            to + ":" + cumulativeBucket + ":" + evidence.samples
        if (landmarkMarkers.add(marker)) pendingWorldMarkers.add(marker)
        val prior = previousMeasuredRouteStep
        if (prior != null && prior.to == from) {
            recordSequenceEvidence(
                SequenceKey(prior.from, prior.action, from, action, to),
                ((prior.reward + adjustedReward) * 0.5f).coerceIn(-1f, 1f)
            )
        }
        previousMeasuredRouteStep = MeasuredRouteStep(from, action, to, adjustedReward)
        trimRouteEvidence()
    }

    private fun recordSequenceEvidence(key: SequenceKey, reward: Float) {
        val evidence = sequenceEvidence.getOrPut(key) { RouteEvidence() }
        if (evidence.samples < Int.MAX_VALUE) evidence.samples += 1
        evidence.rewardSum += reward.toDouble()
        val bucket = (evidence.rewardSum * ROUTE_REWARD_SCALE).toInt()
        val marker = WORLD_PREFIX + "path_sequence:" + key.from + ":" +
            key.firstAction.index + ":" + key.middle + ":" + key.secondAction.index + ":" +
            key.to + ":" + bucket + ":" + evidence.samples + ":v1"
        if (landmarkMarkers.add(marker)) pendingWorldMarkers.add(marker)
        trimSequenceEvidence()
    }

    private fun restoreRouteEvidence(marker: String) {
        val parts = marker.removePrefix(WORLD_PREFIX + "path_edge:").split(':')
        if (parts.size != 5) return
        val from = parts[0].toLongOrNull() ?: return
        val actionIndex = parts[1].toIntOrNull() ?: return
        val action = ActionType.values().getOrNull(actionIndex) ?: return
        val cumulativeBucket = parts[3].toIntOrNull() ?: return
        val samples = parts[4].toIntOrNull()?.coerceAtLeast(1) ?: return
        val key = RouteKey(from, action, parts[2].toLongOrNull() ?: return)
        val evidence = routeEvidence.getOrPut(key) { RouteEvidence() }
        if (samples > evidence.samples) {
            evidence.samples = samples
            evidence.rewardSum = cumulativeBucket.toDouble() / ROUTE_REWARD_SCALE
        }
    }

    private fun restoreSequenceEvidence(marker: String) {
        val parts = marker.removePrefix(WORLD_PREFIX + "path_sequence:").split(':')
        if (parts.size != 8) return
        val from = parts[0].toLongOrNull() ?: return
        val firstAction = parts[1].toIntOrNull()?.let { ActionType.values().getOrNull(it) } ?: return
        val middle = parts[2].toLongOrNull() ?: return
        val secondAction = parts[3].toIntOrNull()?.let { ActionType.values().getOrNull(it) } ?: return
        val to = parts[4].toLongOrNull() ?: return
        val bucket = parts[5].toIntOrNull() ?: return
        val samples = parts[6].toIntOrNull()?.takeIf { it > 0 } ?: return
        // Version the compact marker so future formats can be rejected safely.
        if (parts[7] != "v1") return
        val key = SequenceKey(from, firstAction, middle, secondAction, to)
        val evidence = sequenceEvidence.getOrPut(key) { RouteEvidence() }
        if (samples > evidence.samples) {
            evidence.samples = samples
            evidence.rewardSum = bucket.toDouble() / ROUTE_REWARD_SCALE
        }
    }

    private fun trimSequenceEvidence() {
        while (sequenceEvidence.size > maxRememberedSignatures) {
            val oldest = sequenceEvidence.keys.firstOrNull() ?: break
            sequenceEvidence.remove(oldest)
        }
    }

    private fun applyRememberedRouteBias(bias: FloatArray) {
        val signature = lastWorldSignature ?: return
        val candidates = routeEvidence.filterKeys { it.from == signature }
        val sequences = sequenceEvidence.filterKeys { it.from == signature }
        if (candidates.isEmpty() && sequences.isEmpty()) return
        candidates.forEach { (key, evidence) ->
            val mean = (evidence.rewardSum / evidence.samples.coerceAtLeast(1)).toFloat()
                .coerceIn(-1f, 1f)
            val confidence = evidence.samples.toFloat() / (evidence.samples + ROUTE_CONFIDENCE_PRIOR)
            if (mean < 0f) {
                // A repeatedly unproductive transition becomes less attractive, never
                // impossible: the live policy can still retry it or discover a variant.
                bias[key.action.index] -=
                    (ROUTE_MAX_ACTION_PENALTY * confidence * -mean)
                        .coerceIn(0f, ROUTE_MAX_ACTION_PENALTY)
            }
        }
        // A route pattern must be corroborated before it influences the policy.
        // At its origin, prefer the first action; after that measured step reaches
        // the stored middle scene, prefer the matching continuation action.
        val bestSequence = sequences.filterValues {
            it.samples >= ROUTE_SEQUENCE_MIN_SAMPLES && it.rewardSum > 0.0
        }.maxByOrNull { (_, evidence) ->
            val mean = evidence.rewardSum / evidence.samples.coerceAtLeast(1)
            val confidence = evidence.samples.toDouble() / (evidence.samples + ROUTE_CONFIDENCE_PRIOR)
            mean * confidence
        }
        bestSequence?.let { (key, evidence) ->
            val mean = (evidence.rewardSum / evidence.samples.coerceAtLeast(1)).toFloat().coerceIn(0f, 1f)
            val confidence = evidence.samples.toFloat() / (evidence.samples + ROUTE_CONFIDENCE_PRIOR)
            bias[key.firstAction.index] += (ROUTE_SEQUENCE_MAX_BIAS * mean * confidence)
                .coerceIn(0f, ROUTE_SEQUENCE_MAX_BIAS)
        }
        val priorStep = previousMeasuredRouteStep
        if (priorStep != null && priorStep.to == signature) {
            val continuation = sequenceEvidence.filter { (key, evidence) ->
                key.from == priorStep.from && key.firstAction == priorStep.action &&
                    key.middle == signature && evidence.samples >= ROUTE_SEQUENCE_MIN_SAMPLES &&
                    evidence.rewardSum > 0.0
            }.maxByOrNull { (_, evidence) ->
                val mean = evidence.rewardSum / evidence.samples.coerceAtLeast(1)
                val confidence = evidence.samples.toDouble() / (evidence.samples + ROUTE_CONFIDENCE_PRIOR)
                mean * confidence
            }
            continuation?.let { (key, evidence) ->
                val mean = (evidence.rewardSum / evidence.samples.coerceAtLeast(1)).toFloat().coerceIn(0f, 1f)
                val confidence = evidence.samples.toFloat() / (evidence.samples + ROUTE_CONFIDENCE_PRIOR)
                bias[key.secondAction.index] += (ROUTE_SEQUENCE_MAX_BIAS * mean * confidence)
                    .coerceIn(0f, ROUTE_SEQUENCE_MAX_BIAS)
            }
        }
        val best = candidates.filterValues { it.rewardSum >= 0.0 }.maxByOrNull { (_, evidence) ->
            val mean = evidence.rewardSum / evidence.samples.coerceAtLeast(1)
            val uncertainty = ROUTE_EXPLORATION_BONUS /
                kotlin.math.sqrt(evidence.samples.toDouble().coerceAtLeast(1.0))
            mean + uncertainty
        } ?: return
        val evidence = best.value
        val mean = (evidence.rewardSum / evidence.samples.coerceAtLeast(1)).toFloat()
        val confidence = evidence.samples.toFloat() / (evidence.samples + ROUTE_CONFIDENCE_PRIOR)
        val softPreference = (ROUTE_MAX_ACTION_BIAS * (0.35f + 0.65f * confidence) *
            (0.5f + mean.coerceIn(0f, 1f) * 0.5f)).coerceIn(0f, ROUTE_MAX_ACTION_BIAS)
        bias[best.key.action.index] += softPreference
    }

    private fun trimRouteEvidence() {
        while (routeEvidence.size > maxRememberedSignatures) {
            val oldest = routeEvidence.keys.firstOrNull() ?: break
            routeEvidence.remove(oldest)
        }
    }

    private fun resourceMarkerFor(entity: EntityTrack, stateSignature: Long?): String {
        val x = (entity.box.centerX * 10f).toInt().coerceIn(0, 10)
        val y = (entity.box.centerY * 10f).toInt().coerceIn(0, 10)
        val scene = stateSignature?.toString() ?: "unknown"
        return WORLD_PREFIX + "resource:seen:" + scene + ":" + entity.box.label + ":$x:$y"
    }

    private fun resourceMemoryRank(entity: EntityTrack, stateSignature: Long?): Int {
        val marker = resourceMarkerFor(entity, stateSignature)
        return when {
            likelyCollectedResourceMarkers.contains(marker.replace(":seen:", ":likely_collected:")) -> 2
            discoveredResourceMarkers.contains(marker) -> 1
            else -> 0
        }
    }

    private fun normalizeQuestText(raw: String): String = raw.lowercase(Locale.ROOT)
        .replace('أ', 'ا')
        .replace('إ', 'ا')
        .replace('آ', 'ا')
        .replace('ى', 'ي')
        .replace(Regex("[\\u064B-\\u065F\\u0670]"), "")
        .replace(Regex("\\s+"), " ")
        .trim()

    private fun objectiveFrom(text: String): QuestObjectiveKind? {
        val t = text
        return when {
            containsAny(
                t, "adventure rank", "rank required", "required to unlock", "locked until",
                "area is locked", "region is locked", "must complete", "complete the archon quest",
                "requires a quest", "prerequisite", "متطلبات الفتح", "رتبة المغامرة"
            ) -> QuestObjectiveKind.PREREQUISITE
            containsAny(
                t,
                "collect", "gather", "obtain", "pick up", "harvest", "mine", "forage",
                "local specialty", "local specialties", "regional specialty", "regional specialties",
                "ore deposit", "ore", "ores", "wood", "plant", "plants", "flower", "flowers",
                "mushroom", "mushrooms", "fruit", "fruits", "crystal", "crystals", "crystal chunk",
                "materials", "resources", "harvestable", "common chest", "silk flower", "valberry",
                "cor lapis", "noctilucous jade", "scarab", "lotus",
                "bring me", "deliver", "hand over", "offer up", "gather supplies",
                "obtain the", "retrieve the", "pick up the",
                "اجمع", "احصل على", "التقط", "اجمع الموارد", "اجمع المواد", "اجمع النباتات",
                "اجمع الخامات", "قطف", "احصد", "استخرج"
            ) -> QuestObjectiveKind.COLLECT
            containsAny(
                t, "defeat", "slay", "eliminate", "destroy", "clear the area",
                "clear the camp", "defeat all", "fight off", "اهزم", "اقض على"
            ) -> QuestObjectiveKind.DEFEAT
            containsAny(
                t, "navigate", "go to", "head to", "reach", "travel to", "follow",
                "meet", "find", "locate", "track down", "find your way",
                "proceed to", "return to", "اذهب إلى", "توجه إلى"
            ) -> QuestObjectiveKind.NAVIGATE
            containsAny(
                t, "investigate", "examine", "search for", "search the", "look for",
                "inspect", "investigate the", "تحقق", "افحص"
            ) -> QuestObjectiveKind.INVESTIGATE
            containsAny(
                t, "unlock", "activate", "unlock waypoint", "activate waypoint",
                "statue of the seven", "teleport waypoint", "افتح", "فعّل"
            ) -> QuestObjectiveKind.UNLOCK
            containsAny(
                t, "explore", "discover", "explore the", "look around", "scout",
                "استكشف", "اكتشف"
            ) -> QuestObjectiveKind.EXPLORE
            containsAny(
                t, "talk", "speak to", "interact", "open", "accept", "confirm",
                "select", "continue", "claim", "teleport", "تحدث إلى", "تفاعل"
            ) -> QuestObjectiveKind.INTERACT
            else -> null
        }
    }

    private fun isCompletionCue(text: String): Boolean =
        containsAny(text, "quest completed", "quest complete", "objective completed", "objective complete", "commission complete", "mission complete", "completed the quest", "اكتملت المهمة", "اكتمل الهدف", "تمت المهمة")

    private fun containsAny(text: String, vararg needles: String): Boolean =
        needles.any { needle ->
            // Quest text is normalized before classification; normalize the
            // vocabulary too so Arabic hamza/diacritic variants remain matchable.
            val normalizedNeedle = normalizeQuestText(needle)
            if (normalizedNeedle.isBlank()) {
                false
            } else if (normalizedNeedle.any(Char::isWhitespace)) {
                text.contains(normalizedNeedle)
            } else {
                // Single-word cues must not match inside unrelated words
                // (for example, "ore" inside "more"), which can misclassify
                // ordinary dialogue as a resource-collection objective.
                Regex(
                    "(?<![\\\\p{L}\\\\p{N}])" +
                        Regex.escape(normalizedNeedle) +
                        "(?![\\\\p{L}\\\\p{N}])"
                ).containsMatchIn(text)
            }
        }

    private fun trimMarkerSets() {
        while (questMarkers.size > 128) {
            questMarkers.remove(questMarkers.firstOrNull() ?: break)
        }
        while (landmarkMarkers.size > maxRememberedSignatures * 2) {
            val oldest = landmarkMarkers.firstOrNull() ?: break
            landmarkMarkers.remove(oldest)
            discoveredResourceMarkers.remove(oldest)
            likelyCollectedResourceMarkers.remove(oldest)
        }
        while (discoveredResourceMarkers.size > maxRememberedSignatures * 2) {
            discoveredResourceMarkers.remove(discoveredResourceMarkers.firstOrNull() ?: break)
        }
        while (likelyCollectedResourceMarkers.size > maxRememberedSignatures * 2) {
            likelyCollectedResourceMarkers.remove(likelyCollectedResourceMarkers.firstOrNull() ?: break)
        }
        trimRouteEvidence()
    }

    private fun trimSignatures() {
        while (seenSignatures.size > maxRememberedSignatures) {
            val oldest = seenSignatures.firstOrNull() ?: break
            seenSignatures.remove(oldest)
            landmarkMarkers.remove(WORLD_PREFIX + "scene:" + oldest)
        }
    }

    companion object {
        private const val INTERACTION_READY_AREA = 0.035f
        private const val COMBAT_APPROACH_AREA = 0.030f
        private const val REVISIT_NUDGE_AFTER_FRAMES = 3
        private const val REVISIT_EXPLORE_REDUCTION = 0.10f
        private const val REVISIT_LATERAL_BIAS = 0.10f
        private const val REVISIT_CAMERA_BIAS = 0.06f
        private const val MAX_REPEATED_WORLD_FRAMES = 32
        private const val RESOURCE_EVIDENCE_CONFIDENCE = 0.60f
        private const val RESOURCE_CONFIRMATION_WINDOW = 4
        private const val ROUTE_REWARD_SCALE = 100
        private const val ROUTE_STATE_CHANGE_BONUS = 0.10f
        private const val ROUTE_EXPLORATION_BONUS = 0.12
        private const val ROUTE_CONFIDENCE_PRIOR = 3f
        private const val ROUTE_MAX_ACTION_BIAS = 0.14f
        private const val ROUTE_MAX_ACTION_PENALTY = 0.08f
        private const val ROUTE_SEQUENCE_MAX_BIAS = 0.10f
        private const val ROUTE_SEQUENCE_MIN_SAMPLES = 2
        private const val MIN_TARGET_AREA = 0.0001f
        private const val MAX_TARGET_STALL_FRAMES = 12
        private const val APPROACH_PROGRESS_EPSILON = 0.08f
        private const val MIN_TEXT_CONFIDENCE = 0.68f
        private const val REQUIRED_TEXT_FRAMES = 2
        private const val OBJECTIVE_MISSING_FRAMES_TO_CLEAR = 4
        private const val QUEST_PREFIX = "amgai:quest:"
        private const val WORLD_PREFIX = "amgai:world:"
        private val KNOWN_LANDMARK_LABELS = setOf(
            "chest_or_reward", "energy_or_portal", "salient_object"
        )
    }
}

package com.amgai.gamecore

import com.amgai.aicore.ActionType
import kotlin.math.roundToInt

/** Hamming distance for the compact perceptual signatures emitted by RealGameBridge. */
internal fun visualSignatureDistance(first: Long, second: Long): Int =
    java.lang.Long.bitCount(first xor second)

private const val MAX_FUZZY_SIGNATURE_DISTANCE = 8
// Active route continuations need tighter matching than route discovery:
// a divergent next scene must stop replay rather than inherit a stale action.
private const val MAX_ACTIVE_REPLAY_SIGNATURE_DISTANCE = 1

data class LearnedSkillStep(
    val action: ActionType,
    val continuousAction: List<Float> = emptyList(),
    val expectedStateSignature: Long? = null,
    val nextStateSignature: Long? = null,
    /** Sum of measured outcomes attributed to this exact action position. */
    val measuredOutcomeSum: Double = 0.0,
    /** Number of valid visual outcomes attributed to this exact action position. */
    val measuredOutcomeSamples: Long = 0L,
    /** Discounted downstream outcomes attributed to this action by eligibility traces. */
    val delayedOutcomeSum: Double = 0.0,
    val delayedOutcomeSamples: Long = 0L
)

data class LearnedSkillProgram(
    val skillId: String,
    val gameId: String,
    val triggerSignature: Long,
    val steps: List<LearnedSkillStep>,
    val accumulatedOutcome: Double,
    val uses: Long = 0L,
    val updatedAtMs: Long = System.currentTimeMillis(),
    val sourceSkillId: String? = null,
    val sourceGameId: String? = null,
    val inheritedPriorOutcome: Double = 0.0,
    val localOutcomeSamples: Long = 0L,
    val evidenceCount: Long = 1L,
    val targetCalibrationSamples: Long = 0L,
    /** True when the program is a recombination hypothesis rather than a directly observed route. */
    val derivedFromComposition: Boolean = false,
    /** Immediate source route(s) used to derive this hypothesis; not transfer metadata. */
    val derivedFromSkillId: String? = null,
    val secondaryDerivedFromSkillId: String? = null,
    /** Distinct parent routes contributing evidence to a reusable fragment. */
    val contributingSkillIds: Set<String> = emptySet()
)

/** Per-game open-ended skill memory with visual-state validation at every replayed step. */
class LearnedSkillLibrary {
    private companion object {
        const val PENDING_SNAPSHOT_PREFIX = "__pending_route__"
        const val ACTIVE_REPLAY_SNAPSHOT_PREFIX = "__active_replay__"
        const val RECOVERY_EVIDENCE_PREFIX = "__recovery_evidence__"
        val RECOVERY_ACTIONS = listOf(ActionType.MOVE_WEST, ActionType.MOVE_EAST, ActionType.MOVE_NORTH)
    }

    private data class RecoveryEvidence(var rewardSum: Double = 0.0, var samples: Long = 0L) {
        fun mean(): Double = if (samples <= 0L) 0.0 else rewardSum / samples
    }

    private data class ObservedStep(val stateSignature: Long, val step: LearnedSkillStep, val outcome: Double)
    private data class TriggerKey(val gameId: String, val signature: Long)

    private val programs = linkedMapOf<String, LearnedSkillProgram>()
    private val recoveryEvidence = linkedMapOf<Pair<String, Long>, MutableMap<ActionType, RecoveryEvidence>>()
    private val recent = linkedMapOf<String, MutableList<ObservedStep>>()
    private val activeSkillByGame = mutableMapOf<String, String>()
    private val activeStepByGame = mutableMapOf<String, Int>()
    private val activeTriggerByGame = mutableMapOf<String, Long>()
    private val completedByTrigger = mutableMapOf<TriggerKey, MutableSet<String>>()
    private val lastSignatureByGame = mutableMapOf<String, Long>()
    private val pendingReplayOutcomeByGame = mutableMapOf<String, Double>()
    private val pendingReplayStepsByGame = mutableMapOf<String, Long>()
    private val pendingReplayDispatchByGame = mutableMapOf<String, Boolean>()
    // An explicit checkpoint marks derived routes as stable composition candidates.
    private val compositionCheckpointGames = mutableSetOf<String>()

    private fun incrementSampleCount(value: Long, additional: Long): Long {
        val base = value.coerceAtLeast(0L)
        val increment = additional.coerceAtLeast(0L)
        return if (Long.MAX_VALUE - base < increment) Long.MAX_VALUE else base + increment
    }

    /** Add finite reward totals without allowing a valid large value to become infinity. */
    private fun addFinite(first: Double, second: Double): Double {
        val left = first.takeIf { it.isFinite() } ?: 0.0
        val right = second.takeIf { it.isFinite() } ?: 0.0
        val sum = left + right
        return when {
            sum.isFinite() -> sum
            left >= 0.0 && right >= 0.0 -> Double.MAX_VALUE
            left <= 0.0 && right <= 0.0 -> -Double.MAX_VALUE
            else -> 0.0
        }
    }

    private fun incrementSampleCount(value: Long): Long =
        if (value >= Long.MAX_VALUE) Long.MAX_VALUE else value.coerceAtLeast(0L) + 1L

    @Synchronized
    fun restore(items: Collection<LearnedSkillProgram>) {
        programs.clear()
        recoveryEvidence.clear()
        recent.clear()
        activeSkillByGame.clear()
        activeStepByGame.clear()
        activeTriggerByGame.clear()
        completedByTrigger.clear()
        lastSignatureByGame.clear()
        pendingReplayOutcomeByGame.clear()
        pendingReplayStepsByGame.clear()
        pendingReplayDispatchByGame.clear()
        compositionCheckpointGames.clear()
        val activeReplaySnapshots = mutableListOf<LearnedSkillProgram>()
        items.forEach { item ->
            if (item.skillId.startsWith(RECOVERY_EVIDENCE_PREFIX)) {
                val actionName = item.sourceSkillId ?: return@forEach
                val action = runCatching { ActionType.valueOf(actionName) }.getOrNull()
                    ?: return@forEach
                if (action !in RECOVERY_ACTIONS || item.uses <= 0L ||
                    !item.accumulatedOutcome.isFinite()
                ) return@forEach
                val key = item.gameId to item.triggerSignature
                val byAction = recoveryEvidence.getOrPut(key) { linkedMapOf() }
                byAction[action] = RecoveryEvidence(
                    rewardSum = item.accumulatedOutcome.coerceIn(-2.0 * item.uses, 2.0 * item.uses),
                    samples = item.uses.coerceAtLeast(0L)
                )
            } else if (item.skillId.startsWith(ACTIVE_REPLAY_SNAPSHOT_PREFIX)) {
                activeReplaySnapshots += item
            } else if (item.skillId.startsWith(PENDING_SNAPSHOT_PREFIX)) {
                // Restore the unfinished route as observations, not as a completed skill.
                // The current snapshot format persists immediate and delayed per-step
                // reward sums and sample counts. Rebuild each observation from those
                // measurements, then preserve the route aggregate separately below.
                val restoredSteps = item.steps.mapNotNull { step ->
                    val signature = step.expectedStateSignature ?: return@mapNotNull null
                    val measured = step.measuredOutcomeSamples > 0L &&
                        step.measuredOutcomeSum.isFinite()
                    ObservedStep(
                        signature,
                        step,
                        if (measured) step.measuredOutcomeSum / step.measuredOutcomeSamples.toDouble() else 0.0
                    )
                }
                // Resume the observations in the live pending buffer, not in the
                // completed-program map. This lets the next observation extend the
                // unfinished route and lets flushPending finalize it exactly once.
                // Preserve the route aggregate independently from per-step evidence:
                // buildProgram copies measured step sums/counts without recounting them.
                val history = restoredSteps.mapIndexed { index, observed ->
                    if (index == restoredSteps.lastIndex) {
                        val precedingOutcome = restoredSteps.dropLast(1).fold(0.0) { total, prior ->
                            addFinite(total, prior.outcome)
                        }
                        observed.copy(
                            outcome = addFinite(
                                item.accumulatedOutcome.takeIf { it.isFinite() } ?: 0.0,
                                -precedingOutcome
                            )
                        )
                    } else observed
                }.toMutableList()
                if (history.isNotEmpty()) {
                    // Keep the pending route available to nextStep while also restoring
                    // its observations so new gameplay can extend it. recordSequence
                    // removes this temporary candidate when the route is finalized.
                    recent[item.gameId] = history
                    programs[item.skillId] = item.copy(
                        evidenceCount = 0L,
                        localOutcomeSamples = 0L,
                        uses = 0L
                    )
                }
            } else {
                programs[item.skillId] = item
            }
        }
        // Restore active replay cursors only after all durable skill programs have
        // been loaded, so marker ordering in older or externally edited stores is harmless.
        activeReplaySnapshots.forEach { marker ->
            val skillId = marker.sourceSkillId ?: return@forEach
            val program = programs[skillId] ?: return@forEach
            val nextIndex = marker.uses.coerceIn(0L, program.steps.size.toLong()).toInt()
            if (nextIndex >= program.steps.size) {
                // A durable cursor at or beyond the route end means this skill
                // was already consumed. Remember that completion so recovery
                // cannot accidentally restart the route from its first action.
                completedByTrigger.getOrPut(
                    TriggerKey(marker.gameId, marker.triggerSignature)
                ) { mutableSetOf() }.add(skillId)
                return@forEach
            }
            activeSkillByGame[marker.gameId] = skillId
            activeStepByGame[marker.gameId] = nextIndex
            activeTriggerByGame[marker.gameId] = marker.triggerSignature
            pendingReplayOutcomeByGame[marker.gameId] =
                marker.accumulatedOutcome.takeIf { it.isFinite() } ?: 0.0
            pendingReplayStepsByGame[marker.gameId] = marker.localOutcomeSamples.coerceAtLeast(0L)
            // A snapshot taken between choosing and measuring an action stores the
            // pre-dispatch cursor, so the same action is retried rather than skipped.
            pendingReplayDispatchByGame[marker.gameId] = false
        }
    }

    /**
     * Includes unfinished observations in the persisted view without closing or mutating
     * the live sequence. A process restart can therefore recover progress without
     * splitting a long route at every periodic checkpoint.
     */
    @Synchronized
    fun snapshot(): List<LearnedSkillProgram> {
        // Restored pending markers are mirrored in recent; serialize only the
        // freshly rebuilt pending view below to avoid duplicate rows on every restart.
        val persisted = programs.values
            .filterNot { it.skillId.startsWith(PENDING_SNAPSHOT_PREFIX) }
            .toMutableList()
        recoveryEvidence.forEach { (key, byAction) ->
            val (gameId, signature) = key
            byAction.forEach { (action, evidence) ->
                if (evidence.samples > 0L && evidence.rewardSum.isFinite()) {
                    persisted += LearnedSkillProgram(
                        skillId = "${RECOVERY_EVIDENCE_PREFIX}${signature}_${action.name}",
                        gameId = gameId,
                        triggerSignature = signature,
                        steps = emptyList(),
                        accumulatedOutcome = evidence.rewardSum,
                        uses = evidence.samples,
                        sourceSkillId = action.name,
                        evidenceCount = 0L,
                        updatedAtMs = System.currentTimeMillis()
                    )
                }
            }
        }
        activeSkillByGame.forEach { (gameId, skillId) ->
            val active = programs[skillId] ?: return@forEach
            persisted += LearnedSkillProgram(
                skillId = ACTIVE_REPLAY_SNAPSHOT_PREFIX + skillId,
                gameId = gameId,
                triggerSignature = activeTriggerByGame[gameId] ?: active.triggerSignature,
                steps = emptyList(),
                accumulatedOutcome = pendingReplayOutcomeByGame[gameId] ?: 0.0,
                uses = ((activeStepByGame[gameId] ?: 0) -
                    if (pendingReplayDispatchByGame[gameId] == true) 1 else 0).coerceAtLeast(0).toLong(),
                sourceSkillId = skillId,
                localOutcomeSamples = pendingReplayStepsByGame[gameId] ?: 0L,
                evidenceCount = 0L,
                updatedAtMs = System.currentTimeMillis()
            )
        }
        recent.forEach { (gameId, history) ->
            if (history.isNotEmpty()) {
                val pending = buildProgram(gameId, history)
                // A separate marker keeps this crash-recovery tail distinct from any
                // completed skill with the same deterministic route identifier.
                persisted += pending.copy(
                    skillId = PENDING_SNAPSHOT_PREFIX + pending.skillId,
                    accumulatedOutcome = pending.accumulatedOutcome.takeIf { it.isFinite() } ?: 0.0,
                    evidenceCount = 0L,
                    localOutcomeSamples = 0L,
                    updatedAtMs = System.currentTimeMillis()
                )
            }
        }
        return persisted
    }

    /**
     * Attempts to adapt every successful skill learned in another game to the current
     * target state. Returns only newly created target variants for persistence/telemetry.
     */
    @Synchronized
    fun transferSuccessfulSkillsToGame(
        targetGameId: String,
        targetObservedSteps: List<LearnedSkillStep>
    ): List<LearnedSkillProgram> {
        if (targetObservedSteps.isEmpty() || targetObservedSteps.any {
                it.expectedStateSignature == null || it.nextStateSignature == null ||
                    !it.continuousAction.all { value -> value.isFinite() }
            }
        ) return emptyList()

        // A target route is the evidence for transfer. Do not manufacture a new
        // hypothesis for every transient screen signature during ordinary gameplay.
        val targetActions = targetObservedSteps.map { it.action }
        val targetTrigger = targetObservedSteps.first().expectedStateSignature ?: return emptyList()
        val supportedActions = targetActions.toSet()
        val sources = programs.values.asSequence()
            .filter { candidate ->
                candidate.gameId != targetGameId &&
                    candidate.steps.size == targetActions.size &&
                    candidate.steps.indices.all { index ->
                        candidate.steps[index].action == targetActions[index]
                    }
            }
            .map { it.skillId }
            .toList()

        return sources.mapNotNull { sourceId ->
            val sourceKey = java.security.MessageDigest.getInstance("SHA-256")
                .digest(sourceId.toByteArray(Charsets.UTF_8))
                .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
            val targetId = "transfer_" + targetGameId + "_" +
                sourceKey + "_" + targetTrigger.toULong().toString(16)
            val existedBefore = programs.containsKey(targetId)
            val adapted = transferSkillToGame(
                sourceSkillId = sourceId,
                targetGameId = targetGameId,
                targetTriggerSignature = targetTrigger,
                targetSupportedActions = supportedActions
            ) ?: return@mapNotNull null
            if (adapted.targetCalibrationSamples == 0L &&
                calibrateTransferredSkill(adapted.skillId, targetObservedSteps)
            ) {
                programs[adapted.skillId]
            } else if (!existedBefore) {
                adapted
            } else null
        }
    }


    /**
     * A transferred skill is only a hypothesis until every action has been observed
     * in the target game. Calibration replaces source controls and state assumptions
     * with target-game measurements before the skill can enter the replay policy.
     */
    @Synchronized
    fun calibrateTransferredSkill(
        skillId: String,
        targetSteps: List<LearnedSkillStep>
    ): Boolean {
        val program = programs[skillId] ?: return false
        if (program.sourceSkillId == null || targetSteps.size != program.steps.size ||
            targetSteps.isEmpty()
        ) return false
        if (targetSteps.indices.any { index ->
                val observed = targetSteps[index]
                observed.action != program.steps[index].action ||
                    observed.expectedStateSignature == null ||
                    observed.nextStateSignature == null ||
                    !observed.continuousAction.all { it.isFinite() } ||
                    (index == 0 && observed.expectedStateSignature != program.triggerSignature) ||
                    (index > 0 && targetSteps[index - 1].nextStateSignature != observed.expectedStateSignature)
            }
        ) return false
        programs[skillId] = program.copy(
            steps = targetSteps.map { step ->
                step.copy(continuousAction = step.continuousAction.toList())
            },
            targetCalibrationSamples = incrementSampleCount(program.targetCalibrationSamples),
            updatedAtMs = System.currentTimeMillis()
        )
        return true
    }


    /** Records a measured recovery outcome so direction preferences survive process restarts. */
    @Synchronized
    fun recordRecoveryOutcome(gameId: String, signature: Long, action: ActionType, reward: Double) {
        if (gameId.isBlank() || action !in RECOVERY_ACTIONS || !reward.isFinite()) return
        val key = gameId to signature
        val byAction = recoveryEvidence.getOrPut(key) { linkedMapOf() }
        val item = byAction.getOrPut(action) { RecoveryEvidence() }
        val nextSamples = incrementSampleCount(item.samples)
        val nextRewardSum = item.rewardSum + reward.coerceIn(-2.0, 2.0)
        item.rewardSum = nextRewardSum.takeIf { it.isFinite() }
            ?.coerceIn(-2.0 * nextSamples, 2.0 * nextSamples)
            ?: item.rewardSum
        item.samples = nextSamples
    }

    /** Prefer measured progress when it is positive; otherwise keep exploring unseen directions. */
    @Synchronized
    fun chooseRecoveryDirection(gameId: String, signature: Long, attempt: Int): ActionType {
        val evidence = recoveryEvidence[gameId to signature].orEmpty()
        val bestMeasured = RECOVERY_ACTIONS
            .filter { (evidence[it]?.samples ?: 0L) > 0L }
            .maxByOrNull { action ->
                val item = evidence[action] ?: RecoveryEvidence()
                item.mean() + 0.08 / (1.0 + item.samples)
            }
        if (bestMeasured != null && (evidence[bestMeasured]?.mean() ?: 0.0) > 0.0) {
            return bestMeasured
        }
        val unexplored = RECOVERY_ACTIONS.filter { (evidence[it]?.samples ?: 0L) == 0L }
        if (unexplored.isNotEmpty()) return unexplored[Math.floorMod(attempt, unexplored.size)]
        return bestMeasured ?: RECOVERY_ACTIONS[Math.floorMod(attempt, RECOVERY_ACTIONS.size)]
    }

    @Synchronized fun size(): Int = programs.size

    /**
     * Creates a target-game variant of a successful skill. Visual signatures and touch
     * coordinates are game-specific, so they are deliberately discarded; the caller
     * supplies a freshly observed target trigger and the target's calibrated action set.
     * A skill transfers only when every semantic action is supported by the target.
     */
    @Synchronized
    fun transferSkillToGame(
        sourceSkillId: String,
        targetGameId: String,
        targetTriggerSignature: Long,
        targetSupportedActions: Set<ActionType>
    ): LearnedSkillProgram? {
        val source = programs[sourceSkillId] ?: return null
        if (source.gameId == targetGameId || source.steps.isEmpty()) return null
        // A transferred hypothesis cannot be relayed onward until it has both
        // target-game calibration and at least one measured local replay. Derived
        // composites likewise need their own measured replay before cross-game use.
        val hasLocalTransferEvidence = when {
            source.sourceSkillId != null ->
                source.targetCalibrationSamples > 0L && source.localOutcomeSamples > 0L
            source.derivedFromComposition -> source.localOutcomeSamples > 0L
            else -> source.evidenceCount > 0L
        }
        if (!hasLocalTransferEvidence) return null
        val meanOutcome = skillScore(source)
        if (!meanOutcome.isFinite() || meanOutcome <= 0.0) return null
        if (source.steps.any { it.action !in targetSupportedActions }) return null

        val adaptedSteps = source.steps.map { step ->
            LearnedSkillStep(
                action = step.action,
                continuousAction = emptyList(),
                expectedStateSignature = null,
                nextStateSignature = null
            )
        }
        // String.hashCode is only 32-bit and permits known collisions (for example,
        // "Aa" and "BB"). A collision here would silently return another source's
        // adapted skill, so use a stable full SHA-256 identity for the source route.
        val sourceKey = java.security.MessageDigest.getInstance("SHA-256")
            .digest(source.skillId.toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
        val targetId = "transfer_" + targetGameId + "_" +
            sourceKey + "_" + targetTriggerSignature.toULong().toString(16)
        val existing = programs[targetId]
        if (existing != null) return existing
        return LearnedSkillProgram(
            skillId = targetId,
            gameId = targetGameId,
            triggerSignature = targetTriggerSignature,
            steps = adaptedSteps,
            accumulatedOutcome = 0.0,
            uses = 0L,
            sourceSkillId = source.sourceSkillId ?: source.skillId,
            sourceGameId = source.sourceGameId ?: source.gameId,
            inheritedPriorOutcome = meanOutcome,
            localOutcomeSamples = 0L
        ).also { programs[targetId] = it }
    }

    @Synchronized
    fun nextStep(
        gameId: String,
        stateSignature: Long,
        legacyStateSignature: Long? = null
    ): LearnedSkillStep? {
        val previous = lastSignatureByGame.put(gameId, stateSignature)
        // Remember whether the player has just left a fully-consumed trigger before
        // retiring its suppression marker. A neighboring visual signature on that
        // departure frame must not immediately re-enter the same route through fuzzy
        // matching; returning to the trigger later remains eligible.
        val leftCompletedTrigger = previous != null && previous != stateSignature &&
            completedByTrigger.containsKey(TriggerKey(gameId, previous))
        if (previous != null && previous != stateSignature) {
            completedByTrigger.remove(TriggerKey(gameId, previous))
        }

        var activeReplayDiverged = false
        val active = activeSkillByGame[gameId]?.let(programs::get)
        if (active != null) {
            val index = activeStepByGame[gameId] ?: 0
            val next = active.steps.getOrNull(index)
            val expectedDistance = next?.expectedStateSignature?.let {
                visualSignatureDistance(it, stateSignature)
            }
            val legacyStepMatch = next?.expectedStateSignature != null &&
                legacyStateSignature == next.expectedStateSignature
            if (next != null && (next.expectedStateSignature == null || legacyStepMatch ||
                    expectedDistance == 0 || expectedDistance!! <= MAX_ACTIVE_REPLAY_SIGNATURE_DISTANCE)) {
                val steps = active.steps.toMutableList()
                // Re-anchor this step to the current perceptual signature so
                // subsequent replay checks follow the observed scene, not an old near-match.
                steps[index] = next.copy(expectedStateSignature = stateSignature)
                programs[active.skillId] = active.copy(steps = steps)
                activeStepByGame[gameId] = index + 1
                pendingReplayDispatchByGame[gameId] = true
                return next
            }
            // A missing next step means this route was consumed normally; allow
            // another distinct skill sharing the same trigger to be selected.
            // Only a still-present step that mismatches the observation is divergence.
            activeReplayDiverged = next != null
            val trigger = activeTriggerByGame[gameId] ?: active.triggerSignature
            finishMeasuredReplay(gameId, active.skillId)
            completedByTrigger.getOrPut(TriggerKey(gameId, trigger)) { mutableSetOf() }.add(active.skillId)
            clearActiveReplay(gameId)
        }

        val key = TriggerKey(gameId, stateSignature)
        val completed = completedByTrigger[key].orEmpty()
        val candidate = programs.values.asSequence().filter {
            it.gameId == gameId &&
                (it.triggerSignature == legacyStateSignature ||
                    (!activeReplayDiverged && !leftCompletedTrigger &&
                        visualSignatureDistance(it.triggerSignature, stateSignature) <= MAX_FUZZY_SIGNATURE_DISTANCE)) &&
                it.steps.isNotEmpty() &&
                // Do not restart a route from one of its own recorded intermediate
                // states. Exact trigger matches remain valid, including legacy routes
                // whose steps predate visual transition signatures.
                (it.triggerSignature == stateSignature ||
                    it.steps.drop(1).none { step -> step.expectedStateSignature == stateSignature } &&
                    it.steps.dropLast(1).none { step -> step.nextStateSignature == stateSignature }) &&
                it.skillId !in completed &&
                (it.sourceSkillId == null || it.targetCalibrationSamples > 0L) &&
                // Negative or uncertain outcomes remain informative hypotheses.
                // Explore them when they have fewer trials instead of permanently
                // deleting a route after one disappointing measurement.
                skillScore(it).isFinite()
        }.minWithOrNull(
            // Select the best candidate in one pass. Sorting the entire eligible
            // population allocated O(k log k) references even though only one
            // candidate is consumed; this comparator preserves the exact ranking.
            compareBy<LearnedSkillProgram> {
                if (it.triggerSignature == legacyStateSignature) 0
                else visualSignatureDistance(it.triggerSignature, stateSignature)
            }.thenBy { it.uses }
                .thenByDescending(::selectionScore)
                .thenBy { it.skillId }
        ) ?: return null

        activeSkillByGame[gameId] = candidate.skillId
        activeStepByGame[gameId] = 1
        activeTriggerByGame[gameId] = candidate.triggerSignature
        pendingReplayDispatchByGame[gameId] = true
        return candidate.steps.first()
    }

    private fun buildMeasuredAlternativesByTransition(
        gameId: String
    ): Map<Pair<Long, Long>, List<Pair<String, LearnedSkillStep>>> =
        programs.values.asSequence()
            .filter {
                it.gameId == gameId && it.sourceSkillId == null &&
                    !it.derivedFromComposition
            }
            .flatMap { candidate -> candidate.steps.asSequence().map { candidate.skillId to it } }
            .filter { (_, step) ->
                step.expectedStateSignature != null &&
                    step.nextStateSignature != null &&
                    step.measuredOutcomeSamples >= 2L &&
                    step.measuredOutcomeSum.isFinite() &&
                    step.measuredOutcomeSum / step.measuredOutcomeSamples.toDouble() > 0.0
            }
            .groupBy { (_, step) ->
                step.expectedStateSignature!! to step.nextStateSignature!!
            }
            .mapValues { (_, alternatives) ->
                // Sort each exact-transition bucket once so replay updates and
                // route learning share the same measured-only candidate ordering.
                alternatives.sortedByDescending { (_, step) ->
                    step.measuredOutcomeSum / step.measuredOutcomeSamples.toDouble()
                }
            }

    @Synchronized
    fun recordReplayOutcome(
        gameId: String,
        measuredOutcome: Double,
        nextStateSignature: Long? = null
    ) {
        if (!measuredOutcome.isFinite()) return
        // Accept exactly one measured result for each dispatched action. Duplicate
        // frame callbacks must not inflate step evidence or replay rewards.
        if (pendingReplayDispatchByGame[gameId] != true) return
        val skillId = activeSkillByGame[gameId] ?: return
        pendingReplayDispatchByGame[gameId] = false
        val active = programs[skillId] ?: return
        val nextIndex = activeStepByGame[gameId] ?: 0
        val updatedSteps = active.steps.toMutableList()
        val dispatchedIndex = (nextIndex - 1).coerceAtLeast(0)
        if (dispatchedIndex !in updatedSteps.indices) return
        val dispatched = updatedSteps[dispatchedIndex]
        // A replay outcome is attributable to this action only when the observed
        // destination still matches the route's measured transition. Otherwise the
        // following step would diverge, but crediting this action first would teach
        // the route that an unrelated scene was a successful continuation.
        val expectedNextSignature =
            active.steps.getOrNull(dispatchedIndex + 1)?.expectedStateSignature
                ?: dispatched.nextStateSignature
        val transitionDiverged = nextStateSignature != null &&
            expectedNextSignature != null &&
            visualSignatureDistance(expectedNextSignature, nextStateSignature) >
                MAX_ACTIVE_REPLAY_SIGNATURE_DISTANCE
        if (transitionDiverged) {
            // The action's immediate outcome is still a valid measurement even when
            // the observed destination does not match this route's expected edge.
            // Credit the action, but do not learn or retain the divergent transition.
            updatedSteps[dispatchedIndex] = dispatched.copy(
                measuredOutcomeSum = addFinite(dispatched.measuredOutcomeSum, measuredOutcome),
                measuredOutcomeSamples = incrementSampleCount(dispatched.measuredOutcomeSamples)
            )
            programs[skillId] = active.copy(
                steps = updatedSteps,
                updatedAtMs = System.currentTimeMillis()
            )
            pendingReplayOutcomeByGame[gameId] = addFinite(
                pendingReplayOutcomeByGame[gameId] ?: 0.0,
                measuredOutcome
            )
            pendingReplayStepsByGame[gameId] = incrementSampleCount(
                pendingReplayStepsByGame[gameId] ?: 0L
            )
            // A final divergent action has no later nextStep() call to close it.
            // For a middle step, nextStep() will observe the mismatch and finalize
            // this measured partial replay without crediting any later action.
            if (nextIndex >= active.steps.size) {
                finishMeasuredReplay(gameId, skillId)
                val trigger = activeTriggerByGame[gameId] ?: active.triggerSignature
                completedByTrigger.getOrPut(TriggerKey(gameId, trigger)) { mutableSetOf() }.add(skillId)
                clearActiveReplay(gameId)
            }
            return
        }
        updatedSteps[dispatchedIndex] = dispatched.copy(
            // Preserve a known route edge; only learn a destination when the route
            // did not yet contain one.
            nextStateSignature = dispatched.nextStateSignature ?: nextStateSignature,
            measuredOutcomeSum = addFinite(dispatched.measuredOutcomeSum, measuredOutcome),
            measuredOutcomeSamples = incrementSampleCount(dispatched.measuredOutcomeSamples)
        )
        programs[skillId] = active.copy(
            steps = updatedSteps,
            updatedAtMs = System.currentTimeMillis()
        )
        // Re-evaluate weak positions immediately as replay evidence arrives; the
        // alternative is still derived only from a directly measured matching edge.
        programs[skillId]?.let {
            deriveMeasuredStepAlternatives(gameId, it, buildMeasuredAlternativesByTransition(gameId))
        }
        val previousReplayOutcome = pendingReplayOutcomeByGame[gameId] ?: 0.0
        pendingReplayOutcomeByGame[gameId] =
            addFinite(previousReplayOutcome, measuredOutcome)
        pendingReplayStepsByGame[gameId] =
            incrementSampleCount(pendingReplayStepsByGame[gameId] ?: 0L)
        if (nextIndex >= active.steps.size) {
            // Commit the score only after a completed or otherwise measured replay.
            finishMeasuredReplay(gameId, skillId)
            val trigger = activeTriggerByGame[gameId] ?: active.triggerSignature
            completedByTrigger.getOrPut(TriggerKey(gameId, trigger)) { mutableSetOf() }.add(skillId)
            clearActiveReplay(gameId)
        }
    }

    /**
     * A transferred program starts with a lightweight inherited estimate. Each completed
     * target-game replay adds one local sample, progressively replacing that prior.
     */
    private fun skillScore(program: LearnedSkillProgram): Double {
        if (program.sourceSkillId == null && !program.derivedFromComposition) {
            return program.accumulatedOutcome / program.evidenceCount.coerceAtLeast(1L).toDouble()
        }
        val priorWeight = 2.0
        val localSamples = program.localOutcomeSamples.toDouble()
        val denominator = priorWeight + localSamples
        val localMean = if (localSamples > 0.0) {
            program.accumulatedOutcome / localSamples
        } else 0.0
        return (program.inheritedPriorOutcome * (priorWeight / denominator)) +
            (localMean * (localSamples / denominator))
    }

    /**
     * Combines the route-level estimate with measured feedback for its individual
     * steps. Step evidence gradually influences selection as it accumulates; routes
     * without step measurements retain their existing route-level ranking.
     */
    private fun selectionScore(program: LearnedSkillProgram): Double {
        val routeScore = skillScore(program)
        var weightedMean = 0.0
        var effectiveSamples = 0.0
        for (step in program.steps) {
            val immediateSamples = step.measuredOutcomeSamples.coerceAtLeast(0L).toDouble()
            val delayedSamples = step.delayedOutcomeSamples.coerceAtLeast(0L).toDouble()
            val immediateMean = if (immediateSamples > 0.0 && step.measuredOutcomeSum.isFinite()) {
                step.measuredOutcomeSum / immediateSamples
            } else 0.0
            val delayedMean = if (delayedSamples > 0.0 && step.delayedOutcomeSum.isFinite()) {
                step.delayedOutcomeSum / delayedSamples
            } else 0.0
            // Delayed credit has half the weight of a directly measured result, but
            // remains useful even when a step has not yet received an immediate sample.
            val delayedWeight = delayedSamples * 0.5
            val stepWeight = immediateSamples + delayedWeight
            if (stepWeight <= 0.0 || !stepWeight.isFinite()) continue
            val average = immediateMean * (immediateSamples / stepWeight) +
                delayedMean * (delayedWeight / stepWeight)
            if (!average.isFinite()) continue
            val nextCount = effectiveSamples + stepWeight
            if (!nextCount.isFinite() || nextCount <= 0.0) continue
            val oldWeight = effectiveSamples / nextCount
            val newWeight = stepWeight / nextCount
            // A normalized online mean avoids multiplying a large finite reward
            // by its sample count, which could overflow and discard valid evidence.
            weightedMean = weightedMean * oldWeight + average * newWeight
            effectiveSamples = nextCount
        }
        if (effectiveSamples <= 0.0 || !weightedMean.isFinite()) return routeScore
        // Delayed observations contribute fractional confidence, while direct
        // measurements retain full weight in the route's step-level estimate.
        // Confidence is measured against the whole route, not only the steps
        // that happened to receive feedback. A long route with one observed step
        // must not look as well-established as a short route with the same evidence.
        val confidence = effectiveSamples /
            (effectiveSamples + 2.0 * program.steps.size.coerceAtLeast(1).toDouble())
        return routeScore * (1.0 - confidence) + weightedMean * confidence
    }

    @Synchronized
    fun cancelPendingStep(gameId: String) {
        val index = activeStepByGame[gameId] ?: return
        if (index > 0) activeStepByGame[gameId] = index - 1
        pendingReplayDispatchByGame[gameId] = false
    }

    /**
     * Closes an interrupted replay using only outcomes that were already measured.
     * The unmeasured final action contributes nothing; earlier measured steps remain
     * useful evidence instead of being discarded with the technical interruption.
     */
    @Synchronized
    fun abandonReplay(gameId: String) {
        val skillId = activeSkillByGame[gameId]
        if (skillId != null) finishMeasuredReplay(gameId, skillId)
        clearActiveReplay(gameId)
    }

    private fun finishMeasuredReplay(gameId: String, skillId: String) {
        val measuredSteps = pendingReplayStepsByGame.remove(gameId) ?: 0L
        val measuredOutcome = pendingReplayOutcomeByGame.remove(gameId) ?: 0.0
        if (measuredSteps <= 0L) return
        val program = programs[skillId] ?: return
        programs[skillId] = program.copy(
            accumulatedOutcome = addFinite(program.accumulatedOutcome, measuredOutcome),
            uses = incrementSampleCount(program.uses),
            evidenceCount = if (program.derivedFromComposition) program.evidenceCount
                else incrementSampleCount(program.evidenceCount),
            localOutcomeSamples = if (program.sourceSkillId != null || program.derivedFromComposition) {
                incrementSampleCount(program.localOutcomeSamples)
            } else program.localOutcomeSamples,
            updatedAtMs = System.currentTimeMillis()
        )
    }

    private fun clearActiveReplay(gameId: String) {
        activeSkillByGame.remove(gameId)
        activeStepByGame.remove(gameId)
        activeTriggerByGame.remove(gameId)
        pendingReplayOutcomeByGame.remove(gameId)
        pendingReplayStepsByGame.remove(gameId)
        pendingReplayDispatchByGame.remove(gameId)
    }

    @Synchronized
    fun observe(
        gameId: String,
        stateSignature: Long,
        action: ActionType,
        continuousAction: FloatArray,
        measuredOutcome: Double,
        stateChanged: Boolean,
        nextStateSignature: Long? = null
    ) {
        if (!measuredOutcome.isFinite()) return
        val history = recent.getOrPut(gameId) { mutableListOf() }
        // A later visual result can be caused by several preceding controls. Keep
        // a short, decaying eligibility trace so downstream progress informs earlier
        // actions without replacing their own immediate measured outcome.
        if (measuredOutcome != 0.0) {
            val traceDepth = 4
            val traceDecay = 0.55
            val traceStart = (history.size - traceDepth).coerceAtLeast(0)
            var expectedFollowingState = stateSignature
            for (index in history.lastIndex downTo traceStart) {
                val prior = history[index]
                // Never propagate credit across a broken or ambiguous visual transition.
                if (prior.step.nextStateSignature == null ||
                    prior.step.nextStateSignature != expectedFollowingState
                ) break
                val distance = history.lastIndex - index + 1
                val credit = measuredOutcome * Math.pow(traceDecay, distance.toDouble())
                val oldSum = prior.step.delayedOutcomeSum.takeIf { it.isFinite() } ?: 0.0
                val combined = addFinite(oldSum, credit)
                val samples = prior.step.delayedOutcomeSamples.coerceAtLeast(0L)
                history[index] = prior.copy(step = prior.step.copy(
                    delayedOutcomeSum = combined,
                    delayedOutcomeSamples = incrementSampleCount(samples)
                ))
                expectedFollowingState = prior.stateSignature
            }
        }
        history += ObservedStep(
            stateSignature,
            LearnedSkillStep(
                action,
                continuousAction.take(4).map { if (it.isFinite()) it else 0f },
                stateSignature,
                nextStateSignature
            ),
            measuredOutcome
        )
        // Keep successful state transitions together as a reusable route.
        // A no-progress observation closes the current sequence; periodic/session
        // flushes also persist an unfinished route without imposing a fixed length.
        if (!stateChanged && history.isNotEmpty()) {
            recordSequence(gameId, history)
            history.clear()
        }
    }

    @Synchronized
    fun flushPending(gameId: String? = null): Int {
        val targets = if (gameId == null) recent.keys.toList() else listOf(gameId)
        var count = 0
        for (id in targets) {
            compositionCheckpointGames.add(id)
            val history = recent[id] ?: continue
            if (history.isNotEmpty()) {
                recordSequence(id, history)
                history.clear()
                count++
            }
        }
        return count
    }

    private fun recordSequence(gameId: String, history: List<ObservedStep>) {
        if (history.isEmpty()) return
        val learned = buildProgram(gameId, history)
        val old = programs[learned.skillId]
        programs.remove(PENDING_SNAPSHOT_PREFIX + learned.skillId)
        programs[learned.skillId] = if (old == null) learned else old.copy(
            // Repeated observations of the same deterministic route must accumulate
            // per-step evidence instead of replacing it with the latest single sample.
            steps = learned.steps.mapIndexed { index, current ->
                val previous = old.steps.getOrNull(index)
                if (previous == null || previous.action != current.action ||
                    previous.expectedStateSignature != current.expectedStateSignature ||
                    previous.nextStateSignature != current.nextStateSignature
                ) {
                    current
                } else {
                    val combinedSum = addFinite(previous.measuredOutcomeSum, current.measuredOutcomeSum)
                    current.copy(
                        measuredOutcomeSum = combinedSum,
                        measuredOutcomeSamples = incrementSampleCount(
                            previous.measuredOutcomeSamples.coerceAtLeast(0L),
                            current.measuredOutcomeSamples.coerceAtLeast(0L)
                        ),
                        delayedOutcomeSum = addFinite(previous.delayedOutcomeSum, current.delayedOutcomeSum),
                        delayedOutcomeSamples = incrementSampleCount(
                            previous.delayedOutcomeSamples, current.delayedOutcomeSamples
                        )
                    )
                }
            },
            accumulatedOutcome = addFinite(old.accumulatedOutcome, learned.accumulatedOutcome),
            evidenceCount = incrementSampleCount(old.evidenceCount),
            updatedAtMs = System.currentTimeMillis()
        )


        // A matching route observed in this target game is the calibration evidence.
        // Source-game signatures and continuous controls are never reused.
        if (skillScore(learned) > 0.0 &&
            learned.steps.all { it.expectedStateSignature != null && it.nextStateSignature != null }
        ) {
            val observedActions = learned.steps.map { it.action }
            programs.values
                .filter { candidate ->
                    candidate.gameId == gameId &&
                        candidate.sourceSkillId != null &&
                        candidate.targetCalibrationSamples == 0L &&
                        candidate.triggerSignature == learned.triggerSignature &&
                        candidate.steps.map { it.action } == observedActions
                }
                .forEach { candidate ->
                    calibrateTransferredSkill(candidate.skillId, learned.steps)
                }
        }

        // Cross-game transfer is attempted only after a complete, positive target-game
        // route has been measured. Its observed transitions calibrate the new variant
        // immediately, avoiding one speculative copy per transient frame signature.
        if (skillScore(learned) > 0.0) {
            transferSuccessfulSkillsToGame(gameId, learned.steps)
        }

        // Recombine at any measured intermediate transition, including a previously
        // measured composite. This lets a route grow across later observations instead
        // of stopping permanently at two source segments. The component snapshot is
        // taken before generation, so composites created in this pass cannot recursively
        // multiply within the same observation.
        // Index continuations by their measured entry state to avoid all-pairs scanning.
        // Uncalibrated transfers are hypotheses, not valid composition ingredients.
        val components = programs.values.filter { program ->
            program.gameId == gameId &&
                program.steps.isNotEmpty() &&
                (program.sourceSkillId == null || program.targetCalibrationSamples > 0L) &&
                // A composite/fragment is only a hypothesis until its own replay has
                // produced local evidence. Do not recursively compose inherited priors
                // into longer speculative chains without testing the intermediate skill.
                (!program.derivedFromComposition ||
                    program.localOutcomeSamples > 0L || gameId in compositionCheckpointGames) &&
                program.steps.all { it.expectedStateSignature != null && it.nextStateSignature != null } &&
                skillScore(program).isFinite() && skillScore(program) > 0.0
        }
        val continuationsByTrigger = components.groupBy { it.triggerSignature }
        for (prefix in components) {
            for ((edgeIndex, edge) in prefix.steps.withIndex()) {
                val nextState = edge.nextStateSignature ?: continue
                for (continuation in continuationsByTrigger[nextState].orEmpty()) {
                    if (continuation.skillId == prefix.skillId) continue
                    composeAtMeasuredTransition(gameId, prefix, edgeIndex, continuation)
                }
            }
        }
        // Preserve useful continuations as independently replayable skills. This lets
        // later visits start from an intermediate state without replaying the old prefix.
        extractReusableSuffixes(gameId, learned)
        extractSharedSingleStepFragments(gameId)
        // A newly measured route can provide the missing state-matched alternative
        // for an older weak route. Revisit direct routes, but never recursively derive
        // from hypotheses generated in this same pass.
        // Build the measured alternative pool once for this observation. Re-scanning
        // and flattening every direct route for each route made this pass quadratic in
        // the number of learned routes before any state matching was attempted.
        val measuredAlternativesByTransition = buildMeasuredAlternativesByTransition(gameId)
        programs.values
            .filter { it.gameId == gameId && !it.derivedFromComposition }
            .forEach { route ->
                deriveMeasuredStepAlternatives(gameId, route, measuredAlternativesByTransition)
            }
    }

    /**
     * Creates a local route alternative when a step has repeatedly measured
     * negative outcomes and another directly observed step connects the exact
     * same visual entry and exit states with a better measured result.
     *
     * The source route is never modified. Derived routes start without direct
     * replay evidence and are eligible only in this game until replayed locally.
     */
    private fun deriveMeasuredStepAlternatives(
        gameId: String,
        route: LearnedSkillProgram,
        measuredAlternativesByTransition: Map<Pair<Long, Long>, List<Pair<String, LearnedSkillStep>>>
    ) {
        if (route.gameId != gameId || route.steps.isEmpty()) return

        route.steps.forEachIndexed { index, weakStep ->
            if (weakStep.measuredOutcomeSamples < 2L ||
                !weakStep.measuredOutcomeSum.isFinite() ||
                weakStep.expectedStateSignature == null ||
                weakStep.nextStateSignature == null
            ) return@forEachIndexed
            val weakMean = weakStep.measuredOutcomeSum / weakStep.measuredOutcomeSamples.toDouble()
            if (weakMean >= 0.0) return@forEachIndexed

            measuredAlternativesByTransition[
                weakStep.expectedStateSignature!! to weakStep.nextStateSignature!!
            ].orEmpty()
                .asSequence()
                .filter { (sourceSkillId, alternative) ->
                    sourceSkillId != route.skillId &&
                        alternative.action != weakStep.action &&
                        alternative.measuredOutcomeSum / alternative.measuredOutcomeSamples.toDouble() > weakMean
                }
                .map { it.second }
                .forEach { alternative ->
                    val replaced = route.steps.toMutableList()
                    replaced[index] = alternative.copy(
                        // Keep the alternative's own measured evidence for ranking,
                        // while preserving the exact state-bound transition.
                        expectedStateSignature = weakStep.expectedStateSignature,
                        nextStateSignature = weakStep.nextStateSignature
                    )
                    var connected = true
                    for (stepIndex in replaced.indices) {
                        val step = replaced[stepIndex]
                        if (step.expectedStateSignature == null || step.nextStateSignature == null ||
                            (stepIndex > 0 && replaced[stepIndex - 1].nextStateSignature != step.expectedStateSignature)
                        ) {
                            connected = false
                            break
                        }
                    }
                    if (!connected) return@forEach

                    val history = replaced.map { step ->
                        ObservedStep(step.expectedStateSignature!!, step, 0.0)
                    }
                    val generated = buildProgram(gameId, history)
                    val alternativeId = "repair_" + generated.skillId
                    if (alternativeId == route.skillId || programs.containsKey(alternativeId)) {
                        return@forEach
                    }
                    val alternativeMean = alternative.measuredOutcomeSum /
                        alternative.measuredOutcomeSamples.toDouble()
                    programs[alternativeId] = generated.copy(
                        skillId = alternativeId,
                        accumulatedOutcome = 0.0,
                        evidenceCount = 0L,
                        inheritedPriorOutcome = alternativeMean,
                        localOutcomeSamples = 0L,
                        derivedFromComposition = true,
                        derivedFromSkillId = route.skillId,
                        updatedAtMs = System.currentTimeMillis()
                    )
                }
        }
    }

    /**
     * Extracts every contiguous, measured sub-route of at least two steps.
     * Shared fragments become reusable building blocks for later recombination.
     * Their initial value is prorated by the fraction of the parent route covered;
     * incomplete or cyclic visual traces are ignored.
     */
    private fun extractReusableSuffixes(gameId: String, route: LearnedSkillProgram) {
        if (route.steps.size < 2) return
        val parentScore = skillScore(route)
        if (!parentScore.isFinite() || parentScore <= 0.0) return

        for (start in route.steps.indices) {
            val first = route.steps[start]
            val firstFrom = first.expectedStateSignature ?: continue
            val firstTo = first.nextStateSignature ?: continue
            val visitedStates = mutableSetOf(firstFrom)
            if (!visitedStates.add(firstTo)) continue
            var expectedFrom = firstTo

            // Extend each start position incrementally. Rechecking the entire prefix
            // for every end made validation cubic in route length; each edge is now
            // validated once per start while preserving the same contiguous fragments.
            for (endExclusive in (start + 2)..route.steps.size) {
                if (endExclusive > start + 2) {
                    val edge = route.steps[endExclusive - 1]
                    val from = edge.expectedStateSignature
                    val to = edge.nextStateSignature
                    if (from == null || to == null || from != expectedFrom ||
                        !visitedStates.add(to)
                    ) break
                    expectedFrom = to
                }
                val fragment = route.steps.subList(start, endExclusive)
                val history = fragment.map { step ->
                    ObservedStep(
                        stateSignature = step.expectedStateSignature!!,
                        step = step,
                        outcome = 0.0
                    )
                }
                val generated = buildProgram(gameId, history)
                val fragmentProgram = generated.copy(
                    skillId = "fragment_" + generated.skillId,
                    // A fragment inherits a prorated prior from its parent route.
                    // It is not a new observation until the fragment is replayed itself.
                    accumulatedOutcome = 0.0,
                    evidenceCount = 0L,
                    inheritedPriorOutcome = parentScore *
                        fragment.size.toDouble() / route.steps.size.toDouble(),
                    localOutcomeSamples = 0L,
                    derivedFromComposition = true,
                    derivedFromSkillId = route.skillId,
                    updatedAtMs = System.currentTimeMillis()
                )
                val previous = programs[fragmentProgram.skillId]
                if (previous == null) {
                    programs[fragmentProgram.skillId] = fragmentProgram.copy(
                        contributingSkillIds = setOf(route.skillId)
                    )
                } else {
                    val contributors = (previous.contributingSkillIds +
                        listOfNotNull(previous.derivedFromSkillId) + route.skillId).toSet()
                    // Multi-step fragments retain the original parent prior. Their
                    // component routes remain available separately; merging their full
                    // rewards here would count overlapping downstream outcomes twice.
                    programs[fragmentProgram.skillId] = previous.copy(
                        contributingSkillIds = contributors,
                        updatedAtMs = fragmentProgram.updatedAtMs
                    )
                }
            }
        }
    }

    /**
     * A single measured transition becomes a reusable fragment only after two
     * distinct directly observed parent routes contain the same exact edge.
     * Repeated observations of one parent update that parent's route evidence,
     * but are never counted as a second source of fragment evidence.
     */
    private fun extractSharedSingleStepFragments(gameId: String) {
        val parents = programs.values.filter { parent ->
            parent.gameId == gameId && parent.sourceSkillId == null &&
                !parent.derivedFromComposition && parent.steps.isNotEmpty() &&
                skillScore(parent).isFinite() && skillScore(parent) > 0.0
        }
        val grouped = linkedMapOf<String, MutableList<Pair<LearnedSkillProgram, LearnedSkillStep>>>()
        for (parent in parents) {
            for (step in parent.steps) {
                if (step.expectedStateSignature == null || step.nextStateSignature == null) continue
                val generated = buildProgram(
                    gameId,
                    listOf(ObservedStep(step.expectedStateSignature, step, 0.0))
                )
                val fragmentId = "fragment_" + generated.skillId
                grouped.getOrPut(fragmentId) { mutableListOf() }.add(parent to step)
            }
        }

        for ((fragmentId, entries) in grouped) {
            val distinctParents = entries.distinctBy { it.first.skillId }
            if (distinctParents.size < 2) continue
            val existing = programs[fragmentId]
            val knownParents = existing?.contributingSkillIds.orEmpty()
            val newParents = distinctParents.filter { it.first.skillId !in knownParents }
            if (existing != null && newParents.isEmpty()) continue
            val evidenceEntries = if (existing == null) distinctParents else newParents
            val seedStep = evidenceEntries.first().second
            val measuredSum = evidenceEntries.fold(0.0) { total, (_, step) ->
                addFinite(total, step.measuredOutcomeSum)
            }
            val delayedSum = evidenceEntries.fold(0.0) { total, (_, step) ->
                addFinite(total, step.delayedOutcomeSum)
            }
            fun saturatedTotal(values: List<Long>): Long = values.fold(0L) { total, value ->
                incrementSampleCount(total, value.coerceAtLeast(0L))
            }
            val mergedStep = seedStep.copy(
                measuredOutcomeSum = measuredSum.takeIf { it.isFinite() } ?: 0.0,
                measuredOutcomeSamples = saturatedTotal(evidenceEntries.map { it.second.measuredOutcomeSamples }),
                delayedOutcomeSum = delayedSum.takeIf { it.isFinite() } ?: 0.0,
                delayedOutcomeSamples = saturatedTotal(evidenceEntries.map { it.second.delayedOutcomeSamples })
            )
            val inherited = evidenceEntries.fold(0.0) { total, (parent, _) ->
                addFinite(total, skillScore(parent) / parent.steps.size.coerceAtLeast(1).toDouble())
            }
            val contributors = (knownParents + distinctParents.map { it.first.skillId }).toSet()
            if (existing == null) {
                val generated = buildProgram(
                    gameId,
                    listOf(ObservedStep(mergedStep.expectedStateSignature!!, mergedStep, 0.0))
                )
                programs[fragmentId] = generated.copy(
                    skillId = fragmentId,
                    accumulatedOutcome = 0.0,
                    evidenceCount = 0L,
                    inheritedPriorOutcome = inherited,
                    localOutcomeSamples = 0L,
                    derivedFromComposition = true,
                    derivedFromSkillId = distinctParents.first().first.skillId,
                    contributingSkillIds = contributors,
                    updatedAtMs = System.currentTimeMillis()
                )
            } else {
                val oldStep = existing.steps.singleOrNull() ?: continue
                val combinedMeasured = addFinite(oldStep.measuredOutcomeSum, mergedStep.measuredOutcomeSum)
                val combinedDelayed = addFinite(oldStep.delayedOutcomeSum, mergedStep.delayedOutcomeSum)
                val mergedExistingStep = oldStep.copy(
                    measuredOutcomeSum = combinedMeasured.takeIf { it.isFinite() } ?: oldStep.measuredOutcomeSum,
                    measuredOutcomeSamples = incrementSampleCount(
                        oldStep.measuredOutcomeSamples, mergedStep.measuredOutcomeSamples
                    ),
                    delayedOutcomeSum = combinedDelayed.takeIf { it.isFinite() } ?: oldStep.delayedOutcomeSum,
                    delayedOutcomeSamples = incrementSampleCount(
                        oldStep.delayedOutcomeSamples, mergedStep.delayedOutcomeSamples
                    )
                )
                programs[fragmentId] = existing.copy(
                    steps = listOf(mergedExistingStep),
                    inheritedPriorOutcome = addFinite(existing.inheritedPriorOutcome, inherited),
                    contributingSkillIds = contributors,
                    updatedAtMs = System.currentTimeMillis()
                )
            }
        }
    }

    /**
     * Builds a new alternative from the prefix of one route and another route whose
     * trigger matches a measured intermediate state. Every edge must be observed and
     * the resulting state trace must be continuous and acyclic.
     */
    private fun composeAtMeasuredTransition(
        gameId: String,
        prefixRoute: LearnedSkillProgram,
        prefixEdgeIndex: Int,
        continuation: LearnedSkillProgram
    ) {
        if (prefixRoute.gameId != gameId || continuation.gameId != gameId ||
            prefixRoute.sourceSkillId?.let { prefixRoute.targetCalibrationSamples == 0L } == true ||
            continuation.sourceSkillId?.let { continuation.targetCalibrationSamples == 0L } == true
        ) return
        val continuationScore = skillScore(continuation)
        val prefixScore = skillScore(prefixRoute)
        if (!continuationScore.isFinite() || !prefixScore.isFinite() ||
            continuationScore <= 0.0 || prefixScore <= 0.0
        ) return

        if (prefixEdgeIndex !in prefixRoute.steps.indices) return
        val edge = prefixRoute.steps[prefixEdgeIndex]
        if (edge.nextStateSignature != continuation.triggerSignature) return
        val joined = prefixRoute.steps.take(prefixEdgeIndex + 1) + continuation.steps
        if (joined.isEmpty()) return
        val trigger = joined.first().expectedStateSignature ?: return
        if (trigger != prefixRoute.triggerSignature) return

        val trace = mutableListOf<Long>()
        val visitedStates = mutableSetOf<Long>()
        for (step in joined) {
            val from = step.expectedStateSignature ?: return
            val to = step.nextStateSignature ?: return
            if (trace.isNotEmpty() && trace.last() != from) return
            if (trace.isEmpty()) {
                trace += from
                visitedStates += from
            }
            // Keep ordered trace for adjacency checks, and a hash set for constant-time
            // cycle detection instead of repeatedly scanning every earlier state.
            if (!visitedStates.add(to)) return
            trace += to
        }

        val history = joined.map { step ->
            ObservedStep(
                stateSignature = step.expectedStateSignature!!,
                step = step,
                outcome = 0.0
            )
        }
        val generated = buildProgram(gameId, history)
        val composite = generated.copy(
            skillId = "compose_" + generated.skillId,
            triggerSignature = trigger,
            // A composite is a hypothesis: keep inherited value separate from
            // direct replay outcomes so repeated composition cannot manufacture evidence.
            accumulatedOutcome = 0.0,
            evidenceCount = 0L,
            inheritedPriorOutcome = minOf(prefixScore, continuationScore),
            localOutcomeSamples = 0L,
            derivedFromComposition = true,
            derivedFromSkillId = prefixRoute.skillId,
            secondaryDerivedFromSkillId = continuation.skillId,
            updatedAtMs = System.currentTimeMillis()
        )
        // The deterministic ID already identifies this exact composed route.
        // If it exists, preserve its complete replay evidence and learned metadata:
        // rebuilding from source components must never overwrite newer local outcomes.
        if (!programs.containsKey(composite.skillId)) {
            programs[composite.skillId] = composite
        }
    }

    private fun buildProgram(gameId: String, history: List<ObservedStep>): LearnedSkillProgram {
        val trigger = history.first().stateSignature
        val steps = history.map { observed ->
            val previousSamples = observed.step.measuredOutcomeSamples.coerceAtLeast(0L)
            val previousSum = observed.step.measuredOutcomeSum.takeIf { it.isFinite() } ?: 0.0
            if (previousSamples > 0L) {
                // A restored pending snapshot already contains this observation.
                // Do not count it again when the unfinished route is finalized.
                observed.step.copy(
                    measuredOutcomeSum = previousSum,
                    measuredOutcomeSamples = previousSamples
                )
            } else {
                observed.step.copy(
                    measuredOutcomeSum = addFinite(previousSum, observed.outcome),
                    measuredOutcomeSamples = 1L,
                    delayedOutcomeSum = observed.step.delayedOutcomeSum,
                    delayedOutcomeSamples = observed.step.delayedOutcomeSamples
                )
            }
        }
        val id = buildString {
            append(gameId)
            append('_')
            append(trigger.toULong().toString(16))
            append('_')
            append(steps.joinToString("_") { step ->
                val controls = step.continuousAction.joinToString(",") { value ->
                    (value * 20f).roundToInt().toString(16)
                }
                "${step.action.index.toString(16)}[$controls]@${step.expectedStateSignature ?: 0L}>${step.nextStateSignature ?: 0L}"
            })
        }
        return LearnedSkillProgram(
            skillId = id,
            gameId = gameId,
            triggerSignature = trigger,
            steps = steps,
            accumulatedOutcome = history.fold(0.0) { total, observed ->
                addFinite(total, observed.outcome)
            }
        )
    }
}
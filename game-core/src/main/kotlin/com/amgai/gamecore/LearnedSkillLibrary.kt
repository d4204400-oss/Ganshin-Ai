package com.amgai.gamecore

import com.amgai.aicore.ActionType
import kotlin.math.roundToInt

/**
 * A reusable behavior discovered from observed gameplay.
 *
 * A skill is data, not generated executable code: it composes actions already understood by
 * the active game's dispatcher and preserves the continuous control values observed with them.
 */
data class LearnedSkillStep(
    val action: ActionType,
    val continuousAction: List<Float> = emptyList(),
    val expectedStateSignature: Long? = null
)

data class LearnedSkillProgram(
    val skillId: String,
    val gameId: String,
    val triggerSignature: Long,
    val steps: List<LearnedSkillStep>,
    val accumulatedOutcome: Double,
    val uses: Long = 0L,
    val updatedAtMs: Long = System.currentTimeMillis()
)

/**
 * Open-ended skill composition library.
 *
 * Successful action sequences become reusable programs. New programs are added as experience
 * arrives; existing programs accumulate outcome information and use counts. No task catalogue,
 * fixed objective list, or predefined skill names are required.
 */
class LearnedSkillLibrary {
    private data class ObservedStep(
        val stateSignature: Long,
        val step: LearnedSkillStep,
        val outcome: Double
    )

    private val programs = linkedMapOf<String, LearnedSkillProgram>()
    private val recent = linkedMapOf<String, MutableList<ObservedStep>>()
    private val activeSkillByGame = mutableMapOf<String, String>()
    private val activeStepByGame = mutableMapOf<String, Int>()
    private val currentTriggerByGame = mutableMapOf<String, Long>()
    private val completedSkillsByGame = mutableMapOf<String, MutableSet<String>>()

    @Synchronized
    fun restore(items: Collection<LearnedSkillProgram>) {
        programs.clear()
        recent.clear()
        items.forEach { programs[it.skillId] = it }
        activeSkillByGame.clear()
        activeStepByGame.clear()
        currentTriggerByGame.clear()
        completedSkillsByGame.clear()
    }

    @Synchronized
    fun snapshot(): List<LearnedSkillProgram> = programs.values.toList()

    @Synchronized
    fun size(): Int = programs.size

    /** Returns the next step of a matching skill, or null when the policy acts freely. */
    @Synchronized
    fun nextStep(gameId: String, stateSignature: Long): LearnedSkillStep? {
        val activeId = activeSkillByGame[gameId]
        val active = activeId?.let(programs::get)
        if (active != null) {
            val index = activeStepByGame[gameId] ?: 0
            val step = active.steps.getOrNull(index)
            if (step != null) {
                if (step.expectedStateSignature == null || step.expectedStateSignature == stateSignature) {
                    activeStepByGame[gameId] = index + 1
                    return step
                }
                // The observed scene no longer matches the next learned step: abandon this
                // sequence and let the live policy choose an action for the new scene.
                completedSkillsByGame.getOrPut(gameId) { mutableSetOf() }.add(active.skillId)
            } else {
                programs[active.skillId] = active.copy(uses = active.uses + 1, updatedAtMs = System.currentTimeMillis())
                completedSkillsByGame.getOrPut(gameId) { mutableSetOf() }.add(active.skillId)
            }
        }
        activeSkillByGame.remove(gameId)
        activeStepByGame.remove(gameId)
        if (currentTriggerByGame[gameId] != stateSignature) {
            currentTriggerByGame[gameId] = stateSignature
            completedSkillsByGame[gameId] = mutableSetOf()
        }
        val completedForTrigger = completedSkillsByGame[gameId].orEmpty()
        val candidate = programs.values.asSequence().filter {
            it.gameId == gameId && it.triggerSignature == stateSignature &&
                it.steps.isNotEmpty() && it.skillId !in completedForTrigger
        }.maxByOrNull { it.accumulatedOutcome / (it.uses + 1.0) } ?: return null
        activeSkillByGame[gameId] = candidate.skillId
        activeStepByGame[gameId] = 1
        return candidate.steps.first()
    }
    /** Return an unexecuted skill step to the active sequence when dispatch did not occur. */
    @Synchronized
    fun cancelPendingStep(gameId: String) {
        val index = activeStepByGame[gameId] ?: return
        if (index > 0) activeStepByGame[gameId] = index - 1
    }

    /**
     * Learn a new composition from consecutive observed actions. A sequence is retained when
     * its measured outcomes contain useful progress; failed sequences remain experience, not skills.
     */
    @Synchronized
    fun observe(
        gameId: String,
        stateSignature: Long,
        action: ActionType,
        continuousAction: FloatArray,
        measuredOutcome: Double,
        stateChanged: Boolean
    ) {
        if (!measuredOutcome.isFinite()) return
        val history = recent.getOrPut(gameId) { mutableListOf() }
        history += ObservedStep(
            stateSignature,
            LearnedSkillStep(action, continuousAction.take(4).map { if (it.isFinite()) it else 0f }, stateSignature),
            measuredOutcome
        )
        if (stateChanged && history.isNotEmpty()) {
            recordSequence(gameId, history)
            history.clear()
        }
    }

    /**
     * Finalizes the currently observed partial sequence before a save, game switch, or shutdown.
     * This preserves learning gathered between visible state transitions without imposing a
     * fixed sequence length or discarding the unfinished experience.
     */
    @Synchronized
    fun flushPending(gameId: String? = null): Int {
        val targets = if (gameId == null) recent.keys.toList() else listOf(gameId)
        var finalized = 0
        for (id in targets) {
            val history = recent[id] ?: continue
            if (history.isNotEmpty()) {
                recordSequence(id, history)
                history.clear()
                finalized++
            }
        }
        return finalized
    }

    private fun recordSequence(gameId: String, history: List<ObservedStep>) {
        if (history.isEmpty()) return
        val signature = history.first().stateSignature
        val steps = history.map { it.step }
        val id = buildString {
            append(gameId)
            append('_')
            append(signature.toULong().toString(16))
            append('_')
            append(steps.joinToString("_") { step ->
                val continuousSignature = step.continuousAction.joinToString(",") { value ->
                    // Quantize to 0.05 increments: ignore tiny frame noise but retain distinct steering.
                    (value * 20f).roundToInt().toString(16)
                }
                "${step.action.index.toString(16)}[$continuousSignature]@${step.expectedStateSignature ?: 0L}"
            })
        }
        val outcome = history.sumOf { it.outcome }
        val old = programs[id]
        programs[id] = if (old == null) {
            LearnedSkillProgram(id, gameId, signature, steps, outcome)
        } else {
            old.copy(
                steps = steps,
                accumulatedOutcome = old.accumulatedOutcome + outcome,
                updatedAtMs = System.currentTimeMillis()
            )
        }
    }
}

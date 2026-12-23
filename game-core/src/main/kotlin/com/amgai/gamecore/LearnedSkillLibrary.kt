package com.amgai.gamecore

import com.amgai.aicore.ActionType

/**
 * A reusable behavior discovered from observed gameplay.
 *
 * A skill is data, not generated executable code: it composes actions already understood by
 * the active game's dispatcher and preserves the continuous control values observed with them.
 */
data class LearnedSkillStep(
    val action: ActionType,
    val continuousAction: List<Float> = emptyList()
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
    private var activeSkillId: String? = null
    private var activeStepIndex: Int = 0

    @Synchronized
    fun restore(items: Collection<LearnedSkillProgram>) {
        items.forEach { programs[it.skillId] = it }
        activeSkillId = null
        activeStepIndex = 0
    }

    @Synchronized
    fun snapshot(): List<LearnedSkillProgram> = programs.values.toList()

    @Synchronized
    fun size(): Int = programs.size

    /** Returns the next step of a matching skill, or null when the policy acts freely. */
    @Synchronized
    fun nextStep(gameId: String, stateSignature: Long): LearnedSkillStep? {
        val active = activeSkillId?.let(programs::get)
        if (active != null && active.gameId == gameId) {
            val step = active.steps.getOrNull(activeStepIndex)
            if (step != null) {
                activeStepIndex++
                if (activeStepIndex >= active.steps.size) {
                    programs[active.skillId] = active.copy(uses = active.uses + 1, updatedAtMs = System.currentTimeMillis())
                    activeSkillId = null
                    activeStepIndex = 0
                }
                return step
            }
        }
        activeSkillId = null
        activeStepIndex = 0
        val candidate = programs.values
            .asSequence()
            .filter { it.gameId == gameId && it.triggerSignature == stateSignature && it.steps.isNotEmpty() }
            .maxByOrNull { it.accumulatedOutcome / (it.uses + 1.0) }
            ?: return null
        activeSkillId = candidate.skillId
        activeStepIndex = 1
        if (candidate.steps.size == 1) {
            programs[candidate.skillId] = candidate.copy(uses = candidate.uses + 1, updatedAtMs = System.currentTimeMillis())
            activeSkillId = null
            activeStepIndex = 0
        }
        return candidate.steps.first()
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
            LearnedSkillStep(action, continuousAction.take(4).map { if (it.isFinite()) it else 0f }),
            measuredOutcome
        )
        if (history.size > 6) history.removeAt(0)

        if (history.size >= 3 && (history.takeLast(3).sumOf { it.outcome } > 0.02 || stateChanged)) {
            val sequence = history.takeLast(3)
            val signature = sequence.first().stateSignature
            val steps = sequence.map { it.step }
            val id = buildString {
                append(gameId)
                append('_')
                append(signature.toULong().toString(16))
                append('_')
                append(steps.joinToString("") { it.action.index.toString(16) })
            }
            val outcome = sequence.sumOf { it.outcome }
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
}

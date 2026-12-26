package com.amgai.devengine

/**
 * A concrete, observed development gap. Signals describe missing AMGAI capabilities;
 * they never authorize access to another app's private data or Android permissions.
 */
enum class CapabilityGapKind {
    CODE_GENERATION_UNAVAILABLE,
    CODE_REFACTORING_UNAVAILABLE,
    SANDBOX_TESTING_UNAVAILABLE,
    APPROVED_SCREEN_ANALYSIS_UNAVAILABLE,
    LOCAL_LEARNING_UNAVAILABLE,
    USER_APPROVAL_REQUIRED,
    ANDROID_PERMISSION_REQUIRED
}

data class CapabilityGapSignal(
    val kind: CapabilityGapKind,
    val evidence: String
)

/**
 * Converts structured runtime/build diagnostics into persistent capability proposals.
 * Duplicate signals are naturally deduplicated by CapabilityEvolutionManager.propose().
 */
class CapabilityGapDetector(
    private val engine: AutonomousDevEngine
) {
    fun detectAndPropose(signals: List<CapabilityGapSignal>): List<CapabilityProposal> =
        signals.mapNotNull { signal ->
            val evidence = signal.evidence.trim().take(350)
            if (evidence.isBlank()) return@mapNotNull null

            val (id, description, scope) = when (signal.kind) {
                CapabilityGapKind.CODE_GENERATION_UNAVAILABLE -> Triple(
                    "evolution.gap.code-generation",
                    "Code generation capability gap: $evidence",
                    CapabilityScope.WORKSPACE_INTERNAL
                )
                CapabilityGapKind.CODE_REFACTORING_UNAVAILABLE -> Triple(
                    "evolution.gap.code-refactoring",
                    "Code refactoring capability gap: $evidence",
                    CapabilityScope.WORKSPACE_INTERNAL
                )
                CapabilityGapKind.SANDBOX_TESTING_UNAVAILABLE -> Triple(
                    "evolution.gap.sandbox-testing",
                    "Sandbox testing capability gap: $evidence",
                    CapabilityScope.WORKSPACE_INTERNAL
                )
                CapabilityGapKind.APPROVED_SCREEN_ANALYSIS_UNAVAILABLE -> Triple(
                    "evolution.gap.approved-screen-analysis",
                    "Approved visible-screen analysis gap: $evidence",
                    CapabilityScope.USER_APPROVAL_REQUIRED
                )
                CapabilityGapKind.LOCAL_LEARNING_UNAVAILABLE -> Triple(
                    "evolution.gap.local-learning",
                    "Local learning capability gap: $evidence",
                    CapabilityScope.WORKSPACE_INTERNAL
                )
                CapabilityGapKind.USER_APPROVAL_REQUIRED -> Triple(
                    "evolution.gap.user-approval",
                    "User approval workflow gap: $evidence",
                    CapabilityScope.USER_APPROVAL_REQUIRED
                )
                CapabilityGapKind.ANDROID_PERMISSION_REQUIRED -> Triple(
                    "evolution.gap.android-permission",
                    "Android system permission workflow gap: $evidence",
                    CapabilityScope.ANDROID_SYSTEM_PERMISSION
                )
            }
            engine.proposeCapabilityForGap(id, description, scope)
        }.distinctBy { it.id }
}

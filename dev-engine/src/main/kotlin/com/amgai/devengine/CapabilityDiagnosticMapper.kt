package com.amgai.devengine

/**
 * Stable diagnostic codes emitted by build/runtime adapters.
 * The mapper deliberately consumes structured codes, never guesses from arbitrary stack traces.
 */
enum class CapabilityDiagnosticCode {
    CODE_GENERATION_BLOCKED,
    CODE_REFACTORING_BLOCKED,
    SANDBOX_RUNNER_UNAVAILABLE,
    APPROVED_SCREEN_CAPTURE_UNAVAILABLE,
    LOCAL_LEARNING_UNAVAILABLE,
    USER_APPROVAL_MISSING,
    ANDROID_PERMISSION_MISSING
}

data class CapabilityDiagnostic(
    val code: CapabilityDiagnosticCode,
    val message: String
)

/** Converts adapter-owned diagnostics into reviewable capability-gap signals. */
class CapabilityDiagnosticMapper {
    fun toGapSignals(diagnostics: List<CapabilityDiagnostic>): List<CapabilityGapSignal> =
        diagnostics.mapNotNull { diagnostic ->
            val message = diagnostic.message.trim().take(350)
            if (message.isBlank()) return@mapNotNull null
            val kind = when (diagnostic.code) {
                CapabilityDiagnosticCode.CODE_GENERATION_BLOCKED ->
                    CapabilityGapKind.CODE_GENERATION_UNAVAILABLE
                CapabilityDiagnosticCode.CODE_REFACTORING_BLOCKED ->
                    CapabilityGapKind.CODE_REFACTORING_UNAVAILABLE
                CapabilityDiagnosticCode.SANDBOX_RUNNER_UNAVAILABLE ->
                    CapabilityGapKind.SANDBOX_TESTING_UNAVAILABLE
                CapabilityDiagnosticCode.APPROVED_SCREEN_CAPTURE_UNAVAILABLE ->
                    CapabilityGapKind.APPROVED_SCREEN_ANALYSIS_UNAVAILABLE
                CapabilityDiagnosticCode.LOCAL_LEARNING_UNAVAILABLE ->
                    CapabilityGapKind.LOCAL_LEARNING_UNAVAILABLE
                CapabilityDiagnosticCode.USER_APPROVAL_MISSING ->
                    CapabilityGapKind.USER_APPROVAL_REQUIRED
                CapabilityDiagnosticCode.ANDROID_PERMISSION_MISSING ->
                    CapabilityGapKind.ANDROID_PERMISSION_REQUIRED
            }
            CapabilityGapSignal(kind, message)
        }
}

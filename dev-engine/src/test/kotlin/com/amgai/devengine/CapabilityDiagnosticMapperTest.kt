package com.amgai.devengine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CapabilityDiagnosticMapperTest {
    @Test
    fun mapsAdapterCodesToSpecificGapKinds() {
        val signals = CapabilityDiagnosticMapper().toGapSignals(
            listOf(
                CapabilityDiagnostic(CapabilityDiagnosticCode.SANDBOX_RUNNER_UNAVAILABLE, "No supported runner"),
                CapabilityDiagnostic(CapabilityDiagnosticCode.ANDROID_PERMISSION_MISSING, "Screen capture consent is absent"),
                CapabilityDiagnostic(CapabilityDiagnosticCode.USER_APPROVAL_MISSING, "User confirmation is required")
            )
        )

        assertEquals(
            listOf(
                CapabilityGapKind.SANDBOX_TESTING_UNAVAILABLE,
                CapabilityGapKind.ANDROID_PERMISSION_REQUIRED,
                CapabilityGapKind.USER_APPROVAL_REQUIRED
            ),
            signals.map { it.kind }
        )
    }

    @Test
    fun blankMessagesAreIgnoredAndLongMessagesAreBounded() {
        val signals = CapabilityDiagnosticMapper().toGapSignals(
            listOf(
                CapabilityDiagnostic(CapabilityDiagnosticCode.CODE_GENERATION_BLOCKED, "  "),
                CapabilityDiagnostic(CapabilityDiagnosticCode.CODE_REFACTORING_BLOCKED, "x".repeat(500))
            )
        )

        assertEquals(1, signals.size)
        assertTrue(signals.single().evidence.length <= 350)
    }
}

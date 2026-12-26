package com.amgai.devengine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CapabilityDiagnosticIntegrationTest {
    @Test
    fun enginePersistsCapabilityProposalsFromStructuredAdapterDiagnostics() {
        val workspace = createTempDir(prefix = "amgai-diagnostic-integration-")
        try {
            val engine = AutonomousDevEngine(workspace)
            val proposals = engine.detectCapabilityGapsFromDiagnostics(
                listOf(
                    CapabilityDiagnostic(
                        CapabilityDiagnosticCode.SANDBOX_RUNNER_UNAVAILABLE,
                        "No supported Android sandbox test adapter"
                    ),
                    CapabilityDiagnostic(
                        CapabilityDiagnosticCode.ANDROID_PERMISSION_MISSING,
                        "MediaProjection consent has not been granted"
                    )
                )
            )

            assertEquals(2, proposals.size)
            assertEquals(CapabilityProposalState.PROPOSED, proposals[0].state)
            assertTrue(proposals.any { it.scope == CapabilityScope.ANDROID_SYSTEM_PERMISSION })
            assertEquals(2, AutonomousDevEngine(workspace).pendingCapabilityProposals().size)
        } finally {
            workspace.deleteRecursively()
        }
    }
}

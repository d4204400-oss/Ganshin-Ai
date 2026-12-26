package com.amgai.devengine

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CapabilityGapDetectorTest {
    @Test
    fun observedGapsBecomePersistentProposalsAndDuplicatesAreCollapsed() {
        val workspace = createTempDir(prefix = "amgai-gap-detector-")
        try {
            val engine = AutonomousDevEngine(workspace)
            val detector = CapabilityGapDetector(engine)
            val proposals = detector.detectAndPropose(
                listOf(
                    CapabilityGapSignal(CapabilityGapKind.SANDBOX_TESTING_UNAVAILABLE, "No on-device sandbox runner"),
                    CapabilityGapSignal(CapabilityGapKind.SANDBOX_TESTING_UNAVAILABLE, "No on-device sandbox runner")
                )
            )

            assertEquals(1, proposals.size)
            assertEquals(CapabilityProposalState.PROPOSED, proposals.single().state)
            assertEquals("evolution.gap.sandbox-testing", proposals.single().id)

            val restarted = AutonomousDevEngine(workspace)
            assertEquals(1, restarted.pendingCapabilityProposals().size)
        } finally {
            workspace.deleteRecursively()
        }
    }

    @Test
    fun androidPermissionGapIsNeverConvertedIntoAnInternalGrant() {
        val workspace = createTempDir(prefix = "amgai-android-gap-")
        try {
            val engine = AutonomousDevEngine(workspace)
            val proposal = CapabilityGapDetector(engine).detectAndPropose(
                listOf(CapabilityGapSignal(CapabilityGapKind.ANDROID_PERMISSION_REQUIRED, "Screen capture consent missing"))
            ).single()

            assertEquals(CapabilityScope.ANDROID_SYSTEM_PERMISSION, proposal.scope)
            assertEquals(CapabilityProposalState.PROPOSED, proposal.state)
            assertTrue(engine.pendingCapabilityProposals().any { it.id == proposal.id })
        } finally {
            workspace.deleteRecursively()
        }
    }

    @Test
    fun blankEvidenceIsIgnored() {
        val workspace = createTempDir(prefix = "amgai-empty-gap-")
        try {
            val engine = AutonomousDevEngine(workspace)
            val proposals = CapabilityGapDetector(engine).detectAndPropose(
                listOf(CapabilityGapSignal(CapabilityGapKind.CODE_GENERATION_UNAVAILABLE, "  "))
            )
            assertTrue(proposals.isEmpty())
        } finally {
            workspace.deleteRecursively()
        }
    }
}

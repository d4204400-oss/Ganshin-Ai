package com.amgai.devengine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import java.nio.file.Files
import java.time.Instant

class CapabilityEvolutionAuditTest {
    @Test
    fun lifecycleChangesAreAuditedAndPersisted() {
        val root = Files.createTempDirectory("amgai-capability-audit").toFile()
        try {
            val permissions = WorkspacePermissions(root)
            val manager = CapabilityEvolutionManager(root, permissions)
            manager.propose(
                "workspace.audit.export",
                "Export a generated workspace report",
                CapabilityScope.WORKSPACE_INTERNAL
            )
            manager.activate(
                "workspace.audit.export",
                CapabilityValidationReport.fromCompletedRunner("unit-test-runner", Instant.now().toString(), 2, 0, true)
            )
            val disabled = manager.disable(
                "workspace.audit.export",
                reason = "Disabled after regression review",
                actor = "reviewer"
            )

            assertEquals(CapabilityProposalState.DISABLED, disabled.state)
            assertEquals(CapabilityProposalState.DISABLED, CapabilityEvolutionManager(root, permissions)
                .get("workspace.audit.export")?.state)

            val events = manager.auditTrail()
            assertEquals(listOf("PROPOSE", "ACTIVATE", "DISABLE"), events.map { it.action })
            assertEquals("reviewer", events.last().actor)
            assertEquals("workspace.audit.export", events.last().capabilityId)
            assertTrue(events.all { it.timestamp.isNotBlank() })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun onlyActiveCapabilitiesCanBeDisabled() {
        val root = Files.createTempDirectory("amgai-capability-audit").toFile()
        try {
            val manager = CapabilityEvolutionManager(root, WorkspacePermissions(root))
            manager.propose(
                "workspace.audit.pending",
                "A pending capability",
                CapabilityScope.WORKSPACE_INTERNAL
            )
            assertThrows(IllegalArgumentException::class.java) {
                manager.disable("workspace.audit.pending", "Not active yet")
            }
            assertEquals(1, manager.auditTrail().size)
        } finally {
            root.deleteRecursively()
        }
    }
}

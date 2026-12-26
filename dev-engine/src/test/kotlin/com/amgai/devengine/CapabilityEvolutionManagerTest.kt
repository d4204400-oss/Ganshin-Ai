package com.amgai.devengine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.nio.file.Files

class CapabilityEvolutionManagerTest {
    @Test
    fun workspaceCapabilityCanBeProposedTestedActivatedAndPersisted() {
        val root = Files.createTempDirectory("amgai-capabilities").toFile()
        try {
            val permissions = WorkspacePermissions(root)
            val manager = CapabilityEvolutionManager(root, permissions)

            val proposal = manager.propose(
                id = "workspace.report.export",
                description = "Export generated project reports",
                scope = CapabilityScope.WORKSPACE_INTERNAL
            )
            assertEquals(CapabilityProposalState.PROPOSED, proposal.state)
            assertEquals(
                CapabilityProposalState.ACTIVE,
                manager.activate("workspace.report.export", implementationTestsPassed = true).state
            )

            val reloaded = CapabilityEvolutionManager(root, permissions)
            assertEquals(CapabilityProposalState.ACTIVE, reloaded.get("workspace.report.export")?.state)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun failedTestsCannotActivateCapability() {
        val root = Files.createTempDirectory("amgai-capabilities").toFile()
        try {
            val manager = CapabilityEvolutionManager(root, WorkspacePermissions(root))
            manager.propose("workspace.test.new", "A test capability", CapabilityScope.WORKSPACE_INTERNAL)
            assertThrows(IllegalArgumentException::class.java) {
                manager.activate("workspace.test.new", implementationTestsPassed = false)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun androidPermissionCannotBeSelfGranted() {
        val root = Files.createTempDirectory("amgai-capabilities").toFile()
        try {
            val manager = CapabilityEvolutionManager(root, WorkspacePermissions(root))
            manager.propose("android.permission.example", "An Android permission", CapabilityScope.ANDROID_SYSTEM_PERMISSION)
            assertThrows(IllegalStateException::class.java) {
                manager.activate("android.permission.example", implementationTestsPassed = true, userApproved = true)
            }
            assertNotNull(manager.get("android.permission.example"))
            assertEquals(CapabilityProposalState.PROPOSED, manager.get("android.permission.example")?.state)
        } finally {
            root.deleteRecursively()
        }
    }
}

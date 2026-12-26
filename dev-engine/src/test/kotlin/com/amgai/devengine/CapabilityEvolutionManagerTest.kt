package com.amgai.devengine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.time.Instant
import java.nio.file.Files

class CapabilityEvolutionManagerTest {
    private fun passingValidation() = CapabilityValidationReport(
        runner = "unit-test-runner",
        completedAt = Instant.now().toString(),
        testCount = 3,
        failureCount = 0,
        passed = true
    )

    private fun failingValidation() = passingValidation().copy(failureCount = 1, passed = false)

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
                manager.activate("workspace.report.export", passingValidation()).state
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
                manager.activate("workspace.test.new", failingValidation())
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun incompleteOrUnsuccessfulValidationCannotActivateCapability() {
        val root = Files.createTempDirectory("amgai-capabilities").toFile()
        try {
            val manager = CapabilityEvolutionManager(root, WorkspacePermissions(root))
            manager.propose("workspace.validation.guard", "Validation guard test", CapabilityScope.WORKSPACE_INTERNAL)
            val noTests = passingValidation().copy(testCount = 0)
            assertThrows(IllegalArgumentException::class.java) {
                manager.activate("workspace.validation.guard", noTests)
            }
            val failures = failingValidation()
            assertThrows(IllegalArgumentException::class.java) {
                manager.activate("workspace.validation.guard", failures)
            }
            val invalidTime = passingValidation().copy(completedAt = "not-a-timestamp")
            assertThrows(IllegalArgumentException::class.java) {
                manager.activate("workspace.validation.guard", invalidTime)
            }
            assertEquals(CapabilityProposalState.PROPOSED, manager.get("workspace.validation.guard")?.state)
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
                manager.activate("android.permission.example", passingValidation(), userApproved = true)
            }
            assertNotNull(manager.get("android.permission.example"))
            assertEquals(CapabilityProposalState.PROPOSED, manager.get("android.permission.example")?.state)
        } finally {
            root.deleteRecursively()
        }
    }
}

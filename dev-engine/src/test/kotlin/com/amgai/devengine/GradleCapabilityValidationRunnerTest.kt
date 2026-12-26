package com.amgai.devengine

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class GradleCapabilityValidationRunnerTest {
    @Test
    fun onlySuccessfulProcessWithJUnitEvidenceProducesActivationReport() {
        val workspace = Files.createTempDirectory("amgai-gradle-runner").toFile()
        try {
            val project = java.io.File(workspace, "generated-project").apply { mkdirs() }
            val fakeGradle = java.io.File(workspace, "fake-gradle.sh")
            fakeGradle.writeText(
                """#!/bin/sh
mkdir -p build/test-results/test
cat > build/test-results/test/TEST-sample.xml <<'XML'
<testsuite name="sample" tests="4" failures="0" errors="0" skipped="1"></testsuite>
XML
exit 0
"""
            )
            assertTrue(fakeGradle.setExecutable(true))

            val runner = GradleCapabilityValidationRunner(
                workspace,
                WorkspacePermissions(workspace),
                gradleCommand = fakeGradle.absolutePath
            )
            val evidence = runner.runTests(project)
            assertEquals(4, evidence.testCount)
            assertEquals(0, evidence.failureCount)
            assertTrue(evidence.passed)

            val engine = AutonomousDevEngine(workspace)
            engine.proposeCapabilityForGap(
                "workspace.runner.verified",
                "Runner-backed activation",
                CapabilityScope.WORKSPACE_INTERNAL
            )
            val proposal = engine.validateAndActivateCapability(
                "workspace.runner.verified",
                project,
                runner
            )
            assertEquals(CapabilityProposalState.ACTIVE, proposal.state)
            assertEquals(4, evidence.testCount)
        } finally {
            workspace.deleteRecursively()
        }
    }

    @Test
    fun failedGradleProcessCannotProduceValidationEvidence() {
        val workspace = Files.createTempDirectory("amgai-gradle-fail").toFile()
        try {
            val project = java.io.File(workspace, "generated-project").apply { mkdirs() }
            val fakeGradle = java.io.File(workspace, "fake-gradle.sh")
            fakeGradle.writeText(
                """#!/bin/sh
mkdir -p build/test-results/test
cat > build/test-results/test/TEST-sample.xml <<'XML'
<testsuite name="sample" tests="2" failures="1" errors="0"></testsuite>
XML
exit 1
"""
            )
            assertTrue(fakeGradle.setExecutable(true))
            val runner = GradleCapabilityValidationRunner(
                workspace,
                WorkspacePermissions(workspace),
                gradleCommand = fakeGradle.absolutePath
            )
            assertThrows(IllegalArgumentException::class.java) {
                runner.runTests(project)
            }
        } finally {
            workspace.deleteRecursively()
        }
    }

    @Test
    fun projectOutsideWorkspaceIsRejectedBeforeProcessStarts() {
        val workspace = Files.createTempDirectory("amgai-gradle-boundary").toFile()
        val outside = Files.createTempDirectory("amgai-outside-project").toFile()
        try {
            val runner = GradleCapabilityValidationRunner(workspace, WorkspacePermissions(workspace))
            assertThrows(IllegalArgumentException::class.java) {
                runner.runTests(outside)
            }
        } finally {
            workspace.deleteRecursively()
            outside.deleteRecursively()
        }
    }
}

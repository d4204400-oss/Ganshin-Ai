package com.amgai.devengine

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class AutonomousDevEngineCapabilityGateTest {
    @Test
    fun codeGenerationCanBeRevokedWithoutDisablingWorkspaceReads() {
        val root = Files.createTempDirectory("amgai-capability-gate").toFile()
        try {
            val engine = AutonomousDevEngine(root)
            val target = java.io.File(root, "generated/Tool.kt")
            engine.workspacePermissions.revoke(WorkspaceCapability.GENERATE_CODE)

            val result = engine.writeFileSafely(target, "class Tool", CodeLanguage.KOTLIN)

            assertFalse(result.first)
            assertFalse(target.exists())
            assertTrue(engine.workspacePermissions.has(WorkspaceCapability.READ))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun projectScaffoldingRequiresCodeGenerationCapability() {
        val root = Files.createTempDirectory("amgai-capability-scaffold").toFile()
        try {
            val engine = AutonomousDevEngine(root)
            engine.workspacePermissions.revoke(WorkspaceCapability.GENERATE_CODE)

            val error = runCatching {
                engine.scaffoldAndroidApp(projectName = "DeniedProject")
            }.exceptionOrNull()

            assertTrue(error is IllegalArgumentException)
            assertFalse(java.io.File(root, "DeniedProject").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun existingFileIsNotReplacedWhenBackupCreationIsDenied() {
        val root = Files.createTempDirectory("amgai-backup-required").toFile()
        try {
            val engine = AutonomousDevEngine(root)
            val target = java.io.File(root, "generated/Existing.kt")
            target.parentFile.mkdirs()
            target.writeText("class Original")
            engine.workspacePermissions.revoke(WorkspaceCapability.CREATE)

            val result = engine.writeFileSafely(target, "class Replacement", CodeLanguage.KOTLIN)

            assertFalse(result.first)
            assertTrue(target.readText() == "class Original")
        } finally {
            root.deleteRecursively()
        }
    }
}

package com.amgai.devengine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DevEngineTest {

    @Test
    fun `generates safe code across all four required languages and creates unit tests`() {
        val tmp = Files.createTempDirectory("amgai_dev_").toFile()
        try {
            val engine = AutonomousDevEngine(tmp)
            for (lang in CodeLanguage.entries) {
                val code = engine.generateSnippet(lang, "أداة اختبار", "SmartHelper")
                val report = engine.analyzeCode(code, lang)
                assertTrue("Generated ${lang.displayName} code must be safe", report.safeToExecute)
                assertTrue("Generated ${lang.displayName} code should have zero errors: ${report.issues}", report.issues.none { it.severity == "ERROR" })
                val testCode = engine.generateUnitTest(lang, "SmartHelper")
                assertTrue(testCode.contains("SmartHelper"))
            }
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `blocks dangerous code and creates backup before modifying existing file`() {
        val tmp = Files.createTempDirectory("amgai_sec_").toFile()
        try {
            val engine = AutonomousDevEngine(tmp)
            val bad = """Runtime.getRuntime().exec("su -c pm install -r evil.apk")"""
            val (ok, msg) = engine.writeFileSafely(File(tmp, "Bad.java"), bad, CodeLanguage.JAVA)
            assertFalse(ok)
            assertTrue(msg.contains("أمنياً"))

            val f = File(tmp, "Tool.kt")
            assertTrue(engine.writeFileSafely(f, "class Tool { fun a() = 1 }\n", CodeLanguage.KOTLIN).first)
            assertTrue(engine.writeFileSafely(f, "class Tool { fun a() = 2 }\n", CodeLanguage.KOTLIN).first)
            assertTrue("Backup must exist after overwriting file", engine.backupsDir.listFiles()?.isNotEmpty() == true)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `scaffolds android app project with manifest db helper and unit tests`() {
        val tmp = Files.createTempDirectory("amgai_proj_").toFile()
        try {
            val engine = AutonomousDevEngine(tmp)
            val proj = engine.scaffoldAndroidApp("DemoApp", "com.amgai.demo", includeDatabase = true, includeTests = true)
            assertTrue(proj.filesCreated.size >= 8)
            assertTrue(File(proj.rootDir, "app/src/main/AndroidManifest.xml").exists())
            assertTrue(File(proj.rootDir, "app/src/main/java/com/amgai/demo/MainActivity.java").exists())
            assertTrue(File(proj.rootDir, "app/src/main/java/com/amgai/demo/NotesDbHelper.java").exists())
            assertEquals(true, proj.includesDatabase)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `apk verifier rejects missing or corrupted files`() {
        val tmp = Files.createTempDirectory("amgai_apk_").toFile()
        try {
            val builder = LocalApkBuilder()
            val fake = File(tmp, "fake.apk").apply { writeBytes(ByteArray(2048) { 0x41 }) }
            val res = builder.verifyApkFile(fake)
            assertFalse(res.valid)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `probeToolchain reports architecture wx status and signing verification`() {
        val builder = LocalApkBuilder()
        val tc = builder.probeToolchain()
        assertTrue(tc.deviceArch.isNotBlank())
        assertTrue("Host Linux SDK should allow standalone build", tc.canBuildStandalone)
        assertTrue("Host Linux SDK should report W^X executable", tc.wxExecutable)
        assertTrue(tc.wxDiagnostic.isNotBlank())
        assertTrue(tc.keytoolBin != null)
    }
}

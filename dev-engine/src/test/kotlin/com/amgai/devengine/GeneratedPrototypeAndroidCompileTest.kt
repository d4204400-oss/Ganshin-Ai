package com.amgai.devengine

import java.io.File
import java.nio.file.Files
import javax.tools.ToolProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class GeneratedPrototypeAndroidCompileTest {
    @Test
    fun generatedMainActivityCompilesAgainstAndroidSdk() {
        val sdkRoot = System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT") ?: ""
        val androidJar = File(sdkRoot, "platforms/android-34/android.jar")
        val required = System.getenv("AMGAI_REQUIRE_ANDROID_COMPILE") == "true"
        if (!androidJar.isFile) {
            if (required) assertTrue("CI requires Android SDK android.jar at ${androidJar.absolutePath}", false)
            assumeTrue("Android SDK unavailable; skipping generated Android source compilation.", false)
        }
        val workspace = Files.createTempDirectory("amgai-android-compile").toFile()
        try {
            val engine = AutonomousDevEngine(workspace)
            val project = FunctionalPrototypeGenerator(engine).generate(
                FunctionalAppSpec(
                    projectName = "CompilePrototype",
                    packageName = "com.amgai.generated.compilecheck",
                    appTitle = "Compile check",
                    screens = listOf(
                        FunctionalScreenSpec("a".repeat(64), "Home", "Main screen",
                            listOf("Visible item"), listOf(FunctionalControlSpec("BUTTON", "Continue"), FunctionalControlSpec("INPUT_FIELD", "Search"), FunctionalControlSpec("CHECKBOX", "Remember me"), FunctionalControlSpec("SWITCH", "Enable notifications"), FunctionalControlSpec("SELECT_FIELD", "Choose an option"), FunctionalControlSpec("LIST_ITEM", "Visible row"), FunctionalControlSpec("MULTILINE_INPUT", "Write a comment"), FunctionalControlSpec("RADIO_OPTION", "Radio button: Option A"), FunctionalControlSpec("RADIO_OPTION", "Radio button: Option B"), FunctionalControlSpec("DATE_FIELD", "Select date"))),
                        FunctionalScreenSpec("b".repeat(64), "Details", "Details screen")
                    ),
                    transitions = listOf(FunctionalTransitionSpec("a".repeat(64), "b".repeat(64), 2))
                )
            )
            val source = File(project.rootDir, "app/src/main/java/com/amgai/generated/compilecheck/MainActivity.java")
            assertTrue("Generated MainActivity.java must exist", source.isFile)
            val compiler = ToolProvider.getSystemJavaCompiler() ?: throw AssertionError("JDK compiler is required.")
            val output = File(workspace, "compiled-classes").apply { mkdirs() }
            val diagnostics = java.io.ByteArrayOutputStream()
            val exitCode = compiler.run(null, null, diagnostics, "-proc:none", "-source", "11", "-target", "11",
                "-classpath", androidJar.absolutePath, "-d", output.absolutePath, source.absolutePath)
            assertEquals("Generated Android Java failed compilation:\n" + diagnostics.toString("UTF-8"), 0, exitCode)
            assertTrue("Compilation should produce MainActivity.class",
                File(output, "com/amgai/generated/compilecheck/MainActivity.class").isFile)
        } finally {
            workspace.deleteRecursively()
        }
    }
}

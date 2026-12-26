package com.amgai.devengine

import java.nio.file.Files
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GeneratedProjectInspectorTest {
    @Test
    fun acceptsGeneratedPrototypeWithNoAndroidPermissions() {
        val workspace = Files.createTempDirectory("amgai-inspector").toFile()
        val engine = AutonomousDevEngine(workspace)
        val project = FunctionalPrototypeGenerator(engine).generate(
            FunctionalAppSpec(
                projectName = "InspectorSample",
                packageName = "com.amgai.inspected.sample",
                appTitle = "Sample",
                screens = listOf(FunctionalScreenSpec("a", "Home", "Main screen"))
            )
        )

        val report = GeneratedProjectInspector(engine.workspacePermissions).inspect(project)

        assertTrue(report.valid)
        assertTrue(report.errors.isEmpty())
        assertTrue(report.checkedFiles.size >= 8)
        workspace.deleteRecursively()
    }

    @Test
    fun rejectsGeneratedProjectThatDeclaresAndroidPermissions() {
        val workspace = Files.createTempDirectory("amgai-inspector-permission").toFile()
        val engine = AutonomousDevEngine(workspace)
        val project = FunctionalPrototypeGenerator(engine).generate(
            FunctionalAppSpec(
                projectName = "PermissionSample",
                packageName = "com.amgai.inspected.permission",
                appTitle = "Sample",
                screens = listOf(FunctionalScreenSpec("a", "Home", "Main screen"))
            )
        )
        val manifest = java.io.File(project.rootDir, "app/src/main/AndroidManifest.xml")
        manifest.writeText(manifest.readText().replace(
            "<application",
            """<uses-permission android:name="android.permission.READ_CONTACTS" />
            <application"""
        ))

        val report = GeneratedProjectInspector(engine.workspacePermissions).inspect(project)

        assertFalse(report.valid)
        assertTrue(report.errors.any { it.contains("permissions") })
        workspace.deleteRecursively()
    }

    @Test
    fun rejectsManifestWithoutMainLauncherEntryPoint() {
        val workspace = Files.createTempDirectory("amgai-inspector-launcher").toFile()
        val engine = AutonomousDevEngine(workspace)
        val project = FunctionalPrototypeGenerator(engine).generate(
            FunctionalAppSpec(
                projectName = "NoLauncherSample",
                packageName = "com.amgai.inspected.nolauncher",
                appTitle = "Sample",
                screens = listOf(FunctionalScreenSpec("a", "Home", "Main screen"))
            )
        )
        val manifest = java.io.File(project.rootDir, "app/src/main/AndroidManifest.xml")
        manifest.writeText(manifest.readText().replace(
            "android.intent.category.LAUNCHER",
            "android.intent.category.DEFAULT"
        ))

        val report = GeneratedProjectInspector(engine.workspacePermissions).inspect(project)

        assertFalse(report.valid)
        assertTrue(report.errors.any { it.contains("MAIN/LAUNCHER") })
        workspace.deleteRecursively()
    }

    @Test
    fun rejectsGeneratedProjectWithUnexpectedAndroidSdkConfiguration() {
        val workspace = Files.createTempDirectory("amgai-inspector-sdk").toFile()
        val engine = AutonomousDevEngine(workspace)
        val project = FunctionalPrototypeGenerator(engine).generate(
            FunctionalAppSpec(
                projectName = "SdkSample",
                packageName = "com.amgai.inspected.sdk",
                appTitle = "Sample",
                screens = listOf(FunctionalScreenSpec("a", "Home", "Main screen"))
            )
        )
        val gradle = java.io.File(project.rootDir, "app/build.gradle")
        gradle.writeText(gradle.readText().replace("compileSdk 34", "compileSdk 33"))

        val report = GeneratedProjectInspector(engine.workspacePermissions).inspect(project)

        assertFalse(report.valid)
        assertTrue(report.errors.any { it.contains("SDK settings") })
        workspace.deleteRecursively()
    }

    @Test
    fun rejectsManifestLabelThatReferencesMissingStringResource() {
        val workspace = Files.createTempDirectory("amgai-inspector-label").toFile()
        val engine = AutonomousDevEngine(workspace)
        val project = FunctionalPrototypeGenerator(engine).generate(
            FunctionalAppSpec(
                projectName = "MissingLabelSample",
                packageName = "com.amgai.inspected.missinglabel",
                appTitle = "Sample",
                screens = listOf(FunctionalScreenSpec("a", "Home", "Main screen"))
            )
        )
        val strings = java.io.File(project.rootDir, "app/src/main/res/values/strings.xml")
        strings.writeText(strings.readText().replace("name=\"app_name\"", "name=\"renamed_app\""))

        val report = GeneratedProjectInspector(engine.workspacePermissions).inspect(project)

        assertFalse(report.valid)
        assertTrue(report.errors.any { it.contains("application label") })
        workspace.deleteRecursively()
    }

    @Test
    fun rejectsLayoutThatReferencesMissingStringResource() {
        val workspace = Files.createTempDirectory("amgai-inspector-layout-ref").toFile()
        val engine = AutonomousDevEngine(workspace)
        val project = FunctionalPrototypeGenerator(engine).generate(
            FunctionalAppSpec(
                projectName = "MissingLayoutStringSample",
                packageName = "com.amgai.inspected.missinglayoutstring",
                appTitle = "Sample",
                screens = listOf(FunctionalScreenSpec("a", "Home", "Main screen"))
            )
        )
        val layout = java.io.File(project.rootDir, "app/src/main/res/layout/activity_main.xml")
        layout.writeText(layout.readText().replace("@string/btn_add", "@string/missing_label"))

        val report = GeneratedProjectInspector(engine.workspacePermissions).inspect(project)

        assertFalse(report.valid)
        assertTrue(report.errors.any { it.contains("missing string resource: missing_label") })
        workspace.deleteRecursively()
    }

}

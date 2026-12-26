package com.amgai.devengine

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class GeneratedAppCatalogTest {
    @Test
    fun registersAndReloadsGeneratedAppMetadata() {
        val workspace = Files.createTempDirectory("amgai-catalog").toFile()
        try {
            val project = project(workspace)
            val catalog = GeneratedAppCatalog(workspace)
            val saved = catalog.register(project, "com.example.notes", "ملاحظاتي", now = 100L)
            val reloaded = GeneratedAppCatalog(workspace).find("com.example.notes")
            assertEquals(saved, reloaded)
            assertEquals(project.canonicalFile, catalog.resolveProject(saved).canonicalFile)
        } finally { workspace.deleteRecursively() }
    }

    @Test
    fun updatesExistingRecordWithoutResettingCreationTime() {
        val workspace = Files.createTempDirectory("amgai-catalog-update").toFile()
        try {
            val project = project(workspace)
            val catalog = GeneratedAppCatalog(workspace)
            catalog.register(project, "com.example.notes", "Notes", now = 100L)
            val updated = catalog.register(
                project, "com.example.notes", "Notes",
                GeneratedAppVersion(2, "1.0.1"), now = 200L
            )
            assertEquals(100L, updated.createdAt)
            assertEquals(200L, updated.updatedAt)
            assertEquals(2, updated.versionCode)
        } finally { workspace.deleteRecursively() }
    }

    @Test
    fun keepsDistinctPackagesWithCollidingLegacyHashes() {
        val workspace = Files.createTempDirectory("amgai-catalog-hash-collision").toFile()
        try {
            val first = project(workspace)
            val second = File(workspace, "GeneratedOther").apply { mkdirs() }
            File(second, "settings.gradle").writeText("rootProject.name='other'")
            File(second, "app/build.gradle").apply {
                parentFile.mkdirs()
                writeText("android { defaultConfig { versionCode 1; versionName '1.0' } }")
            }
            val catalog = GeneratedAppCatalog(workspace)
            catalog.register(first, "com.example.Aa", "First")
            catalog.register(second, "com.example.BB", "Second")
            assertEquals(2, catalog.all().size)
            assertEquals("First", catalog.find("com.example.Aa")?.appTitle)
            assertEquals("Second", catalog.find("com.example.BB")?.appTitle)
        } finally { workspace.deleteRecursively() }
    }

    @Test
    fun listsMostRecentlyUpdatedProjectsFirst() {
        val workspace = Files.createTempDirectory("amgai-catalog-order").toFile()
        try {
            val first = project(workspace)
            val second = File(workspace, "GeneratedSecond").apply { mkdirs() }
            File(second, "settings.gradle").writeText("rootProject.name='second'")
            File(second, "app/build.gradle").apply {
                parentFile.mkdirs()
                writeText("android { defaultConfig { versionCode 1; versionName '1.0' } }")
            }
            val catalog = GeneratedAppCatalog(workspace)
            catalog.register(first, "com.example.first", "First", now = 100L)
            catalog.register(second, "com.example.second", "Second", now = 200L)
            assertEquals("com.example.second", catalog.all().first().packageName)
        } finally { workspace.deleteRecursively() }
    }

    @Test
    fun recordsVersionChangesAndRestoresPreviousMetadata() {
        val workspace = Files.createTempDirectory("amgai-catalog-history").toFile()
        try {
            val project = project(workspace)
            val catalog = GeneratedAppCatalog(workspace)
            catalog.register(project, "com.example.history", "History", now = 100L)
            val first = catalog.versionHistory("com.example.history").single()
            val next = GeneratedAppVersionManager.incrementPatch(project)
            catalog.register(project, "com.example.history", "History", next, now = 200L)
            val history = catalog.versionHistory("com.example.history")
            assertEquals(listOf("1.0", "1.1"), history.map { it.versionName })
            val restored = catalog.restoreVersion("com.example.history", first, now = 300L)
            assertEquals(1, restored.versionCode)
            assertEquals("1.0", GeneratedAppVersionManager.read(project).versionName)
            assertEquals(listOf("1.0", "1.1", "1.0"), catalog.versionHistory("com.example.history").map { it.versionName })
        } finally { workspace.deleteRecursively() }
    }

    @Test
    fun rejectsProjectOutsideWorkspace() {
        val workspace = Files.createTempDirectory("amgai-catalog-boundary").toFile()
        val outside = Files.createTempDirectory("amgai-outside").toFile()
        try {
            project(outside)
            assertThrows(IllegalArgumentException::class.java) {
                GeneratedAppCatalog(workspace).register(outside, "com.example.notes", "Notes")
            }
        } finally {
            workspace.deleteRecursively()
            outside.deleteRecursively()
        }
    }

    @Test
    fun ignoresCorruptCatalogRecords() {
        val workspace = Files.createTempDirectory("amgai-catalog-corrupt").toFile()
        try {
            val catalogDir = File(workspace, ".amgai-catalog").apply { mkdirs() }
            File(catalogDir, "broken.properties").writeText("versionCode=oops\n")
            assertTrue(GeneratedAppCatalog(workspace).all().isEmpty())
        } finally { workspace.deleteRecursively() }
    }

    private fun project(workspace: File): File {
        val root = File(workspace, "GeneratedNotes").apply { mkdirs() }
        File(root, "settings.gradle").writeText("rootProject.name='notes'")
        File(root, "app/build.gradle").apply {
            parentFile.mkdirs()
            writeText("android { defaultConfig {\n versionCode 1\n versionName '1.0'\n} }\n")
        }
        return root
    }
}

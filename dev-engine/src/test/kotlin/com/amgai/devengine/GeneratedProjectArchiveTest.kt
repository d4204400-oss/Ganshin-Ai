package com.amgai.devengine

import java.io.File
import java.nio.file.Files
import java.util.zip.ZipFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GeneratedProjectArchiveTest {
    @Test
    fun exportsProjectSourcesAndOmitsBuildCaches() {
        val root = Files.createTempDirectory("amgai-project").toFile()
        val output = Files.createTempDirectory("amgai-export").toFile()
        try {
            File(root, "settings.gradle").writeText("rootProject.name='sample'")
            File(root, "build.gradle").writeText("plugins {}")
            File(root, "app/build.gradle").apply { parentFile.mkdirs(); writeText("plugins {}") }
            File(root, "app/src/main/AndroidManifest.xml").apply {
                parentFile.mkdirs()
                writeText("<manifest />")
            }
            File(root, "app/build/ignored.bin").apply { parentFile.mkdirs(); writeText("cache") }
            val archive = GeneratedProjectArchive.export(root, File(output, "sample.zip"))
            ZipFile(archive).use { zip ->
                assertTrue(zip.getEntry("settings.gradle") != null)
                assertTrue(zip.getEntry("app/src/main/AndroidManifest.xml") != null)
                assertFalse(zip.getEntry("app/build/ignored.bin") != null)
                assertEquals(4, zip.size())
            }
        } finally {
            root.deleteRecursively()
            output.deleteRecursively()
        }
    }

    @Test
    fun rejectsNonProjectDirectory() {
        val root = Files.createTempDirectory("amgai-not-project").toFile()
        try {
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                GeneratedProjectArchive.export(root, File(root.parentFile, "bad.zip"))
            }
        } finally {
            root.deleteRecursively()
        }
    }
}

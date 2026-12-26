package com.amgai.devengine

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class GeneratedAppVersionManagerTest {
    @Test
    fun incrementsVersionCodeAndPatch() {
        val root = project("2.4.9")
        try {
            val next = GeneratedAppVersionManager.incrementPatch(root)
            assertEquals(2, next.versionCode)
            assertEquals("2.4.10", next.versionName)
            assertEquals(next, GeneratedAppVersionManager.read(root))
        } finally { root.deleteRecursively() }
    }

    @Test
    fun incrementsTwoPartVersion() {
        val root = project("1.9")
        try {
            val next = GeneratedAppVersionManager.incrementPatch(root)
            assertEquals("1.10", next.versionName)
        } finally { root.deleteRecursively() }
    }

    @Test
    fun restoresVersionMetadataWithoutChangingOtherGradleContent() {
        val root = project("2.4.9")
        try {
            val file = File(root, "app/build.gradle")
            val original = file.readText()
            val restored = GeneratedAppVersionManager.setVersion(root, GeneratedAppVersion(7, "1.2.3"))
            assertEquals(GeneratedAppVersion(7, "1.2.3"), restored)
            assertEquals(restored, GeneratedAppVersionManager.read(root))
            assertEquals(original.replace("versionCode 1", "versionCode 7").replace("versionName '2.4.9'", "versionName '1.2.3'"), file.readText())
        } finally { root.deleteRecursively() }
    }

    @Test
    fun rejectsNonNumericVersionWithoutChangingFile() {
        val root = project("1.beta")
        try {
            val file = File(root, "app/build.gradle")
            val original = file.readText()
            assertThrows(IllegalArgumentException::class.java) {
                GeneratedAppVersionManager.incrementPatch(root)
            }
            assertEquals(original, file.readText())
        } finally { root.deleteRecursively() }
    }

    private fun project(version: String): File {
        val root = Files.createTempDirectory("amgai-version").toFile()
        File(root, "settings.gradle").writeText("rootProject.name='sample'")
        File(root, "app/build.gradle").apply {
            parentFile.mkdirs()
            writeText("android { defaultConfig {\n    versionCode 1\n    versionName '$version'\n} }\n")
        }
        return root
    }
}

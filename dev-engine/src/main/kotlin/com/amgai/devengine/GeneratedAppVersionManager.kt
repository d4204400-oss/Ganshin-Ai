package com.amgai.devengine

import java.io.File

data class GeneratedAppVersion(val versionCode: Int, val versionName: String)

/**
 * Advances the version metadata of a generated standalone app without changing its application ID.
 * A stable signing certificate is still required by Android to install an update over an existing app.
 */
object GeneratedAppVersionManager {
    fun read(projectDir: File): GeneratedAppVersion {
        val gradleFile = appGradleFile(projectDir)
        val content = gradleFile.readText()
        val code = Regex("""(?m)^\s*versionCode\s+(\d+)\s*$""")
            .find(content)?.groupValues?.get(1)?.toIntOrNull()
            ?: error("Could not read a single numeric versionCode.")
        val name = Regex("""(?m)^\s*versionName\s+['"]([^'"]+)['"]\s*$""")
            .find(content)?.groupValues?.get(1)
            ?: error("Could not read a quoted versionName.")
        return GeneratedAppVersion(code, name)
    }

    fun setVersion(projectDir: File, version: GeneratedAppVersion): GeneratedAppVersion {
        require(version.versionCode > 0) { "versionCode must be positive." }
        require(version.versionName.matches(Regex("[0-9]+(\\.[0-9]+)*"))) {
            "versionName must use numeric dot-separated components."
        }
        val gradleFile = appGradleFile(projectDir)
        val original = gradleFile.readText()
        val codePattern = Regex("""(?m)^(\\s*versionCode\\s+)\\d+(\\s*)$""")
        val namePattern = Regex("""(?m)^(\\s*versionName\\s+)['"][^'"]+['"](\\s*)$""")
        require(codePattern.findAll(original).count() == 1 && namePattern.findAll(original).count() == 1) {
            "Version metadata is ambiguous; project was not changed."
        }
        val updatedCode = codePattern.replace(original) {
            "${it.groupValues[1]}${version.versionCode}${it.groupValues[2]}"
        }
        val updated = namePattern.replace(updatedCode) {
            "${it.groupValues[1]}'${version.versionName}'${it.groupValues[2]}"
        }
        val temporary = File.createTempFile("app-build", ".gradle.tmp", gradleFile.parentFile)
        try {
            temporary.writeText(updated)
            try {
                java.nio.file.Files.move(
                    temporary.toPath(), gradleFile.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING
                )
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                java.nio.file.Files.move(
                    temporary.toPath(), gradleFile.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING
                )
            }
        } finally {
            temporary.delete()
        }
        return version
    }

    fun incrementPatch(projectDir: File): GeneratedAppVersion {
        val gradleFile = appGradleFile(projectDir)
        val original = gradleFile.readText()
        val current = read(projectDir)
        require(current.versionCode < Int.MAX_VALUE) { "versionCode has reached its maximum value." }
        val parts = current.versionName.split('.')
        require(parts.isNotEmpty() && parts.all { it.isNotEmpty() && it.all(Char::isDigit) }) {
            "versionName must use numeric dot-separated components."
        }
        val nextParts = parts.toMutableList()
        val patchIndex = if (nextParts.size >= 3) 2 else nextParts.lastIndex
        val patch = nextParts[patchIndex].toIntOrNull()
            ?: error("versionName component is too large.")
        require(patch < Int.MAX_VALUE) { "versionName patch component has reached its maximum value." }
        nextParts[patchIndex] = (patch + 1).toString()
        val next = GeneratedAppVersion(current.versionCode + 1, nextParts.joinToString("."))
        val codePattern = Regex("""(?m)^(\s*versionCode\s+)\d+(\s*)$""")
        val namePattern = Regex("""(?m)^(\s*versionName\s+)['"][^'"]+['"](\s*)$""")
        val updatedCode = codePattern.replace(original) { "${it.groupValues[1]}${next.versionCode}${it.groupValues[2]}" }
        val updated = namePattern.replace(updatedCode) { "${it.groupValues[1]}'${next.versionName}'${it.groupValues[2]}" }
        require(updated != original && codePattern.findAll(original).count() == 1 && namePattern.findAll(original).count() == 1) {
            "Version metadata is ambiguous; project was not changed."
        }
        gradleFile.writeText(updated)
        return next
    }

    private fun appGradleFile(projectDir: File): File {
        require(projectDir.exists() && projectDir.isDirectory) { "Generated project directory does not exist." }
        val root = projectDir.canonicalFile
        val file = File(root, "app/build.gradle").canonicalFile
        require(file.toPath().startsWith(root.toPath()) && file.isFile) {
            "Generated Android app Gradle file is missing or outside the project."
        }
        require(File(root, "settings.gradle").isFile) { "Directory is not a generated Android project." }
        return file
    }
}

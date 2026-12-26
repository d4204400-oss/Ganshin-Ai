package com.amgai.devengine

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Creates a portable source archive for a generated standalone Android project.
 * Build outputs, VCS metadata, local Gradle caches and symlinks are excluded.
 */
object GeneratedProjectArchive {
    private val excludedDirectories = setOf(".git", ".gradle", "build", "_backups")

    fun export(projectDir: File, archiveFile: File): File {
        require(projectDir.exists() && projectDir.isDirectory) { "Generated project directory does not exist." }
        val root = projectDir.canonicalFile
        require(File(root, "settings.gradle").isFile && File(root, "app/build.gradle").isFile) {
            "Directory is not a generated Android Gradle project."
        }
        val target = archiveFile.canonicalFile
        require(target != root && !target.toPath().startsWith(root.toPath())) {
            "Archive must be stored outside the generated project."
        }
        target.parentFile?.mkdirs()
        var included = 0
        ZipOutputStream(FileOutputStream(target)).use { zip ->
            root.walkTopDown().forEach { file ->
                if (file == root) return@forEach
                val relative = root.toPath().relativize(file.toPath()).toString().replace(File.separatorChar, '/')
                if (relative.split('/').any { it in excludedDirectories }) return@forEach
                if (Files.isSymbolicLink(file.toPath())) return@forEach
                if (!file.isFile) return@forEach
                val canonical = file.canonicalFile
                require(canonical.toPath().startsWith(root.toPath())) {
                    "Generated project contains a path outside its root."
                }
                zip.putNextEntry(ZipEntry(relative))
                FileInputStream(file).use { input -> input.copyTo(zip) }
                zip.closeEntry()
                included++
            }
        }
        check(included > 0) { "Generated project contains no exportable files." }
        return target
    }
}

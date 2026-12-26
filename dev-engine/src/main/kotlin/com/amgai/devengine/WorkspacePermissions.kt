package com.amgai.devengine

import java.io.File

/**
 * Explicit capability boundary for AMGAI's private generated-app workspace.
 *
 * These are app-internal capabilities, not Android OS permissions. They allow
 * autonomous editing of AMGAI-created files while keeping operations confined
 * to the workspace directory.
 */
enum class WorkspaceCapability {
    READ, ENUMERATE, CREATE, MODIFY, DELETE, BUILD, TEST
}

class WorkspacePermissions(
    workspaceDir: File,
    initiallyGranted: Set<WorkspaceCapability> = WorkspaceCapability.values().toSet()
) {
    private val root = workspaceDir.canonicalFile
    private val granted = initiallyGranted.toMutableSet()

    @Synchronized
    fun grant(capability: WorkspaceCapability) {
        granted.add(capability)
    }

    @Synchronized
    fun revoke(capability: WorkspaceCapability) {
        granted.remove(capability)
    }

    @Synchronized
    fun has(capability: WorkspaceCapability): Boolean = capability in granted

    fun isInsideWorkspace(target: File): Boolean {
        val candidate = target.canonicalFile
        return candidate == root || candidate.path.startsWith(root.path + File.separator)
    }

    fun canRead(target: File): Boolean =
        has(WorkspaceCapability.READ) && isInsideWorkspace(target) && target.isFile

    fun canEnumerate(target: File = root): Boolean =
        has(WorkspaceCapability.ENUMERATE) && isInsideWorkspace(target) && target.isDirectory

    fun canCreate(target: File): Boolean =
        has(WorkspaceCapability.CREATE) && isInsideWorkspace(target) &&
            (target.canonicalFile.parentFile?.let(::isInsideWorkspace) == true)

    fun canWrite(target: File): Boolean {
        if (!isInsideWorkspace(target)) return false
        return if (target.exists()) has(WorkspaceCapability.MODIFY)
        else canCreate(target)
    }

    fun canDelete(target: File): Boolean =
        has(WorkspaceCapability.DELETE) && target.canonicalFile != root &&
            isInsideWorkspace(target)

    fun readText(target: File): String {
        require(canRead(target)) { "Workspace read permission denied." }
        return target.readText()
    }

    fun writeText(target: File, content: String) {
        require(canWrite(target)) { "Workspace write permission denied." }
        target.parentFile?.mkdirs()
        target.writeText(content)
    }

    fun delete(target: File): Boolean {
        require(canDelete(target)) { "Workspace delete permission denied." }
        return target.deleteRecursively()
    }

    fun list(target: File = root): List<File> {
        require(canEnumerate(target)) { "Workspace enumeration permission denied." }
        return target.listFiles()?.toList().orEmpty()
    }
}

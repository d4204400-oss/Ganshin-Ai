package com.amgai.devengine

import java.io.File

/**
 * Capability boundary for AMGAI's private generated-app and imported-data workspace.
 *
 * These are application-level capabilities, not Android OS permissions. Importing
 * an external document still requires an explicit Android Storage Access Framework
 * picker grant. All data mutations are confined to AMGAI-owned copies in this workspace.
 */
enum class WorkspaceCapability {
    READ,
    ENUMERATE,
    CREATE,
    MODIFY,
    DELETE,
    BUILD,
    TEST,

    /** May accept a document URI only after the user selects it through SAF. */
    IMPORT_USER_SELECTED,

    /** Read data copied into AMGAI's workspace; never reads another app's private DB. */
    READ_IMPORTED_COPY,

    /** Modify records/files in an imported working copy, never the source document. */
    MODIFY_IMPORTED_COPY,

    /** Delete records/files only from an imported working copy. */
    DELETE_IMPORTED_COPY,

    /** Export an AMGAI-owned copy through a user-selected SAF destination. */
    EXPORT_COPY,

    /** Restore a prior AMGAI-created backup within the workspace. */
    RESTORE_BACKUP,

    /** Append operation history for changes made to imported copies. */
    AUDIT_IMPORTED_CHANGES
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

    /**
     * Canonical-path containment prevents ../ traversal and symlink escapes.
     * Callers must also ensure the target's parent exists before writing.
     */
    fun isInsideWorkspace(target: File): Boolean {
        val candidate = runCatching { target.canonicalFile }.getOrNull() ?: return false
        return candidate == root || candidate.path.startsWith(root.path + File.separator)
    }

    fun canRead(target: File): Boolean =
        has(WorkspaceCapability.READ) && isInsideWorkspace(target) && target.isFile

    fun canEnumerate(target: File = root): Boolean =
        has(WorkspaceCapability.ENUMERATE) && isInsideWorkspace(target) && target.isDirectory

    fun canCreate(target: File): Boolean {
        if (!has(WorkspaceCapability.CREATE) || !isInsideWorkspace(target)) return false
        val parent = target.canonicalFile.parentFile ?: return false
        return isInsideWorkspace(parent)
    }

    fun canWrite(target: File): Boolean {
        if (!isInsideWorkspace(target)) return false
        return if (target.exists()) has(WorkspaceCapability.MODIFY) else canCreate(target)
    }

    fun canDelete(target: File): Boolean =
        has(WorkspaceCapability.DELETE) && target.canonicalFile != root &&
            isInsideWorkspace(target)

    /** Permission to import is necessary but not sufficient: the Android SAF picker must grant the URI. */
    fun canImportUserSelected(): Boolean =
        has(WorkspaceCapability.IMPORT_USER_SELECTED) &&
            has(WorkspaceCapability.CREATE)

    fun canReadImportedCopy(target: File): Boolean =
        has(WorkspaceCapability.READ_IMPORTED_COPY) &&
            has(WorkspaceCapability.READ) && isInsideWorkspace(target) && target.isFile

    fun canModifyImportedCopy(target: File): Boolean =
        has(WorkspaceCapability.MODIFY_IMPORTED_COPY) &&
            has(WorkspaceCapability.MODIFY) && isInsideWorkspace(target) && target.isFile

    fun canDeleteImportedCopy(target: File): Boolean =
        has(WorkspaceCapability.DELETE_IMPORTED_COPY) &&
            has(WorkspaceCapability.DELETE) && target.canonicalFile != root &&
            isInsideWorkspace(target)

    fun canExportCopy(source: File): Boolean =
        has(WorkspaceCapability.EXPORT_COPY) &&
            has(WorkspaceCapability.READ_IMPORTED_COPY) &&
            isInsideWorkspace(source) && source.isFile

    fun canRestoreBackup(backup: File, destination: File): Boolean =
        has(WorkspaceCapability.RESTORE_BACKUP) &&
            has(WorkspaceCapability.MODIFY_IMPORTED_COPY) &&
            isInsideWorkspace(backup) && backup.isFile &&
            isInsideWorkspace(destination) && destination != root

    fun canAuditImportedChanges(auditFile: File): Boolean =
        has(WorkspaceCapability.AUDIT_IMPORTED_CHANGES) && canWrite(auditFile)

    fun readText(target: File): String {
        require(canRead(target)) { "Workspace read permission denied." }
        return target.readText()
    }

    fun writeText(target: File, content: String) {
        require(canWrite(target)) { "Workspace write permission denied." }
        target.parentFile?.mkdirs()
        require(isInsideWorkspace(target)) { "Workspace path escaped after parent creation." }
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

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
    AUDIT_IMPORTED_CHANGES,

    // Installed-app research: public metadata and user-approved visible UI only.
    DISCOVER_INSTALLED_APPS,
    READ_PUBLIC_APP_METADATA,
    OBSERVE_USER_APPROVED_SCREEN,
    ANALYZE_VISIBLE_UI,
    STORE_APP_ANALYSIS,

    // Full authoring control over AMGAI-created projects and their test fixtures.
    GENERATE_CODE,
    REFACTOR_GENERATED_CODE,
    MANAGE_PROJECT_RESOURCES,
    MANAGE_PROJECT_DEPENDENCIES,
    CREATE_TEST_FIXTURES,
    RUN_SANDBOX_TESTS,
    BUILD_GENERATED_PROJECTS,
    PACKAGE_GENERATED_PROJECTS,
    DELETE_GENERATED_PROJECTS,

    // Local learning and model lifecycle inside AMGAI's own storage.
    READ_LOCAL_MODEL_FILES,
    WRITE_LOCAL_MODEL_CHECKPOINTS,
    TRAIN_LOCAL_MODEL,
    MANAGE_LEARNING_DATA,

    // Network access is limited to public resources and must also be enabled by
    // the Android manifest/device network state; this flag is not an OS grant.
    FETCH_PUBLIC_REFERENCE_DATA,

    // Local diagnostics and recovery for AMGAI-owned files.
    READ_DIAGNOSTICS,
    EXPORT_DIAGNOSTICS,
    RESTORE_WORKSPACE_BACKUPS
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

    /** Snapshot for a capability/status screen; callers cannot mutate this set. */
    @Synchronized
    fun grantedCapabilities(): Set<WorkspaceCapability> = granted.toSet()

    /** Apply a set of grants or revocations atomically. */
    @Synchronized
    fun updateCapabilities(grant: Set<WorkspaceCapability>, revoke: Set<WorkspaceCapability>) {
        granted.removeAll(revoke)
        granted.addAll(grant)
    }

    fun canDiscoverInstalledApps(): Boolean =
        has(WorkspaceCapability.DISCOVER_INSTALLED_APPS)

    fun canReadPublicAppMetadata(): Boolean =
        has(WorkspaceCapability.READ_PUBLIC_APP_METADATA)

    fun canObserveApprovedScreen(): Boolean =
        has(WorkspaceCapability.OBSERVE_USER_APPROVED_SCREEN)

    fun canAnalyzeVisibleUi(): Boolean =
        has(WorkspaceCapability.ANALYZE_VISIBLE_UI)

    fun canGenerateCode(): Boolean =
        has(WorkspaceCapability.GENERATE_CODE) && has(WorkspaceCapability.CREATE)

    fun canRefactorCode(): Boolean =
        has(WorkspaceCapability.REFACTOR_GENERATED_CODE) && has(WorkspaceCapability.MODIFY)

    fun canGenerateOrRefactorCode(): Boolean =
        canGenerateCode() && canRefactorCode()

    fun canBuildGeneratedProjects(): Boolean =
        has(WorkspaceCapability.BUILD) &&
            has(WorkspaceCapability.BUILD_GENERATED_PROJECTS)

    fun canRunSandboxTests(): Boolean =
        has(WorkspaceCapability.TEST) &&
            has(WorkspaceCapability.RUN_SANDBOX_TESTS)

    fun canManageLocalLearning(): Boolean =
        has(WorkspaceCapability.READ_LOCAL_MODEL_FILES) &&
            has(WorkspaceCapability.WRITE_LOCAL_MODEL_CHECKPOINTS) &&
            has(WorkspaceCapability.MANAGE_LEARNING_DATA)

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

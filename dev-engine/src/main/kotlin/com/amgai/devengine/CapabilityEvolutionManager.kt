package com.amgai.devengine

import java.io.File
import java.time.Instant
import java.util.Base64
import java.util.Properties

enum class CapabilityScope {
    WORKSPACE_INTERNAL,
    USER_APPROVAL_REQUIRED,
    ANDROID_SYSTEM_PERMISSION
}

enum class CapabilityProposalState {
    PROPOSED,
    ACTIVE,
    REJECTED,
    DISABLED
}

data class CapabilityProposal(
    val id: String,
    val description: String,
    val scope: CapabilityScope,
    val state: CapabilityProposalState,
    val reason: String = ""
)

/**
 * Evidence returned by the project test runner. Construct this from an actual
 * completed test invocation; a manually fabricated report is not proof.
 */
class CapabilityValidationReport private constructor(
    val runner: String,
    val completedAt: String,
    val testCount: Int,
    val failureCount: Int,
    val passed: Boolean
) {
    companion object {
        /** Only trusted runner adapters in this module should create validation evidence. */
        internal fun fromCompletedRunner(
            runner: String,
            completedAt: String,
            testCount: Int,
            failureCount: Int,
            passed: Boolean
        ) = CapabilityValidationReport(runner, completedAt, testCount, failureCount, passed)
    }
}

data class CapabilityAuditEvent(
    val timestamp: String,
    val actor: String,
    val action: String,
    val capabilityId: String,
    val reason: String
)

/**
 * Persistent registry for AMGAI-defined capabilities.
 *
 * Registry and audit data are restricted to AMGAI's workspace. This manager
 * cannot manufacture Android permissions or access another app's private data.
 */
class CapabilityEvolutionManager(
    private val workspaceDir: File,
    private val permissions: WorkspacePermissions
) {
    private val registryFile = File(workspaceDir, "capabilities/evolved-capabilities.properties")
    private val auditFile = File(workspaceDir, "capabilities/capability-audit.log")
    private val idPattern = Regex("[a-z][a-z0-9_.-]{2,63}")

    init {
        require(permissions.isInsideWorkspace(registryFile) && permissions.isInsideWorkspace(auditFile)) {
            "Capability registry and audit log must remain inside AMGAI's workspace."
        }
    }

    @Synchronized
    fun propose(id: String, description: String, scope: CapabilityScope): CapabilityProposal {
        require(idPattern.matches(id)) { "Invalid capability identifier." }
        require(description.isNotBlank() && description.length <= 500) {
            "A short capability description is required."
        }
        require(id !in WorkspaceCapability.values().map { it.name.lowercase() }) {
            "Built-in capabilities cannot be shadowed."
        }

        val properties = load()
        val key = "capability.$id"
        if (properties.getProperty(key) != null) return readProposal(id, properties)

        properties.setProperty(key, encode(description, scope, CapabilityProposalState.PROPOSED, ""))
        save(properties)
        audit("PROPOSE", id, "Capability proposal created", "amgai")
        return CapabilityProposal(id, description, scope, CapabilityProposalState.PROPOSED)
    }

    /**
     * Activation requires evidence created by a completed runner adapter.
     * The report constructor is private; callers cannot instantiate arbitrary evidence.
     */
    @Synchronized
    fun activate(
        id: String,
        validation: CapabilityValidationReport,
        userApproved: Boolean = false
    ): CapabilityProposal {
        require(validation.runner.isNotBlank() && validation.runner.length <= 120) {
            "A named validation runner is required."
        }
        require(validation.testCount > 0 && validation.failureCount >= 0) {
            "A completed test run with at least one test is required."
        }
        require(validation.failureCount == 0 && validation.passed) {
            "Capability implementation tests must pass before activation."
        }
        val completed = runCatching { Instant.parse(validation.completedAt) }.getOrNull()
        require(completed != null && !completed.isAfter(Instant.now())) {
            "A valid completed-at timestamp is required."
        }
        val validationReason = "Validated by ${validation.runner}: ${validation.testCount} tests passed"
        val properties = load()
        val current = readProposal(id, properties)
        require(current.state != CapabilityProposalState.REJECTED) {
            "Rejected capabilities cannot be activated."
        }
        when (current.scope) {
            CapabilityScope.WORKSPACE_INTERNAL -> Unit
            CapabilityScope.USER_APPROVAL_REQUIRED -> require(userApproved) {
                "Explicit user approval is required."
            }
            CapabilityScope.ANDROID_SYSTEM_PERMISSION -> throw IllegalStateException(
                "Android permissions must be requested through Android's official consent/settings flow."
            )
        }
        properties.setProperty(
            "capability.$id",
            encode(current.description, current.scope, CapabilityProposalState.ACTIVE, validationReason.take(500))
        )
        save(properties)
        audit("ACTIVATE", id, validationReason.take(500), "amgai")
        return current.copy(state = CapabilityProposalState.ACTIVE, reason = validationReason.take(500))
    }

    @Synchronized
    fun reject(id: String, reason: String, actor: String = "amgai"): CapabilityProposal {
        require(reason.isNotBlank())
        val properties = load()
        val current = readProposal(id, properties)
        properties.setProperty(
            "capability.$id",
            encode(current.description, current.scope, CapabilityProposalState.REJECTED, reason.take(500))
        )
        save(properties)
        audit("REJECT", id, reason.take(500), actor)
        return current.copy(state = CapabilityProposalState.REJECTED, reason = reason.take(500))
    }

    /** Disable an active capability without deleting its proposal or history. */
    @Synchronized
    fun disable(id: String, reason: String, actor: String = "amgai"): CapabilityProposal {
        require(reason.isNotBlank() && reason.length <= 500)
        val properties = load()
        val current = readProposal(id, properties)
        require(current.state == CapabilityProposalState.ACTIVE) {
            "Only an active capability can be disabled."
        }
        properties.setProperty(
            "capability.$id",
            encode(current.description, current.scope, CapabilityProposalState.DISABLED, reason)
        )
        save(properties)
        audit("DISABLE", id, reason, actor)
        return current.copy(state = CapabilityProposalState.DISABLED, reason = reason)
    }

    @Synchronized
    fun get(id: String): CapabilityProposal? {
        val properties = load()
        if (properties.getProperty("capability.$id") == null) return null
        return readProposal(id, properties)
    }

    @Synchronized
    fun all(): List<CapabilityProposal> {
        val properties = load()
        return properties.stringPropertyNames()
            .filter { it.startsWith("capability.") }
            .mapNotNull { key -> runCatching { readProposal(key.removePrefix("capability."), properties) }.getOrNull() }
            .sortedBy { it.id }
    }

    @Synchronized
    fun auditTrail(): List<CapabilityAuditEvent> {
        if (!auditFile.isFile) return emptyList()
        require(permissions.isInsideWorkspace(auditFile) && permissions.canRead(auditFile)) {
            "Workspace permission denied for capability audit log."
        }
        return auditFile.readLines().mapNotNull { line ->
            runCatching {
                val fields = line.split('|')
                require(fields.size == 5)
                CapabilityAuditEvent(
                    timestamp = decode(fields[0]),
                    actor = decode(fields[1]),
                    action = decode(fields[2]),
                    capabilityId = decode(fields[3]),
                    reason = decode(fields[4])
                )
            }.getOrNull()
        }
    }

    private fun audit(action: String, id: String, reason: String, actor: String) {
        require(permissions.isInsideWorkspace(auditFile) && permissions.canWrite(auditFile)) {
            "Workspace permission denied for capability audit log."
        }
        val parent = requireNotNull(auditFile.parentFile)
        if (!parent.exists()) {
            require(permissions.canCreate(parent) && parent.mkdirs()) {
                "Workspace permission denied for capability audit directory."
            }
        }
        val fields = listOf(Instant.now().toString(), actor, action, id, reason)
        auditFile.appendText(fields.joinToString("|") { encode(it) } + "\n")
    }

    private fun readProposal(id: String, properties: Properties): CapabilityProposal {
        val raw = properties.getProperty("capability.$id")
            ?: throw IllegalArgumentException("Unknown capability proposal: $id")
        val fields = raw.split('|', limit = 4)
        require(fields.size == 4) { "Corrupt capability registry entry." }
        return CapabilityProposal(
            id = id,
            description = decode(fields[0]),
            scope = CapabilityScope.valueOf(fields[1]),
            state = CapabilityProposalState.valueOf(fields[2]),
            reason = decode(fields[3])
        )
    }

    private fun encode(
        description: String,
        scope: CapabilityScope,
        state: CapabilityProposalState,
        reason: String
    ): String = listOf(encode(description), scope.name, state.name, encode(reason)).joinToString("|")

    private fun encode(value: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(Charsets.UTF_8))

    private fun decode(value: String): String =
        String(Base64.getUrlDecoder().decode(value), Charsets.UTF_8)

    private fun load(): Properties {
        val properties = Properties()
        if (registryFile.isFile) {
            require(permissions.isInsideWorkspace(registryFile) && permissions.canRead(registryFile)) {
                "Workspace permission denied for capability registry."
            }
            registryFile.inputStream().use(properties::load)
        }
        return properties
    }

    private fun save(properties: Properties) {
        require(permissions.isInsideWorkspace(registryFile))
        val parent = requireNotNull(registryFile.parentFile)
        if (!parent.exists()) {
            require(permissions.canCreate(parent) && parent.mkdirs()) {
                "Workspace permission denied for capability registry directory."
            }
        }
        require(permissions.canWrite(registryFile) || (!registryFile.exists() && permissions.canCreate(registryFile))) {
            "Workspace permission denied for capability registry."
        }
        val temp = File(parent, registryFile.name + ".tmp")
        require(permissions.canCreate(temp) || permissions.canWrite(temp)) {
            "Workspace permission denied for temporary registry file."
        }
        temp.outputStream().use { properties.store(it, "AMGAI evolved capability registry") }
        if (!temp.renameTo(registryFile)) {
            temp.copyTo(registryFile, overwrite = true)
            temp.delete()
        }
    }
}

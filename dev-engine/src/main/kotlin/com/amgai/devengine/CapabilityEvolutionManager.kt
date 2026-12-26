package com.amgai.devengine

import java.io.File
import java.util.Properties

/**
 * Evolvable registry for AMGAI-defined capabilities.
 *
 * It can add new application-level capability definitions at runtime and persist
 * them in AMGAI's workspace. It cannot manufacture Android permissions, cross the
 * workspace boundary, or grant access to another app's private data.
 */
enum class CapabilityScope {
    WORKSPACE_INTERNAL,
    USER_APPROVAL_REQUIRED,
    ANDROID_SYSTEM_PERMISSION
}

enum class CapabilityProposalState {
    PROPOSED,
    ACTIVE,
    REJECTED
}

data class CapabilityProposal(
    val id: String,
    val description: String,
    val scope: CapabilityScope,
    val state: CapabilityProposalState,
    val reason: String = ""
)

class CapabilityEvolutionManager(
    private val workspaceDir: File,
    private val permissions: WorkspacePermissions
) {
    private val registryFile = File(workspaceDir, "capabilities/evolved-capabilities.properties")
    private val idPattern = Regex("[a-z][a-z0-9_.-]{2,63}")

    init {
        require(permissions.isInsideWorkspace(registryFile)) {
            "Capability registry must remain inside AMGAI's workspace."
        }
    }

    /**
     * Register a proposed future capability. A proposal is not a grant.
     * IDs are stable machine-readable names and cannot shadow built-in enum entries.
     */
    @Synchronized
    fun propose(
        id: String,
        description: String,
        scope: CapabilityScope
    ): CapabilityProposal {
        require(idPattern.matches(id)) { "Invalid capability identifier." }
        require(description.isNotBlank() && description.length <= 500) {
            "A short capability description is required."
        }
        require(id !in WorkspaceCapability.values().map { it.name.lowercase() }) {
            "Built-in capabilities cannot be shadowed."
        }

        val properties = load()
        val key = "capability.$id"
        if (properties.getProperty(key) != null) {
            return readProposal(id, properties)
        }
        properties.setProperty(key, encode(description, scope, CapabilityProposalState.PROPOSED, ""))
        save(properties)
        return CapabilityProposal(id, description, scope, CapabilityProposalState.PROPOSED)
    }

    /**
     * Activate a tested workspace-only capability. The caller must supply evidence
     * that its implementation tests passed. Other scopes remain proposals until
     * the appropriate explicit approval flow is completed outside this manager.
     */
    @Synchronized
    fun activate(
        id: String,
        implementationTestsPassed: Boolean,
        userApproved: Boolean = false
    ): CapabilityProposal {
        val properties = load()
        val current = readProposal(id, properties)
        require(current.state != CapabilityProposalState.REJECTED) {
            "Rejected capabilities cannot be activated."
        }
        require(implementationTestsPassed) {
            "Capability implementation tests must pass before activation."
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
            encode(current.description, current.scope, CapabilityProposalState.ACTIVE, "Tests passed")
        )
        save(properties)
        return current.copy(state = CapabilityProposalState.ACTIVE, reason = "Tests passed")
    }

    @Synchronized
    fun reject(id: String, reason: String): CapabilityProposal {
        require(reason.isNotBlank())
        val properties = load()
        val current = readProposal(id, properties)
        properties.setProperty(
            "capability.$id",
            encode(current.description, current.scope, CapabilityProposalState.REJECTED, reason.take(500))
        )
        save(properties)
        return current.copy(state = CapabilityProposalState.REJECTED, reason = reason.take(500))
    }

    @Synchronized
    fun get(id: String): CapabilityProposal? {
        val properties = load()
        if (properties.getProperty("capability.$id") == null) return null
        return readProposal(id, properties)
    }

    @Synchronized
    fun all(): List<CapabilityProposal> =
        load().stringPropertyNames()
            .filter { it.startsWith("capability.") }
            .mapNotNull { key -> runCatching { readProposal(key.removePrefix("capability."), load()) }.getOrNull() }
            .sortedBy { it.id }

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
    ): String = listOf(description, scope.name, state.name, reason)
        .joinToString("|") { encode(it) }

    private fun encode(value: String): String =
        java.util.Base64.getEncoder().encodeToString(value.toByteArray(Charsets.UTF_8))

    private fun decode(value: String): String =
        String(java.util.Base64.getDecoder().decode(value), Charsets.UTF_8)

    private fun load(): Properties {
        val properties = Properties()
        if (registryFile.isFile) registryFile.inputStream().use(properties::load)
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

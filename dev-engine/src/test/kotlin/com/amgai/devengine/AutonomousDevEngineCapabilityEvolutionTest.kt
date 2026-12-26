package com.amgai.devengine

import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.file.Files

class AutonomousDevEngineCapabilityEvolutionTest {
    @Test
    fun enginePersistsNewCapabilityGapsForFutureReview() {
        val root = Files.createTempDirectory("amgai-engine-capabilities").toFile()
        try {
            val engine = AutonomousDevEngine(root)
            val proposal = engine.proposeCapabilityForGap(
                capabilityId = "workspace.analysis.timeline",
                reason = "Need a timeline report for generated-project analysis"
            )

            assertEquals(CapabilityProposalState.PROPOSED, proposal.state)
            assertEquals(1, engine.pendingCapabilityProposals().size)

            val restartedEngine = AutonomousDevEngine(root)
            assertEquals(
                "workspace.analysis.timeline",
                restartedEngine.pendingCapabilityProposals().single().id
            )
        } finally {
            root.deleteRecursively()
        }
    }
}

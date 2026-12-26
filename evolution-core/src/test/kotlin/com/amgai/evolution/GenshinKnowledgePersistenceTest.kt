package com.amgai.evolution

import com.amgai.aicore.ActionType
import com.amgai.gamecore.GenshinKnowledgeBase
import com.amgai.gamecore.GenshinKnowledgeDomain
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GenshinKnowledgePersistenceTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `reference and measured gameplay knowledge survive storage reload`() {
        val store = ExperienceMemoryStore(temporaryFolder.newFolder("memory"))
        val base = GenshinKnowledgeBase()
        base.observeGameplay(
            GenshinKnowledgeDomain.EXPLORATION,
            "Route transition",
            "A measured route transition was observed.",
            listOf("route", "exploration"),
            101L,
            ActionType.MOVE_NORTH,
            0.3,
            0.9
        )
        val learned = base.observeGameplay(
            GenshinKnowledgeDomain.EXPLORATION,
            "Route transition",
            "A measured route transition was observed.",
            listOf("route", "exploration"),
            102L,
            ActionType.MOVE_NORTH,
            0.2,
            0.9
        )
        assertNotNull(learned)

        store.saveGenshinKnowledgeEntries(base.snapshot())
        val restored = GenshinKnowledgeBase().apply {
            restore(store.loadGenshinKnowledgeEntries())
        }
        val result = restored.search("route", GenshinKnowledgeDomain.EXPLORATION)
            .first { it.id == learned!!.id }
        assertEquals(2L, result.observationCount)
        assertEquals(0.5, result.measuredOutcomeSum, 1e-6)
        assertEquals("AMGAI gameplay observations", result.sourceLabel)
        assertTrue(restored.search("Anemo", GenshinKnowledgeDomain.ELEMENT).isNotEmpty())
    }
}

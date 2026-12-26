package com.amgai.gamecore

import com.amgai.aicore.ActionType
import org.junit.Assert.*
import org.junit.Test

class GenshinKnowledgeBaseTest {
    @Test
    fun `starter knowledge covers core elements and reference catalogs`() {
        val base = GenshinKnowledgeBase()
        assertEquals(7, base.search("element", GenshinKnowledgeDomain.ELEMENT, 20).size)
        assertTrue(base.search("artifact set", GenshinKnowledgeDomain.ARTIFACT).isNotEmpty())
        assertTrue(base.search("climbing swimming gliding", GenshinKnowledgeDomain.EXPLORATION).isNotEmpty())
    }

    @Test
    fun `search ranks title and tags above summary matches`() {
        val base = GenshinKnowledgeBase()
        val results = base.search("Pyro")
        assertEquals("Pyro", results.first().title)
    }

    @Test
    fun `gameplay fact requires two distinct confident visual observations`() {
        val base = GenshinKnowledgeBase()
        assertNull(base.observeGameplay(
            GenshinKnowledgeDomain.EXPLORATION, "Glide transition", "Gliding animation observed.",
            listOf("glide"), 100L, ActionType.MOVE_NORTH, 0.4, 0.9
        ))
        assertNull(base.observeGameplay(
            GenshinKnowledgeDomain.EXPLORATION, "Glide transition", "Gliding animation observed.",
            listOf("glide"), 100L, ActionType.MOVE_NORTH, 0.4, 0.9
        ))
        val learned = base.observeGameplay(
            GenshinKnowledgeDomain.EXPLORATION, "Glide transition", "Gliding animation observed.",
            listOf("glide"), 101L, ActionType.MOVE_NORTH, 0.2, 0.8
        )
        assertNotNull(learned)
        assertEquals(2L, learned!!.observationCount)
        assertEquals(0.6, learned.measuredOutcomeSum, 1e-6)
        assertEquals("AMGAI gameplay observations", learned.sourceLabel)
    }

    @Test
    fun `reference entries reject non secure provenance and invalid confidence`() {
        val base = GenshinKnowledgeBase()
        assertFalse(base.upsert(GenshinKnowledgeEntry(
            "bad_source", GenshinKnowledgeDomain.COMBAT, "Bad", "Not trusted",
            sourceUrl = "http://example.com", sourceLabel = "test"
        )))
        assertFalse(base.upsert(GenshinKnowledgeEntry(
            "bad_confidence", GenshinKnowledgeDomain.COMBAT, "Bad", "Not trusted",
            confidence = 1.5
        )))
    }

    @Test
    fun `snapshot restore retains source provenance and learned outcomes`() {
        val base = GenshinKnowledgeBase()
        base.observeGameplay(
            GenshinKnowledgeDomain.COMBAT, "Dodge response", "Enemy attack avoided.",
            listOf("dodge"), 11L, ActionType.DODGE_DASH, 0.7, 0.9
        )
        base.observeGameplay(
            GenshinKnowledgeDomain.COMBAT, "Dodge response", "Enemy attack avoided.",
            listOf("dodge"), 12L, ActionType.DODGE_DASH, 0.5, 0.9
        )
        val restored = GenshinKnowledgeBase(base.snapshot())
        val result = restored.search("dodge", GenshinKnowledgeDomain.COMBAT).single()
        assertEquals(2L, result.observationCount)
        assertEquals(1.2, result.measuredOutcomeSum, 1e-6)
    }
    @Test
    fun `measured gameplay knowledge creates only soft action preferences`() {
        val base = GenshinKnowledgeBase()
        base.observeGameplay(
            GenshinKnowledgeDomain.COMBAT, "Dodge response", "Enemy attack avoided.",
            listOf("dodge"), 21L, ActionType.DODGE_DASH, 0.7, 0.9
        )
        base.observeGameplay(
            GenshinKnowledgeDomain.COMBAT, "Dodge response", "Enemy attack avoided.",
            listOf("dodge"), 22L, ActionType.DODGE_DASH, 0.5, 0.9
        )
        val combatBias = base.actionBias(GenshinKnowledgeDomain.COMBAT)
        assertTrue(combatBias[ActionType.DODGE_DASH.index] > 0f)
        assertTrue(combatBias.all { it in -0.12f..0.12f })
        assertEquals(0f, base.actionBias(GenshinKnowledgeDomain.EXPLORATION)[ActionType.DODGE_DASH.index], 1e-6f)
    }

    @Test
    fun `non-weapon boss and consumable references remain searchable by domain`() {
        val base = GenshinKnowledgeBase()
        assertTrue(base.upsert(GenshinKnowledgeEntry(
            id = "reference_boss_test_boss",
            domain = GenshinKnowledgeDomain.ENEMY,
            title = "Test World Boss",
            summary = "Reference metadata for a world boss.",
            tags = listOf("boss", "world_boss"),
            sourceUrl = "https://genshin.jmp.blue/boss/all?lang=en",
            sourceLabel = "genshin.dev community static-data API (unofficial)",
            confidence = 0.82
        )))
        assertTrue(base.upsert(GenshinKnowledgeEntry(
            id = "reference_consumables_test_food",
            domain = GenshinKnowledgeDomain.RESOURCE,
            title = "Test Consumable",
            summary = "Reference metadata for a consumable item.",
            tags = listOf("consumables", "resource"),
            sourceUrl = "https://genshin.jmp.blue/consumables/all?lang=en",
            sourceLabel = "genshin.dev community static-data API (unofficial)",
            confidence = 0.82
        )))
        assertEquals("Test World Boss", base.search("world boss", GenshinKnowledgeDomain.ENEMY).single().title)
        assertEquals("Test Consumable", base.search("consumable", GenshinKnowledgeDomain.RESOURCE).single().title)
    }

}

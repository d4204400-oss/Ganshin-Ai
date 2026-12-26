package com.amgai.core

import com.amgai.gamecore.GenshinKnowledgeDomain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class GenshinReferenceSyncTest {
    @Test
    fun `type discovery keeps only explicitly allowed non weapon categories`() {
        val types = GenshinReferenceSync.parseTypeNames(
            """{"characters":"/characters","weapons":"/weapons","boss":"/boss","consumables":"/consumables","materials":"/materials","nations":"/nations"}"""
        )

        assertEquals(setOf("characters", "boss", "consumables", "materials", "nations"), types)
        assertTrue("weapons" !in types)
    }

    @Test
    fun `object payload imports named boss facts and nested metadata`() {
        val endpoint = "https://genshin.jmp.blue/boss/all?lang=en"
        val entries = GenshinReferenceSync.parseEntries(
            "boss",
            """{"stormterror":{"name":"Stormterror","description":"A great dragon of Mondstadt.","drops":[{"name":"Dvalin's Plume"}],"resistance":{"name":"Anemo"}}}""",
            endpoint
        )

        assertEquals(1, entries.size)
        assertEquals("Stormterror", entries.single().title)
        assertEquals(GenshinKnowledgeDomain.ENEMY, entries.single().domain)
        assertTrue(entries.single().summary.contains("Dvalin's Plume"))
        assertTrue(entries.single().summary.contains("Anemo"))
        assertEquals(endpoint, entries.single().sourceUrl)
    }

    @Test
    fun `array payload imports named entries`() {
        val endpoint = "https://genshin.jmp.blue/consumables/all?lang=en"
        val entries = GenshinReferenceSync.parseEntries(
            "consumables",
            """[{"name":"Sunsettia","description":"A fruit found in the wild."}]""",
            endpoint
        )

        assertEquals(1, entries.size)
        assertEquals("Sunsettia", entries.single().title)
        assertEquals(GenshinKnowledgeDomain.RESOURCE, entries.single().domain)
    }

    @Test
    fun `data array envelope imports named entries`() {
        val endpoint = "https://genshin.jmp.blue/boss/all?lang=en"
        val entries = GenshinReferenceSync.parseEntries(
            "boss",
            """{"data":[{"name":"Weekly Boss","description":"A test entry."}]}""",
            endpoint
        )

        assertEquals("Weekly Boss", entries.single().title)
    }

    @Test
    fun `empty allowed category payload is rejected for retry`() {
        try {
            GenshinReferenceSync.parseEntries(
                "boss", "[]", "https://genshin.jmp.blue/boss/all?lang=en"
            )
            fail("An empty category response must not count as a completed sync.")
        } catch (_: IllegalArgumentException) {
            // Expected: the sync coordinator treats this category as incomplete.
        }
    }

    @Test
    fun `unknown or disallowed categories are never imported`() {
        val payload = """{"sample":{"name":"Sample entry"}}"""
        assertTrue(GenshinReferenceSync.parseEntries("weapons", payload, "https://example.org").isEmpty())
        assertTrue(GenshinReferenceSync.parseEntries("unknown", payload, "https://example.org").isEmpty())
    }
}

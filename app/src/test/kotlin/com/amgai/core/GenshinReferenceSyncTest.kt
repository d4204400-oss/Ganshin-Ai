package com.amgai.core

import com.amgai.gamecore.GenshinKnowledgeDomain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
    fun `unknown or disallowed categories are never imported`() {
        val payload = """{"sample":{"name":"Sample entry"}}"""
        assertTrue(GenshinReferenceSync.parseEntries("weapons", payload, "https://example.org").isEmpty())
        assertTrue(GenshinReferenceSync.parseEntries("unknown", payload, "https://example.org").isEmpty())
    }
}

package com.amgai.core

import com.amgai.gamecore.NormalizedBox
import com.amgai.gamecore.RecognizedText
import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VisibleUiFunctionalMapTest {
    @Test
    fun derivesCautiousScreenPurposeAndObservedTransitions() {
        val root = Files.createTempDirectory("amgai-functional-map").toFile()
        fun line(text: String) = RecognizedText(
            text, NormalizedBox(0.1f, 0.2f, 0.3f, 0.05f, "recognized_text", 0.9f), 0.9f
        )
        val home = VisibleUiAnalyzer.analyze("map.app", 800, 600, listOf(line("Home")), 10L)
        val settings = VisibleUiAnalyzer.analyze("map.app", 800, 600, listOf(line("Settings")), 20L)
        assertNotNull(VisibleUiAnalyzer.save(root, home))
        assertNotNull(VisibleUiAnalyzer.save(root, settings))
        assertNotNull(VisibleUiTransitionStore.append(root, home, settings))
        assertNotNull(VisibleUiFlowGraph.build(root, "map.app"))

        val output = VisibleUiFunctionalMap.build(root, "map.app")
        assertNotNull(output)
        val map = JSONObject(requireNotNull(output).readText())
        val screens = map.getJSONArray("screens")
        assertEquals(2, screens.length())
        val homePurpose = (0 until screens.length())
            .map { screens.getJSONObject(it).getString("possiblePurpose") }
        assertTrue(homePurpose.contains("الشاشة الرئيسية أو موجز المحتوى"))
        assertEquals(1, map.getJSONArray("observedTransitions").length())
        assertTrue(map.getString("inferenceNotice").isNotBlank())
        root.deleteRecursively()
    }

    @Test
    fun refusesGraphForDifferentPackage() {
        val root = Files.createTempDirectory("amgai-functional-map-isolation").toFile()
        assertEquals(null, VisibleUiFunctionalMap.build(root, "not.selected.app"))
        root.deleteRecursively()
    }
}

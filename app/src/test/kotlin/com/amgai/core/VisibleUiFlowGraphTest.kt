package com.amgai.core

import com.amgai.gamecore.NormalizedBox
import com.amgai.gamecore.RecognizedText
import java.io.File
import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VisibleUiFlowGraphTest {
    private fun line(text: String) = RecognizedText(
        text, NormalizedBox(0.1f, 0.2f, 0.3f, 0.05f, "recognized_text", 0.9f), 0.9f
    )

    @Test
    fun buildsNodesAndAggregatesRepeatedTransitionsWithoutRawLabels() {
        val root = Files.createTempDirectory("amgai-flow-graph").toFile()
        val first = VisibleUiAnalyzer.analyze("sample.app", 800, 600, listOf(line("Home")), 10L)
        val second = VisibleUiAnalyzer.analyze("sample.app", 800, 600, listOf(line("Settings")), 20L)
        assertNotNull(VisibleUiAnalyzer.save(root, first))
        assertNotNull(VisibleUiAnalyzer.save(root, second))
        repeat(2) { VisibleUiTransitionStore.append(root, first, second) }

        val graphFile = VisibleUiFlowGraph.build(root, "sample.app")
        assertNotNull(graphFile)
        val graph = JSONObject(requireNotNull(graphFile).readText())
        assertEquals(2, graph.getJSONArray("nodes").length())
        assertEquals(1, graph.getJSONArray("edges").length())
        val edge = graph.getJSONArray("edges").getJSONObject(0)
        assertEquals(2, edge.getInt("observations"))
        assertTrue(!graph.toString().contains("Home"))
        assertTrue(!graph.toString().contains("Settings"))
        root.deleteRecursively()
    }

    @Test
    fun ignoresMalformedLinesAndDoesNotMixPackages() {
        val root = Files.createTempDirectory("amgai-flow-graph-isolation").toFile()
        val first = VisibleUiAnalyzer.analyze("one.app", 100, 100, listOf(line("Home")), 10L)
        val other = VisibleUiAnalyzer.analyze("two.app", 100, 100, listOf(line("Settings")), 20L)
        VisibleUiAnalyzer.save(root, first)
        VisibleUiAnalyzer.save(root, other)
        val log = File(root, "app-lab/analysis/one.app-transitions.jsonl")
        log.appendText("not-json\n")
        VisibleUiTransitionStore.append(root, first, other)

        val graphFile = VisibleUiFlowGraph.build(root, "one.app")
        assertNotNull(graphFile)
        val graph = JSONObject(requireNotNull(graphFile).readText())
        assertEquals(1, graph.getJSONArray("nodes").length())
        assertEquals(0, graph.getJSONArray("edges").length())
        root.deleteRecursively()
    }
}

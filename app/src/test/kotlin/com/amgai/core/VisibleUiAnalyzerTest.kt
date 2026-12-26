package com.amgai.core

import com.amgai.gamecore.NormalizedBox
import com.amgai.gamecore.RecognizedText
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VisibleUiAnalyzerTest {
    private fun line(text: String, x: Float = 0.1f) = RecognizedText(
        text = text,
        box = NormalizedBox(x, 0.2f, 0.3f, 0.05f, "recognized_text", 0.95f),
        confidence = 0.95f
    )

    @Test
    fun keepsSafeLabelsAndClassifiesCommonControls() {
        val snapshot = VisibleUiAnalyzer.analyze(
            packageId = "example.app",
            frameWidth = 1000,
            frameHeight = 2000,
            recognized = listOf(line("Continue"), line("Home", 0.5f), line("Welcome"))
        )

        assertEquals(3, snapshot.elements.size)
        assertEquals(VisibleElementKind.BUTTON, snapshot.elements[0].kind)
        assertEquals(VisibleElementKind.NAVIGATION, snapshot.elements[1].kind)
        assertEquals(VisibleElementKind.TEXT_LABEL, snapshot.elements[2].kind)
        assertTrue(snapshot.signature.length == 64)
    }

    @Test
    fun excludesLikelyPersonalAndDynamicValues() {
        val snapshot = VisibleUiAnalyzer.analyze(
            packageId = "example.app",
            frameWidth = 100,
            frameHeight = 100,
            recognized = listOf(
                line("person@example.com"),
                line("+964 770 123 4567"),
                line("Verification code"),
                line("482913"),
                line("Settings")
            )
        )

        assertEquals(listOf("Settings"), snapshot.elements.map { it.safeLabel })
    }

    @Test
    fun persistsStructuredSnapshotWithoutScreenshotData() {
        val root = Files.createTempDirectory("amgai-ui-test").toFile()
        val snapshot = VisibleUiAnalyzer.analyze(
            packageId = "example.app",
            frameWidth = 800,
            frameHeight = 600,
            recognized = listOf(line("Settings"))
        )

        val saved = VisibleUiAnalyzer.save(root, snapshot)
        assertNotNull(saved)
        val content = requireNotNull(saved).readText()
        assertTrue(content.contains("\"elements\""))
        assertTrue(content.contains("\"Settings\""))
        assertTrue(!content.contains("pixelsArgb"))
        root.deleteRecursively()
    }
}

package com.amgai.gamecore

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HudSemanticTelemetryTest {
    private fun line(text: String): RecognizedText = RecognizedText(
        text = text,
        box = NormalizedBox(
            x = 0.1f,
            y = 0.1f,
            w = 0.2f,
            h = 0.03f,
            label = "recognized_text",
            confidence = 1f
        )
    )

    @Test
    fun `interaction prompt contributes a low semantic signal`() {
        assertEquals(0.25f, hudSemanticSignal(listOf(line("Interact"))), 1e-6f)
    }

    @Test
    fun `combat and numeric HUD categories contribute distinct signals`() {
        assertEquals(0.50f, hudSemanticSignal(listOf(line("Boss"))), 1e-6f)
        assertEquals(0.75f, hudSemanticSignal(listOf(line("123"))), 1e-6f)
        assertEquals(1.0f, hudSemanticSignal(listOf(line("75%"))), 1e-6f)
    }

    @Test
    fun `unknown OCR and repeated category lines do not inflate semantic signal`() {
        assertEquals(0f, hudSemanticSignal(listOf(line("unrecognized words"))), 1e-6f)
        assertEquals(
            0.50f,
            hudSemanticSignal(listOf(line("Boss"), line("HP"), line("unrecognized words"))),
            1e-6f
        )
    }

    @Test
    fun `low confidence OCR is ignored and stronger duplicate wins`() {
        val weak = RecognizedText("Boss", line("Boss").box, confidence = 0.30f)
        val medium = RecognizedText("Boss", line("Boss").box, confidence = 0.60f)
        val strong = RecognizedText("HP", line("HP").box, confidence = 0.90f)
        assertEquals(0.45f, hudSemanticSignal(listOf(weak, medium, strong)), 1e-6f)
    }

    private fun sceneEvent(
        transition: String,
        confidence: Float = 0.9f,
        label: String = "enemy_or_hazard"
    ) = SceneTemporalEvent(
        trackId = 1L,
        label = label,
        transition = transition,
        box = line("123").box,
        confidence = confidence
    )

    @Test
    fun `tracked scene transitions produce bounded temporal signals`() {
        assertEquals(0.35f * 0.9f, sceneTemporalSignal(listOf(sceneEvent("appeared"))), 1e-6f)
        assertEquals(0.55f * 0.9f, sceneTemporalSignal(listOf(sceneEvent("moved"))), 1e-6f)
        assertEquals(0.75f * 0.9f, sceneTemporalSignal(listOf(sceneEvent("disappeared"))), 1e-6f)
    }

    @Test
    fun `weak and unsupported scene events are ignored`() {
        assertEquals(0f, sceneTemporalSignal(listOf(sceneEvent("appeared", 0.3f))), 1e-6f)
        assertEquals(0f, sceneTemporalSignal(listOf(sceneEvent("unknown_transition"))), 1e-6f)
    }

    @Test
    fun `duplicate scene transitions do not inflate temporal signal`() {
        val first = sceneEvent("appeared", label = "enemy_or_hazard")
        val duplicate = sceneEvent("appeared", label = "enemy_or_hazard")
        assertEquals(0.35f * 0.9f, sceneTemporalSignal(listOf(first, duplicate)), 1e-6f)
    }

    @Test
    fun `multiple distinct HUD categories are combined deterministically`() {
        val signal = hudSemanticSignal(listOf(line("Interact"), line("Boss"), line("75%")))
        assertEquals((0.25f + 0.50f + 1.0f) / 3f, signal, 1e-6f)
        assertTrue(signal in 0f..1f)
    }
}

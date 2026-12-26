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
    fun identifiesInputHintsAndRepeatedVerticalListRows() {
        val snapshot = VisibleUiAnalyzer.analyze(
            packageId = "example.app",
            frameWidth = 1000,
            frameHeight = 2000,
            recognized = listOf(
                line("Search...", 0.1f),
                line("First item", 0.4f).copy(box = NormalizedBox(0.4f, 0.1f, 0.4f, 0.04f, "recognized_text", 0.95f)),
                line("Second item", 0.4f).copy(box = NormalizedBox(0.4f, 0.2f, 0.4f, 0.04f, "recognized_text", 0.95f)),
                line("Third item", 0.4f).copy(box = NormalizedBox(0.4f, 0.3f, 0.4f, 0.04f, "recognized_text", 0.95f))
            )
        )
        assertEquals(VisibleElementKind.INPUT_FIELD, snapshot.elements.first().kind)
        assertTrue(snapshot.elements.filter { it.safeLabel.contains("item") }.all { it.kind == VisibleElementKind.LIST_ITEM })
    }

    @Test
    fun recognizesExpandedEnglishAndArabicInputPlaceholders() {
        val labels = listOf("Search apps", "Enter your query", "Type a message", "ابحث عن التطبيقات", "اكتب للبحث")
        val snapshot = VisibleUiAnalyzer.analyze(
            packageId = "example.app",
            frameWidth = 1000,
            frameHeight = 2000,
            recognized = labels.map { line(it) }
        )
        assertEquals(labels.size, snapshot.elements.size)
        assertTrue(snapshot.elements.all { it.kind == VisibleElementKind.INPUT_FIELD })
    }

    @Test
    fun recognizesExplicitCheckboxLabels() {
        val labels = listOf("Remember me", "I agree", "تذكرني", "أوافق")
        val snapshot = VisibleUiAnalyzer.analyze(
            packageId = "example.app",
            frameWidth = 1000,
            frameHeight = 2000,
            recognized = labels.map { line(it) }
        )
        assertEquals(labels.size, snapshot.elements.size)
        assertTrue(snapshot.elements.all { it.kind == VisibleElementKind.CHECKBOX })
    }

    @Test
    fun recognizesExplicitSwitchLabels() {
        val labels = listOf("Enable notifications", "Disable notifications", "تشغيل الإشعارات", "إيقاف الإشعارات")
        val snapshot = VisibleUiAnalyzer.analyze(
            packageId = "example.app",
            frameWidth = 1000,
            frameHeight = 2000,
            recognized = labels.map { line(it) }
        )
        assertEquals(labels.size, snapshot.elements.size)
        assertTrue(snapshot.elements.all { it.kind == VisibleElementKind.SWITCH })
    }

    @Test
    fun recognizesExplicitSelectionPrompts() {
        val labels = listOf("Select...", "Choose an option", "Select a country", "اختر...", "اختر خياراً")
        val snapshot = VisibleUiAnalyzer.analyze(
            packageId = "example.app",
            frameWidth = 1000,
            frameHeight = 2000,
            recognized = labels.map { line(it) }
        )
        assertEquals(labels.size, snapshot.elements.size)
        assertTrue(snapshot.elements.all { it.kind == VisibleElementKind.SELECT_FIELD })
    }

    @Test
    fun recognizesExplicitMultilineInputPrompts() {
        val labels = listOf("Write a comment", "Enter description", "Type your message", "اكتب تعليقاً", "أدخل وصفاً")
        val snapshot = VisibleUiAnalyzer.analyze(
            packageId = "example.app",
            frameWidth = 1000,
            frameHeight = 2000,
            recognized = labels.map { line(it) }
        )
        assertEquals(labels.size, snapshot.elements.size)
        assertTrue(snapshot.elements.all { it.kind == VisibleElementKind.MULTILINE_INPUT })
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

    @Test
    fun recordsOnlyHashedScreenTransitions() {
        val root = Files.createTempDirectory("amgai-flow-test").toFile()
        val first = VisibleUiAnalyzer.analyze(
            packageId = "example.app",
            frameWidth = 800,
            frameHeight = 600,
            recognized = listOf(line("Home")),
            observedAt = 100L
        )
        val second = VisibleUiAnalyzer.analyze(
            packageId = "example.app",
            frameWidth = 800,
            frameHeight = 600,
            recognized = listOf(line("Settings")),
            observedAt = 200L
        )

        val saved = VisibleUiTransitionStore.append(root, first, second)
        assertNotNull(saved)
        val content = requireNotNull(saved).readText()
        assertTrue(content.contains(first.signature))
        assertTrue(content.contains(second.signature))
        assertTrue(content.contains("\"observedAt\":200"))
        assertTrue(!content.contains("\"Home\""))
        assertTrue(!content.contains("\"Settings\""))
        root.deleteRecursively()
    }

    @Test
    fun rejectsTransitionsAcrossDifferentPackages() {
        val root = Files.createTempDirectory("amgai-flow-reject-test").toFile()
        val first = VisibleUiAnalyzer.analyze("first.app", 100, 100, listOf(line("Home")))
        val second = VisibleUiAnalyzer.analyze("second.app", 100, 100, listOf(line("Settings")))

        assertEquals(null, VisibleUiTransitionStore.append(root, first, second))
        root.deleteRecursively()
    }

    @Test
    fun recognizesExplicitDateSelectionPrompts() {
        val labels = listOf("Select date", "Choose a date", "Pick a date", "اختر تاريخاً", "حدد التاريخ")
        val snapshot = VisibleUiAnalyzer.analyze(
            packageId = "example.app",
            frameWidth = 1000,
            frameHeight = 2000,
            recognized = labels.map { line(it) }
        )
        assertEquals(labels.size, snapshot.elements.size)
        assertTrue(snapshot.elements.all { it.kind == VisibleElementKind.DATE_FIELD })
    }

    @Test
    fun recognizesExplicitRadioOptionLabels() {
        val labels = listOf("Radio button: Option A", "Radio: Option B", "◯ Choice C", "زر اختيار: الخيار د")
        val snapshot = VisibleUiAnalyzer.analyze(
            packageId = "example.app",
            frameWidth = 1000,
            frameHeight = 2000,
            recognized = labels.map { line(it) }
        )
        assertEquals(labels.size, snapshot.elements.size)
        assertTrue(snapshot.elements.all { it.kind == VisibleElementKind.RADIO_OPTION })
    }
}

package com.amgai.gamecore

/**
 * A count read from a quest HUD, such as "2/5" or "2 of 5".
 * Values are accepted only when the current count is within the target range.
 */
data class QuestProgressSnapshot(
    val current: Int,
    val target: Int
) {
    init {
        require(target > 0) { "Quest progress target must be positive." }
        require(current in 0..target) { "Quest progress current must be within the target range." }
    }

    val fraction: Float
        get() = (current.toFloat() / target.toFloat()).coerceIn(0f, 1f)

    val isComplete: Boolean
        get() = current >= target
}

/**
 * Parses common objective counters without guessing from unrelated numbers.
 * Both Arabic-Indic and Eastern Arabic/Persian digits are normalized.
 */
object QuestProgressParser {
    private val slashCounter = Regex("""(?<!\d)(\d{1,4})\s*/\s*(\d{1,4})(?!\d)""")
    private val ofCounter = Regex("""(?<!\d)(\d{1,4})\s+of\s+(\d{1,4})(?!\d)""", RegexOption.IGNORE_CASE)

    fun parse(rawText: String): QuestProgressSnapshot? {
        val normalized = normalizeDigits(rawText)
        val match = slashCounter.find(normalized) ?: ofCounter.find(normalized) ?: return null
        val current = match.groupValues[1].toIntOrNull() ?: return null
        val target = match.groupValues[2].toIntOrNull() ?: return null
        if (target !in 1..9999 || current !in 0..target) return null
        return runCatching { QuestProgressSnapshot(current, target) }.getOrNull()
    }

    private fun normalizeDigits(value: String): String = buildString(value.length) {
        value.forEach { char ->
            val digit = when (char) {
                in '٠'..'٩' -> char.code - '٠'.code
                in '۰'..'۹' -> char.code - '۰'.code
                else -> char.digitToIntOrNull()
            }
            if (digit == null) append(char) else append(('0'.code + digit).toChar())
        }
    }
}

/**
 * Debounces OCR counter readings across distinct recognition frames. A single
 * noisy frame cannot advance or complete an objective; a short OCR dropout
 * does not immediately erase the last stable reading.
 */
class QuestProgressTracker(
    private val requiredFrames: Int = 2,
    private val missingFramesToClear: Int = 4,
    private val minimumConfidence: Float = 0.68f
) {
    private var candidate: QuestProgressSnapshot? = null
    private var candidateFrames = 0
    private var missingFrames = 0
    private var stable: QuestProgressSnapshot? = null

    init {
        require(requiredFrames >= 2)
        require(missingFramesToClear >= 1)
        require(minimumConfidence.isFinite() && minimumConfidence in 0f..1f)
    }

    @Synchronized
    fun reset() {
        candidate = null
        candidateFrames = 0
        missingFrames = 0
        stable = null
    }

    /** Restores a previously confirmed counter from the durable quest journal. */
    @Synchronized
    fun restore(snapshot: QuestProgressSnapshot?) {
        candidate = snapshot
        candidateFrames = if (snapshot == null) 0 else requiredFrames
        missingFrames = 0
        stable = snapshot
    }

    @Synchronized
    fun observe(lines: List<RecognizedText>): QuestProgressSnapshot? {
        val parsed = lines.asSequence()
            .filter { it.confidence.isFinite() && it.confidence >= minimumConfidence }
            .mapNotNull { line -> QuestProgressParser.parse(line.text)?.let { line.confidence to it } }
            .maxByOrNull { it.first }
            ?.second

        if (parsed == null) {
            missingFrames++
            if (missingFrames >= missingFramesToClear) {
                candidate = null
                candidateFrames = 0
                stable = null
            }
            return stable
        }

        missingFrames = 0
        if (parsed == candidate) {
            candidateFrames = (candidateFrames + 1).coerceAtMost(requiredFrames)
        } else {
            candidate = parsed
            candidateFrames = 1
        }
        if (candidateFrames >= requiredFrames) stable = parsed
        return stable
    }
}

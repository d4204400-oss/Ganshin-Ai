package com.amgai.core

import com.amgai.gamecore.RecognizedText
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

enum class VisibleElementKind {
    BUTTON,
    NAVIGATION,
    INPUT_FIELD,
    CHECKBOX,
    SWITCH,
    SELECT_FIELD,
    LIST_ITEM,
    MULTILINE_INPUT,
    RADIO_OPTION,
    DATE_FIELD,
    TEXT_LABEL
}

data class VisibleUiElement(
    val kind: VisibleElementKind,
    val safeLabel: String,
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float,
    val confidence: Float
)

data class VisibleUiSnapshot(
    val packageId: String,
    val observedAt: Long,
    val frameWidth: Int,
    val frameHeight: Int,
    val elements: List<VisibleUiElement>,
    val signature: String
)

/**
 * Converts user-approved OCR observations into a compact UI structure.
 * Dynamic or potentially personal values are discarded before persistence.
 * Screenshots and raw OCR strings are never written to disk.
 */

data class VisibleUiTransition(
    val packageId: String,
    val fromSignature: String,
    val toSignature: String,
    val observedAt: Long,
    val fromElementCount: Int,
    val toElementCount: Int
)

/** Stores screen-to-screen observations, not screenshots or interaction payloads. */
object VisibleUiTransitionStore {
    private const val MAX_TRANSITIONS = 500

    fun append(
        filesDir: File,
        previous: VisibleUiSnapshot,
        current: VisibleUiSnapshot
    ): File? = runCatching {
        require(previous.packageId == current.packageId)
        require(previous.signature != current.signature)
        val root = File(filesDir, "app-lab/analysis").canonicalFile
        val allowedRoot = File(filesDir, "app-lab").canonicalFile
        require(root.path.startsWith(allowedRoot.path + File.separator))
        if (!root.exists()) require(root.mkdirs())
        val safePackage = current.packageId.replace(Regex("[^A-Za-z0-9_.-]"), "_")
        val target = File(root, "$safePackage-transitions.jsonl").canonicalFile
        require(target.parentFile == root)
        val existing = if (target.exists()) target.readLines().takeLast(MAX_TRANSITIONS - 1) else emptyList()
        val event = JSONObject()
            .put("package", current.packageId)
            .put("from", previous.signature)
            .put("to", current.signature)
            .put("observedAt", current.observedAt)
            .put("fromElementCount", previous.elements.size)
            .put("toElementCount", current.elements.size)
            .toString()
        target.writeText((existing + event).joinToString("\n", postfix = "\n"))
        target
    }.getOrNull()
}

object VisibleUiAnalyzer {
    private val sensitivePatterns = listOf(
        Regex("""(?i)\b[\w.+-]+@[\w.-]+\.[a-z]{2,}\b"""),
        Regex("""(?<!\d)\+?\d[\d .()/-]{6,}\d(?!\d)"""),
        Regex("""\b\d{4,}\b"""),
        Regex("""(?i)\b(password|passcode|verification|otp|code|email|phone|account|username)\b""")
    )
    private val buttonWords = setOf(
        "login", "log in", "sign in", "continue", "next", "back", "save",
        "cancel", "submit", "search", "settings", "play", "start", "open",
        "تسجيل الدخول", "متابعة", "التالي", "رجوع", "حفظ", "إلغاء", "بحث", "إعدادات"
    )
    private val inputHints = setOf(
        "search...", "search here", "type to search", "enter text", "type here",
        "search apps", "search items", "search messages", "enter query", "type a message",
        "ابحث هنا", "ابحث عن", "اكتب هنا", "اكتب للبحث", "اكتب نصاً", "أدخل نصاً", "بحث..."
    )
    private val inputHintPatterns = listOf(
        Regex("""^search(?:\s+.+)?[.…]*$"""),
        Regex("""^(?:type|enter)\s+(?:(?:a|an|your)\s+)?(?:text|query|message|keyword|keywords)[.…]*$"""),
        Regex("""^(?:ابحث|اكتب للبحث)(?:\s+عن)?(?:\s+.+)?[.…]*$"""),
        Regex("""^(?:اكتب|أدخل)\s+(?:نصاً|نصا|كلمات|للبحث)(?:\s+.+)?[.…]*$""")
    )
    private val multilineInputHints = setOf(
        "write a comment", "add a comment", "enter description", "write a description",
        "type your message", "write your message", "add a note", "enter your feedback",
        "اكتب تعليقاً", "اكتب تعليقا", "أضف تعليقاً", "أضف تعليقا",
        "أدخل وصفاً", "أدخل وصفا", "اكتب وصفاً", "اكتب وصفا",
        "اكتب رسالتك", "أدخل ملاحظاتك", "اكتب ملاحظاتك"
    )
    private val multilineInputPatterns = listOf(
        Regex("""^(?:write|add)\s+(?:a\s+)?(?:comment|description|note|feedback)[.…]*$"""),
        Regex("""^(?:enter|type)\s+(?:your\s+)?(?:description|feedback|message)[.…]*$"""),
        Regex("""^(?:اكتب|أضف|أدخل)\s+(?:تعليقاً|تعليقا|وصفاً|وصفا|رسالتك|ملاحظاتك)[.…]*$""")
    )
    private val checkboxWords = setOf(
        "remember me", "keep me signed in", "i agree",
        "تذكرني", "ابقني مسجلاً", "أوافق", "اوافق", "تفعيل الإشعارات", "تفعيل التنبيهات"
    )
    private val switchWords = setOf(
        "enable notifications", "disable notifications", "turn on notifications", "turn off notifications",
        "تفعيل الإشعارات", "تفعيل التنبيهات", "إيقاف الإشعارات", "ايقاف الإشعارات", "تشغيل الإشعارات", "إيقاف التنبيهات"
    )
    private val selectHints = setOf("select...", "choose...", "select an option", "choose an option", "اختر...", "اختر خياراً", "اختر خيارا", "حدد خياراً", "حدد خيارا")
    private val selectHintPatterns = listOf(
        Regex("""^(?:select|choose)\s+(?:a|an|your)?\s*(?:option|category|country|language|item)[.…]*$"""),
        Regex("""^(?:اختر|حدد)\s+(?:ال)?(?:خيار|فئة|دولة|لغة|عنصر)(?:اً|ا)?[.…]*$""")
    )
    private val radioOptionPatterns = listOf(
        Regex("""^(?:radio\s+button|radio)\s*[:：-]\s*.+$"""),
        Regex("""^[◯○◉●]\s*.+$"""),
        Regex("""^زر\s+اختيار\s*[:：-]\s*.+$""")
    )
    private val dateHints = setOf("select date", "choose date", "pick a date", "التاريخ", "اختر تاريخاً", "اختر تاريخا", "حدد التاريخ")
    private val dateHintPatterns = listOf(
        Regex("""^(?:select|choose|pick)\s+(?:a\s+)?date[.…]*$"""),
        Regex("""^(?:اختر|حدد)\s+(?:ال)?تاريخ(?:اً|ا)?[.…]*$""")
    )
    private val navigationWords = setOf(
        "home", "profile", "menu", "more", "discover", "library",
        "الرئيسية", "الملف الشخصي", "القائمة", "المزيد"
    )

    private fun isInputHint(normalized: String): Boolean =
        normalized in inputHints || inputHintPatterns.any { it.matches(normalized) }

    fun analyze(
        packageId: String,
        frameWidth: Int,
        frameHeight: Int,
        recognized: List<RecognizedText>,
        observedAt: Long = System.currentTimeMillis()
    ): VisibleUiSnapshot {
        require(packageId.isNotBlank())
        val elements = recognized.mapNotNull { item ->
            val raw = item.text.trim().replace(Regex("""\s+"""), " ")
            if (raw.isEmpty() || raw.length > 80 || sensitivePatterns.any { it.containsMatchIn(raw) }) {
                return@mapNotNull null
            }
            val normalized = raw.lowercase()
            val kind = when {
                normalized in multilineInputHints || multilineInputPatterns.any { it.matches(normalized) } -> VisibleElementKind.MULTILINE_INPUT
                (radioOptionPatterns.any { it.matches(raw) } || normalized.startsWith("radio button:") || normalized.startsWith("radio:") || raw.startsWith("زر اختيار:") || raw.firstOrNull() in setOf('◯', '○', '◉', '●')) -> VisibleElementKind.RADIO_OPTION
                isInputHint(normalized) -> VisibleElementKind.INPUT_FIELD
                normalized in dateHints || dateHintPatterns.any { it.matches(normalized) } -> VisibleElementKind.DATE_FIELD
                normalized in selectHints || selectHintPatterns.any { it.matches(normalized) } -> VisibleElementKind.SELECT_FIELD
                normalized in switchWords -> VisibleElementKind.SWITCH
                normalized in checkboxWords -> VisibleElementKind.CHECKBOX
                normalized in buttonWords -> VisibleElementKind.BUTTON
                normalized in navigationWords -> VisibleElementKind.NAVIGATION
                else -> VisibleElementKind.TEXT_LABEL
            }
            VisibleUiElement(
                kind = kind,
                safeLabel = raw,
                x = item.box.x.coerceIn(0f, 1f),
                y = item.box.y.coerceIn(0f, 1f),
                width = item.box.w.coerceIn(0f, 1f),
                height = item.box.h.coerceIn(0f, 1f),
                confidence = item.confidence.coerceIn(0f, 1f)
            )
        }.distinctBy { listOf(it.kind, it.safeLabel, it.x, it.y, it.width, it.height) }
            .take(100)
            .let { initial ->
                val textRows = initial.filter { it.kind == VisibleElementKind.TEXT_LABEL }
                val listCandidates = textRows.groupBy { (it.x * 20).toInt() }
                    .values.filter { group -> group.size >= 3 && group.map { it.y }.distinct().size >= 3 }
                    .flatten().toSet()
                initial.map { element ->
                    if (element in listCandidates) element.copy(kind = VisibleElementKind.LIST_ITEM) else element
                }
            }
        val canonical = buildString {
            append(packageId).append('|').append(frameWidth).append('x').append(frameHeight)
            elements.forEach {
                append('|').append(it.kind).append(':').append(it.safeLabel)
                    .append(':').append(it.x).append(':').append(it.y)
            }
        }
        val signature = MessageDigest.getInstance("SHA-256")
            .digest(canonical.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return VisibleUiSnapshot(packageId, observedAt, frameWidth, frameHeight, elements, signature)
    }

    fun save(filesDir: File, snapshot: VisibleUiSnapshot): File? = runCatching {
        val root = File(filesDir, "app-lab/analysis").canonicalFile
        val allowedRoot = File(filesDir, "app-lab").canonicalFile
        require(root.path.startsWith(allowedRoot.path + File.separator))
        if (!root.exists()) require(root.mkdirs())
        val safePackage = snapshot.packageId.replace(Regex("[^A-Za-z0-9_.-]"), "_")
        val target = File(root, safePackage + "-" + snapshot.signature.take(16) + ".json")
        val jsonElements = JSONArray()
        snapshot.elements.forEach { element ->
            jsonElements.put(JSONObject()
                .put("kind", element.kind.name)
                .put("label", element.safeLabel)
                .put("x", element.x)
                .put("y", element.y)
                .put("width", element.width)
                .put("height", element.height)
                .put("confidence", element.confidence))
        }
        val json = JSONObject()
            .put("package", snapshot.packageId)
            .put("observedAt", snapshot.observedAt)
            .put("frameWidth", snapshot.frameWidth)
            .put("frameHeight", snapshot.frameHeight)
            .put("elements", jsonElements)
            .put("signature", snapshot.signature)
        target.writeText(json.toString(2))
        target
    }.getOrNull()
}

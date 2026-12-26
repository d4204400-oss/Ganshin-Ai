package com.amgai.core

import java.util.Locale

enum class ConversationIntent {
    START_REAL_GAME,
    START_SIMULATION,
    STOP,
    STATUS,
    DIAGNOSTICS,
    EVOLUTION,
    DEVELOPMENT,
    CONTINUE,
    HELP,
    UNKNOWN
}

/**
 * Lightweight on-device dialogue state for the existing speech-to-text / text-to-speech
 * pipeline. It resolves follow-ups using the prior topic and current app state; it is not
 * represented as a generative language model.
 */
class GameConversationEngine {
    private var previousIntent: ConversationIntent = ConversationIntent.HELP
    private var previousTopic: String = "AMGAI"

    @Synchronized
    fun interpret(raw: String): ConversationIntent {
        val text = normalize(raw)
        val intent = when {
            // Explicit negation must be resolved before broad "start/play" and game-name matches.
            // A declined start is informational, never an instruction to launch a game.
            containsAny(text, "لا توقف", "لا توقفه", "لا توقفها", "don't stop", "do not stop") ->
                ConversationIntent.STATUS
            containsAny(text, "لا تشغل", "لا تبدا", "لا تلعب", "don't start", "do not start", "don't play", "do not play") ->
                ConversationIntent.STATUS
            // Stop has priority over game-name and generic play words in mixed utterances.
            containsAny(text, "توقف", "اوقف", "ايقاف", "وقف", "stop", "pause") ->
                ConversationIntent.STOP
            containsAny(text, "genshin", "جينشن", "قنشن", "اللعبة الحقيقية", "تحكم حقيقي", "حقيقي", "real game") ->
                ConversationIntent.START_REAL_GAME
            containsAny(text, "تشخيص", "فحص", "diagnostic", "diagnostics", "scan") ->
                ConversationIntent.DIAGNOSTICS
            containsAny(text, "تطور", "الذاكرة", "تعلم", "evolution", "memory", "learning") ->
                ConversationIntent.EVOLUTION
            containsAny(text, "تطبيق", "apk", "برمجة", "تطوير", "development", "build") ->
                ConversationIntent.DEVELOPMENT
            containsAny(text, "حالة", "الحالة", "كيف يعمل", "هل يعمل", "التقدم", "status", "report", "ماذا يحدث") ->
                ConversationIntent.STATUS
            containsAny(text, "ابدأ", "شغل", "تشغيل", "start", "play") ->
                ConversationIntent.START_SIMULATION
            containsAny(text, "اكمل", "أكمل", "تابع", "استمر", "continue", "go on") ->
                ConversationIntent.CONTINUE
            containsAny(text, "مساعدة", "الاوامر", "الأوامر", "help") ->
                ConversationIntent.HELP
            else -> ConversationIntent.UNKNOWN
        }
        if (intent != ConversationIntent.CONTINUE && intent != ConversationIntent.UNKNOWN) {
            if (intent in setOf(
                    ConversationIntent.START_REAL_GAME,
                    ConversationIntent.START_SIMULATION,
                    ConversationIntent.EVOLUTION,
                    ConversationIntent.DEVELOPMENT
                )
            ) {
                previousIntent = intent
            }
            previousTopic = when (intent) {
                ConversationIntent.START_REAL_GAME -> "Genshin Impact"
                ConversationIntent.START_SIMULATION -> "المحاكاة"
                ConversationIntent.EVOLUTION -> "التطور والذاكرة"
                ConversationIntent.DEVELOPMENT -> "التطوير"
                ConversationIntent.DIAGNOSTICS -> "التشخيص"
                ConversationIntent.STATUS -> previousTopic
                ConversationIntent.STOP -> previousTopic
                ConversationIntent.HELP -> "الأوامر"
                else -> previousTopic
            }
        }
        return if (intent == ConversationIntent.CONTINUE) {
            when (previousIntent) {
                ConversationIntent.START_REAL_GAME,
                ConversationIntent.START_SIMULATION,
                ConversationIntent.EVOLUTION,
                ConversationIntent.DEVELOPMENT -> ConversationIntent.CONTINUE
                else -> ConversationIntent.STATUS
            }
        } else intent
    }

    @Synchronized
    fun contextualStatus(status: RobotStatus): String {
        val mode = when {
            status.isRealGameMode -> "التحكم الفعلي في اللعبة"
            status.isRunning -> "المحاكاة"
            else -> "متوقف"
        }
        return "السياق الحالي: $previousTopic. الحالة: $mode، " +
            "المحرك ${if (status.engineReady) "جاهز" else "غير جاهز"}، " +
            "الإيماءات المنفذة ${status.realGesturesDispatched}، " +
            "خطوات التدريب ${status.totalTrainSteps}، وآخر فعل ${status.lastActionAr}. " +
            status.realLoopHint
    }

    @Synchronized
    fun continueReply(status: RobotStatus): String = when (previousIntent) {
        ConversationIntent.START_REAL_GAME ->
            if (status.isRealGameMode) "جلسة Genshin ما زالت نشطة. ${contextualStatus(status)}"
            else "لم تبدأ جلسة Genshin بعد. فعّل التقاط الشاشة وإمكانية الوصول ثم اطلب تشغيل Genshin."
        ConversationIntent.START_SIMULATION ->
            if (status.isRunning) "المحاكاة مستمرة. ${contextualStatus(status)}"
            else "المحاكاة متوقفة حاليًا."
        ConversationIntent.EVOLUTION -> "آخر موضوع هو التطور والذاكرة. ${contextualStatus(status)}"
        ConversationIntent.DEVELOPMENT -> "آخر موضوع هو التطوير. ${contextualStatus(status)}"
        else -> contextualStatus(status)
    }

    fun helpText(): String =
        "يمكنك قول: شغّل المحاكاة، شغّل Genshin، توقف، ما الحالة؟، تشخيص، التطور والذاكرة، أو التطوير."

    private fun normalize(raw: String): String = raw.lowercase(Locale.ROOT)
        .replace('أ', 'ا')
        .replace('إ', 'ا')
        .replace('آ', 'ا')
        .replace('ى', 'ي')
        .replace(Regex("[\\u064B-\\u065F\\u0670]"), "")
        .replace(Regex("\\s+"), " ")
        .trim()

    private fun containsAny(text: String, vararg words: String): Boolean =
        words.any { phrase ->
            // Normalize both sides so Arabic hamza variants and diacritics match.
            // Without this, normalized input such as "ابدا" did not match the
            // raw phrase literal "ابدأ".
            val normalizedPhrase = normalize(phrase)
            if (normalizedPhrase.isBlank()) return@any false
            val pattern = Regex(
                "(^|[^\\p{L}\\p{N}_])" +
                    Regex.escape(normalizedPhrase) +
                    "($|[^\\p{L}\\p{N}_])"
            )
            pattern.containsMatchIn(text)
        }
}

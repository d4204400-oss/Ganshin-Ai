package com.amgai.gamecore

import com.amgai.aicore.ActionType
import java.util.Locale

enum class GenshinKnowledgeDomain {
    ELEMENT, COMBAT, CHARACTER, ARTIFACT, ENEMY, MATERIAL,
    QUEST, REGION, EXPLORATION, PUZZLE, UI, RESOURCE, OBSERVATION
}

data class GenshinKnowledgeEntry(
    val id: String,
    val domain: GenshinKnowledgeDomain,
    val title: String,
    val summary: String,
    val tags: List<String> = emptyList(),
    val sourceUrl: String = "",
    val sourceLabel: String = "",
    val confidence: Double = 1.0,
    val observationCount: Long = 0L,
    val measuredOutcomeSum: Double = 0.0,
    val updatedAtMs: Long = System.currentTimeMillis()
)

/**
 * Searchable, source-attributed Genshin reference knowledge plus facts confirmed
 * by repeated, measured gameplay observations. Reference facts and observations
 * remain distinguishable so an unverified visual guess is never presented as canon.
 */
class GenshinKnowledgeBase(initialEntries: Collection<GenshinKnowledgeEntry> = emptyList()) {
    private data class PendingObservation(
        val domain: GenshinKnowledgeDomain,
        val title: String,
        val summary: String,
        val tags: Set<String>,
        val signatures: MutableSet<Long> = linkedSetOf(),
        var rewardSum: Double = 0.0,
        var confidenceSum: Double = 0.0
    )

    private val entries = linkedMapOf<String, GenshinKnowledgeEntry>()
    private val pending = linkedMapOf<String, PendingObservation>()

    init {
        starterEntries().forEach(::upsert)
        initialEntries.forEach(::upsert)
    }

    @Synchronized
    fun upsert(entry: GenshinKnowledgeEntry): Boolean {
        if (entry.id.isBlank() || entry.id.length > 128 ||
            entry.title.isBlank() || entry.title.length > 180 ||
            entry.summary.length > 2400 ||
            !entry.confidence.isFinite() ||
            !entry.measuredOutcomeSum.isFinite() ||
            entry.confidence !in 0.0..1.0 ||
            entry.observationCount < 0L ||
            (entry.sourceUrl.isNotBlank() && !entry.sourceUrl.startsWith("https://"))
        ) return false
        val normalized = entry.copy(
            tags = entry.tags.map { it.trim().take(64) }.filter { it.isNotBlank() }.distinct().take(24),
            updatedAtMs = entry.updatedAtMs.coerceAtLeast(0L)
        )
        entries[entry.id] = normalized
        return true
    }

    /**
     * Promote a gameplay observation only after two distinct visual signatures
     * independently support it. Reward is stored as evidence, not as a claim that
     * the observation is universally true.
     */
    @Synchronized
    fun observeGameplay(
        domain: GenshinKnowledgeDomain,
        title: String,
        summary: String,
        tags: Collection<String>,
        frameSignature: Long,
        action: ActionType,
        measuredReward: Double,
        confidence: Double
    ): GenshinKnowledgeEntry? {
        if (title.isBlank() || summary.isBlank() || title.length > 180 ||
            summary.length > 1200 || !measuredReward.isFinite() ||
            !confidence.isFinite() || confidence < MIN_OBSERVATION_CONFIDENCE ||
            confidence > 1.0
        ) return null

        val cleanTitle = title.trim()
        val cleanSummary = summary.trim()
        val cleanTags = (tags.map { it.trim().lowercase(Locale.ROOT).take(64) } +
            "action:${action.name.lowercase(Locale.ROOT)}")
            .filter { it.isNotBlank() }.distinct().take(16).toSet()
        val id = "observed_" + cleanTitle.lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9]+"), "_").trim('_').take(64)
            .ifBlank { "scene" } + "_" + action.name.lowercase(Locale.ROOT)
        val candidate = pending.getOrPut(id) {
            PendingObservation(domain, cleanTitle, cleanSummary, cleanTags)
        }
        if (candidate.domain != domain || !candidate.signatures.add(frameSignature)) return null
        candidate.rewardSum += measuredReward.coerceIn(-2.0, 2.0)
        candidate.confidenceSum += confidence
        if (candidate.signatures.size < REQUIRED_OBSERVATIONS) return null

        val previous = entries[id]
        val sampleCount = (previous?.observationCount ?: 0L) + candidate.signatures.size
        val entry = GenshinKnowledgeEntry(
            id = id,
            domain = domain,
            title = cleanTitle,
            summary = cleanSummary,
            tags = (candidate.tags + "observed_in_game").toList(),
            sourceLabel = "AMGAI gameplay observations",
            confidence = (candidate.confidenceSum / candidate.signatures.size)
                .coerceIn(MIN_OBSERVATION_CONFIDENCE, 1.0),
            observationCount = sampleCount,
            measuredOutcomeSum = (previous?.measuredOutcomeSum ?: 0.0) + candidate.rewardSum,
            updatedAtMs = System.currentTimeMillis()
        )
        entries[id] = entry
        pending.remove(id)
        return entry
    }

    @Synchronized
    fun search(
        query: String,
        domain: GenshinKnowledgeDomain? = null,
        limit: Int = 12
    ): List<GenshinKnowledgeEntry> {
        val terms = query.lowercase(Locale.ROOT).split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.length >= 2 }.distinct()
        if (terms.isEmpty()) return emptyList()
        return entries.values.asSequence()
            .filter { domain == null || it.domain == domain }
            .mapNotNull { entry ->
                val title = entry.title.lowercase(Locale.ROOT)
                val summary = entry.summary.lowercase(Locale.ROOT)
                val tags = entry.tags.joinToString(" ").lowercase(Locale.ROOT)
                val score = terms.sumOf { term ->
                    (if (title.contains(term)) 4 else 0) +
                        (if (tags.contains(term)) 3 else 0) +
                        (if (summary.contains(term)) 1 else 0)
                }
                if (score == 0) null else score to entry
            }
            .sortedWith(compareByDescending<Pair<Int, GenshinKnowledgeEntry>> { it.first }
                .thenByDescending { it.second.confidence }
                .thenBy { it.second.title })
            .take(limit.coerceIn(1, 50))
            .map { it.second }
            .toList()
    }

    /**
     * Convert measured, repeated Genshin outcomes into a small soft policy prior.
     * It never masks an action and only uses observations explicitly tagged with
     * the action that was dispatched in the game.
     */
    @Synchronized
    fun actionBias(domain: GenshinKnowledgeDomain): FloatArray {
        val totals = linkedMapOf<ActionType, Pair<Double, Double>>()
        entries.values.asSequence()
            .filter { it.domain == domain && it.observationCount >= 2L }
            .forEach { entry ->
                val actionName = entry.tags.firstOrNull { it.startsWith("action:") }
                    ?.removePrefix("action:")?.uppercase(Locale.ROOT) ?: return@forEach
                val action = runCatching { ActionType.valueOf(actionName) }.getOrNull()
                    ?: return@forEach
                val mean = entry.measuredOutcomeSum / entry.observationCount.toDouble()
                if (!mean.isFinite()) return@forEach
                val previous = totals[action] ?: (0.0 to 0.0)
                totals[action] = (previous.first + mean * entry.confidence) to
                    (previous.second + entry.confidence)
            }
        val bias = FloatArray(ActionType.COUNT)
        totals.forEach { (action, value) ->
            if (value.second > 0.0) {
                bias[action.index] = ((value.first / value.second) * 0.08)
                    .coerceIn(-0.12, 0.12).toFloat()
            }
        }
        return bias
    }

    @Synchronized
    fun snapshot(): List<GenshinKnowledgeEntry> = entries.values.toList()

    @Synchronized
    fun restore(restored: Collection<GenshinKnowledgeEntry>) {
        restored.forEach(::upsert)
    }

    @Synchronized
    fun size(): Int = entries.size

    private fun starterEntries(): List<GenshinKnowledgeEntry> {
        val game = "https://genshin.hoyoverse.com/m/en/game"
        val wiki = "https://wiki.hoyolab.com/m/genshin/home"
        val categories = listOf(
            GenshinKnowledgeDomain.CHARACTER to Triple("Character archive", "Characters, elemental types, regions, and character abilities.", "https://wiki.hoyolab.com/m/genshin/aggregate/character?mhy_presentation_style=fullscreen"),
            GenshinKnowledgeDomain.ARTIFACT to Triple("Artifact archive", "Reference index for artifact sets, set bonuses, and stats.", "https://wiki.hoyolab.com/m/genshin/aggregate/artifact?lang=en-us"),
            GenshinKnowledgeDomain.ENEMY to Triple("Enemies and monsters", "Reference index for enemy and monster records.", wiki),
            GenshinKnowledgeDomain.MATERIAL to Triple("Materials archive", "Reference index for materials and progression resources.", wiki)
        )
        val elements = listOf(
            "Anemo" to "Wind element.",
            "Geo" to "Earth element.",
            "Electro" to "Electricity element.",
            "Dendro" to "Nature element.",
            "Hydro" to "Water element.",
            "Pyro" to "Fire element.",
            "Cryo" to "Ice element."
        ).map { (name, detail) ->
            GenshinKnowledgeEntry(
                id = "element_" + name.lowercase(),
                domain = GenshinKnowledgeDomain.ELEMENT,
                title = name,
                summary = detail,
                tags = listOf("element", "teyvat", name.lowercase()),
                sourceUrl = game,
                sourceLabel = "HoYoverse official game overview"
            )
        }
        val referenceEntries = categories.map { (domain, details) ->
            val (title, summary, url) = details
            GenshinKnowledgeEntry(
                id = "catalog_" + domain.name.lowercase(),
                domain = domain,
                title = title,
                summary = summary,
                tags = listOf("catalog", "reference", domain.name.lowercase()),
                sourceUrl = url,
                sourceLabel = "HoYoWiki"
            )
        }
        return elements + referenceEntries + listOf(
            GenshinKnowledgeEntry(
                id = "world_traversal",
                domain = GenshinKnowledgeDomain.EXPLORATION,
                title = "Open-world traversal",
                summary = "Teyvat supports free exploration including climbing, swimming, and gliding; the best movement response depends on the visible terrain and current character state.",
                tags = listOf("movement", "climb", "swim", "glide", "exploration"),
                sourceUrl = game,
                sourceLabel = "HoYoverse official game overview"
            ),
            GenshinKnowledgeEntry(
                id = "elemental_combat",
                domain = GenshinKnowledgeDomain.COMBAT,
                title = "Elemental combat",
                summary = "The seven elements interact during combat and puzzle solving. Learn the useful reaction and action sequence from current, source-attributed references and measured in-game outcomes.",
                tags = listOf("combat", "elements", "reactions", "team"),
                sourceUrl = game,
                sourceLabel = "HoYoverse official game overview"
            )
        )
    }

    private companion object {
        const val REQUIRED_OBSERVATIONS = 2
        const val MIN_OBSERVATION_CONFIDENCE = 0.65
    }
}

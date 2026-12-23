package com.amgai.evolution

import com.amgai.aicore.ActionType
import com.amgai.aicore.LearningAuditRecord
import com.amgai.aicore.LearningEventType
import java.io.File
import java.util.Locale

data class EpisodeRecord(
    val timestampMs: Long,
    val gameId: String,
    val episodeIndex: Int,
    val totalReward: Double,
    val extrinsicReward: Double,
    val intrinsicReward: Double,
    val explorationCoverage: Float,
    val enemiesDefeated: Int,
    val itemsCollected: Int,
    val puzzlesSolved: Int,
    val stuckEvents: Int,
    val steps: Int,
    val loss: Double,
    val weightDelta: Double,
    val learningType: LearningEventType
)

data class GameProfileMemory(
    val gameId: String,
    var episodesPlayed: Int = 0,
    var bestReward: Double = Double.NEGATIVE_INFINITY,
    var avgReward: Double = 0.0,
    var bestExploration: Float = 0f,
    var totalEnemiesDefeated: Int = 0,
    var totalPuzzlesSolved: Int = 0,
    var totalItemsCollected: Int = 0,
    val actionBias: FloatArray = FloatArray(ActionType.COUNT),
    val learnedStrategies: MutableList<String> = mutableListOf(),
    val recordedMistakes: MutableList<String> = mutableListOf(),
    val discoveredRoutes: MutableList<String> = mutableListOf()
)

data class SharedSkillDescriptor(
    val skillId: String,
    val nameAr: String,
    val sourceGameId: String,
    val successScore: Double,
    val updatedAtMs: Long
)

/**
 * Long-term persistent experience memory store.
 * Keeps isolated per-game folders (`games/<gameId>/...`) alongside shared transferable skills
 * (`shared/skills.tsv`) and an explicit audit log distinguishing EXPERIENCE_STORAGE,
 * POLICY_ADAPTATION, and WEIGHT_TRAINING.
 */
class ExperienceMemoryStore(val rootDir: File) {
    private val gamesDir = File(rootDir, "games").apply { mkdirs() }
    private val sharedDir = File(rootDir, "shared").apply { mkdirs() }
    private val projectsLog = File(sharedDir, "projects.tsv")
    private val auditLog = File(sharedDir, "learning_audit.tsv")
    private val skillsFile = File(sharedDir, "skills.tsv")

    private val profileCache = linkedMapOf<String, GameProfileMemory>()

    fun gameDir(gameId: String): File =
        File(gamesDir, gameId.replace(Regex("[^a-zA-Z0-9_-]"), "_")).apply { mkdirs() }

    fun loadOrCreateProfile(gameId: String): GameProfileMemory {
        profileCache[gameId]?.let { return it }
        val file = File(gameDir(gameId), "profile.properties")
        val mem = GameProfileMemory(gameId)
        if (file.exists()) {
            val props = file.readLines()
                .filter { it.contains('=') }
                .associate { it.substringBefore('=') to it.substringAfter('=') }
            mem.episodesPlayed = props["episodesPlayed"]?.toIntOrNull() ?: 0
            mem.bestReward = props["bestReward"]?.toDoubleOrNull() ?: Double.NEGATIVE_INFINITY
            mem.avgReward = props["avgReward"]?.toDoubleOrNull() ?: 0.0
            mem.bestExploration = props["bestExploration"]?.toFloatOrNull() ?: 0f
            mem.totalEnemiesDefeated = props["totalEnemiesDefeated"]?.toIntOrNull() ?: 0
            mem.totalPuzzlesSolved = props["totalPuzzlesSolved"]?.toIntOrNull() ?: 0
            mem.totalItemsCollected = props["totalItemsCollected"]?.toIntOrNull() ?: 0
            props["actionBias"]?.split(',')?.forEachIndexed { idx, s ->
                if (idx < mem.actionBias.size) mem.actionBias[idx] = s.toFloatOrNull() ?: 0f
            }
            props["strategies"]?.split('|')?.filter { it.isNotBlank() }?.let { mem.learnedStrategies.addAll(it) }
            props["mistakes"]?.split('|')?.filter { it.isNotBlank() }?.let { mem.recordedMistakes.addAll(it) }
            props["routes"]?.split('|')?.filter { it.isNotBlank() }?.let { mem.discoveredRoutes.addAll(it) }
        }
        profileCache[gameId] = mem
        return mem
    }

    fun saveProfile(mem: GameProfileMemory) {
        val dir = gameDir(mem.gameId)
        val file = File(dir, "profile.properties")
        val text = buildString {
            appendLine("gameId=${mem.gameId}")
            appendLine("episodesPlayed=${mem.episodesPlayed}")
            appendLine("bestReward=${if (mem.bestReward.isFinite()) mem.bestReward else 0.0}")
            appendLine("avgReward=${mem.avgReward}")
            appendLine("bestExploration=${mem.bestExploration}")
            appendLine("totalEnemiesDefeated=${mem.totalEnemiesDefeated}")
            appendLine("totalPuzzlesSolved=${mem.totalPuzzlesSolved}")
            appendLine("totalItemsCollected=${mem.totalItemsCollected}")
            appendLine("actionBias=${mem.actionBias.joinToString(",")}")
            appendLine("strategies=${mem.learnedStrategies.takeLast(30).joinToString("|")}")
            appendLine("mistakes=${mem.recordedMistakes.takeLast(30).joinToString("|")}")
            appendLine("routes=${mem.discoveredRoutes.takeLast(40).joinToString("|")}")
        }
        file.writeText(text)
    }

    /**
     * Records an episode into the game's isolated history and logs the exact learning event type.
     */
    fun recordEpisode(record: EpisodeRecord, discoveredCells: List<Pair<Int, Int>> = emptyList()) {
        val mem = loadOrCreateProfile(record.gameId)
        val n = mem.episodesPlayed
        mem.avgReward = (mem.avgReward * n + record.totalReward) / (n + 1)
        mem.episodesPlayed = n + 1
        if (record.totalReward > mem.bestReward) mem.bestReward = record.totalReward
        if (record.explorationCoverage > mem.bestExploration) mem.bestExploration = record.explorationCoverage
        mem.totalEnemiesDefeated += record.enemiesDefeated
        mem.totalPuzzlesSolved += record.puzzlesSolved
        mem.totalItemsCollected += record.itemsCollected

        if (record.stuckEvents > 12) {
            val note = "علق في عائق (${record.stuckEvents} مرة) في الحلقة #${record.episodeIndex}"
            if (mem.recordedMistakes.lastOrNull() != note) mem.recordedMistakes.add(note)
        }
        if (record.puzzlesSolved > 0) {
            val strat = "حل لغز بنجاح (${record.puzzlesSolved}) بتغطية ${(record.explorationCoverage * 100).toInt()}%"
            mem.learnedStrategies.add(strat)
        }
        if (discoveredCells.isNotEmpty()) {
            val sample = discoveredCells.take(12).joinToString(";") { "${it.first},${it.second}" }
            mem.discoveredRoutes.add("ep${record.episodeIndex}:$sample")
        }
        saveProfile(mem)

        val epFile = File(gameDir(record.gameId), "episodes.tsv")
        if (!epFile.exists()) {
            epFile.writeText("ts\tep\ttotalReward\textrinsic\tintrinsic\texplore\tenemies\titems\tpuzzles\tstuck\tsteps\tloss\twDelta\ttype\n")
        }
        epFile.appendText(
            String.format(
                Locale.US,
                "%d\t%d\t%.4f\t%.4f\t%.4f\t%.4f\t%d\t%d\t%d\t%d\t%d\t%.5f\t%.6f\t%s\n",
                record.timestampMs, record.episodeIndex, record.totalReward,
                record.extrinsicReward, record.intrinsicReward, record.explorationCoverage,
                record.enemiesDefeated, record.itemsCollected, record.puzzlesSolved,
                record.stuckEvents, record.steps, record.loss, record.weightDelta,
                record.learningType.name
            )
        )

        recordAudit(
            LearningAuditRecord(
                timestampMs = record.timestampMs,
                type = record.learningType,
                gameId = record.gameId,
                step = record.episodeIndex.toLong(),
                weightL2Delta = record.weightDelta,
                loss = record.loss,
                reward = record.totalReward,
                note = "episode_${record.episodeIndex}"
            )
        )
    }

    /**
     * Adjusts game-specific behavioral action biases (POLICY_ADAPTATION — explicitly logged separately from WEIGHT_TRAINING).
     */
    fun adaptPolicyBias(gameId: String, action: ActionType, delta: Float, reason: String) {
        val mem = loadOrCreateProfile(gameId)
        mem.actionBias[action.index] = (mem.actionBias[action.index] + delta).coerceIn(-1.2f, 1.2f)
        mem.learnedStrategies.add("bias(${action.name}${if (delta >= 0) "+" else ""}${"%.2f".format(Locale.US, delta)}): $reason")
        saveProfile(mem)
        recordAudit(
            LearningAuditRecord(
                timestampMs = System.currentTimeMillis(),
                type = LearningEventType.POLICY_ADAPTATION,
                gameId = gameId,
                step = mem.episodesPlayed.toLong(),
                weightL2Delta = 0.0,
                loss = 0.0,
                reward = mem.avgReward,
                note = reason
            )
        )
    }

    fun recordAudit(event: LearningAuditRecord) {
        if (!auditLog.exists()) {
            auditLog.writeText("ts\ttype\tgameId\tstep\twDelta\tloss\treward\tnote\n")
        }
        auditLog.appendText(
            String.format(
                Locale.US,
                "%d\t%s\t%s\t%d\t%.6f\t%.5f\t%.4f\t%s\n",
                event.timestampMs, event.type.name, event.gameId, event.step,
                event.weightL2Delta, event.loss, event.reward,
                event.note.replace('\t', ' ').replace('\n', ' ')
            )
        )
    }

    fun readRecentAudit(limit: Int = 40): List<LearningAuditRecord> {
        if (!auditLog.exists()) return emptyList()
        return auditLog.readLines()
            .drop(1)
            .takeLast(limit)
            .mapNotNull { line ->
                val p = line.split('\t')
                if (p.size < 8) return@mapNotNull null
                runCatching {
                    LearningAuditRecord(
                        timestampMs = p[0].toLong(),
                        type = LearningEventType.valueOf(p[1]),
                        gameId = p[2],
                        step = p[3].toLong(),
                        weightL2Delta = p[4].toDouble(),
                        loss = p[5].toDouble(),
                        reward = p[6].toDouble(),
                        note = p[7]
                    )
                }.getOrNull()
            }
    }

    fun saveSharedSkill(skill: SharedSkillDescriptor) {
        val current = loadSharedSkills().associateBy { it.skillId }.toMutableMap()
        current[skill.skillId] = skill
        skillsFile.writeText(
            current.values.joinToString("\n") { s ->
                "${s.skillId}\t${s.nameAr}\t${s.sourceGameId}\t${"%.4f".format(Locale.US, s.successScore)}\t${s.updatedAtMs}"
            } + "\n"
        )
    }

    fun loadSharedSkills(): List<SharedSkillDescriptor> {
        if (!skillsFile.exists()) return emptyList()
        return skillsFile.readLines().mapNotNull { line ->
            val p = line.split('\t')
            if (p.size < 5) return@mapNotNull null
            runCatching {
                SharedSkillDescriptor(p[0], p[1], p[2], p[3].toDouble(), p[4].toLong())
            }.getOrNull()
        }
    }

    @Synchronized
    fun recordCreatedProject(name: String, language: String, path: String, apkStatus: String) {
        projectsLog.appendText("${System.currentTimeMillis()}\t$name\t$language\t$path\t$apkStatus\n")
    }

    /**
     * Persists learned per-game virtual control bindings inside the game's isolated folder (`controls.tsv`).
     */
    @Synchronized
    fun saveControlBindings(gameId: String, bindings: Map<ActionType, com.amgai.gamecore.ControlBinding>) {
        val file = File(gameDir(gameId), "controls.tsv")
        val content = buildString {
            appendLine("action\tnormX\tnormY\tswipeDx\tswipeDy\tholdMs\teffectScore\ttrials")
            bindings.values.sortedBy { it.action.index }.forEach { b ->
                appendLine(
                    String.format(
                        Locale.US,
                        "%s\t%.5f\t%.5f\t%.5f\t%.5f\t%d\t%.6f\t%d",
                        b.action.name, b.normX, b.normY, b.swipeDx, b.swipeDy, b.holdMs, b.observedEffectScore, b.trials
                    )
                )
            }
        }
        file.writeText(content)
    }

    /**
     * Loads previously calibrated per-game control bindings if present.
     */
    @Synchronized
    fun loadControlBindings(gameId: String): Map<ActionType, com.amgai.gamecore.ControlBinding> {
        val file = File(gameDir(gameId), "controls.tsv")
        if (!file.exists()) return emptyMap()
        val out = linkedMapOf<ActionType, com.amgai.gamecore.ControlBinding>()
        file.readLines().drop(1).forEach { line ->
            val p = line.split('\t')
            if (p.size < 8) return@forEach
            val action = runCatching { ActionType.valueOf(p[0]) }.getOrNull() ?: return@forEach
            val b = runCatching {
                com.amgai.gamecore.ControlBinding(
                    action = action,
                    normX = p[1].toFloat().coerceIn(0.02f, 0.98f),
                    normY = p[2].toFloat().coerceIn(0.02f, 0.98f),
                    swipeDx = p[3].toFloat().coerceIn(-0.4f, 0.4f),
                    swipeDy = p[4].toFloat().coerceIn(-0.4f, 0.4f),
                    holdMs = p[5].toLong().coerceIn(40L, 1200L),
                    observedEffectScore = p[6].toFloat().coerceAtLeast(0f),
                    trials = p[7].toInt().coerceAtLeast(0)
                )
            }.getOrNull() ?: return@forEach
            out[action] = b
        }
        return out
    }

    fun listKnownGames(): List<String> =
        gamesDir.listFiles()?.filter { it.isDirectory }?.map { it.name }?.sorted() ?: emptyList()

    fun summaryCount(): Map<LearningEventType, Int> {
        if (!auditLog.exists()) return emptyMap()
        val counts = mutableMapOf<LearningEventType, Int>()
        auditLog.readLines().drop(1).forEach { line ->
            val t = line.split('\t').getOrNull(1) ?: return@forEach
            runCatching { LearningEventType.valueOf(t) }.getOrNull()?.let {
                counts[it] = (counts[it] ?: 0) + 1
            }
        }
        return counts
    }
}

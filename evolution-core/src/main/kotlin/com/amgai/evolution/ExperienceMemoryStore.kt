package com.amgai.evolution

import com.amgai.aicore.ActionType
import com.amgai.aicore.LearningAuditRecord
import com.amgai.aicore.LearningEventType
import com.amgai.aicore.Transition
import com.amgai.aicore.NetworkObservation
import com.amgai.gamecore.LearnedSkillProgram
import com.amgai.gamecore.LearnedSkillStep
import com.amgai.gamecore.GenshinKnowledgeEntry
import com.amgai.gamecore.GenshinKnowledgeDomain
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.Base64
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
    val learningType: LearningEventType,
    /** Stable identifier used to make crash-retried episode commits idempotent. */
    val episodeId: String = java.util.UUID.randomUUID().toString()
)

data class ActiveGameSessionSnapshot(
    val gameId: String,
    val pendingExtrinsicReward: Double,
    val pendingIntrinsicReward: Double,
    val pendingSteps: Int,
    val pendingStuckEvents: Int,
    val savedAtMs: Long = System.currentTimeMillis(),
    val sessionId: String = java.util.UUID.randomUUID().toString()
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
    val discoveredRoutes: MutableList<String> = mutableListOf(),
    /** Durable measured outcomes grouped by the action actually dispatched. */
    val actionOutcomeSamples: MutableMap<String, Long> = linkedMapOf(),
    val actionOutcomeRewardSum: MutableMap<String, Double> = linkedMapOf(),
    val actionOutcomeStateChanges: MutableMap<String, Long> = linkedMapOf(),
    /** Counts of coarse scene transitions observed after each dispatched action. */
    val actionSceneTransitions: MutableMap<String, Long> = linkedMapOf()
)

/** Durable policy batch plus the checkpoint train-step count it was collected against. */
data class PendingPolicyBatch(
    val baseTrainSteps: Long,
    val transitions: List<Transition>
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
    private val learnedProgramsFile = File(sharedDir, "learned_programs.tsv")
    private val learnedProgramsBackupFile = File(sharedDir, "learned_programs.tsv.bak")
    private val genshinKnowledgeFile = File(sharedDir, "genshin_knowledge.tsv")
    private val genshinKnowledgeBackupFile = File(sharedDir, "genshin_knowledge.tsv.bak")
    private val activeSessionFile = File(sharedDir, "active_session.tsv")

    private val profileCache = linkedMapOf<String, GameProfileMemory>()
    private val profileBackupName = "profile.properties.bak"

    private companion object {
        const val POLICY_BIAS_RETENTION = 0.92f
    }

    /** Confirms the app-private on-device directory can create, sync, read, and remove files. */
    fun verifyStorageWritable(): Boolean = runCatching {
        check(rootDir.exists() || rootDir.mkdirs()) { "Cannot create device memory directory: $rootDir" }
        check(rootDir.isDirectory && rootDir.canWrite()) { "Device memory directory is not writable: $rootDir" }
        val probe = Files.createTempFile(rootDir.toPath(), ".amgai-storage-check-", ".tmp")
        try {
            val expected = "AMGAI_DEVICE_STORAGE_OK"
            FileOutputStream(probe.toFile()).use { stream ->
                stream.write(expected.toByteArray(Charsets.UTF_8))
                stream.flush()
                stream.fd.sync()
            }
            check(probe.toFile().readText(Charsets.UTF_8) == expected)
        } finally {
            Files.deleteIfExists(probe)
        }
        true
    }.getOrDefault(false)

    /** Total bytes currently occupied by AMGAI's persistent experience files on this device. */
    fun storageBytes(): Long = runCatching {
        if (!rootDir.exists()) 0L else rootDir.walkTopDown()
            .filter { it.isFile }
            .sumOf { it.length().coerceAtLeast(0L) }
    }.getOrDefault(0L)

    private fun atomicWriteText(file: File, content: String) {
        val parent = file.absoluteFile.parentFile
            ?: throw IllegalStateException("Memory file must have a parent directory")
        check(parent.exists() || parent.mkdirs()) { "Cannot create memory directory: $parent" }
        val tmp = Files.createTempFile(parent.toPath(), "${file.name}.", ".tmp")
        try {
            FileOutputStream(tmp.toFile()).use { stream ->
                stream.write(content.toByteArray(Charsets.UTF_8))
                stream.flush()
                stream.fd.sync()
            }
            try {
                Files.move(tmp, file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp, file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            // The file contents are synced before rename. Best-effort syncing the parent
            // directory also makes the replacement entry durable across abrupt power loss
            // on filesystems that support opening directories as read-only channels.
            runCatching {
                java.nio.channels.FileChannel.open(parent.toPath(), StandardOpenOption.READ).use { channel ->
                    channel.force(true)
                }
            }
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    private fun sanitizeField(s: String): String =
        s.replace('|', '/').replace('\n', ' ').replace('\r', ' ').replace('\t', ' ')

    /**
     * Contributor IDs are arbitrary identifiers, not display text. Keep the historical
     * semicolon format readable while writing a versioned delimiter-safe representation.
     */
    private fun encodeSkillProgramId(value: String): String =
        Base64.getUrlEncoder().withoutPadding()
            .encodeToString(value.toByteArray(Charsets.UTF_8))

    private fun decodeSkillProgramId(value: String): String =
        decodeBase64UrlUtf8(value)

    private fun encodeContributorSkillIds(ids: Set<String>): String =
        "b64set-v1:" + ids.sorted().joinToString(".") { id ->
            Base64.getUrlEncoder().withoutPadding()
                .encodeToString(id.toByteArray(Charsets.UTF_8))
        }

    private fun decodeContributorSkillIds(value: String): Set<String> {
        if (!value.startsWith("b64set-v1:")) {
            return value.split(';').filter { it.isNotBlank() }.toSet()
        }
        val payload = value.removePrefix("b64set-v1:")
        if (payload.isEmpty()) return emptySet()
        return payload.split('.').map { encoded ->
            decodeBase64UrlUtf8(encoded)
        }.toSet()
    }

    private fun decodeBase64UrlUtf8(value: String): String {
        val bytes = Base64.getUrlDecoder().decode(value)
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
        return decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString()
    }

    private fun encodeProfileGameId(gameId: String): String =
        Base64.getUrlEncoder().withoutPadding()
            .encodeToString(gameId.toByteArray(Charsets.UTF_8))

    /** Reads the exact-ID profile format while preserving all historical raw identifiers. */
    private fun decodeProfileGameId(properties: Map<String, String>): String {
        val value = properties["gameId"].orEmpty()
        if (properties["gameIdEncoding"] != "base64url-v1") return value
        // A malformed encoded ID must not make game discovery crash. The caller will
        // fail the folder-ownership match and retain the directory's visible name.
        return runCatching {
            decodeBase64UrlUtf8(value.removePrefix("b64:"))
        }.getOrDefault(value)
    }

    private fun encodeAuditGameId(gameId: String): String =
        Base64.getUrlEncoder().withoutPadding()
            .encodeToString(gameId.toByteArray(Charsets.UTF_8))

    private fun decodeAuditGameId(value: String, marker: String?): String =
        if (marker == "audit-game-id-base64url-v1") {
            decodeBase64UrlUtf8(value)
        } else value

    private fun incrementSampleCount(value: Long): Long =
        if (value >= Long.MAX_VALUE) Long.MAX_VALUE else (value + 1L).coerceAtLeast(0L)

    /** Saturating non-negative aggregation for long-lived episode counters. */
    private fun addEpisodeCount(current: Int, increment: Int): Int =
        (current.toLong().coerceAtLeast(0L) + increment.toLong().coerceAtLeast(0L))
            .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    /** Stable online mean that remains finite for every finite input sample. */
    private fun updatedRewardMean(currentMean: Double, sample: Double, sampleCountBefore: Int): Double {
        if (sampleCountBefore <= 0) return sample
        val priorWeight = sampleCountBefore.toDouble() / (sampleCountBefore.toDouble() + 1.0)
        val sampleWeight = 1.0 / (sampleCountBefore.toDouble() + 1.0)
        val scale = maxOf(kotlin.math.abs(currentMean), kotlin.math.abs(sample))
        if (scale == 0.0) return 0.0
        val normalizedMean =
            (currentMean / scale) * priorWeight + (sample / scale) * sampleWeight
        return normalizedMean.coerceIn(-1.0, 1.0) * scale
    }

    private fun gameFolderName(gameId: String): String =
        if (gameId.matches(Regex("[a-zA-Z0-9_-]{1,120}"))) {
            gameId
        } else {
            "~" + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(gameId.toByteArray(Charsets.UTF_8))
        }

    fun gameDir(gameId: String): File {
        // Preserve historical paths for safe IDs. Encode all other IDs to avoid collisions
        // such as "game/one" and "game_one" sharing the same sanitized folder.
        val folderName = gameFolderName(gameId)
        val target = File(gamesDir, folderName)
        if (!target.exists() && folderName.startsWith("~")) {
            val legacy = File(gamesDir, gameId.replace(Regex("[^a-zA-Z0-9_-]"), "_"))
            val legacyProfile = File(legacy, "profile.properties")
            val ownsLegacyDirectory = runCatching {
                readCompleteProfileProperties(legacyProfile)?.let(::decodeProfileGameId) == gameId
            }.getOrDefault(false)
            if (ownsLegacyDirectory) legacy.renameTo(target)
        }
        return target.apply { mkdirs() }
    }

    @Synchronized
    fun loadOrCreateProfile(gameId: String): GameProfileMemory {
        profileCache[gameId]?.let { return it }
        val profileFile = File(gameDir(gameId), "profile.properties")
        val backupFile = File(profileFile.parentFile, profileBackupName)
        val primaryProps = readCompleteProfileProperties(profileFile)
            ?.takeIf { decodeProfileGameId(it) == gameId }
        val backupProps = if (primaryProps == null) {
            readCompleteProfileProperties(backupFile)?.takeIf { decodeProfileGameId(it) == gameId }
        } else null
        val props = primaryProps ?: backupProps
        if (backupProps != null) {
            runCatching { atomicWriteText(profileFile, backupFile.readText(Charsets.UTF_8)) }
        }
        val mem = GameProfileMemory(gameId)
        if (props != null) {
            mem.episodesPlayed = props["episodesPlayed"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
            val rawBest = props["bestReward"]
            mem.bestReward = if (rawBest.isNullOrBlank() || rawBest == "NONE") {
                Double.NEGATIVE_INFINITY
            } else {
                rawBest.toDoubleOrNull()?.takeIf { it.isFinite() } ?: Double.NEGATIVE_INFINITY
            }
            mem.avgReward = props["avgReward"]?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: 0.0
            mem.bestExploration = props["bestExploration"]?.toFloatOrNull()?.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
            mem.totalEnemiesDefeated = props["totalEnemiesDefeated"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
            mem.totalPuzzlesSolved = props["totalPuzzlesSolved"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
            mem.totalItemsCollected = props["totalItemsCollected"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
            props["actionBias"]?.split(',')?.forEachIndexed { idx, s ->
                if (idx < mem.actionBias.size) {
                    val v = s.toFloatOrNull()
                    mem.actionBias[idx] = if (v != null && v.isFinite()) v.coerceIn(-1.2f, 1.2f) else 0f
                }
            }
            fun readProfileTextList(key: String): List<String> {
                val value = props[key].orEmpty()
                return if (props["profileTextListsEncoding"] == "base64url-list-v1") {
                    if (value.isEmpty()) emptyList() else runCatching {
                        value.split('.').map { encoded ->
                            decodeBase64UrlUtf8(encoded)
                        }
                    }.getOrDefault(emptyList())
                } else {
                    value.split('|').filter { it.isNotBlank() }
                }
            }
            mem.learnedStrategies.addAll(readProfileTextList("strategies"))
            mem.recordedMistakes.addAll(readProfileTextList("mistakes"))
            mem.discoveredRoutes.addAll(readProfileTextList("routes"))
            props["actionOutcomeSamples"]?.split(',')?.forEach { entry ->
                val fields = entry.split(':')
                val key = fields.getOrNull(0)?.takeIf { it.matches(Regex("[A-Z0-9_]{1,64}")) }
                val count = fields.getOrNull(1)?.toLongOrNull()?.coerceAtLeast(0L)
                if (key != null && count != null) mem.actionOutcomeSamples[key] = count
            }
            props["actionOutcomeRewardSum"]?.split(',')?.forEach { entry ->
                val fields = entry.split(':')
                val key = fields.getOrNull(0)?.takeIf { it.matches(Regex("[A-Z0-9_]{1,64}")) }
                val sum = fields.getOrNull(1)?.toDoubleOrNull()?.takeIf { it.isFinite() }
                if (key != null && sum != null) mem.actionOutcomeRewardSum[key] = sum
            }
            props["actionOutcomeStateChanges"]?.split(',')?.forEach { entry ->
                val fields = entry.split(':')
                val key = fields.getOrNull(0)?.takeIf { it.matches(Regex("[A-Z0-9_]{1,64}")) }
                val count = fields.getOrNull(1)?.toLongOrNull()?.coerceAtLeast(0L)
                if (key != null && count != null) mem.actionOutcomeStateChanges[key] = count
            }
            props["actionSceneTransitions"]?.split(',')?.forEach { entry ->
                val fields = entry.split(':')
                val key = fields.getOrNull(0)?.takeIf { it.matches(Regex("[A-Z0-9_]{1,64}\\.[a-z0-9_]{1,32}\\.[a-z0-9_]{1,32}")) }
                val count = fields.getOrNull(1)?.toLongOrNull()?.coerceAtLeast(0L)
                if (key != null && count != null) mem.actionSceneTransitions[key] = count
            }
        }
        profileCache[gameId] = mem
        return mem
    }

    @Synchronized
    fun saveProfile(mem: GameProfileMemory) {
        val dir = gameDir(mem.gameId)
        val file = File(dir, "profile.properties")
        val text = buildString {
            appendLine("gameId=${encodeProfileGameId(mem.gameId)}")
            appendLine("gameIdEncoding=base64url-v1")
            appendLine("episodesPlayed=${mem.episodesPlayed}")
            appendLine("bestReward=${if (mem.bestReward.isFinite()) mem.bestReward else "NONE"}")
            appendLine("avgReward=${if (mem.avgReward.isFinite()) mem.avgReward else 0.0}")
            appendLine("bestExploration=${if (mem.bestExploration.isFinite()) mem.bestExploration else 0f}")
            appendLine("totalEnemiesDefeated=${mem.totalEnemiesDefeated}")
            appendLine("totalPuzzlesSolved=${mem.totalPuzzlesSolved}")
            appendLine("totalItemsCollected=${mem.totalItemsCollected}")
            appendLine("actionBias=${mem.actionBias.joinToString(",") { if (it.isFinite()) it.toString() else "0.0" }}")
            fun encodeProfileTextList(values: Collection<String>): String =
                values.joinToString(".") { value ->
                    Base64.getUrlEncoder().withoutPadding()
                        .encodeToString(value.toByteArray(Charsets.UTF_8))
                }
            appendLine("strategies=${encodeProfileTextList(mem.learnedStrategies)}")
            appendLine("mistakes=${encodeProfileTextList(mem.recordedMistakes)}")
            appendLine("routes=${encodeProfileTextList(mem.discoveredRoutes)}")
            appendLine("profileTextListsEncoding=base64url-list-v1")
            appendLine("actionOutcomeSamples=${mem.actionOutcomeSamples.entries.joinToString(",") { "${it.key}:${it.value.coerceAtLeast(0L)}" }}")
            appendLine("actionOutcomeRewardSum=${mem.actionOutcomeRewardSum.entries.joinToString(",") { "${it.key}:${if (it.value.isFinite()) it.value else 0.0}" }}")
            appendLine("actionOutcomeStateChanges=${mem.actionOutcomeStateChanges.entries.joinToString(",") { "${it.key}:${it.value.coerceAtLeast(0L)}" }}")
            appendLine("actionSceneTransitions=${mem.actionSceneTransitions.entries.joinToString(",") { "${it.key}:${it.value.coerceAtLeast(0L)}" }}")
        }
        val backup = File(dir, profileBackupName)
        if (file.exists()) {
            val previous = runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
            if (previous != null && readCompleteProfileProperties(file)
                    ?.let(::decodeProfileGameId) == mem.gameId
            ) {
                atomicWriteText(backup, previous)
            }
        }
        atomicWriteText(file, text)
    }

    private fun readCompleteProfileProperties(file: File): Map<String, String>? {
        if (!file.isFile) return null
        val raw = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return null
        val props = raw.lineSequence().filter { it.contains('=') }
            .associate { it.substringBefore('=') to it.substringAfter('=') }
        val required = setOf(
            "gameId", "episodesPlayed", "bestReward", "avgReward", "bestExploration",
            "totalEnemiesDefeated", "totalPuzzlesSolved", "totalItemsCollected",
            "actionBias", "strategies", "mistakes", "routes"
        )
        if (!props.keys.containsAll(required)) return null
        when (props["gameIdEncoding"]) {
            null -> Unit // Legacy profiles store the raw game identifier.
            "base64url-v1" -> if (runCatching {
                    // Accept the earlier prefixed representation while writing the
                    // canonical unprefixed Base64URL value for all new snapshots.
                    decodeBase64UrlUtf8(props["gameId"].orEmpty().removePrefix("b64:"))
                }.isFailure) return null
            else -> return null
        }
        when (props["profileTextListsEncoding"]) {
            null -> Unit // Legacy pipe-delimited profile lists remain readable.
            "base64url-list-v1" -> {
                val listsAreValid = listOf("strategies", "mistakes", "routes").all { key ->
                    val encoded = props[key].orEmpty()
                    encoded.isEmpty() || runCatching {
                        encoded.split('.').all { item ->
                            decodeBase64UrlUtf8(item)
                            true
                        }
                    }.getOrDefault(false)
                }
                if (!listsAreValid) return null
            }
            else -> return null
        }
        if (props["episodesPlayed"]?.toIntOrNull()?.let { it >= 0 } != true) return null
        if (props["bestReward"] != "NONE" && props["bestReward"]?.toDoubleOrNull()?.isFinite() != true) return null
        if (props["avgReward"]?.toDoubleOrNull()?.isFinite() != true) return null
        if (props["bestExploration"]?.toFloatOrNull()?.isFinite() != true) return null
        for (key in listOf("totalEnemiesDefeated", "totalPuzzlesSolved", "totalItemsCollected")) {
            if (props[key]?.toIntOrNull()?.let { it >= 0 } != true) return null
        }
        return props
    }

    /**
     * Stores durable action-to-outcome evidence for reuse across gameplay sessions.
     * Only call after a dispatched action has a measured visual outcome.
     */
    @Synchronized
    fun recordActionOutcome(
        gameId: String,
        actionName: String,
        measuredReward: Double,
        stateChanged: Boolean,
        sceneTransitions: List<Pair<String, String>> = emptyList()
    ) {
        val action = actionName.takeIf { it.matches(Regex("[A-Z0-9_]{1,64}")) } ?: return
        if (!measuredReward.isFinite()) return
        val mem = loadOrCreateProfile(gameId)
        mem.actionOutcomeSamples[action] = incrementSampleCount(mem.actionOutcomeSamples[action] ?: 0L)
        mem.actionOutcomeRewardSum[action] =
            ((mem.actionOutcomeRewardSum[action] ?: 0.0) + measuredReward).takeIf { it.isFinite() } ?: 0.0
        if (stateChanged) {
            mem.actionOutcomeStateChanges[action] = incrementSampleCount(mem.actionOutcomeStateChanges[action] ?: 0L)
        }
        sceneTransitions.forEach { (label, transition) ->
            val safeLabel = label.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9_]+"), "_").take(32)
            val safeTransition = transition.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9_]+"), "_").take(32)
            if (safeLabel.isNotBlank() && safeTransition.isNotBlank()) {
                val key = "$action.$safeLabel.$safeTransition"
                mem.actionSceneTransitions[key] = incrementSampleCount(mem.actionSceneTransitions[key] ?: 0L)
            }
        }
        saveProfile(mem)
        recordAudit(
            LearningAuditRecord(
                timestampMs = System.currentTimeMillis(),
                type = LearningEventType.EXPERIENCE_STORAGE,
                gameId = gameId,
                step = mem.actionOutcomeSamples[action] ?: 0L,
                weightL2Delta = 0.0,
                loss = 0.0,
                reward = measuredReward,
                note = "action_outcome:$action:stateChanged=$stateChanged"
            )
        )
    }

    /**
     * Returns a bounded prior signal from durable measured outcomes, or null before
     * an action has any recorded evidence. This lets live adaptation reuse prior sessions.
     */
    @Synchronized
    fun actionOutcomePriorSignal(gameId: String, actionName: String): Float? {
        val action = actionName.takeIf { it.matches(Regex("[A-Z0-9_]{1,64}")) } ?: return null
        val mem = loadOrCreateProfile(gameId)
        val samples = mem.actionOutcomeSamples[action]?.coerceAtLeast(0L) ?: return null
        if (samples == 0L) return null
        val rewardSum = mem.actionOutcomeRewardSum[action]?.takeIf { it.isFinite() } ?: 0.0
        val stateChanges = mem.actionOutcomeStateChanges[action]?.coerceIn(0L, samples) ?: 0L
        val meanReward = rewardSum / samples.toDouble()
        val changeRate = stateChanges.toDouble() / samples.toDouble()
        return (kotlin.math.tanh(meanReward) * 0.5 + changeRate * 0.15)
            .toFloat().coerceIn(-0.5f, 0.65f)
    }

    /**
     * Records a completed valid episode into the game's isolated history and logs the exact learning event type.
     * Rejects empty (0-step) or non-finite records so incomplete experiences cannot corrupt long-term statistics.
     */
    private fun episodeIdFromLedgerRow(line: String): String? {
        val fields = line.split('\t')
        val value = fields.getOrNull(14) ?: return null
        return if (fields.getOrNull(15) == "episode-id-base64url-v1") {
            runCatching {
                decodeBase64UrlUtf8(value)
            }.getOrNull()
        } else value
    }

    @Synchronized
    fun recordEpisode(record: EpisodeRecord, discoveredCells: List<Pair<Int, Int>> = emptyList()): Boolean {
        if (record.steps <= 0 ||
            !record.totalReward.isFinite() ||
            !record.extrinsicReward.isFinite() ||
            !record.intrinsicReward.isFinite() ||
            !record.explorationCoverage.isFinite() ||
            !record.loss.isFinite() ||
            !record.weightDelta.isFinite()
        ) {
            return false
        }

        if (record.episodeId.isBlank()) return false
        val epFile = File(gameDir(record.gameId), "episodes.tsv")
        val existingLines = if (epFile.exists()) epFile.readLines() else emptyList()
        val alreadyRecorded = existingLines.drop(1).any { line ->
            isCompleteEpisodeRow(line) && episodeIdFromLedgerRow(line) == record.episodeId
        }
        if (alreadyRecorded) {
            // Repair both derived profile metrics and the audit event if the process
            // stopped after committing the episode ledger.
            reconcileEpisodeMetrics(record.gameId, epFile)
            ensureEpisodeAudit(record)
            return true
        }

        val mem = loadOrCreateProfile(record.gameId)
        val n = mem.episodesPlayed
        mem.avgReward = updatedRewardMean(mem.avgReward, record.totalReward, n)
        mem.episodesPlayed = addEpisodeCount(n, 1)
        if (record.totalReward > mem.bestReward) mem.bestReward = record.totalReward
        val safeExplore = record.explorationCoverage.coerceIn(0f, 1f)
        if (safeExplore > mem.bestExploration) mem.bestExploration = safeExplore
        mem.totalEnemiesDefeated = addEpisodeCount(mem.totalEnemiesDefeated, record.enemiesDefeated)
        mem.totalPuzzlesSolved = addEpisodeCount(mem.totalPuzzlesSolved, record.puzzlesSolved)
        mem.totalItemsCollected = addEpisodeCount(mem.totalItemsCollected, record.itemsCollected)

        if (record.stuckEvents > 12) {
            val note = "علق في عائق (${record.stuckEvents} مرة) في الحلقة #${record.episodeIndex}"
            if (mem.recordedMistakes.lastOrNull() != note) mem.recordedMistakes.add(note)
        }
        if (record.puzzlesSolved > 0) {
            val strat = "حل لغز بنجاح (${record.puzzlesSolved}) بتغطية ${(safeExplore * 100).toInt()}%"
            mem.learnedStrategies.add(strat)
        }
        if (discoveredCells.isNotEmpty()) {
            val maxSamples = 24
            val stride = (discoveredCells.size / maxSamples).coerceAtLeast(1)
            val sampled = discoveredCells.filterIndexed { i, _ -> i % stride == 0 }.take(maxSamples)
            val sample = sampled.joinToString(";") { "${it.first},${it.second}" }
            mem.discoveredRoutes.add("ep${record.episodeIndex}:$sample")
        }
        if (!epFile.exists()) {
            atomicWriteText(epFile, "ts\tep\ttotalReward\textrinsic\tintrinsic\texplore\tenemies\titems\tpuzzles\tstuck\tsteps\tloss\twDelta\ttype\tepisodeId\tepisodeIdEncoding\n")
        }
        val row = String.format(
            Locale.US,
            "%d\t%d\t%.4f\t%.4f\t%.4f\t%.4f\t%d\t%d\t%d\t%d\t%d\t%.5f\t%.6f\t%s\t%s\t%s\n",
            record.timestampMs, record.episodeIndex, record.totalReward,
            record.extrinsicReward, record.intrinsicReward, safeExplore,
            record.enemiesDefeated.coerceAtLeast(0), record.itemsCollected.coerceAtLeast(0),
            record.puzzlesSolved.coerceAtLeast(0), record.stuckEvents.coerceAtLeast(0),
            record.steps, record.loss, record.weightDelta,
            record.learningType.name,
            Base64.getUrlEncoder().withoutPadding().encodeToString(record.episodeId.toByteArray(Charsets.UTF_8)),
            "episode-id-base64url-v1"
        )
        atomicWriteText(epFile, epFile.readText() + row)
        // Reconcile profile totals from the committed episode ledger. This also repairs
        // the narrow crash window between committing the ledger and saving the profile.
        reconcileEpisodeMetrics(record.gameId, epFile)

        ensureEpisodeAudit(record)
        return true
    }

    /**
     * Writes exactly one audit row for an episode. The episode id is embedded in the
     * note so recovery can repair a missing audit row without duplicating an existing one.
     */
    @Synchronized
    private fun ensureEpisodeAudit(record: EpisodeRecord) {
        val encodedEpisodeId = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(record.episodeId.toByteArray(Charsets.UTF_8))
        val note = "episode_${record.episodeIndex}_b64:$encodedEpisodeId"
        val legacyNote = "episode_${record.episodeIndex}_${sanitizeField(record.episodeId)}"
        val lines = if (auditLog.exists()) auditLog.readLines() else emptyList()
        val exists = lines.drop(1).any { line ->
            val fields = line.split('\t')
            val legacySchema = fields.size == 8
            val versionedSchema = fields.size == 9 && fields[8] == "audit-game-id-base64url-v1"
            (legacySchema || versionedSchema) && runCatching {
                decodeAuditGameId(fields[2], fields.getOrNull(8)) == record.gameId
            }.getOrDefault(false) &&
                (fields[7] == note || fields[7] == legacyNote)
        }
        if (exists) return
        val header = "ts\ttype\tgameId\tstep\twDelta\tloss\treward\tnote\tgameIdEncoding\n"
        val safeDelta = if (record.weightDelta.isFinite()) record.weightDelta else 0.0
        val safeLoss = if (record.loss.isFinite()) record.loss else 0.0
        val safeReward = if (record.totalReward.isFinite()) record.totalReward else 0.0
        val row = String.format(
            Locale.US,
            "%d\t%s\t%s\t%d\t%.6f\t%.5f\t%.4f\t%s\t%s\n",
            record.timestampMs, record.learningType.name, encodeAuditGameId(record.gameId),
            record.episodeIndex.toLong(), safeDelta, safeLoss, safeReward, note,
            "audit-game-id-base64url-v1"
        )
        val content = if (lines.isEmpty()) header else auditLog.readText()
        atomicWriteText(auditLog, content + row)
    }

    /**
     * Accept only complete rows from the current 15-column ledger schema.
     * A torn or malformed row must neither suppress a retry nor inflate derived metrics.
     */
    private fun isCompleteEpisodeRow(line: String): Boolean {
        val fields = line.split('\t')
        val legacySchema = fields.size == 15
        val versionedSchema = fields.size == 16 &&
            fields[15] == "episode-id-base64url-v1"
        if ((!legacySchema && !versionedSchema) || fields[14].isBlank()) return false
        if (versionedSchema && runCatching {
                decodeBase64UrlUtf8(fields[14])
            }.isFailure) return false
        if (fields[0].toLongOrNull() == null || fields[1].toIntOrNull() == null) return false
        for (index in listOf(2, 3, 4, 11, 12)) {
            if (fields[index].toDoubleOrNull()?.isFinite() != true) return false
        }
        if (fields[5].toFloatOrNull()?.isFinite() != true) return false
        for (index in 6..10) if (fields[index].toIntOrNull() == null) return false
        return runCatching { LearningEventType.valueOf(fields[13]); true }.getOrDefault(false)
    }

    /** Rebuilds episode-derived counters from the append-only episode ledger. */
    @Synchronized
    private fun reconcileEpisodeMetrics(gameId: String, epFile: File) {
        val mem = loadOrCreateProfile(gameId)
        val rows = if (epFile.exists()) epFile.readLines().drop(1) else emptyList()
        var count = 0
        var rewardMean = 0.0
        var bestReward = Double.NEGATIVE_INFINITY
        var bestExplore = 0f
        var enemies = 0
        var puzzles = 0
        var items = 0
        rows.forEach { line ->
            if (!isCompleteEpisodeRow(line)) return@forEach
            val f = line.split('\t')
            val reward = f[2].toDouble()
            val explore = f[5].toFloat()
            rewardMean = updatedRewardMean(rewardMean, reward, count)
            count = addEpisodeCount(count, 1)
            bestReward = maxOf(bestReward, reward)
            bestExplore = maxOf(bestExplore, explore.coerceIn(0f, 1f))
            enemies = addEpisodeCount(enemies, f[6].toInt())
            items = addEpisodeCount(items, f[7].toInt())
            puzzles = addEpisodeCount(puzzles, f[8].toInt())
        }
        // Episode counters are monotonic and saturating. Preserve a previously saturated
        // profile value if the ledger is shorter (for example after compaction/recovery).
        mem.episodesPlayed = maxOf(mem.episodesPlayed, count)
        mem.avgReward = if (count > 0) rewardMean else mem.avgReward
        mem.bestReward = if (count > 0) maxOf(mem.bestReward, bestReward) else mem.bestReward
        mem.bestExploration = maxOf(mem.bestExploration, bestExplore)
        mem.totalEnemiesDefeated = maxOf(mem.totalEnemiesDefeated, enemies)
        mem.totalItemsCollected = maxOf(mem.totalItemsCollected, items)
        mem.totalPuzzlesSolved = maxOf(mem.totalPuzzlesSolved, puzzles)
        saveProfile(mem)
    }

    /**
     * Adjusts game-specific behavioral action biases (POLICY_ADAPTATION — explicitly logged separately from WEIGHT_TRAINING).
     */
    @Synchronized
    fun adaptPolicyBias(gameId: String, action: ActionType, delta: Float, reason: String) {
        if (!delta.isFinite()) return
        val mem = loadOrCreateProfile(gameId)
        // Retain most recent evidence while allowing older preferences to fade.
        // This prevents a long-running game session from permanently saturating a prior.
        mem.actionBias[action.index] =
            (mem.actionBias[action.index] * POLICY_BIAS_RETENTION + delta).coerceIn(-1.2f, 1.2f)
        mem.learnedStrategies.add("bias(${action.name}${if (delta >= 0) "+" else ""}${"%.2f".format(Locale.US, delta)}): ${sanitizeField(reason)}")
        if (mem.learnedStrategies.size > 64) {
            mem.learnedStrategies.subList(0, mem.learnedStrategies.size - 64).clear()
        }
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

    @Synchronized
    fun recordAudit(event: LearningAuditRecord) {
        if (!auditLog.exists()) {
            auditLog.writeText("ts\ttype\tgameId\tstep\twDelta\tloss\treward\tnote\tgameIdEncoding\n")
        }
        val safeDelta = if (event.weightL2Delta.isFinite()) event.weightL2Delta else 0.0
        val safeLoss = if (event.loss.isFinite()) event.loss else 0.0
        val safeReward = if (event.reward.isFinite()) event.reward else 0.0
        auditLog.appendText(
            String.format(
                Locale.US,
                "%d\t%s\t%s\t%d\t%.6f\t%.5f\t%.4f\t%s\t%s\n",
                event.timestampMs, event.type.name, encodeAuditGameId(event.gameId), event.step,
                safeDelta, safeLoss, safeReward,
                sanitizeField(event.note), "audit-game-id-base64url-v1"
            )
        )
    }

    @Synchronized
    fun readRecentAudit(limit: Int = 40): List<LearningAuditRecord> {
        if (!auditLog.exists()) return emptyList()
        return auditLog.readLines()
            .drop(1)
            .takeLast(limit)
            .mapNotNull { line ->
                val p = line.split('\t')
                val legacySchema = p.size == 8
                val versionedSchema = p.size == 9 && p[8] == "audit-game-id-base64url-v1"
                if (!legacySchema && !versionedSchema) return@mapNotNull null
                runCatching {
                    LearningAuditRecord(
                        timestampMs = p[0].toLong(),
                        type = LearningEventType.valueOf(p[1]),
                        gameId = decodeAuditGameId(p[2], p.getOrNull(8)),
                        step = p[3].toLong(),
                        weightL2Delta = p[4].toDouble(),
                        loss = p[5].toDouble(),
                        reward = p[6].toDouble(),
                        note = p[7]
                    )
                }.getOrNull()
            }
    }

    /**
     * Persists executable learned behavior as data-backed action compositions.
     * The programs are interpreted by the game controller; no generated source code is loaded.
     */
    @Synchronized
    /** Persist source-attributed reference facts and repeated gameplay discoveries. */
    @Synchronized
    fun saveGenshinKnowledgeEntries(entries: Collection<GenshinKnowledgeEntry>) {
        fun encode(value: String): String = encodeSkillProgramId(value)
        val content = entries.joinToString("\n") { entry ->
            listOf(
                encode(entry.id),
                entry.domain.name,
                encode(entry.title),
                encode(entry.summary),
                encode(entry.tags.joinToString("\u001f")),
                encode(entry.sourceUrl),
                encode(entry.sourceLabel),
                entry.confidence.coerceIn(0.0, 1.0).toString(),
                entry.observationCount.coerceAtLeast(0L).toString(),
                (entry.measuredOutcomeSum.takeIf { it.isFinite() } ?: 0.0).toString(),
                entry.updatedAtMs.coerceAtLeast(0L).toString()
            ).joinToString("\t")
        } + if (entries.isEmpty()) "" else "\n"
        if (genshinKnowledgeFile.exists()) {
            val previous = runCatching { genshinKnowledgeFile.readText(Charsets.UTF_8) }.getOrNull()
            if (previous != null && (previous.isBlank() || parseGenshinKnowledge(previous) != null)) {
                atomicWriteText(genshinKnowledgeBackupFile, previous)
            }
        }
        atomicWriteText(genshinKnowledgeFile, content)
    }

    @Synchronized
    fun loadGenshinKnowledgeEntries(): List<GenshinKnowledgeEntry> {
        val primary = if (genshinKnowledgeFile.exists()) {
            runCatching { genshinKnowledgeFile.readText(Charsets.UTF_8) }.getOrNull()
        } else null
        if (primary != null) {
            if (primary.isBlank()) return emptyList()
            parseGenshinKnowledge(primary)?.let { return it }
        }
        val backup = if (genshinKnowledgeBackupFile.exists()) {
            runCatching { genshinKnowledgeBackupFile.readText(Charsets.UTF_8) }.getOrNull()
        } else null
        if (backup != null) {
            if (backup.isBlank()) return emptyList()
            parseGenshinKnowledge(backup)?.let {
                runCatching { atomicWriteText(genshinKnowledgeFile, backup) }
                return it
            }
        }
        return emptyList()
    }

    private fun parseGenshinKnowledge(content: String): List<GenshinKnowledgeEntry>? =
        runCatching {
            val rows = content.lineSequence().filter { it.isNotBlank() }.toList()
            val parsed = rows.map { row ->
                val fields = row.split('\t')
                require(fields.size == 11)
                GenshinKnowledgeEntry(
                    id = decodeSkillProgramId(fields[0]),
                    domain = GenshinKnowledgeDomain.valueOf(fields[1]),
                    title = decodeSkillProgramId(fields[2]),
                    summary = decodeSkillProgramId(fields[3]),
                    tags = decodeSkillProgramId(fields[4]).split("\u001f").filter { it.isNotBlank() },
                    sourceUrl = decodeSkillProgramId(fields[5]),
                    sourceLabel = decodeSkillProgramId(fields[6]),
                    confidence = fields[7].toDouble().also { require(it.isFinite() && it in 0.0..1.0) },
                    observationCount = fields[8].toLong().also { require(it >= 0L) },
                    measuredOutcomeSum = fields[9].toDouble().also { require(it.isFinite()) },
                    updatedAtMs = fields[10].toLong().also { require(it >= 0L) }
                )
            }
            parsed
        }.getOrNull()

    fun saveLearnedSkillPrograms(programs: Collection<LearnedSkillProgram>) {
        val content = programs.joinToString("\n") { program ->
            val encodedSteps = program.steps.joinToString("|") { step ->
                val vector = step.continuousAction.joinToString(",") { value ->
                    if (value.isFinite()) value.toString() else "0.0"
                }
                "${step.action.name}:$vector:${step.expectedStateSignature ?: ""}:${step.nextStateSignature ?: ""}:${if (step.measuredOutcomeSum.isFinite()) step.measuredOutcomeSum else 0.0}:${step.measuredOutcomeSamples.coerceAtLeast(0L)}:${if (step.delayedOutcomeSum.isFinite()) step.delayedOutcomeSum else 0.0}:${step.delayedOutcomeSamples.coerceAtLeast(0L)}"
            }
            listOf(
                encodeSkillProgramId(program.skillId),
                encodeSkillProgramId(program.gameId),
                program.triggerSignature.toString(),
                encodedSteps,
                (if (program.accumulatedOutcome.isFinite()) program.accumulatedOutcome else 0.0).toString(),
                program.uses.toString(),
                program.updatedAtMs.toString(),
                encodeSkillProgramId(program.sourceSkillId.orEmpty()),
                encodeSkillProgramId(program.sourceGameId.orEmpty()),
                (if (program.inheritedPriorOutcome.isFinite()) program.inheritedPriorOutcome else 0.0).toString(),
                program.localOutcomeSamples.toString(),
                (if (program.derivedFromComposition) program.evidenceCount.coerceAtLeast(0L)
                    else program.evidenceCount.coerceAtLeast(1L)).toString(),
                program.targetCalibrationSamples.coerceAtLeast(0L).toString(),
                program.derivedFromComposition.toString(),
                encodeSkillProgramId(program.derivedFromSkillId.orEmpty()),
                encodeSkillProgramId(program.secondaryDerivedFromSkillId.orEmpty()),
                encodeContributorSkillIds(program.contributingSkillIds),
                "skill-program-ids-base64url-v1"
            ).joinToString("\t")
        } + if (programs.isEmpty()) "" else "\n"

        // Keep the previous known-good generation before replacing the primary file.
        // Never promote an unreadable primary file into the backup.
        if (learnedProgramsFile.exists()) {
            val previous = learnedProgramsFile.readText(Charsets.UTF_8)
            // An empty snapshot is a valid deliberate state, not a corrupt file.
            if (previous.isBlank() || parseCompleteLearnedSkillPrograms(previous) != null) {
                atomicWriteText(learnedProgramsBackupFile, previous)
            }
        }
        atomicWriteText(learnedProgramsFile, content)
    }

    @Synchronized
    fun loadLearnedSkillPrograms(): List<LearnedSkillProgram> {
        if (learnedProgramsFile.exists()) {
            val primaryText = runCatching { learnedProgramsFile.readText(Charsets.UTF_8) }
                .getOrNull()
            if (primaryText != null) {
                // A deliberately empty primary snapshot must not resurrect an older backup.
                if (primaryText.isBlank()) return emptyList()
                val primary = parseCompleteLearnedSkillPrograms(primaryText)
                if (!primary.isNullOrEmpty()) return primary
            }
        }

        // A missing or unreadable primary snapshot falls back to the last complete
        // generation. Empty backups are also valid snapshots and must remain empty.
        val backupText = if (learnedProgramsBackupFile.exists()) {
            runCatching { learnedProgramsBackupFile.readText(Charsets.UTF_8) }.getOrNull()
        } else null
        if (backupText != null) {
            if (backupText.isBlank()) {
                runCatching { atomicWriteText(learnedProgramsFile, "") }
                return emptyList()
            }
            val backup = parseCompleteLearnedSkillPrograms(backupText)
            if (!backup.isNullOrEmpty()) {
                runCatching { atomicWriteText(learnedProgramsFile, backupText) }
                return backup
            }
        }
        return emptyList()
    }

    /** Returns null when any non-empty program row is malformed, so recovery never accepts a partial snapshot. */
    private fun parseCompleteLearnedSkillPrograms(content: String): List<LearnedSkillProgram>? {
        val rows = content.lineSequence().filter { it.isNotBlank() }.toList()
        if (rows.any { line ->
                val fields = line.split('\t')
                fields.size !in 7..18 ||
                    (fields.size == 18 && fields[17] != "skill-program-ids-base64url-v1") ||
                    (fields.size < 18 && fields.getOrNull(17) != null)
            }
        ) return null
        val parsed = runCatching { parseLearnedSkillPrograms(content) }.getOrNull() ?: return null
        return parsed.takeIf { it.size == rows.size }
    }

    private fun parseLearnedSkillPrograms(content: String): List<LearnedSkillProgram> =
        content.lineSequence().filter { it.isNotBlank() }.mapNotNull { line ->
            val fields = line.split('\t')
            if (fields.size !in 7..18) return@mapNotNull null
            if (fields.size == 18 && fields[17] != "skill-program-ids-base64url-v1") {
                return@mapNotNull null
            }
            runCatching {
                // A single damaged/unknown action must not discard every other
                // recoverable step in this persisted skill route.
                val steps = fields[3].split('|').filter { it.isNotBlank() }.mapNotNull { raw ->
                    runCatching {
                        val parts = raw.split(':', limit = 8)
                        val action = ActionType.valueOf(parts[0])
                        val vector = parts.getOrNull(1).orEmpty().split(',')
                            .mapNotNull { value -> value.toFloatOrNull()?.takeIf { it.isFinite() } }
                        val expectedState = parts.getOrNull(2)?.toLongOrNull()
                        val nextState = parts.getOrNull(3)?.toLongOrNull()
                        val outcomeSum = parts.getOrNull(4)?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: 0.0
                        val outcomeSamples = parts.getOrNull(5)?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                        val delayedSum = parts.getOrNull(6)?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: 0.0
                        val delayedSamples = parts.getOrNull(7)?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                        LearnedSkillStep(
                            action, vector, expectedState, nextState, outcomeSum, outcomeSamples,
                            delayedSum, delayedSamples
                        )
                    }.getOrNull()
                }
                LearnedSkillProgram(
                    skillId = if (fields.getOrNull(17) == "skill-program-ids-base64url-v1") {
                        decodeSkillProgramId(fields[0])
                    } else fields[0],
                    gameId = if (fields.getOrNull(17) == "skill-program-ids-base64url-v1") {
                        decodeSkillProgramId(fields[1])
                    } else fields[1],
                    triggerSignature = fields[2].toLong(),
                    steps = steps,
                    accumulatedOutcome = fields[4].toDouble(),
                    uses = fields[5].toLong(),
                    updatedAtMs = fields[6].toLong(),
                    sourceSkillId = fields.getOrNull(7)?.let { value ->
                        if (value.isBlank()) null
                        else if (fields.getOrNull(17) == "skill-program-ids-base64url-v1") decodeSkillProgramId(value)
                        else value
                    },
                    sourceGameId = fields.getOrNull(8)?.let { value ->
                        if (value.isBlank()) null
                        else if (fields.getOrNull(17) == "skill-program-ids-base64url-v1") decodeSkillProgramId(value)
                        else value
                    },
                    inheritedPriorOutcome = fields.getOrNull(9)?.toDoubleOrNull()
                        ?.takeIf { it.isFinite() } ?: 0.0,
                    localOutcomeSamples = fields.getOrNull(10)?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                    evidenceCount = fields.getOrNull(11)?.toLongOrNull()?.coerceAtLeast(
                        if (fields.getOrNull(13)?.toBooleanStrictOrNull() == true) 0L else 1L
                    ) ?: 1L,
                    targetCalibrationSamples = fields.getOrNull(12)?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                    // Older TSV rows end at column 12 and remain valid.
                    derivedFromComposition = fields.getOrNull(13)?.toBooleanStrictOrNull() ?: false,
                    derivedFromSkillId = fields.getOrNull(14)?.let { value ->
                        if (value.isBlank()) null
                        else if (fields.getOrNull(17) == "skill-program-ids-base64url-v1") decodeSkillProgramId(value)
                        else value
                    },
                    secondaryDerivedFromSkillId = fields.getOrNull(15)?.let { value ->
                        if (value.isBlank()) null
                        else if (fields.getOrNull(17) == "skill-program-ids-base64url-v1") decodeSkillProgramId(value)
                        else value
                    },
                    contributingSkillIds = decodeContributorSkillIds(fields.getOrNull(16).orEmpty())
                )
            }.getOrNull()
        }.toList()

    /** Returns whether an episode id is already committed to its game's durable ledger. */
    @Synchronized
    fun hasRecordedEpisode(gameId: String, episodeId: String): Boolean {
        if (gameId.isBlank() || episodeId.isBlank()) return false
        val file = File(gameDir(gameId), "episodes.tsv")
        if (!file.exists()) return false
        return file.useLines { lines ->
            lines.drop(1).any { line ->
                isCompleteEpisodeRow(line) && episodeIdFromLedgerRow(line) == episodeId
            }
        }
    }

    /**
     * Durable compact journal for untrained policy transitions. Raw screenshots are never stored;
     * only the network's compact visual/telemetry observations and policy metadata are persisted.
     */
    @Synchronized
    fun savePendingTransitions(gameId: String, baseTrainSteps: Long, transitions: List<Transition>) {
        require(gameId.isNotBlank())
        require(baseTrainSteps >= 0L)
        val file = pendingTransitionsFile(gameId)
        if (transitions.isEmpty()) {
            atomicWriteBytes(file, byteArrayOf())
            return
        }
        require(transitions.size <= 16) { "Pending trajectory exceeds the supported batch size." }
        val bytes = java.io.ByteArrayOutputStream().use { buffer ->
            java.io.DataOutputStream(buffer).use { out ->
                out.writeInt(0x414D4754) // AMGT
                out.writeInt(2)
                out.writeLong(baseTrainSteps)
                out.writeInt(transitions.size)
                transitions.forEach { t ->
                    validatePendingTransition(t)
                    writeFloatArray(out, t.obs.visualGrid)
                    writeFloatArray(out, t.obs.telemetry)
                    out.writeInt(t.actionIndex)
                    out.writeFloat(t.logProb)
                    writeFloatArray(out, t.continuousAction)
                    out.writeFloat(t.value)
                    out.writeFloat(t.extrinsicReward)
                    out.writeFloat(t.intrinsicReward)
                    out.writeBoolean(t.done)
                    writeFloatArray(out, t.nextObs.visualGrid)
                    writeFloatArray(out, t.nextObs.telemetry)
                    writeFloatArray(out, t.hiddenIn)
                    writeFloatArray(out, t.behaviorProbs)
                    out.writeFloat(t.policyTemperature)
                    out.writeBoolean(t.continuousControlActive)
                }
                out.flush()
            }
            buffer.toByteArray()
        }
        atomicWriteBytes(file, bytes)
    }

    @Synchronized
    fun loadPendingTransitions(gameId: String): PendingPolicyBatch? {
        require(gameId.isNotBlank())
        val file = pendingTransitionsFile(gameId)
        if (!file.isFile || file.length() == 0L) return null
        require(file.length() <= 8L * 1024L * 1024L) { "Pending trajectory journal is too large." }
        return java.io.DataInputStream(file.inputStream().buffered()).use { input ->
            require(input.readInt() == 0x414D4754) { "Invalid pending trajectory journal." }
            require(input.readInt() == 2) { "Unsupported pending trajectory journal version." }
            val baseTrainSteps = input.readLong()
            require(baseTrainSteps >= 0L) { "Invalid pending trajectory checkpoint marker." }
            val count = input.readInt()
            require(count in 1..16) { "Invalid pending trajectory count." }
            val rows = List(count) {
                val obs = NetworkObservation(readFloatArray(input), readFloatArray(input))
                val action = input.readInt()
                val logProb = input.readFloat()
                val continuous = readFloatArray(input)
                val value = input.readFloat()
                val extrinsic = input.readFloat()
                val intrinsic = input.readFloat()
                val done = input.readBoolean()
                val nextObs = NetworkObservation(readFloatArray(input), readFloatArray(input))
                val hidden = readFloatArray(input)
                val probs = readFloatArray(input)
                val temperature = input.readFloat()
                val continuousActive = input.readBoolean()
                Transition(obs, action, logProb, continuous, value, extrinsic, intrinsic,
                    done, nextObs, hidden, probs, temperature, continuousActive).also(::validatePendingTransition)
            }
            require(input.read() == -1) { "Unexpected trailing data in pending trajectory journal." }
            PendingPolicyBatch(baseTrainSteps, rows)
        }
    }

    private fun validatePendingTransition(transition: Transition) {
        require(transition.actionIndex in 0 until ActionType.COUNT) { "Invalid pending policy action index." }
        require(
            transition.logProb.isFinite() &&
                transition.value.isFinite() &&
                transition.extrinsicReward.isFinite() &&
                transition.intrinsicReward.isFinite() &&
                transition.policyTemperature.isFinite()
        ) { "Pending policy transition contains a non-finite scalar." }
        require(transition.policyTemperature > 0f) { "Pending policy temperature must be positive." }
        require(transition.behaviorProbs.size == ActionType.COUNT) {
            "Pending policy behavior distribution does not match the current action space."
        }
        require(transition.behaviorProbs.all { it.isFinite() && it >= 0f }) {
            "Pending policy behavior distribution contains an invalid probability."
        }
        val probabilityMass = transition.behaviorProbs.sum()
        require(probabilityMass.isFinite() && probabilityMass > 0f) {
            "Pending policy behavior distribution must have positive finite probability mass."
        }
    }

    private fun pendingTransitionsFile(gameId: String): File =
        File(gameDir(gameId), "pending_policy_batch.bin")

    private fun writeFloatArray(out: java.io.DataOutputStream, values: FloatArray) {
        require(values.size <= 100_000 && values.all { it.isFinite() })
        out.writeInt(values.size)
        values.forEach(out::writeFloat)
    }

    private fun readFloatArray(input: java.io.DataInputStream): FloatArray {
        val size = input.readInt()
        require(size in 0..100_000)
        return FloatArray(size) {
            input.readFloat().also { value -> require(value.isFinite()) }
        }
    }

    private fun atomicWriteBytes(file: File, content: ByteArray) {
        val parent = file.absoluteFile.parentFile ?: error("Memory file must have a parent directory")
        check(parent.exists() || parent.mkdirs())
        val tmp = Files.createTempFile(parent.toPath(), "${file.name}.", ".tmp")
        try {
            FileOutputStream(tmp.toFile()).use { stream ->
                stream.write(content)
                stream.flush()
                stream.fd.sync()
            }
            try {
                Files.move(tmp, file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp, file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            runCatching {
                java.nio.channels.FileChannel.open(parent.toPath(), StandardOpenOption.READ).use { it.force(true) }
            }
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    /** Crash-recovery journal for the currently accumulating real-game episode. */
    private fun encodeSessionField(value: String): String =
        "b64:" + Base64.getUrlEncoder().withoutPadding()
            .encodeToString(value.toByteArray(Charsets.UTF_8))

    /** Accepts pre-encoding journal fields for backward compatibility. */
    private fun decodeSessionField(value: String): String =
        if (value.startsWith("b64:")) {
            decodeBase64UrlUtf8(value.removePrefix("b64:"))
        } else value

    @Synchronized
    fun saveActiveSession(snapshot: ActiveGameSessionSnapshot?) {
        if (snapshot == null || snapshot.pendingSteps <= 0) {
            atomicWriteText(activeSessionFile, "")
            return
        }
        require(snapshot.gameId.isNotBlank())
        require(snapshot.pendingExtrinsicReward.isFinite() && snapshot.pendingIntrinsicReward.isFinite())
        require(snapshot.pendingSteps > 0 && snapshot.pendingStuckEvents >= 0)
        atomicWriteText(
            activeSessionFile,
            listOf(
                "v2",
                encodeSessionField(snapshot.gameId),
                snapshot.pendingExtrinsicReward.toString(),
                snapshot.pendingIntrinsicReward.toString(),
                snapshot.pendingSteps.toString(),
                snapshot.pendingStuckEvents.toString(),
                snapshot.savedAtMs.toString(),
                encodeSessionField(snapshot.sessionId)
            ).joinToString("\t") + "\n"
        )
    }

    @Synchronized
    fun loadActiveSession(): ActiveGameSessionSnapshot? {
        if (!activeSessionFile.exists()) return null
        val fields = activeSessionFile.readText().trim().split('\t')
        val version2 = fields.firstOrNull() == "v2"
        val offset = if (version2) 1 else 0
        if (fields.size - offset !in 6..7 || fields[offset].isBlank()) return null
        return runCatching {
            val gameId = if (version2) decodeSessionField(fields[offset]) else fields[offset]
            val ext = fields[offset + 1].toDouble()
            val intr = fields[offset + 2].toDouble()
            val steps = fields[offset + 3].toInt()
            val stuck = fields[offset + 4].toInt()
            val savedAt = fields[offset + 5].toLong()
            if (gameId.isBlank() || !ext.isFinite() || !intr.isFinite() || steps <= 0 || stuck < 0) return@runCatching null
            val sessionId = fields.getOrNull(offset + 6)?.takeIf { it.isNotBlank() }?.let {
                if (version2) decodeSessionField(it) else it
            } ?: java.util.UUID.randomUUID().toString()
            ActiveGameSessionSnapshot(gameId, ext, intr, steps, stuck, savedAt, sessionId)
        }.getOrNull()
    }

    private fun parseSharedSkillRow(line: String): SharedSkillDescriptor? {
        val p = line.split('\t')
        val legacySchema = p.size == 5
        val versionedSchema = p.size == 6 && p[5] == "shared-skill-ids-base64url-v1"
        if (!legacySchema && !versionedSchema) return null
        return runCatching {
            val skillId = if (versionedSchema) decodeBase64UrlUtf8(p[0]) else p[0]
            val sourceGameId = if (versionedSchema) decodeBase64UrlUtf8(p[2]) else p[2]
            SharedSkillDescriptor(skillId, p[1], sourceGameId, p[3].toDouble(), p[4].toLong())
        }.getOrNull()
    }

    @Synchronized
    fun saveSharedSkill(skill: SharedSkillDescriptor) {
        val existingLines = if (skillsFile.exists()) skillsFile.readLines() else emptyList()
        val current = existingLines.mapNotNull(::parseSharedSkillRow)
            .associateBy { it.skillId }.toMutableMap()
        current[skill.skillId] = skill
        // Preserve unknown or malformed rows verbatim; a newer writer may understand them.
        val opaqueLines = existingLines.filter { parseSharedSkillRow(it) == null }
        val encodedLines = current.values.map { s ->
            val safeScore = if (s.successScore.isFinite()) s.successScore else 0.0
            val encodedSkillId = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(s.skillId.toByteArray(Charsets.UTF_8))
            val encodedSourceGameId = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(s.sourceGameId.toByteArray(Charsets.UTF_8))
            "${encodedSkillId}\t${sanitizeField(s.nameAr)}\t${encodedSourceGameId}\t${"%.4f".format(Locale.US, safeScore)}\t${s.updatedAtMs}\tshared-skill-ids-base64url-v1"
        }
        val content = (opaqueLines + encodedLines).joinToString("\n", postfix = "\n")
        atomicWriteText(skillsFile, content)
    }

    @Synchronized
    fun loadSharedSkills(): List<SharedSkillDescriptor> {
        if (!skillsFile.exists()) return emptyList()
        return skillsFile.readLines().mapNotNull(::parseSharedSkillRow)
    }

    @Synchronized
    fun recordCreatedProject(name: String, language: String, path: String, apkStatus: String) {
        projectsLog.appendText("${System.currentTimeMillis()}\t${sanitizeField(name)}\t${sanitizeField(language)}\t${sanitizeField(path)}\t${sanitizeField(apkStatus)}\n")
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
                val nx = if (b.normX.isFinite()) b.normX.coerceIn(0.02f, 0.98f) else 0.5f
                val ny = if (b.normY.isFinite()) b.normY.coerceIn(0.02f, 0.98f) else 0.5f
                val dx = if (b.swipeDx.isFinite()) b.swipeDx.coerceIn(-0.4f, 0.4f) else 0f
                val dy = if (b.swipeDy.isFinite()) b.swipeDy.coerceIn(-0.4f, 0.4f) else 0f
                val eff = if (b.observedEffectScore.isFinite()) b.observedEffectScore.coerceAtLeast(0f) else 0f
                appendLine(
                    String.format(
                        Locale.US,
                        "%s\t%.5f\t%.5f\t%.5f\t%.5f\t%d\t%.6f\t%d",
                        b.action.name, nx, ny, dx, dy, b.holdMs.coerceIn(40L, 1200L), eff, b.trials.coerceAtLeast(0)
                    )
                )
            }
        }
        atomicWriteText(file, content)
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
            if (p.size != 8) return@forEach
            val action = runCatching { ActionType.valueOf(p[0]) }.getOrNull() ?: return@forEach
            val b = runCatching {
                val nx = p[1].toFloat()
                val ny = p[2].toFloat()
                val dx = p[3].toFloat()
                val dy = p[4].toFloat()
                val eff = p[6].toFloat()
                if (!nx.isFinite() || !ny.isFinite() || !dx.isFinite() || !dy.isFinite() || !eff.isFinite()) {
                    return@runCatching null
                }
                com.amgai.gamecore.ControlBinding(
                    action = action,
                    normX = nx.coerceIn(0.02f, 0.98f),
                    normY = ny.coerceIn(0.02f, 0.98f),
                    swipeDx = dx.coerceIn(-0.4f, 0.4f),
                    swipeDy = dy.coerceIn(-0.4f, 0.4f),
                    holdMs = p[5].toLong().coerceIn(40L, 1200L),
                    observedEffectScore = eff.coerceAtLeast(0f),
                    trials = p[7].toInt().coerceAtLeast(0)
                )
            }.getOrNull() ?: return@forEach
            out[action] = b
        }
        return out
    }

    /**
     * Persists explored visual state signatures per game so exploration knowledge survives restarts.
     */
    @Synchronized
    fun saveDiscoveredStates(gameId: String, signatures: Collection<Long>) {
        val file = File(gameDir(gameId), "discovered_states.txt")
        atomicWriteText(file, signatures.toList().distinct().joinToString("\n"))
    }

    @Synchronized
    fun loadDiscoveredStates(gameId: String): List<Long> {
        val file = File(gameDir(gameId), "discovered_states.txt")
        if (!file.exists()) return emptyList()
        return file.readLines().mapNotNull { it.trim().toLongOrNull() }
    }

    @Synchronized
    fun listKnownGames(): List<String> =
        gamesDir.listFiles()?.filter { it.isDirectory }?.map { directory ->
            val profile = readCompleteProfileProperties(File(directory, "profile.properties"))
                ?: readCompleteProfileProperties(File(directory, profileBackupName))
            val storedGameId = profile?.let(::decodeProfileGameId)
            if (storedGameId != null && gameFolderName(storedGameId) == directory.name) {
                storedGameId
            } else {
                // Preserve visibility of legacy or not-yet-profiled directories.
                directory.name
            }
        }?.distinct()?.sorted() ?: emptyList()

    @Synchronized
    fun summaryCount(): Map<LearningEventType, Int> =
        readRecentAudit(Int.MAX_VALUE)
            .groupingBy { it.type }
            .eachCount()
}

package com.amgai.evolution

import com.amgai.aicore.ActionType
import com.amgai.aicore.AmgaiNetwork
import com.amgai.aicore.CheckpointIO
import com.amgai.aicore.LearningAuditRecord
import com.amgai.aicore.LearningEventType
import com.amgai.aicore.Transition
import com.amgai.gamecore.GameEnvironment
import com.amgai.gamecore.SceneAnalyzer
import java.io.File
import java.util.Locale
import kotlin.random.Random
import kotlin.math.tanh

data class EvalMetrics(
    val gameId: String,
    val meanReward: Double,
    val meanExploration: Float,
    val totalEnemies: Int,
    val totalItems: Int,
    val totalPuzzles: Int,
    val totalStuck: Int,
    val fitness: Double
)

data class EvolutionGenerationResult(
    val generation: Int,
    val baselineFitness: Double,
    val candidateFitness: Double,
    val promoted: Boolean,
    val rolledBack: Boolean,
    val mutationStd: Float,
    val mutationL2Delta: Double,
    val weaknessDetected: String,
    val proposedBlueprint: String,
    val checkpointPath: String?,
    val note: String
)

/**
 * Autonomous Evolution System:
 *  - Evaluates current baseline performance periodically across games in an isolated sandbox.
 *  - Detects weak skills and recurring error patterns (low exploration, frequent stuck, weak combat).
 *  - Clones the active network safely, mutates/fine-tunes candidate weights + curiosity parameters.
 *  - Compares candidate vs baseline deterministically on multi-seed suites.
 *  - Promotes winner and saves versioned checkpoint, OR automatically rolls back on regression.
 *  - Proposes new modular skill blueprints without waiting for repeated user commands.
 */
class AutonomousEvolutionSystem(
    private val memoryStore: ExperienceMemoryStore,
    private val checkpointsDir: File
) {
    private val evoLog = File(checkpointsDir.apply { mkdirs() }, "evolution_log.tsv")
    private val history = mutableListOf<EvolutionGenerationResult>()
    private var generationCounter = restoreState()

    // Small per-game/action windows turn live curiosity and observed transitions into
    // persistent behavioral adaptation without a fixed task score or candidate gate.
    private data class LiveActionWindow(var samples: Int = 0, var signalSum: Double = 0.0)
    private val liveActionWindows = mutableMapOf<Pair<String, ActionType>, LiveActionWindow>()

    /**
     * Learns from real gameplay outcomes. This changes only the game's behavioral prior;
     * online network training remains owned by RealGameController under networkLock.
     * The signal is relative curiosity/novelty and observed state change, not task completion.
     */
    @Synchronized
    fun observeRealGameplay(
        gameId: String,
        action: ActionType,
        intrinsicReward: Float,
        noveltyScore: Float,
        stateChanged: Boolean,
        sceneEventSignal: Float = 0f
    ): Float {
        if (!intrinsicReward.isFinite() || !noveltyScore.isFinite() ||
            !sceneEventSignal.isFinite()
        ) return 0f
        val key = gameId to action
        val window = liveActionWindows.getOrPut(key) {
            val prior = memoryStore.actionOutcomePriorSignal(gameId, action.name)
            if (prior == null) LiveActionWindow()
            else LiveActionWindow(samples = 2, signalSum = prior.toDouble() * 2.0)
        }
        // Two bounded pseudo-observations seed each window from persisted history;
        // fresh gameplay still supplies the remaining evidence before adaptation.
        // A scene transition is weak action-linked evidence, not proof of task success.
        // Keep its influence small and bounded so visual misclassification cannot dominate.
        val signal = intrinsicReward.toDouble() +
            noveltyScore.coerceIn(0f, 1f).toDouble() * 0.5 +
            sceneEventSignal.coerceIn(-0.10f, 0.15f).toDouble() +
            if (stateChanged) 0.15 else -0.10
        window.samples++
        window.signalSum += signal
        if (window.samples < 8) return 0f

        val averageSignal = window.signalSum / window.samples
        val delta = (tanh(averageSignal) * 0.008).toFloat().coerceIn(-0.008f, 0.008f)
        liveActionWindows.remove(key)
        if (kotlin.math.abs(delta) < 0.001f) return 0f
        memoryStore.adaptPolicyBias(
            gameId = gameId,
            action = action,
            delta = delta,
            reason = "live_curiosity_novelty_adaptation"
        )
        return delta
    }

    private fun restoreState(): Int {
        var maxGen = 0
        if (evoLog.exists()) {
            evoLog.readLines().drop(1).forEach { line ->
                val p = line.split('\t')
                val g = p.firstOrNull()?.toIntOrNull() ?: 0
                if (g > maxGen) maxGen = g
                if (p.size >= 9) {
                    runCatching {
                        val ckptFile = File(checkpointsDir, "amgai_gen_${g}.bin")
                        history.add(
                            EvolutionGenerationResult(
                                generation = g,
                                baselineFitness = p[1].toDouble(),
                                candidateFitness = p[2].toDouble(),
                                promoted = p[3].toBoolean(),
                                rolledBack = p[4].toBoolean(),
                                mutationStd = p[5].toFloat(),
                                mutationL2Delta = p[6].toDouble(),
                                weaknessDetected = p[7],
                                proposedBlueprint = "",
                                checkpointPath = ckptFile.takeIf { it.exists() }?.absolutePath,
                                note = p[8]
                            )
                        )
                    }
                }
            }
        }
        checkpointsDir.listFiles()?.forEach { f ->
            val match = Regex("""amgai_gen_(\d+)\.bin""").matchEntire(f.name)
            val g = match?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
            if (g > maxGen) maxGen = g
        }
        return maxGen
    }

    fun currentGeneration(): Int = generationCounter

    fun listCheckpoints(): List<File> =
        checkpointsDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".bin") }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()

    fun rollbackToCheckpoint(activeNetwork: AmgaiNetwork, checkpointFile: File): Boolean {
        return runCatching {
            val loaded = CheckpointIO.load(checkpointFile)
            activeNetwork.restoreFrom(loaded)
            memoryStore.recordAudit(
                LearningAuditRecord(
                    timestampMs = System.currentTimeMillis(),
                    type = LearningEventType.EXPERIENCE_STORAGE,
                    gameId = "evolution_suite",
                    step = generationCounter.toLong(),
                    weightL2Delta = 0.0,
                    loss = activeNetwork.lastLoss,
                    reward = 0.0,
                    note = "manual_rollback:${checkpointFile.name}"
                )
            )
            true
        }.getOrDefault(false)
    }

    fun history(): List<EvolutionGenerationResult> = history.toList()

    fun runEpisode(
        network: AmgaiNetwork,
        env: GameEnvironment,
        seed: Long,
        train: Boolean,
        curiosityScale: Float = 0.25f,
        deterministic: Boolean = false,
        actionRng: Random = Random(seed),
        actionBias: FloatArray? = null,
        maxStepsOverride: Int? = null
    ): Triple<EvalMetrics, EpisodeRecord, Double> {
        val analyzer = SceneAnalyzer(network.config)
        var stepOut = env.reset(seed)
        var hidden = network.newHiddenState()
        val trajectory = mutableListOf<Transition>()
        var extSum = 0.0
        var intSum = 0.0
        var steps = 0
        val cap = maxStepsOverride ?: 160
        require(cap > 0) { "Episode step limit must be positive." }
        require(curiosityScale.isFinite() && curiosityScale >= 0f) {
            "Curiosity scale must be finite and non-negative."
        }

        while (!stepOut.done && steps < cap) {
            val analysis = analyzer.analyze(stepOut.frame, stepOut.telemetry)
            val act = network.act(
                obs = analysis.observation,
                hiddenIn = hidden,
                actionRng = actionRng,
                deterministic = deterministic,
                temperature = if (train) 1.0f else 0.7f,
                actionBias = actionBias
            )
            val nextStep = env.step(act.action, act.continuousAction)
            val nextAnalysis = analyzer.analyze(nextStep.frame, nextStep.telemetry)
            val intrinsic = network.computeIntrinsicReward(
                latent = act.latent,
                actionIndex = act.actionIndex,
                nextObs = nextAnalysis.observation,
                curiosityScale = curiosityScale
            )

            trajectory.add(
                Transition(
                    obs = analysis.observation,
                    actionIndex = act.actionIndex,
                    logProb = act.logProb,
                    continuousAction = act.continuousAction,
                    value = act.value,
                    extrinsicReward = nextStep.reward,
                    intrinsicReward = intrinsic,
                    done = nextStep.done,
                    nextObs = nextAnalysis.observation,
                    hiddenIn = hidden,
                    behaviorProbs = act.probs.copyOf(),
                    policyTemperature = act.temperature,
                    continuousControlActive = act.action in setOf(
                        ActionType.MOVE_NORTH, ActionType.MOVE_SOUTH,
                        ActionType.MOVE_WEST, ActionType.MOVE_EAST,
                        ActionType.CLIMB_VAULT, ActionType.EXPLORE_BURST,
                        ActionType.CAM_LEFT, ActionType.CAM_RIGHT,
                        ActionType.CAM_UP, ActionType.CAM_DOWN
                    )
                )
            )

            extSum += nextStep.reward
            intSum += intrinsic
            hidden = act.hiddenOut
            stepOut = nextStep
            steps++
        }

        var loss = 0.0
        var wDelta = 0.0
        val learningType = if (train && trajectory.isNotEmpty()) {
            // Preserve the complete episode's temporal credit assignment.
            // Splitting here would reset GAE and recurrent-gradient carry at every chunk boundary.
            val trainResult = network.trainOnTrajectory(trajectory)
            loss = trainResult.totalLoss
            wDelta = trainResult.weightL2Delta
            LearningEventType.WEIGHT_TRAINING
        } else {
            LearningEventType.EXPERIENCE_STORAGE
        }

        val info = env.currentMetrics()
        val fitness = extSum + info.explorationCoverage * 10.0 + info.enemiesDefeated * 3.0 +
            info.itemsCollected * 2.5 + info.puzzlesSolved * 4.0 - info.stuckEvents * 0.2
        val eval = EvalMetrics(
            gameId = env.gameId,
            meanReward = extSum,
            meanExploration = info.explorationCoverage,
            totalEnemies = info.enemiesDefeated,
            totalItems = info.itemsCollected,
            totalPuzzles = info.puzzlesSolved,
            totalStuck = info.stuckEvents,
            fitness = fitness
        )
        val epRec = EpisodeRecord(
            timestampMs = System.currentTimeMillis(),
            gameId = env.gameId,
            episodeIndex = memoryStore.loadOrCreateProfile(env.gameId).episodesPlayed + 1,
            totalReward = extSum + intSum,
            extrinsicReward = extSum,
            intrinsicReward = intSum,
            explorationCoverage = info.explorationCoverage,
            enemiesDefeated = info.enemiesDefeated,
            itemsCollected = info.itemsCollected,
            puzzlesSolved = info.puzzlesSolved,
            stuckEvents = info.stuckEvents,
            steps = steps,
            loss = loss,
            weightDelta = wDelta,
            learningType = learningType
        )
        return Triple(eval, epRec, wDelta)
    }

    fun evaluateSuite(
        network: AmgaiNetwork,
        envFactories: List<() -> GameEnvironment>,
        seeds: List<Long> = listOf(101L, 202L, 303L),
        actionBiasOverrides: Map<String, FloatArray>? = null
    ): List<EvalMetrics> {
        require(envFactories.isNotEmpty()) { "At least one game environment is required." }
        require(seeds.isNotEmpty()) { "At least one evaluation seed is required." }
        val results = mutableListOf<EvalMetrics>()
        for (factory in envFactories) {
            var rSum = 0.0
            var exSum = 0f
            var enSum = 0
            var itSum = 0
            var pzSum = 0
            var stSum = 0
            var fitSum = 0.0
            var gameId = ""
            for (s in seeds) {
                val env = factory()
                gameId = env.gameId
                val bias = actionBiasOverrides?.get(gameId) ?: memoryStore.loadOrCreateProfile(gameId).actionBias
                val (m, _, _) = runEpisode(
                    network = network,
                    env = env,
                    seed = s,
                    train = false,
                    deterministic = false,
                    actionRng = Random(s + 17L),
                    actionBias = bias
                )
                rSum += m.meanReward
                exSum += m.meanExploration
                enSum += m.totalEnemies
                itSum += m.totalItems
                pzSum += m.totalPuzzles
                stSum += m.totalStuck
                fitSum += m.fitness
            }
            val n = seeds.size.coerceAtLeast(1)
            results.add(
                EvalMetrics(
                    gameId = gameId,
                    meanReward = rSum / n,
                    meanExploration = exSum / n,
                    totalEnemies = enSum,
                    totalItems = itSum,
                    totalPuzzles = pzSum,
                    totalStuck = stSum,
                    fitness = fitSum / n
                )
            )
        }
        return results
    }

    fun diagnoseWeakness(evals: List<EvalMetrics>): Pair<String, String> {
        val avgExplore = evals.map { it.meanExploration }.average()
        val totalStuck = evals.sumOf { it.totalStuck }
        val totalEnemies = evals.sumOf { it.totalEnemies }
        val totalPuzzles = evals.sumOf { it.totalPuzzles }
        return when {
            totalStuck > 35 ->
                "تكرر الاصطدام بالعوائق ($totalStuck حالة)" to
                    "وحدة اقتراح مسارات بديلة (ObstacleEscapePlanner): تقوية أفعال القفز/التسلق والانعطاف عند ثبات المشهد"
            avgExplore < 0.35 ->
                "تغطية استكشاف منخفضة (${(avgExplore * 100).toInt()}%)" to
                    "وحدة تعزيز الفضول المكاني (FrontierCuriosityModule): زيادة وزن الاستكشاف الحر نحو الخلايا غير المكتشفة"
            totalPuzzles == 0 ->
                "عدم حل ألغاز في دورة التقييم" to
                    "وحدة تفاعل بيئي (PuzzleInteractionSkill): ربط الأشياء الزرقاء/الصفراء بزيادة أولوية INTERACT"
            totalEnemies == 0 ->
                "كفاءة قتالية ضعيفة" to
                    "وحدة قتال وتفادي (CombatTimingModule): تحسين توقيت ATTACK_SKILL وDODGE_DASH عند اقتراب الأعداء"
            else ->
                "أداء متوازن — تحسين دقيق لسرعة الإنجاز" to
                    "وحدة ضغط السياسة ونقل المهارات (CrossGameDistiller): توحيد مهارات الحركة بين الألعاب"
        }
    }

    /**
     * Runs one full safe evolution generation:
     * backup baseline -> clone candidate -> mutate + isolated fine-tune -> paired multi-game comparison
     * -> promote only on real improvement with no catastrophic per-game regression, else strict rollback.
     */
    fun evolveOneGeneration(
        activeNetwork: AmgaiNetwork,
        envFactories: List<() -> GameEnvironment>,
        mutationStd: Float = 0.03f,
        evalSeeds: List<Long> = listOf(101L, 202L, 303L),
        rng: Random = Random(System.currentTimeMillis()),
        allowCandidateTraining: Boolean = true,
        maxPerGameRegression: Double = 15.0
    ): EvolutionGenerationResult {
        require(envFactories.isNotEmpty()) { "At least one game environment is required for evolution." }
        require(evalSeeds.isNotEmpty()) { "At least one evaluation seed is required for evolution." }
        require(mutationStd.isFinite() && mutationStd >= 0f) {
            "Mutation standard deviation must be finite and non-negative."
        }
        require(maxPerGameRegression.isFinite() && maxPerGameRegression >= 0.0) {
            "Maximum per-game regression must be finite and non-negative."
        }
        generationCounter++
        val backupSnap = activeNetwork.deepCopy("backup-pre-gen-$generationCounter")
        val baselineBestFile = File(checkpointsDir, "amgai_baseline_best.bin")
        if (!baselineBestFile.exists()) {
            runCatching { CheckpointIO.save(backupSnap, baselineBestFile) }
        }

        // Snapshot per-game actionBias so baseline & candidate are compared under identical policy priors
        val biasSnapshot = mutableMapOf<String, FloatArray>()
        for (factory in envFactories) {
            val gid = factory().gameId
            biasSnapshot[gid] = memoryStore.loadOrCreateProfile(gid).actionBias.copyOf()
        }

        val baseEvals = evaluateSuite(activeNetwork, envFactories, evalSeeds, biasSnapshot)
        val baseFitness = baseEvals.map { it.fitness }.average()
        val (weakness, blueprint) = diagnoseWeakness(baseEvals)

        // Create isolated candidate clone
        val candidate = activeNetwork.deepCopy("gen-$generationCounter-cand")
        val mutationDelta = candidate.mutateWeights(mutationStd, rng)

        // Buffer candidate training episodes locally so rejected candidates never pollute active memoryStore
        val candidateEpisodes = mutableListOf<Pair<EpisodeRecord, List<Pair<Int, Int>>>>()
        if (allowCandidateTraining) {
            for (factory in envFactories) {
                val env = factory()
                val (_, ep, _) = runEpisode(
                    network = candidate,
                    env = env,
                    seed = rng.nextLong(1, 10_000),
                    train = true,
                    curiosityScale = 0.30f,
                    actionRng = Random(rng.nextLong()),
                    actionBias = biasSnapshot[env.gameId]
                )
                candidateEpisodes.add(ep to env.discoveredCells())
            }
        }

        val candEvals = evaluateSuite(candidate, envFactories, evalSeeds, biasSnapshot)
        val candFitness = candEvals.map { it.fitness }.average()

        // Guard against promoting a candidate that boosts mean score by sacrificing one game catastrophically
        val baseByGame = baseEvals.associateBy { it.gameId }
        val regressedGame = candEvals.firstOrNull { cand ->
            val base = baseByGame[cand.gameId] ?: return@firstOrNull false
            cand.fitness < base.fitness - maxPerGameRegression
        }

        val baselineWeights = backupSnap.snapshotWeights()
        val improvedMean = candFitness.isFinite() && baseFitness.isFinite() && candFitness > baseFitness + 1e-4
        val promoted = improvedMean && regressedGame == null
        val rolledBack = !promoted
        val totalWeightDelta = if (promoted) candidate.totalDistanceTo(baselineWeights) else 0.0
        var savedPath: String? = null

        val note: String
        if (promoted) {
            candidate.generationTag = "gen-$generationCounter-promoted"
            val ckpt = File(checkpointsDir, "amgai_gen_${generationCounter}.bin")
            try {
                // Make both durable checkpoint copies before replacing the live model.
                // A disk failure must never leave an uncheckpointed candidate active.
                CheckpointIO.save(candidate, ckpt)
                CheckpointIO.save(candidate, baselineBestFile)
            } catch (saveError: Throwable) {
                ckpt.delete()
                activeNetwork.restoreFrom(backupSnap)
                throw saveError
            }
            activeNetwork.restoreFrom(candidate)
            savedPath = ckpt.absolutePath

            // Commit candidate training episodes into long-term memory only after promotion is verified
            candidateEpisodes.forEach { (ep, cells) ->
                memoryStore.recordEpisode(ep, cells)
            }
            memoryStore.saveSharedSkill(
                SharedSkillDescriptor(
                    skillId = "evo_gen_$generationCounter",
                    nameAr = blueprint.substringBefore(':'),
                    sourceGameId = "multi_game_suite",
                    successScore = candFitness,
                    updatedAtMs = System.currentTimeMillis()
                )
            )
            // Also nudge weak-skill bias cleanly as audited POLICY_ADAPTATION
            val biasAction = when {
                weakness.contains("عوائق") -> ActionType.JUMP
                weakness.contains("استكشاف") -> ActionType.EXPLORE_BURST
                weakness.contains("ألغاز") -> ActionType.INTERACT
                weakness.contains("قتال") -> ActionType.ATTACK_SKILL
                else -> ActionType.EXPLORE_BURST
            }
            for (e in baseEvals) {
                memoryStore.adaptPolicyBias(e.gameId, biasAction, 0.06f, weakness)
            }
            note = "تم قبول النسخة المحسّنة وتحديث الأوزان (${"%.2f".format(Locale.US, baseFitness)} → ${"%.2f".format(Locale.US, candFitness)})"
        } else {
            // Strict rollback to untouched backup baseline (do not pollute memoryStore with discarded episodes)
            activeNetwork.restoreFrom(backupSnap)
            note = if (regressedGame != null && improvedMean) {
                val baseScore = baseByGame[regressedGame.gameId]?.fitness ?: 0.0
                "تراجع تلقائي لمنع تدهور لعبة ${regressedGame.gameId} (${"%.2f".format(Locale.US, baseScore)} → ${"%.2f".format(Locale.US, regressedGame.fitness)})"
            } else {
                "تراجع تلقائي: حافظنا على النسخة السابقة الأفضل (${"%.2f".format(Locale.US, baseFitness)} ≥ ${"%.2f".format(Locale.US, candFitness)})"
            }
        }

        memoryStore.recordAudit(
            LearningAuditRecord(
                timestampMs = System.currentTimeMillis(),
                type = if (promoted) LearningEventType.WEIGHT_TRAINING else LearningEventType.EXPERIENCE_STORAGE,
                gameId = "evolution_suite",
                step = generationCounter.toLong(),
                weightL2Delta = totalWeightDelta,
                loss = activeNetwork.lastLoss,
                reward = if (promoted) candFitness else baseFitness,
                note = note
            )
        )

        val result = EvolutionGenerationResult(
            generation = generationCounter,
            baselineFitness = baseFitness,
            candidateFitness = candFitness,
            promoted = promoted,
            rolledBack = rolledBack,
            mutationStd = mutationStd,
            mutationL2Delta = if (promoted) totalWeightDelta else mutationDelta,
            weaknessDetected = weakness,
            proposedBlueprint = blueprint,
            checkpointPath = savedPath,
            note = note
        )
        history.add(result)
        logGeneration(result)
        return result
    }

    private fun logGeneration(res: EvolutionGenerationResult) {
        if (!evoLog.exists()) {
            evoLog.writeText("gen\tbaseFitness\tcandFitness\tpromoted\trolledBack\tmutStd\tmutDelta\tweakness\tnote\n")
        }
        val cleanWeak = res.weaknessDetected.replace('\t', ' ').replace('\n', ' ')
        val cleanNote = res.note.replace('\t', ' ').replace('\n', ' ')
        evoLog.appendText(
            String.format(
                Locale.US,
                "%d\t%.4f\t%.4f\t%s\t%s\t%.4f\t%.5f\t%s\t%s\n",
                res.generation, res.baselineFitness, res.candidateFitness,
                res.promoted, res.rolledBack, res.mutationStd, res.mutationL2Delta,
                cleanWeak, cleanNote
            )
        )
    }
}

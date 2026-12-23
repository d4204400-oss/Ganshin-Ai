package com.amgai.evolution

import com.amgai.aicore.AmgaiNetwork
import com.amgai.aicore.CheckpointIO
import com.amgai.aicore.ModelEngineRegistry
import com.amgai.gamecore.OpenWorldArenaSim
import com.amgai.gamecore.PlatformPuzzleSim
import com.amgai.gamecore.TacticalArenaSim
import java.io.File
import java.util.Locale
import kotlin.random.Random

/**
 * Real from-scratch multi-game training, transfer learning verification,
 * and Autonomous Evolution runner. Generates the bundled starter checkpoint
 * and factual Markdown/TSV training reports.
 */
fun main(args: Array<String>) {
    val repoRoot = File(args.getOrElse(0) { "." }).absoluteFile
    val assetModelFile = File(repoRoot, "app/src/main/assets/models/amgai_v1_base.bin")
    val reportDir = File(repoRoot, "docs/reports").apply { mkdirs() }
    val memoryDir = File(reportDir, "training_memory").apply { mkdirs() }
    val checkpointsDir = File(reportDir, "checkpoints").apply { mkdirs() }

    val memory = ExperienceMemoryStore(memoryDir)
    val evo = AutonomousEvolutionSystem(memory, checkpointsDir)

    val net = ModelEngineRegistry.acquireCoreNetwork {
        AmgaiNetwork(seed = 20261223L)
    }
    val initialSnapshot = net.snapshotWeights()
    val paramCount = net.parameterCount()
    println("=== AMGAI From-Scratch Training Runner ===")
    println("Architecture: ${net.config.version} | Parameters: $paramCount")

    val envFactories = listOf(
        { OpenWorldArenaSim(maxSteps = 120) },
        { PlatformPuzzleSim(maxSteps = 120) },
        { TacticalArenaSim(maxSteps = 120) }
    )

    // 1) Baseline evaluation (untrained random weights)
    val initialEval = evo.evaluateSuite(net, envFactories, seeds = listOf(11L, 22L, 33L))
    val initialAvgFitness = initialEval.map { it.fitness }.average()
    println("Baseline (random init) avg fitness: ${"%.3f".format(Locale.US, initialAvgFitness)}")

    // 2) Real multi-game training from scratch via BPTT + Adam + Curiosity
    val trainingLog = StringBuilder()
    trainingLog.appendLine("round\tgameId\treward\texplore\tloss\twDelta\ttotalTrainSteps")
    val rng = Random(42L)
    val rounds = 20
    for (round in 1..rounds) {
        for (factory in envFactories) {
            val env = factory()
            val (eval, ep, wDelta) = evo.runEpisode(
                network = net,
                env = env,
                seed = rng.nextLong(1, 50_000),
                train = true,
                curiosityScale = 0.28f,
                actionRng = Random(rng.nextLong())
            )
            memory.recordEpisode(ep, env.discoveredCells())
            trainingLog.appendLine(
                String.format(
                    Locale.US,
                    "%d\t%s\t%.4f\t%.4f\t%.5f\t%.6f\t%d",
                    round, env.gameId, eval.meanReward, eval.meanExploration, ep.loss, wDelta, net.totalTrainSteps
                )
            )
        }
    }

    val trainedEval = evo.evaluateSuite(net, envFactories, seeds = listOf(11L, 22L, 33L))
    val trainedAvgFitness = trainedEval.map { it.fitness }.average()
    val totalWeightMoved = net.totalDistanceTo(initialSnapshot)
    println("Post-training avg fitness: ${"%.3f".format(Locale.US, trainedAvgFitness)} | Weight L2 delta from init: ${"%.4f".format(Locale.US, totalWeightMoved)}")

    // 3) Run 4 generations of Autonomous Evolution (candidate vs baseline + keep-best/rollback)
    val evoResults = mutableListOf<EvolutionGenerationResult>()
    repeat(4) {
        val g = evo.evolveOneGeneration(
            activeNetwork = net,
            envFactories = envFactories,
            mutationStd = 0.025f,
            evalSeeds = listOf(11L, 22L, 33L),
            rng = Random(1000L + it)
        )
        evoResults.add(g)
        println("Evo Gen ${g.generation}: base=${"%.2f".format(Locale.US, g.baselineFitness)} cand=${"%.2f".format(Locale.US, g.candidateFitness)} promoted=${g.promoted} rolledBack=${g.rolledBack}")
    }

    // 4) Transfer learning check: fresh network vs encoder-transferred network on PlatformPuzzleSim
    val scratchNet = AmgaiNetwork(seed = 999L)
    val transferredNet = AmgaiNetwork(seed = 999L)
    transferredNet.transferEncoderFrom(net)
    val scratchEval = evo.evaluateSuite(scratchNet, listOf { PlatformPuzzleSim(maxSteps = 120) }, seeds = listOf(71L, 72L, 73L)).first()
    val transferEval = evo.evaluateSuite(transferredNet, listOf { PlatformPuzzleSim(maxSteps = 120) }, seeds = listOf(71L, 72L, 73L)).first()

    // 5) Save verified bundled checkpoint into Android assets
    net.generationTag = "amgai-v1.0-trained"
    val ckptSummary = CheckpointIO.save(net, assetModelFile)
    val verifiedReload = CheckpointIO.inspect(assetModelFile)

    File(reportDir, "training_metrics.tsv").writeText(trainingLog.toString())
    val reportMd = buildString {
        appendLine("# تقرير التدريب الفعلي والتطور التلقائي (AMGAI)")
        appendLine()
        appendLine("## 1. هوية النموذج الخاص")
        appendLine("- الإصدار: `${net.config.version}`")
        appendLine("- عدد المعاملات القابلة للتدريب: `$paramCount` (`float32` — مهيأة ومدرّبة من الصفر)")
        appendLine("- حجم ملف الأوزان المدمج (`app/src/main/assets/models/amgai_v1_base.bin`): `${verifiedReload.bytesWritten}` بايت")
        appendLine("- CRC32: `${verifiedReload.crc32Hex}`")
        appendLine("- الاعتماد على `Qwen3-VL` كنواة أساسية: **لا (0%)**")
        appendLine("- خطوات التحديث الفعلي للأوزان (Adam steps): `${net.optimizer.stepCount}`")
        appendLine("- مسافة تغيّر الأوزان L2 منذ التهيئة العشوائية: `${"%.5f".format(Locale.US, totalWeightMoved)}`")
        appendLine()
        appendLine("## 2. نتائج التقييم متعدد الألعاب (قبل التدريب مقابل بعده)")
        appendLine("| اللعبة | لياقة قبل التدريب | لياقة بعد التدريب | تغطية الاستكشاف بعد التدريب | الأعداء | العناصر | الألغاز |")
        appendLine("|---|---:|---:|---:|---:|---:|---:|")
        for (i in initialEval.indices) {
            val b = initialEval[i]
            val a = trainedEval[i]
            appendLine(
                "| `${a.gameId}` | ${"%.2f".format(Locale.US, b.fitness)} | ${"%.2f".format(Locale.US, a.fitness)} | ${(a.meanExploration * 100).toInt()}% | ${a.totalEnemies} | ${a.totalItems} | ${a.totalPuzzles} |"
            )
        }
        appendLine()
        appendLine("- متوسط اللياقة قبل التدريب: **${"%.3f".format(Locale.US, initialAvgFitness)}**")
        appendLine("- متوسط اللياقة بعد التدريب: **${"%.3f".format(Locale.US, trainedAvgFitness)}**")
        appendLine()
        appendLine("## 3. نتائج نظام التطور التلقائي (Autonomous Evolution)")
        appendLine("| الجيل | لياقة الأساس | لياقة المرشح | ترقية؟ | تراجع تلقائي؟ | نقطة الضعف المكتشفة |")
        appendLine("|---:|---:|---:|:---:|:---:|---|")
        for (g in evoResults) {
            appendLine(
                "| ${g.generation} | ${"%.2f".format(Locale.US, g.baselineFitness)} | ${"%.2f".format(Locale.US, g.candidateFitness)} | ${if (g.promoted) "نعم" else "لا"} | ${if (g.rolledBack) "نعم" else "لا"} | ${g.weaknessDetected} |"
            )
        }
        appendLine()
        appendLine("## 4. اختبار نقل المهارات (Transfer Learning)")
        appendLine("- نموذج جديد عشوائي على `sandbox_platform_puzzle`: لياقة `${"%.2f".format(Locale.US, scratchEval.fitness)}` | استكشاف `${(scratchEval.meanExploration * 100).toInt()}%`")
        appendLine("- نموذج بنفس التهيئة بعد نقل أوزان المُرمِّز البصري (Encoder): لياقة `${"%.2f".format(Locale.US, transferEval.fitness)}` | استكشاف `${(transferEval.meanExploration * 100).toInt()}%`")
        appendLine()
        appendLine("## 5. تدقيق أنواع التعلم المسجلة")
        memory.summaryCount().forEach { (k, v) ->
            appendLine("- `$k`: $v سجل")
        }
        appendLine()
        appendLine("## 6. حماية منع التحميل المزدوج (Singleton Engine Registry)")
        ModelEngineRegistry.snapshot().forEach { slot ->
            appendLine("- `${slot.engineId}`: state=`${slot.state}`, loads=`${slot.loadCount}`, duplicatesBlocked=`${slot.duplicateAttemptsBlocked}`")
        }
    }
    File(reportDir, "training_report.md").writeText(reportMd)
    println("Saved checkpoint: ${assetModelFile.absolutePath} (${ckptSummary.bytesWritten} bytes, CRC32=${ckptSummary.crc32Hex})")
    println("Saved report: ${File(reportDir, "training_report.md").absolutePath}")
}

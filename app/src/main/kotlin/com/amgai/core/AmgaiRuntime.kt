package com.amgai.core

import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.os.StatFs
import com.amgai.aicore.ActionType
import com.amgai.aicore.AmgaiNetwork
import com.amgai.aicore.CheckpointIO
import com.amgai.aicore.LearningEventType
import com.amgai.aicore.ModelEngineRegistry
import com.amgai.devengine.AutonomousDevEngine
import com.amgai.devengine.LocalApkBuilder
import com.amgai.evolution.AutonomousEvolutionSystem
import com.amgai.evolution.EpisodeRecord
import com.amgai.evolution.ExperienceMemoryStore
import com.amgai.gamecore.ControlBinding
import com.amgai.gamecore.ControlEffectTracker
import com.amgai.gamecore.FrameBuffer
import com.amgai.gamecore.GameEnvironment
import com.amgai.gamecore.GameModSandbox
import com.amgai.gamecore.GamePluginRegistry
import com.amgai.gamecore.GameProfilePlugin
import com.amgai.gamecore.OpenWorldArenaSim
import com.amgai.gamecore.PlatformPuzzleSim
import com.amgai.gamecore.RealGameActionDispatcher
import com.amgai.gamecore.RealGameController
import com.amgai.gamecore.RealGameFrameSource
import com.amgai.gamecore.SceneAnalyzer
import com.amgai.gamecore.TacticalArenaSim
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random

data class RobotStatus(
    val engineReady: Boolean = false,
    val isRunning: Boolean = false,
    val isRealGameMode: Boolean = false,
    val isLearning: Boolean = false,
    val isAnalyzingScene: Boolean = false,
    val isBuildingApk: Boolean = false,
    val hasProblem: Boolean = false,
    val problemMessage: String = "",
    val activeGameId: String = "sandbox_open_world",
    val activeGameName: String = "عالم مفتوح تجريبي",
    val detectedPackage: String = "",
    val lastActionAr: String = "جاهز",
    val lastReward: Double = 0.0,
    val explorationPct: Int = 0,
    val lastVisualDelta: Float = 0f,
    val realGesturesDispatched: Long = 0L,
    val realOnlineTrainBatches: Long = 0L,
    val lastLoss: Double = 0.0,
    val totalTrainSteps: Long = 0L,
    val weightGeneration: String = "unloaded",
    val realLoopHint: String = "جاهز لبدء اللعب"
)

/**
 * Central Android runtime hub connecting all core modules with lazy loading,
 * single-instance engine guard, automatic persistence, memory lifecycle handling,
 * AND the closed-loop real-game controller (MediaProjection -> SceneAnalyzer -> AmgaiNetwork -> AccessibilityService).
 */
object AmgaiRuntime {
    private lateinit var appContext: Context
    private val runtimeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var realGameJob: Job? = null

    lateinit var memoryStore: ExperienceMemoryStore
        private set
    lateinit var evolutionSystem: AutonomousEvolutionSystem
        private set
    lateinit var pluginRegistry: GamePluginRegistry
        private set
    lateinit var modSandbox: GameModSandbox
        private set
    lateinit var devEngine: AutonomousDevEngine
        private set
    lateinit var apkBuilder: LocalApkBuilder
        private set
    lateinit var sceneAnalyzer: SceneAnalyzer
        private set
    lateinit var controlTracker: ControlEffectTracker
        private set
    lateinit var realGameController: RealGameController
        private set

    val activeEnvironments = linkedMapOf<String, GameEnvironment>()
    private val listeners = CopyOnWriteArrayList<(RobotStatus) -> Unit>()

    @Volatile
    var status: RobotStatus = RobotStatus()
        private set

    @Volatile
    var lastFramePixels: IntArray? = null
    @Volatile
    var lastFrameWidth: Int = 96
    @Volatile
    var lastFrameHeight: Int = 64
    @Volatile
    var accessibilityConnected: Boolean = false
    @Volatile
    var screenCaptureActive: Boolean = false
    @Volatile
    var realGameTrainEnabled: Boolean = true
    @Volatile
    var lastModelLoadError: String? = null
    @Volatile
    var lastGeneratedApk: File? = null
    @Volatile
    var currentControlGameId: String = "sandbox_open_world"

    val checkpointsDir: File by lazy { File(appContext.filesDir, "checkpoints").apply { mkdirs() } }
    val activeModelFile: File by lazy { File(checkpointsDir, "amgai_active.bin") }
    val toolchainDir: File by lazy { File(appContext.filesDir, "toolchain").apply { mkdirs() } }
    val generatedApksDir: File by lazy { File(appContext.filesDir, "generated_apks").apply { mkdirs() } }

    fun init(context: Context) {
        if (::appContext.isInitialized) return
        appContext = context.applicationContext
        memoryStore = ExperienceMemoryStore(File(appContext.filesDir, "experience_memory"))
        evolutionSystem = AutonomousEvolutionSystem(memoryStore, checkpointsDir)
        pluginRegistry = GamePluginRegistry()
        modSandbox = GameModSandbox(pluginRegistry)
        devEngine = AutonomousDevEngine(
            workspaceDir = File(appContext.filesDir, "dev_workspace"),
            backupsDir = File(appContext.filesDir, "backups")
        )
        val nativeLibDir = appContext.applicationInfo.nativeLibraryDir?.let { File(it) }
        apkBuilder = LocalApkBuilder(
            customToolchainDir = toolchainDir,
            nativeLibraryDir = nativeLibDir
        )
        sceneAnalyzer = SceneAnalyzer()
        controlTracker = ControlEffectTracker(
            loadOrDefaultBindings("sandbox_open_world")
        )
        realGameController = RealGameController(
            sceneAnalyzer = sceneAnalyzer,
            controlTracker = controlTracker,
            batchTrainSize = 16
        )

        activeEnvironments["sandbox_open_world"] = OpenWorldArenaSim()
        activeEnvironments["sandbox_platform_puzzle"] = PlatformPuzzleSim()
        activeEnvironments["sandbox_tactical_arena"] = TacticalArenaSim()

        // Ensure bundled starter weights are loaded ONCE via singleton guard
        ensureCoreNetworkLoaded()
    }

    private fun loadOrDefaultBindings(gameId: String): Map<ActionType, ControlBinding> {
        val persisted = memoryStore.loadControlBindings(gameId)
        val defaults = pluginRegistry.getById(gameId)?.defaultControls ?: emptyMap()
        if (persisted.isEmpty()) return defaults
        return defaults + persisted
    }

    /**
     * Switches active game profile & loads its isolated calibrated ControlBindings from disk.
     */
    @Synchronized
    fun onForegroundGameChanged(plugin: GameProfilePlugin, packageName: String = "") {
        if (currentControlGameId != plugin.gameId) {
            // Persist current game's calibrated control bindings before switching
            memoryStore.saveControlBindings(currentControlGameId, controlTracker.allBindings())
            currentControlGameId = plugin.gameId
            val loaded = loadOrDefaultBindings(plugin.gameId)
            controlTracker = ControlEffectTracker(loaded)
            realGameController = RealGameController(
                sceneAnalyzer = sceneAnalyzer,
                controlTracker = controlTracker,
                batchTrainSize = 16
            )
            ensureCoreNetworkLoaded().let { realGameController.resetSession(it) }
        }
        updateStatus {
            it.copy(
                activeGameId = plugin.gameId,
                activeGameName = plugin.displayName,
                detectedPackage = packageName.ifBlank { it.detectedPackage }
            )
        }
    }

    fun resetControlBindingsForActiveGame() {
        val gid = currentControlGameId
        val defaults = pluginRegistry.getById(gid)?.defaultControls ?: emptyMap()
        controlTracker = ControlEffectTracker(defaults)
        memoryStore.saveControlBindings(gid, controlTracker.allBindings())
        realGameController = RealGameController(
            sceneAnalyzer = sceneAnalyzer,
            controlTracker = controlTracker,
            batchTrainSize = 16
        )
    }

    fun isRealGameLoopRunning(): Boolean = realGameJob?.isActive == true

    /**
     * Starts the real-game closed loop connecting MediaProjection (ScreenCaptureService) ->
     * SceneAnalyzer -> AmgaiNetwork -> AccessibilityService (GameAccessibilityService).
     * Runs in AmgaiRuntime's application scope so it continues functioning when the user switches to a game.
     */
    fun startRealGameLoop(targetGameId: String? = null): Pair<Boolean, String> {
        if (isRealGameLoopRunning()) return true to "حلقة اللعب الحقيقي تعمل بالفعل."
        if (!screenCaptureActive || ScreenCaptureService.latestFrame == null) {
            val hint = "يلزم تفعيل التقاط الشاشة (MediaProjection) أولاً لقراءة إطارات اللعبة."
            updateStatus { it.copy(realLoopHint = hint) }
            return false to hint
        }
        if (!accessibilityConnected || GameAccessibilityService.instance == null) {
            val hint = "يلزم تفعيل خدمة إمكانية الوصول (Accessibility) لإرسال الإيماءات للعبة."
            updateStatus { it.copy(realLoopHint = hint) }
            return false to hint
        }

        if (targetGameId != null) {
            pluginRegistry.getById(targetGameId)?.let { onForegroundGameChanged(it) }
        }

        val net = ensureCoreNetworkLoaded()
        realGameController.resetSession(net)

        val frameSource = object : RealGameFrameSource {
            override fun isActive(): Boolean = screenCaptureActive
            override fun latestFrame(): FrameBuffer? = ScreenCaptureService.latestFrame
            override fun latestFrameTimestampMs(): Long = ScreenCaptureService.latestFrameTimestampMs
        }
        val dispatcher = object : RealGameActionDispatcher {
            override fun isReady(): Boolean = accessibilityConnected && GameAccessibilityService.instance != null
            override fun activePackageName(): String? = GameAccessibilityService.lastForegroundPackage
            override fun isBusy(): Boolean = GameAccessibilityService.isGestureInFlight
            override fun dispatch(action: ActionType, binding: ControlBinding, continuousAction: FloatArray): Boolean {
                return GameAccessibilityService.instance?.dispatchAction(action, binding) ?: false
            }
        }

        updateStatus {
            it.copy(
                isRunning = true,
                isRealGameMode = true,
                isLearning = realGameTrainEnabled,
                isAnalyzingScene = true,
                realLoopHint = "نشط — افتح اللعبة المدعومة ليتحكم النموذج عبر الشاشة والإيماءات."
            )
        }

        realGameJob = runtimeScope.launch {
            var sessionExt = 0.0
            var sessionInt = 0.0
            var sessionSteps = 0
            var lastSaveMs = System.currentTimeMillis()
            val sessionStartProfile = memoryStore.loadOrCreateProfile(currentControlGameId)
            var episodeIdx = sessionStartProfile.episodesPlayed + 1

            while (isActive) {
                val activeGid = currentControlGameId
                val profile = memoryStore.loadOrCreateProfile(activeGid)
                val step = realGameController.stepOnce(
                    gameId = activeGid,
                    selfPackageName = appContext.packageName,
                    network = net,
                    frameSource = frameSource,
                    dispatcher = dispatcher,
                    actionBias = profile.actionBias,
                    trainWhilePlaying = realGameTrainEnabled,
                    waitAfterAction = { Thread.sleep(240L) },
                    rng = Random
                )

                if (step.skippedReason != null) {
                    updateStatus {
                        it.copy(
                            lastActionAr = "انتظار",
                            realLoopHint = step.skippedReason ?: ""
                        )
                    }
                    delay(350L)
                    continue
                }

                sessionExt += step.extrinsicReward
                sessionInt += step.intrinsicReward
                sessionSteps++

                if (step.adaptedBinding != null) {
                    memoryStore.saveControlBindings(activeGid, controlTracker.allBindings())
                }

                if (step.trainedNow) {
                    memoryStore.recordEpisode(
                        EpisodeRecord(
                            timestampMs = System.currentTimeMillis(),
                            gameId = activeGid,
                            episodeIndex = episodeIdx++,
                            totalReward = sessionExt + sessionInt,
                            extrinsicReward = sessionExt,
                            intrinsicReward = sessionInt,
                            explorationCoverage = (realGameController.discoveredStatesCount() / 64f).coerceIn(0f, 1f),
                            enemiesDefeated = 0,
                            itemsCollected = 0,
                            puzzlesSolved = 0,
                            stuckEvents = if (step.stateChanged) 0 else 1,
                            steps = sessionSteps,
                            loss = step.trainLoss,
                            weightDelta = step.weightL2Delta,
                            learningType = LearningEventType.WEIGHT_TRAINING
                        )
                    )
                    saveActiveCheckpoint()
                    memoryStore.saveControlBindings(activeGid, controlTracker.allBindings())
                    sessionExt = 0.0
                    sessionInt = 0.0
                    sessionSteps = 0
                    lastSaveMs = System.currentTimeMillis()
                } else if (System.currentTimeMillis() - lastSaveMs > 20_000L && sessionSteps > 0) {
                    memoryStore.saveControlBindings(activeGid, controlTracker.allBindings())
                    memoryStore.recordEpisode(
                        EpisodeRecord(
                            timestampMs = System.currentTimeMillis(),
                            gameId = activeGid,
                            episodeIndex = episodeIdx++,
                            totalReward = sessionExt + sessionInt,
                            extrinsicReward = sessionExt,
                            intrinsicReward = sessionInt,
                            explorationCoverage = (realGameController.discoveredStatesCount() / 64f).coerceIn(0f, 1f),
                            enemiesDefeated = 0,
                            itemsCollected = 0,
                            puzzlesSolved = 0,
                            stuckEvents = 0,
                            steps = sessionSteps,
                            loss = 0.0,
                            weightDelta = 0.0,
                            learningType = LearningEventType.EXPERIENCE_STORAGE
                        )
                    )
                    sessionExt = 0.0
                    sessionInt = 0.0
                    sessionSteps = 0
                    lastSaveMs = System.currentTimeMillis()
                }

                updateStatus {
                    it.copy(
                        isRunning = true,
                        isRealGameMode = true,
                        isLearning = realGameTrainEnabled,
                        lastActionAr = step.action.labelAr,
                        lastReward = sessionExt + sessionInt,
                        lastVisualDelta = step.visualDelta,
                        realGesturesDispatched = realGameController.totalDispatchedGestures,
                        realOnlineTrainBatches = realGameController.totalOnlineTrainBatches,
                        explorationPct = ((realGameController.discoveredStatesCount() / 64f).coerceIn(0f, 1f) * 100).toInt(),
                        totalTrainSteps = net.totalTrainSteps,
                        lastLoss = net.lastLoss,
                        weightGeneration = net.generationTag,
                        realLoopHint = "تحكم نشط | تغيّر المشهد: ${"%.3f".format(step.visualDelta)} | تكيفات: ${realGameController.totalAdaptations}"
                    )
                }

                delay(180L)
            }
        }
        return true to "تم تشغيل حلقة اللعب الحقيقي بنجاح."
    }

    fun stopRealGameLoop() {
        val wasRunning = realGameJob?.isActive == true
        realGameJob?.cancel()
        realGameJob = null
        if (wasRunning && ::realGameController.isInitialized) {
            val net = ModelEngineRegistry.getCoreNetworkIfLoaded()
            if (net != null) {
                val (trained, loss, delta) = realGameController.flushTrainingBatch(net, realGameTrainEnabled)
                if (trained) {
                    memoryStore.recordEpisode(
                        EpisodeRecord(
                            timestampMs = System.currentTimeMillis(),
                            gameId = currentControlGameId,
                            episodeIndex = memoryStore.loadOrCreateProfile(currentControlGameId).episodesPlayed + 1,
                            totalReward = status.lastReward,
                            extrinsicReward = status.lastReward,
                            intrinsicReward = 0.0,
                            explorationCoverage = (realGameController.discoveredStatesCount() / 64f).coerceIn(0f, 1f),
                            enemiesDefeated = 0,
                            itemsCollected = 0,
                            puzzlesSolved = 0,
                            stuckEvents = 0,
                            steps = 1,
                            loss = loss,
                            weightDelta = delta,
                            learningType = LearningEventType.WEIGHT_TRAINING
                        )
                    )
                }
            }
            memoryStore.saveControlBindings(currentControlGameId, controlTracker.allBindings())
            saveActiveCheckpoint()
        }
        updateStatus {
            it.copy(
                isRunning = false,
                isRealGameMode = false,
                isLearning = false,
                realLoopHint = "تم إيقاف التحكم الحقيقي وحفظ الأوزان ومعايرة الأزرار."
            )
        }
    }

    fun ensureCoreNetworkLoaded(): AmgaiNetwork {
        return try {
            val net = ModelEngineRegistry.acquireCoreNetwork(estimatedRamMb = 24) {
                // Priority 1: saved active user checkpoint
                if (activeModelFile.exists()) {
                    runCatching { CheckpointIO.load(activeModelFile) }.getOrNull()?.let { return@acquireCoreNetwork it }
                }
                // Priority 2: bundled starter checkpoint in APK assets (no download needed!)
                runCatching {
                    appContext.assets.open("models/amgai_v1_base.bin").use { CheckpointIO.load(it) }
                }.getOrNull()?.let { return@acquireCoreNetwork it }
                // Priority 3: fresh initialized weights from scratch
                AmgaiNetwork(seed = 20261223L)
            }
            lastModelLoadError = null
            updateStatus {
                it.copy(
                    engineReady = true,
                    hasProblem = false,
                    problemMessage = "",
                    totalTrainSteps = net.totalTrainSteps,
                    lastLoss = net.lastLoss,
                    weightGeneration = net.generationTag
                )
            }
            net
        } catch (t: Throwable) {
            lastModelLoadError = t.message ?: t.javaClass.simpleName
            updateStatus {
                it.copy(engineReady = false, hasProblem = true, problemMessage = "فشل تحميل النموذج: $lastModelLoadError")
            }
            throw t
        }
    }

    fun saveActiveCheckpoint() {
        val net = ModelEngineRegistry.getCoreNetworkIfLoaded() ?: return
        runCatching { CheckpointIO.save(net, activeModelFile) }
    }

    fun addStatusListener(listener: (RobotStatus) -> Unit) {
        listeners.add(listener)
        listener(status)
    }

    fun removeStatusListener(listener: (RobotStatus) -> Unit) {
        listeners.remove(listener)
    }

    fun updateStatus(block: (RobotStatus) -> RobotStatus) {
        val next = block(status)
        status = next
        listeners.forEach { it(next) }
    }

    fun handleTrimMemory(level: Int) {
        saveActiveCheckpoint()
        if (::memoryStore.isInitialized && ::controlTracker.isInitialized) {
            memoryStore.saveControlBindings(currentControlGameId, controlTracker.allBindings())
        }
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
            // Unload optional heavy adapters first to keep the core AI alive within RAM budget
            ModelEngineRegistry.unloadOptionalEngine(ModelEngineRegistry.OPTIONAL_QWEN3_VL_ID)
        }
    }

    fun freeStorageMb(): Long = runCatching {
        val sf = StatFs(appContext.filesDir.absolutePath)
        (sf.availableBytes / (1024L * 1024L))
    }.getOrDefault(-1L)

    fun usedHeapMb(): Long {
        val rt = Runtime.getRuntime()
        return (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)
    }

    fun maxHeapMb(): Long = Runtime.getRuntime().maxMemory() / (1024L * 1024L)
}

class AmgaiApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        AmgaiRuntime.init(this)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
            AmgaiRuntime.handleTrimMemory(level)
        }
    }
}

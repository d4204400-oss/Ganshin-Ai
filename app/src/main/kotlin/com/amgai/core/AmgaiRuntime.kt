package com.amgai.core

import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.os.StatFs
import com.amgai.aicore.AmgaiNetwork
import com.amgai.aicore.CheckpointIO
import com.amgai.aicore.ModelEngineRegistry
import com.amgai.devengine.AutonomousDevEngine
import com.amgai.devengine.LocalApkBuilder
import com.amgai.evolution.AutonomousEvolutionSystem
import com.amgai.evolution.ExperienceMemoryStore
import com.amgai.gamecore.ControlEffectTracker
import com.amgai.gamecore.GameEnvironment
import com.amgai.gamecore.GameModSandbox
import com.amgai.gamecore.GamePluginRegistry
import com.amgai.gamecore.OpenWorldArenaSim
import com.amgai.gamecore.PlatformPuzzleSim
import com.amgai.gamecore.SceneAnalyzer
import com.amgai.gamecore.TacticalArenaSim
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

data class RobotStatus(
    val engineReady: Boolean = false,
    val isRunning: Boolean = false,
    val isLearning: Boolean = false,
    val isAnalyzingScene: Boolean = false,
    val isBuildingApk: Boolean = false,
    val hasProblem: Boolean = false,
    val problemMessage: String = "",
    val activeGameId: String = "sandbox_open_world",
    val activeGameName: String = "عالم مفتوح تجريبي",
    val lastActionAr: String = "جاهز",
    val lastReward: Double = 0.0,
    val explorationPct: Int = 0,
    val lastLoss: Double = 0.0,
    val totalTrainSteps: Long = 0L,
    val weightGeneration: String = "unloaded"
)

/**
 * Central Android runtime hub connecting all core modules with lazy loading,
 * single-instance engine guard, automatic persistence, and memory lifecycle handling.
 */
object AmgaiRuntime {
    private lateinit var appContext: Context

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
    var lastModelLoadError: String? = null
    @Volatile
    var lastGeneratedApk: File? = null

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
        apkBuilder = LocalApkBuilder(customToolchainDir = toolchainDir)
        sceneAnalyzer = SceneAnalyzer()
        controlTracker = ControlEffectTracker(
            pluginRegistry.getById("sandbox_open_world")?.defaultControls ?: emptyMap()
        )

        activeEnvironments["sandbox_open_world"] = OpenWorldArenaSim()
        activeEnvironments["sandbox_platform_puzzle"] = PlatformPuzzleSim()
        activeEnvironments["sandbox_tactical_arena"] = TacticalArenaSim()

        // Ensure bundled starter weights are loaded ONCE via singleton guard
        ensureCoreNetworkLoaded()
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

package com.amgai.core

import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.os.StatFs
import com.amgai.aicore.ActionType
import com.amgai.aicore.AmgaiNetwork
import com.amgai.aicore.CheckpointIO
import com.amgai.aicore.LearningAuditRecord
import com.amgai.aicore.LearningEventType
import com.amgai.aicore.ModelEngineRegistry
import com.amgai.devengine.AutonomousDevEngine
import com.amgai.devengine.LocalApkBuilder
import com.amgai.evolution.ActiveGameSessionSnapshot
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
import com.amgai.gamecore.GenshinKnowledgeBase
import com.amgai.gamecore.GenshinKnowledgeDomain
import com.amgai.gamecore.ProgressionExplorationCoordinator
import com.amgai.gamecore.HudTextTracker
import com.amgai.gamecore.LearnedSkillLibrary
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
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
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
    val lastPolicyActionAr: String = "لم يصدر قرار بعد",
    val policyDecisionActive: Boolean = false,
    val lastPolicyActionExecuted: Boolean = false,
    val lastWeightUpdate: Boolean = false,
    val lastReward: Double = 0.0,
    val explorationPct: Int = 0,
    val lastVisualDelta: Float = 0f,
    val lastFrameAgeMs: Long = 0L,
    val realGesturesDispatched: Long = 0L,
    val realOnlineTrainBatches: Long = 0L,
    val learnedSkillCount: Int = 0,
    val discoveredStatesCount: Int = 0,
    val climbAssistsCount: Int = 0,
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
    private val runtimeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var realGameJob: Job? = null
    private var evolutionJob: Job? = null
    @Volatile
    private var lastEvolutionAtMs: Long = 0L
    private val evolutionCooldownMs = 6L * 60L * 60L * 1000L
    @Volatile
    private var stoppingRealGameLoop: Boolean = false
    @Volatile
    private var blockFinalFlushAfterJournalFailure: Boolean = false
    private val statusLock = Any()
    val networkLock = Any()

    lateinit var memoryStore: ExperienceMemoryStore
        private set
    lateinit var evolutionSystem: AutonomousEvolutionSystem
        private set
    lateinit var learnedSkillLibrary: LearnedSkillLibrary
        private set
    lateinit var genshinKnowledgeBase: GenshinKnowledgeBase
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
    var lastControlStopReason: String? = null
    @Volatile
    var lastGeneratedApk: File? = null
    @Volatile
    var currentControlGameId: String = "sandbox_open_world"

    @Volatile
    private var pendingSessionExt: Double = 0.0
    @Volatile
    private var pendingSessionInt: Double = 0.0
    @Volatile
    private var pendingSessionSteps: Int = 0
    @Volatile
    private var pendingSessionStuck: Int = 0
    @Volatile
    private var pendingSessionGameId: String = ""
    @Volatile
    private var pendingSessionId: String = java.util.UUID.randomUUID().toString()

    val checkpointsDir: File by lazy { File(appContext.filesDir, "checkpoints").apply { mkdirs() } }
    val activeModelFile: File by lazy { File(checkpointsDir, "amgai_active.bin") }
    val toolchainDir: File by lazy { File(appContext.filesDir, "toolchain").apply { mkdirs() } }
    val generatedApksDir: File by lazy { File(appContext.filesDir, "generated_apks").apply { mkdirs() } }

    fun init(context: Context) {
        if (::appContext.isInitialized) return
        appContext = context.applicationContext
        memoryStore = ExperienceMemoryStore(File(appContext.filesDir, "experience_memory"))
        memoryStore.loadActiveSession()?.let { saved ->
            if (memoryStore.hasRecordedEpisode(saved.gameId, saved.sessionId)) {
                // The episode ledger was committed before a crash, but the active-session
                // journal was not cleared. Do not replay its counters into a new episode.
                memoryStore.saveActiveSession(null)
            } else {
                pendingSessionGameId = saved.gameId
                pendingSessionId = saved.sessionId
                pendingSessionExt = saved.pendingExtrinsicReward
                pendingSessionInt = saved.pendingIntrinsicReward
                pendingSessionSteps = saved.pendingSteps
                pendingSessionStuck = saved.pendingStuckEvents
            }
        }
        learnedSkillLibrary = LearnedSkillLibrary().apply {
            restore(memoryStore.loadLearnedSkillPrograms())
        }
        genshinKnowledgeBase = GenshinKnowledgeBase().apply {
            restore(memoryStore.loadGenshinKnowledgeEntries())
        }
        // Refresh source-attributed static game references on Wi-Fi, at most once per day.
        // Gameplay and learned experience remain available offline from the local store.
        runtimeScope.launch {
            runCatching {
                GenshinReferenceSync.syncIfDue(appContext, genshinKnowledgeBase, memoryStore)
            }
        }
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
        realGameController = createRealGameController(controlTracker)
        realGameController.restoreDiscoveredSignatures(
            memoryStore.loadDiscoveredStates("sandbox_open_world")
        )

        activeEnvironments["sandbox_open_world"] = OpenWorldArenaSim()
        activeEnvironments["sandbox_platform_puzzle"] = PlatformPuzzleSim()
        activeEnvironments["sandbox_tactical_arena"] = TacticalArenaSim()

        // Ensure bundled starter weights are loaded ONCE via singleton guard
        ensureCoreNetworkLoaded()
    }

    private fun createRealGameController(tracker: ControlEffectTracker): RealGameController =
        RealGameController(
            sceneAnalyzer = sceneAnalyzer,
            controlTracker = tracker,
            batchTrainSize = 16,
            maxFrameAgeMs = 1800L,
            clockMs = { System.currentTimeMillis() },
            enableClimbAssist = true,
            learnedSkillLibrary = learnedSkillLibrary
        )

    private fun loadOrDefaultBindings(gameId: String): Map<ActionType, ControlBinding> {
        val persisted = memoryStore.loadControlBindings(gameId)
        val defaults = pluginRegistry.getById(gameId)?.defaultControls ?: emptyMap()
        if (persisted.isEmpty()) return defaults
        return defaults + persisted
    }

    /**
     * Switches active game profile & loads its isolated calibrated ControlBindings & discovered states from disk.
     */
    @Synchronized
    fun onForegroundGameChanged(plugin: GameProfilePlugin, packageName: String = "") {
        synchronized(networkLock) {
            if (currentControlGameId != plugin.gameId) {
                // Keep controller replacement, persistence, and an in-flight policy step
                // in one critical section so a step cannot use a new controller with an old game id.
                val previousGameId = currentControlGameId
                val previousController = realGameController
                val previousTracker = controlTracker

                // Do not discard the old game's partial online-training batch when
                // switching profiles. Finish it against the same network before the
                // controller instance is replaced, then persist an explicit audit row.
                val activeNetwork = ModelEngineRegistry.getCoreNetworkIfLoaded()
                if (previousController.pendingTransitionsCount() > 0 && activeNetwork == null) {
                    updateStatus {
                        it.copy(
                            hasProblem = true,
                            isRunning = false,
                            isRealGameMode = false,
                            isLearning = false,
                            problemMessage = "تعذر تبديل اللعبة لأن دفعة التعلم السابقة لا تملك نموذجًا نشطًا لحفظها."
                        )
                    }
                    if (isRealGameLoopRunning()) stopRealGameLoop()
                    return
                }
                if (activeNetwork != null) {
                    val flushAttempt = runCatching {
                        previousController.flushTrainingBatch(activeNetwork, realGameTrainEnabled)
                    }
                    if (flushAttempt.isFailure) {
                        updateStatus {
                            it.copy(
                                hasProblem = true,
                                isRunning = false,
                                isRealGameMode = false,
                                isLearning = false,
                                problemMessage = "تعذر إنهاء دفعة تعلم اللعبة السابقة؛ أُوقف التحكم قبل تغيير اللعبة."
                            )
                        }
                        if (isRealGameLoopRunning()) stopRealGameLoop()
                        return
                    }
                    val flushed = flushAttempt.getOrThrow()
                    if (previousController.pendingTransitionsCount() > 0) {
                        updateStatus {
                            it.copy(
                                hasProblem = true,
                                isRunning = false,
                                isRealGameMode = false,
                                isLearning = false,
                                problemMessage = "التدريب متوقف وهناك انتقالات غير مدرّبة؛ أُوقف تبديل اللعبة للحفاظ عليها."
                            )
                        }
                        if (isRealGameLoopRunning()) stopRealGameLoop()
                        return
                    }
                    // Save even when the buffer was empty: this retries a checkpoint
                    // that may have failed during an earlier lifecycle transition.
                    val checkpointSaved = saveActiveCheckpoint()
                    if (flushed.first) {
                        memoryStore.recordAudit(
                            LearningAuditRecord(
                                timestampMs = System.currentTimeMillis(),
                                type = LearningEventType.WEIGHT_TRAINING,
                                gameId = previousGameId,
                                step = activeNetwork.totalTrainSteps,
                                weightL2Delta = flushed.third,
                                loss = flushed.second,
                                reward = 0.0,
                                note = "foreground_game_switch_batch_flush;checkpoint_saved=$checkpointSaved"
                            )
                        )
                    }
                    if (!checkpointSaved) {
                        updateStatus {
                            it.copy(
                                hasProblem = true,
                                isRunning = false,
                                isRealGameMode = false,
                                isLearning = false,
                                problemMessage = "تعذر حفظ أوزان اللعبة السابقة؛ أُوقف التحكم قبل تغيير اللعبة."
                            )
                        }
                        if (isRealGameLoopRunning()) stopRealGameLoop()
                        return
                    }
                }

                memoryStore.saveControlBindings(previousGameId, previousTracker.allBindings())
                memoryStore.saveDiscoveredStates(previousGameId, previousController.exportDiscoveredSignatures())
                learnedSkillLibrary.flushPending(previousGameId)
                persistLearnedSkillPrograms()

                val loaded = loadOrDefaultBindings(plugin.gameId)
                val nextTracker = ControlEffectTracker(loaded)
                val nextController = createRealGameController(nextTracker)
                nextController.restoreDiscoveredSignatures(memoryStore.loadDiscoveredStates(plugin.gameId))
                val net = ensureCoreNetworkLoaded()
                nextController.resetSession(net, preserveDiscoveredStates = true)

                controlTracker = nextTracker
                realGameController = nextController
                currentControlGameId = plugin.gameId
            }
        }
        updateStatus {
            it.copy(
                activeGameId = plugin.gameId,
                activeGameName = plugin.displayName,
                detectedPackage = packageName.ifBlank { it.detectedPackage }
            )
        }
    }

    fun resetControlBindingsForActiveGame(): Boolean {
        synchronized(networkLock) {
            val gid = currentControlGameId
            val previousController = realGameController
            val activeNetwork = ModelEngineRegistry.getCoreNetworkIfLoaded()
            if (previousController.pendingTransitionsCount() > 0 && activeNetwork == null) {
                updateStatus {
                    it.copy(
                        hasProblem = true,
                        problemMessage = "تعذر إعادة معايرة الأزرار لأن دفعة التعلم السابقة لا تملك نموذجًا نشطًا لحفظها."
                    )
                }
                return false
            }
            if (activeNetwork != null) {
                // Calibration replaces the controller. Commit its partial trajectory first
                // so the replacement cannot silently discard transitions from this game.
                val flushAttempt = runCatching {
                    previousController.flushTrainingBatch(activeNetwork, realGameTrainEnabled)
                }
                if (flushAttempt.isFailure) {
                    updateStatus {
                        it.copy(
                            hasProblem = true,
                            problemMessage = "تعذر إنهاء دفعة التعلم؛ لم تُغيّر معايرة الأزرار."
                        )
                    }
                    return false
                }
                val flushed = flushAttempt.getOrThrow()
                if (previousController.pendingTransitionsCount() > 0) {
                    updateStatus {
                        it.copy(
                            hasProblem = true,
                            problemMessage = "التدريب متوقف وهناك انتقالات غير مدرّبة؛ أُلغيت إعادة المعايرة للحفاظ عليها."
                        )
                    }
                    return false
                }
                val checkpointSaved = saveActiveCheckpoint()
                if (!checkpointSaved) {
                    updateStatus {
                        it.copy(
                            hasProblem = true,
                            problemMessage = "تعذر حفظ النموذج؛ أُلغيت إعادة المعايرة للحفاظ على دفعة التعلم."
                        )
                    }
                    return false
                }
                if (flushed.first) {
                    runCatching {
                        memoryStore.recordAudit(
                            LearningAuditRecord(
                                timestampMs = System.currentTimeMillis(),
                                type = LearningEventType.WEIGHT_TRAINING,
                                gameId = gid,
                                step = activeNetwork.totalTrainSteps,
                                weightL2Delta = flushed.third,
                                loss = flushed.second,
                                reward = 0.0,
                                note = "control_calibration_reset_batch_flush;checkpoint_saved=true"
                            )
                        )
                    }
                }
            }

            val defaults = pluginRegistry.getById(gid)?.defaultControls ?: emptyMap()
            val nextTracker = ControlEffectTracker(defaults)
            val previousDiscovered = previousController.exportDiscoveredSignatures()
            memoryStore.saveControlBindings(gid, nextTracker.allBindings())
            // Resetting button calibration must not roll back the game's exploration memory.
            memoryStore.saveDiscoveredStates(gid, previousDiscovered)
            val nextController = createRealGameController(nextTracker)
            nextController.restoreDiscoveredSignatures(previousDiscovered)
            controlTracker = nextTracker
            realGameController = nextController
            return true
        }
    }

    private fun recordEpisodeOrThrow(record: EpisodeRecord) {
        check(memoryStore.recordEpisode(record)) {
            "تعذر تثبيت سجل حلقة اللعب؛ ستبقى جلسة الاستعادة محفوظة لإعادة المحاولة."
        }
    }

    /**
     * Serialize snapshot creation and durable replacement as one operation.
     * This prevents concurrent lifecycle/trim/checkpoint saves from writing an
     * older snapshot after a newer one has already reached disk.
     */
    private val learnedSkillPersistenceLock = Any()

    private fun persistLearnedSkillPrograms() {
        synchronized(learnedSkillPersistenceLock) {
            memoryStore.saveLearnedSkillPrograms(learnedSkillLibrary.snapshot())
        }
    }

    private fun persistPendingSession(gameId: String) {
        pendingSessionGameId = gameId
        memoryStore.saveActiveSession(
            ActiveGameSessionSnapshot(
                gameId = gameId,
                pendingExtrinsicReward = pendingSessionExt,
                pendingIntrinsicReward = pendingSessionInt,
                pendingSteps = pendingSessionSteps,
                pendingStuckEvents = pendingSessionStuck,
                sessionId = pendingSessionId
            )
        )
    }

    private fun clearPendingSession() {
        pendingSessionExt = 0.0
        pendingSessionInt = 0.0
        pendingSessionSteps = 0
        pendingSessionStuck = 0
        pendingSessionGameId = ""
        pendingSessionId = java.util.UUID.randomUUID().toString()
        memoryStore.saveActiveSession(null)
    }

    fun isRealGameLoopRunning(): Boolean = realGameJob?.isActive == true

    /**
     * Starts the real-game closed loop connecting MediaProjection (ScreenCaptureService) ->
     * SceneAnalyzer -> AmgaiNetwork -> AccessibilityService (GameAccessibilityService).
     * Runs in AmgaiRuntime's application IO scope so it continues functioning when the user switches to a game.
     */
    @Synchronized
    fun startRealGameLoop(targetGameId: String? = null): Pair<Boolean, String> {
        if (stoppingRealGameLoop) return false to "جارٍ إنهاء جلسة اللعب السابقة وحفظها."
        if (isRealGameLoopRunning()) return true to "حلقة اللعب الحقيقي تعمل بالفعل."
        if (!screenCaptureActive || ScreenCaptureService.latestFrame == null) {
            val hint = ScreenCaptureService.lastError
                ?: "يلزم تفعيل التقاط الشاشة (MediaProjection) أولاً لقراءة إطارات اللعبة."
            lastControlStopReason = hint
            updateStatus { it.copy(realLoopHint = hint) }
            return false to hint
        }
        if (!accessibilityConnected || GameAccessibilityService.instance == null) {
            val hint = "يلزم تفعيل خدمة إمكانية الوصول (Accessibility) لإرسال الإيماءات للعبة."
            lastControlStopReason = hint
            updateStatus { it.copy(realLoopHint = hint) }
            return false to hint
        }

        // If the process was restarted mid-session, resume under that session's
        // original game profile unless the caller explicitly selected another game.
        val startupGameId = targetGameId ?: pendingSessionGameId.takeIf { it.isNotBlank() }
        if (startupGameId != null) {
            val startupPlugin = pluginRegistry.getById(startupGameId)
            if (startupPlugin == null) {
                val hint = "تعذر استعادة جلسة اللعب: ملف اللعبة '$startupGameId' غير متاح."
                lastControlStopReason = hint
                updateStatus { it.copy(realLoopHint = hint) }
                return false to hint
            }
            onForegroundGameChanged(startupPlugin)
            if (currentControlGameId != startupPlugin.gameId || stoppingRealGameLoop) {
                val hint = lastControlStopReason
                    ?: "تعذر تبديل ملف اللعبة بأمان؛ لم يبدأ التحكم."
                return false to hint
            }
        }

        val net = ensureCoreNetworkLoaded()
        synchronized(networkLock) {
            // Restore the exact untrained policy batch before any reset or new action.
            if (realGameController.pendingTransitionsCount() == 0) {
                val restored = runCatching {
                    val journal = memoryStore.loadPendingTransitions(currentControlGameId)
                    if (journal != null) {
                        when {
                            net.totalTrainSteps == journal.baseTrainSteps ->
                                realGameController.restorePendingTransitions(journal.transitions, net)
                            net.totalTrainSteps > journal.baseTrainSteps ->
                                // The checkpoint advanced after this journal was written:
                                // the optimizer batch is already committed; never train it twice.
                                memoryStore.savePendingTransitions(currentControlGameId, net.totalTrainSteps, emptyList())
                            else -> error(
                                "Active checkpoint predates the pending policy journal; recovery is ambiguous."
                            )
                        }
                    }
                }
                if (restored.isFailure) {
                    val hint = "تعذر مطابقة سجل التعلم مع نسخة النموذج؛ أُوقف التشغيل لحماية الأوزان والخبرة من التكرار أو الفقد."
                    lastControlStopReason = hint
                    updateStatus { it.copy(hasProblem = true, problemMessage = hint, realLoopHint = hint) }
                    return false to hint
                }
            }
            // A previous stop may have failed while flushing. Retry that batch before
            // resetSession clears per-session controller state or a new game is attached.
            val pendingFlush = runCatching {
                realGameController.flushTrainingBatch(net, realGameTrainEnabled)
            }
            if (pendingFlush.isFailure) {
                val hint = "تعذر استكمال دفعة التعلم السابقة؛ لم يبدأ التحكم حتى لا تُفقد بياناتها."
                lastControlStopReason = hint
                updateStatus { it.copy(hasProblem = true, problemMessage = hint, realLoopHint = hint) }
                return false to hint
            }
            val flushed = pendingFlush.getOrThrow()
            if (realGameController.pendingTransitionsCount() > 0) {
                val hint = "التدريب متوقف وهناك انتقالات غير مدرّبة؛ أُبقيت الجلسة دون تصفير أو استبدال."
                lastControlStopReason = hint
                updateStatus { it.copy(hasProblem = true, problemMessage = hint, realLoopHint = hint) }
                return false to hint
            }
            val saved = saveActiveCheckpoint()
            if (flushed.first) {
                memoryStore.recordAudit(
                    LearningAuditRecord(
                        timestampMs = System.currentTimeMillis(),
                        type = LearningEventType.WEIGHT_TRAINING,
                        gameId = currentControlGameId,
                        step = net.totalTrainSteps,
                        weightL2Delta = flushed.third,
                        loss = flushed.second,
                        reward = 0.0,
                        note = "restart_pending_batch_flush;checkpoint_saved=$saved"
                    )
                )
            }
            if (!saved) {
                val hint = "تعذر حفظ النموذج السابق؛ لم يبدأ التحكم حتى لا تُفقد الأوزان."
                lastControlStopReason = hint
                updateStatus { it.copy(hasProblem = true, problemMessage = hint, realLoopHint = hint) }
                return false to hint
            }
            if (realGameController.pendingTransitionsCount() == 0) {
                memoryStore.savePendingTransitions(currentControlGameId, net.totalTrainSteps, emptyList())
                // Recovery and checkpoint are now durable; allow normal finalization again.
                blockFinalFlushAfterJournalFailure = false
            }
            realGameController.resetSession(net, preserveDiscoveredStates = true)
        }
        if (pendingSessionGameId.isBlank()) pendingSessionGameId = currentControlGameId
        lastControlStopReason = null

        val frameSource = object : RealGameFrameSource {
            override fun isActive(): Boolean = screenCaptureActive
            override fun latestFrame(): FrameBuffer? = ScreenCaptureService.latestFrame
            override fun latestFrameTimestampMs(): Long = ScreenCaptureService.latestFrameTimestampMs
        }
        val dispatcher = object : RealGameActionDispatcher {
            override fun isReady(): Boolean = accessibilityConnected && GameAccessibilityService.instance != null
            override fun activePackageName(): String? = GameAccessibilityService.lastForegroundPackage
            override fun isTargetGameForeground(): Boolean {
                val foregroundPackage = activePackageName() ?: return false
                val selectedPlugin = pluginRegistry.getById(currentControlGameId) ?: return false
                return selectedPlugin.matchesPackage(foregroundPackage)
            }
            override fun isBusy(): Boolean = GameAccessibilityService.isBusyWithWatchdog()
            override fun dispatch(action: ActionType, binding: ControlBinding, continuousAction: FloatArray): Boolean {
                // Recheck immediately before Accessibility dispatch: the foreground app
                // can change while the policy is analyzing a frame and selecting an action.
                if (!isTargetGameForeground()) return false
                return GameAccessibilityService.instance?.dispatchAction(action, binding, continuousAction) ?: false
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
            var lastOcrFrameTimestampMs = 0L
            val latestRecognizedText = java.util.concurrent.atomic.AtomicReference<Triple<Long, String, List<com.amgai.gamecore.RecognizedText>>?>(null)
            val hudTextTracker = java.util.concurrent.atomic.AtomicReference(HudTextTracker())
            val latestHudEvents = java.util.concurrent.atomic.AtomicReference<Pair<String, List<String>>?>(null)
            var ocrJob: Job? = null
            var lastSaveMs = System.currentTimeMillis()
            var pendingGameId = pendingSessionGameId.ifBlank { currentControlGameId }
            var episodeIdx = saturatingCounterAdd(memoryStore.loadOrCreateProfile(pendingGameId).episodesPlayed)
            val progressionCoordinators = linkedMapOf<String, ProgressionExplorationCoordinator>()

            while (isActive) {
                val ocrFrameTimestamp = frameSource.latestFrameTimestampMs()
                if (
                    ocrFrameTimestamp > 0L &&
                    ocrFrameTimestamp - lastOcrFrameTimestampMs >= 1200L &&
                    (ocrJob == null || ocrJob?.isActive == false)
                ) {
                    val ocrFrame = frameSource.latestFrame()
                    if (ocrFrame != null) {
                        lastOcrFrameTimestampMs = ocrFrameTimestamp
                        // OCR runs as a single child task; the gameplay loop consumes the
                        // latest completed result and never waits for ML Kit inference.
                        val ocrGameId = currentControlGameId
                        val ocrTracker = hudTextTracker.get()
                        ocrJob = launch(Dispatchers.Default) {
                            val recognized = runCatching {
                                OnDeviceTextRecognizer.recognize(ocrFrame)
                            }.getOrNull()
                            // Tag every asynchronous result with the game that owned
                            // its source frame; consumers reject late results after a switch.
                            if (recognized != null && currentControlGameId == ocrGameId) {
                                latestRecognizedText.set(Triple(ocrFrameTimestamp, ocrGameId, recognized))
                                val transitions = ocrTracker.update(recognized)
                                    .map { "hud_transition:${it.semanticTag}:${it.transition}" }
                                if (transitions.isNotEmpty()) latestHudEvents.set(ocrGameId to transitions)
                            }
                        }
                    }
                }
                var activeGid = currentControlGameId
                // Keep the exact controller/game snapshot for emergency journal recovery.
                // The foreground game may change after the synchronized policy step exits.
                var stepAttemptGameId = currentControlGameId
                var stepAttemptController = realGameController
                var stepCoordinator: ProgressionExplorationCoordinator? = null
                var stepTextTimestampMs = 0L
                var stepRecognizedText = emptyList<com.amgai.gamecore.RecognizedText>()
                val tsAtStart = frameSource.latestFrameTimestampMs()
                val stepContextResult = runCatching {
                    synchronized(networkLock) {
                        val stepGameId = currentControlGameId
                        val stepProfile = memoryStore.loadOrCreateProfile(stepGameId)
                        val stepController = realGameController
                        stepAttemptGameId = stepGameId
                        stepAttemptController = stepController
                        val coordinator = progressionCoordinators.getOrPut(stepGameId) {
                            ProgressionExplorationCoordinator().apply {
                                restore(stepProfile.learnedStrategies, stepProfile.discoveredRoutes)
                            }
                        }
                        stepCoordinator = coordinator
                        val ocrSnapshot = latestRecognizedText.get()?.takeIf {
                            it.second == stepGameId &&
                                (frameSource.latestFrameTimestampMs() - it.first) in 0L..3000L
                        }
                        stepTextTimestampMs = ocrSnapshot?.first ?: 0L
                        stepRecognizedText = ocrSnapshot?.third.orEmpty()
                        val baseGuidance = coordinator.guidance()
                        val knowledgeDomain = when (baseGuidance.activeObjective) {
                            com.amgai.gamecore.QuestObjectiveKind.DEFEAT -> GenshinKnowledgeDomain.COMBAT
                            com.amgai.gamecore.QuestObjectiveKind.COLLECT -> GenshinKnowledgeDomain.MATERIAL
                            com.amgai.gamecore.QuestObjectiveKind.INVESTIGATE,
                            com.amgai.gamecore.QuestObjectiveKind.NAVIGATE,
                            com.amgai.gamecore.QuestObjectiveKind.UNLOCK,
                            com.amgai.gamecore.QuestObjectiveKind.PREREQUISITE -> GenshinKnowledgeDomain.QUEST
                            else -> GenshinKnowledgeDomain.EXPLORATION
                        }
                        val learnedKnowledgeBias = if (stepGameId == "genshin_impact") {
                            genshinKnowledgeBase.actionBias(knowledgeDomain)
                        } else FloatArray(ActionType.COUNT)
                        val combinedGuidance = baseGuidance.copy(
                            actionBias = FloatArray(ActionType.COUNT) { index ->
                                baseGuidance.actionBias.getOrElse(index) { 0f } +
                                    learnedKnowledgeBias[index]
                            }
                        )
                        val measuredStep = stepController.stepOnce(
                            gameId = stepGameId,
                            selfPackageName = appContext.packageName,
                            network = net,
                            frameSource = frameSource,
                            dispatcher = dispatcher,
                            actionBias = stepProfile.actionBias,
                            gameplayGuidance = combinedGuidance,
                            trainWhilePlaying = realGameTrainEnabled,
                            waitAfterAction = {
                                // Accessibility gestures can last up to 650ms. Wait for both
                                // Android's completion callback and a fresh post-action frame;
                                // otherwise a valid long press/swipe can be mislabeled as an
                                // unmeasured outcome simply because the old 400ms window expired.
                                val deadline = System.currentTimeMillis() + 1000L
                                while (System.currentTimeMillis() < deadline) {
                                    val freshFrame = frameSource.latestFrameTimestampMs() > tsAtStart
                                    val gestureSettled = !dispatcher.isBusy() &&
                                        dispatcher.isLastDispatchCompleted()
                                    if (freshFrame && gestureSettled) break
                                    Thread.sleep(20L)
                                }
                                if (frameSource.latestFrameTimestampMs() == tsAtStart) {
                                    Thread.sleep(40L)
                                }
                            },
                            rng = Random,
                            recognizedText = stepRecognizedText,
                            onPendingTransitionsChanged = { baseTrainSteps, pending ->
                                memoryStore.savePendingTransitions(stepGameId, baseTrainSteps, pending)
                            }
                        )
                        Triple(stepGameId, measuredStep, stepController to controlTracker)
                    }
                }
                if (stepContextResult.isFailure) {
                    val failure = stepContextResult.exceptionOrNull()
                    val journalRetry = runCatching {
                        synchronized(networkLock) {
                            memoryStore.savePendingTransitions(
                                stepAttemptGameId,
                                net.totalTrainSteps,
                                stepAttemptController.exportPendingTransitions()
                            )
                        }
                    }
                    val reason = if (journalRetry.isSuccess) {
                        "تعذر حفظ انتقال التعلم أثناء الدورة؛ أُعيد حفظ الدفعة كاملة وأُوقف التحكم بأمان."
                    } else {
                        "تعذر حفظ سجل انتقالات التعلم حتى في محاولة الإنقاذ؛ لم يُنفذ تدريب إضافي. ${failure?.message.orEmpty()}"
                    }
                    blockFinalFlushAfterJournalFailure = journalRetry.isFailure
                    lastControlStopReason = reason
                    updateStatus {
                        it.copy(
                            isRunning = false,
                            isRealGameMode = false,
                            isLearning = false,
                            isAnalyzingScene = false,
                            policyDecisionActive = false,
                            hasProblem = true,
                            problemMessage = reason,
                            realLoopHint = reason
                        )
                    }
                    break
                }
                val stepContext = stepContextResult.getOrThrow()
                activeGid = stepContext.first
                val step = stepContext.second
                val stepController = stepContext.third.first
                val stepTracker = stepContext.third.second

                // Update progression from fresh OCR and the measured visual scene.
                // OCR timestamps are consumed once, preventing a cached frame from
                // falsely counting as repeated confirmation.
                stepCoordinator?.observe(
                    recognizedText = stepRecognizedText,
                    textFrameTimestampMs = stepTextTimestampMs,
                    scene = step.analysis,
                    stateSignature = step.stateSignature,
                    lastAction = step.action,
                    actionDispatched = step.dispatched,
                    outcomeMeasured = step.outcomeMeasured,
                    stateChanged = step.stateChanged,
                    routeOutcome = step.extrinsicReward + step.intrinsicReward
                )
                val newQuestMarkers = stepCoordinator?.drainNewQuestMarkers().orEmpty()
                val newWorldMarkers = stepCoordinator?.drainNewWorldMarkers().orEmpty()
                if (newQuestMarkers.isNotEmpty() || newWorldMarkers.isNotEmpty()) {
                    val profile = memoryStore.loadOrCreateProfile(activeGid)
                    newQuestMarkers.forEach { marker ->
                        if (marker !in profile.learnedStrategies) profile.learnedStrategies.add(marker)
                    }
                    newWorldMarkers.forEach { marker ->
                        if (marker !in profile.discoveredRoutes) profile.discoveredRoutes.add(marker)
                    }
                    // Keep progression discoveries complete; durable profile snapshots retain the full history.
                    // A measured dispatched step is persisted moments later by
                    // recordActionOutcome(); save immediately only when that path
                    // will be skipped, avoiding a second disk write per gameplay tick.
                    if (!step.dispatched || !step.outcomeMeasured || step.skippedReason != null) {
                        memoryStore.saveProfile(profile)
                    }
                }

                // Attribute every measured step to the exact game/controller snapshot
                // that produced it, even if the foreground game changed while waiting.
                if (activeGid != pendingGameId) {
                    if (pendingSessionSteps > 0) {
                        recordEpisodeOrThrow(
                            EpisodeRecord(
                                timestampMs = System.currentTimeMillis(),
                                gameId = pendingGameId,
                                episodeIndex = episodeIdx.also { episodeIdx = saturatingCounterAdd(episodeIdx) },
                                totalReward = pendingSessionExt + pendingSessionInt,
                                extrinsicReward = pendingSessionExt,
                                intrinsicReward = pendingSessionInt,
                                explorationCoverage = 0.0f,
                                enemiesDefeated = 0,
                                itemsCollected = 0,
                                puzzlesSolved = 0,
                                stuckEvents = pendingSessionStuck,
                                steps = pendingSessionSteps,
                                loss = 0.0,
                                weightDelta = 0.0,
                                learningType = LearningEventType.EXPERIENCE_STORAGE,
                                episodeId = pendingSessionId
                            )
                        )
                    }
                    clearPendingSession()
                    pendingGameId = activeGid
                    pendingSessionGameId = activeGid
                    episodeIdx = saturatingCounterAdd(memoryStore.loadOrCreateProfile(activeGid).episodesPlayed)
                    lastSaveMs = System.currentTimeMillis()

                    // OCR tracks and cached HUD events belong to the previous game.
                    // Cancel its child task and clear all derived observations before
                    // accepting text from the newly foregrounded game's screen.
                    ocrJob?.cancel()
                    ocrJob = null
                    lastOcrFrameTimestampMs = 0L
                    latestRecognizedText.set(null)
                    latestHudEvents.set(null)
                    hudTextTracker.set(HudTextTracker())
                }

                if (step.skippedReason != null) {
                    if (!frameSource.isActive() || !dispatcher.isReady()) {
                        lastControlStopReason = step.skippedReason
                    }
                    updateStatus {
                        it.copy(
                            lastActionAr = if (step.dispatched) step.action.labelAr else "انتظار",
                            lastPolicyActionAr = step.policyAction?.labelAr ?: it.lastPolicyActionAr,
                            policyDecisionActive = step.policyAction != null,
                            lastPolicyActionExecuted = false,
                            lastWeightUpdate = false,
                            lastFrameAgeMs = step.frameAgeMs,
                            realLoopHint = step.skippedReason ?: ""
                        )
                    }
                    delay(280L)
                    continue
                }

                // An idle policy decision or an undispatched gesture is not an action
                // outcome. Do not add spontaneous screen changes to session reward,
                // episode length, or later training statistics.
                if (!step.dispatched || !step.outcomeMeasured) {
                    updateStatus {
                        it.copy(
                            lastActionAr = if (step.dispatched) step.action.labelAr else "انتظار",
                            lastPolicyActionAr = step.policyAction?.labelAr ?: it.lastPolicyActionAr,
                            policyDecisionActive = step.policyAction != null,
                            lastPolicyActionExecuted = false,
                            lastWeightUpdate = false,
                            lastFrameAgeMs = step.frameAgeMs,
                            realLoopHint = "بانتظار إجراء منفذ ونتيجة مرئية مقاسة."
                        )
                    }
                    delay(140L)
                    continue
                }

                pendingSessionExt += step.extrinsicReward
                pendingSessionInt += step.intrinsicReward
                pendingSessionSteps = saturatingCounterAdd(pendingSessionSteps)

                // Persist only coarse OCR categories (never raw recognized strings) in
                // the active game's experience profile. This is descriptive memory, not
                // an action/reward override, and is deduplicated to avoid unbounded growth.
                val sceneEvents = step.analysis?.temporalEvents.orEmpty().map { event ->
                    "scene_transition:${event.label}:${event.transition}"
                }
                val hudSnapshot = latestHudEvents.getAndSet(null)
                val experienceMarkers =
                    hudSnapshot?.takeIf { it.first == activeGid }?.second.orEmpty() + sceneEvents
                if (experienceMarkers.isNotEmpty()) {
                    val profile = memoryStore.loadOrCreateProfile(activeGid)
                    var profileChanged = false
                    experienceMarkers.distinct().forEach { marker ->
                        if (marker !in profile.learnedStrategies) {
                            profile.learnedStrategies.add(marker)
                            profileChanged = true
                        }
                    }
                    // Preserve all measured experience markers across long gameplay sessions.
                    if (profileChanged) memoryStore.saveProfile(profile)
                }

                // Feed measured real-play outcomes into open-ended behavioral evolution.
                // The evolution system updates bounded per-game action priors; it does not
                // mutate network weights here or race the controller's locked training step.
                // Curiosity is computed from the sampled policy latent/action pair.
                // Do not attribute it to a learned-skill or climb-assist override.
                val measuredSceneEvents = step.analysis?.temporalEvents.orEmpty()
                    .filter { it.confidence >= 0.62f }
                if (activeGid == "genshin_impact") {
                    val frameSignature = step.stateSignature
                    if (frameSignature != null) {
                        val knowledgeDomain = when (stepCoordinator?.guidance()?.activeObjective) {
                            com.amgai.gamecore.QuestObjectiveKind.DEFEAT -> GenshinKnowledgeDomain.COMBAT
                            com.amgai.gamecore.QuestObjectiveKind.COLLECT -> GenshinKnowledgeDomain.MATERIAL
                            com.amgai.gamecore.QuestObjectiveKind.INVESTIGATE,
                            com.amgai.gamecore.QuestObjectiveKind.NAVIGATE,
                            com.amgai.gamecore.QuestObjectiveKind.UNLOCK,
                            com.amgai.gamecore.QuestObjectiveKind.PREREQUISITE -> GenshinKnowledgeDomain.QUEST
                            else -> GenshinKnowledgeDomain.EXPLORATION
                        }
                        var knowledgeChanged = false
                        measuredSceneEvents.forEach { event ->
                            if (genshinKnowledgeBase.observeGameplay(
                                    domain = knowledgeDomain,
                                    title = event.label,
                                    summary = event.transition,
                                    tags = listOf(event.label, event.transition),
                                    frameSignature = frameSignature,
                                    action = step.action,
                                    measuredReward = step.extrinsicReward.toDouble() +
                                        step.intrinsicReward.toDouble(),
                                    confidence = event.confidence.toDouble()
                                ) != null
                            ) knowledgeChanged = true
                        }
                        if (knowledgeChanged) {
                            memoryStore.saveGenshinKnowledgeEntries(genshinKnowledgeBase.snapshot())
                        }
                    }
                }
                memoryStore.recordActionOutcome(
                    gameId = activeGid,
                    actionName = step.action.name,
                    measuredReward = step.extrinsicReward.toDouble() + step.intrinsicReward.toDouble(),
                    stateChanged = step.stateChanged,
                    sceneTransitions = measuredSceneEvents.map { it.label to it.transition }
                )
                val sceneEventSignal = measuredSceneEvents.sumOf { event ->
                    when (event.transition) {
                        "appeared" -> 0.06
                        "disappeared" -> 0.04
                        "moved" -> 0.015
                        else -> 0.0
                    } * event.confidence.coerceIn(0f, 1f)
                }.coerceIn(0.0, 0.15).toFloat()

                if (step.dispatched && step.outcomeMeasured) {
                    val profile = memoryStore.loadOrCreateProfile(activeGid)
                    var profileChanged = false
                    measuredSceneEvents.forEach { event ->
                        val marker = "action_outcome:${step.action.name}:${event.label}:${event.transition}"
                        if (marker !in profile.learnedStrategies) {
                            profile.learnedStrategies.add(marker)
                            profileChanged = true
                        }
                    }
                    // Keep every measured action/scene marker in the durable profile.
                    if (profileChanged) memoryStore.saveProfile(profile)
                }

                val sampledPolicyAction = step.policyAction
                if (step.dispatched && step.outcomeMeasured &&
                    sampledPolicyAction != null && step.policyActionExecuted
                ) {
                    evolutionSystem.observeRealGameplay(
                        gameId = activeGid,
                        action = sampledPolicyAction,
                        intrinsicReward = step.intrinsicReward,
                        noveltyScore = step.noveltyScore,
                        stateChanged = step.stateChanged,
                        sceneEventSignal = sceneEventSignal
                    )
                }
                if (!step.stateChanged && step.dispatched) pendingSessionStuck = saturatingCounterAdd(pendingSessionStuck)
                // Commit the reward/step journal first so a crash during the larger
                // learned-skill snapshot cannot leave the measured action unaccounted for.
                persistPendingSession(activeGid)
                // Persist every measured policy transition before the next gameplay tick.
                // The journal is cleared only after a successful model checkpoint.
                if (!step.trainedNow) {
                    memoryStore.savePendingTransitions(
                        activeGid,
                        net.totalTrainSteps,
                        stepController.exportPendingTransitions()
                    )
                }
                persistLearnedSkillPrograms()

                if (step.adaptedBinding != null) {
                    memoryStore.saveControlBindings(activeGid, stepTracker.allBindings())
                }

                if (step.trainedNow) {

                    if (!saveActiveCheckpoint()) {
                        // The old durable batch journal is deliberately retained: the
                        // checkpoint still contains pre-update weights and can replay it.
                        // Keep the active-session journal intact; never mark this trained
                        // episode complete until its model weights are durably checkpointed.
                        lastControlStopReason = "تعذر حفظ أوزان النموذج؛ بقي سجل الجلسة محفوظاً للاستعادة."
                        updateStatus {
                            it.copy(
                                isRunning = false,
                                isRealGameMode = false,
                                isLearning = false,
                                realLoopHint = lastControlStopReason ?: "تعذر حفظ نقطة استعادة النموذج."
                            )
                        }
                        break
                    }
                    // The optimizer update and model checkpoint are now durable; retire
                    // the corresponding transition journal only after that checkpoint succeeds.
                    memoryStore.savePendingTransitions(activeGid, net.totalTrainSteps, emptyList())
                    // Record each genuine online optimizer update separately from experience storage.
                    // Audit failure must not invalidate already-checkpointed model weights.
                    runCatching {
                        memoryStore.recordAudit(
                            LearningAuditRecord(
                                timestampMs = System.currentTimeMillis(),
                                type = LearningEventType.WEIGHT_TRAINING,
                                gameId = activeGid,
                                step = net.totalTrainSteps,
                                weightL2Delta = step.weightL2Delta,
                                loss = step.trainLoss,
                                reward = pendingSessionExt + pendingSessionInt,
                                note = "online_actor_critic_batch;minimum_batch_size=16"
                            )
                        )
                    }
                    memoryStore.saveControlBindings(activeGid, stepTracker.allBindings())
                    memoryStore.saveDiscoveredStates(activeGid, stepController.exportDiscoveredSignatures())
                    // Persist a non-destructive view of the unfinished observation tail.
                    // Do not close the route at a training checkpoint.
                    persistLearnedSkillPrograms()
                    recordEpisodeOrThrow(
                        EpisodeRecord(
                            timestampMs = System.currentTimeMillis(),
                            gameId = activeGid,
                            episodeIndex = episodeIdx.also { episodeIdx = saturatingCounterAdd(episodeIdx) },
                            totalReward = pendingSessionExt + pendingSessionInt,
                            extrinsicReward = pendingSessionExt,
                            intrinsicReward = pendingSessionInt,
                            explorationCoverage = 0.0f, // No fixed exploration target is defined.
                            enemiesDefeated = 0,
                            itemsCollected = 0,
                            puzzlesSolved = 0,
                            stuckEvents = pendingSessionStuck,
                            steps = pendingSessionSteps,
                            loss = step.trainLoss,
                            weightDelta = step.weightL2Delta,
                            learningType = LearningEventType.WEIGHT_TRAINING,
                            episodeId = pendingSessionId
                        )
                    )
                    clearPendingSession()
                    lastSaveMs = System.currentTimeMillis()
                } else if (System.currentTimeMillis() - lastSaveMs > 20_000L && pendingSessionSteps > 0) {
                    memoryStore.saveControlBindings(activeGid, stepTracker.allBindings())
                    memoryStore.saveDiscoveredStates(activeGid, stepController.exportDiscoveredSignatures())
                    // Persist a non-destructive view of the unfinished observation tail.
                    // Do not close the route at a periodic checkpoint.
                    persistLearnedSkillPrograms()
                    recordEpisodeOrThrow(
                        EpisodeRecord(
                            timestampMs = System.currentTimeMillis(),
                            gameId = activeGid,
                            episodeIndex = episodeIdx.also { episodeIdx = saturatingCounterAdd(episodeIdx) },
                            totalReward = pendingSessionExt + pendingSessionInt,
                            extrinsicReward = pendingSessionExt,
                            intrinsicReward = pendingSessionInt,
                            explorationCoverage = 0.0f, // No fixed exploration target is defined.
                            enemiesDefeated = 0,
                            itemsCollected = 0,
                            puzzlesSolved = 0,
                            stuckEvents = pendingSessionStuck,
                            steps = pendingSessionSteps,
                            loss = 0.0,
                            weightDelta = 0.0,
                            learningType = LearningEventType.EXPERIENCE_STORAGE,
                            episodeId = pendingSessionId
                        )
                    )
                    clearPendingSession()
                    lastSaveMs = System.currentTimeMillis()
                }

                val climbTag = if (step.climbAssistTriggered) " | تسلق/تجاوز تلقائي" else ""
                val objectiveTag = when (stepCoordinator?.guidance()?.activeObjective) {
                    com.amgai.gamecore.QuestObjectiveKind.NAVIGATE -> "المهمة: تنقل إلى الهدف"
                    com.amgai.gamecore.QuestObjectiveKind.DEFEAT -> "المهمة: قتال"
                    com.amgai.gamecore.QuestObjectiveKind.INTERACT -> "المهمة: تفاعل"
                    com.amgai.gamecore.QuestObjectiveKind.COLLECT -> "المهمة: جمع"
                    com.amgai.gamecore.QuestObjectiveKind.INVESTIGATE -> "المهمة: تحقيق"
                    com.amgai.gamecore.QuestObjectiveKind.UNLOCK -> "المهمة: فتح"
                    com.amgai.gamecore.QuestObjectiveKind.PREREQUISITE -> "المهمة: البحث عن المتطلب السابق"
                    com.amgai.gamecore.QuestObjectiveKind.EXPLORE, null -> "استكشاف تلقائي"
                }
                updateStatus {
                    it.copy(
                        isRunning = true,
                        isRealGameMode = true,
                        isLearning = realGameTrainEnabled,
                        lastActionAr = step.action.labelAr,
                        lastPolicyActionAr = step.policyAction?.labelAr ?: "لا يوجد قرار (الدورة متوقفة)",
                        policyDecisionActive = step.policyAction != null,
                        lastPolicyActionExecuted = step.policyActionExecuted,
                        lastWeightUpdate = step.trainedNow,
                        lastReward = pendingSessionExt + pendingSessionInt,
                        lastVisualDelta = step.visualDelta,
                        lastFrameAgeMs = step.frameAgeMs,
                        realGesturesDispatched = stepController.totalDispatchedGestures,
                        realOnlineTrainBatches = stepController.totalOnlineTrainBatches,
                        learnedSkillCount = learnedSkillLibrary.size(),
                        discoveredStatesCount = stepController.discoveredStatesCount(),
                        climbAssistsCount = stepController.totalClimbAssists,
                        explorationPct = 0, // Discovery is reported as an unbounded count, not target completion.
                        totalTrainSteps = net.totalTrainSteps,
                        lastLoss = net.lastLoss,
                        weightGeneration = net.generationTag,
                        realLoopHint = "تحكم نشط | Δ: ${"%.3f".format(Locale.US, step.visualDelta)} | تكيفات: ${stepController.totalAdaptations} | $objectiveTag$climbTag"
                    )
                }

                delay(140L)
            }
        }
        return true to "تم تشغيل حلقة اللعب الحقيقي بنجاح."
    }

    @Synchronized
    fun stopRealGameLoop() {
        val jobToStop = realGameJob ?: return
        synchronized(networkLock) {
            if (stoppingRealGameLoop) return
            stoppingRealGameLoop = true
            jobToStop.cancel()
        }

        // Finalize only after the gameplay coroutine has fully exited. This prevents
        // a late step from racing with reward counters being flushed/reset below.
        runtimeScope.launch {
            var sessionFinalized = false
            try {
                jobToStop.cancelAndJoin()
                synchronized(networkLock) {
                    val activeGameId = currentControlGameId
                    // The pending counters belong to the game that produced them, which
                    // may differ from the foreground game if shutdown races a game switch.
                    val finalGameId = pendingSessionGameId.ifBlank { activeGameId }
                    val finalController = realGameController
                    val finalTracker = controlTracker
                    val net = ModelEngineRegistry.getCoreNetworkIfLoaded()
                    if (finalController.pendingTransitionsCount() > 0 &&
                        (!realGameTrainEnabled || net == null || blockFinalFlushAfterJournalFailure)
                    ) {
                        // Do not train or finalize a batch after its durable journal write failed.
                        // Keep the episode pending so startup can retry persistence first.
                        persistPendingSession(finalGameId)
                        runCatching {
                            memoryStore.savePendingTransitions(
                                finalGameId,
                                net?.totalTrainSteps ?: 0L,
                                finalController.exportPendingTransitions()
                            )
                        }
                        throw IllegalStateException(
                            when {
                                blockFinalFlushAfterJournalFailure ->
                                    "تعذر حفظ سجل انتقالات التعلم؛ أُبقيت الدفعة معلّقة دون تدريب إضافي."
                                !realGameTrainEnabled ->
                                    "هناك انتقالات سياسة غير مدرّبة؛ أبقِ التدريب مفعلاً ثم أوقف الجلسة لحفظها."
                                else ->
                                    "هناك انتقالات غير مدرّبة ولا يوجد نموذج نشط؛ بقيت الجلسة معلّقة للحفاظ عليها."
                            }
                        )
                    }
                    var trained = false
                    var loss = 0.0
                    var delta = 0.0
                    // Never flush a controller's training batch into a different game's episode.
                    if (net != null && pendingSessionSteps > 0 && finalGameId == activeGameId) {
                        val result = finalController.flushTrainingBatch(net, realGameTrainEnabled)
                        trained = result.first
                        loss = result.second
                        delta = result.third
                    }


                    // Persist every dependent artifact before removing the recovery journal.
                    // If the process dies during these writes, startup can safely retry the
                    // already-committed episode and finish the remaining persistence work.
                    memoryStore.saveControlBindings(activeGameId, finalTracker.allBindings())
                    memoryStore.saveDiscoveredStates(activeGameId, finalController.exportDiscoveredSignatures())
                    learnedSkillLibrary.flushPending(finalGameId)
                    persistLearnedSkillPrograms()
                    if (net != null) {
                        val checkpointSaved = runCatching { CheckpointIO.save(net, activeModelFile) }.isSuccess
                        if (!checkpointSaved) {
                            throw IllegalStateException("تعذر حفظ نقطة استعادة النموذج.")
                        }
                    }
                    if (finalController.pendingTransitionsCount() == 0) {
                        memoryStore.savePendingTransitions(finalGameId, net?.totalTrainSteps ?: 0L, emptyList())
                    } else {
                        memoryStore.savePendingTransitions(finalGameId, net?.totalTrainSteps ?: 0L, finalController.exportPendingTransitions())
                    }
                    if (trained && net != null) {
                        // Include the final partial batch in the durable audit trail too.
                        memoryStore.recordAudit(
                            LearningAuditRecord(
                                timestampMs = System.currentTimeMillis(),
                                type = LearningEventType.WEIGHT_TRAINING,
                                gameId = finalGameId,
                                step = net.totalTrainSteps,
                                weightL2Delta = delta,
                                loss = loss,
                                reward = pendingSessionExt + pendingSessionInt,
                                note = "session_stop_batch_flush;checkpoint_saved=true"
                            )
                        )
                    }
                    // Commit the episode only after all artifacts it depends on are durable.
                    // The stable session id makes a retry safe if clearing the journal fails.
                    if (pendingSessionSteps > 0) {
                        recordEpisodeOrThrow(
                            EpisodeRecord(
                                timestampMs = System.currentTimeMillis(),
                                gameId = finalGameId,
                                episodeIndex = saturatingCounterAdd(memoryStore.loadOrCreateProfile(finalGameId).episodesPlayed),
                                totalReward = pendingSessionExt + pendingSessionInt,
                                extrinsicReward = pendingSessionExt,
                                intrinsicReward = pendingSessionInt,
                                explorationCoverage = 0.0f,
                                enemiesDefeated = 0,
                                itemsCollected = 0,
                                puzzlesSolved = 0,
                                stuckEvents = pendingSessionStuck,
                                steps = pendingSessionSteps,
                                loss = if (trained) loss else 0.0,
                                weightDelta = if (trained) delta else 0.0,
                                learningType = if (trained) LearningEventType.WEIGHT_TRAINING
                                    else LearningEventType.EXPERIENCE_STORAGE,
                                episodeId = pendingSessionId
                            )
                        )
                    }

                    clearPendingSession()
                    sessionFinalized = true
                }
                lastControlStopReason = "أوقفه المستخدم يدوياً"
                updateStatus {
                    it.copy(
                        isRunning = false,
                        isRealGameMode = false,
                        isLearning = false,
                        realLoopHint = "تم إيقاف التحكم وحفظ الجلسة والمهارات والمعايرة."
                    )
                }
            } catch (t: Throwable) {
                val message = t.message ?: t.javaClass.simpleName
                lastControlStopReason = "تعذر إكمال حفظ جلسة اللعب: $message"
                updateStatus {
                    it.copy(
                        isRunning = false,
                        isRealGameMode = false,
                        isLearning = false,
                        hasProblem = true,
                        problemMessage = lastControlStopReason.orEmpty(),
                        realLoopHint = "توقف التحكم، لكن حدث خطأ أثناء حفظ بيانات الجلسة."
                    )
                }
            } finally {
                realGameJob = null
                stoppingRealGameLoop = false
                if (sessionFinalized) scheduleEvolutionAfterSession()
            }
        }
    }

    /** Run sandbox evolution only after a durable gameplay-session commit. */
    private fun scheduleEvolutionAfterSession() {
        val now = System.currentTimeMillis()
        if (evolutionJob?.isActive == true || now - lastEvolutionAtMs < evolutionCooldownMs) return
        lastEvolutionAtMs = now
        evolutionJob = runtimeScope.launch {
            try {
                synchronized(networkLock) {
                    if (realGameJob?.isActive == true || stoppingRealGameLoop) return@synchronized
                    val net = ModelEngineRegistry.getCoreNetworkIfLoaded() ?: return@synchronized
                    val factories = listOf<() -> GameEnvironment>(
                        { OpenWorldArenaSim() },
                        { PlatformPuzzleSim() },
                        { TacticalArenaSim() }
                    )
                    updateStatus { it.copy(realLoopHint = "تطور ذاتي: تقييم نسخة مرشحة في بيئات محاكاة معزولة…") }
                    val result = evolutionSystem.evolveOneGeneration(
                        activeNetwork = net,
                        envFactories = factories,
                        evalSeeds = listOf(101L, 202L, 303L),
                        allowCandidateTraining = true
                    )
                    if (result.promoted) {
                        CheckpointIO.save(net, activeModelFile)
                    }
                    updateStatus {
                        it.copy(
                            totalTrainSteps = net.totalTrainSteps,
                            lastLoss = net.lastLoss,
                            weightGeneration = net.generationTag,
                            realLoopHint = if (result.promoted)
                                "اكتمل التطور الذاتي وقُبل التحسن وحُفظ النموذج."
                            else "اكتمل تقييم التطور؛ احتُفظ بالنموذج السابق لأنه أفضل."
                        )
                    }
                }
            } catch (t: Throwable) {
                updateStatus {
                    it.copy(realLoopHint = "تأجل التطور الذاتي بسبب خطأ آمن: ${t.message ?: t.javaClass.simpleName}")
                }
            }
        }
    }

    fun ensureCoreNetworkLoaded(): AmgaiNetwork {
        return try {
            val net = ModelEngineRegistry.acquireCoreNetwork(estimatedRamMb = 24) {
                // Priority 1: saved active user checkpoint
                if (activeModelFile.exists()) {
                    runCatching { CheckpointIO.loadWithBackup(activeModelFile) }.getOrNull()?.let { return@acquireCoreNetwork it }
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

    fun saveActiveCheckpoint(): Boolean {
        if (!::memoryStore.isInitialized || !::learnedSkillLibrary.isInitialized ||
            !::controlTracker.isInitialized
        ) return false

        return synchronized(networkLock) {
            // Activity pause is a persistence boundary, not a gameplay boundary:
            // snapshot unfinished routes and policy transitions without flushing or splitting them.
            val net = ModelEngineRegistry.getCoreNetworkIfLoaded()
            val memorySaved = runCatching {
                val gameId = currentControlGameId
                if (pendingSessionSteps > 0) {
                    persistPendingSession(pendingSessionGameId.ifBlank { gameId })
                }
                if (net != null && ::realGameController.isInitialized &&
                    realGameController.pendingTransitionsCount() > 0
                ) {
                    // Pending transitions belong to the session that produced them,
                    // not necessarily the game currently selected in the foreground.
                    // Never write an empty journal here: a prior optimizer update may
                    // already have cleared RAM while its new checkpoint is still pending.
                    val transitionGameId = pendingSessionGameId.ifBlank { gameId }
                    memoryStore.savePendingTransitions(
                        transitionGameId,
                        net.totalTrainSteps,
                        realGameController.exportPendingTransitions()
                    )
                }
                memoryStore.saveControlBindings(gameId, controlTracker.allBindings())
                if (::realGameController.isInitialized) {
                    memoryStore.saveDiscoveredStates(
                        gameId,
                        realGameController.exportDiscoveredSignatures()
                    )
                }
                persistLearnedSkillPrograms()
                true
            }.getOrDefault(false)

            val modelSaved = if (net != null) {
                runCatching {
                    CheckpointIO.save(net, activeModelFile)
                    true
                }.getOrDefault(false)
            } else false
            memorySaved && modelSaved
        }
    }

    fun addStatusListener(listener: (RobotStatus) -> Unit) {
        listeners.add(listener)
        listener(status)
    }

    fun removeStatusListener(listener: (RobotStatus) -> Unit) {
        listeners.remove(listener)
    }

    fun updateStatus(block: (RobotStatus) -> RobotStatus) {
        val next = synchronized(statusLock) {
            val updated = block(status)
            status = updated
            updated
        }
        listeners.forEach { it(next) }
    }

    fun handleTrimMemory(level: Int) {
        saveActiveCheckpoint()
        if (::memoryStore.isInitialized && ::controlTracker.isInitialized) {
            synchronized(networkLock) {
                val activeGameId = currentControlGameId
                if (pendingSessionSteps > 0) {
                    persistPendingSession(pendingSessionGameId.ifBlank { activeGameId })
                }
                // Capture the game id, bindings, and discovered states under the same lock
                // used by foreground-game replacement, so snapshots cannot cross game ids.
                memoryStore.saveControlBindings(activeGameId, controlTracker.allBindings())
                if (::realGameController.isInitialized) {
                    memoryStore.saveDiscoveredStates(activeGameId, realGameController.exportDiscoveredSignatures())
                    // Memory pressure is not a gameplay boundary; snapshot without closing the route.
                    persistLearnedSkillPrograms()
                }
            }
        }
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
            // Unload optional heavy adapters first to keep the core AI alive within RAM budget
            ModelEngineRegistry.unloadOptionalEngine(ModelEngineRegistry.OPTIONAL_QWEN3_VL_ID)
        }
    }

    val deviceMemoryDirectory: String
        get() = if (::memoryStore.isInitialized) memoryStore.rootDir.absolutePath else ""

    fun verifyDeviceMemoryStorage(): Boolean =
        ::memoryStore.isInitialized && memoryStore.verifyStorageWritable()

    /** Immediately commits the current game knowledge and model checkpoint to app-private phone storage. */
    fun saveDeviceMemoryNow(): Pair<Boolean, String> {
        if (!::memoryStore.isInitialized || !::controlTracker.isInitialized) {
            return false to "ذاكرة الجهاز لم تتهيأ بعد."
        }
        return runCatching {
            synchronized(networkLock) {
                val gameId = currentControlGameId
                if (pendingSessionSteps > 0) {
                    persistPendingSession(pendingSessionGameId.ifBlank { gameId })
                }
                memoryStore.saveControlBindings(gameId, controlTracker.allBindings())
                if (::realGameController.isInitialized) {
                    memoryStore.saveDiscoveredStates(gameId, realGameController.exportDiscoveredSignatures())
                }
                persistLearnedSkillPrograms()
                val net = ModelEngineRegistry.getCoreNetworkIfLoaded()
                if (net != null && ::realGameController.isInitialized &&
                    realGameController.pendingTransitionsCount() > 0
                ) {
                    // A manual memory save must include any untrained policy batch
                    // under the game id that produced the pending session.
                    // Preserve an existing journal when RAM is empty; it may represent
                    // an optimizer update whose checkpoint has not yet been committed.
                    val transitionGameId = pendingSessionGameId.ifBlank { gameId }
                    memoryStore.savePendingTransitions(
                        transitionGameId,
                        net.totalTrainSteps,
                        realGameController.exportPendingTransitions()
                    )
                }
                if (net != null) CheckpointIO.save(net, activeModelFile)
                check(memoryStore.verifyStorageWritable()) { "تعذر التحقق من الكتابة إلى تخزين الهاتف." }
            }
            true to "حُفظت ذاكرة AMGAI الحالية على الهاتف."
        }.getOrElse { false to "فشل حفظ ذاكرة الهاتف: ${it.message ?: it.javaClass.simpleName}" }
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
        val restoreFailure = runCatching {
            FirebaseAccountSync.applyPendingRestore(this)
        }.exceptionOrNull()
        AmgaiRuntime.init(this)
        restoreFailure?.let { error ->
            val hint = "تعذرت استعادة النسخة الاحتياطية؛ بقي ملف الاستعادة محفوظًا ولم تُطبّق بياناته. " +
                (error.message ?: error.javaClass.simpleName)
            AmgaiRuntime.updateStatus {
                it.copy(hasProblem = true, problemMessage = hint, realLoopHint = hint)
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
            AmgaiRuntime.handleTrimMemory(level)
        }
    }
}

package com.amgai.core

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.text.InputType
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.amgai.aicore.LearningEventType
import com.amgai.aicore.Transition
import com.amgai.devengine.CodeLanguage
import com.amgai.gamecore.GameModConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.random.Random

/**
 * Main RTL Arabic Material 3 dashboard hosting all AMGAI capabilities:
 *  - Autonomous Play & Live Multi-Game Arena
 *  - Experience Memory & Autonomous Evolution
 *  - Autonomous Development Engine & Local APK Builder
 *  - Safe Sandbox Game Modifier (allowlisted owned games only)
 *  - Arabic/English Voice & Chat Command Center
 *  - Diagnostics & Safe Auto-Repair
 */
class MainActivity : AppCompatActivity() {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var playJob: Job? = null
    private lateinit var voiceManager: VoiceCommandManager

    private lateinit var contentContainer: LinearLayout
    private lateinit var headerStatusTv: TextView
    private var currentTab = 0
    private val accountSync by lazy { FirebaseAccountSync(applicationContext) }

    private var selectedGameId = "sandbox_open_world"
    private var liveArenaView: ArenaView? = null
    private var arenaStatsTv: TextView? = null
    private var trainWhilePlaying = true
    private var lastModBackupId: String? = null
    private val chatHistory = mutableListOf<String>()
    private val conversationEngine = GameConversationEngine()

    private val captureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val svc = Intent(this, ScreenCaptureService::class.java).apply {
                putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenCaptureService.EXTRA_DATA_INTENT, result.data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svc) else startService(svc)
            // Consent only starts the capture service; analysis is active only
            // after ScreenCaptureService publishes its first valid frame.
            AmgaiRuntime.updateStatus {
                it.copy(
                    isAnalyzingScene = false,
                    realLoopHint = "بانتظار أول إطار صالح من الشاشة…"
                )
            }
        }
    }

    private val audioPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) voiceManager.startListening()
    }

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        captureLauncher.launch(mgr.createScreenCaptureIntent())
    }

    private var realLoopStatusTv: TextView? = null
    private var selectedRealProfileId = "genshin_impact"

    private val statusListener: (RobotStatus) -> Unit = { st ->
        runOnUiThread {
            val modeLabel = if (st.isRealGameMode) "تحكم حقيقي" else if (st.isRunning) "محاكاة" else "متوقف"
            headerStatusTv.text = "الحالة: $modeLabel | الإصدار: ${st.weightGeneration} | تدريب: ${st.totalTrainSteps} | ${st.activeGameName}"
            realLoopStatusTv?.text = buildRealLoopSummary(st)
        }
    }

    private fun buildRealLoopSummary(st: RobotStatus): String = buildString {
        appendLine("التقاط الشاشة: ${if (AmgaiRuntime.screenCaptureActive) "متصل ✓" else "غير مفعّل ✗"} | الوصول: ${if (AmgaiRuntime.accessibilityConnected) "متصل ✓" else "غير مفعّل ✗"}")
        appendLine("الحزمة المكتشفة: ${st.detectedPackage.ifBlank { "—" }} | ملف التحكم: ${AmgaiRuntime.currentControlGameId}")
        appendLine("الإيماءات المُرسلة: ${st.realGesturesDispatched} | دفعات التدريب الحي: ${st.realOnlineTrainBatches} | Δ: ${"%.3f".format(Locale.US, st.lastVisualDelta)} | إطار: ${st.lastFrameAgeMs}ms")
        appendLine("قرار AMGAI: ${if (st.policyDecisionActive) st.lastPolicyActionAr else "بانتظار قرار"} | الفعل المنفذ: ${st.lastActionAr}")
        appendLine("مطابقة الفعل لقرار الشبكة: ${if (st.lastPolicyActionExecuted) "نعم" else "لا/لم ينفذ"} | تحديث الأوزان في آخر دورة: ${if (st.lastWeightUpdate) "نعم" else "لا"}")
        appendLine("تكيفات الأزرار: ${AmgaiRuntime.realGameController.totalAdaptations} | تسلق تلقائي: ${st.climbAssistsCount} | إطارات مهملة: ${AmgaiRuntime.realGameController.totalStaleOutcomesSkipped}")
        appendLine("حالات جديدة مكتشفة: ${AmgaiRuntime.realGameController.discoveredStatesCount()}")
        append(st.realLoopHint)
    }

    private fun requestScreenCaptureWithNotifPerm() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        captureLauncher.launch(mgr.createScreenCaptureIntent())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AmgaiRuntime.init(applicationContext)
        voiceManager = VoiceCommandManager(
            context = this,
            onCommandText = { cmd -> handleChatCommand(cmd, speakReply = true) },
            onStatusMessage = { msg ->
                chatHistory.add("• $msg")
                if (currentTab == 4) renderCurrentTab()
            }
        )
        chatHistory.add("مرحباً! أنا AMGAI، نموذجك الذكي المستقل. قل أو اكتب: ابدأ، توقف، تدريب، تطور، تقرير، تشخيص، أنشئ تطبيق.")
        buildRootUi()
        AmgaiRuntime.addStatusListener(statusListener)
        renderCurrentTab()
    }

    override fun onPause() {
        voiceManager.stopListening()
        super.onPause()
        AmgaiRuntime.saveActiveCheckpoint()
    }

    override fun onDestroy() {
        playJob?.cancel()
        AmgaiRuntime.removeStatusListener(statusListener)
        voiceManager.release()
        uiScope.cancel()
        super.onDestroy()
    }

    private fun buildRootUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setBackgroundColor(Color.parseColor("#0B1220"))
            setPadding(dp(12), dp(12), dp(12), dp(8))
        }

        // Header
        val header = makeCard("#131D31", "#38BDF8").apply {
            val title = TextView(this@MainActivity).apply {
                text = "AMGAI — الذكاء الاصطناعي المستقل متعدد الألعاب"
                textSize = 16f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#38BDF8"))
            }
            headerStatusTv = TextView(this@MainActivity).apply {
                textSize = 11.5f
                setTextColor(Color.parseColor("#CBD5E1"))
                setPadding(0, dp(4), 0, 0)
                text = "جارٍ التحميل..."
            }
            addView(title)
            addView(headerStatusTv)
        }
        root.addView(header)

        // Tab Bar
        val tabsScroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(0, dp(8), 0, dp(8))
        }
        val tabRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val labels = listOf("الرئيسية واللعب", "التطور والذاكرة", "التطوير وAPK", "تعديل تجريبي", "الصوت والمحادثة", "التشخيص", "الحساب والمزامنة", "مختبر التطبيقات")
        labels.forEachIndexed { idx, label ->
            val b = Button(this).apply {
                text = label
                textSize = 11.5f
                isAllCaps = false
                setTextColor(Color.WHITE)
                background = roundedBg(if (idx == currentTab) "#0284C7" else "#1B2842", 16)
                setPadding(dp(12), dp(6), dp(12), dp(6))
                setOnClickListener {
                    if (idx == 7) {
                        startActivity(Intent(this@MainActivity, InstalledAppLabActivity::class.java))
                        return@setOnClickListener
                    }
                    currentTab = idx
                    for (i in 0 until tabRow.childCount) {
                        (tabRow.getChildAt(i) as? Button)?.background =
                            roundedBg(if (i == idx) "#0284C7" else "#1B2842", 16)
                    }
                    renderCurrentTab()
                }
            }
            tabRow.addView(b, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) })
        }
        tabsScroll.addView(tabRow)
        root.addView(tabsScroll)

        // Scrollable Body
        val scroll = ScrollView(this).apply { isFillViewport = true }
        contentContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(24))
        }
        scroll.addView(contentContainer)
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    private fun renderCurrentTab() {
        contentContainer.removeAllViews()
        liveArenaView = null
        arenaStatsTv = null
        realLoopStatusTv = null
        when (currentTab) {
            0 -> renderHomeTab()
            1 -> renderEvolutionTab()
            2 -> renderDevTab()
            3 -> renderModTab()
            4 -> renderVoiceTab()
            5 -> renderDiagnosticsTab()
            6 -> renderAccountTab()
        }
    }

    private fun renderHomeTab() {
        val net = AmgaiRuntime.ensureCoreNetworkLoaded()
        contentContainer.addView(makeCard("#131D31", "#24324D").apply {
            addView(sectionTitle("حالة النموذج المخصص (أوزان من الصفر)"))
            addView(bodyText(
                "الإصدار: ${net.config.version} (${net.generationTag})\n" +
                    "عدد المعاملات: ${net.parameterCount()} (Conv2d + LayerNorm + GRU + Actor-Critic + Curiosity)\n" +
                    "Qwen3-VL كنواة أساسية: لا\n" +
                    "خطوات تدريب الأوزان: ${net.totalTrainSteps} | مسافة L2: ${"%.4f".format(Locale.US, net.cumulativeWeightDelta)}\n" +
                    "الذاكرة المستخدمة: ${AmgaiRuntime.usedHeapMb()}MB / ${AmgaiRuntime.maxHeapMb()}MB"
            ))
        })

        // REAL ANDROID GAMES CLOSED-LOOP CONTROL (MediaProjection -> SceneAnalyzer -> AmgaiNetwork -> Accessibility)
        contentContainer.addView(makeCard("#131D31", "#10B981").apply {
            addView(sectionTitle("1. التحكم الفعلي بألعاب Android (MediaProjection + Accessibility)"))
            val rStatus = bodyText(buildRealLoopSummary(AmgaiRuntime.status))
            realLoopStatusTv = rStatus
            addView(rStatus)

            val profRow = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL }
            val realProfiles = listOf(
                "genshin_impact" to "Genshin (قراءة/تحكم فقط)",
                AmgaiRuntime.currentControlGameId.takeIf { it.startsWith("auto_") }?.let { it to "اللعبة المكتشفة" } ?: ("sandbox_open_world" to "ملف افتراضي")
            )
            realProfiles.forEach { (pid, label) ->
                profRow.addView(makeActionBtn(label, if (pid == selectedRealProfileId) "#059669" else "#1B2842") {
                    selectedRealProfileId = pid
                    AmgaiRuntime.pluginRegistry.getById(pid)?.let { AmgaiRuntime.onForegroundGameChanged(it) }
                    renderCurrentTab()
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(4) })
            }
            addView(profRow)

            val r1 = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL }
            r1.addView(makeActionBtn("أيقونة الروبوت العائمة", "#0284C7") { launchRobotOverlay() },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
            r1.addView(makeActionBtn("إعدادات الوصول", "#4F46E5") {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(r1)

            addView(makeActionBtn("تفعيل التقاط الشاشة (MediaProjection)", "#7C3AED") {
                requestScreenCaptureWithNotifPerm()
            })

            val chkRealTrain = CheckBox(this@MainActivity).apply {
                text = "تفعيل التدريب الفعلي للأوزان أثناء التحكم الحقيقي (Backprop + Adam)"
                isChecked = AmgaiRuntime.realGameTrainEnabled
                setTextColor(Color.parseColor("#E2E8F0"))
                textSize = 11.5f
                setOnCheckedChangeListener { _, checked -> AmgaiRuntime.realGameTrainEnabled = checked }
            }
            addView(chkRealTrain)

            val ctrlRow = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL }
            ctrlRow.addView(makeActionBtn("بدء التحكم الحقيقي", "#059669") {
                stopAutonomousPlay() // Avoid competing with sandbox loop
                val (_, msg) = AmgaiRuntime.startRealGameLoop(selectedRealProfileId)
                rStatus.text = buildRealLoopSummary(AmgaiRuntime.status) + "\n$msg"
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
            ctrlRow.addView(makeActionBtn("إيقاف التحكم الحقيقي", "#E11D48") {
                AmgaiRuntime.stopRealGameLoop()
                rStatus.text = buildRealLoopSummary(AmgaiRuntime.status)
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(ctrlRow)

            addView(makeActionBtn("إعادة ضبط معايرة الأزرار للعبة الحالية", "#475569") {
                AmgaiRuntime.resetControlBindingsForActiveGame()
                rStatus.text = buildRealLoopSummary(AmgaiRuntime.status) + "\nتمت إعادة ضبط الإحداثيات الافتراضية وحفظها."
            })
        })

        // Multi-game SANDBOX selector
        contentContainer.addView(makeCard("#131D31", "#24324D").apply {
            addView(sectionTitle("2. بيئات المحاكاة الداخلية للتدريب الآمن (Sandbox)"))
            val row = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL }
            val games = listOf(
                "sandbox_open_world" to "عالم مفتوح",
                "sandbox_platform_puzzle" to "منصات وألغاز",
                "sandbox_tactical_arena" to "ساحة قتال"
            )
            games.forEach { (id, title) ->
                row.addView(makeActionBtn(title, if (id == selectedGameId) "#059669" else "#1B2842") {
                    selectedGameId = id
                    AmgaiRuntime.updateStatus {
                        it.copy(
                            activeGameId = id,
                            activeGameName = title
                        )
                    }
                    renderCurrentTab()
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(4)
                })
            }
            addView(row)
        })

        // Live Sandbox Arena View
        val arenaCard = makeCard("#131D31", "#38BDF8")
        arenaCard.addView(sectionTitle("ساحة المحاكاة المباشرة (للتدريب والتقييم الآمن)"))
        val arena = ArenaView(this)
        liveArenaView = arena
        arenaCard.addView(arena, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(200)).apply {
            topMargin = dp(6)
        })
        AmgaiRuntime.lastFramePixels?.let { arena.renderFrame(it, AmgaiRuntime.lastFrameWidth, AmgaiRuntime.lastFrameHeight) }

        val statsTv = bodyText("ملاحظة: هذه الساحة للتدريب التجريبي الآمن وليست تحكماً بلعبة خارجية.")
        arenaStatsTv = statsTv
        arenaCard.addView(statsTv)

        val chkTrain = CheckBox(this).apply {
            text = "تفعيل التدريب الفعلي للأوزان أثناء المحاكاة (Backprop + Adam)"
            isChecked = trainWhilePlaying
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 11.5f
            setOnCheckedChangeListener { _, checked -> trainWhilePlaying = checked }
        }
        arenaCard.addView(chkTrain)

        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnRow.addView(makeActionBtn("بدء المحاكاة", "#0284C7") { startAutonomousPlay() },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        btnRow.addView(makeActionBtn("إيقاف المحاكاة", "#E11D48") { stopAutonomousPlay() },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        arenaCard.addView(btnRow)
        contentContainer.addView(arenaCard)
    }

    private fun startAutonomousPlay() {
        if (playJob?.isActive == true) return
        if (AmgaiRuntime.isRealGameLoopRunning()) {
            AmgaiRuntime.stopRealGameLoop()
        }
        val env = AmgaiRuntime.activeEnvironments[selectedGameId] ?: return
        val net = AmgaiRuntime.ensureCoreNetworkLoaded()
        AmgaiRuntime.updateStatus {
            it.copy(isRunning = true, isLearning = trainWhilePlaying, isAnalyzingScene = true, activeGameId = selectedGameId)
        }
        playJob = uiScope.launch(Dispatchers.Default) {
            val analyzer = AmgaiRuntime.sceneAnalyzer
            val profile = AmgaiRuntime.memoryStore.loadOrCreateProfile(selectedGameId)
            var episodeIdx = profile.episodesPlayed + 1
            while (isActive) {
                var stepOut = env.reset(System.currentTimeMillis() and 0xFFFF)
                var hidden = net.newHiddenState()
                val traj = mutableListOf<Transition>()
                var totalExt = 0.0
                var totalInt = 0.0
                var ticks = 0

                while (isActive && !stepOut.done && ticks < 140) {
                    val analysis = analyzer.analyze(stepOut.frame, stepOut.telemetry)
                    val act = synchronized(AmgaiRuntime.networkLock) {
                        net.act(analysis.observation, hidden, Random, deterministic = false, actionBias = profile.actionBias)
                    }
                    val next = env.step(act.action, act.continuousAction)
                    val nextAnalysis = analyzer.analyze(next.frame, next.telemetry)
                    val intrinsic = synchronized(AmgaiRuntime.networkLock) {
                        net.computeIntrinsicReward(act.latent, act.actionIndex, nextAnalysis.observation, 0.28f)
                    }
                    val visualDelta = analyzer.measureActionEffect(analysis.observation, nextAnalysis.observation)
                    AmgaiRuntime.controlTracker.recordOutcome(act.action, visualDelta, visualDelta > 0.01f)

                    traj.add(
                        Transition(
                            obs = analysis.observation,
                            actionIndex = act.actionIndex,
                            logProb = act.logProb,
                            continuousAction = act.continuousAction,
                            value = act.value,
                            extrinsicReward = next.reward,
                            intrinsicReward = intrinsic,
                            done = next.done,
                            nextObs = nextAnalysis.observation,
                            hiddenIn = hidden
                        )
                    )
                    totalExt += next.reward
                    totalInt += intrinsic
                    hidden = act.hiddenOut
                    stepOut = next
                    ticks++

                    AmgaiRuntime.lastFramePixels = next.frame.pixelsArgb
                    AmgaiRuntime.lastFrameWidth = next.frame.width
                    AmgaiRuntime.lastFrameHeight = next.frame.height
                    AmgaiRuntime.updateStatus {
                        it.copy(
                            lastActionAr = act.action.labelAr,
                            lastReward = totalExt + totalInt,
                            explorationPct = (next.info.explorationCoverage * 100).toInt()
                        )
                    }

                    withContext(Dispatchers.Main) {
                        liveArenaView?.renderFrame(next.frame.pixelsArgb, next.frame.width, next.frame.height)
                        arenaStatsTv?.text =
                            "الفعل: ${act.action.labelAr} | الصحة: ${next.info.health.toInt()} | استكشاف: ${(next.info.explorationCoverage * 100).toInt()}%\n" +
                                "أعداء: ${next.info.enemiesDefeated} | عناصر: ${next.info.itemsCollected} | ألغاز: ${next.info.puzzlesSolved} | عوائق: ${next.info.stuckEvents}\n" +
                                "المكافأة الخارجية: ${"%.2f".format(Locale.US, totalExt)} | الفضول الداخلي: ${"%.2f".format(Locale.US, totalInt)}"
                    }
                    delay(75L)
                }

                // Perform genuine backpropagation + Adam weight update if training enabled
                var wDelta = 0.0
                var loss = 0.0
                val lType = if (trainWhilePlaying && traj.isNotEmpty()) {
                    val res = synchronized(AmgaiRuntime.networkLock) {
                        traj.chunked(32).map { net.trainOnTrajectory(it) }
                    }
                    loss = res.map { it.totalLoss }.average()
                    wDelta = res.sumOf { it.weightL2Delta }
                    LearningEventType.WEIGHT_TRAINING
                } else {
                    LearningEventType.EXPERIENCE_STORAGE
                }

                val info = env.currentMetrics()
                AmgaiRuntime.memoryStore.recordEpisode(
                    com.amgai.evolution.EpisodeRecord(
                        timestampMs = System.currentTimeMillis(),
                        gameId = selectedGameId,
                        episodeIndex = episodeIdx++,
                        totalReward = totalExt + totalInt,
                        extrinsicReward = totalExt,
                        intrinsicReward = totalInt,
                        explorationCoverage = info.explorationCoverage,
                        enemiesDefeated = info.enemiesDefeated,
                        itemsCollected = info.itemsCollected,
                        puzzlesSolved = info.puzzlesSolved,
                        stuckEvents = info.stuckEvents,
                        steps = ticks,
                        loss = loss,
                        weightDelta = wDelta,
                        learningType = lType
                    ),
                    env.discoveredCells()
                )
                AmgaiRuntime.saveActiveCheckpoint()
                AmgaiRuntime.updateStatus {
                    it.copy(
                        totalTrainSteps = net.totalTrainSteps,
                        lastLoss = net.lastLoss,
                        weightGeneration = net.generationTag
                    )
                }
            }
        }
    }

    private fun stopAutonomousPlay() {
        playJob?.cancel()
        playJob = null
        AmgaiRuntime.updateStatus { it.copy(isRunning = false, isLearning = false) }
        AmgaiRuntime.saveActiveCheckpoint()
    }

    private fun renderEvolutionTab() {
        val counts = AmgaiRuntime.memoryStore.summaryCount()
        val resultTv = bodyText("اضغط زر التطور لتقييم الأداء، اختبار نسخة مرشحة في بيئة معزولة، ترقيتها أو التراجع تلقائياً.")

        contentContainer.addView(makeCard("#131D31", "#A78BFA").apply {
            addView(sectionTitle("التمييز الشفاف بين أنواع التعلم"))
            addView(bodyText(
                "• WEIGHT_TRAINING (تدريب حقيقي للأوزان): ${counts[LearningEventType.WEIGHT_TRAINING] ?: 0} سجل\n" +
                    "• POLICY_ADAPTATION (تعديل تفضيلات السياسة): ${counts[LearningEventType.POLICY_ADAPTATION] ?: 0} سجل\n" +
                    "• EXPERIENCE_STORAGE (حفظ خبرات فقط): ${counts[LearningEventType.EXPERIENCE_STORAGE] ?: 0} سجل"
            ))
        })

        contentContainer.addView(makeCard("#131D31", "#38BDF8").apply {
            addView(sectionTitle("نظام التطور التلقائي (Autonomous Evolution)"))
            addView(makeActionBtn("تشغيل جيل تطور آمن (مقارنة + ترقية/تراجع)", "#7C3AED") {
                resultTv.text = "جارٍ تقييم النسخة الأساسية واختبار مرشح معزول..."
                AmgaiRuntime.updateStatus { it.copy(isLearning = true) }
                uiScope.launch(Dispatchers.Default) {
                    val net = AmgaiRuntime.ensureCoreNetworkLoaded()
                    val envs = listOf(
                        { com.amgai.gamecore.OpenWorldArenaSim(maxSteps = 90) },
                        { com.amgai.gamecore.PlatformPuzzleSim(maxSteps = 90) },
                        { com.amgai.gamecore.TacticalArenaSim(maxSteps = 90) }
                    )
                    val g = synchronized(AmgaiRuntime.networkLock) {
                        AmgaiRuntime.evolutionSystem.evolveOneGeneration(
                            activeNetwork = net,
                            envFactories = envs,
                            mutationStd = 0.025f,
                            evalSeeds = listOf(21L, 42L)
                        )
                    }
                    AmgaiRuntime.saveActiveCheckpoint()
                    AmgaiRuntime.updateStatus {
                        it.copy(
                            isLearning = false,
                            totalTrainSteps = net.totalTrainSteps,
                            weightGeneration = net.generationTag
                        )
                    }
                    withContext(Dispatchers.Main) {
                        resultTv.text =
                            "جيل #${g.generation}\n${g.note}\nنقطة الضعف: ${g.weaknessDetected}\nالوحدة المقترحة: ${g.proposedBlueprint}"
                    }
                }
            })
            addView(resultTv)
            val ckpts = AmgaiRuntime.evolutionSystem.listCheckpoints()
            val evoHist = AmgaiRuntime.evolutionSystem.history()
            addView(bodyText("آخر جيل محفوظ: ${AmgaiRuntime.evolutionSystem.currentGeneration()} | سجل الأجيال: ${evoHist.size} | نقاط التفتيش: ${ckpts.size}"))
            addView(makeActionBtn("تراجع يدوي لآخر نقطة تفتيش سابقة", "#475569") {
                val target = ckpts.firstOrNull { it.name != AmgaiRuntime.activeModelFile.name } ?: ckpts.firstOrNull()
                if (target == null) {
                    resultTv.text = "لا توجد نقاط تفتيش محفوظة إضافية للتراجع إليها."
                } else {
                    val net = AmgaiRuntime.ensureCoreNetworkLoaded()
                    val ok = synchronized(AmgaiRuntime.networkLock) {
                        AmgaiRuntime.evolutionSystem.rollbackToCheckpoint(net, target)
                    }
                    if (ok) {
                        AmgaiRuntime.saveActiveCheckpoint()
                        AmgaiRuntime.updateStatus {
                            it.copy(totalTrainSteps = net.totalTrainSteps, weightGeneration = net.generationTag)
                        }
                        resultTv.text = "تم التراجع بنجاح إلى نقطة التفتيش: ${target.name} (الإصدار: ${net.generationTag})"
                    } else {
                        resultTv.text = "تعذر قراءة نقطة التفتيش ${target.name}."
                    }
                }
            })
        })

        contentContainer.addView(makeCard("#131D31", "#10B981").apply {
            addView(sectionTitle("ذاكرة AMGAI الدائمة على الهاتف"))
            val storageReady = AmgaiRuntime.verifyDeviceMemoryStorage()
            val bytes = AmgaiRuntime.memoryStore.storageBytes()
            addView(bodyText(
                "الحالة: ${if (storageReady) "التخزين الداخلي قابل للكتابة" else "تعذر التحقق من التخزين"}\n" +
                    "المجلد: ${AmgaiRuntime.deviceMemoryDirectory}\n" +
                    "حجم ملفات الخبرة: ${"%.2f".format(Locale.US, bytes / (1024.0 * 1024.0))} MB\n" +
                    "المساحة الحرة في الهاتف: ${AmgaiRuntime.freeStorageMb()} MB\n" +
                    "تُحفظ البيانات داخل مساحة التطبيق الخاصة وتُستعاد عند فتحه مجدداً."
            ))
            addView(makeActionBtn("احفظ الذاكرة الآن على الهاتف", "#167B64") {
                uiScope.launch {
                    val result = withContext(Dispatchers.IO) {
                        AmgaiRuntime.saveDeviceMemoryNow()
                    }
                    android.widget.Toast.makeText(
                        this@MainActivity,
                        result.second,
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                    renderCurrentTab()
                }
            })
        })

        contentContainer.addView(makeCard("#131D31", "#24324D").apply {
            addView(sectionTitle("ملفات الخبرة المعزولة لكل لعبة"))
            val known = AmgaiRuntime.memoryStore.listKnownGames()
            if (known.isEmpty()) {
                addView(bodyText("لم تُسجّل حلقات محلية بعد — ابدأ اللعب أو التطور لبناء الذاكرة."))
            } else {
                known.forEach { gid ->
                    val p = AmgaiRuntime.memoryStore.loadOrCreateProfile(gid)
                    addView(bodyText(
                        "▸ $gid: حلقات=${p.episodesPlayed} | أفضل مكافأة=${"%.2f".format(Locale.US, if (p.bestReward.isFinite()) p.bestReward else 0.0)} | " +
                            "أفضل استكشاف=${(p.bestExploration * 100).toInt()}% | ألغاز=${p.totalPuzzlesSolved}"
                    ))
                }
            }
        })
    }

    private fun renderDevTab() {
        val outputTv = bodyText("يمكنك توليد كود بأربع لغات أو إنشاء مشروع Android متكامل وفحص أدوات البناء المحلية.")
        var selectedLang = CodeLanguage.KOTLIN

        contentContainer.addView(makeCard("#131D31", "#38BDF8").apply {
            addView(sectionTitle("محرك البرمجة (Kotlin / Java / JS / Python)"))
            val row = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL }
            CodeLanguage.entries.forEach { lang ->
                row.addView(makeActionBtn(lang.displayName, "#1B2842") {
                    selectedLang = lang
                    val code = AmgaiRuntime.devEngine.generateSnippet(lang, "أداة مساعدة مستقلة", "AmgaiHelper")
                    val report = AmgaiRuntime.devEngine.analyzeCode(code, lang)
                    val target = File(AmgaiRuntime.devEngine.workspaceDir, "AmgaiHelper.${lang.ext}")
                    val (_, saveMsg) = AmgaiRuntime.devEngine.writeFileSafely(target, code, lang)
                    outputTv.text = "اللغة: ${lang.displayName} | آمن: ${report.safeToExecute} | أسطر: ${report.lineCount} | أخطاء: ${report.issues.size}\n$saveMsg\n\n$code"
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(4) })
            }
            addView(row)
        })

        contentContainer.addView(makeCard("#131D31", "#FBBF24").apply {
            addView(sectionTitle("إنشاء تطبيق Android وبناء APK محلياً"))
            val tc = AmgaiRuntime.apkBuilder.probeToolchain()
            addView(bodyText(buildString {
                appendLine("المعمارية: ${tc.deviceArch} | تنفيذ W^X: ${if (tc.wxExecutable) "مسموح ✓" else "مقيّد/غير متاح"}")
                appendLine("مسار المكتبات الأصلية: ${tc.nativeLibraryDir ?: "—"}")
                appendLine("مسار الحزمة المحلية: ${AmgaiRuntime.toolchainDir.absolutePath}")
                appendLine("ToolProvider javac: ${if (tc.inProcessJavacAvailable) "✓" else "✗"} | d8.jar: ${if (tc.d8Jar != null) "✓" else "✗"} | ecj.jar: ${if (tc.ecjJar != null) "✓" else "✗"} | apksigner.jar: ${if (tc.apksignerJar != null) "✓" else "✗"}")
                if (tc.canBuildStandalone || tc.canBuildViaGradle) {
                    append("حالة أدوات البناء: جاهزة (standalone=${tc.canBuildStandalone}, gradle=${tc.canBuildViaGradle})")
                } else {
                    append("حالة أدوات البناء على هذا الهاتف: غير مكتملة (${tc.missingItems.joinToString("، ")})")
                }
            }))

            val etProjName = EditText(this@MainActivity).apply {
                setText("AmgaiUserNotes")
                hint = "اسم المشروع"
                setTextColor(Color.WHITE)
                setHintTextColor(Color.parseColor("#94A3B8"))
            }
            val etPkgName = EditText(this@MainActivity).apply {
                setText("com.amgai.usernotes")
                hint = "اسم الحزمة (Package)"
                setTextColor(Color.WHITE)
                setHintTextColor(Color.parseColor("#94A3B8"))
            }
            addView(etProjName)
            addView(etPkgName)

            addView(makeActionBtn("إنشاء مشروع Android + محاولة بناء APK والتحقق", "#D97706") {
                val projName = etProjName.text.toString().trim().ifBlank { "AmgaiUserNotes" }
                val pkgName = etPkgName.text.toString().trim().ifBlank { "com.amgai.usernotes" }
                AmgaiRuntime.updateStatus { it.copy(isBuildingApk = true) }
                outputTv.text = "جارٍ توليد المشروع وفحص أدوات البناء..."
                uiScope.launch(Dispatchers.IO) {
                    val proj = AmgaiRuntime.devEngine.scaffoldAndroidApp(
                        projectName = projName,
                        packageName = pkgName,
                        appTitleAr = projName,
                        includeDatabase = true,
                        includeTests = true
                    )
                    val apkOut = File(AmgaiRuntime.generatedApksDir, "${projName.lowercase(Locale.ROOT)}.apk")
                    val build = AmgaiRuntime.apkBuilder.buildProject(proj.rootDir, apkOut)
                    if (build.success && build.verification?.isSigned == true) {
                        AmgaiRuntime.lastGeneratedApk = build.apkFile
                    }
                    AmgaiRuntime.memoryStore.recordCreatedProject(
                        proj.projectName, "Java/XML", proj.rootDir.absolutePath,
                        if (build.success) "VERIFIED_APK" else build.mode
                    )
                    AmgaiRuntime.updateStatus { it.copy(isBuildingApk = false) }
                    withContext(Dispatchers.Main) {
                        outputTv.text = buildString {
                            appendLine("المشروع: ${proj.projectName} (${proj.filesCreated.size} ملف) | المسار: ${proj.rootDir.absolutePath}")
                            appendLine("النتيجة: ${if (build.success) "تم بناء APK والتحقق منه ✓" else "لم يكتمل البناء (${build.mode})"}")
                            build.verification?.let {
                                appendLine("التوقيع: signed=${it.isSigned} | verified=${it.signatureVerified} | الحجم: ${it.sizeBytes} بايت")
                                appendLine("التحقق: ${it.reason}")
                            }
                            build.missingToolchainMessage?.let { appendLine(it) }
                            if (build.buildLog.isNotBlank()) {
                                appendLine("\n--- سجل البناء ---")
                                append(build.buildLog.takeLast(1200))
                            }
                        }
                    }
                }
            })
            addView(makeActionBtn("تثبيت آخر APK موثّق وموقّع (مثبّت Android الرسمي)", "#059669") {
                val apk = AmgaiRuntime.lastGeneratedApk
                if (apk == null) {
                    outputTv.text = "لا يوجد ملف APK موثّق وموقّع جاهز للتثبيت بعد."
                } else {
                    val (_, msg) = ApkInstallerHelper.openOfficialInstaller(this@MainActivity, apk)
                    outputTv.text = msg
                }
            })
        })

        contentContainer.addView(makeCard("#131D31", "#24324D").apply {
            addView(sectionTitle("المخرجات البرمجية والسجلات"))
            addView(outputTv)
        })
    }

    private fun renderModTab() {
        val resultTv = bodyText("هذا النظام مخصص فقط للألعاب التجريبية أو المشاريع التي تملك صلاحية تعديلها.")
        val etGems = EditText(this).apply { setText("1000"); setTextColor(Color.WHITE); hint = "الجواهر" }
        val etHp = EditText(this).apply { setText("250"); setTextColor(Color.WHITE); hint = "أقصى صحة" }
        val etDmg = EditText(this).apply { setText("50"); setTextColor(Color.WHITE); hint = "الضرر" }
        val chkInf = CheckBox(this).apply {
            text = "وضع موارد غير محدودة (في اللعبة التجريبية فقط)"
            setTextColor(Color.WHITE)
        }

        contentContainer.addView(makeCard("#131D31", "#34D399").apply {
            addView(sectionTitle("تخصيص لعبة تجريبية مملوكة"))
            addView(bodyText("الجواهر الأولية / أقصى صحة / ضرر الهجوم:"))
            addView(etGems); addView(etHp); addView(etDmg); addView(chkInf)
            addView(makeActionBtn("تطبيق + اختبار التحقق", "#059669") {
                val env = AmgaiRuntime.activeEnvironments["sandbox_open_world"]!!
                val cfg = GameModConfig(
                    gameId = env.gameId,
                    startingGems = etGems.text.toString().toIntOrNull() ?: 500,
                    maxHealth = etHp.text.toString().toFloatOrNull() ?: 200f,
                    attackDamage = etDmg.text.toString().toFloatOrNull() ?: 40f,
                    infiniteResources = chkInf.isChecked,
                    infiniteHealth = chkInf.isChecked
                )
                val res = AmgaiRuntime.modSandbox.applyAndVerify(env, cfg)
                lastModBackupId = res.backupId
                resultTv.text = "مسموح: ${res.allowed} | تم التحقق: ${res.verified}\n${res.summary}"
            })
            addView(makeActionBtn("تراجع لآخر نسخة احتياطية", "#475569") {
                val env = AmgaiRuntime.activeEnvironments["sandbox_open_world"]!!
                val bid = lastModBackupId
                val ok = if (bid != null) AmgaiRuntime.modSandbox.rollback(env, bid) else false
                resultTv.text = if (ok) "تم استرجاع إعدادات اللعبة التجريبية السابقة." else "لا توجد نسخة احتياطية متاحة."
            })
            addView(makeActionBtn("اختبار رفض تعديل الألعاب المحمية (Genshin)", "#E11D48") {
                val protected = object : com.amgai.gamecore.GameEnvironment by AmgaiRuntime.activeEnvironments["sandbox_open_world"]!! {
                    override val gameId = "genshin_impact"
                }
                val denied = AmgaiRuntime.modSandbox.applyAndVerify(protected, GameModConfig("genshin_impact", startingGems = 999999))
                resultTv.text = "مسموح: ${denied.allowed}\n${denied.summary}"
            })
            addView(resultTv)
        })
    }

    private fun renderVoiceTab() {
        val logTv = bodyText(chatHistory.joinToString("\n\n"))
        val input = EditText(this).apply {
            hint = "اكتب أمراً أو سؤالاً..."
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#94A3B8"))
        }

        contentContainer.addView(makeCard("#131D31", "#38BDF8").apply {
            addView(sectionTitle("الصوت والمحادثة والتحكم أثناء اللعب"))
            val row = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(makeActionBtn("تحدث بالميكروفون", "#0284C7") {
                if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    voiceManager.startListening()
                } else {
                    audioPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
            row.addView(makeActionBtn("إرسال النص", "#059669") {
                val txt = input.text.toString().trim()
                if (txt.isNotEmpty()) {
                    input.setText("")
                    handleChatCommand(txt, speakReply = true)
                    logTv.text = chatHistory.joinToString("\n\n")
                }
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(input)
            addView(row)
        })
        contentContainer.addView(makeCard("#131D31", "#24324D").apply {
            addView(sectionTitle("سجل المحادثة"))
            addView(logTv)
        })
    }

    private fun handleChatCommand(raw: String, speakReply: Boolean) {
        chatHistory.add("أنت: $raw")
        val intent = conversationEngine.interpret(raw)
        val reply = when (intent) {
            ConversationIntent.START_REAL_GAME -> {
                stopAutonomousPlay()
                val (_, msg) = AmgaiRuntime.startRealGameLoop(selectedRealProfileId)
                msg
            }
            ConversationIntent.START_SIMULATION -> {
                startAutonomousPlay()
                "تم بدء اللعب والاستكشاف داخل بيئة المحاكاة."
            }
            ConversationIntent.STOP -> {
                stopAutonomousPlay()
                AmgaiRuntime.stopRealGameLoop()
                "تم إيقاف التشغيل وحفظ الأوزان ومعايرة الأزرار."
            }
            ConversationIntent.DIAGNOSTICS -> {
                val issues = DiagnosticsEngine.runFullScan(this).filter { it.severity != "OK" }
                if (issues.isEmpty()) "جميع الفحوصات الأساسية سليمة."
                else "رُصدت ملاحظات: " + issues.joinToString(" | ") { it.title }
            }
            ConversationIntent.EVOLUTION -> {
                currentTab = 1
                renderCurrentTab()
                "انتقلت إلى لوحة التطور التلقائي والذاكرة."
            }
            ConversationIntent.DEVELOPMENT -> {
                currentTab = 2
                renderCurrentTab()
                "انتقلت إلى محرك التطوير وبناء APK."
            }
            ConversationIntent.CONTINUE -> conversationEngine.continueReply(AmgaiRuntime.status)
            ConversationIntent.STATUS -> conversationEngine.contextualStatus(AmgaiRuntime.status)
            ConversationIntent.HELP -> conversationEngine.helpText()
            ConversationIntent.UNKNOWN -> conversationEngine.contextualStatus(AmgaiRuntime.status)
        }
        chatHistory.add("AMGAI: $reply")
        if (speakReply) voiceManager.speak(reply)
        if (currentTab == 4) renderCurrentTab()
    }


    private fun renderAccountTab() {
        val emailInput = EditText(this).apply {
            hint = "البريد الإلكتروني"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#94A3B8"))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
        }
        val passwordInput = EditText(this).apply {
            hint = "كلمة المرور"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#94A3B8"))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val status = bodyText(
            if (accountSync.isSignedIn) "الحساب الحالي: ${accountSync.currentEmail ?: "مسجّل الدخول"}"
            else "لم يتم تسجيل الدخول. أنشئ حساب AMGAI أو سجّل الدخول بحساب موجود."
        )

        fun runAccountTask(task: suspend () -> String) {
            status.text = "جارٍ تنفيذ العملية..."
            uiScope.launch {
                status.text = try {
                    task()
                } catch (error: Throwable) {
                    "تعذر إكمال العملية: ${error.message ?: error.javaClass.simpleName}"
                }
            }
        }

        contentContainer.addView(makeCard("#131D31", "#38BDF8").apply {
            addView(sectionTitle("حساب AMGAI والمزامنة"))
            addView(bodyText(
                "يُستخدم البريد لتسجيل الدخول فقط. كلمة المرور تُرسل مباشرة إلى Firebase Authentication ولا تُحفظ في التطبيق أو قاعدة البيانات. الذاكرة المحلية تعمل دون إنترنت."
            ))
            addView(emailInput)
            addView(passwordInput)
            addView(makeActionBtn("إنشاء حساب بالبريد الإلكتروني", "#0284C7") {
                val email = emailInput.text.toString()
                val password = passwordInput.text.toString()
                runAccountTask {
                    accountSync.register(email, password)
                    "تم إنشاء الحساب وتسجيل الدخول."
                }
            })
            addView(makeActionBtn("تسجيل الدخول", "#059669") {
                val email = emailInput.text.toString()
                val password = passwordInput.text.toString()
                runAccountTask {
                    accountSync.signIn(email, password)
                    "تم تسجيل الدخول: ${accountSync.currentEmail ?: ""}"
                }
            })
            addView(makeActionBtn("إرسال رابط إعادة تعيين كلمة المرور", "#4F46E5") {
                val email = emailInput.text.toString()
                runAccountTask {
                    accountSync.sendPasswordReset(email)
                    "إذا كان البريد مسجلاً، فسيصلك رابط إعادة تعيين كلمة المرور."
                }
            })
            addView(status)
        })

        contentContainer.addView(makeCard("#131D31", "#10B981").apply {
            addView(sectionTitle("النسخة السحابية عبر Firestore"))
            addView(bodyText(
                "تُقسّم نسخة الذاكرة إلى أجزاء صغيرة داخل Firestore، دون Firebase Storage أو خطة Blaze. المزامنة يدوية من هذه الأزرار، وتخضع لحصص Firestore المجانية. الحد الحالي للنسخة السحابية 10 MB."
            ))
            addView(makeActionBtn("رفع الذاكرة إلى Firestore", "#059669") {
                runAccountTask {
                    val bytes = accountSync.uploadMemorySnapshot()
                    "اكتمل حفظ النسخة في Firestore (${bytes / 1024} KB)."
                }
            })
            addView(makeActionBtn("تنزيل النسخة من Firestore", "#0284C7") {
                runAccountTask {
                    val bytes = accountSync.downloadMemorySnapshot()
                    "تم تنزيل النسخة (${bytes / 1024} KB). أعد تشغيل التطبيق لتطبيق الاستعادة."
                }
            })
        })

        contentContainer.addView(makeCard("#131D31", "#F59E0B").apply {
            addView(sectionTitle("النسخ الاحتياطي المحلي على الهاتف"))
            addView(bodyText(
                "تُحفظ نسخة ZIP داخل مساحة التطبيق الخاصة على الهاتف، ولا تحتاج إلى حساب أو إنترنت. الاستعادة تُجهّز أولاً ثم تُطبّق عند إعادة تشغيل التطبيق."
            ))
            addView(makeActionBtn("إنشاء نسخة احتياطية محلية الآن", "#B45309") {
                runAccountTask {
                    val bytes = accountSync.createLocalMemoryBackup()
                    "تم حفظ النسخة محلياً (${bytes / 1024} KB)."
                }
            })
            addView(makeActionBtn("تجهيز استعادة النسخة المحلية", "#92400E") {
                runAccountTask {
                    val bytes = accountSync.stageLocalMemoryRestore()
                    "تم تجهيز النسخة المحلية (${bytes / 1024} KB). أعد تشغيل التطبيق لتطبيق الاستعادة."
                }
            })
        })

        if (accountSync.isSignedIn) {
            contentContainer.addView(makeCard("#131D31", "#475569").apply {
                addView(makeActionBtn("تسجيل الخروج", "#475569") {
                    accountSync.signOut()
                    status.text = "تم تسجيل الخروج. ستبقى بيانات الهاتف المحلية كما هي."
                    renderCurrentTab()
                })
            })
        }
    }

    private fun renderDiagnosticsTab() {
        val repairResultTv = bodyText("الفاحص الداخلي يفحص الذاكرة والنموذج وحارس منع التحميل المزدوج والخدمات وأدوات البناء.")
        contentContainer.addView(makeCard("#131D31", "#38BDF8").apply {
            addView(sectionTitle("الفاحص الداخلي والإصلاح التلقائي الآمن"))
            addView(makeActionBtn("تنفيذ إصلاح تلقائي آمن", "#059669") {
                repairResultTv.text = DiagnosticsEngine.autoRepair()
                renderCurrentTab()
            })
            addView(repairResultTv)
        })

        DiagnosticsEngine.runFullScan(this).forEach { item ->
            val border = when (item.severity) {
                "OK" -> "#34D399"
                "WARN" -> "#FBBF24"
                else -> "#FB7185"
            }
            contentContainer.addView(makeCard("#131D31", border).apply {
                addView(sectionTitle("[${item.severity}] ${item.title}"))
                addView(bodyText("${item.details}\n← ${item.repairHint}"))
            })
        }
    }

    private fun launchRobotOverlay() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        startService(Intent(this, RobotOverlayService::class.java))
    }

    private fun makeCard(bgHex: String, strokeHex: String): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(Color.parseColor(bgHex))
                setStroke(dp(1), Color.parseColor(strokeHex))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }

    private fun sectionTitle(textStr: String): TextView = TextView(this).apply {
        text = textStr
        textSize = 14f
        setTypeface(null, Typeface.BOLD)
        setTextColor(Color.parseColor("#F1F5F9"))
        setPadding(0, 0, 0, dp(4))
    }

    private fun bodyText(textStr: String): TextView = TextView(this).apply {
        text = textStr
        textSize = 12f
        setTextColor(Color.parseColor("#CBD5E1"))
        setLineSpacing(dp(2).toFloat(), 1f)
    }

    private fun makeActionBtn(label: String, colorHex: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            textSize = 12f
            isAllCaps = false
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = roundedBg(colorHex, 10)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
            setOnClickListener { onClick() }
        }

    private fun roundedBg(colorHex: String, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            cornerRadius = dp(radiusDp).toFloat()
            setColor(Color.parseColor(colorHex))
        }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}

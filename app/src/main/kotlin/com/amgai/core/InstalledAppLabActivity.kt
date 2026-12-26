package com.amgai.core

import android.app.Activity
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.amgai.devengine.AutonomousDevEngine
import com.amgai.devengine.FunctionalAppSpec
import com.amgai.devengine.FunctionalScreenSpec
import com.amgai.devengine.FunctionalControlSpec
import com.amgai.devengine.FunctionalTransitionSpec
import com.amgai.devengine.FunctionalPrototypeGenerator
import com.amgai.devengine.GeneratedProjectArchive
import com.amgai.devengine.GeneratedAppVersionManager
import com.amgai.devengine.GeneratedAppCatalog
import com.amgai.devengine.CapabilityProposalState
import com.amgai.gamecore.RecognizedText
import java.io.File
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * On-device app study entry point.
 *
 * It discovers launchable, user-installed packages only. It records public
 * package metadata and can launch a selected app after an explicit tap.
 * It never reads another app's private files, databases, credentials or code.
 * Visual observation requires the user to grant Android MediaProjection consent.
 */
class InstalledAppLabActivity : AppCompatActivity() {
    private lateinit var list: LinearLayout
    private lateinit var status: TextView
    private var selectedPackage: String? = null
    private var latestGeneratedProject: File? = null
    private var pendingProjectArchive: File? = null

    private val saveProjectArchive = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/zip")
    ) { destination ->
        val source = pendingProjectArchive
        if (destination != null && source?.isFile == true) {
            runCatching {
                contentResolver.openOutputStream(destination)?.use { output -> source.inputStream().use { it.copyTo(output) } }
                    ?: error("تعذر فتح موقع حفظ الملف.")
            }.onSuccess { status.text = "تم حفظ حزمة المشروع المصدرية. أضفها إلى مستودع GitHub لتشغيل بناء APK." }
                .onFailure { status.text = "تعذر حفظ الحزمة: ${it.message}" }
        } else if (destination == null) {
            status.text = "أُلغي حفظ حزمة المشروع."
        }
        pendingProjectArchive?.delete()
        pendingProjectArchive = null
    }

    private val chooseGeneratedApk = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { source ->
        if (source != null) {
            runCatching {
                val directory = File(filesDir, "generated_apks").apply { mkdirs() }
                val target = File(directory, "imported_${System.currentTimeMillis()}.apk")
                contentResolver.openInputStream(source)?.use { input -> target.outputStream().use { input.copyTo(it) } }
                    ?: error("تعذر قراءة ملف APK المحدد.")
                target
            }.onSuccess { installGeneratedApk(it) }
                .onFailure { status.text = "تعذر استيراد APK: ${it.message}" }
        }
    }
    private lateinit var visualText: TextView
    private val labScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var visualAnalysisJob: Job? = null
    private var lastAnalyzedFrameTimestampMs: Long = 0L
    private var lastUiSnapshotSignature: String = ""
    private var lastUiSnapshot: VisibleUiSnapshot? = null

    private val captureRequest = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val service = Intent(this, ScreenCaptureService::class.java).apply {
                putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenCaptureService.EXTRA_DATA_INTENT, result.data)
            }
            ContextCompat.startForegroundService(this, service)
            startVisualTextAnalysis()
            val target = selectedPackage
            val launch = target?.let { packageManager.getLaunchIntentForPackage(it) }
            if (launch != null) {
                status.text = "بدأ الرصد بعد موافقتك. يجري فتح التطبيق المحدد لالتقاط واجهته المرئية."
                startActivity(launch)
            } else {
                status.text = "بدأ التقاط الشاشة، لكن تعذر فتح التطبيق المحدد تلقائياً."
            }
        } else {
            status.text = "لم تمنح إذن التقاط الشاشة؛ لم يبدأ الرصد."
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "مختبر تطبيقات الهاتف — AMGAI"
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 24, 28, 24)
            layoutDirection = android.view.View.LAYOUT_DIRECTION_RTL
            setBackgroundColor(android.graphics.Color.rgb(11, 18, 32))
        }
        root.addView(TextView(this).apply {
            text = "مختبر التطبيقات المثبتة"
            textSize = 22f
            setTextColor(android.graphics.Color.WHITE)
        })
        root.addView(TextView(this).apply {
            text = "يعرض التطبيقات المثبتة القابلة للتشغيل على هذا الهاتف. اختر تطبيقاً لقراءة بياناته العامة، ثم افتحه بنفسك وامنح إذن التقاط الشاشة إذا أردت تحليل واجهته."
            textSize = 14f
            setTextColor(0xFFCBD5E1.toInt())
            setPadding(0, 12, 0, 16)
        })
        status = TextView(this).apply {
            text = "لم يتم اختيار تطبيق."
            textSize = 13f
            setTextColor(0xFF38BDF8.toInt())
        }
        root.addView(status)
        visualText = TextView(this).apply {
            text = "تحليل النص المرئي: بانتظار موافقة التقاط الشاشة."
            textSize = 13f
            setTextColor(0xFFE2E8F0.toInt())
            setPadding(0, 12, 0, 12)
        }
        root.addView(visualText)
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        actions.addView(Button(this).apply {
            text = "تحديث القائمة"
            setOnClickListener { loadApps() }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        actions.addView(Button(this).apply {
            text = "طلب إذن الرصد"
            setOnClickListener {
                if (selectedPackage == null) {
                    status.text = "اختر تطبيقاً أولاً."
                } else {
                    val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                    captureRequest.launch(manager.createScreenCaptureIntent())
                }
            }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        actions.addView(Button(this).apply {
            text = "إيقاف الرصد"
            setOnClickListener {
                stopVisualTextAnalysis()
                ScreenCaptureService.stop(this@InstalledAppLabActivity)
                status.text = "تم طلب إيقاف التقاط الشاشة."
            }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        actions.addView(Button(this).apply {
            text = "بناء مخطط الشاشات"
            setOnClickListener {
                val target = selectedPackage
                if (target == null) {
                    status.text = "اختر تطبيقاً أولاً لبناء مخطط تدفق شاشاته."
                } else {
                    val graphFile = VisibleUiFlowGraph.build(filesDir, target)
                    if (graphFile == null) {
                        status.text = "تعذر بناء المخطط؛ ابدأ رصد الواجهة واجمع بعض الانتقالات أولاً."
                    } else {
                        val graph = runCatching { JSONObject(graphFile.readText()) }.getOrNull()
                        status.text = "مخطط $target: ${graph?.optJSONArray("nodes")?.length() ?: 0} شاشة و${graph?.optJSONArray("edges")?.length() ?: 0} انتقال. حُفظ محلياً."
                    }
                }
            }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        actions.addView(Button(this).apply {
            text = "استخلاص الوظائف"
            setOnClickListener {
                val target = selectedPackage
                if (target == null) {
                    status.text = "اختر تطبيقاً أولاً."
                } else {
                    val mapFile = VisibleUiFunctionalMap.build(filesDir, target)
                    if (mapFile == null) {
                        status.text = "تعذر استخلاص الوظائف؛ ابنِ مخطط الشاشات بعد جمع ملاحظات مرئية أولاً."
                    } else {
                        val map = runCatching { JSONObject(mapFile.readText()) }.getOrNull()
                        status.text = "أُنشئ وصف وظيفي مبدئي: ${map?.optJSONArray("screens")?.length() ?: 0} شاشة و${map?.optJSONArray("observedTransitions")?.length() ?: 0} انتقال. الاستنتاجات احتمالية ومحفوظة محلياً."
                    }
                }
            }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        actions.addView(Button(this).apply {
            text = "إنشاء تطبيق مستقل"
            setOnClickListener {
                val target = selectedPackage
                if (target == null) {
                    status.text = "اختر تطبيقاً أولاً."
                } else {
                    status.text = "يجري تجهيز نموذج مستقل من الوصف الوظيفي المحفوظ..."
                    labScope.launch {
                        val result = withContext(Dispatchers.IO) {
                            runCatching {
                                val mapFile = VisibleUiFunctionalMap.build(filesDir, target)
                                    ?: error("أنشئ الوصف الوظيفي أولاً بعد جمع ملاحظات مرئية.")
                                val map = JSONObject(mapFile.readText())
                                val screenArray = map.optJSONArray("screens") ?: error("لا توجد شاشات في الوصف.")
                                val screens = (0 until screenArray.length()).mapNotNull { index ->
                                    val item = screenArray.optJSONObject(index) ?: return@mapNotNull null
                                    val labels = item.optJSONArray("visibleLabels") ?: org.json.JSONArray()
                                    val controlArray = item.optJSONArray("visibleControls") ?: org.json.JSONArray()
                                    val controls = (0 until controlArray.length()).mapNotNull { controlIndex ->
                                        val control = controlArray.optJSONObject(controlIndex) ?: return@mapNotNull null
                                        val kind = control.optString("kind")
                                        val label = control.optString("label").trim()
                                        if (kind !in setOf("BUTTON", "NAVIGATION", "INPUT_FIELD", "CHECKBOX", "SWITCH", "SELECT_FIELD", "LIST_ITEM", "MULTILINE_INPUT", "RADIO_OPTION", "DATE_FIELD") || label.isBlank()) null
                                        else FunctionalControlSpec(kind = kind, label = label)
                                    }.take(20)
                                    FunctionalScreenSpec(
                                        id = item.optString("signature"),
                                        title = item.optString("possiblePurpose").ifBlank { "شاشة مستنتجة" },
                                        possiblePurpose = item.optString("possiblePurpose").ifBlank { "وظيفة غير محددة" },
                                        visibleLabels = (0 until labels.length()).map { labels.optString(it) }.filter { it.isNotBlank() },
                                        controls = controls
                                    )
                                }
                                val edgeArray = map.optJSONArray("observedTransitions") ?: org.json.JSONArray()
                                val transitions = (0 until edgeArray.length()).mapNotNull { index ->
                                    val item = edgeArray.optJSONObject(index) ?: return@mapNotNull null
                                    FunctionalTransitionSpec(
                                        fromScreenId = item.optString("from"),
                                        toScreenId = item.optString("to"),
                                        observations = item.optInt("observations", 1)
                                    )
                                }
                                val safeSuffix = Integer.toHexString(target.hashCode())
                                val projectName = "Rebuilt_$safeSuffix"
                                val packageName = "com.amgai.rebuilt.app$safeSuffix"
                                val workspace = File(filesDir, "app-lab/workspace")
                                val engine = AutonomousDevEngine(workspace)
                                val spec = FunctionalAppSpec(
                                    projectName = projectName,
                                    packageName = packageName,
                                    appTitle = "نموذج مستقل",
                                    screens = screens,
                                    transitions = transitions
                                )
                                val generated = FunctionalPrototypeGenerator(engine).generate(spec)
                                GeneratedAppCatalog(workspace).register(
                                    projectDir = generated.rootDir,
                                    packageName = packageName,
                                    appTitle = spec.appTitle
                                )
                                generated.rootDir.absolutePath
                            }
                        }
                        status.text = result.fold(
                            onSuccess = {
                                latestGeneratedProject = File(it)
                                "تم إنشاء نموذج مستقل داخل مساحة عمل AMGAI: $it. هذا نموذج أولي قابل للتطوير وليس نسخة مطابقة للتطبيق الأصلي."
                            },
                            onFailure = { "تعذر إنشاء النموذج المستقل: ${it.message ?: "خطأ غير معروف"}" }
                        )
                    }
                }
            }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(actions)
        val artifactActions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        artifactActions.addView(Button(this).apply {
            text = "تصدير المشروع ZIP"
            setOnClickListener { exportLatestGeneratedProject() }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        artifactActions.addView(Button(this).apply {
            text = "اختيار APK وتثبيته"
            setOnClickListener { chooseGeneratedApk.launch(arrayOf("application/vnd.android.package-archive", "application/octet-stream")) }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        artifactActions.addView(Button(this).apply {
            text = "تثبيت آخر APK محفوظ"
            setOnClickListener {
                val latest = File(filesDir, "generated_apks").listFiles()
                    ?.filter { it.isFile && it.extension.equals("apk", ignoreCase = true) }
                    ?.maxByOrNull { it.lastModified() }
                if (latest == null) status.text = "لا يوجد APK محفوظ. اختر ملفاً أولاً."
                else installGeneratedApk(latest)
            }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        artifactActions.addView(Button(this).apply {
            text = "التطبيقات المنشأة"
            setOnClickListener { showGeneratedAppCatalog() }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        artifactActions.addView(Button(this).apply {
            text = "تصدير تطبيق محفوظ"
            setOnClickListener { exportGeneratedAppFromCatalog() }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        artifactActions.addView(Button(this).apply {
            text = "سجل الإصدارات"
            setOnClickListener { showGeneratedAppVersionHistory() }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        artifactActions.addView(Button(this).apply {
            text = "إصدار جديد"
            setOnClickListener {
                val project = latestGeneratedProject
                if (project == null || !project.isDirectory) {
                    status.text = "لا يوجد مشروع منشأ لتحديث إصداره."
                } else {
                    runCatching {
                        val next = GeneratedAppVersionManager.incrementPatch(project)
                        val workspace = File(filesDir, "app-lab/workspace")
                        val catalog = GeneratedAppCatalog(workspace)
                        val record = catalog.all().firstOrNull { catalog.resolveProject(it).canonicalFile == project.canonicalFile }
                        if (record != null) catalog.register(project, record.packageName, record.appTitle, next)
                        next
                    }
                        .onSuccess { status.text = "تم تحديث إصدار المشروع إلى ${it.versionName} (رقم البناء ${it.versionCode}) وتحديث السجل. يلزم إعادة بناء APK." }
                        .onFailure { status.text = "تعذر تحديث الإصدار: ${it.message}" }
                }
            }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(artifactActions)
        root.addView(buildCapabilityPanel())
        val scroll = ScrollView(this)
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(list)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        val generatedWorkspace = File(filesDir, "app-lab/workspace")
        val generatedCatalog = GeneratedAppCatalog(generatedWorkspace)
        latestGeneratedProject = generatedCatalog.all()
            .mapNotNull { record -> runCatching { generatedCatalog.resolveProject(record) }.getOrNull() }
            .firstOrNull()
            ?: generatedWorkspace.listFiles()
                ?.filter { it.isDirectory && File(it, "settings.gradle").isFile }
                ?.maxByOrNull { it.lastModified() }
        loadApps()
    }


    private fun showGeneratedAppVersionHistory() {
        val project = latestGeneratedProject
        if (project == null || !project.isDirectory) {
            status.text = "اختر تطبيقاً منشأً أولاً."
            return
        }
        val workspace = File(filesDir, "app-lab/workspace")
        val catalog = GeneratedAppCatalog(workspace)
        val record = catalog.all().firstOrNull {
            runCatching { catalog.resolveProject(it).canonicalFile == project.canonicalFile }.getOrDefault(false)
        }
        if (record == null) {
            status.text = "التطبيق المحدد غير موجود في الفهرس."
            return
        }
        val history = catalog.versionHistory(record.packageName)
        if (history.isEmpty()) {
            status.text = "لا يوجد سجل إصدارات لهذا التطبيق."
            return
        }
        val labels = history.asReversed().map { snapshot ->
            "${snapshot.versionName} (build ${snapshot.versionCode}) — ${java.text.DateFormat.getDateTimeInstance().format(java.util.Date(snapshot.recordedAt))}"
        }.toTypedArray()
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("سجل إصدارات ${record.appTitle}")
            .setItems(labels) { _, index ->
                val snapshot = history.asReversed()[index]
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle("استعادة ${snapshot.versionName}؟")
                    .setMessage("سيُستعاد رقم الإصدار واسم الإصدار في إعدادات Gradle فقط. لن تُستعاد تغييرات ملفات التطبيق أو تصميمه، ويلزم بناء APK جديد.")
                    .setPositiveButton("استعادة") { _, _ ->
                        runCatching { catalog.restoreVersion(record.packageName, snapshot) }
                            .onSuccess {
                                latestGeneratedProject = catalog.resolveProject(it)
                                status.text = "تمت استعادة بيانات الإصدار ${snapshot.versionName} (build ${snapshot.versionCode}). يلزم بناء APK جديد."
                            }
                            .onFailure { status.text = "تعذرت استعادة الإصدار: ${it.message}" }
                    }
                    .setNegativeButton("إلغاء", null)
                    .show()
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun showGeneratedAppCatalog() {
        val workspace = File(filesDir, "app-lab/workspace")
        val catalog = GeneratedAppCatalog(workspace)
        val records = catalog.all()
        if (records.isEmpty()) {
            status.text = "لا توجد تطبيقات منشأة مسجلة بعد."
            return
        }
        val labels = records.map { record ->
            "${record.appTitle} — ${record.versionName} (build ${record.versionCode})"
        }.toTypedArray()
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("التطبيقات المنشأة")
            .setItems(labels) { _, which ->
                val record = records[which]
                runCatching { catalog.resolveProject(record) }
                    .onSuccess { project ->
                        latestGeneratedProject = project
                        status.text = "${record.appTitle}\\nPackage: ${record.packageName}\\nالإصدار: ${record.versionName}\\nالمشروع: ${project.name}"
                    }
                    .onFailure { status.text = "تعذر فتح سجل التطبيق: ${it.message}" }
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun exportGeneratedAppFromCatalog() {
        val workspace = File(filesDir, "app-lab/workspace")
        val catalog = GeneratedAppCatalog(workspace)
        val records = catalog.all()
        if (records.isEmpty()) {
            status.text = "لا توجد تطبيقات محفوظة لتصديرها."
            return
        }
        val labels = records.map { record ->
            "${record.appTitle} — ${record.versionName} (build ${record.versionCode})"
        }.toTypedArray()
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("اختر التطبيق المراد تصديره")
            .setItems(labels) { _, which ->
                runCatching { catalog.resolveProject(records[which]) }
                    .onSuccess { project ->
                        latestGeneratedProject = project
                        exportProjectArchive(project)
                    }
                    .onFailure { status.text = "تعذر فتح المشروع المختار: ${it.message}" }
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun exportLatestGeneratedProject() {
        val project = latestGeneratedProject
        if (project == null || !project.isDirectory) {
            status.text = "أنشئ تطبيقاً مستقلاً أولاً قبل تصدير ملفاته."
            return
        }
        exportProjectArchive(project)
    }

    private fun exportProjectArchive(project: File) {
        runCatching {
            val exportDir = File(cacheDir, "generated_project_exports").apply { mkdirs() }
            val archive = File(exportDir, "${project.name}.zip")
            GeneratedProjectArchive.export(project, archive)
        }.onSuccess { archive ->
            pendingProjectArchive = archive
            saveProjectArchive.launch(archive.name)
        }.onFailure { status.text = "تعذر تصدير المشروع: ${it.message}" }
    }

    private fun installGeneratedApk(apk: File) {
        if (!apk.isFile || !apk.extension.equals("apk", ignoreCase = true)) {
            status.text = "ملف APK غير صالح."
            return
        }
        if (!packageManager.canRequestPackageInstalls()) {
            status.text = "اسمح لـ AMGAI بتثبيت التطبيقات من هذا المصدر، ثم اضغط تثبيت مرة أخرى."
            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            return
        }
        runCatching {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", apk)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(intent)
            status.text = "فُتح مثبت Android؛ أكمل التثبيت من شاشة النظام."
        }.onFailure { status.text = "تعذر فتح مثبت Android: ${it.message}" }
    }

    /** Read-only visibility into AMGAI's persisted capability proposals and audit trail. */
    private fun buildCapabilityPanel(): LinearLayout {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 14, 16, 14)
            setBackgroundColor(0xFF1E293B.toInt())
        }
        val heading = TextView(this).apply {
            text = "تطور قدرات AMGAI"
            textSize = 18f
            setTextColor(android.graphics.Color.WHITE)
        }
        panel.addView(heading)
        val details = TextView(this).apply {
            textSize = 12f
            setTextColor(0xFFCBD5E1.toInt())
            setPadding(0, 8, 0, 8)
        }
        panel.addView(details)
        fun refresh() {
            val workspace = File(filesDir, "app-lab/workspace")
            val engine = runCatching { AutonomousDevEngine(workspace) }.getOrNull()
            if (engine == null) {
                details.text = "تعذر فتح سجل قدرات AMGAI المحلي."
                return
            }
            val proposals = engine.capabilityEvolution.all()
            val audit = engine.capabilityEvolution.auditTrail().takeLast(8).asReversed()
            val proposalText = if (proposals.isEmpty()) {
                "لا توجد مقترحات قدرات محفوظة بعد."
            } else proposals.joinToString("\\n") { proposal ->
                val state = when (proposal.state) {
                    CapabilityProposalState.PROPOSED -> "مقترحة"
                    CapabilityProposalState.ACTIVE -> "مفعّلة"
                    CapabilityProposalState.REJECTED -> "مرفوضة"
                    CapabilityProposalState.DISABLED -> "معطّلة"
                }
                "• ${proposal.id} — $state\\n  ${proposal.description}\\n  النطاق: ${proposal.scope}"
            }
            val auditText = if (audit.isEmpty()) "لا توجد أحداث تدقيق بعد." else
                audit.joinToString("\\n") { "• ${it.timestamp} | ${it.action} | ${it.capabilityId}" }
            details.text = "المقترحات: ${proposals.size}\\n$proposalText\\n\\nآخر أحداث السجل:\\n$auditText"
        }
        panel.addView(Button(this).apply {
            text = "تحديث سجل القدرات"
            setOnClickListener { refresh() }
        })
        refresh()
        return panel
    }

    private fun startVisualTextAnalysis() {
        visualAnalysisJob?.cancel()
        lastAnalyzedFrameTimestampMs = 0L
        visualText.text = "تحليل النص المرئي: يعمل محلياً بعد موافقتك؛ لا تُحفظ لقطات الشاشة أو النصوص المستخرجة."
        visualAnalysisJob = labScope.launch {
            while (isActive) {
                val frame = ScreenCaptureService.latestFrame
                val timestamp = ScreenCaptureService.latestFrameTimestampMs
                if (frame != null && timestamp > lastAnalyzedFrameTimestampMs &&
                    ScreenCaptureService.latestFrameAgeMs() <= 2500L
                ) {
                    lastAnalyzedFrameTimestampMs = timestamp
                    runCatching { OnDeviceTextRecognizer.recognize(frame) }
                        .onSuccess { lines ->
                            if (isActive) {
                                val readable = lines.map { it.text.trim() }
                                    .filter { it.isNotEmpty() }
                                    .distinct()
                                    .take(18)
                                visualText.text = if (readable.isEmpty()) {
                                    "وصل إطار مرئي، لكن لم يُكتشف نص واضح. محرك OCR المضمّن الحالي يدعم النص اللاتيني."
                                } else {
                                    "النص المرئي المكتشف (OCR لاتيني، عرض مؤقت فقط):\n" +
                                        readable.joinToString("\n")
                                }
                                val packageId = selectedPackage
                                if (packageId != null && lines.isNotEmpty()) {
                                    val snapshot = VisibleUiAnalyzer.analyze(
                                        packageId = packageId,
                                        frameWidth = frame.width,
                                        frameHeight = frame.height,
                                        recognized = lines
                                    )
                                    if (snapshot.signature != lastUiSnapshotSignature) {
                                        val saved = VisibleUiAnalyzer.save(
                                            filesDir = filesDir,
                                            snapshot = snapshot
                                        )
                                        if (saved != null) {
                                            val previous = lastUiSnapshot
                                            val transitionSaved = previous?.let {
                                                VisibleUiTransitionStore.append(filesDir, it, snapshot)
                                            }
                                            lastUiSnapshot = snapshot
                                            lastUiSnapshotSignature = snapshot.signature
                                            status.text = if (transitionSaved != null) {
                                                "حُفظت شاشة جديدة وانتقالها من الشاشة السابقة."
                                            } else {
                                                "حُفظ وصف بنيوي جديد للواجهة المرئية: ${snapshot.elements.size} عنصراً آمناً."
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        .onFailure {
                            if (isActive) visualText.text = "تعذر تحليل النص من الإطار الحالي: " + (it.message ?: "خطأ غير معروف")
                        }
                }
                delay(500L)
            }
        }
    }


    private fun resetUiFlowTracking() {
        lastUiSnapshotSignature = ""
        lastUiSnapshot = null
    }

    private fun stopVisualTextAnalysis() {
        visualAnalysisJob?.cancel()
        visualAnalysisJob = null
        visualText.text = "توقف تحليل النص المرئي."
    }

    override fun onDestroy() {
        stopVisualTextAnalysis()
        labScope.cancel()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun installedApplications(): List<ApplicationInfo> {
        val pm = packageManager
        val apps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0L))
        } else {
            pm.getInstalledApplications(0)
        }
        return apps.filter { info ->
            info.packageName != packageName &&
                (info.flags and ApplicationInfo.FLAG_SYSTEM) == 0 &&
                pm.getLaunchIntentForPackage(info.packageName) != null
        }.sortedBy { pm.getApplicationLabel(it).toString().lowercase(Locale.ROOT) }
    }

    private fun loadApps() {
        list.removeAllViews()
        val apps = runCatching { installedApplications() }.getOrElse {
            status.text = "تعذر قراءة قائمة التطبيقات: ${it.message ?: "خطأ غير معروف"}"
            emptyList()
        }
        status.text = "عُثر على ${apps.size} تطبيقاً مثبتاً قابلاً للتشغيل."
        apps.forEach { info ->
            val label = packageManager.getApplicationLabel(info).toString()
            val version = runCatching {
                val p = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    packageManager.getPackageInfo(info.packageName, PackageManager.PackageInfoFlags.of(0L))
                } else {
                    @Suppress("DEPRECATION")
                    packageManager.getPackageInfo(info.packageName, 0)
                }
                p.versionName ?: "غير محدد"
            }.getOrDefault("غير متاح")
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(18, 14, 18, 14)
                setBackgroundColor(0xFF172338.toInt())
            }
            card.addView(TextView(this).apply {
                text = "$label\n${info.packageName}\nالإصدار: $version"
                textSize = 14f
                setTextColor(android.graphics.Color.WHITE)
            })
            card.addView(Button(this).apply {
                text = "تحليل البنية العامة وحفظ التقرير"
                setOnClickListener {
                    selectedPackage = info.packageName
                    resetUiFlowTracking()
                    val report = analyzePublicPackageStructure(info.packageName, label)
                    status.text = if (report != null) {
                        "اكتمل تحليل البيانات العامة لـ $label: ${report.optInt("activityCount")} نشاط، ${report.optInt("serviceCount")} خدمة، ${report.optInt("requestedPermissionCount")} صلاحية معلنة. حُفظ التقرير محلياً."
                    } else {
                        "تعذر تحليل البيانات العامة لهذا التطبيق."
                    }
                }
            })
            card.addView(Button(this).apply {
                text = "اختيار وفتح التطبيق"
                setOnClickListener {
                    selectedPackage = info.packageName
                    resetUiFlowTracking()
                    savePublicCatalogEntry(info.packageName, label, version)
                    status.text = "تم اختيار $label. افتحه بإرادتك؛ ثم ارجع إلى المختبر إذا أردت متابعة التحليل المرئي."
                    val launch = packageManager.getLaunchIntentForPackage(info.packageName)
                    if (launch != null) startActivity(launch)
                    else status.text = "لا يوجد مدخل تشغيل متاح لهذا التطبيق."
                }
            })
            list.addView(card, LinearLayout.LayoutParams(-1, -2).apply {
                bottomMargin = 12
            })
        }
        if (apps.isEmpty()) {
            list.addView(TextView(this).apply {
                text = "لم تُكتشف تطبيقات مستخدم قابلة للتشغيل. تحقق من صلاحية رؤية الحزم وإعدادات Android."
                setTextColor(android.graphics.Color.WHITE)
            })
        }
    }

    /**
     * Builds a local structural profile from PackageManager metadata only.
     * This does not inspect another app's private storage, source code or account data.
     */
    @Suppress("DEPRECATION")
    private fun analyzePublicPackageStructure(packageId: String, label: String): JSONObject? {
        return runCatching {
            val flags = PackageManager.GET_ACTIVITIES or
                PackageManager.GET_SERVICES or
                PackageManager.GET_RECEIVERS or
                PackageManager.GET_PROVIDERS or
                PackageManager.GET_PERMISSIONS
            val info = packageManager.getPackageInfo(packageId, flags)
            val appInfo = info.applicationInfo
            val activities = info.activities.orEmpty()
            val services = info.services.orEmpty()
            val receivers = info.receivers.orEmpty()
            val providers = info.providers.orEmpty()
            val report = JSONObject()
                .put("package", packageId)
                .put("label", label)
                .put("version", info.versionName ?: "unknown")
                .put("versionCode", info.versionCode)
                .put("targetSdk", appInfo?.targetSdkVersion ?: 0)
                .put("minSdk", appInfo?.minSdkVersion ?: 0)
                .put("activityCount", activities.size)
                .put("exportedActivityCount", activities.count { it.exported })
                .put("serviceCount", services.size)
                .put("exportedServiceCount", services.count { it.exported })
                .put("receiverCount", receivers.size)
                .put("exportedReceiverCount", receivers.count { it.exported })
                .put("providerCount", providers.size)
                .put("exportedProviderCount", providers.count { it.exported })
                .put("requestedPermissionCount", info.requestedPermissions?.size ?: 0)
                .put("firstInstallTime", info.firstInstallTime)
                .put("lastUpdateTime", info.lastUpdateTime)
                .put("observedAt", System.currentTimeMillis())
                .put("source", "Android PackageManager public metadata")
            val dir = File(filesDir, "app-lab/reports").apply { mkdirs() }
            val safeId = packageId.replace(Regex("[^A-Za-z0-9_.-]"), "_")
            File(dir, "$safeId-structure.json").writeText(report.toString(2))
            report
        }.getOrNull()
    }

    private fun savePublicCatalogEntry(packageId: String, label: String, version: String) {
        runCatching {
            val dir = File(filesDir, "app-lab/catalog").apply { mkdirs() }
            val safeId = packageId.replace(Regex("[^A-Za-z0-9_.-]"), "_")
            val record = JSONObject()
                .put("package", packageId)
                .put("label", label)
                .put("version", version)
                .put("observedAt", System.currentTimeMillis())
                .put("source", "Android PackageManager public metadata")
            File(dir, "$safeId.json").writeText(record.toString())
        }
    }
}

package com.amgai.core

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.amgai.aicore.ModelEngineRegistry
import java.io.File

data class DiagnosticItem(
    val title: String,
    val severity: String, // OK, WARN, ERROR
    val details: String,
    val repairHint: String
)

/**
 * Internal self-diagnostics & safe auto-repair engine inspecting:
 *  - RAM / heap pressure
 *  - Core model load state & double-load guard (including optional Qwen3-VL)
 *  - Storage space
 *  - Overlay / Accessibility / ScreenCapture services
 *  - Control responsiveness
 *  - Local APK build toolchain availability
 */
object DiagnosticsEngine {
    fun runFullScan(context: Context): List<DiagnosticItem> {
        val items = mutableListOf<DiagnosticItem>()

        // 1) Memory
        val used = AmgaiRuntime.usedHeapMb()
        val max = AmgaiRuntime.maxHeapMb().coerceAtLeast(1L)
        val pct = (used * 100 / max).toInt()
        items.add(
            DiagnosticItem(
                title = "الذاكرة (RAM Heap)",
                severity = if (pct > 85) "ERROR" else if (pct > 65) "WARN" else "OK",
                details = "المستخدم: ${used}MB / ${max}MB ($pct%)",
                repairHint = if (pct > 65) "تفريغ الوحدات الاختيارية غير المستخدمة وحفظ نقطة التفتيش." else "الذاكرة ضمن النطاق الآمن."
            )
        )

        // 2) Core model & double-load guard
        val slots = ModelEngineRegistry.snapshot()
        val core = slots.firstOrNull { it.engineId == ModelEngineRegistry.CORE_ENGINE_ID }
        val qwen = slots.firstOrNull { it.engineId == ModelEngineRegistry.OPTIONAL_QWEN3_VL_ID }
        val loadedErr = AmgaiRuntime.lastModelLoadError
        items.add(
            DiagnosticItem(
                title = "النموذج الأساسي (AMGAI Custom)",
                severity = if (loadedErr != null || core?.state != ModelEngineRegistry.EngineState.READY) "ERROR" else "OK",
                details = "الحالة: ${core?.state} | مرات التحميل: ${core?.loadCount} | محاولات التحميل المكررة المحظورة: ${core?.duplicateAttemptsBlocked}",
                repairHint = loadedErr?.let { "السبب: $it — أعد المحاولة من زر الإصلاح التلقائي." } ?: "محرك النموذج محمّل مرة واحدة فقط ويعمل بسلامة."
            )
        )
        items.add(
            DiagnosticItem(
                title = "حارس منع تحميل Qwen3-VL المزدوج",
                severity = if ((qwen?.loadCount ?: 0) > 1) "ERROR" else "OK",
                details = "الحالة الاختيارية: ${qwen?.state ?: "UNLOADED"} | مرات التحميل: ${qwen?.loadCount ?: 0} | المحظورة: ${qwen?.duplicateAttemptsBlocked ?: 0}",
                repairHint = "Qwen3-VL ليس النواة الأساسية ولن يُحمّل مرتين أبداً."
            )
        )

        // 3) Storage
        val freeMb = AmgaiRuntime.freeStorageMb()
        items.add(
            DiagnosticItem(
                title = "مساحة التخزين المحلية",
                severity = if (freeMb in 0..512) "WARN" else "OK",
                details = "المساحة المتاحة: ${freeMb}MB",
                repairHint = if (freeMb in 0..512) "نظّف ملفات APK القديمة والنسخ المؤقتة." else "المساحة كافية للذاكرة والأوزان والمشاريع."
            )
        )

        // 4) Android services
        val overlayOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) Settings.canDrawOverlays(context) else true
        items.add(
            DiagnosticItem(
                title = "أيقونة الروبوت العائمة (Overlay)",
                severity = if (overlayOk) "OK" else "WARN",
                details = if (overlayOk) "الإذن ممنوح" else "بانتظار إذن الظهور فوق التطبيقات",
                repairHint = if (overlayOk) "جاهزة للعرض." else "فعّل إذن الظهور فوق التطبيقات من الإعدادات."
            )
        )
        items.add(
            DiagnosticItem(
                title = "خدمة التحكم بالألعاب (Accessibility)",
                severity = if (AmgaiRuntime.accessibilityConnected) "OK" else "WARN",
                details = if (AmgaiRuntime.accessibilityConnected) "متصلة ونشطة" else "غير مفعّلة حالياً (يعمل وضع المحاكاة الداخلي)",
                repairHint = "فعّل الخدمة في إعدادات إمكانية الوصول للتحكم الفعلي في الألعاب الخارجية."
            )
        )

        // 5) Control responsiveness
        val resp = AmgaiRuntime.controlTracker.overallResponsiveness()
        items.add(
            DiagnosticItem(
                title = "استجابة أزرار التحكم",
                severity = if (resp < 0.2f) "WARN" else "OK",
                details = "متوسط تغيّر المشهد بعد الفعل: ${(resp * 100).toInt()}%",
                repairHint = if (resp < 0.2f) "عدّل إحداثيات الأزرار أو أعد المعايرة." else "الاستجابة طبيعية."
            )
        )

        // 6) Local APK Toolchain
        val tc = AmgaiRuntime.apkBuilder.probeToolchain()
        items.add(
            DiagnosticItem(
                title = "أدوات بناء APK المحلية",
                severity = if (tc.canBuildStandalone || tc.canBuildViaGradle) "OK" else "WARN",
                details = if (tc.canBuildStandalone || tc.canBuildViaGradle) {
                    "جاهزة محلياً (standalone=${tc.canBuildStandalone}, gradle=${tc.canBuildViaGradle})"
                } else {
                    "مكونات ناقصة على الهاتف: ${tc.missingItems.joinToString("، ")}"
                },
                repairHint = if (tc.canBuildStandalone || tc.canBuildViaGradle) {
                    "يمكن البناء والتحقق من ملف APK مباشرة."
                } else {
                    "ضع حزمة ARM64 (javac/aapt2/d8/android.jar) داخل ${AmgaiRuntime.toolchainDir.absolutePath} أو ابنِ المشروع المولّد عبر Gradle."
                }
            )
        )

        return items
    }

    /**
     * Performs safe automated repairs: unloads optional engines, trims memory, ensures core network is loaded.
     */
    fun autoRepair(): String {
        val actions = mutableListOf<String>()
        if (ModelEngineRegistry.unloadOptionalEngine(ModelEngineRegistry.OPTIONAL_QWEN3_VL_ID)) {
            actions.add("تم تفريغ المحول الاختياري لتخفيف الذاكرة")
        }
        System.gc()
        runCatching { AmgaiRuntime.ensureCoreNetworkLoaded() }
            .onSuccess { actions.add("تم التأكد من جاهزية النموذج الأساسي مرة واحدة") }
            .onFailure { actions.add("تعذر إعادة تحميل النموذج: ${it.message}") }
        AmgaiRuntime.saveActiveCheckpoint()
        actions.add("تم حفظ نقطة تفتيش الأوزان الحالية")
        AmgaiRuntime.updateStatus { it.copy(hasProblem = false, problemMessage = "") }
        return actions.joinToString(" • ")
    }
}

/**
 * Triggers Android's official PackageInstaller UI with explicit user consent.
 * NEVER attempts silent installation.
 */
object ApkInstallerHelper {
    fun openOfficialInstaller(context: Context, apkFile: File): Pair<Boolean, String> {
        val check = AmgaiRuntime.apkBuilder.verifyApkFile(apkFile)
        if (!check.valid) {
            return false to "تعذر التثبيت: ${check.reason}"
        }
        return runCatching {
            val uri: Uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true to "تم فتح مثبت Android الرسمي بعد التحقق من سلامة APK."
        }.getOrElse { err ->
            false to "تعذر فتح مثبت Android: ${err.message}"
        }
    }
}

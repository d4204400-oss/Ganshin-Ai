package com.amgai.devengine

import java.io.File

/**
 * Generates a complete sample Android project using AutonomousDevEngine,
 * builds it into a real verified signed APK using LocalApkBuilder,
 * and saves a factual report under docs/reports/apk_build_report.md.
 */
fun main(args: Array<String>) {
    val repoRoot = File(args.getOrElse(0) { "." }).absoluteFile
    val reportDir = File(repoRoot, "docs/reports").apply { mkdirs() }
    val sampleDir = File(reportDir, "generated_sample_app")

    val engine = AutonomousDevEngine(workspaceDir = reportDir)
    val project = engine.scaffoldAndroidApp(
        projectName = "AmgaiSampleNotes",
        packageName = "com.amgai.samplenotes",
        appTitleAr = "مفكرة AMGAI الذكية",
        includeDatabase = true,
        includeTests = true,
        targetDir = sampleDir
    )

    val builder = LocalApkBuilder()
    val tc = builder.probeToolchain()
    val outApk = File(reportDir, "amgai_generated_sample.apk")
    val result = builder.buildProject(project.rootDir, outApk)

    val md = buildString {
        appendLine("# تقرير محرك التطوير المستقل وبناء APK التجريبي")
        appendLine()
        appendLine("## 1. المشروع المولّد تلقائياً")
        appendLine("- الاسم: `${project.projectName}`")
        appendLine("- الحزمة: `${project.packageName}`")
        appendLine("- عدد الملفات المنشأة: `${project.filesCreated.size}`")
        appendLine("- قاعدة بيانات SQLite مدمجة: `${project.includesDatabase}`")
        appendLine("- اختبارات وحدة مضمنة: `${project.includesTests}`")
        appendLine()
        appendLine("## 2. حالة أدوات البناء المكتشفة")
        appendLine("- `java`: `${tc.javaBin ?: "غير متوفر"}`")
        appendLine("- `javac`: `${tc.javacBin ?: "غير متوفر"}`")
        appendLine("- `aapt2`: `${tc.aapt2Bin ?: "غير متوفر"}`")
        appendLine("- `d8`: `${tc.d8Bin ?: "غير متوفر"}`")
        appendLine("- `zipalign`: `${tc.zipalignBin ?: "غير متوفر"}`")
        appendLine("- `apksigner`: `${tc.apksignerBin ?: "غير متوفر"}`")
        appendLine("- `android.jar`: `${tc.androidJar ?: "غير متوفر"}`")
        appendLine("- `gradle`: `${tc.gradleBin ?: "غير متوفر"}`")
        appendLine()
        appendLine("## 3. نتيجة البناء والتحقق الفعلي")
        appendLine("- النجاح: **${result.success}**")
        appendLine("- الوضع: `${result.mode}`")
        appendLine("- ملف APK الناتج: `${result.apkFile?.absolutePath ?: "لا يوجد"}`")
        result.verification?.let { v ->
            appendLine("- الحجم: `${v.sizeBytes}` بايت")
            appendLine("- `AndroidManifest.xml`: `${v.hasManifest}` | `classes.dex`: `${v.hasClassesDex}` | `resources.arsc`: `${v.hasResourcesArsc}`")
            appendLine("- التحقق: `${v.reason}`")
        }
        appendLine()
        appendLine("## 4. سجل البناء")
        appendLine("```text")
        appendLine(result.buildLog.takeLast(4000))
        appendLine("```")
    }
    File(reportDir, "apk_build_report.md").writeText(md)
    println("Build success=${result.success} mode=${result.mode} apk=${result.apkFile?.absolutePath} size=${result.verification?.sizeBytes}")
    if (!result.success) {
        System.err.println(result.buildLog)
        kotlin.system.exitProcess(1)
    }
}

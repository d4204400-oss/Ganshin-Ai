package com.amgai.devengine

import java.io.File
import java.io.RandomAccessFile
import java.util.zip.ZipFile

data class ToolchainStatus(
    val javaBin: String?,
    val javacBin: String?,
    val gradleBin: String?,
    val aapt2Bin: String?,
    val d8Bin: String?,
    val zipalignBin: String?,
    val apksignerBin: String?,
    val androidJar: String?,
    val canBuildViaGradle: Boolean,
    val canBuildStandalone: Boolean,
    val missingItems: List<String>
)

data class ApkVerificationResult(
    val valid: Boolean,
    val apkPath: String,
    val sizeBytes: Long,
    val hasManifest: Boolean,
    val hasClassesDex: Boolean,
    val hasResourcesArsc: Boolean,
    val reason: String
)

data class ApkBuildResult(
    val success: Boolean,
    val mode: String,
    val apkFile: File?,
    val verification: ApkVerificationResult?,
    val buildLog: String,
    val autoFixesApplied: List<String>,
    val missingToolchainMessage: String? = null
)

/**
 * Real local Android APK build pipeline.
 * Supports:
 *  - On-device bundled ARM64 toolchain directory (`filesDir/toolchain/`) if present.
 *  - Host/VM Android SDK (`ANDROID_HOME` / `/opt/android-sdk`) + `javac`/`aapt2`/`d8`/`zipalign`/`apksigner` OR `gradle`.
 * Never claims success unless a real APK passes ZIP magic + AndroidManifest.xml + classes.dex + size verification.
 */
class LocalApkBuilder(
    private val customToolchainDir: File? = null
) {
    private fun findBinary(name: String, extraDirs: List<File>): String? {
        for (d in extraDirs) {
            val f = File(d, name)
            if (f.exists() && f.canExecute()) return f.absolutePath
        }
        val pathDirs = System.getenv("PATH")?.split(File.pathSeparator)?.map { File(it) } ?: emptyList()
        for (d in pathDirs) {
            val f = File(d, name)
            if (f.exists() && f.canExecute()) return f.absolutePath
        }
        return null
    }

    fun probeToolchain(): ToolchainStatus {
        val sdkHome = System.getenv("ANDROID_HOME")?.takeIf { it.isNotBlank() }
            ?: System.getenv("ANDROID_SDK_ROOT")?.takeIf { it.isNotBlank() }
            ?: "/opt/android-sdk"
        val sdkDir = File(sdkHome)

        val buildToolsDirs = File(sdkDir, "build-tools")
            .listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.name } ?: emptyList()
        val platformJars = File(sdkDir, "platforms")
            .listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.name }
            ?.map { File(it, "android.jar") }?.filter { it.exists() } ?: emptyList()

        val searchDirs = buildList {
            customToolchainDir?.let {
                add(it)
                add(File(it, "bin"))
                add(File(it, "build-tools"))
            }
            addAll(buildToolsDirs)
            add(File(sdkDir, "cmdline-tools/latest/bin"))
        }

        val javaBin = findBinary("java", searchDirs)
        val javacBin = findBinary("javac", searchDirs)
        val gradleBin = findBinary("gradle", searchDirs)
        val aapt2Bin = findBinary("aapt2", searchDirs)
        val d8Bin = findBinary("d8", searchDirs)
        val zipalignBin = findBinary("zipalign", searchDirs)
        val apksignerBin = findBinary("apksigner", searchDirs)
        val androidJar = listOfNotNull(
            customToolchainDir?.let { File(it, "android.jar") }?.takeIf { it.exists() },
            platformJars.firstOrNull()
        ).firstOrNull()?.absolutePath

        val missing = mutableListOf<String>()
        if (javaBin == null) missing.add("JDK (java)")
        if (javacBin == null) missing.add("JDK Compiler (javac)")
        if (aapt2Bin == null) missing.add("aapt2")
        if (d8Bin == null) missing.add("d8")
        if (androidJar == null) missing.add("android.jar")
        if (gradleBin == null) missing.add("gradle")

        val canGradle = gradleBin != null && javaBin != null && androidJar != null
        val canStandalone = javacBin != null && aapt2Bin != null && d8Bin != null && androidJar != null

        return ToolchainStatus(
            javaBin = javaBin,
            javacBin = javacBin,
            gradleBin = gradleBin,
            aapt2Bin = aapt2Bin,
            d8Bin = d8Bin,
            zipalignBin = zipalignBin,
            apksignerBin = apksignerBin,
            androidJar = androidJar,
            canBuildViaGradle = canGradle,
            canBuildStandalone = canStandalone,
            missingItems = missing
        )
    }

    fun verifyApkFile(apkFile: File): ApkVerificationResult {
        if (!apkFile.exists() || apkFile.length() < 1024L) {
            return ApkVerificationResult(false, apkFile.absolutePath, apkFile.length(), false, false, false, "ملف APK غير موجود أو حجمه غير صالح.")
        }
        val magicOk = RandomAccessFile(apkFile, "r").use { raf ->
            raf.read() == 0x50 && raf.read() == 0x4B // 'PK' ZIP header
        }
        if (!magicOk) {
            return ApkVerificationResult(false, apkFile.absolutePath, apkFile.length(), false, false, false, "ترويسة ZIP/APK غير صالحة.")
        }
        var hasManifest = false
        var hasDex = false
        var hasArsc = false
        runCatching {
            ZipFile(apkFile).use { zip ->
                hasManifest = zip.getEntry("AndroidManifest.xml") != null
                hasDex = zip.getEntry("classes.dex") != null
                hasArsc = zip.getEntry("resources.arsc") != null
            }
        }.onFailure { err ->
            return ApkVerificationResult(false, apkFile.absolutePath, apkFile.length(), false, false, false, "تعذّر فتح أرشيف APK: ${err.message}")
        }
        val valid = hasManifest && hasDex
        return ApkVerificationResult(
            valid = valid,
            apkPath = apkFile.absolutePath,
            sizeBytes = apkFile.length(),
            hasManifest = hasManifest,
            hasClassesDex = hasDex,
            hasResourcesArsc = hasArsc,
            reason = if (valid) "تم التحقق من سلامة ملف APK (AndroidManifest.xml + classes.dex)." else "ملف APK ينقصه ملفات أساسية."
        )
    }

    /**
     * Parses common Java/Gradle build errors and suggests/applies safe automatic fixes.
     */
    fun diagnoseAndRepair(projectDir: File, log: String): List<String> {
        val fixes = mutableListOf<String>()
        if (log.contains("package R does not exist") || log.contains("cannot find symbol: class R")) {
            fixes.add("تم رصد غياب فئة R — إعادة توليد الموارد عبر aapt2 قبل الترجمة.")
        }
        val sdkMissing = log.contains("SDK location not found")
        if (sdkMissing) {
            val sdkHome = System.getenv("ANDROID_HOME") ?: "/opt/android-sdk"
            val lp = File(projectDir, "local.properties")
            if (File(sdkHome).exists()) {
                lp.writeText("sdk.dir=$sdkHome\n")
                fixes.add("تم إنشاء local.properties بمسار Android SDK تلقائياً.")
            }
        }
        return fixes
    }

    /**
     * Builds the given generated Android project into a verified APK using standalone aapt2/javac/d8
     * (preferred on low-RAM/mobile environments) or Gradle as fallback.
     */
    fun buildProject(
        projectDir: File,
        outputApk: File = File(projectDir, "build/outputs/app-debug.apk")
    ): ApkBuildResult {
        val tc = probeToolchain()
        val log = StringBuilder()
        val fixes = mutableListOf<String>()

        if (!tc.canBuildStandalone && !tc.canBuildViaGradle) {
            val msg = "بيئة البناء المحلية غير مكتملة على هذا الجهاز. المكونات الناقصة: ${tc.missingItems.joinToString("، ")}. " +
                "ضع حزمة الأدوات المتوافقة مع ARM64 داخل مجلد toolchain أو شغّل المشروع في بيئة Android SDK القياسية."
            return ApkBuildResult(
                success = false,
                mode = "UNAVAILABLE",
                apkFile = null,
                verification = null,
                buildLog = msg,
                autoFixesApplied = fixes,
                missingToolchainMessage = msg
            )
        }

        outputApk.parentFile?.mkdirs()

        if (tc.canBuildStandalone) {
            val work = File(projectDir, "build/standalone").apply { deleteRecursively(); mkdirs() }
            val compiledRes = File(work, "res.zip")
            val genDir = File(work, "gen").apply { mkdirs() }
            val objDir = File(work, "obj").apply { mkdirs() }
            val dexDir = File(work, "dex").apply { mkdirs() }
            val unsignedApk = File(work, "unsigned.apk")
            val alignedApk = File(work, "aligned.apk")

            val manifest = File(projectDir, "app/src/main/AndroidManifest.xml")
            val resDir = File(projectDir, "app/src/main/res")
            val javaSources = File(projectDir, "app/src/main/java")
                .walkTopDown().filter { it.isFile && it.extension == "java" }.toList()

            fun runStep(stepName: String, cmd: List<String>): Boolean {
                log.appendLine("[$stepName] ${cmd.joinToString(" ")}")
                val proc = ProcessBuilder(cmd)
                    .directory(projectDir)
                    .redirectErrorStream(true)
                    .start()
                val out = proc.inputStream.bufferedReader().readText()
                val code = proc.waitFor()
                if (out.isNotBlank()) log.appendLine(out.trim())
                if (code != 0) {
                    log.appendLine("FAILED ($stepName): exit=$code")
                    fixes.addAll(diagnoseAndRepair(projectDir, out))
                    return false
                }
                return true
            }

            val ok = runStep(
                "aapt2-compile",
                listOf(tc.aapt2Bin!!, "compile", "--dir", resDir.absolutePath, "-o", compiledRes.absolutePath)
            ) && runStep(
                "aapt2-link",
                listOf(
                    tc.aapt2Bin, "link",
                    "-o", unsignedApk.absolutePath,
                    "-I", tc.androidJar!!,
                    "--manifest", manifest.absolutePath,
                    "--java", genDir.absolutePath,
                    "--auto-add-overlay",
                    compiledRes.absolutePath
                )
            ) && run {
                val allJava = (javaSources + genDir.walkTopDown().filter { it.isFile && it.extension == "java" }.toList())
                    .map { it.absolutePath }
                runStep(
                    "javac",
                    listOf(
                        tc.javacBin!!, "--release", "11",
                        "-cp", tc.androidJar,
                        "-d", objDir.absolutePath
                    ) + allJava
                )
            } && run {
                val classFiles = objDir.walkTopDown().filter { it.isFile && it.extension == "class" }.map { it.absolutePath }.toList()
                runStep(
                    "d8",
                    listOf(tc.d8Bin!!, "--lib", tc.androidJar, "--output", dexDir.absolutePath) + classFiles
                )
            } && run {
                // Inject classes.dex into the APK archive cleanly using pure Java Zip
                val dexFile = File(dexDir, "classes.dex")
                val tmpApk = File(work, "with_dex.apk")
                java.util.zip.ZipFile(unsignedApk).use { srcZip ->
                    java.util.zip.ZipOutputStream(tmpApk.outputStream()).use { zos ->
                        srcZip.entries().asSequence().forEach { entry ->
                            if (entry.name != "classes.dex") {
                                zos.putNextEntry(java.util.zip.ZipEntry(entry.name))
                                srcZip.getInputStream(entry).use { it.copyTo(zos) }
                                zos.closeEntry()
                            }
                        }
                        zos.putNextEntry(java.util.zip.ZipEntry("classes.dex"))
                        dexFile.inputStream().use { it.copyTo(zos) }
                        zos.closeEntry()
                    }
                }
                tmpApk.copyTo(unsignedApk, overwrite = true)
                true
            } && run {
                val alignedOk = if (tc.zipalignBin != null) {
                    runStep("zipalign", listOf(tc.zipalignBin, "-f", "4", unsignedApk.absolutePath, alignedApk.absolutePath))
                } else {
                    unsignedApk.copyTo(alignedApk, overwrite = true)
                    true
                }
                if (!alignedOk) return@run false

                if (tc.apksignerBin != null) {
                    val keystore = ensureDebugKeystore(File(work, "debug.keystore"), log)
                    if (keystore != null) {
                        runStep(
                            "apksigner",
                            listOf(
                                tc.apksignerBin, "sign",
                                "--ks", keystore.absolutePath,
                                "--ks-pass", "pass:android",
                                "--key-pass", "pass:android",
                                "--ks-key-alias", "androiddebugkey",
                                "--out", outputApk.absolutePath,
                                alignedApk.absolutePath
                            )
                        )
                    } else {
                        alignedApk.copyTo(outputApk, overwrite = true)
                        true
                    }
                } else {
                    alignedApk.copyTo(outputApk, overwrite = true)
                    true
                }
            }

            if (ok) {
                val verification = verifyApkFile(outputApk)
                return ApkBuildResult(
                    success = verification.valid,
                    mode = "STANDALONE_AAPT2_JAVAC_D8",
                    apkFile = outputApk.takeIf { verification.valid },
                    verification = verification,
                    buildLog = log.toString(),
                    autoFixesApplied = fixes
                )
            }
        }

        // Fallback to Gradle if available and standalone wasn't used/failed
        if (tc.canBuildViaGradle) {
            val lp = File(projectDir, "local.properties")
            if (!lp.exists()) {
                val sdkHome = System.getenv("ANDROID_HOME") ?: "/opt/android-sdk"
                if (File(sdkHome).exists()) {
                    lp.writeText("sdk.dir=$sdkHome\n")
                    fixes.add("تم إنشاء local.properties تلقائياً.")
                }
            }
            val proc = ProcessBuilder(tc.gradleBin!!, "assembleDebug", "--no-daemon")
                .directory(projectDir)
                .redirectErrorStream(true)
                .start()
            val out = proc.inputStream.bufferedReader().readText()
            val code = proc.waitFor()
            log.appendLine(out)
            if (code == 0) {
                val gradleApk = File(projectDir, "app/build/outputs/apk/debug/app-debug.apk")
                if (gradleApk.exists()) gradleApk.copyTo(outputApk, overwrite = true)
                val verification = verifyApkFile(outputApk)
                return ApkBuildResult(
                    success = verification.valid,
                    mode = "GRADLE_ASSEMBLE_DEBUG",
                    apkFile = outputApk.takeIf { verification.valid },
                    verification = verification,
                    buildLog = log.toString(),
                    autoFixesApplied = fixes
                )
            }
        }

        return ApkBuildResult(
            success = false,
            mode = "FAILED",
            apkFile = null,
            verification = null,
            buildLog = log.toString(),
            autoFixesApplied = fixes
        )
    }

    private fun ensureDebugKeystore(ksFile: File, log: StringBuilder): File? {
        if (ksFile.exists()) return ksFile
        val keytool = findBinary("keytool", emptyList()) ?: return null
        val proc = ProcessBuilder(
            keytool, "-genkeypair", "-v",
            "-keystore", ksFile.absolutePath,
            "-storepass", "android",
            "-alias", "androiddebugkey",
            "-keypass", "android",
            "-keyalg", "RSA",
            "-keysize", "2048",
            "-validity", "10000",
            "-dname", "CN=AMGAI Debug,O=AMGAI,C=IQ"
        ).redirectErrorStream(true).start()
        val out = proc.inputStream.bufferedReader().readText()
        val code = proc.waitFor()
        if (code != 0) {
            log.appendLine("keytool warning: $out")
            return null
        }
        return ksFile
    }
}

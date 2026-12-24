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
    val keytoolBin: String?,
    val androidJar: String?,
    val canBuildViaGradle: Boolean,
    val canBuildStandalone: Boolean,
    val missingItems: List<String>,
    val deviceArch: String = System.getProperty("os.arch") ?: "unknown",
    val nativeLibraryDir: String? = null,
    val inProcessJavacAvailable: Boolean = false,
    val d8Jar: String? = null,
    val apksignerJar: String? = null,
    val ecjJar: String? = null,
    val wxExecutable: Boolean = false,
    val wxDiagnostic: String = ""
)

data class ApkVerificationResult(
    val valid: Boolean,
    val apkPath: String,
    val sizeBytes: Long,
    val hasManifest: Boolean,
    val hasClassesDex: Boolean,
    val hasResourcesArsc: Boolean,
    val isSigned: Boolean = false,
    val signatureVerified: Boolean = false,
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
 *  - Android 10+ W^X-compliant nativeLibraryDir binaries (`libaapt2.so`, `libd8.so`, `libzipalign.so`, `libapksigner.so`, `libjavac.so`, `libjava.so`, `libkeytool.so`).
 *  - On-device toolchain directory (`filesDir/toolchain/`, `bin/`, `build-tools/`, `jdk/bin/`, `lib/`).
 *  - Pure-JVM / JAR execution (`javax.tools.ToolProvider`, `ecj.jar`, `d8.jar`, `apksigner.jar`) to avoid `/bin/sh` wrapper failures on Android.
 *  - Host/VM Android SDK (`ANDROID_HOME` / `/opt/android-sdk`) + `javac`/`aapt2`/`d8`/`zipalign`/`apksigner` OR `gradle`.
 * Never claims success unless a real APK passes ZIP magic + AndroidManifest.xml + classes.dex + size verification.
 */
class LocalApkBuilder(
    private val customToolchainDir: File? = null,
    private val nativeLibraryDir: File? = null
) {
    private fun toolSearchDirs(): List<File> {
        val sdkHome = System.getenv("ANDROID_HOME")?.takeIf { it.isNotBlank() }
            ?: System.getenv("ANDROID_SDK_ROOT")?.takeIf { it.isNotBlank() }
            ?: "/opt/android-sdk"
        val sdkDir = File(sdkHome)

        val buildToolsDirs = File(sdkDir, "build-tools")
            .listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.name } ?: emptyList()

        return buildList {
            nativeLibraryDir?.let { add(it) }
            customToolchainDir?.let {
                add(it)
                add(File(it, "bin"))
                add(File(it, "build-tools"))
                add(File(it, "jdk/bin"))
                add(File(it, "lib"))
                add(File(it, "jars"))
            }
            addAll(buildToolsDirs)
            add(File(sdkDir, "cmdline-tools/latest/bin"))
            buildToolsDirs.forEach { add(File(it, "lib")) }
        }
    }

    private fun findBinary(name: String, extraDirs: List<File>): String? {
        val candidates = listOf(name, "lib${name}.so")
        for (d in extraDirs) {
            if (!d.exists()) continue
            for (cand in candidates) {
                val f = File(d, cand)
                if (f.exists() && f.canExecute()) return f.absolutePath
            }
        }
        val pathDirs = System.getenv("PATH")?.split(File.pathSeparator)?.map { File(it) } ?: emptyList()
        for (d in pathDirs) {
            val f = File(d, name)
            if (f.exists() && f.canExecute()) return f.absolutePath
        }
        return null
    }

    private fun findJar(name: String, extraDirs: List<File>): String? {
        for (d in extraDirs) {
            if (!d.exists()) continue
            val f = File(d, name)
            if (f.exists() && f.isFile && f.length() > 1024L) return f.absolutePath
        }
        return null
    }

    private fun testBinaryExec(binPath: String?): Pair<Boolean, String> {
        if (binPath == null) return false to "لم يُعثر على ملف تنفيذي لفحص W^X"
        return runCatching {
            val proc = ProcessBuilder(binPath, "version")
                .redirectErrorStream(true)
                .start()
            proc.inputStream.bufferedReader().readText()
            proc.waitFor()
            true to "التنفيذ المباشر مسموح ($binPath)"
        }.getOrElse { err ->
            false to "تعذر التنفيذ (احتمال سياسة W^X أو عدم توافق المعمارية): ${err.message}"
        }
    }

    fun probeToolchain(): ToolchainStatus {
        val sdkHome = System.getenv("ANDROID_HOME")?.takeIf { it.isNotBlank() }
            ?: System.getenv("ANDROID_SDK_ROOT")?.takeIf { it.isNotBlank() }
            ?: "/opt/android-sdk"
        val sdkDir = File(sdkHome)

        val platformJars = File(sdkDir, "platforms")
            .listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.name }
            ?.map { File(it, "android.jar") }?.filter { it.exists() } ?: emptyList()

        val searchDirs = toolSearchDirs()

        val javaBin = findBinary("java", searchDirs)
        val javacBin = findBinary("javac", searchDirs)
        val gradleBin = findBinary("gradle", searchDirs)
        val aapt2Bin = findBinary("aapt2", searchDirs)
        val d8Bin = findBinary("d8", searchDirs)
        val zipalignBin = findBinary("zipalign", searchDirs)
        val apksignerBin = findBinary("apksigner", searchDirs)
        val keytoolBin = findBinary("keytool", searchDirs)

        val d8Jar = findJar("d8.jar", searchDirs)
        val apksignerJar = findJar("apksigner.jar", searchDirs)
        val ecjJar = findJar("ecj.jar", searchDirs) ?: findJar("ecj-3.36.0.jar", searchDirs)
        val inProcessJavac = runCatching {
            javax.tools.ToolProvider.getSystemJavaCompiler() != null
        }.getOrDefault(false)

        val androidJar = listOfNotNull(
            customToolchainDir?.let { File(it, "android.jar") }?.takeIf { it.exists() },
            customToolchainDir?.let { File(it, "lib/android.jar") }?.takeIf { it.exists() },
            platformJars.firstOrNull()
        ).firstOrNull()?.absolutePath

        val hasJavaCompiler = javacBin != null || inProcessJavac || (javaBin != null && ecjJar != null)
        val hasDexCompiler = d8Bin != null || (javaBin != null && d8Jar != null)

        val missing = mutableListOf<String>()
        if (javaBin == null && !inProcessJavac) missing.add("JDK (java)")
        if (!hasJavaCompiler) missing.add("Java Compiler (javac أو ecj.jar)")
        if (aapt2Bin == null) missing.add("aapt2 / libaapt2.so")
        if (!hasDexCompiler) missing.add("d8 / d8.jar")
        if (androidJar == null) missing.add("android.jar")
        if (apksignerBin == null && apksignerJar == null) missing.add("apksigner / apksigner.jar")
        if (gradleBin == null) missing.add("gradle (اختياري)")

        val (wxOk, wxDiag) = testBinaryExec(aapt2Bin ?: javaBin)
        val canGradle = gradleBin != null && javaBin != null && androidJar != null
        val canStandalone = hasJavaCompiler && aapt2Bin != null && hasDexCompiler && androidJar != null && (aapt2Bin.let { wxOk })

        return ToolchainStatus(
            javaBin = javaBin,
            javacBin = javacBin,
            gradleBin = gradleBin,
            aapt2Bin = aapt2Bin,
            d8Bin = d8Bin,
            zipalignBin = zipalignBin,
            apksignerBin = apksignerBin,
            keytoolBin = keytoolBin,
            androidJar = androidJar,
            canBuildViaGradle = canGradle,
            canBuildStandalone = canStandalone,
            missingItems = missing,
            deviceArch = System.getProperty("os.arch") ?: "unknown",
            nativeLibraryDir = nativeLibraryDir?.absolutePath,
            inProcessJavacAvailable = inProcessJavac,
            d8Jar = d8Jar,
            apksignerJar = apksignerJar,
            ecjJar = ecjJar,
            wxExecutable = wxOk,
            wxDiagnostic = wxDiag
        )
    }

    fun verifyApkFile(apkFile: File): ApkVerificationResult {
        if (!apkFile.exists() || apkFile.length() < 1024L) {
            return ApkVerificationResult(false, apkFile.absolutePath, apkFile.length(), false, false, false, false, false, "ملف APK غير موجود أو حجمه غير صالح.")
        }
        val magicOk = RandomAccessFile(apkFile, "r").use { raf ->
            raf.read() == 0x50 && raf.read() == 0x4B // 'PK' ZIP header
        }
        if (!magicOk) {
            return ApkVerificationResult(false, apkFile.absolutePath, apkFile.length(), false, false, false, false, false, "ترويسة ZIP/APK غير صالحة.")
        }
        var hasManifest = false
        var hasDex = false
        var hasArsc = false
        var hasMetaInfSig = false
        runCatching {
            ZipFile(apkFile).use { zip ->
                hasManifest = zip.getEntry("AndroidManifest.xml") != null
                hasDex = zip.getEntry("classes.dex") != null
                hasArsc = zip.getEntry("resources.arsc") != null
                hasMetaInfSig = zip.entries().asSequence().any { e ->
                    e.name.startsWith("META-INF/") && (e.name.endsWith(".RSA") || e.name.endsWith(".DSA") || e.name.endsWith(".EC") || e.name.endsWith(".SF"))
                }
            }
        }.onFailure { err ->
            return ApkVerificationResult(false, apkFile.absolutePath, apkFile.length(), false, false, false, false, false, "تعذّر فتح أرشيف APK: ${err.message}")
        }

        // Verify v1/v2/v3 cryptographic signature via apksigner when available
        val tc = probeToolchain()
        var sigVerified = false
        var isSigned = hasMetaInfSig
        if (tc.apksignerBin != null || (tc.javaBin != null && tc.apksignerJar != null)) {
            val cmd = if (tc.apksignerBin != null) {
                listOf(tc.apksignerBin, "verify", "--verbose", apkFile.absolutePath)
            } else {
                listOf(tc.javaBin!!, "-jar", tc.apksignerJar!!, "verify", "--verbose", apkFile.absolutePath)
            }
            val code = runCatching {
                val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
                p.inputStream.bufferedReader().readText()
                p.waitFor()
            }.getOrDefault(-1)
            if (code == 0) {
                sigVerified = true
                isSigned = true
            }
        }

        val valid = hasManifest && hasDex
        val sigText = when {
            sigVerified -> "التوقيع مُتحقّق بـ apksigner ✓"
            isSigned -> "يحتوي توقيع META-INF (تعذر تشغيل apksigner للتحقق الكامل)"
            else -> "تنبيه: الملف غير موقّع — لا يمكن تثبيته عبر PackageInstaller بدون توقيع"
        }
        return ApkVerificationResult(
            valid = valid,
            apkPath = apkFile.absolutePath,
            sizeBytes = apkFile.length(),
            hasManifest = hasManifest,
            hasClassesDex = hasDex,
            hasResourcesArsc = hasArsc,
            isSigned = isSigned,
            signatureVerified = sigVerified,
            reason = if (valid) "تم التحقق من سلامة APK (AndroidManifest.xml + classes.dex) | $sigText" else "ملف APK ينقصه ملفات أساسية."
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
                when {
                    tc.javacBin != null -> runStep(
                        "javac",
                        listOf(
                            tc.javacBin, "--release", "11",
                            "-cp", tc.androidJar,
                            "-d", objDir.absolutePath
                        ) + allJava
                    )
                    tc.inProcessJavacAvailable -> {
                        log.appendLine("[javac-in-process] compiling ${allJava.size} files")
                        val compiler = javax.tools.ToolProvider.getSystemJavaCompiler()
                        val errBuf = java.io.ByteArrayOutputStream()
                        val args = (listOf("--release", "11", "-cp", tc.androidJar, "-d", objDir.absolutePath) + allJava).toTypedArray()
                        val rc = compiler.run(null, null, errBuf, *args)
                        val msg = errBuf.toString("UTF-8")
                        if (msg.isNotBlank()) log.appendLine(msg.trim())
                        if (rc != 0) fixes.addAll(diagnoseAndRepair(projectDir, msg))
                        rc == 0
                    }
                    tc.javaBin != null && tc.ecjJar != null -> runStep(
                        "ecj",
                        listOf(
                            tc.javaBin, "-jar", tc.ecjJar,
                            "-11", "-cp", tc.androidJar,
                            "-d", objDir.absolutePath
                        ) + allJava
                    )
                    else -> {
                        log.appendLine("FAILED (javac): no Java compiler available")
                        false
                    }
                }
            } && run {
                val classFiles = objDir.walkTopDown().filter { it.isFile && it.extension == "class" }.map { it.absolutePath }.toList()
                when {
                    tc.d8Bin != null -> runStep(
                        "d8",
                        listOf(tc.d8Bin, "--lib", tc.androidJar, "--output", dexDir.absolutePath) + classFiles
                    )
                    tc.javaBin != null && tc.d8Jar != null -> runStep(
                        "d8-jar",
                        listOf(
                            tc.javaBin, "-cp", tc.d8Jar, "com.android.tools.r8.D8",
                            "--lib", tc.androidJar, "--output", dexDir.absolutePath
                        ) + classFiles
                    )
                    else -> {
                        log.appendLine("FAILED (d8): no DEX compiler available")
                        false
                    }
                }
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

                if (tc.apksignerBin != null || (tc.javaBin != null && tc.apksignerJar != null)) {
                    val keystore = ensureDebugKeystore(File(work, "debug.keystore"), log, tc)
                    if (keystore != null) {
                        val signArgs = listOf(
                            "sign",
                            "--ks", keystore.absolutePath,
                            "--ks-pass", "pass:android",
                            "--key-pass", "pass:android",
                            "--ks-key-alias", "androiddebugkey",
                            "--out", outputApk.absolutePath,
                            alignedApk.absolutePath
                        )
                        if (tc.apksignerBin != null) {
                            runStep("apksigner", listOf(tc.apksignerBin) + signArgs)
                        } else {
                            runStep("apksigner-jar", listOf(tc.javaBin!!, "-jar", tc.apksignerJar!!) + signArgs)
                        }
                    } else {
                        log.appendLine("WARN: keytool not found — output APK is UNSIGNED and cannot be installed without signing.")
                        alignedApk.copyTo(outputApk, overwrite = true)
                        true
                    }
                } else {
                    log.appendLine("WARN: apksigner not found — output APK is UNSIGNED and cannot be installed without signing.")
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

    private fun ensureDebugKeystore(ksFile: File, log: StringBuilder, tc: ToolchainStatus): File? {
        if (ksFile.exists()) return ksFile
        val keytool = tc.keytoolBin ?: findBinary("keytool", toolSearchDirs()) ?: return null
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

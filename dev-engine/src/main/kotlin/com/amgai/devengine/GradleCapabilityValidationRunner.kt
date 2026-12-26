package com.amgai.devengine

import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Executes the project's Gradle test task without a shell and derives activation
 * evidence only from the completed process plus its JUnit XML output.
 *
 * This adapter is intended for a host environment that has Gradle installed.
 * Android runtime integration must provide an equivalent supported build runner;
 * the app must not assume that a Gradle executable exists on-device.
 */
interface CapabilityValidationRunner {
    fun runTests(projectDir: File): CapabilityValidationReport
}

class GradleCapabilityValidationRunner(
    private val workspaceDir: File,
    private val permissions: WorkspacePermissions,
    private val gradleCommand: String = "gradle",
    private val timeout: Duration = Duration.ofMinutes(10)
) : CapabilityValidationRunner {
    init {
        require(gradleCommand.isNotBlank() && gradleCommand.length <= 200)
        require(!timeout.isNegative && !timeout.isZero && timeout <= Duration.ofMinutes(30))
    }

    override fun runTests(projectDir: File): CapabilityValidationReport {
        require(permissions.canRunSandboxTests()) {
            "Workspace permission denied for running generated-project tests."
        }
        val root = workspaceDir.canonicalFile
        val project = projectDir.canonicalFile
        require(project.path.startsWith(root.path + File.separator) && project.isDirectory) {
            "Test project must be an existing directory inside AMGAI's workspace."
        }

        val logFile = File(project, "build/amgai-validation-runner.log")
        require(permissions.isInsideWorkspace(logFile) && permissions.canCreate(logFile)) {
            "Workspace permission denied for test-runner diagnostics."
        }
        logFile.parentFile?.mkdirs()
        require(permissions.isInsideWorkspace(logFile)) {
            "Test-runner diagnostics escaped AMGAI's workspace."
        }

        val startedAt = Instant.now()
        val process = ProcessBuilder(
            gradleCommand,
            "--no-daemon",
            "--offline",
            "test",
            "--console=plain"
        ).directory(project).redirectErrorStream(true).redirectOutput(logFile).start()

        val finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroy()
            if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly()
            throw IllegalStateException("Gradle test run timed out; no capability can be activated.")
        }

        val exitCode = process.exitValue()
        val result = parseJUnitReports(File(project, "build/test-results/test"))
        require(exitCode == 0 && result.testCount > 0 && result.failureCount == 0) {
            "Gradle validation did not pass (exit=$exitCode, tests=${result.testCount}, failures=${result.failureCount}). See runner log."
        }

        return CapabilityValidationReport.fromCompletedRunner(
            runner = "Gradle test ($gradleCommand)",
            completedAt = Instant.now().toString(),
            testCount = result.testCount,
            failureCount = result.failureCount,
            passed = true
        )
    }

    private data class JUnitTotals(val testCount: Int, val failureCount: Int)

    private fun parseJUnitReports(resultsDir: File): JUnitTotals {
        require(permissions.isInsideWorkspace(resultsDir) && resultsDir.isDirectory) {
            "Gradle did not produce a JUnit test-results directory."
        }
        val xmlFiles = resultsDir.walkTopDown()
            .filter { it.isFile && it.extension.equals("xml", ignoreCase = true) }
            .toList()
        require(xmlFiles.isNotEmpty()) { "Gradle produced no JUnit XML reports." }

        var tests = 0
        var failures = 0
        val factory = DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
            setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
        }

        xmlFiles.forEach { file ->
            require(permissions.isInsideWorkspace(file) && permissions.canRead(file)) {
                "Workspace permission denied while reading JUnit results."
            }
            val document = factory.newDocumentBuilder().parse(file)
            val root = document.documentElement
            val suites = when (root.tagName) {
                "testsuite" -> listOf(root)
                "testsuites" -> {
                    val nodes = root.getElementsByTagName("testsuite")
                    (0 until nodes.length).mapNotNull { nodes.item(it) as? org.w3c.dom.Element }
                }
                else -> emptyList()
            }
            require(suites.isNotEmpty()) { "Unrecognized JUnit XML report: ${file.name}" }
            suites.forEach { suite ->
                tests += suite.getAttribute("tests").toIntOrNull()
                    ?: throw IllegalArgumentException("Invalid JUnit test count in ${file.name}")
                failures += (suite.getAttribute("failures").toIntOrNull() ?: 0)
                failures += (suite.getAttribute("errors").toIntOrNull() ?: 0)
            }
        }
        return JUnitTotals(tests, failures)
    }
}

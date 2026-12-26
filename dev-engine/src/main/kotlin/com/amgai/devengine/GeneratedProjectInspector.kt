package com.amgai.devengine

import java.io.File
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

data class GeneratedProjectInspection(
    val valid: Boolean,
    val checkedFiles: List<String>,
    val errors: List<String>
)

/**
 * Static pre-build inspection for AMGAI-generated Android projects.
 * This does not execute code, build an APK, or claim runtime isolation.
 */
class GeneratedProjectInspector(
    private val workspacePermissions: WorkspacePermissions
) {
    fun inspect(project: GeneratedProject): GeneratedProjectInspection {
        val errors = mutableListOf<String>()
        val checked = mutableListOf<String>()
        val root = project.rootDir

        if (!workspacePermissions.isInsideWorkspace(root)) {
            return GeneratedProjectInspection(false, emptyList(), listOf("Project root is outside the AMGAI workspace."))
        }
        if (!root.isDirectory) {
            return GeneratedProjectInspection(false, emptyList(), listOf("Project directory does not exist."))
        }

        val required = listOf(
            "settings.gradle",
            "build.gradle",
            "gradle.properties",
            "app/build.gradle",
            "app/src/main/AndroidManifest.xml",
            "app/src/main/res/values/strings.xml",
            "app/src/main/res/layout/activity_main.xml",
            "app/src/main/java/${project.packageName.replace('.', '/')}/MainActivity.java"
        )

        val files = required.associateWith { relative -> File(root, relative) }
        for ((relative, file) in files) {
            if (!workspacePermissions.isInsideWorkspace(file)) {
                errors += "Path escapes workspace: $relative"
            } else if (!file.isFile || !file.canRead()) {
                errors += "Required project file is missing or unreadable: $relative"
            } else {
                checked += relative
            }
        }
        if (errors.isNotEmpty()) return GeneratedProjectInspection(false, checked, errors)

        val manifest = files.getValue("app/src/main/AndroidManifest.xml")
        val strings = files.getValue("app/src/main/res/values/strings.xml")
        val layout = files.getValue("app/src/main/res/layout/activity_main.xml")
        val gradle = files.getValue("app/build.gradle")
        val activity = files.getValue(required.last())

        val manifestDoc = parseXml(manifest, "AndroidManifest.xml", errors)
        val stringsDoc = parseXml(strings, "strings.xml", errors)
        val layoutDoc = parseXml(layout, "activity_main.xml", errors)
        val stringNames = mutableSetOf<String>()
        if (stringsDoc != null) {
            val resources = stringsDoc.getElementsByTagName("string")
            for (index in 0 until resources.length) {
                val element = resources.item(index) as? org.w3c.dom.Element ?: continue
                val name = element.getAttribute("name")
                if (name.isBlank()) errors += "A string resource is missing its name."
                else if (!stringNames.add(name)) errors += "Duplicate string resource name: $name."
            }
        }
        if (manifestDoc != null) {
            val appLabel = manifestDoc.getElementsByTagName("application").item(0) as? org.w3c.dom.Element
            val labelRef = appLabel?.getAttribute("android:label").orEmpty()
            if (labelRef.startsWith("@string/") && labelRef.removePrefix("@string/") !in stringNames) {
                errors += "Manifest application label references a missing string resource."
            }
        }
        if (layoutDoc != null) {
            val elements = layoutDoc.getElementsByTagName("*")
            val referencePattern = Regex("@string/([A-Za-z0-9_]+)")
            for (index in 0 until elements.length) {
                val element = elements.item(index) as? org.w3c.dom.Element ?: continue
                val attributes = element.attributes
                for (attributeIndex in 0 until attributes.length) {
                    val value = attributes.item(attributeIndex).nodeValue.orEmpty()
                    for (match in referencePattern.findAll(value)) {
                        if (match.groupValues[1] !in stringNames) {
                            errors += "Layout references a missing string resource: ${match.groupValues[1]}."
                        }
                    }
                }
            }
        }

        if (manifestDoc != null) {
            val rootElement = manifestDoc.documentElement
            val manifestPackage = rootElement.getAttribute("package")
            if (manifestPackage != project.packageName) {
                errors += "Manifest package does not match the generated project package."
            }
            if (manifestDoc.getElementsByTagName("uses-permission").length > 0 ||
                manifestDoc.getElementsByTagName("uses-permission-sdk-23").length > 0
            ) {
                errors += "Generated prototype unexpectedly declares Android permissions."
            }
            val activities = manifestDoc.getElementsByTagName("activity")
            var hasMainLauncher = false
            for (index in 0 until activities.length) {
                val activityElement = activities.item(index) as? org.w3c.dom.Element ?: continue
                val activityName = activityElement.getAttribute("android:name")
                if (activityName != ".MainActivity" && activityName != "${project.packageName}.MainActivity") continue
                val actions = activityElement.getElementsByTagName("action")
                val categories = activityElement.getElementsByTagName("category")
                val hasMainAction = (0 until actions.length).any { actionIndex ->
                    (actions.item(actionIndex) as? org.w3c.dom.Element)
                        ?.getAttribute("android:name") == "android.intent.action.MAIN"
                }
                val hasLauncherCategory = (0 until categories.length).any { categoryIndex ->
                    (categories.item(categoryIndex) as? org.w3c.dom.Element)
                        ?.getAttribute("android:name") == "android.intent.category.LAUNCHER"
                }
                if (hasMainAction && hasLauncherCategory) hasMainLauncher = true
            }
            if (!hasMainLauncher) {
                errors += "Manifest MainActivity is missing the MAIN/LAUNCHER entry point."
            }
        }

        val gradleText = gradle.readText()
        if (!gradleText.contains("namespace '${project.packageName}'") ||
            !gradleText.contains("applicationId '${project.packageName}'")
        ) {
            errors += "Gradle namespace/applicationId does not match the generated package."
        }
        val rootGradle = files.getValue("build.gradle").readText()
        if (!rootGradle.contains("id 'com.android.application' version '8.5.2' apply false")) {
            errors += "Root Gradle file is missing the expected Android Gradle plugin declaration."
        }
        if (!gradleText.contains("id 'com.android.application'") ||
            !Regex("""compileSdk\s+34""").containsMatchIn(gradleText) ||
            !Regex("""minSdk\s+26""").containsMatchIn(gradleText) ||
            !Regex("""targetSdk\s+34""").containsMatchIn(gradleText)
        ) {
            errors += "Android Gradle configuration is missing required plugin or SDK settings."
        }
        if (!gradleText.contains("sourceCompatibility JavaVersion.VERSION_17") ||
            !gradleText.contains("targetCompatibility JavaVersion.VERSION_17")
        ) {
            errors += "Generated Android project must target Java 17 for both source and bytecode."
        }

        val source = activity.readText()
        if (!source.contains("package ${project.packageName};") ||
            !source.contains("class MainActivity")
        ) {
            errors += "MainActivity package or class declaration is invalid."
        }
        if (source.contains("original.package", ignoreCase = true)) {
            errors += "Generated source contains a reference to an original application package."
        }

        return GeneratedProjectInspection(errors.isEmpty(), checked, errors)
    }

    private fun parseXml(file: File, label: String, errors: MutableList<String>): org.w3c.dom.Document? =
        try {
            val factory = DocumentBuilderFactory.newInstance()
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false)
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            factory.setXIncludeAware(false)
            factory.isExpandEntityReferences = false
            factory.newDocumentBuilder().parse(file)
        } catch (_: Exception) {
            errors += "$label is not valid safe XML."
            null
        }
}

package com.amgai.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Produces a cautious functional outline from sanitized visible UI snapshots
 * and the package-scoped flow graph. Inferences are hypotheses, not claims
 * about hidden app internals or private behavior.
 */
object VisibleUiFunctionalMap {
    private const val MAX_SNAPSHOTS = 1000

    fun build(filesDir: File, packageId: String): File? = runCatching {
        require(packageId.isNotBlank())
        val root = File(filesDir, "app-lab/analysis").canonicalFile
        val allowed = File(filesDir, "app-lab").canonicalFile
        require(root.path.startsWith(allowed.path + File.separator))
        val safePackage = packageId.replace(Regex("[^A-Za-z0-9_.-]"), "_")
        val graphFile = File(root, "$safePackage-flow-graph.json").canonicalFile
        require(graphFile.parentFile == root && graphFile.isFile)
        val graph = JSONObject(graphFile.readText())
        require(graph.optString("package") == packageId)

        val snapshotsBySignature = linkedMapOf<String, JSONObject>()
        root.listFiles().orEmpty()
            .filter { it.isFile && it.name.startsWith("$safePackage-") &&
                it.name.endsWith(".json") && !it.name.endsWith("-flow-graph.json") }
            .take(MAX_SNAPSHOTS)
            .forEach { file ->
                runCatching {
                    val snapshot = JSONObject(file.readText())
                    if (snapshot.optString("package") == packageId) {
                        val signature = snapshot.optString("signature")
                        if (signature.matches(Regex("[a-fA-F0-9]{64}"))) {
                            snapshotsBySignature[signature] = snapshot
                        }
                    }
                }
            }

        val screens = JSONArray()
        val nodes = graph.optJSONArray("nodes") ?: JSONArray()
        for (index in 0 until nodes.length()) {
            val node = nodes.optJSONObject(index) ?: continue
            val signature = node.optString("signature")
            val snapshot = snapshotsBySignature[signature]
            val labels = JSONArray()
            val kinds = linkedSetOf<String>()
            val controls = JSONArray()
            val elements = snapshot?.optJSONArray("elements") ?: JSONArray()
            for (elementIndex in 0 until elements.length()) {
                val element = elements.optJSONObject(elementIndex) ?: continue
                val label = element.optString("label").trim()
                val kind = element.optString("kind")
                if (label.isNotEmpty() && label.length <= 80) labels.put(label)
                if (kind in VisibleElementKind.values().map { it.name }) kinds.add(kind)
                if (kind == VisibleElementKind.BUTTON.name || kind == VisibleElementKind.NAVIGATION.name || kind == VisibleElementKind.INPUT_FIELD.name || kind == VisibleElementKind.CHECKBOX.name || kind == VisibleElementKind.SWITCH.name || kind == VisibleElementKind.SELECT_FIELD.name || kind == VisibleElementKind.LIST_ITEM.name || kind == VisibleElementKind.MULTILINE_INPUT.name || kind == VisibleElementKind.RADIO_OPTION.name || kind == VisibleElementKind.DATE_FIELD.name) {
                    controls.put(JSONObject().put("kind", kind).put("label", label.take(64)))
                }
            }
            val purpose = inferPurpose((0 until labels.length()).map { labels.optString(it) })
            screens.put(JSONObject()
                .put("signature", signature)
                .put("elementCount", node.optInt("elementCount"))
                .put("visibleLabels", labels)
                .put("visibleControls", controls)
                .put("elementKinds", JSONArray(kinds.toList().sorted()))
                .put("possiblePurpose", purpose)
                .put("confidence", if (purpose == "غير محدد") "low" else "heuristic"))
        }

        val edges = graph.optJSONArray("edges") ?: JSONArray()
        val actions = JSONArray()
        for (index in 0 until edges.length()) {
            val edge = edges.optJSONObject(index) ?: continue
            actions.put(JSONObject()
                .put("from", edge.optString("from"))
                .put("to", edge.optString("to"))
                .put("observations", edge.optInt("observations"))
                .put("interpretation", "انتقال مرئي مرصود؛ سبب الانتقال غير مؤكد"))
        }
        val result = JSONObject()
            .put("package", packageId)
            .put("generatedAt", System.currentTimeMillis())
            .put("source", "user-approved visible UI observations only")
            .put("inferenceNotice", "الأغراض المحتملة تخمينات من النصوص المرئية وليست وصفاً مؤكداً للمنطق الداخلي.")
            .put("screens", screens)
            .put("observedTransitions", actions)
        val output = File(root, "$safePackage-functional-map.json").canonicalFile
        require(output.parentFile == root)
        output.writeText(result.toString(2))
        output
    }.getOrNull()

    private fun inferPurpose(labels: List<String>): String {
        val text = labels.joinToString(" ").lowercase()
        return when {
            listOf("login", "log in", "sign in", "تسجيل الدخول").any { text.contains(it) } ->
                "تسجيل الدخول أو الوصول إلى الحساب"
            listOf("settings", "إعدادات", "preferences").any { text.contains(it) } ->
                "الإعدادات والتفضيلات"
            listOf("search", "بحث", "discover").any { text.contains(it) } ->
                "البحث أو استكشاف المحتوى"
            listOf("profile", "account", "الملف الشخصي", "الحساب").any { text.contains(it) } ->
                "الملف الشخصي أو الحساب"
            listOf("cart", "checkout", "السلة", "الدفع").any { text.contains(it) } ->
                "سلة أو إتمام طلب"
            listOf("home", "الرئيسية", "feed").any { text.contains(it) } ->
                "الشاشة الرئيسية أو موجز المحتوى"
            else -> "غير محدد"
        }
    }
}

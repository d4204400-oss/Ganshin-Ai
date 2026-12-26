package com.amgai.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class VisibleUiFlowNode(
    val signature: String,
    val elementCount: Int,
    val kinds: Set<String>
)

data class VisibleUiFlowEdge(
    val from: String,
    val to: String,
    val observations: Int,
    val lastObservedAt: Long
)

/**
 * Builds a bounded, package-scoped graph from sanitized UI snapshots and
 * hashed transition records. It never stores screenshots or OCR text.
 */
object VisibleUiFlowGraph {
    private const val MAX_SNAPSHOTS = 1000
    private const val MAX_TRANSITIONS = 500

    fun build(filesDir: File, packageId: String): File? = runCatching {
        require(packageId.isNotBlank())
        val root = File(filesDir, "app-lab/analysis").canonicalFile
        val allowed = File(filesDir, "app-lab").canonicalFile
        require(root.path.startsWith(allowed.path + File.separator))
        if (!root.isDirectory) return@runCatching null

        val safePackage = packageId.replace(Regex("[^A-Za-z0-9_.-]"), "_")
        val snapshots = root.listFiles()
            .orEmpty()
            .filter { it.isFile && it.name.startsWith("$safePackage-") &&
                it.name.endsWith(".json") && !it.name.endsWith("-transitions.json") }
            .take(MAX_SNAPSHOTS)

        val nodes = linkedMapOf<String, VisibleUiFlowNode>()
        snapshots.forEach { file ->
            runCatching {
                val json = JSONObject(file.readText())
                if (json.optString("package") != packageId) return@runCatching
                val signature = json.optString("signature")
                if (!signature.matches(Regex("[a-fA-F0-9]{64}"))) return@runCatching
                val elements = json.optJSONArray("elements") ?: JSONArray()
                val kinds = buildSet {
                    for (index in 0 until elements.length()) {
                        val kind = elements.optJSONObject(index)?.optString("kind").orEmpty()
                        if (kind in VisibleElementKind.values().map { it.name }) add(kind)
                    }
                }
                nodes[signature] = VisibleUiFlowNode(signature, elements.length().coerceAtMost(100), kinds)
            }
        }

        val transitionFile = File(root, "$safePackage-transitions.jsonl")
        val aggregated = linkedMapOf<Pair<String, String>, VisibleUiFlowEdge>()
        if (transitionFile.isFile) {
            transitionFile.useLines { lines ->
                lines.take(MAX_TRANSITIONS).forEach { line ->
                    runCatching {
                        val json = JSONObject(line)
                        if (json.optString("package") != packageId) return@runCatching
                        val from = json.optString("from")
                        val to = json.optString("to")
                        if (!from.matches(Regex("[a-fA-F0-9]{64}")) ||
                            !to.matches(Regex("[a-fA-F0-9]{64}")) || from == to
                        ) return@runCatching
                        val key = from to to
                        val old = aggregated[key]
                        aggregated[key] = VisibleUiFlowEdge(
                            from = from,
                            to = to,
                            observations = (old?.observations ?: 0) + 1,
                            lastObservedAt = maxOf(old?.lastObservedAt ?: 0L, json.optLong("observedAt"))
                        )
                    }
                }
            }
        }

        val graph = JSONObject()
            .put("package", packageId)
            .put("generatedAt", System.currentTimeMillis())
            .put("nodes", JSONArray().apply {
                nodes.values.forEach { node ->
                    put(JSONObject()
                        .put("signature", node.signature)
                        .put("elementCount", node.elementCount)
                        .put("kinds", JSONArray(node.kinds.toList().sorted())))
                }
            })
            .put("edges", JSONArray().apply {
                aggregated.values.forEach { edge ->
                    put(JSONObject()
                        .put("from", edge.from)
                        .put("to", edge.to)
                        .put("observations", edge.observations)
                        .put("lastObservedAt", edge.lastObservedAt))
                }
            })
        val output = File(root, "$safePackage-flow-graph.json").canonicalFile
        require(output.parentFile == root)
        output.writeText(graph.toString(2))
        output
    }.getOrNull()
}

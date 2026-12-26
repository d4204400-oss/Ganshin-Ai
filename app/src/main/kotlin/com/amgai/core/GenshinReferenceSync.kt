package com.amgai.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.amgai.evolution.ExperienceMemoryStore
import com.amgai.gamecore.GenshinKnowledgeBase
import com.amgai.gamecore.GenshinKnowledgeDomain
import com.amgai.gamecore.GenshinKnowledgeEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * Imports concise, source-attributed public reference metadata.
 *
 * This API is an unofficial static-data service; it does not connect to or inspect
 * the running game. Only explicitly approved non-weapon categories are imported.
 * No images, account data, player identifiers, or game-client data are requested.
 */
internal object GenshinReferenceSync {
    private const val BASE_URL = "https://genshin.jmp.blue"
    private const val PREFS = "genshin_reference_sync"
    private const val LAST_SUCCESS_MS = "last_success_ms"
    private const val LAST_ATTEMPT_MS = "last_attempt_ms"
    private const val MIN_SYNC_INTERVAL_MS = 24L * 60L * 60L * 1000L
    private const val MIN_RETRY_INTERVAL_MS = 60L * 60L * 1000L
    private const val MAX_RESPONSE_BYTES = 5 * 1024 * 1024

    private val allowedDomains = mapOf(
        "characters" to GenshinKnowledgeDomain.CHARACTER,
        "artifacts" to GenshinKnowledgeDomain.ARTIFACT,
        "enemies" to GenshinKnowledgeDomain.ENEMY,
        "boss" to GenshinKnowledgeDomain.ENEMY,
        "consumables" to GenshinKnowledgeDomain.RESOURCE,
        "materials" to GenshinKnowledgeDomain.MATERIAL,
        "elements" to GenshinKnowledgeDomain.ELEMENT,
        "nations" to GenshinKnowledgeDomain.EXPLORATION,
        "domains" to GenshinKnowledgeDomain.QUEST,
        "achievements" to GenshinKnowledgeDomain.QUEST,
        "foods" to GenshinKnowledgeDomain.RESOURCE
    )

    private val metadataFields = listOf(
        "vision", "element", "nation", "region", "rarity", "affiliation",
        "type", "subType", "category", "location", "domain", "effect",
        "description", "skillTalents", "passiveTalents", "constellations",
        "drops", "drop", "resistance", "twoPieceBonus", "fourPieceBonus", "source", "reward"
    )

    suspend fun syncIfDue(
        context: Context,
        knowledgeBase: GenshinKnowledgeBase,
        memoryStore: ExperienceMemoryStore
    ): Int = withContext(Dispatchers.IO) {
        if (!isWifiConnected(context)) return@withContext 0
        val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - preferences.getLong(LAST_SUCCESS_MS, 0L) < MIN_SYNC_INTERVAL_MS) {
            return@withContext 0
        }
        // Failed/partial syncs retry hourly rather than on every app launch or after a full day.
        if (now - preferences.getLong(LAST_ATTEMPT_MS, 0L) < MIN_RETRY_INTERVAL_MS) {
            return@withContext 0
        }
        preferences.edit().putLong(LAST_ATTEMPT_MS, now).apply()

        val availableTypes = runCatching {
            parseTypeNames(fetchText("$BASE_URL/"))
        }.getOrDefault(emptySet())
        val categories = allowedDomains.keys.filter { it in availableTypes }
        if (categories.isEmpty()) return@withContext 0

        var imported = 0
        var everyCategorySucceeded = true
        categories.forEach { type ->
            val endpoint = "$BASE_URL/$type/all?lang=en"
            val entries = runCatching {
                parseEntries(type, fetchText(endpoint), endpoint)
            }.onFailure {
                // A partial import must not postpone retrying failed categories for a day.
                everyCategorySucceeded = false
            }.getOrNull() ?: emptyList()
            entries.forEach { entry ->
                if (knowledgeBase.upsert(entry)) imported++
            }
        }

        if (imported > 0) {
            memoryStore.saveGenshinKnowledgeEntries(knowledgeBase.snapshot())
        }
        if (everyCategorySucceeded) {
            preferences.edit().putLong(LAST_SUCCESS_MS, now).apply()
        }
        imported
    }

    private fun isWifiConnected(context: Context): Boolean {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = manager.activeNetwork ?: return false
        val capabilities = manager.getNetworkCapabilities(network) ?: return false
        return capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    private fun fetchText(address: String): String {
        val connection = URL(address).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = 10_000
            connection.readTimeout = 15_000
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("User-Agent", "AMGAI-Genshin-Reference/1.0")
            val status = connection.responseCode
            require(status in 200..299) { "Reference API returned HTTP $status" }
            val declaredLength = connection.contentLength
            require(declaredLength <= MAX_RESPONSE_BYTES) { "Reference response is too large" }
            val output = connection.inputStream.use { input ->
                val buffer = ByteArray(8192)
                val result = java.io.ByteArrayOutputStream()
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    require(total <= MAX_RESPONSE_BYTES) { "Reference response exceeded size limit" }
                    result.write(buffer, 0, count)
                }
                result.toByteArray()
            }
            return output.toString(Charsets.UTF_8)
        } finally {
            connection.disconnect()
        }
    }

    internal fun parseTypeNames(payload: String): Set<String> {
        val names = linkedSetOf<String>()
        val trimmed = payload.trim()
        if (trimmed.startsWith("[")) {
            val array = JSONArray(trimmed)
            for (index in 0 until array.length()) {
                array.optString(index).lowercase(Locale.ROOT).takeIf { it in allowedDomains }?.let(names::add)
            }
        } else {
            val root = JSONObject(trimmed)
            val nested = root.optJSONArray("types")
            if (nested != null) {
                for (index in 0 until nested.length()) {
                    nested.optString(index).lowercase(Locale.ROOT)
                        .takeIf { it in allowedDomains }?.let(names::add)
                }
            } else {
                val keys = root.keys()
                while (keys.hasNext()) {
                    keys.next().lowercase(Locale.ROOT).takeIf { it in allowedDomains }?.let(names::add)
                }
            }
        }
        return names
    }

    internal fun parseEntries(type: String, payload: String, endpoint: String): List<GenshinKnowledgeEntry> {
        val domain = allowedDomains[type] ?: return emptyList()
        val result = mutableListOf<GenshinKnowledgeEntry>()
        val trimmed = payload.trim()
        if (trimmed.startsWith("[")) {
            val array = JSONArray(trimmed)
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                result += toEntry(type, domain, index.toString(), item, endpoint)
            }
        } else {
            val root = JSONObject(trimmed)
            val dataArray = root.optJSONArray("data")
            if (dataArray != null) {
                for (index in 0 until dataArray.length()) {
                    val item = dataArray.optJSONObject(index) ?: continue
                    result += toEntry(type, domain, index.toString(), item, endpoint)
                }
            } else {
                val data = root.optJSONObject("data") ?: root
                val keys = data.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val item = data.optJSONObject(key) ?: continue
                    result += toEntry(type, domain, key, item, endpoint)
                }
            }
        }
        // An empty or unrecognized response is not a completed category sync.
        // Throwing here keeps the caller's hourly retry path active instead of
        // marking a malformed/partial reference catalog successful for 24 hours.
        require(result.isNotEmpty()) { "No usable entries returned for category: $type" }
        return result
    }

    private fun toEntry(
        type: String,
        domain: GenshinKnowledgeDomain,
        key: String,
        item: JSONObject,
        endpoint: String
    ): GenshinKnowledgeEntry {
        val title = firstText(item, "name", "Name", "title", "titleText")
            .ifBlank { key.replace('-', ' ').replace('_', ' ') }
            .take(180)
        val facts = metadataFields.mapNotNull { field ->
            val value = safeValue(item.opt(field)) ?: return@mapNotNull null
            "$field: $value"
        }.distinct().take(8)
        val summary = (listOf("Genshin Impact $type reference entry") + facts)
            .joinToString(" · ").take(1200)
        val slug = key.lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9_-]+"), "_").take(72).ifBlank { "entry" }
        val tags = (listOf(type, domain.name.lowercase(Locale.ROOT), slug) + facts)
            .map { it.lowercase(Locale.ROOT).take(64) }.distinct().take(16)
        return GenshinKnowledgeEntry(
            id = "reference_${type}_${slug}",
            domain = domain,
            title = title,
            summary = summary,
            tags = tags,
            sourceUrl = endpoint,
            sourceLabel = "genshin.dev community static-data API (unofficial)",
            confidence = 0.82
        )
    }

    private fun firstText(item: JSONObject, vararg keys: String): String =
        keys.firstNotNullOfOrNull { key ->
            item.optString(key).takeIf { it.isNotBlank() && it != "null" }
        }.orEmpty()

    private fun safeValue(value: Any?): String? = when (value) {
        null, JSONObject.NULL -> null
        is String -> value.takeIf { it.isNotBlank() && !it.startsWith("http") }?.take(120)
        is Number, is Boolean -> value.toString()
        is JSONObject -> firstText(value, "name", "value", "type", "description", "desc", "effect", "unlock")
            .takeIf { it.isNotBlank() }?.take(120)
        is JSONArray -> (0 until minOf(value.length(), 3))
            .mapNotNull { index -> safeValue(value.opt(index)) }
            .joinToString(", ").takeIf { it.isNotBlank() }?.take(120)
        else -> null
    }
}

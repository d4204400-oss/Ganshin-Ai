package com.amgai.aicore

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Thread-safe singleton engine registry & double-load guard.
 * Guarantees that:
 *  - The core AMGAI model is instantiated/loaded at most once in memory.
 *  - Optional external adapters (including any legacy Qwen3-VL component if enabled) can NEVER be loaded twice.
 *  - Memory budget (tuned for 12GB Android RAM) is tracked and idle engines can be unloaded cleanly.
 */
object ModelEngineRegistry {
    const val CORE_ENGINE_ID = "amgai-core-v1"
    const val OPTIONAL_QWEN3_VL_ID = "optional-qwen3-vl-adapter"

    enum class EngineState { UNLOADED, LOADING, READY, ERROR }

    data class EngineSlot(
        val engineId: String,
        val state: EngineState,
        val loadCount: Int,
        val duplicateAttemptsBlocked: Int,
        val estimatedRamMb: Int,
        val loadedAtMs: Long,
        val lastError: String?
    )

    private val lock = Any()
    private val states = ConcurrentHashMap<String, EngineState>()
    private val loadCounts = ConcurrentHashMap<String, AtomicInteger>()
    private val blockedDuplicates = ConcurrentHashMap<String, AtomicInteger>()
    private val ramEstimates = ConcurrentHashMap<String, Int>()
    private val loadedAt = ConcurrentHashMap<String, AtomicLong>()
    private val errors = ConcurrentHashMap<String, String?>()

    @Volatile
    private var coreNetwork: AmgaiNetwork? = null

    private val optionalInstances = ConcurrentHashMap<String, Any>()

    /**
     * Loads or returns the singleton core AMGAI network.
     * Blocks duplicate loads and increments duplicate-block diagnostics instead of allocating twice.
     */
    fun acquireCoreNetwork(
        estimatedRamMb: Int = 24,
        factory: () -> AmgaiNetwork
    ): AmgaiNetwork {
        require(estimatedRamMb >= 0) { "Estimated core RAM must be non-negative." }
        synchronized(lock) {
            coreNetwork?.let { existing ->
                blockedDuplicates.computeIfAbsent(CORE_ENGINE_ID) { AtomicInteger(0) }.incrementAndGet()
                return existing
            }
            states[CORE_ENGINE_ID] = EngineState.LOADING
            return try {
                val net = factory()
                coreNetwork = net
                loadCounts.computeIfAbsent(CORE_ENGINE_ID) { AtomicInteger(0) }.incrementAndGet()
                ramEstimates[CORE_ENGINE_ID] = estimatedRamMb
                loadedAt.computeIfAbsent(CORE_ENGINE_ID) { AtomicLong(0L) }.set(System.currentTimeMillis())
                errors.remove(CORE_ENGINE_ID)
                states[CORE_ENGINE_ID] = EngineState.READY
                net
            } catch (t: Throwable) {
                errors[CORE_ENGINE_ID] = t.message ?: t.javaClass.simpleName
                states[CORE_ENGINE_ID] = EngineState.ERROR
                throw t
            }
        }
    }

    fun getCoreNetworkIfLoaded(): AmgaiNetwork? = coreNetwork

    /**
     * Generic singleton guard for optional adapters (e.g., optional Qwen3-VL vision helper).
     * Never permits two live instances of the same engineId in memory simultaneously.
     */
    @Suppress("UNCHECKED_CAST")
    fun <T : Any> acquireOptionalEngine(
        engineId: String,
        estimatedRamMb: Int,
        maxBudgetMb: Int = 4096,
        factory: () -> T
    ): T {
        require(engineId.isNotBlank() && engineId != CORE_ENGINE_ID) {
            "Optional engine ID must be non-blank and must not replace the core engine."
        }
        require(estimatedRamMb >= 0) { "Estimated engine RAM must be non-negative." }
        require(maxBudgetMb > 0) { "Memory budget must be positive." }
        synchronized(lock) {
            optionalInstances[engineId]?.let { existing ->
                blockedDuplicates.computeIfAbsent(engineId) { AtomicInteger(0) }.incrementAndGet()
                return existing as T
            }
            val budgetRam = maxBudgetMb.toLong()
            // Stop accumulating once the budget is exceeded; this avoids unbounded sums
            // and keeps the comparison safe even if the registry contains many entries.
            val currentRam = ramEstimates.values.fold(0L) { total, estimate ->
                (total + estimate.toLong().coerceAtLeast(0L)).coerceAtMost(budgetRam + 1L)
            }
            val requestedRam = estimatedRamMb.toLong()
            val requestedExceedsBudget = requestedRam > budgetRam
            val combinedExceedsBudget =
                requestedExceedsBudget || currentRam > budgetRam - requestedRam
            if (combinedExceedsBudget) {
                val reportedTotal = currentRam + requestedRam
                val msg = "Memory budget exceeded for $engineId: ${reportedTotal}MB > ${maxBudgetMb}MB"
                errors[engineId] = msg
                states[engineId] = EngineState.ERROR
                throw IllegalStateException(msg)
            }
            states[engineId] = EngineState.LOADING
            return try {
                val instance = factory()
                optionalInstances[engineId] = instance
                loadCounts.computeIfAbsent(engineId) { AtomicInteger(0) }.incrementAndGet()
                ramEstimates[engineId] = estimatedRamMb
                loadedAt.computeIfAbsent(engineId) { AtomicLong(0L) }.set(System.currentTimeMillis())
                errors.remove(engineId)
                states[engineId] = EngineState.READY
                instance
            } catch (t: Throwable) {
                errors[engineId] = t.message ?: t.javaClass.simpleName
                states[engineId] = EngineState.ERROR
                throw t
            }
        }
    }

    fun unloadOptionalEngine(engineId: String): Boolean {
        synchronized(lock) {
            val removed = optionalInstances.remove(engineId) != null
            if (removed) {
                ramEstimates[engineId] = 0
                states[engineId] = EngineState.UNLOADED
                errors.remove(engineId)
            }
            return removed
        }
    }

    fun unloadCoreNetwork(): Boolean {
        synchronized(lock) {
            val had = coreNetwork != null
            coreNetwork = null
            ramEstimates[CORE_ENGINE_ID] = 0
            states[CORE_ENGINE_ID] = EngineState.UNLOADED
            errors.remove(CORE_ENGINE_ID)
            return had
        }
    }

    fun totalEstimatedRamMb(): Int =
        ramEstimates.values.sumOf { it.toLong().coerceAtLeast(0L) }.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    fun snapshot(): List<EngineSlot> {
        val ids = (states.keys + setOf(CORE_ENGINE_ID, OPTIONAL_QWEN3_VL_ID)).toSortedSet()
        return ids.map { id ->
            EngineSlot(
                engineId = id,
                state = states[id] ?: EngineState.UNLOADED,
                loadCount = loadCounts[id]?.get() ?: 0,
                duplicateAttemptsBlocked = blockedDuplicates[id]?.get() ?: 0,
                estimatedRamMb = ramEstimates[id] ?: 0,
                loadedAtMs = loadedAt[id]?.get() ?: 0L,
                lastError = errors[id]
            )
        }
    }
}

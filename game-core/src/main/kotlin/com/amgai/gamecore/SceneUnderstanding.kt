package com.amgai.gamecore

import com.amgai.aicore.ActionType
import com.amgai.aicore.AmgaiConfig
import com.amgai.aicore.NetworkObservation
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sqrt
import java.util.Locale

/**
 * Raw ARGB frame container decoupled from Android Bitmap so it runs everywhere (JVM + Android).
 */
class FrameBuffer(
    val width: Int,
    val height: Int,
    val pixelsArgb: IntArray
) {
    init {
        require(width > 0 && height > 0) { "Frame dimensions must be positive." }
        val expectedPixels = width.toLong() * height.toLong()
        require(expectedPixels <= Int.MAX_VALUE.toLong() && pixelsArgb.size.toLong() == expectedPixels) {
            "Frame pixel count ${pixelsArgb.size} does not match dimensions ${width}x${height}."
        }
    }
}

data class NormalizedBox(
    val x: Float,
    val y: Float,
    val w: Float,
    val h: Float,
    val label: String,
    val confidence: Float
) {
    val centerX: Float get() = x + w * 0.5f
    val centerY: Float get() = y + h * 0.5f
}

/**
 * Structured understanding extracted from a single game frame.
 */
data class RecognizedText(
    val text: String,
    val box: NormalizedBox,
    val confidence: Float = 1f
) {
    val semanticTag: String get() = HudTextInterpreter.classify(text)
}

/**
 * Conservative, language-agnostic-enough Latin HUD hint classifier.
 * It emits categories only; OCR text never directly selects actions or rewards.
 */
object HudTextInterpreter {
    private val percentPattern = Regex("""\b\d{1,3}\s*%""")
    private val numericPattern = Regex("""\b\d{1,4}(?:[.,]\d{1,2})?\b""")
    private val interactionWords = listOf(
        "interact", "open", "talk", "investigate", "claim", "teleport", "continue",
        "accept", "confirm", "select", "waypoint", "statue"
    )
    private val questWords = listOf(
        "quest", "objective", "commission", "navigate", "complete", "go to", "find", "unlock",
        "follow", "defeat", "slay", "investigate", "return to", "meet", "deliver", "retrieve",
        "collect", "gather", "harvest", "mine", "local specialty", "regional specialty"
    )
    private val combatWords = listOf("defeated", "immune", "level", "challenge", "boss", "hp")
    private val resourceWords = listOf(
        "collect", "gather", "harvest", "mine", "ore", "crystal", "crystal chunk",
        "local specialty", "regional specialty", "mushroom", "flower", "fruit", "wood",
        "common chest", "materials", "resources", "plants", "flora", "silk flower",
        "valberry", "cor lapis", "noctilucous jade", "scarab", "lotus", "regional products"
    )

    fun classify(rawText: String): String {
        val text = rawText.lowercase(Locale.ROOT).trim()
        if (text.isEmpty()) return "unknown"
        if (percentPattern.containsMatchIn(text)) return "numeric_percent"
        // Prefer the task meaning over incidental verbs such as "interact" or "open"
        // when a HUD line contains both an objective and its interaction instruction.
        if (resourceWords.any { text.contains(it) }) return "resource_objective"
        if (questWords.any { text.contains(it) }) return "quest_objective"
        if (interactionWords.any { text.contains(it) }) return "interaction_prompt"
        if (combatWords.any { text.contains(it) }) return "combat_status"
        if (numericPattern.containsMatchIn(text)) return "numeric_hud"
        return "unknown"
    }
}

data class HudTextEvent(val semanticTag: String, val transition: String)

/**
 * Tracks OCR hints across fresh recognition results. Raw text is retained only in this
 * short-lived in-memory tracker; callers persist coarse event categories only.
 */
class HudTextTracker(
    private val maxDistance: Float = 0.10f,
    private val maxMissedResults: Int = 2
) {
    private data class Track(
        val semanticTag: String,
        var normalizedText: String,
        var centerX: Float,
        var centerY: Float,
        var missed: Int = 0
    )

    private val tracks = mutableListOf<Track>()

    @Synchronized
    fun reset() {
        tracks.clear()
    }

    @Synchronized
    fun update(lines: List<RecognizedText>): List<HudTextEvent> {
        tracks.forEach { it.missed++ }
        val events = mutableListOf<HudTextEvent>()
        val candidates = lines.asSequence()
            .filter { it.confidence >= 0.45f && it.semanticTag != "unknown" }
            .distinctBy { listOf(it.semanticTag, it.text.trim().lowercase(Locale.ROOT), it.box.centerX, it.box.centerY) }
            .toList()
        val unmatched = tracks.toMutableList()

        for (line in candidates) {
            val tag = line.semanticTag
            val text = line.text.trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")
            val match = unmatched
                .filter { it.semanticTag == tag }
                .map { track ->
                    track to kotlin.math.hypot(
                        (track.centerX - line.box.centerX).toDouble(),
                        (track.centerY - line.box.centerY).toDouble()
                    ).toFloat()
                }
                .filter { it.second <= maxDistance }
                .minByOrNull { it.second }
                ?.first

            if (match == null) {
                tracks.add(Track(tag, text, line.box.centerX, line.box.centerY))
                events.add(HudTextEvent(tag, "appeared"))
            } else {
                unmatched.remove(match)
                if (match.normalizedText != text) {
                    match.normalizedText = text
                    events.add(HudTextEvent(tag, "changed"))
                }
                match.centerX = line.box.centerX
                match.centerY = line.box.centerY
                match.missed = 0
            }
        }
        tracks.removeAll { it.missed > maxMissedResults }
        return events.distinctBy { it.semanticTag to it.transition }
    }
}

data class EntityTrack(
    val id: Long,
    val box: NormalizedBox,
    val ageFrames: Int,
    val missedFrames: Int,
    val motionEvidence: Int = 0
)

data class SceneTemporalEvent(
    val trackId: Long,
    val label: String,
    val transition: String,
    val box: NormalizedBox,
    val confidence: Float
)

data class EntityTrackUpdate(
    val tracks: List<EntityTrack>,
    val events: List<SceneTemporalEvent>,
    val cameraMotionLikely: Boolean = false
)

data class SceneAnalysis(
    val observation: NetworkObservation,
    val motionEnergy: Float,
    val edgeDensity: Float,
    val brightness: Float,
    val detectedControls: List<NormalizedBox>,
    val detectedEntities: List<NormalizedBox>,
    val estimatedHealthBarRatio: Float,
    val uiOverlayRatio: Float,
    val frameChanged: Boolean,
    val frontObstacleDensity: Float = 0f,
    val recognizedText: List<RecognizedText> = emptyList(),
    val trackedEntities: List<EntityTrack> = emptyList(),
    val temporalEvents: List<SceneTemporalEvent> = emptyList(),
    val healthBarBox: NormalizedBox? = null,
    val healthBarConfidence: Float = 0f,
    val cameraMotionLikely: Boolean = false
)

/**
 * Learned virtual control mapping binding core actions to normalized screen coordinates.
 */
data class ControlBinding(
    val action: ActionType,
    val normX: Float,
    val normY: Float,
    val swipeDx: Float = 0f,
    val swipeDy: Float = 0f,
    val holdMs: Long = 120L,
    val observedEffectScore: Float = 0f,
    val trials: Int = 0
)

/**
 * Session-local object tracker: adjacent grid detections are merged, then matched by label
 * and normalized position. Tracks expire after a small number of missed frames.
 */
class SceneEntityTracker(
    private val maxDistance: Float = 0.14f,
    private val maxMissedFrames: Int = 3
) {
    private data class MutableTrack(
        val id: Long,
        var box: NormalizedBox,
        val detectionLabel: String = box.label,
        var ageFrames: Int = 1,
        var missedFrames: Int = 0,
        var motionEvidence: Int = 0,
        var appearancePending: Boolean = false
    )

    private val tracks = linkedMapOf<Long, MutableTrack>()
    private var nextId = 1L

    @Synchronized
    fun reset() {
        tracks.clear()
        nextId = 1L
    }

    @Synchronized
    fun update(detections: List<NormalizedBox>): List<EntityTrack> =
        updateWithEvents(detections).tracks

    @Synchronized
    fun updateWithEvents(
        detections: List<NormalizedBox>,
        sceneMotionEnergy: Float = 0f
    ): EntityTrackUpdate {
        val regions = mergeAdjacent(detections)
        // A coherent displacement shared by several tracked landmarks is a
        // stronger camera-pan cue than raw frame-difference energy alone. This
        // catches smooth pans that alter little pixel energy but move the whole scene.
        val cameraMotionLikely =
            (sceneMotionEnergy.isFinite() && sceneMotionEnergy >= 0.045f) ||
                hasCoherentGlobalShift(regions)
        tracks.values.forEach { it.missedFrames++ }
        val expired = tracks.values.filter { it.missedFrames > maxMissedFrames }
        val events = mutableListOf<SceneTemporalEvent>()
        expired.forEach { track ->
            // During a global camera shift, an entity leaving the sampled view is
            // not reliable evidence that it disappeared from the world.
            if (!cameraMotionLikely) {
                events.add(SceneTemporalEvent(
                    track.id, track.box.label, "disappeared", track.box,
                    track.box.confidence.coerceIn(0f, 1f)
                ))
            }
            tracks.remove(track.id)
        }

        val unmatched = tracks.values.toMutableList()
        for (region in regions.sortedByDescending { it.confidence }) {
            val candidate = unmatched
                .asSequence()
                .filter { it.detectionLabel == region.label }
                .map { track ->
                    track to kotlin.math.hypot(
                        (track.box.centerX - region.centerX).toDouble(),
                        (track.box.centerY - region.centerY).toDouble()
                    ).toFloat()
                }
                .filter { it.second <= maxDistance }
                .minByOrNull { it.second }
                ?.first

            if (candidate == null) {
                val id = nextId++
                tracks[id] = MutableTrack(
                    id = id,
                    box = region,
                    appearancePending = cameraMotionLikely
                )
                // A newly visible detection during a camera pan may be an old
                // landmark entering the viewport. Defer novelty credit until a
                // stable frame confirms that the candidate remains independently visible.
                if (!cameraMotionLikely) {
                    events.add(SceneTemporalEvent(id, region.label, "appeared", region, region.confidence))
                }
            } else {
                val previousBox = candidate.box
                val displacement = kotlin.math.hypot(
                    (previousBox.centerX - region.centerX).toDouble(),
                    (previousBox.centerY - region.centerY).toDouble()
                ).toFloat()
                // Motion is accumulated across consecutive observations and slowly
                // decays when the region is stable. This helps distinguish moving actors
                // from stationary blue effects without treating one camera shift as proof.
                if (displacement >= 0.025f && !cameraMotionLikely) {
                    candidate.motionEvidence = (candidate.motionEvidence + 1).coerceAtMost(8)
                } else if (!cameraMotionLikely) {
                    candidate.motionEvidence = (candidate.motionEvidence - 1).coerceAtLeast(0)
                }
                val semanticRegion = if (
                    candidate.detectionLabel == "blue_actor_candidate" &&
                    (candidate.motionEvidence >= 3 ||
                        (candidate.motionEvidence >= 2 && displacement >= 0.045f))
                ) {
                    // Repeated screen-space motion can be caused by camera panning.
                    // Keep this as a moving-actor hypothesis; color + motion alone
                    // is not enough to assert hostility or authorize combat targeting.
                    region.copy(
                        label = "moving_actor_candidate",
                        confidence = region.confidence.coerceAtMost(0.52f)
                    )
                } else region
                candidate.box = semanticRegion
                candidate.ageFrames++
                candidate.missedFrames = 0
                unmatched.remove(candidate)
                if (candidate.appearancePending && !cameraMotionLikely) {
                    events.add(SceneTemporalEvent(
                        candidate.id, semanticRegion.label, "appeared",
                        semanticRegion, semanticRegion.confidence
                    ))
                    candidate.appearancePending = false
                }
                if (candidate.ageFrames >= 2 && displacement >= 0.035f && !cameraMotionLikely) {
                    events.add(SceneTemporalEvent(
                        candidate.id, semanticRegion.label, "moved", semanticRegion, semanticRegion.confidence
                    ))
                }
            }
        }

        // Keep the tracker bounded even if a scene produces many transient detections.
        while (tracks.size > 96) {
            val oldest = tracks.values.minByOrNull { it.ageFrames } ?: break
            tracks.remove(oldest.id)
        }
        val active = tracks.values
            .filter { it.missedFrames == 0 }
            .map {
                EntityTrack(
                    id = it.id,
                    box = it.box,
                    ageFrames = it.ageFrames,
                    missedFrames = it.missedFrames,
                    motionEvidence = it.motionEvidence
                )
            }
        return EntityTrackUpdate(active, events, cameraMotionLikely)
    }

    /**
     * Detects shared screen-space translation across independently tracked regions.
     * The estimate is deliberately conservative: at least three matched landmarks
     * must agree, so one moving actor cannot masquerade as camera motion.
     */
    private fun hasCoherentGlobalShift(regions: List<NormalizedBox>): Boolean {
        if (tracks.size < 3 || regions.size < 3) return false
        val unmatchedRegions = regions.toMutableList()
        val shifts = mutableListOf<Pair<Float, Float>>()
        for (track in tracks.values) {
            val match = unmatchedRegions
                .asSequence()
                .filter { it.label == track.detectionLabel }
                .map { region ->
                    region to kotlin.math.hypot(
                        (track.box.centerX - region.centerX).toDouble(),
                        (track.box.centerY - region.centerY).toDouble()
                    ).toFloat()
                }
                .filter { it.second <= maxDistance }
                .minByOrNull { it.second }
                ?: continue
            unmatchedRegions.remove(match.first)
            shifts.add(
                match.first.centerX - track.box.centerX to
                    match.first.centerY - track.box.centerY
            )
        }
        if (shifts.size < 3) return false
        val medianX = shifts.map { it.first }.sorted()[shifts.size / 2]
        val medianY = shifts.map { it.second }.sorted()[shifts.size / 2]
        val globalMagnitude = kotlin.math.hypot(medianX.toDouble(), medianY.toDouble()).toFloat()
        if (globalMagnitude < 0.025f) return false
        val agreeing = shifts.count { (dx, dy) ->
            kotlin.math.hypot((dx - medianX).toDouble(), (dy - medianY).toDouble()) <= 0.018f
        }
        val requiredAgreement = maxOf(3, (shifts.size * 0.65f).toInt())
        return agreeing >= requiredAgreement
    }

    private fun mergeAdjacent(input: List<NormalizedBox>): List<NormalizedBox> {
        if (input.isEmpty()) return emptyList()
        val visited = BooleanArray(input.size)
        val output = ArrayList<NormalizedBox>()
        for (start in input.indices) {
            if (visited[start]) continue
            visited[start] = true
            val queue = ArrayDeque<Int>()
            queue.add(start)
            val component = ArrayList<NormalizedBox>()
            while (queue.isNotEmpty()) {
                val current = input[queue.removeFirst()]
                component.add(current)
                for (index in input.indices) {
                    if (visited[index]) continue
                    val other = input[index]
                    if (current.label != other.label) continue
                    val xLimit = maxOf(current.w, other.w) * 1.6f
                    val yLimit = maxOf(current.h, other.h) * 1.6f
                    if (kotlin.math.abs(current.centerX - other.centerX) <= xLimit &&
                        kotlin.math.abs(current.centerY - other.centerY) <= yLimit
                    ) {
                        visited[index] = true
                        queue.add(index)
                    }
                }
            }
            output.add(
                NormalizedBox(
                    x = component.minOf { it.x },
                    y = component.minOf { it.y },
                    w = (component.maxOf { it.x + it.w } - component.minOf { it.x }).coerceIn(0f, 1f),
                    h = (component.maxOf { it.y + it.h } - component.minOf { it.y }).coerceIn(0f, 1f),
                    label = component.first().label,
                    // Color alone is weak semantic evidence. Require a spatially
                    // supported region before assigning stronger confidence, and keep
                    // color-derived labels below the threshold used for reward-critical signals.
                    confidence = (
                        component.map { it.confidence }.average().toFloat() *
                            (component.size / 4f).coerceIn(0.35f, 1f)
                        ).coerceIn(0f, 0.62f)
                )
            )
        }
        return output
    }
}

/**
 * Visual Scene Analyzer transforming raw game frames into the 6-channel AMGAI tensor:
 *  - Ch 0: Red normalized [0,1]
 *  - Ch 1: Green normalized [0,1]
 *  - Ch 2: Blue normalized [0,1]
 *  - Ch 3: Spatial edge / obstacle contrast
 *  - Ch 4: Temporal motion diff vs previous frame
 *  - Ch 5: Salience (color saturation + UI button highlight)
 */
class SceneAnalyzer(
    private val config: AmgaiConfig = AmgaiConfig()
) {
    private var prevLumaGrid: FloatArray? = null
    private val entityTracker = SceneEntityTracker()
    private var healthBarMaxWidthPx = 0f
    private var smoothedHealthRatio = 1f
    private var lastHealthBarColor: String? = null
    private var lastHealthBarCenterX = Float.NaN
    private var lastHealthBarCenterY = Float.NaN
    private var healthBarStableFrames = 0

    /**
     * Builds a spatial 64-bit signature from the stable RGB scene plane.
     * The previous implementation sampled the first half of the flattened tensor,
     * unintentionally mixing RGB channels and edge values. This version samples
     * luminance on a 9x8 spatial lattice and compares horizontal neighbors.
     * Temporal motion and salience channels are deliberately excluded.
     */
    internal fun visualStateSignature(visualGrid: FloatArray): Long {
        val width = config.gridW
        val height = config.gridH
        val plane = width * height
        if (width <= 0 || height <= 0 || plane <= 0 || visualGrid.size < plane * 3) return 0L
        fun luminanceAt(x: Int, y: Int): Float {
            val index = y.coerceIn(0, height - 1) * width + x.coerceIn(0, width - 1)
            val red = visualGrid.getOrElse(index) { 0f }.takeIf { it.isFinite() } ?: 0f
            val green = visualGrid.getOrElse(plane + index) { 0f }.takeIf { it.isFinite() } ?: 0f
            val blue = visualGrid.getOrElse(2 * plane + index) { 0f }.takeIf { it.isFinite() } ?: 0f
            return 0.2126f * red + 0.7152f * green + 0.0722f * blue
        }
        val samples = Array(8) { row ->
            FloatArray(9) { column ->
                val x = if (width <= 1) 0 else (column.toLong() * (width - 1) / 8L).toInt()
                val y = if (height <= 1) 0 else (row.toLong() * (height - 1) / 7L).toInt()
                luminanceAt(x, y)
            }
        }
        var signature = 0L
        var bit = 0
        for (row in 0 until 8) {
            for (column in 0 until 8) {
                if (samples[row][column] >= samples[row][column + 1]) {
                    signature = signature or (1L shl bit)
                }
                bit++
            }
        }
        return signature
    }

    fun reset() {
        prevLumaGrid = null
        entityTracker.reset()
        healthBarMaxWidthPx = 0f
        smoothedHealthRatio = 1f
        lastHealthBarColor = null
        lastHealthBarCenterX = Float.NaN
        lastHealthBarCenterY = Float.NaN
        healthBarStableFrames = 0
    }

    fun analyze(
        frame: FrameBuffer,
        telemetry: FloatArray = FloatArray(config.telemetryDim)
    ): SceneAnalysis {
        val gh = config.gridH
        val gw = config.gridW
        val plane = gh * gw
        val grid = FloatArray(config.gridChannels * plane)
        val lumaGrid = FloatArray(plane)

        var totalBright = 0.0
        var totalSalience = 0.0
        var uiEdgeCells = 0

        for (gy in 0 until gh) {
            val yStart = (gy * frame.height) / gh
            val yEnd = (((gy + 1) * frame.height) / gh).coerceAtLeast(yStart + 1)
            for (gx in 0 until gw) {
                val xStart = (gx * frame.width) / gw
                val xEnd = (((gx + 1) * frame.width) / gw).coerceAtLeast(xStart + 1)
                var rSum = 0.0
                var gSum = 0.0
                var bSum = 0.0
                var count = 0
                for (y in yStart until yEnd) {
                    val row = y * frame.width
                    for (x in xStart until xEnd) {
                        val c = frame.pixelsArgb[row + x]
                        rSum += ((c ushr 16) and 0xFF) / 255.0
                        gSum += ((c ushr 8) and 0xFF) / 255.0
                        bSum += (c and 0xFF) / 255.0
                        count++
                    }
                }
                val r = (rSum / count).toFloat()
                val g = (gSum / count).toFloat()
                val b = (bSum / count).toFloat()
                val luma = 0.299f * r + 0.587f * g + 0.114f * b
                val maxC = maxOf(r, g, b)
                val minC = minOf(r, g, b)
                val sat = if (maxC > 1e-4f) (maxC - minC) / maxC else 0f

                val idx = gy * gw + gx
                grid[idx] = r
                grid[plane + idx] = g
                grid[2 * plane + idx] = b
                lumaGrid[idx] = luma
                grid[5 * plane + idx] = sat
                totalBright += luma
                totalSalience += sat
            }
        }

        // Spatial edges + motion diff + HUD/entity detection
        var edgeSum = 0.0
        var motionSum = 0.0
        val prev = prevLumaGrid
        val detectedEntities = mutableListOf<NormalizedBox>()
        val detectedControls = mutableListOf<NormalizedBox>()

        for (gy in 0 until gh) {
            for (gx in 0 until gw) {
                val idx = gy * gw + gx
                val left = lumaGrid[gy * gw + (gx - 1).coerceAtLeast(0)]
                val right = lumaGrid[gy * gw + (gx + 1).coerceAtMost(gw - 1)]
                val up = lumaGrid[(gy - 1).coerceAtLeast(0) * gw + gx]
                val down = lumaGrid[(gy + 1).coerceAtMost(gh - 1) * gw + gx]
                val edge = hypot((right - left).toDouble(), (down - up).toDouble()).toFloat().coerceIn(0f, 1f)
                grid[3 * plane + idx] = edge
                edgeSum += edge

                val motion = if (prev != null) abs(lumaGrid[idx] - prev[idx]).coerceIn(0f, 1f) else 0f
                grid[4 * plane + idx] = motion
                motionSum += motion

                val r = grid[idx]
                val g = grid[plane + idx]
                val b = grid[2 * plane + idx]
                val sat = grid[5 * plane + idx]

                // Detect bottom corner high-contrast circular/UI control regions
                val inControlZone = (gy >= gh - 3) && (gx <= 2 || gx >= gw - 3)
                if (inControlZone && edge > 0.18f) {
                    uiEdgeCells++
                    detectedControls.add(
                        NormalizedBox(
                            x = gx.toFloat() / gw,
                            y = gy.toFloat() / gh,
                            w = 1f / gw,
                            h = 1f / gh,
                            label = if (gx <= 2) "joystick_or_move" else "action_button",
                            confidence = (edge * 0.7f + sat * 0.3f).coerceIn(0f, 1f)
                        )
                    )
                }

                // Detect salient red/crimson hostile actors vs bright gold/cyan interactive collectibles
                if (!inControlZone && sat > 0.45f) {
                    val label = when {
                        r > 0.65f && g < 0.35f && b < 0.35f -> "enemy_or_hazard"
                        r > 0.7f && g > 0.6f && b < 0.3f -> "chest_or_reward"
                        // Bright teal-green clusters can be harvestable world objects.
                        // Keep this a low-confidence proposal; temporal tracking and
                        // spatial support must still confirm it before collection guidance.
                        g > 0.6f && b > 0.35f && r < 0.35f -> "resource_candidate"
                        g > 0.6f && r < 0.35f -> "player_or_safe"
                        b > 0.6f && r < 0.35f && g < 0.55f -> "blue_actor_candidate"
                        b > 0.6f && r < 0.35f -> "energy_or_portal"
                        else -> "salient_object"
                    }
                    detectedEntities.add(
                        NormalizedBox(
                            x = gx.toFloat() / gw,
                            y = gy.toFloat() / gh,
                            w = 1f / gw,
                            h = 1f / gh,
                            label = label,
                            // Saturation is only a weak proposal cue, never a semantic
                            // object probability. Keep single-cell detections conservative;
                            // multi-cell support is incorporated by mergeAdjacent().
                            confidence = (sat * 0.58f).coerceIn(0f, 0.58f)
                        )
                    )
                }
            }
        }

        // Search the upper HUD region for horizontal health-colored runs instead of
        // assuming one fixed pixel coordinate. The longest plausible run wins; this is
        // a visual estimate, not semantic proof that the bar belongs to the player.
        data class BarCandidate(
            val y: Int,
            val xStart: Int,
            val xEnd: Int,
            val color: String,
            val score: Int
        )
        var bestBar: BarCandidate? = null
        val scanYStep = (frame.height / 180).coerceAtLeast(1)
        val scanXStep = (frame.width / 480).coerceAtLeast(1)
        val searchYEnd = (frame.height * 0.38f).toInt().coerceAtLeast(1)
        val searchXEnd = (frame.width * 0.82f).toInt().coerceAtLeast(1)
        for (y in (frame.height * 0.015f).toInt() until searchYEnd step scanYStep) {
            var runStart = -1
            var runColor = ""
            var runCount = 0
            for (x in 0 until searchXEnd step scanXStep) {
                val c = frame.pixelsArgb[y * frame.width + x]
                val red = (c ushr 16) and 0xFF
                val green = (c ushr 8) and 0xFF
                val blue = c and 0xFF
                val kind = when {
                    green > 145 && green > red * 1.18 && green > blue * 1.08 -> "green"
                    red > 165 && red > green * 1.45 && red > blue * 1.35 -> "red"
                    else -> ""
                }
                if (kind.isNotEmpty() && (runColor.isEmpty() || kind == runColor)) {
                    if (runStart < 0) runStart = x
                    runColor = kind
                    runCount++
                } else {
                    if (runCount >= 5 && (bestBar == null || runCount > bestBar!!.score)) {
                        bestBar = BarCandidate(y, runStart, x - scanXStep, runColor, runCount)
                    }
                    runStart = if (kind.isNotEmpty()) x else -1
                    runColor = kind
                    runCount = if (kind.isNotEmpty()) 1 else 0
                }
            }
            if (runCount >= 5 && (bestBar == null || runCount > bestBar!!.score)) {
                bestBar = BarCandidate(y, runStart, searchXEnd - 1, runColor, runCount)
            }
        }
        val healthCandidate = bestBar
        val candidateWidthPx = healthCandidate?.let {
            (it.xEnd - it.xStart + scanXStep).toFloat().coerceAtLeast(1f)
        }
        if (healthCandidate != null && candidateWidthPx != null) {
            val centerX = ((healthCandidate.xStart + healthCandidate.xEnd) * 0.5f) / frame.width
            val centerY = healthCandidate.y.toFloat() / frame.height
            val sameColor = lastHealthBarColor == healthCandidate.color
            val sameLocation = lastHealthBarCenterX.isFinite() &&
                hypot(
                    (centerX - lastHealthBarCenterX).toDouble(),
                    (centerY - lastHealthBarCenterY).toDouble()
                ) <= 0.08
            val sameTrack = sameColor && sameLocation
            if (!sameTrack) {
                // A different colored run elsewhere on the HUD is a new candidate,
                // not evidence that the current player's health changed.
                healthBarMaxWidthPx = candidateWidthPx
                healthBarStableFrames = 1
            } else {
                healthBarStableFrames++
                healthBarMaxWidthPx = maxOf(healthBarMaxWidthPx, candidateWidthPx)
            }
            lastHealthBarColor = healthCandidate.color
            lastHealthBarCenterX = centerX
            lastHealthBarCenterY = centerY
            val measuredRatio = (candidateWidthPx / healthBarMaxWidthPx.coerceAtLeast(1f))
                .coerceIn(0.05f, 1f)
            val alpha = if (healthBarStableFrames < 3) 0.18f else 0.35f
            smoothedHealthRatio += (measuredRatio - smoothedHealthRatio) * alpha
        }
        val hpRatio = smoothedHealthRatio.coerceIn(0.05f, 1f)
        val healthBox = healthCandidate?.let { candidate ->
            NormalizedBox(
                x = candidate.xStart.toFloat() / frame.width,
                y = candidate.y.toFloat() / frame.height,
                w = ((candidate.xEnd - candidate.xStart + 1).toFloat() / frame.width).coerceIn(0f, 1f),
                h = (scanYStep.toFloat() / frame.height).coerceIn(0.001f, 0.05f),
                label = "possible_health_bar",
                confidence = ((candidate.score / 18f) *
                    (if (healthBarStableFrames >= 3) 1f else 0.65f))
                    .coerceIn(0.1f, 0.85f)
            )
        }

        // Estimate central forward obstacle/wall edge density for climb-assist
        var frontEdgeSum = 0.0
        var frontCells = 0
        val yMin = (gh * 0.25f).toInt()
        val yMax = (gh * 0.75f).toInt().coerceAtLeast(yMin + 1)
        val xMin = (gw * 0.33f).toInt()
        val xMax = (gw * 0.67f).toInt().coerceAtLeast(xMin + 1)
        for (gy in yMin until yMax) {
            for (gx in xMin until xMax) {
                frontEdgeSum += grid[3 * plane + gy * gw + gx]
                frontCells++
            }
        }
        val frontObstacleDensity = if (frontCells > 0) (frontEdgeSum / frontCells).toFloat().coerceIn(0f, 1f) else 0f

        prevLumaGrid = lumaGrid
        val avgMotion = (motionSum / plane).toFloat()
        val avgEdge = (edgeSum / plane).toFloat()
        val avgBright = (totalBright / plane).toFloat()
        val uiRatio = (uiEdgeCells.toFloat() / (plane * 0.25f)).coerceIn(0f, 1f)

        val paddedTelemetry = FloatArray(config.telemetryDim)
        for (i in 0 until minOf(telemetry.size, config.telemetryDim)) {
            // One malformed environment telemetry value must not poison the full
            // observation tensor or abort the real-time controller's forward pass.
            paddedTelemetry[i] = telemetry[i].takeIf { it.isFinite() } ?: 0f
        }

        val entityUpdate = entityTracker.updateWithEvents(detectedEntities, avgMotion)
        return SceneAnalysis(
            observation = NetworkObservation(grid, paddedTelemetry),
            motionEnergy = avgMotion,
            edgeDensity = avgEdge,
            brightness = avgBright,
            detectedControls = detectedControls,
            detectedEntities = detectedEntities,
            estimatedHealthBarRatio = hpRatio,
            uiOverlayRatio = uiRatio,
            frameChanged = avgMotion > 0.015f,
            frontObstacleDensity = frontObstacleDensity,
            trackedEntities = entityUpdate.tracks,
            temporalEvents = entityUpdate.events,
            healthBarBox = healthBox,
            healthBarConfidence = healthBox?.confidence ?: 0f,
            cameraMotionLikely = entityUpdate.cameraMotionLikely
        )
    }

    /**
     * Measures how much the visual scene changed between two observations after an action executed.
     */
    fun measureActionEffect(before: NetworkObservation, after: NetworkObservation): Float {
        val width = config.gridW
        val height = config.gridH
        val plane = width * height
        val channels = config.gridChannels
        val len = minOf(before.visualGrid.size, after.visualGrid.size)
        if (width <= 0 || height <= 0 || plane <= 0 || len < plane * minOf(3, channels)) {
            return 0f
        }

        // Estimate world-scene response from RGB features only. HUD text/bars and the
        // bottom-corner virtual controls are excluded so their animations do not make
        // an otherwise stationary movement action look productive.
        var squaredDifference = 0.0
        var sampleWeight = 0.0
        val firstWorldRow = (height * 0.12f).toInt().coerceIn(1, height - 1)
        val lastWorldRow = (height * 0.90f).toInt().coerceIn(firstWorldRow + 1, height)
        val cornerWidth = (width * 0.22f).toInt().coerceAtLeast(1)
        for (y in firstWorldRow until lastWorldRow) {
            for (x in 0 until width) {
                val inBottomControlCorner = y >= height * 0.72f &&
                    (x < cornerWidth || x >= width - cornerWidth)
                if (inBottomControlCorner) continue
                val cell = y * width + x
                for (channel in 0 until 3) {
                    val index = channel * plane + cell
                    if (index >= len) continue
                    val delta = (after.visualGrid[index] - before.visualGrid[index]).toDouble()
                    squaredDifference += delta * delta
                    sampleWeight += 1.0
                }
            }
        }
        if (sampleWeight <= 0.0) return 0f
        return sqrt(squaredDifference / sampleWeight).toFloat().takeIf { it.isFinite() } ?: 0f
    }
}

/**
 * Tracks which virtual controls actually produce measurable screen/state changes per game.
 */
class ControlEffectTracker(initialBindings: Map<ActionType, ControlBinding> = emptyMap()) {
    private val bindings = initialBindings.toMutableMap()

    @Synchronized
    fun getBinding(action: ActionType): ControlBinding? = bindings[action]

    @Synchronized
    fun allBindings(): Map<ActionType, ControlBinding> = bindings.toMap()

    @Synchronized
    fun recordOutcome(action: ActionType, effectMagnitude: Float, stateChanged: Boolean) {
        if (!effectMagnitude.isFinite()) return
        val safeMag = effectMagnitude.coerceAtLeast(0f)
        val current = bindings[action] ?: ControlBinding(action, 0.5f, 0.5f)
        val signal = if (stateChanged) safeMag.coerceAtLeast(0.05f) else safeMag
        // Persisted counters may be malformed, and a long-running session must not
        // wrap Int.MAX_VALUE back to a negative trial count.
        val previousTrials = current.trials.coerceAtLeast(0)
        val nextTrials = if (previousTrials == Int.MAX_VALUE) Int.MAX_VALUE else previousTrials + 1
        val previousScore = current.observedEffectScore.takeIf { it.isFinite() }?.coerceAtLeast(0f) ?: 0f
        // Incremental-mean form avoids multiplying a Float score by a large Int counter.
        val newScore = previousScore + (signal - previousScore) / nextTrials.toFloat()
        bindings[action] = current.copy(observedEffectScore = newScore, trials = nextTrials)
    }

    @Synchronized
    fun overallResponsiveness(): Float {
        // Ignore malformed persisted scores rather than allowing NaN to poison the HUD/status.
        val testedScores = bindings.values
            .filter { it.trials > 0 && it.observedEffectScore.isFinite() }
            .map { it.observedEffectScore.coerceAtLeast(0f) }
        if (testedScores.isEmpty()) return 1f
        return (testedScores.average() * 4.0).toFloat().coerceIn(0f, 1f)
    }

    @Synchronized
    fun adaptUnresponsiveControl(action: ActionType, candidateX: Float, candidateY: Float) {
        if (!candidateX.isFinite() || !candidateY.isFinite()) return
        val prev = bindings[action] ?: ControlBinding(action, candidateX, candidateY)
        // Reset trials & score so the newly remapped coordinate gets a fair evaluation window
        bindings[action] = prev.copy(
            normX = candidateX.coerceIn(0.05f, 0.95f),
            normY = candidateY.coerceIn(0.05f, 0.95f),
            observedEffectScore = 0f,
            trials = 0
        )
    }
}

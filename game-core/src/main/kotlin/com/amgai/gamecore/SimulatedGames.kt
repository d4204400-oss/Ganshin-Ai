package com.amgai.gamecore

import com.amgai.aicore.ActionType
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/**
 * Editable parameter profile for owned/sandbox games ONLY.
 */
data class GameModConfig(
    val gameId: String,
    val startingGems: Int = 100,
    val startingGold: Int = 250,
    val maxHealth: Float = 100f,
    val attackDamage: Float = 20f,
    val moveSpeedMultiplier: Float = 1.0f,
    val infiniteResources: Boolean = false,
    val infiniteHealth: Boolean = false,
    val rewardMultiplier: Float = 1.0f
)

data class StepOutcome(
    val frame: FrameBuffer,
    val telemetry: FloatArray,
    val reward: Float,
    val done: Boolean,
    val info: EnvironmentMetrics
)

data class EnvironmentMetrics(
    val gameId: String,
    val step: Int,
    val health: Float,
    val maxHealth: Float,
    val stamina: Float,
    val gems: Int,
    val gold: Int,
    val enemiesDefeated: Int,
    val itemsCollected: Int,
    val puzzlesSolved: Int,
    val explorationCoverage: Float,
    val stuckEvents: Int,
    val damageTaken: Float,
    val statusNote: String
)

/**
 * Common environment contract allowing the custom AI to train and play multiple distinct games.
 */
interface GameEnvironment {
    val gameId: String
    val genre: GameGenre
    val width: Int
    val height: Int
    fun applyModConfig(config: GameModConfig)
    fun currentModConfig(): GameModConfig
    fun reset(seed: Long): StepOutcome
    fun step(action: ActionType, continuous: FloatArray = FloatArray(4)): StepOutcome
    fun currentMetrics(): EnvironmentMetrics
    fun discoveredCells(): List<Pair<Int, Int>>
}

private fun rgb(r: Int, g: Int, b: Int): Int =
    (0xFF shl 24) or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)

private fun drawRect(buf: IntArray, w: Int, h: Int, x0: Int, y0: Int, rw: Int, rh: Int, color: Int) {
    val xs = x0.coerceIn(0, w)
    val ys = y0.coerceIn(0, h)
    val xe = (x0 + rw).coerceIn(0, w)
    val ye = (y0 + rh).coerceIn(0, h)
    for (y in ys until ye) {
        val row = y * w
        for (x in xs until xe) buf[row + x] = color
    }
}

private fun drawCircle(buf: IntArray, w: Int, h: Int, cx: Int, cy: Int, rad: Int, color: Int) {
    val r2 = rad * rad
    val ys = (cy - rad).coerceIn(0, h - 1)
    val ye = (cy + rad).coerceIn(0, h - 1)
    val xs = (cx - rad).coerceIn(0, w - 1)
    val xe = (cx + rad).coerceIn(0, w - 1)
    for (y in ys..ye) {
        val dy = y - cy
        val row = y * w
        for (x in xs..xe) {
            val dx = x - cx
            if (dx * dx + dy * dy <= r2) buf[row + x] = color
        }
    }
}

/**
 * 1) Open-World Action RPG Simulator (inspired by exploration/combat/climbing/puzzle worlds).
 * Supports free exploration with NO hardcoded task list, cliffs for jumping/climbing,
 * camera yaw, enemies, treasure chests, pressure-plate puzzle, healing shrines, and stamina.
 */
class OpenWorldArenaSim(
    override val width: Int = 96,
    override val height: Int = 64,
    private val maxSteps: Int = 180
) : GameEnvironment {
    override val gameId = "sandbox_open_world"
    override val genre = GameGenre.OPEN_WORLD_ARPG

    private val mapSize = 12
    private var modConfig = GameModConfig(gameId)
    private var rng = Random(42L)

    // Terrain: 0=grass, 1=rock wall, 2=climbable cliff, 3=puzzle plate, 4=locked shrine chest
    private val terrain = Array(mapSize) { IntArray(mapSize) }
    private val visited = Array(mapSize) { BooleanArray(mapSize) }

    private data class Entity(var x: Float, var y: Float, var hp: Float, var alive: Boolean = true)
    private val enemies = mutableListOf<Entity>()
    private val chests = mutableListOf<Pair<Float, Float>>()
    private val heals = mutableListOf<Pair<Float, Float>>()

    private var px = 1.5f
    private var py = 1.5f
    private var yaw = 0f
    private var hp = 100f
    private var stamina = 100f
    private var climbing = false
    private var gems = 100
    private var gold = 250
    private var enemiesDefeated = 0
    private var itemsCollected = 0
    private var puzzlesSolved = 0
    private var stuckEvents = 0
    private var damageTaken = 0f
    private var stepCount = 0
    private var plateActivated = false
    private var statusNote = "جاهز للاستكشاف"

    override fun applyModConfig(config: GameModConfig) {
        modConfig = config
        if (hp > config.maxHealth) hp = config.maxHealth
    }

    override fun currentModConfig(): GameModConfig = modConfig

    override fun reset(seed: Long): StepOutcome {
        rng = Random(seed)
        stepCount = 0
        enemiesDefeated = 0
        itemsCollected = 0
        puzzlesSolved = 0
        stuckEvents = 0
        damageTaken = 0f
        plateActivated = false
        climbing = false
        hp = modConfig.maxHealth
        stamina = 100f
        gems = modConfig.startingGems
        gold = modConfig.startingGold
        yaw = 0f
        statusNote = "استكشاف عالم مفتوح"

        for (y in 0 until mapSize) {
            for (x in 0 until mapSize) {
                visited[y][x] = false
                terrain[y][x] = if (x == 0 || y == 0 || x == mapSize - 1 || y == mapSize - 1) 1 else 0
            }
        }
        // Scatter rocky obstacles & climbable cliffs
        repeat(10) {
            val ox = rng.nextInt(2, mapSize - 2)
            val oy = rng.nextInt(2, mapSize - 2)
            terrain[oy][ox] = if (it % 2 == 0) 2 else 1
        }
        // Place pressure plate & locked shrine
        terrain[4][8] = 3
        terrain[8][8] = 4

        px = 1.6f
        py = 1.6f
        visited[1][1] = true

        enemies.clear()
        repeat(4) {
            enemies.add(Entity(rng.nextFloat() * 7f + 3f, rng.nextFloat() * 7f + 3f, 45f))
        }
        chests.clear()
        repeat(5) {
            chests.add(rng.nextFloat() * 8f + 2f to rng.nextFloat() * 8f + 2f)
        }
        heals.clear()
        repeat(2) {
            heals.add(rng.nextFloat() * 6f + 2f to rng.nextFloat() * 6f + 2f)
        }
        return renderOutcome(0f, false)
    }

    override fun step(action: ActionType, continuous: FloatArray): StepOutcome {
        stepCount++
        var reward = -0.01f // small living cost encourages decisive exploration
        val oldX = px
        val oldY = py
        val speed = 0.58f * modConfig.moveSpeedMultiplier
        var moved = false
        climbing = false

        when (action) {
            ActionType.MOVE_NORTH -> { moved = true; tryMove(0f, -speed) }
            ActionType.MOVE_SOUTH -> { moved = true; tryMove(0f, speed) }
            ActionType.MOVE_WEST -> { moved = true; tryMove(-speed, 0f) }
            ActionType.MOVE_EAST -> { moved = true; tryMove(speed, 0f) }
            ActionType.EXPLORE_BURST -> {
                moved = true
                val ang = yaw + (rng.nextFloat() - 0.5f) * 0.6f
                tryMove(cos(ang) * speed * 1.2f, sin(ang) * speed * 1.2f)
                if (stamina >= 6f) stamina -= 6f
            }
            ActionType.JUMP -> {
                val tx = (px + cos(yaw) * 0.7f).toInt().coerceIn(0, mapSize - 1)
                val ty = (py + sin(yaw) * 0.7f).toInt().coerceIn(0, mapSize - 1)
                if (terrain[ty][tx] == 2 && stamina >= 8f) {
                    px = tx + 0.5f
                    py = ty + 0.5f
                    climbing = true
                    reward += 0.35f
                    stamina -= 8f
                    statusNote = "قفز وتسلق منحدر"
                } else {
                    tryMove(cos(yaw) * speed * 0.6f, sin(yaw) * speed * 0.6f)
                }
            }
            ActionType.CLIMB_VAULT -> {
                val tx = (px + cos(yaw) * 0.9f).toInt().coerceIn(0, mapSize - 1)
                val ty = (py + sin(yaw) * 0.9f).toInt().coerceIn(0, mapSize - 1)
                if (terrain[ty][tx] == 2 && stamina >= 5f) {
                    px = tx + 0.5f
                    py = ty + 0.5f
                    climbing = true
                    stamina -= 5f
                    reward += 0.45f
                    statusNote = "تسلق ناجح"
                }
            }
            ActionType.CAM_LEFT -> { yaw -= 0.5f; reward += 0.01f }
            ActionType.CAM_RIGHT -> { yaw += 0.5f; reward += 0.01f }
            ActionType.CAM_UP, ActionType.CAM_DOWN -> { reward += 0.0f }
            ActionType.ATTACK_SKILL, ActionType.ATTACK_NORMAL,
            ActionType.ELEMENTAL_SKILL, ActionType.ELEMENTAL_BURST -> {
                var hit = false
                for (e in enemies) {
                    if (e.alive && hypot(e.x - px, e.y - py) < 2.0f) {
                        e.hp -= modConfig.attackDamage
                        hit = true
                        reward += 0.4f
                        statusNote = "ضربة مباشرة!"
                        if (e.hp <= 0f) {
                            e.alive = false
                            enemiesDefeated++
                            gems += 20
                            gold += 50
                            reward += 1.6f
                            statusNote = "تم هزيمة عدو"
                        }
                    }
                }
                if (!hit) reward -= 0.04f
                if (action == ActionType.ELEMENTAL_SKILL) reward += if (hit) 0.08f else 0f
                if (action == ActionType.ELEMENTAL_BURST) reward += if (hit) 0.16f else -0.01f
            }
            ActionType.SWITCH_CHARACTER_1, ActionType.SWITCH_CHARACTER_2,
            ActionType.SWITCH_CHARACTER_3, ActionType.SWITCH_CHARACTER_4 -> {
                statusNote = "تبديل الشخصية"
                reward += 0.005f
            }
            ActionType.DODGE_DASH -> {
                if (stamina >= 10f || modConfig.infiniteResources) {
                    if (!modConfig.infiniteResources) stamina -= 10f
                    tryMove(cos(yaw) * speed * 1.4f, sin(yaw) * speed * 1.4f)
                    reward += 0.06f
                    statusNote = "تفادي سريع"
                }
            }
            ActionType.INTERACT -> {
                val it = chests.iterator()
                var got = false
                while (it.hasNext()) {
                    val (cx, cy) = it.next()
                    if (hypot(cx - px, cy - py) < 1.5f) {
                        it.remove()
                        itemsCollected++
                        gems += 30
                        gold += 80
                        reward += 1.4f
                        got = true
                        statusNote = "جمع صندوق كنز!"
                        break
                    }
                }
                val cellX = px.toInt().coerceIn(0, mapSize - 1)
                val cellY = py.toInt().coerceIn(0, mapSize - 1)
                if (terrain[cellY][cellX] == 3 && !plateActivated) {
                    plateActivated = true
                    terrain[8][8] = 0
                    puzzlesSolved++
                    reward += 1.8f
                    statusNote = "تم حل لغز المفتاح وفتح البوابة!"
                    got = true
                }
                if (!got) reward -= 0.02f
            }
            ActionType.HEAL_USE -> {
                if (hp < modConfig.maxHealth * 0.85f && (gems >= 10 || modConfig.infiniteResources)) {
                    if (!modConfig.infiniteResources) gems -= 10
                    hp = (hp + 35f).coerceAtMost(modConfig.maxHealth)
                    reward += 0.6f
                    statusNote = "استعادة صحة"
                } else {
                    reward -= 0.05f
                }
            }
            ActionType.IDLE -> {
                stamina = (stamina + 8f).coerceAtMost(100f)
            }
        }

        // Regenerate stamina slowly
        stamina = if (modConfig.infiniteResources) 100f else (stamina + 2.5f).coerceAtMost(100f)

        // Check stuck detection
        if (moved && hypot(px - oldX, py - oldY) < 0.08f) {
            stuckEvents++
            reward -= 0.15f
            statusNote = "عائق مكتشف — جارٍ تغيير المسار"
        }

        // Check newly explored map tile (intrinsic exploration payoff)
        val cx = px.toInt().coerceIn(0, mapSize - 1)
        val cy = py.toInt().coerceIn(0, mapSize - 1)
        if (!visited[cy][cx]) {
            visited[cy][cx] = true
            reward += 0.55f
            statusNote = "اكتشاف منطقة جديدة"
        }

        // Auto-pickup heals on contact
        val healIt = heals.iterator()
        while (healIt.hasNext()) {
            val (hx, hy) = healIt.next()
            if (hypot(hx - px, hy - py) < 0.9f) {
                healIt.remove()
                hp = (hp + 25f).coerceAtMost(modConfig.maxHealth)
                reward += 0.5f
            }
        }

        // Enemies move & attack
        for (e in enemies) {
            if (!e.alive) continue
            val dist = hypot(px - e.x, py - e.y)
            if (dist < 4.5f && dist > 0.7f) {
                e.x += (px - e.x) / dist * 0.12f
                e.y += (py - e.y) / dist * 0.12f
            }
            if (dist < 1.15f && action != ActionType.DODGE_DASH) {
                val dmg = 6f
                if (!modConfig.infiniteHealth) {
                    hp -= dmg
                    damageTaken += dmg
                }
                reward -= 0.35f
            }
        }

        if (modConfig.infiniteHealth) hp = modConfig.maxHealth
        if (modConfig.infiniteResources) {
            gems = maxOf(gems, 9999)
            gold = maxOf(gold, 99999)
        }

        val done = hp <= 0f || stepCount >= maxSteps || (enemies.none { it.alive } && chests.isEmpty())
        if (hp <= 0f) reward -= 2.0f
        if (enemies.none { it.alive } && chests.isEmpty()) reward += 2.5f

        return renderOutcome(reward * modConfig.rewardMultiplier, done)
    }

    private fun tryMove(dx: Float, dy: Float) {
        val nx = (px + dx).coerceIn(0.6f, mapSize - 0.6f)
        val ny = (py + dy).coerceIn(0.6f, mapSize - 0.6f)
        val cell = terrain[ny.toInt().coerceIn(0, mapSize - 1)][nx.toInt().coerceIn(0, mapSize - 1)]
        if (cell != 1 && cell != 4) {
            px = nx
            py = ny
            yaw = kotlin.math.atan2(dy.toDouble(), dx.toDouble()).toFloat()
        }
    }

    private fun renderOutcome(reward: Float, done: Boolean): StepOutcome {
        val buf = IntArray(width * height) { rgb(34, 72, 46) }
        val cellW = width / mapSize
        val cellH = height / mapSize

        for (y in 0 until mapSize) {
            for (x in 0 until mapSize) {
                val col = when (terrain[y][x]) {
                    1 -> rgb(80, 84, 92)      // rock
                    2 -> rgb(146, 114, 76)    // climbable cliff
                    3 -> if (plateActivated) rgb(60, 210, 175) else rgb(70, 140, 225) // puzzle plate
                    4 -> rgb(175, 110, 220)   // locked shrine
                    else -> if (visited[y][x]) rgb(46, 108, 66) else rgb(26, 56, 38)
                }
                drawRect(buf, width, height, x * cellW, y * cellH, cellW, cellH, col)
            }
        }
        for ((hx, hy) in heals) {
            drawCircle(buf, width, height, (hx * cellW).toInt(), (hy * cellH).toInt(), 3, rgb(65, 215, 245))
        }
        for ((cx, cy) in chests) {
            drawRect(buf, width, height, (cx * cellW).toInt() - 3, (cy * cellH).toInt() - 3, 6, 6, rgb(245, 198, 45))
        }
        for (e in enemies) {
            if (e.alive) drawCircle(buf, width, height, (e.x * cellW).toInt(), (e.y * cellH).toInt(), 3, rgb(230, 56, 56))
        }
        drawCircle(buf, width, height, (px * cellW).toInt(), (py * cellH).toInt(), 4, rgb(55, 235, 110))

        // Render minimal HUD health bar (top-left) so SceneAnalyzer reads it directly from pixels
        val hpFill = ((hp / modConfig.maxHealth).coerceIn(0f, 1f) * (width * 0.30f)).toInt()
        drawRect(buf, width, height, (width * 0.05f).toInt(), (height * 0.04f).toInt(), (width * 0.30f).toInt(), 4, rgb(40, 40, 40))
        drawRect(buf, width, height, (width * 0.05f).toInt(), (height * 0.04f).toInt(), hpFill, 4, rgb(60, 230, 90))

        val nearestEnemy = enemies.filter { it.alive }.minByOrNull { hypot(it.x - px, it.y - py) }
        val nearestChest = chests.minByOrNull { hypot(it.first - px, it.second - py) }
        val telemetry = FloatArray(16)
        telemetry[0] = (hp / modConfig.maxHealth).coerceIn(0f, 1f)
        telemetry[1] = (stamina / 100f).coerceIn(0f, 1f)
        telemetry[2] = px / mapSize
        telemetry[3] = py / mapSize
        telemetry[4] = cos(yaw)
        telemetry[5] = sin(yaw)
        telemetry[6] = if (climbing) 1f else 0f
        telemetry[7] = (stuckEvents / 20f).coerceIn(0f, 1f)
        telemetry[8] = nearestEnemy?.let { ((it.x - px) / mapSize).coerceIn(-1f, 1f) } ?: 0f
        telemetry[9] = nearestEnemy?.let { ((it.y - py) / mapSize).coerceIn(-1f, 1f) } ?: 0f
        telemetry[10] = nearestChest?.let { ((it.first - px) / mapSize).coerceIn(-1f, 1f) } ?: 0f
        telemetry[11] = nearestChest?.let { ((it.second - py) / mapSize).coerceIn(-1f, 1f) } ?: 0f
        telemetry[12] = if (plateActivated) 1f else 0f
        telemetry[13] = explorationCoverage()
        telemetry[14] = (stepCount.toFloat() / maxSteps).coerceIn(0f, 1f)
        telemetry[15] = 0.0f // genre id: 0 = open world

        return StepOutcome(FrameBuffer(width, height, buf), telemetry, reward, done, currentMetrics())
    }

    private fun explorationCoverage(): Float {
        var vis = 0
        var total = 0
        for (y in 1 until mapSize - 1) {
            for (x in 1 until mapSize - 1) {
                if (terrain[y][x] != 1) {
                    total++
                    if (visited[y][x]) vis++
                }
            }
        }
        return if (total == 0) 0f else vis.toFloat() / total
    }

    override fun currentMetrics() = EnvironmentMetrics(
        gameId = gameId,
        step = stepCount,
        health = hp.coerceAtLeast(0f),
        maxHealth = modConfig.maxHealth,
        stamina = stamina,
        gems = gems,
        gold = gold,
        enemiesDefeated = enemiesDefeated,
        itemsCollected = itemsCollected,
        puzzlesSolved = puzzlesSolved,
        explorationCoverage = explorationCoverage(),
        stuckEvents = stuckEvents,
        damageTaken = damageTaken,
        statusNote = statusNote
    )

    override fun discoveredCells(): List<Pair<Int, Int>> = buildList {
        for (y in 0 until mapSize) for (x in 0 until mapSize) if (visited[y][x]) add(x to y)
    }
}

/**
 * 2) Side-view Platformer & Puzzle Game Simulator — totally different genre & physics
 * (gravity, gaps, moving spike hazard, switch/door puzzle, coins) for multi-game verification.
 */
class PlatformPuzzleSim(
    override val width: Int = 96,
    override val height: Int = 64,
    private val maxSteps: Int = 160
) : GameEnvironment {
    override val gameId = "sandbox_platform_puzzle"
    override val genre = GameGenre.PLATFORM_PUZZLE

    private var modConfig = GameModConfig(gameId)
    private var rng = Random(7L)
    private var px = 8f
    private var py = 46f
    private var vy = 0f
    private var onGround = true
    private var hp = 100f
    private var gems = 100
    private var gold = 250
    private var switchOn = false
    private var hazardX = 52f
    private var hazardDir = 1f
    private var coins = mutableListOf<Pair<Float, Float>>()
    private val visitedBuckets = mutableSetOf<Int>()
    private var stepCount = 0
    private var collected = 0
    private var puzzles = 0
    private var stuck = 0
    private var damage = 0f
    private var note = "جاهز للقفز وحل الألغاز"

    override fun applyModConfig(config: GameModConfig) { modConfig = config }
    override fun currentModConfig(): GameModConfig = modConfig

    override fun reset(seed: Long): StepOutcome {
        rng = Random(seed)
        px = 8f
        py = 48f
        vy = 0f
        onGround = true
        hp = modConfig.maxHealth
        gems = modConfig.startingGems
        gold = modConfig.startingGold
        switchOn = false
        hazardX = 48f + rng.nextInt(-8, 12)
        hazardDir = if (rng.nextBoolean()) 1f else -1f
        coins = mutableListOf(24f to 44f, 40f to 36f, 62f to 44f, 80f to 38f)
        visitedBuckets.clear()
        visitedBuckets.add((px / 8f).toInt())
        stepCount = 0
        collected = 0
        puzzles = 0
        stuck = 0
        damage = 0f
        note = "منصات وألغاز"
        return renderOutcome(0f, false)
    }

    override fun step(action: ActionType, continuous: FloatArray): StepOutcome {
        stepCount++
        var reward = -0.01f
        val oldX = px
        val spd = 4.2f * modConfig.moveSpeedMultiplier

        when (action) {
            ActionType.MOVE_EAST, ActionType.EXPLORE_BURST -> px += spd
            ActionType.MOVE_WEST -> px -= spd
            ActionType.JUMP, ActionType.CLIMB_VAULT -> if (onGround) { vy = -6.8f; onGround = false; reward += 0.08f }
            ActionType.INTERACT -> {
                if (abs(px - 56f) < 9f && !switchOn) {
                    switchOn = true
                    puzzles++
                    reward += 2.0f
                    note = "تم تفعيل مفتاح البوابة!"
                }
            }
            ActionType.DODGE_DASH -> px += spd * 1.4f
            ActionType.HEAL_USE -> if (hp < modConfig.maxHealth * 0.8f) { hp = (hp + 25f).coerceAtMost(modConfig.maxHealth); reward += 0.4f }
            else -> {}
        }

        px = px.coerceIn(4f, (width - 6).toFloat())
        if (abs(px - oldX) < 0.1f && (action == ActionType.MOVE_EAST || action == ActionType.MOVE_WEST)) stuck++

        // Physics & gravity
        vy = (vy + 1.15f).coerceAtMost(8f)
        py += vy
        val groundY = if (px in 34f..46f) 38f else 48f
        if (py >= groundY) {
            py = groundY
            vy = 0f
            onGround = true
        }

        // Hazard patrol
        hazardX += hazardDir * 1.6f
        if (hazardX < 36f || hazardX > 76f) hazardDir *= -1f
        if (hypot(px - hazardX, py - 48f) < 5.5f) {
            if (!modConfig.infiniteHealth) { hp -= 12f; damage += 12f }
            reward -= 0.7f
            note = "إصابة من عائق متحرك"
        }

        // Coins
        val it = coins.iterator()
        while (it.hasNext()) {
            val (cx, cy) = it.next()
            if (hypot(px - cx, py - cy) < 8f) {
                it.remove()
                collected++
                gold += 40
                gems += 10
                reward += 1.2f
                note = "جمع عملة!"
            }
        }

        // Horizontal exploration bucket
        val bucket = (px / 8f).toInt()
        if (visitedBuckets.add(bucket)) reward += 0.4f

        val reachedGoal = switchOn && px > 82f
        if (reachedGoal) { reward += 3.0f; note = "تم اجتياز المرحلة!" }
        if (modConfig.infiniteHealth) hp = modConfig.maxHealth
        val done = reachedGoal || hp <= 0f || stepCount >= maxSteps
        return renderOutcome(reward * modConfig.rewardMultiplier, done)
    }

    private fun renderOutcome(reward: Float, done: Boolean): StepOutcome {
        val buf = IntArray(width * height) { rgb(26, 36, 72) }
        drawRect(buf, width, height, 0, 52, width, 12, rgb(70, 92, 120))
        drawRect(buf, width, height, 34, 42, 12, 10, rgb(110, 125, 160))
        // Switch
        drawRect(buf, width, height, 54, 44, 6, 8, if (switchOn) rgb(60, 230, 175) else rgb(70, 150, 240))
        // Goal door
        drawRect(buf, width, height, 84, 34, 8, 18, if (switchOn) rgb(250, 215, 70) else rgb(140, 80, 170))
        // Hazard
        drawCircle(buf, width, height, hazardX.toInt(), 48, 4, rgb(235, 60, 60))
        // Coins
        for ((cx, cy) in coins) drawCircle(buf, width, height, cx.toInt(), cy.toInt(), 3, rgb(245, 200, 50))
        // Player
        drawCircle(buf, width, height, px.toInt(), py.toInt(), 4, rgb(65, 235, 115))
        // Health bar
        val hpFill = ((hp / modConfig.maxHealth).coerceIn(0f, 1f) * (width * 0.30f)).toInt()
        drawRect(buf, width, height, (width * 0.05f).toInt(), (height * 0.04f).toInt(), hpFill, 4, rgb(60, 230, 90))

        val tel = FloatArray(16)
        tel[0] = (hp / modConfig.maxHealth).coerceIn(0f, 1f)
        tel[1] = if (onGround) 1f else 0f
        tel[2] = px / width
        tel[3] = py / height
        tel[4] = (vy / 8f).coerceIn(-1f, 1f)
        tel[5] = ((hazardX - px) / width).coerceIn(-1f, 1f)
        tel[6] = if (switchOn) 1f else 0f
        tel[7] = (56f - px) / width
        tel[8] = (coins.size / 4f).coerceIn(0f, 1f)
        tel[13] = (visitedBuckets.size / 12f).coerceIn(0f, 1f)
        tel[14] = stepCount.toFloat() / maxSteps
        tel[15] = 0.5f // genre id: 0.5 = platformer

        return StepOutcome(FrameBuffer(width, height, buf), tel, reward, done, currentMetrics())
    }

    override fun currentMetrics() = EnvironmentMetrics(
        gameId = gameId,
        step = stepCount,
        health = hp.coerceAtLeast(0f),
        maxHealth = modConfig.maxHealth,
        stamina = 100f,
        gems = gems,
        gold = gold,
        enemiesDefeated = 0,
        itemsCollected = collected,
        puzzlesSolved = puzzles,
        explorationCoverage = (visitedBuckets.size / 12f).coerceIn(0f, 1f),
        stuckEvents = stuck,
        damageTaken = damage,
        statusNote = note
    )

    override fun discoveredCells(): List<Pair<Int, Int>> = visitedBuckets.map { it to 0 }
}

/**
 * 3) Top-Down Tactical Wave Arena Simulator — third distinct genre focused on combat, dodging, & resource management.
 */
class TacticalArenaSim(
    override val width: Int = 96,
    override val height: Int = 64,
    private val maxSteps: Int = 150
) : GameEnvironment {
    override val gameId = "sandbox_tactical_arena"
    override val genre = GameGenre.TACTICAL_ARENA

    private var modConfig = GameModConfig(gameId)
    private var rng = Random(31L)
    private var px = 48f
    private var py = 32f
    private var hp = 100f
    private var gems = 100
    private var gold = 250
    private var defeated = 0
    private var collected = 0
    private var damage = 0f
    private var stepCount = 0
    private var enemies = mutableListOf<Triple<Float, Float, Float>>() // x, y, hp
    private val visited = mutableSetOf<Int>()
    private var note = "جاهز للقتال التكتيكي"

    override fun applyModConfig(config: GameModConfig) { modConfig = config }
    override fun currentModConfig(): GameModConfig = modConfig

    override fun reset(seed: Long): StepOutcome {
        rng = Random(seed)
        px = width * 0.5f
        py = height * 0.5f
        hp = modConfig.maxHealth
        gems = modConfig.startingGems
        gold = modConfig.startingGold
        defeated = 0
        collected = 0
        damage = 0f
        stepCount = 0
        visited.clear()
        spawnWave(3)
        return renderOutcome(0f, false)
    }

    private fun spawnWave(count: Int) {
        repeat(count) {
            val ang = rng.nextFloat() * 2f * PI.toFloat()
            val ex = (width * 0.5f + cos(ang) * 32f).coerceIn(8f, (width - 8).toFloat())
            val ey = (height * 0.5f + sin(ang) * 22f).coerceIn(8f, (height - 8).toFloat())
            enemies.add(Triple(ex, ey, 35f))
        }
    }

    override fun step(action: ActionType, continuous: FloatArray): StepOutcome {
        stepCount++
        var reward = -0.01f
        val spd = 4.2f * modConfig.moveSpeedMultiplier
        when (action) {
            ActionType.MOVE_NORTH -> py -= spd
            ActionType.MOVE_SOUTH -> py += spd
            ActionType.MOVE_WEST -> px -= spd
            ActionType.MOVE_EAST -> px += spd
            ActionType.DODGE_DASH -> {
                px += (rng.nextFloat() - 0.5f) * spd * 3f
                py += (rng.nextFloat() - 0.5f) * spd * 3f
                reward += 0.05f
            }
            ActionType.ATTACK_SKILL -> {
                val updated = mutableListOf<Triple<Float, Float, Float>>()
                var hit = false
                for ((ex, ey, ehp) in enemies) {
                    if (hypot(ex - px, ey - py) < 20f) {
                        hit = true
                        val rem = ehp - modConfig.attackDamage
                        if (rem <= 0f) {
                            defeated++
                            gems += 15
                            gold += 45
                            reward += 1.6f
                            note = "إسقاط هدف في الساحة"
                        } else {
                            updated.add(Triple(ex, ey, rem))
                            reward += 0.5f
                        }
                    } else updated.add(Triple(ex, ey, ehp))
                }
                enemies = updated
                if (!hit) reward -= 0.03f
                if (enemies.isEmpty()) spawnWave(3)
            }
            ActionType.HEAL_USE -> {
                if (hp < modConfig.maxHealth * 0.8f) {
                    hp = (hp + 30f).coerceAtMost(modConfig.maxHealth)
                    reward += 0.45f
                }
            }
            else -> {}
        }
        px = px.coerceIn(6f, (width - 6).toFloat())
        py = py.coerceIn(6f, (height - 6).toFloat())
        val cellKey = ((px / 12f).toInt() shl 4) or (py / 12f).toInt()
        if (visited.add(cellKey)) reward += 0.15f

        val movedEnemies = mutableListOf<Triple<Float, Float, Float>>()
        for ((ex, ey, ehp) in enemies) {
            val d = hypot(px - ex, py - ey).coerceAtLeast(1e-3f)
            val nx = ex + (px - ex) / d * 1.4f
            val ny = ey + (py - ey) / d * 1.4f
            if (d < 8f && action != ActionType.DODGE_DASH) {
                if (!modConfig.infiniteHealth) { hp -= 5f; damage += 5f }
                reward -= 0.35f
            }
            movedEnemies.add(Triple(nx, ny, ehp))
        }
        enemies = movedEnemies
        if (modConfig.infiniteHealth) hp = modConfig.maxHealth
        val done = hp <= 0f || stepCount >= maxSteps
        return renderOutcome(reward * modConfig.rewardMultiplier, done)
    }

    private fun renderOutcome(reward: Float, done: Boolean): StepOutcome {
        val buf = IntArray(width * height) { rgb(48, 30, 36) }
        drawRect(buf, width, height, 4, 4, width - 8, height - 8, rgb(66, 42, 48))
        for ((ex, ey, _) in enemies) drawCircle(buf, width, height, ex.toInt(), ey.toInt(), 4, rgb(240, 62, 62))
        drawCircle(buf, width, height, px.toInt(), py.toInt(), 4, rgb(70, 235, 130))
        val hpFill = ((hp / modConfig.maxHealth).coerceIn(0f, 1f) * (width * 0.30f)).toInt()
        drawRect(buf, width, height, (width * 0.05f).toInt(), (height * 0.04f).toInt(), hpFill, 4, rgb(60, 230, 90))

        val nearest = enemies.minByOrNull { hypot(it.first - px, it.second - py) }
        val tel = FloatArray(16)
        tel[0] = (hp / modConfig.maxHealth).coerceIn(0f, 1f)
        tel[2] = px / width
        tel[3] = py / height
        tel[8] = nearest?.let { (it.first - px) / width } ?: 0f
        tel[9] = nearest?.let { (it.second - py) / height } ?: 0f
        tel[10] = (enemies.size / 6f).coerceIn(0f, 1f)
        tel[13] = (visited.size / 40f).coerceIn(0f, 1f)
        tel[14] = stepCount.toFloat() / maxSteps
        tel[15] = 1.0f // genre id: 1.0 = tactical arena
        return StepOutcome(FrameBuffer(width, height, buf), tel, reward, done, currentMetrics())
    }

    override fun currentMetrics() = EnvironmentMetrics(
        gameId = gameId,
        step = stepCount,
        health = hp.coerceAtLeast(0f),
        maxHealth = modConfig.maxHealth,
        stamina = 100f,
        gems = gems,
        gold = gold,
        enemiesDefeated = defeated,
        itemsCollected = collected,
        puzzlesSolved = 0,
        explorationCoverage = (visited.size / 40f).coerceIn(0f, 1f),
        stuckEvents = 0,
        damageTaken = damage,
        statusNote = note
    )

    override fun discoveredCells(): List<Pair<Int, Int>> = visited.map { (it shr 4) to (it and 0xF) }
}

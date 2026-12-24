package com.amgai.gamecore

import com.amgai.aicore.ActionType

enum class GameGenre(val labelAr: String) {
    OPEN_WORLD_ARPG("عالم مفتوح / أكشن RPG"),
    PLATFORM_PUZZLE("منصات وألغاز"),
    TACTICAL_ARENA("ساحة قتال تكتيكية"),
    UNKNOWN_ADAPTIVE("لعبة جديدة قيد التعلم")
}

/**
 * Extensible plugin descriptor allowing new games to be added without rebuilding the AI core.
 */
interface GameProfilePlugin {
    val gameId: String
    val displayName: String
    val packagePatterns: List<String>
    val genre: GameGenre
    val modAllowed: Boolean
    val defaultControls: Map<ActionType, ControlBinding>
    val recommendedCuriosityScale: Float
    val notes: String

    fun matchesPackage(packageName: String): Boolean {
        val clean = packageName.trim()
        if (clean.isEmpty()) return false
        return packagePatterns.any { pat ->
            clean.equals(pat, ignoreCase = true) ||
                clean.startsWith("$pat.", ignoreCase = true)
        }
    }
}

class GenshinImpactPlugin : GameProfilePlugin {
    override val gameId = "genshin_impact"
    override val displayName = "Genshin Impact"
    override val packagePatterns = listOf("com.miHoYo.GenshinImpact", "com.miHoYo.ys")
    override val genre = GameGenre.OPEN_WORLD_ARPG
    // Protected online game: modification engine strictly refuses edits
    override val modAllowed = false
    override val recommendedCuriosityScale = 0.30f
    override val notes = "دعم قراءة المشهد والتحكم المستقل فقط — تعديل القيم محظور لحماية الأنظمة الخارجية."
    override val defaultControls = mapOf(
        ActionType.MOVE_NORTH to ControlBinding(ActionType.MOVE_NORTH, 0.16f, 0.72f, swipeDx = 0f, swipeDy = -0.10f, holdMs = 280),
        ActionType.MOVE_SOUTH to ControlBinding(ActionType.MOVE_SOUTH, 0.16f, 0.72f, swipeDx = 0f, swipeDy = 0.10f, holdMs = 280),
        ActionType.MOVE_WEST to ControlBinding(ActionType.MOVE_WEST, 0.16f, 0.72f, swipeDx = -0.10f, swipeDy = 0f, holdMs = 280),
        ActionType.MOVE_EAST to ControlBinding(ActionType.MOVE_EAST, 0.16f, 0.72f, swipeDx = 0.10f, swipeDy = 0f, holdMs = 280),
        ActionType.CAM_LEFT to ControlBinding(ActionType.CAM_LEFT, 0.62f, 0.42f, swipeDx = -0.14f, swipeDy = 0f, holdMs = 180),
        ActionType.CAM_RIGHT to ControlBinding(ActionType.CAM_RIGHT, 0.62f, 0.42f, swipeDx = 0.14f, swipeDy = 0f, holdMs = 180),
        ActionType.CAM_UP to ControlBinding(ActionType.CAM_UP, 0.62f, 0.42f, swipeDx = 0f, swipeDy = -0.10f, holdMs = 160),
        ActionType.CAM_DOWN to ControlBinding(ActionType.CAM_DOWN, 0.62f, 0.42f, swipeDx = 0f, swipeDy = 0.10f, holdMs = 160),
        // Keep the legacy combined action mapped for old policies and learned skills.
        ActionType.ATTACK_SKILL to ControlBinding(ActionType.ATTACK_SKILL, 0.86f, 0.78f, holdMs = 90),
        ActionType.ATTACK_NORMAL to ControlBinding(ActionType.ATTACK_NORMAL, 0.86f, 0.78f, holdMs = 90),
        ActionType.ELEMENTAL_SKILL to ControlBinding(ActionType.ELEMENTAL_SKILL, 0.76f, 0.84f, holdMs = 100),
        ActionType.ELEMENTAL_BURST to ControlBinding(ActionType.ELEMENTAL_BURST, 0.67f, 0.86f, holdMs = 120),
        // Initial touch targets are defaults; the existing calibration flow can refine them per device/HUD.
        ActionType.SWITCH_CHARACTER_1 to ControlBinding(ActionType.SWITCH_CHARACTER_1, 0.94f, 0.25f, holdMs = 90),
        ActionType.SWITCH_CHARACTER_2 to ControlBinding(ActionType.SWITCH_CHARACTER_2, 0.94f, 0.37f, holdMs = 90),
        ActionType.SWITCH_CHARACTER_3 to ControlBinding(ActionType.SWITCH_CHARACTER_3, 0.94f, 0.49f, holdMs = 90),
        ActionType.SWITCH_CHARACTER_4 to ControlBinding(ActionType.SWITCH_CHARACTER_4, 0.94f, 0.61f, holdMs = 90),
        ActionType.JUMP to ControlBinding(ActionType.JUMP, 0.90f, 0.60f, holdMs = 80),
        ActionType.CLIMB_VAULT to ControlBinding(ActionType.CLIMB_VAULT, 0.16f, 0.72f, swipeDx = 0f, swipeDy = -0.11f, holdMs = 360),
        ActionType.DODGE_DASH to ControlBinding(ActionType.DODGE_DASH, 0.80f, 0.82f, holdMs = 120),
        ActionType.INTERACT to ControlBinding(ActionType.INTERACT, 0.70f, 0.56f, holdMs = 90),
        ActionType.HEAL_USE to ControlBinding(ActionType.HEAL_USE, 0.93f, 0.34f, holdMs = 80),
        ActionType.EXPLORE_BURST to ControlBinding(ActionType.EXPLORE_BURST, 0.16f, 0.72f, swipeDx = 0.06f, swipeDy = -0.10f, holdMs = 420)
    )
}

class SandboxOpenWorldPlugin : GameProfilePlugin {
    override val gameId = "sandbox_open_world"
    override val displayName = "عالم مفتوح تجريبي (Sandbox)"
    override val packagePatterns = listOf("com.amgai.sandbox.openworld", "sandbox_open_world")
    override val genre = GameGenre.OPEN_WORLD_ARPG
    override val modAllowed = true
    override val recommendedCuriosityScale = 0.35f
    override val notes = "لعبة عالم مفتوح مملوكة للمشروع لتدريب الاستكشاف والقتال والتسلق والألغاز وتجارب التعديل الآمنة."
    override val defaultControls = GenshinImpactPlugin().defaultControls
}

class PlatformPuzzlePlugin : GameProfilePlugin {
    override val gameId = "sandbox_platform_puzzle"
    override val displayName = "منصات وألغاز تجريبية"
    override val packagePatterns = listOf("com.amgai.sandbox.platformer", "sandbox_platform_puzzle")
    override val genre = GameGenre.PLATFORM_PUZZLE
    override val modAllowed = true
    override val recommendedCuriosityScale = 0.28f
    override val notes = "بيئة منصات وألغاز بميكانيكا حركة وقفز ومفاتيح وأبواب مختلفة لاختبار تعدد الألعاب ونقل المهارات."
    override val defaultControls = mapOf(
        ActionType.MOVE_WEST to ControlBinding(ActionType.MOVE_WEST, 0.12f, 0.82f, holdMs = 200),
        ActionType.MOVE_EAST to ControlBinding(ActionType.MOVE_EAST, 0.26f, 0.82f, holdMs = 200),
        ActionType.JUMP to ControlBinding(ActionType.JUMP, 0.86f, 0.78f, holdMs = 110),
        ActionType.INTERACT to ControlBinding(ActionType.INTERACT, 0.76f, 0.78f, holdMs = 90)
    )
}

class TacticalArenaPlugin : GameProfilePlugin {
    override val gameId = "sandbox_tactical_arena"
    override val displayName = "ساحة قتال تكتيكية تجريبية"
    override val packagePatterns = listOf("com.amgai.sandbox.arena", "sandbox_tactical_arena")
    override val genre = GameGenre.TACTICAL_ARENA
    override val modAllowed = true
    override val recommendedCuriosityScale = 0.22f
    override val notes = "ساحة قتال وإدارة موارد وموجات أعداء لقياس فعالية القتال والتفادي والعلاج."
    override val defaultControls = GenshinImpactPlugin().defaultControls
}

/**
 * Dynamic fallback profile created automatically whenever the AI encounters an unknown Android game.
 */
class AdaptiveUnknownGamePlugin(
    override val gameId: String,
    val packageName: String,
    override val displayName: String = packageName.substringAfterLast('.')
) : GameProfilePlugin {
    override val packagePatterns = listOf(packageName)
    override val genre = GameGenre.UNKNOWN_ADAPTIVE
    override val modAllowed = false
    override val recommendedCuriosityScale = 0.35f
    override val notes = "ملف تكيّفي أُنشئ تلقائياً للعبة جديدة — يكتشف أزرار التحكم تدريجياً من تغيّر المشهد."
    override val defaultControls = mapOf(
        ActionType.MOVE_NORTH to ControlBinding(ActionType.MOVE_NORTH, 0.18f, 0.72f, swipeDx = 0f, swipeDy = -0.10f),
        ActionType.MOVE_SOUTH to ControlBinding(ActionType.MOVE_SOUTH, 0.18f, 0.72f, swipeDx = 0f, swipeDy = 0.10f),
        ActionType.MOVE_WEST to ControlBinding(ActionType.MOVE_WEST, 0.18f, 0.72f, swipeDx = -0.10f, swipeDy = 0f),
        ActionType.MOVE_EAST to ControlBinding(ActionType.MOVE_EAST, 0.18f, 0.72f, swipeDx = 0.10f, swipeDy = 0f),
        ActionType.JUMP to ControlBinding(ActionType.JUMP, 0.88f, 0.62f),
        ActionType.ATTACK_SKILL to ControlBinding(ActionType.ATTACK_SKILL, 0.86f, 0.78f),
        ActionType.INTERACT to ControlBinding(ActionType.INTERACT, 0.72f, 0.60f)
    )
}

/**
 * Central extensible game plugin registry and detector.
 */
class GamePluginRegistry {
    private val plugins = linkedMapOf<String, GameProfilePlugin>()

    init {
        register(GenshinImpactPlugin())
        register(SandboxOpenWorldPlugin())
        register(PlatformPuzzlePlugin())
        register(TacticalArenaPlugin())
    }

    fun register(plugin: GameProfilePlugin) {
        plugins[plugin.gameId] = plugin
    }

    fun getById(gameId: String): GameProfilePlugin? = plugins[gameId]

    fun listAll(): List<GameProfilePlugin> = plugins.values.toList()

    /**
     * Adapts a learned source-game skill using the target profile's actual control map.
     * The target trigger must come from a freshly analyzed target-game frame.
     */
    fun transferSkill(
        library: LearnedSkillLibrary,
        sourceSkillId: String,
        targetGameId: String,
        targetTriggerSignature: Long
    ): LearnedSkillProgram? {
        val target = getById(targetGameId) ?: return null
        return library.transferSkillToGame(
            sourceSkillId = sourceSkillId,
            targetGameId = targetGameId,
            targetTriggerSignature = targetTriggerSignature,
            targetSupportedActions = target.defaultControls.keys
        )
    }

    /**
     * Detects which game plugin matches the foreground Android package name.
     * Automatically registers an adaptive profile for unknown games.
     */
    fun detectOrCreate(packageName: String): GameProfilePlugin {
        val clean = packageName.trim()
        plugins.values.firstOrNull { it.matchesPackage(clean) }?.let { return it }
        val safeId = "auto_" + clean.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').ifEmpty { "unknown" }
        return plugins.getOrPut(safeId) {
            AdaptiveUnknownGamePlugin(gameId = safeId, packageName = clean)
        }
    }
}

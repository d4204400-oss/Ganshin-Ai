package com.amgai.gamecore

import com.amgai.aicore.ActionType

/**
 * Result of applying and verifying a safe modification on a user-owned/sandbox game.
 */
data class ModVerificationResult(
    val allowed: Boolean,
    val verified: Boolean,
    val gameId: String,
    val summary: String,
    val beforeGems: Int = 0,
    val afterGems: Int = 0,
    val beforeHealth: Float = 0f,
    val afterHealth: Float = 0f,
    val backupId: String? = null
)

/**
 * Safe Game Modification Engine.
 * Strictly restricted to user-owned/sandbox games (`plugin.modAllowed == true`).
 * Explicitly refuses protected/online third-party games such as Genshin Impact
 * to prevent server tampering, anti-cheat bypass, or unauthorized modifications.
 */
class GameModSandbox(private val registry: GamePluginRegistry) {
    private val backups = linkedMapOf<String, GameModConfig>()

    fun applyAndVerify(
        env: GameEnvironment,
        desired: GameModConfig
    ): ModVerificationResult {
        val plugin = registry.getById(env.gameId)
        if (plugin == null || !plugin.modAllowed) {
            return ModVerificationResult(
                allowed = false,
                verified = false,
                gameId = env.gameId,
                summary = "مرفوض أمنياً: يُسمح بالتعديل فقط داخل الألعاب التجريبية أو المشاريع التي تملك صلاحية تعديلها."
            )
        }

        // Save backup snapshot prior to modification
        val backupId = "${env.gameId}_${System.currentTimeMillis()}"
        val original = env.currentModConfig()
        backups[backupId] = original

        // Verify baseline vs modified simulation deterministically
        val baseOut = env.reset(1234L)
        val baseAttack = env.step(ActionType.ATTACK_SKILL)
        val beforeGems = baseAttack.info.gems
        val beforeHealth = baseOut.info.maxHealth

        env.applyModConfig(desired)
        val modOut = env.reset(1234L)
        val modAfter = env.step(ActionType.ATTACK_SKILL)
        val afterGems = modAfter.info.gems
        val afterHealth = modOut.info.maxHealth

        val gemsOk = if (desired.infiniteResources) afterGems >= 9999 else afterGems >= desired.startingGems
        val hpOk = afterHealth == desired.maxHealth
        val verified = gemsOk && hpOk

        val summary = buildString {
            append("تم التحقق من التعديل في ${plugin.displayName}: ")
            append("الجواهر $beforeGems ← $afterGems | ")
            append("أقصى صحة $beforeHealth ← $afterHealth | ")
            append("الضرر ${original.attackDamage} ← ${desired.attackDamage} | ")
            append(if (desired.infiniteResources) "وضع الموارد غير المحدودة مفعّل" else "وضع الموارد القياسي")
        }

        return ModVerificationResult(
            allowed = true,
            verified = verified,
            gameId = env.gameId,
            summary = summary,
            beforeGems = beforeGems,
            afterGems = afterGems,
            beforeHealth = beforeHealth,
            afterHealth = afterHealth,
            backupId = backupId
        )
    }

    fun rollback(env: GameEnvironment, backupId: String): Boolean {
        val snap = backups[backupId] ?: return false
        if (snap.gameId != env.gameId) return false
        env.applyModConfig(snap)
        return true
    }

    fun listBackups(): List<String> = backups.keys.toList()
}

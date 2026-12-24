package com.amgai.gamecore

import com.amgai.aicore.ActionType
import java.util.UUID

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

    @Synchronized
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

        val configValid = desired.gameId == env.gameId &&
            desired.startingGems >= 0 && desired.startingGold >= 0 &&
            desired.maxHealth.isFinite() && desired.maxHealth > 0f &&
            desired.attackDamage.isFinite() && desired.attackDamage >= 0f &&
            desired.moveSpeedMultiplier.isFinite() && desired.moveSpeedMultiplier > 0f &&
            desired.rewardMultiplier.isFinite() && desired.rewardMultiplier >= 0f
        if (!configValid) {
            return ModVerificationResult(
                allowed = true,
                verified = false,
                gameId = env.gameId,
                summary = "رُفضت الإعدادات: يجب أن تطابق هوية اللعبة وأن تكون الموارد والقيم الرقمية ضمن نطاق صالح."
            )
        }

        // Save backup snapshot prior to modification
        val backupId = "${env.gameId}_${UUID.randomUUID()}"
        val original = env.currentModConfig()
        backups[backupId] = original
        while (backups.size > MAX_BACKUPS) {
            backups.remove(backups.keys.first())
        }

        return try {
            // Verify baseline vs modified simulation deterministically.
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

            ModVerificationResult(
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
        } catch (error: Exception) {
            val rollbackSucceeded = runCatching { env.applyModConfig(original) }.isSuccess
            ModVerificationResult(
                allowed = true,
                verified = false,
                gameId = env.gameId,
                summary = buildString {
                    append("تعذر التحقق من التعديل في ${plugin.displayName}: ")
                    append(error.message ?: error.javaClass.simpleName)
                    append(if (rollbackSucceeded) " — تمت استعادة الإعداد الأصلي." else " — تعذرت استعادة الإعداد الأصلي.")
                },
                backupId = backupId
            )
        }
    }

    @Synchronized
    fun rollback(env: GameEnvironment, backupId: String): Boolean {
        val snap = backups[backupId] ?: return false
        if (snap.gameId != env.gameId) return false
        env.applyModConfig(snap)
        return true
    }

    @Synchronized
    fun listBackups(): List<String> = backups.keys.toList()

    private companion object {
        const val MAX_BACKUPS = 32
    }
}

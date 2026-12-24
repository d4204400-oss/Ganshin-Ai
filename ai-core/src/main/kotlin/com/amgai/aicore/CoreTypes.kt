package com.amgai.aicore

import kotlin.math.sqrt

/**
 * Core trainable float32 tensor with attached gradient buffer and Adam optimizer moments.
 * Built completely from scratch with zero dependency on external pretrained models.
 */
class Parameter(
    val name: String,
    val data: FloatArray
) {
    val size: Int get() = data.size
    val grad: FloatArray = FloatArray(data.size)
    val m: FloatArray = FloatArray(data.size) // Adam first moment
    val v: FloatArray = FloatArray(data.size) // Adam second moment

    fun zeroGrad() {
        grad.fill(0f)
    }

    fun l2Norm(): Double {
        var sum = 0.0
        for (x in data) sum += x.toDouble() * x.toDouble()
        return sqrt(sum)
    }

    fun gradL2Norm(): Double {
        var sum = 0.0
        for (g in grad) sum += g.toDouble() * g.toDouble()
        return sqrt(sum)
    }

    fun cloneWeights(): FloatArray = data.copyOf()

    fun copyFrom(other: Parameter) {
        require(other.size == size) { "Parameter size mismatch for $name: ${other.size} != $size" }
        System.arraycopy(other.data, 0, data, 0, size)
        System.arraycopy(other.m, 0, m, 0, size)
        System.arraycopy(other.v, 0, v, 0, size)
    }

    fun distanceTo(snapshot: FloatArray): Double {
        require(snapshot.size == size) { "Snapshot size mismatch for $name" }
        var sum = 0.0
        for (i in data.indices) {
            val d = (data[i] - snapshot[i]).toDouble()
            sum += d * d
        }
        return sqrt(sum)
    }
}

/**
 * Distinguishes actual weight optimization from policy tuning and experience replay storage.
 */
enum class LearningEventType {
    /** Storing transitions/observations only — does NOT modify neural weights. */
    EXPERIENCE_STORAGE,
    /** Adapting game-specific behavioral priors/biases without full backprop. */
    POLICY_ADAPTATION,
    /** Real backpropagation + Adam optimizer step modifying neural network weights. */
    WEIGHT_TRAINING
}

data class LearningAuditRecord(
    val timestampMs: Long,
    val type: LearningEventType,
    val gameId: String,
    val step: Long,
    val weightL2Delta: Double,
    val loss: Double,
    val reward: Double,
    val note: String
)

/**
 * Core discrete action space shared across multi-game plugins.
 */
enum class ActionType(val index: Int, val labelAr: String) {
    IDLE(0, "انتظار"),
    MOVE_NORTH(1, "تحرك أمام/شمال"),
    MOVE_SOUTH(2, "تحرك خلف/جنوب"),
    MOVE_WEST(3, "تحرك يسار/غرب"),
    MOVE_EAST(4, "تحرك يمين/شرق"),
    JUMP(5, "قفز"),
    CLIMB_VAULT(6, "تسلق/تجاوز"),
    CAM_LEFT(7, "كاميرا يسار"),
    CAM_RIGHT(8, "كاميرا يمين"),
    CAM_UP(9, "كاميرا أعلى"),
    CAM_DOWN(10, "كاميرا أسفل"),
    ATTACK_SKILL(11, "هجوم/مهارة"),
    DODGE_DASH(12, "تفادي/اندفاع"),
    INTERACT(13, "تفاعل/جمع"),
    HEAL_USE(14, "علاج/استخدام"),
    EXPLORE_BURST(15, "استكشاف حر"),
    // Appended indices preserve the meaning of all 16 actions in existing checkpoints.
    ATTACK_NORMAL(16, "هجوم عادي"),
    ELEMENTAL_SKILL(17, "مهارة عنصرية"),
    ELEMENTAL_BURST(18, "انفجار عنصري"),
    SWITCH_CHARACTER_1(19, "تبديل إلى الشخصية الأولى"),
    SWITCH_CHARACTER_2(20, "تبديل إلى الشخصية الثانية"),
    SWITCH_CHARACTER_3(21, "تبديل إلى الشخصية الثالثة"),
    SWITCH_CHARACTER_4(22, "تبديل إلى الشخصية الرابعة");

    companion object {
        val COUNT = entries.size
        fun fromIndex(idx: Int): ActionType = entries.getOrElse(idx) { IDLE }
    }
}

/**
 * Configuration of the custom AMGAI neural network architecture.
 */
data class AmgaiConfig(
    val gridH: Int = 8,
    val gridW: Int = 12,
    val gridChannels: Int = 6,
    val convOutChannels: Int = 12,
    val telemetryDim: Int = 16,
    val latentDim: Int = 64,
    val hiddenDim: Int = 64,
    val actionCount: Int = ActionType.COUNT,
    val continuousActionDim: Int = 4,
    val version: String = "amgai-v1.0"
) {
    init {
        require(gridH >= 3 && gridW >= 3) {
            "Visual grid dimensions must be at least 3x3 for convolution and pooling."
        }
        require(gridChannels == 6 && convOutChannels > 0) {
            "The current scene encoder requires exactly six visual channels."
        }
        require(telemetryDim == 16 && latentDim > 0 && hiddenDim > 0) {
            "The current scene telemetry encoder requires 16 features."
        }
        require(actionCount in 1..ActionType.COUNT && continuousActionDim >= 4) {
            "The current game controller requires supported discrete actions and four continuous controls."
        }
        require(version.isNotBlank()) { "Model version must not be blank." }
    }

    val convOutH: Int get() = (gridH + 2 - 3) / 2 + 1
    val convOutW: Int get() = (gridW + 2 - 3) / 2 + 1
    val poolOutH: Int get() = convOutH / 2
    val poolOutW: Int get() = convOutW / 2
    val visualFlatDim: Int get() = poolOutH * poolOutW * convOutChannels
    val combinedInputDim: Int get() = visualFlatDim + telemetryDim
    val visualInputSize: Int get() = gridH * gridW * gridChannels
}

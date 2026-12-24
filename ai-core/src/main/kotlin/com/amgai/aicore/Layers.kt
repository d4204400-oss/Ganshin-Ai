package com.amgai.aicore

import kotlin.math.exp
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.math.tanh
import kotlin.random.Random

/**
 * Utility math functions and deterministic weight initializers.
 */
object TensorMath {
    fun sigmoid(x: Float): Float {
        val c = x.coerceIn(-20f, 20f)
        return (1.0 / (1.0 + exp(-c.toDouble()))).toFloat()
    }

    fun silu(x: Float): Float = x * sigmoid(x)

    fun siluDeriv(x: Float): Float {
        val s = sigmoid(x)
        return s * (1f + x * (1f - s))
    }

    fun xavierUniform(size: Int, fanIn: Int, fanOut: Int, rng: Random): FloatArray {
        val limit = sqrt(6.0 / (fanIn + fanOut).coerceAtLeast(1)).toFloat()
        return FloatArray(size) { (rng.nextFloat() * 2f - 1f) * limit }
    }

    fun heUniform(size: Int, fanIn: Int, rng: Random): FloatArray {
        val limit = sqrt(6.0 / fanIn.coerceAtLeast(1)).toFloat()
        return FloatArray(size) { (rng.nextFloat() * 2f - 1f) * limit }
    }

    fun softmax(logits: FloatArray): FloatArray {
        var maxVal = Float.NEGATIVE_INFINITY
        for (v in logits) if (v > maxVal) maxVal = v
        val out = FloatArray(logits.size)
        var sum = 0.0
        for (i in logits.indices) {
            val e = exp((logits[i] - maxVal).toDouble())
            out[i] = e.toFloat()
            sum += e
        }
        val inv = (1.0 / sum.coerceAtLeast(1e-12)).toFloat()
        for (i in out.indices) out[i] *= inv
        return out
    }
}

/**
 * Real 2D Convolution (kernel 3x3, stride 2, pad 1) + SiLU activation with exact backprop.
 * Input layout: CHW flattened [inC, inH, inW]. Output layout: [outC, outH, outW].
 */
class Conv2d3x3Stride2Pad1(
    val name: String,
    val inC: Int,
    val inH: Int,
    val inW: Int,
    val outC: Int,
    rng: Random
) {
    val outH: Int = (inH + 2 - 3) / 2 + 1
    val outW: Int = (inW + 2 - 3) / 2 + 1
    val weights = Parameter("$name.w", TensorMath.heUniform(outC * inC * 9, inC * 9, rng))
    val bias = Parameter("$name.b", FloatArray(outC))

    private var lastInput: FloatArray = FloatArray(0)
    private var lastPreAct: FloatArray = FloatArray(outC * outH * outW)

    fun parameters(): List<Parameter> = listOf(weights, bias)

    fun forward(input: FloatArray): FloatArray {
        require(input.size == inC * inH * inW)
        lastInput = input
        val pre = FloatArray(outC * outH * outW)
        val out = FloatArray(pre.size)
        val w = weights.data
        val b = bias.data

        for (oc in 0 until outC) {
            val ocWBase = oc * inC * 9
            val ocOutBase = oc * outH * outW
            val bVal = b[oc]
            for (oh in 0 until outH) {
                val ihBase = oh * 2 - 1
                for (ow in 0 until outW) {
                    val iwBase = ow * 2 - 1
                    var sum = bVal
                    for (ic in 0 until inC) {
                        val icInBase = ic * inH * inW
                        val icWBase = ocWBase + ic * 9
                        for (kh in 0 until 3) {
                            val ih = ihBase + kh
                            if (ih in 0 until inH) {
                                val rowInBase = icInBase + ih * inW
                                val rowWBase = icWBase + kh * 3
                                for (kw in 0 until 3) {
                                    val iw = iwBase + kw
                                    if (iw in 0 until inW) {
                                        sum += input[rowInBase + iw] * w[rowWBase + kw]
                                    }
                                }
                            }
                        }
                    }
                    val idx = ocOutBase + oh * outW + ow
                    pre[idx] = sum
                    out[idx] = TensorMath.silu(sum)
                }
            }
        }
        lastPreAct = pre
        return out
    }

    fun backward(gradOut: FloatArray): FloatArray {
        val input = lastInput
        val pre = lastPreAct
        val gradIn = FloatArray(inC * inH * inW)
        val w = weights.data
        val dw = weights.grad
        val db = bias.grad

        for (oc in 0 until outC) {
            val ocWBase = oc * inC * 9
            val ocOutBase = oc * outH * outW
            var dbAcc = 0f
            for (oh in 0 until outH) {
                val ihBase = oh * 2 - 1
                for (ow in 0 until outW) {
                    val idx = ocOutBase + oh * outW + ow
                    val dPre = gradOut[idx] * TensorMath.siluDeriv(pre[idx])
                    dbAcc += dPre
                    val iwBase = ow * 2 - 1
                    for (ic in 0 until inC) {
                        val icInBase = ic * inH * inW
                        val icWBase = ocWBase + ic * 9
                        for (kh in 0 until 3) {
                            val ih = ihBase + kh
                            if (ih in 0 until inH) {
                                val rowInBase = icInBase + ih * inW
                                val rowWBase = icWBase + kh * 3
                                for (kw in 0 until 3) {
                                    val iw = iwBase + kw
                                    if (iw in 0 until inW) {
                                        val inIdx = rowInBase + iw
                                        val wIdx = rowWBase + kw
                                        dw[wIdx] += dPre * input[inIdx]
                                        gradIn[inIdx] += dPre * w[wIdx]
                                    }
                                }
                            }
                        }
                    }
                }
            }
            db[oc] += dbAcc
        }
        return gradIn
    }
}

/**
 * 2x2 average pooling layer with exact backprop.
 */
class AvgPool2x2(val channels: Int, val inH: Int, val inW: Int) {
    val outH: Int = inH / 2
    val outW: Int = inW / 2

    fun forward(input: FloatArray): FloatArray {
        val out = FloatArray(channels * outH * outW)
        for (c in 0 until channels) {
            val inBase = c * inH * inW
            val outBase = c * outH * outW
            for (oh in 0 until outH) {
                for (ow in 0 until outW) {
                    val ih = oh * 2
                    val iw = ow * 2
                    val sum = input[inBase + ih * inW + iw] +
                        input[inBase + ih * inW + iw + 1] +
                        input[inBase + (ih + 1) * inW + iw] +
                        input[inBase + (ih + 1) * inW + iw + 1]
                    out[outBase + oh * outW + ow] = sum * 0.25f
                }
            }
        }
        return out
    }

    fun backward(gradOut: FloatArray): FloatArray {
        val gradIn = FloatArray(channels * inH * inW)
        for (c in 0 until channels) {
            val inBase = c * inH * inW
            val outBase = c * outH * outW
            for (oh in 0 until outH) {
                for (ow in 0 until outW) {
                    val g = gradOut[outBase + oh * outW + ow] * 0.25f
                    val ih = oh * 2
                    val iw = ow * 2
                    gradIn[inBase + ih * inW + iw] += g
                    gradIn[inBase + ih * inW + iw + 1] += g
                    gradIn[inBase + (ih + 1) * inW + iw] += g
                    gradIn[inBase + (ih + 1) * inW + iw + 1] += g
                }
            }
        }
        return gradIn
    }
}

/**
 * Dense affine layer (y = xW^T + b) with exact gradient accumulation.
 */
class LinearLayer(
    val name: String,
    val inDim: Int,
    val outDim: Int,
    rng: Random,
    initScale: Float = 1f
) {
    val weights = Parameter(
        "$name.w",
        TensorMath.xavierUniform(outDim * inDim, inDim, outDim, rng).also { arr ->
            if (initScale != 1f) for (i in arr.indices) arr[i] *= initScale
        }
    )
    val bias = Parameter("$name.b", FloatArray(outDim))

    fun parameters(): List<Parameter> = listOf(weights, bias)

    fun forward(input: FloatArray): FloatArray {
        require(input.size == inDim) { "$name input mismatch: ${input.size} != $inDim" }
        val out = FloatArray(outDim)
        val w = weights.data
        val b = bias.data
        for (o in 0 until outDim) {
            val row = o * inDim
            var sum = b[o]
            for (i in 0 until inDim) {
                sum += w[row + i] * input[i]
            }
            out[o] = sum
        }
        return out
    }

    fun backward(input: FloatArray, gradOut: FloatArray): FloatArray {
        val gradIn = FloatArray(inDim)
        val w = weights.data
        val dw = weights.grad
        val db = bias.grad
        for (o in 0 until outDim) {
            val go = gradOut[o]
            db[o] += go
            val row = o * inDim
            for (i in 0 until inDim) {
                dw[row + i] += go * input[i]
                gradIn[i] += go * w[row + i]
            }
        }
        return gradIn
    }
}

/**
 * Layer normalization with learnable gamma/beta and exact analytical backward pass.
 */
class LayerNormLayer(val name: String, val dim: Int, private val eps: Float = 1e-5f) {
    val gamma = Parameter("$name.gamma", FloatArray(dim) { 1f })
    val beta = Parameter("$name.beta", FloatArray(dim))

    data class Cache(val normalized: FloatArray, val invStd: Float)

    fun parameters(): List<Parameter> = listOf(gamma, beta)

    fun forward(input: FloatArray): Pair<FloatArray, Cache> {
        var mean = 0.0
        for (x in input) mean += x
        mean /= dim
        var varAcc = 0.0
        for (x in input) {
            val d = x - mean
            varAcc += d * d
        }
        varAcc /= dim
        val invStd = (1.0 / sqrt(varAcc + eps)).toFloat()
        val norm = FloatArray(dim)
        val out = FloatArray(dim)
        for (i in 0 until dim) {
            val n = ((input[i] - mean) * invStd).toFloat()
            norm[i] = n
            out[i] = n * gamma.data[i] + beta.data[i]
        }
        return out to Cache(norm, invStd)
    }

    fun backward(cache: Cache, gradOut: FloatArray): FloatArray {
        val n = cache.normalized
        val g = gamma.data
        var sumDy = 0.0
        var sumDyN = 0.0
        for (i in 0 until dim) {
            val go = gradOut[i]
            gamma.grad[i] += go * n[i]
            beta.grad[i] += go
            val dxHat = go * g[i]
            sumDy += dxHat
            sumDyN += dxHat * n[i]
        }
        val gradIn = FloatArray(dim)
        val scale = cache.invStd / dim
        for (i in 0 until dim) {
            val dxHat = gradOut[i] * g[i]
            gradIn[i] = (scale * (dim * dxHat - sumDy - n[i] * sumDyN)).toFloat()
        }
        return gradIn
    }
}

/**
 * Custom Gated Recurrent Unit (GRU) cell giving the agent persistent temporal working memory.
 */
class GRUCellLayer(
    val name: String,
    val inputDim: Int,
    val hiddenDim: Int,
    rng: Random
) {
    val wz = LinearLayer("$name.wz", inputDim, hiddenDim, rng)
    val uz = LinearLayer("$name.uz", hiddenDim, hiddenDim, rng)
    val wr = LinearLayer("$name.wr", inputDim, hiddenDim, rng)
    val ur = LinearLayer("$name.ur", hiddenDim, hiddenDim, rng)
    val wh = LinearLayer("$name.wh", inputDim, hiddenDim, rng)
    val uh = LinearLayer("$name.uh", hiddenDim, hiddenDim, rng)

    data class Cache(
        val x: FloatArray,
        val hPrev: FloatArray,
        val z: FloatArray,
        val r: FloatArray,
        val rh: FloatArray,
        val hCand: FloatArray
    )

    fun parameters(): List<Parameter> =
        wz.parameters() + uz.parameters() +
            wr.parameters() + ur.parameters() +
            wh.parameters() + uh.parameters()

    fun forward(x: FloatArray, hPrev: FloatArray): Pair<FloatArray, Cache> {
        val wzx = wz.forward(x)
        val uzh = uz.forward(hPrev)
        val wrx = wr.forward(x)
        val urh = ur.forward(hPrev)

        val z = FloatArray(hiddenDim)
        val r = FloatArray(hiddenDim)
        val rh = FloatArray(hiddenDim)
        for (i in 0 until hiddenDim) {
            z[i] = TensorMath.sigmoid(wzx[i] + uzh[i])
            r[i] = TensorMath.sigmoid(wrx[i] + urh[i])
            rh[i] = r[i] * hPrev[i]
        }
        val whx = wh.forward(x)
        val uhrh = uh.forward(rh)
        val hCand = FloatArray(hiddenDim)
        val hNext = FloatArray(hiddenDim)
        for (i in 0 until hiddenDim) {
            val c = tanh((whx[i] + uhrh[i]).toDouble()).toFloat()
            hCand[i] = c
            hNext[i] = (1f - z[i]) * hPrev[i] + z[i] * c
        }
        return hNext to Cache(x, hPrev.copyOf(), z, r, rh, hCand)
    }

    /**
     * Exact backward pass through the GRU cell. Returns pair (gradX, gradHPrev).
     */
    fun backward(cache: Cache, gradHNext: FloatArray): Pair<FloatArray, FloatArray> {
        val dHCandPre = FloatArray(hiddenDim)
        val dZPre = FloatArray(hiddenDim)
        val gradHPrev = FloatArray(hiddenDim)

        for (i in 0 until hiddenDim) {
            val dh = gradHNext[i]
            val z = cache.z[i]
            val hCand = cache.hCand[i]
            val hPrev = cache.hPrev[i]

            gradHPrev[i] += dh * (1f - z)
            val dHCand = dh * z
            dHCandPre[i] = dHCand * (1f - hCand * hCand)
            val dZ = dh * (hCand - hPrev)
            dZPre[i] = dZ * z * (1f - z)
        }

        val dXFromH = wh.backward(cache.x, dHCandPre)
        val dRh = uh.backward(cache.rh, dHCandPre)
        val dRPre = FloatArray(hiddenDim)
        for (i in 0 until hiddenDim) {
            val r = cache.r[i]
            gradHPrev[i] += dRh[i] * r
            val dR = dRh[i] * cache.hPrev[i]
            dRPre[i] = dR * r * (1f - r)
        }

        val dXFromZ = wz.backward(cache.x, dZPre)
        val dHFromZ = uz.backward(cache.hPrev, dZPre)
        val dXFromR = wr.backward(cache.x, dRPre)
        val dHFromR = ur.backward(cache.hPrev, dRPre)

        val gradX = FloatArray(inputDim)
        for (i in 0 until inputDim) {
            gradX[i] = dXFromH[i] + dXFromZ[i] + dXFromR[i]
        }
        for (i in 0 until hiddenDim) {
            gradHPrev[i] += dHFromZ[i] + dHFromR[i]
        }
        return gradX to gradHPrev
    }
}

/**
 * Adam optimizer with bias correction, decoupled weight decay, and global L2 gradient clipping.
 */
class AdamOptimizer(
    var learningRate: Float = 1e-3f,
    private val beta1: Float = 0.9f,
    private val beta2: Float = 0.999f,
    private val eps: Float = 1e-8f,
    var weightDecay: Float = 1e-4f,
    var maxGradNorm: Float = 1.0f
) {
    var stepCount: Long = 0L

    fun step(parameters: List<Parameter>): Double {
        // Global gradient clipping
        var normSq = 0.0
        for (p in parameters) {
            for (g in p.grad) normSq += g.toDouble() * g.toDouble()
        }
        val gradNorm = sqrt(normSq)
        val clipScale = if (maxGradNorm > 0f && gradNorm > maxGradNorm) {
            (maxGradNorm / gradNorm).toFloat()
        } else {
            1f
        }

        stepCount++
        val bc1 = 1.0 - beta1.toDouble().pow(stepCount.toDouble())
        val bc2 = 1.0 - beta2.toDouble().pow(stepCount.toDouble())
        var deltaSq = 0.0

        for (p in parameters) {
            val data = p.data
            val grad = p.grad
            val m = p.m
            val v = p.v
            val applyDecay = weightDecay > 0f && p.name.endsWith(".w")

            for (i in data.indices) {
                val g = (grad[i] * clipScale)
                if (!g.isFinite()) continue
                val mNew = beta1 * m[i] + (1f - beta1) * g
                val vNew = beta2 * v[i] + (1f - beta2) * g * g
                m[i] = mNew
                v[i] = vNew
                val mHat = mNew / bc1
                val vHat = vNew / bc2
                val oldVal = data[i]
                var newVal = oldVal - (learningRate * mHat / (sqrt(vHat) + eps)).toFloat()
                if (applyDecay) {
                    newVal -= learningRate * weightDecay * oldVal
                }
                if (newVal.isFinite()) {
                    data[i] = newVal
                    val d = (newVal - oldVal).toDouble()
                    deltaSq += d * d
                }
            }
        }
        return sqrt(deltaSq)
    }
}

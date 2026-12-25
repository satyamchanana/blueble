package com.blueble

import kotlin.math.sqrt

object G711Codec {
    private const val BIAS = 0x84
    private const val CLIP = 32635

    fun linearToUlaw(sample: Short): Byte {
        var sign = 0
        var s = sample.toInt()
        if (s < 0) {
            sign = 0x80
            s = -s
        }
        if (s > CLIP) s = CLIP
        s += BIAS
        var exponent = 7
        var mask = 0x4000
        while (exponent > 0 && (s and mask) == 0) {
            exponent--
            mask = mask shr 1
        }
        val mantissa = (s shr (exponent + 3)) and 0x0F
        return ((sign or (exponent shl 4) or mantissa).inv() and 0xFF).toByte()
    }

    fun ulawToLinear(ulaw: Byte): Short {
        val u = ulaw.toInt().inv() and 0xFF
        val sign = u and 0x80
        val exponent = (u shr 4) and 0x07
        val mantissa = u and 0x0F
        var sample = ((mantissa shl 3) + BIAS) shl exponent
        sample -= BIAS
        return if (sign != 0) (-sample).toShort() else sample.toShort()
    }

    fun encode(pcm: ShortArray, length: Int = pcm.size): ByteArray {
        val count = length.coerceIn(0, pcm.size)
        return ByteArray(count) { linearToUlaw(pcm[it]) }
    }

    fun encodeWithGain(pcm: ShortArray, length: Int, gain: Float): ByteArray {
        val count = length.coerceIn(0, pcm.size)
        val clampedGain = gain.coerceIn(0f, 8f)
        val out = ByteArray(count)
        for (i in 0 until count) {
            val scaled = (pcm[i] * clampedGain)
                .toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
            out[i] = linearToUlaw(scaled)
        }
        return out
    }

    fun decode(ulaw: ByteArray): ShortArray =
        ShortArray(ulaw.size) { ulawToLinear(ulaw[it]) }

    fun decodeInto(ulaw: ByteArray, out: ShortArray): Int {
        val count = minOf(ulaw.size, out.size)
        for (i in 0 until count) {
            out[i] = ulawToLinear(ulaw[i])
        }
        return count
    }

    fun rmsNormalized(pcm: ShortArray, length: Int, gain: Float = 1f): Float {
        val count = length.coerceIn(0, pcm.size)
        if (count == 0) return 0f
        var sumSq = 0.0
        for (i in 0 until count) {
            val scaled = (pcm[i] * gain).coerceIn(Short.MIN_VALUE.toFloat(), Short.MAX_VALUE.toFloat())
            val norm = scaled / Short.MAX_VALUE.toFloat()
            sumSq += norm * norm
        }
        return sqrt(sumSq / count).toFloat().coerceIn(0f, 1f)
    }
}

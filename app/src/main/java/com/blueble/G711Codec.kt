package com.blueble


object G711Codec {
    fun linearToUlaw(sample: Short): Byte {
        val BIAS = 0x84
        val CLIP = 32635
        var sign = 0
        var s = sample.toInt()
        if (s < 0) { sign = 0x80; s = -s }
        if (s > CLIP) s = CLIP
        s += BIAS
        var exponent = 7
        var mask = 0x4000
        while (exponent > 0 && (s and mask) == 0) {
            exponent--; mask = mask shr 1
        }
        val mantissa = (s shr (exponent + 3)) and 0x0F
        return ((sign or (exponent shl 4) or mantissa).inv() and 0xFF).toByte()
    }

    fun ulawToLinear(ulaw: Byte): Short {
        val u = ulaw.toInt().inv() and 0xFF
        val sign = u and 0x80
        val exponent = (u shr 4) and 0x07
        val mantissa = u and 0x0F
        var sample = ((mantissa shl 3) + 0x84) shl exponent
        sample -= 0x84
        return if (sign != 0) (-sample).toShort() else sample.toShort()
    }
    fun applyGain(pcm: ShortArray, gain: Float): ShortArray = ShortArray(pcm.size) { i ->
        (pcm[i] * gain).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
    }
    fun encode(pcm: ShortArray, length: Int): ByteArray = ByteArray(length) { linearToUlaw(pcm[it]) }
    fun decode(ulaw: ByteArray): ShortArray = ShortArray(ulaw.size) { ulawToLinear(ulaw[it]) }
}
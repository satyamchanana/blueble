package com.blueble

import java.nio.ByteBuffer

data class UTPacket(val type: PacketType, val seqNum: Int, val payload: ByteArray) {

    fun encode(): ByteArray {
        val buffer = ByteBuffer.allocate(8 + payload.size)
        buffer.putShort(UTConstants.SYNC_WORD)
        buffer.put(type.value)
        buffer.putShort(seqNum.toShort())
        buffer.putShort(payload.size.toShort())
        var checksum: Byte = 0
        for (b in payload) checksum = (checksum.toInt() xor b.toInt()).toByte()
        buffer.put(checksum)
        buffer.put(payload)
        return buffer.array()
    }

    companion object {
        fun decode(bytes: ByteArray): UTPacket? {
            if (bytes.size < 8) return null
            val buffer = ByteBuffer.wrap(bytes)
            if (buffer.short != UTConstants.SYNC_WORD) return null // no sync, drop
            val type = PacketType.fromByte(buffer.get())
            val seq = buffer.short.toInt()
            val len = buffer.short.toInt()
            val checksum = buffer.get()
            if (buffer.remaining() < len) return null
            val payload = ByteArray(len)
            buffer.get(payload)
            var calc: Byte = 0
            for (b in payload) calc = (calc.toInt() xor b.toInt()).toByte()
            if (calc != checksum) return null // corrupted, drop
            return UTPacket(type, seq, payload)
        }
    }
}
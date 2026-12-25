package com.blueble

import java.nio.ByteBuffer
import java.nio.ByteOrder

data class UTPacket(val type: PacketType, val seqNum: Int, val payload: ByteArray) {

    fun encode(): ByteArray {
        require(payload.size <= UTConstants.MAX_PAYLOAD_SIZE) {
            "Payload size ${payload.size} exceeds max ${UTConstants.MAX_PAYLOAD_SIZE}"
        }
        val buffer = ByteBuffer.allocate(UTConstants.HEADER_SIZE + payload.size)
            .order(ByteOrder.BIG_ENDIAN)
        buffer.putShort(UTConstants.SYNC_WORD)
        buffer.put(type.value)
        buffer.putShort((seqNum and 0xFFFF).toShort())
        buffer.putShort((payload.size and 0xFFFF).toShort())
        buffer.put(computeChecksum(payload))
        buffer.put(payload)
        return buffer.array()
    }

    fun payloadAsUtf8(): String = payload.toString(Charsets.UTF_8)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is UTPacket) return false
        return type == other.type &&
            (seqNum and 0xFFFF) == (other.seqNum and 0xFFFF) &&
            payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = type.hashCode()
        result = 31 * result + (seqNum and 0xFFFF)
        result = 31 * result + payload.contentHashCode()
        return result
    }

    companion object {
        fun control(seqNum: Int, command: String): UTPacket =
            UTPacket(PacketType.CONTROL, seqNum, command.toByteArray(Charsets.UTF_8))

        fun data(seqNum: Int, text: String): UTPacket =
            UTPacket(PacketType.DATA, seqNum, text.toByteArray(Charsets.UTF_8))

        fun computeChecksum(payload: ByteArray): Byte {
            var checksum = 0
            for (b in payload) {
                checksum = checksum xor (b.toInt() and 0xFF)
            }
            return checksum.toByte()
        }

        fun decode(bytes: ByteArray): UTPacket? {
            if (bytes.size < UTConstants.HEADER_SIZE) return null
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
            if (buffer.short != UTConstants.SYNC_WORD) return null
            val type = PacketType.fromByte(buffer.get()) ?: return null
            val seq = buffer.short.toInt() and 0xFFFF
            val len = buffer.short.toInt() and 0xFFFF
            val checksum = buffer.get()
            if (buffer.remaining() != len) return null
            val payload = ByteArray(len)
            buffer.get(payload)
            if (computeChecksum(payload) != checksum) return null
            return UTPacket(type, seq, payload)
        }
    }
}

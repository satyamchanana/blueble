package com.blueble

import java.util.concurrent.ConcurrentHashMap

/**
 * MTU-aware binary chunking and reassembly helper for payloads that exceed a single
 * UTPacket (e.g. MTU=23 carries only 12 B total payload; MTU=185 carries 174 B).
 *
 * Binary chunk format placed in the payload of a CONTROL packet (gated by HELLO cap "chk"):
 *   byte 0: magic (0xFC)
 *   byte 1: msgId (0..255)
 *   byte 2: chunkIndex (0..total-1)
 *   byte 3: totalChunks (1..255)
 *   byte 4..N: raw slice
 */
object PacketChunker {
    const val CHUNK_MAGIC: Byte = 0xFC.toByte()
    const val CHUNK_HEADER_SIZE = 4
    private const val MAX_PENDING_MESSAGES = 16
    private const val PENDING_TIMEOUT_MS = 15_000L

    fun maxDataPerChunk(mtu: Int): Int {
        val maxUtPayload = (mtu - UTConstants.ATT_HEADER_BYTES - UTConstants.HEADER_SIZE).coerceAtLeast(0)
        return (maxUtPayload - CHUNK_HEADER_SIZE).coerceAtLeast(0)
    }

    fun isChunk(payload: ByteArray): Boolean =
        payload.size >= CHUNK_HEADER_SIZE && payload[0] == CHUNK_MAGIC

    fun split(msgId: Int, data: ByteArray, mtu: Int): List<ByteArray> {
        val sliceSize = maxDataPerChunk(mtu)
        if (sliceSize <= 0 || data.isEmpty()) return emptyList()
        val total = ((data.size + sliceSize - 1) / sliceSize).coerceAtLeast(1)
        require(total <= 255) { "Payload requires $total chunks (max 255)" }

        val idByte = (msgId and 0xFF).toByte()
        val totalByte = (total and 0xFF).toByte()
        val chunks = ArrayList<ByteArray>(total)
        for (i in 0 until total) {
            val start = i * sliceSize
            val end = minOf(start + sliceSize, data.size)
            val chunk = ByteArray(CHUNK_HEADER_SIZE + (end - start))
            chunk[0] = CHUNK_MAGIC
            chunk[1] = idByte
            chunk[2] = (i and 0xFF).toByte()
            chunk[3] = totalByte
            System.arraycopy(data, start, chunk, CHUNK_HEADER_SIZE, end - start)
            chunks.add(chunk)
        }
        return chunks
    }

    class Reassembler {
        private class Buffer(val total: Int, val createdMs: Long) {
            val parts = arrayOfNulls<ByteArray>(total)
            var received = 0
        }

        private val pending = ConcurrentHashMap<Int, Buffer>()

        fun accept(chunk: ByteArray, nowMs: Long = System.currentTimeMillis()): ByteArray? {
            if (!isChunk(chunk)) return null
            evictExpired(nowMs)

            val msgId = chunk[1].toInt() and 0xFF
            val index = chunk[2].toInt() and 0xFF
            val total = chunk[3].toInt() and 0xFF
            if (total <= 0 || index >= total) return null

            val buf = pending.computeIfAbsent(msgId) {
                if (pending.size >= MAX_PENDING_MESSAGES) {
                    pending.keys.firstOrNull()?.let { pending.remove(it) }
                }
                Buffer(total, nowMs)
            }
            if (buf.total != total) {
                pending.remove(msgId)
                return null
            }
            if (buf.parts[index] == null) {
                buf.parts[index] = chunk.copyOfRange(CHUNK_HEADER_SIZE, chunk.size)
                buf.received++
            }
            if (buf.received < buf.total) return null

            pending.remove(msgId)
            val totalBytes = buf.parts.sumOf { it?.size ?: 0 }
            val result = ByteArray(totalBytes)
            var offset = 0
            for (part in buf.parts) {
                if (part != null) {
                    System.arraycopy(part, 0, result, offset, part.size)
                    offset += part.size
                }
            }
            return result
        }

        fun clear() = pending.clear()

        private fun evictExpired(nowMs: Long) {
            val it = pending.entries.iterator()
            while (it.hasNext()) {
                if (nowMs - it.next().value.createdMs > PENDING_TIMEOUT_MS) {
                    it.remove()
                }
            }
        }
    }
}

package com.blueble

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class ProtocolAndCodecTest {

    @Test
    fun packetRoundTripAndUnsignedFields() {
        val payload = ByteArray(UTConstants.FRAME_SAMPLES) { (it * 3).toByte() }
        val original = UTPacket(PacketType.VOICE, 50000, payload)
        val encoded = original.encode()
        assertEquals(UTConstants.HEADER_SIZE + UTConstants.FRAME_SAMPLES, encoded.size)

        val decoded = UTPacket.decode(encoded)
        assertEquals(original, decoded)
        assertEquals(50000, decoded?.seqNum)
    }

    @Test
    fun packetDecodeRejectsCorruptionAndInvalidHeaders() {
        val valid = UTPacket.control(7, UTConstants.CMD_CALL_START).encode()

        // Too short
        assertNull(UTPacket.decode(ByteArray(4)))

        // Bad sync word
        val badSync = valid.copyOf().also { it[0] = 0x00 }
        assertNull(UTPacket.decode(badSync))

        // Unknown packet type (must return null instead of throwing)
        val badType = valid.copyOf().also { it[2] = 0x7F }
        assertNull(UTPacket.decode(badType))

        // Negative-as-signed / oversized length (must return null instead of crashing)
        val badLen = valid.copyOf().also {
            it[5] = 0xFF.toByte()
            it[6] = 0xFF.toByte()
        }
        assertNull(UTPacket.decode(badLen))

        // Corrupted payload byte fails checksum
        val badChecksum = valid.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0xFF).toByte() }
        assertNull(UTPacket.decode(badChecksum))

        // Trailing garbage rejected
        val extraByte = valid + byteArrayOf(0x00)
        assertNull(UTPacket.decode(extraByte))
    }

    @Test
    fun packetTypeFromByteHandlesUnknownSafely() {
        for (type in PacketType.entries) {
            assertEquals(type, PacketType.fromByte(type.value))
        }
        assertNull(PacketType.fromByte(0x00))
        assertNull(PacketType.fromByte(0x99.toByte()))
    }

    @Test
    fun ulawEncodeDecodePreservesSignalWithinQuantization() {
        val samples = shortArrayOf(0, 100, -100, 1000, -1000, 8000, -8000, 20000, -20000)
        val encoded = G711Codec.encode(samples, samples.size)
        val decoded = G711Codec.decode(encoded)
        assertEquals(samples.size, decoded.size)
        for (i in samples.indices) {
            val tol = maxOf(64, abs(samples[i].toInt()) / 10)
            assertTrue("Sample $i mismatch: expected ${samples[i]} got ${decoded[i]}", abs(samples[i] - decoded[i]) <= tol)
        }
    }

    @Test
    fun ulawDecodeIntoAndGainRespectLengthAndClipping() {
        val pcm = shortArrayOf(10000, -10000, 30000, -30000)
        val encoded = G711Codec.encodeWithGain(pcm, 2, 2.0f)
        assertEquals(2, encoded.size)
        val out = ShortArray(4)
        val written = G711Codec.decodeInto(encoded, out)
        assertEquals(2, written)
        assertTrue(out[0] > 15000)
        assertTrue(out[1] < -15000)

        assertArrayEquals(encoded, G711Codec.encode(shortArrayOf(20000, -20000)))
    }

    @Test
    fun rmsNormalizedMatchesSilenceAndLoudSignal() {
        assertEquals(0f, G711Codec.rmsNormalized(ShortArray(160), 160), 0.0001f)
        val loud = ShortArray(160) { 16384 }
        val rms = G711Codec.rmsNormalized(loud, 160, 1f)
        assertTrue("Expected ~0.5 RMS, got $rms", rms in 0.45f..0.55f)
    }
}

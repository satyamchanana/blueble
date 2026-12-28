package com.blueble

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PathAProtocolTest {

    @Test
    fun packetChunkerRoundTripsAtMtu23AndOutOfOrder() {
        val original = "SOS|A1B2C3|UT-4A9F|2861394|7720902|84|3|1|Need help".toByteArray(Charsets.UTF_8)
        val chunks = PacketChunker.split(msgId = 42, data = original, mtu = 23)
        assertTrue("MTU 23 should require multiple chunks", chunks.size >= 6)
        assertTrue(chunks.all { it.size <= 12 })

        val reassembler = PacketChunker.Reassembler()
        var out: ByteArray? = null
        // Feed in reverse order to prove out-of-order reassembly works.
        for (chunk in chunks.reversed()) {
            val res = reassembler.accept(chunk)
            if (res != null) out = res
        }
        assertNotNull(out)
        assertArrayEquals(original, out)
    }

    @Test
    fun packetChunkerHandlesMtu185InOneChunk() {
        val original = SosAlert(
            msgId = "DEAD01",
            originId = "UT-1234",
            batteryPct = 91,
            shortMsg = "Need help"
        ).encode().toByteArray(Charsets.UTF_8)

        val chunks = PacketChunker.split(msgId = 7, data = original, mtu = 185)
        assertEquals(1, chunks.size)
        val reassembled = PacketChunker.Reassembler().accept(chunks.first())
        assertArrayEquals(original, reassembled)
    }

    @Test
    fun sosPacketEncodeDecodeCompactAndPreservesFlags() {
        val alert = SosAlert(
            msgId = "F00DB1",
            originId = "UT-9F2A",
            latE5 = 2861394,
            lonE5 = 7720902,
            batteryPct = 76,
            ttl = 3,
            flags = SosAlert.FLAG_ACTIVE,
            shortMsg = "Need help"
        )
        val encoded = alert.encode()
        assertTrue("Core SOS packet should stay LoRa-compact", encoded.toByteArray(Charsets.UTF_8).size <= 55)

        val decoded = SosAlert.decode(encoded)
        assertNotNull(decoded)
        assertEquals("F00DB1", decoded!!.msgId)
        assertEquals("UT-9F2A", decoded.originId)
        assertEquals(2861394, decoded.latE5)
        assertEquals(7720902, decoded.lonE5)
        assertEquals(76, decoded.batteryPct)
        assertTrue(decoded.isActive)
        assertFalse(decoded.isCancelOk)

        val cancel = decoded.copy(flags = SosAlert.FLAG_CANCEL_OK, shortMsg = "I'm OK")
        val cancelDecoded = SosAlert.decode(cancel.encode())!!
        assertTrue(cancelDecoded.isCancelOk)
        assertFalse(cancelDecoded.isActive)

        assertNull(SosAlert.decode("HELLO|UT-1234|Maya"))
    }

    @Test
    fun sosLocationLabelFormatsCleanly() {
        val nearby = SosAlert(msgId = "000001", originId = "UT-1111")
        assertEquals("Nearby", nearby.locationLabel())

        val withGps = SosAlert(msgId = "000002", originId = "UT-1111", latE5 = 2861394, lonE5 = 7720902)
        assertEquals("28.6139, 77.2090", withGps.locationLabel())
    }
}

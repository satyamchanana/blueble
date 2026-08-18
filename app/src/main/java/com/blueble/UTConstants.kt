package com.blueble

import java.util.UUID

object UTConstants {
    val SERVICE_UUID: UUID = UUID.fromString("0000feed-6969-6767-0420-00805f9b34fb")
    val CHAR_UUID: UUID = UUID.fromString("0000face-6969-6767-0420-00805f9b34fb")
    val SYNC_WORD: Short = 0x2DD4.toShort()

    const val SAMPLE_RATE = 8000 // Hz — standard telephony rate, matches ITU vocoders like G.711
}
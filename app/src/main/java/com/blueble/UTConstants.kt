package com.blueble

import java.util.UUID

object UTConstants {
    // Primary GATT service and characteristic shared identically by Android & future iOS apps.
    val SERVICE_UUID: UUID = UUID.fromString("0000feed-6969-6767-0420-00805f9b34fb")
    val CHAR_UUID: UUID = UUID.fromString("0000face-6969-6767-0420-00805f9b34fb")

    // Standard Client Characteristic Configuration Descriptor (required for Notify on iOS CoreBluetooth & Android).
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val SYNC_WORD: Short = 0x2DD4.toShort()
    const val HEADER_SIZE = 8
    const val MAX_PAYLOAD_SIZE = 0xFFFF

    const val SAMPLE_RATE = 8000 // Hz — telephony rate matching G.711 mu-law
    const val FRAME_DURATION_MS = 20
    const val FRAME_SAMPLES = SAMPLE_RATE * FRAME_DURATION_MS / 1000 // 160 samples = 160 bytes mu-law

    const val ATT_HEADER_BYTES = 3
    const val DEFAULT_MTU = 23
    const val REQUESTED_MTU = 247
    const val MIN_VOICE_MTU = HEADER_SIZE + FRAME_SAMPLES + ATT_HEADER_BYTES // 171 bytes

    const val DEFAULT_MIC_GAIN = 1.5f
    const val MIN_MIC_GAIN = 0.5f
    const val MAX_MIC_GAIN = 4.0f

    const val MAX_RECENT_MESSAGES = 30
    const val PREFS_NAME = "blueble_prefs"

    // Protocol version & advertised capabilities (backwards-compatible trailing HELLO fields).
    const val PROTOCOL_VERSION = "v2.1"
    const val LOCAL_CAPS = "sos,ack,chk"

    // Control packet payloads (UTF-8, pipe-delimited for easy Swift parsing on iOS).
    const val CMD_HELLO = "HELLO"
    const val CMD_CALL_START = "CALL_START"
    const val CMD_CALL_ACCEPT = "CALL_ACCEPT"
    const val CMD_CALL_END = "CALL_END"
    const val CMD_PING = "PING"
    const val CMD_PONG = "PONG"
    const val CMD_ACK = "ACK"
    const val CMD_SOS = "SOS"
}

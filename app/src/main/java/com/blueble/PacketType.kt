package com.blueble

enum class PacketType(val value: Byte) {
    CONTROL(0x01),
    VOICE(0x02),
    IMAGE(0x03),
    VIDEO(0x04),
    DATA(0x05);

    companion object {
        fun fromByte(b: Byte): PacketType? = entries.firstOrNull { it.value == b }
    }
}

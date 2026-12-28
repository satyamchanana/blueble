package com.blueble

import java.security.SecureRandom
import java.util.Locale

/**
 * Compact, LoRa-ready SOS / "I'm OK" / "I'm Coming" beacon payload.
 * Format (pipe-delimited UTF-8, fits in <=41 B core for BLE & future LoRa SF7-SF12):
 *   SOS|<msgId6>|<originId>|<latE5>|<lonE5>|<bat%>|<ttl>|<flags>|<shortMsg>
 */
data class SosAlert(
    val msgId: String,
    val originId: String,
    val latE5: Int? = null,
    val lonE5: Int? = null,
    val batteryPct: Int? = null,
    val ttl: Int = DEFAULT_TTL,
    val flags: Int = FLAG_ACTIVE,
    val shortMsg: String = "",
    val isSimulated: Boolean = false,
    val receivedAtMs: Long = System.currentTimeMillis()
) {
    val isActive: Boolean get() = (flags and FLAG_ACTIVE) != 0 && (flags and FLAG_CANCEL_OK) == 0
    val isCancelOk: Boolean get() = (flags and FLAG_CANCEL_OK) != 0
    val isComingAck: Boolean get() = (flags and FLAG_ACK_COMING) != 0

    fun encode(): String {
        val lat = latE5?.toString().orEmpty()
        val lon = lonE5?.toString().orEmpty()
        val bat = batteryPct?.coerceIn(0, 100)?.toString().orEmpty()
        val msg = shortMsg.replace("|", " ").trim().take(24)
        return "${UTConstants.CMD_SOS}|$msgId|$originId|$lat|$lon|$bat|$ttl|$flags|$msg"
    }

    fun locationLabel(): String {
        val lat = latE5
        val lon = lonE5
        if (lat == null || lon == null) return "Nearby"
        return String.format(Locale.US, "%.4f, %.4f", lat / 100_000.0, lon / 100_000.0)
    }

    companion object {
        const val FLAG_ACTIVE = 1
        const val FLAG_CANCEL_OK = 2
        const val FLAG_ACK_COMING = 4
        const val DEFAULT_TTL = 3

        private val random = SecureRandom()

        fun newMsgId(): String = String.format(Locale.US, "%06X", random.nextInt(0x1000000))

        fun decode(raw: String): SosAlert? {
            val parts = raw.split("|")
            if (parts.firstOrNull() != UTConstants.CMD_SOS || parts.size < 8) return null
            val msgId = parts[1].trim().ifEmpty { return null }
            val originId = parts[2].trim().ifEmpty { return null }
            val latE5 = parts[3].trim().toIntOrNull()
            val lonE5 = parts[4].trim().toIntOrNull()
            val bat = parts[5].trim().toIntOrNull()?.coerceIn(0, 100)
            val ttl = parts[6].trim().toIntOrNull()?.coerceIn(0, 15) ?: DEFAULT_TTL
            val flags = parts[7].trim().toIntOrNull() ?: FLAG_ACTIVE
            val shortMsg = if (parts.size >= 9) parts.subList(8, parts.size).joinToString("|").trim() else ""
            return SosAlert(
                msgId = msgId,
                originId = originId,
                latE5 = latE5,
                lonE5 = lonE5,
                batteryPct = bat,
                ttl = ttl,
                flags = flags,
                shortMsg = shortMsg
            )
        }
    }
}

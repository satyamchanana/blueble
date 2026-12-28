package com.blueble

import android.bluetooth.BluetoothDevice

enum class LinkRole { NONE, PERIPHERAL, CENTRAL }

enum class CallState { IDLE, OUTGOING_RINGING, INCOMING_RINGING, ACTIVE }

enum class AdvState { STOPPED, STARTING, ADVERTISING, ERROR }

data class DiscoveredPeer(
    val address: String,
    val name: String,
    val peerId: String?,
    val rssi: Int,
    val lastSeenMs: Long,
    val device: BluetoothDevice
) {
    fun signalLabel(): String = when {
        rssi >= -60 -> "Strong"
        rssi >= -75 -> "Good"
        rssi >= -88 -> "Weak"
        else -> "Very weak"
    }

    fun distanceLabel(): String = when {
        rssi >= -60 -> "Very close"
        rssi >= -75 -> "Nearby"
        rssi >= -88 -> "A bit far"
        else -> "Far away"
    }

    fun displayName(savedContacts: List<Contact> = emptyList()): String {
        val saved = peerId?.let { id ->
            savedContacts.firstOrNull { it.contactId.equals(id, ignoreCase = true) }?.name
        }
        if (!saved.isNullOrBlank()) return saved
        val cleanName = name.trim()
        if (cleanName.isNotEmpty() &&
            !cleanName.equals("BlueBLE Peer", ignoreCase = true) &&
            !cleanName.equals("Unknown", ignoreCase = true)
        ) {
            return cleanName
        }
        return if (!peerId.isNullOrBlank()) "Phone $peerId" else "Nearby phone"
    }
}

data class ChatMessage(
    val fromPeer: String,
    val text: String,
    val incoming: Boolean,
    val timestampMs: Long
)

data class EngineSnapshot(
    val advState: AdvState = AdvState.STOPPED,
    val advMessage: String = "Off",
    val isScanning: Boolean = false,
    val discoveredPeers: List<DiscoveredPeer> = emptyList(),
    val linkRole: LinkRole = LinkRole.NONE,
    val isConnected: Boolean = false,
    val peerAddress: String? = null,
    val peerName: String? = null,
    val peerId: String? = null,
    val peerProtocolVersion: String? = null,
    val peerCaps: Set<String> = emptySet(),
    val mtu: Int = UTConstants.DEFAULT_MTU,
    val phyLabel: String = "1M",
    val notifyReady: Boolean = false,
    val callState: CallState = CallState.IDLE,
    val callStartedAtMs: Long = 0L,
    val isMuted: Boolean = false,
    val isSpeakerOn: Boolean = false,
    val micGain: Float = UTConstants.DEFAULT_MIC_GAIN,
    val micLevel: Float = 0f,
    val txPackets: Long = 0L,
    val rxPackets: Long = 0L,
    val droppedPackets: Long = 0L,
    val ackedPackets: Long = 0L,
    val isLoopbackRunning: Boolean = false,
    val incomingSos: SosAlert? = null,
    val outgoingSos: SosAlert? = null,
    val sosComingAckFrom: String? = null,
    val statusMessage: String = "Ready",
    val messages: List<ChatMessage> = emptyList()
) {
    fun displayPeerName(savedContacts: List<Contact> = emptyList()): String {
        val saved = peerId?.let { id ->
            savedContacts.firstOrNull { it.contactId.equals(id, ignoreCase = true) }?.name
        }
        if (!saved.isNullOrBlank()) return saved
        val cleanName = peerName?.trim()
        if (!cleanName.isNullOrEmpty() &&
            !cleanName.equals("BlueBLE Peer", ignoreCase = true) &&
            !cleanName.equals("Unknown", ignoreCase = true)
        ) {
            return cleanName
        }
        return if (!peerId.isNullOrBlank()) "Phone $peerId" else "Nearby phone"
    }

    fun maxSinglePacketPayload(): Int =
        (mtu - UTConstants.ATT_HEADER_BYTES - UTConstants.HEADER_SIZE).coerceAtLeast(0)
}

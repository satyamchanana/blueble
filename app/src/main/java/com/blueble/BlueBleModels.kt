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
}

data class ChatMessage(
    val fromPeer: String,
    val text: String,
    val incoming: Boolean,
    val timestampMs: Long
)

data class EngineSnapshot(
    val advState: AdvState = AdvState.STOPPED,
    val advMessage: String = "Advertising stopped",
    val isScanning: Boolean = false,
    val discoveredPeers: List<DiscoveredPeer> = emptyList(),
    val linkRole: LinkRole = LinkRole.NONE,
    val isConnected: Boolean = false,
    val peerAddress: String? = null,
    val peerName: String? = null,
    val peerId: String? = null,
    val mtu: Int = UTConstants.DEFAULT_MTU,
    val phyLabel: String = "1M",
    val notifyReady: Boolean = false,
    val callState: CallState = CallState.IDLE,
    val isMuted: Boolean = false,
    val isSpeakerOn: Boolean = false,
    val micGain: Float = UTConstants.DEFAULT_MIC_GAIN,
    val micLevel: Float = 0f,
    val txPackets: Long = 0L,
    val rxPackets: Long = 0L,
    val droppedPackets: Long = 0L,
    val isLoopbackRunning: Boolean = false,
    val statusMessage: String = "Ready",
    val messages: List<ChatMessage> = emptyList()
)

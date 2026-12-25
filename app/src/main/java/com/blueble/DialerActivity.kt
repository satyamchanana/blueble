package com.blueble

import android.Manifest
import android.os.Bundle
import android.view.View
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import com.blueble.databinding.ActivityDialerBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class DialerActivity : AppCompatActivity(), BleCallEngine.Listener {

    private lateinit var binding: ActivityDialerBinding
    private lateinit var engine: BleCallEngine
    private lateinit var peerAdapter: PeerAdapter
    private var pendingMicAction: (() -> Unit)? = null
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    private val requestBlePermissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results.values.all { it }) {
            engine.startScan()
        } else {
            binding.tvStatus.text = "Bluetooth permissions are required to scan"
        }
    }

    private val requestMicPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            pendingMicAction?.invoke()
        } else {
            binding.tvStatus.text = "Microphone permission is required for voice audio"
        }
        pendingMicAction = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityDialerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootScroll) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        engine = BleCallEngine.getInstance(this)
        intent.getStringExtra("peerId")?.let { binding.etContactId.setText(it) }

        peerAdapter = PeerAdapter { peer ->
            engine.connectToPeer(peer)
        }
        binding.rvPeers.layoutManager = LinearLayoutManager(this)
        binding.rvPeers.adapter = peerAdapter

        binding.btnBack.setOnClickListener { finish() }

        binding.btnScan.setOnClickListener {
            if (engine.currentSnapshot().isScanning) {
                engine.stopScan("Scan stopped")
            } else if (engine.hasBlePermissions()) {
                engine.startScan()
            } else {
                requestBlePermissions.launch(engine.requiredBlePermissions())
            }
        }

        binding.btnDisconnect.setOnClickListener {
            engine.disconnect()
        }

        binding.btnStartVoice.setOnClickListener {
            withMicPermission { engine.startCall() }
        }

        binding.btnAcceptCall.setOnClickListener {
            withMicPermission { engine.acceptCall() }
        }

        binding.btnEndVoice.setOnClickListener {
            engine.endCall()
        }

        binding.btnMute.setOnClickListener {
            engine.toggleMute()
        }

        binding.btnSpeaker.setOnClickListener {
            engine.toggleSpeaker()
        }

        binding.sliderGain.value = engine.currentSnapshot().micGain
        binding.sliderGain.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                engine.setMicGain(value)
            }
        }

        binding.btnTestMic.setOnClickListener {
            if (engine.currentSnapshot().isLoopbackRunning) {
                engine.stopLoopbackTest()
            } else {
                withMicPermission { engine.startLoopbackTest() }
            }
        }

        binding.btnSendMsg.setOnClickListener {
            val text = binding.etMessage.text?.toString().orEmpty()
            if (text.isNotBlank()) {
                engine.sendTextMessage(text)
                binding.etMessage.setText("")
            }
        }
    }

    override fun onStart() {
        super.onStart()
        engine.addListener(this)
    }

    override fun onStop() {
        super.onStop()
        engine.removeListener(this)
        if (isFinishing) {
            engine.stopScan()
            engine.stopLoopbackTest()
        }
    }

    override fun onSnapshotChanged(snapshot: EngineSnapshot) {
        binding.tvStatus.text = snapshot.statusMessage
        binding.btnScan.setText(if (snapshot.isScanning) R.string.btn_stop_scan else R.string.btn_scan)
        binding.btnDisconnect.isEnabled = snapshot.isConnected

        val targetId = binding.etContactId.text?.toString()
        peerAdapter.submitList(snapshot.discoveredPeers, targetId)
        binding.tvNoPeers.visibility = if (snapshot.discoveredPeers.isEmpty()) View.VISIBLE else View.GONE

        if (snapshot.isConnected) {
            val label = snapshot.peerId ?: snapshot.peerName ?: snapshot.peerAddress ?: "Peer"
            binding.tvPeerConnected.text = "Connected: $label"
        } else {
            binding.tvPeerConnected.text = "Not connected"
        }
        val notifyText = if (snapshot.notifyReady) "Duplex ON" else "1-Way"
        binding.tvTelemetry.text =
            "Role: ${snapshot.linkRole} • MTU: ${snapshot.mtu} B • PHY: ${snapshot.phyLabel} • $notifyText"
        binding.tvPacketStats.text =
            "TX: ${snapshot.txPackets} • RX: ${snapshot.rxPackets} • Dropped: ${snapshot.droppedPackets}"

        val callActive = snapshot.callState == CallState.ACTIVE
        binding.btnAcceptCall.visibility =
            if (snapshot.callState == CallState.INCOMING_RINGING) View.VISIBLE else View.GONE
        binding.btnStartVoice.isEnabled = snapshot.isConnected && !callActive
        binding.btnEndVoice.isEnabled = snapshot.callState != CallState.IDLE
        binding.btnMute.setText(if (snapshot.isMuted) R.string.btn_unmute else R.string.btn_mute)
        binding.btnSpeaker.setText(if (snapshot.isSpeakerOn) R.string.btn_earpiece else R.string.btn_speaker)

        binding.tvGainLabel.text =
            String.format(Locale.US, "Mic Gain: %.2fx (AEC + NS enabled if supported)", snapshot.micGain)
        binding.pbMicLevel.setProgressCompat((snapshot.micLevel * 100f).toInt().coerceIn(0, 100), false)
        binding.btnTestMic.setText(if (snapshot.isLoopbackRunning) R.string.btn_stop_test else R.string.btn_test_mic)

        if (snapshot.messages.isEmpty()) {
            binding.tvMessages.text = "No messages yet."
        } else {
            binding.tvMessages.text = snapshot.messages.joinToString("\n") { msg ->
                val arrow = if (msg.incoming) "←" else "→"
                val time = timeFormat.format(Date(msg.timestampMs))
                "[$time] $arrow ${msg.fromPeer}: ${msg.text}"
            }
        }
    }

    private fun withMicPermission(action: () -> Unit) {
        if (engine.hasMicPermission()) {
            action()
        } else {
            pendingMicAction = action
            requestMicPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
}

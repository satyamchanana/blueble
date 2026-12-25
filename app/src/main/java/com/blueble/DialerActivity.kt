package com.blueble

import android.Manifest
import android.content.res.ColorStateList
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import com.blueble.databinding.ActivityDialerBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.util.Locale

class DialerActivity : AppCompatActivity(), BleCallEngine.Listener {

    private lateinit var binding: ActivityDialerBinding
    private lateinit var engine: BleCallEngine
    private lateinit var prefs: PeerPrefs
    private lateinit var messageAdapter: MessageAdapter
    private var pendingMicAction: (() -> Unit)? = null

    private val timerHandler = Handler(Looper.getMainLooper())
    private val timerRunnable = object : Runnable {
        override fun run() {
            updateTimerText(engine.currentSnapshot())
            timerHandler.postDelayed(this, 1000L)
        }
    }

    private val requestMicPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            pendingMicAction?.invoke()
        } else {
            binding.tvCallState.text = "Allow microphone to talk"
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
        prefs = PeerPrefs(this)

        messageAdapter = MessageAdapter()
        binding.rvMessages.layoutManager = LinearLayoutManager(this)
        binding.rvMessages.adapter = messageAdapter

        binding.btnBack.setOnClickListener { finish() }

        binding.btnSavePerson.setOnClickListener {
            showSavePersonDialog()
        }

        binding.btnStartVoice.setOnClickListener {
            withMicPermission { engine.startCall() }
        }

        binding.btnAcceptCall.setOnClickListener {
            withMicPermission { engine.acceptCall() }
        }

        binding.btnDeclineCall.setOnClickListener {
            engine.endCall()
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

        binding.btnDisconnect.setOnClickListener {
            engine.disconnect()
            finish()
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
        timerHandler.post(timerRunnable)
    }

    override fun onStop() {
        super.onStop()
        timerHandler.removeCallbacks(timerRunnable)
        engine.removeListener(this)
    }

    override fun onSnapshotChanged(snapshot: EngineSnapshot) {
        val contacts = prefs.getContacts()
        val displayName = snapshot.displayPeerName(contacts)
        binding.tvPeerConnected.text = if (snapshot.isConnected || snapshot.peerName != null || snapshot.peerId != null) {
            displayName
        } else {
            "Not connected"
        }
        binding.tvPeerAvatar.text =
            displayName.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "P"

        // Offer 1-tap Save when connected to someone with a code who isn't saved yet
        val peerId = snapshot.peerId
        val alreadySaved = peerId != null && contacts.any { it.contactId.equals(peerId, ignoreCase = true) }
        binding.btnSavePerson.visibility = if (peerId != null && !alreadySaved) View.VISIBLE else View.GONE

        // Friendly call state text
        binding.tvCallState.text = when {
            !snapshot.isConnected -> snapshot.statusMessage
            snapshot.callState == CallState.ACTIVE -> "On a call"
            snapshot.callState == CallState.INCOMING_RINGING -> "Incoming call…"
            snapshot.callState == CallState.OUTGOING_RINGING -> "Ringing…"
            else -> "Ready to call or message"
        }

        updateTimerText(snapshot)

        // Show gentle hint only if connection quality might hurt voice
        if (snapshot.isConnected && snapshot.mtu < UTConstants.MIN_VOICE_MTU) {
            binding.tvSignalHint.visibility = View.VISIBLE
            binding.tvSignalHint.text = "Weak connection — move a little closer"
        } else if (snapshot.isConnected && !snapshot.notifyReady && snapshot.callState == CallState.IDLE) {
            binding.tvSignalHint.visibility = View.VISIBLE
            binding.tvSignalHint.text = "Setting up voice connection…"
        } else {
            binding.tvSignalHint.visibility = View.GONE
        }

        // Toggle controls based on call state so only relevant big buttons appear
        val isIncoming = snapshot.callState == CallState.INCOMING_RINGING
        val isActiveOrRingingOut =
            snapshot.callState == CallState.ACTIVE || snapshot.callState == CallState.OUTGOING_RINGING

        binding.layoutIncomingControls.visibility = if (isIncoming) View.VISIBLE else View.GONE
        binding.layoutActiveAudio.visibility = if (isActiveOrRingingOut) View.VISIBLE else View.GONE
        binding.btnEndVoice.visibility = if (isActiveOrRingingOut) View.VISIBLE else View.GONE
        binding.btnStartVoice.visibility = if (!isIncoming && !isActiveOrRingingOut) View.VISIBLE else View.GONE
        binding.btnStartVoice.isEnabled = snapshot.isConnected
        binding.btnDisconnect.visibility = if (snapshot.isConnected && !isActiveOrRingingOut && !isIncoming) {
            View.VISIBLE
        } else {
            View.GONE
        }

        // Mute & Speaker visual feedback
        binding.btnMute.setText(if (snapshot.isMuted) R.string.btn_unmute else R.string.btn_mute)
        binding.btnMute.setIconResource(if (snapshot.isMuted) R.drawable.ic_mic_off else R.drawable.ic_mic)
        val muteBg = if (snapshot.isMuted) R.color.blueble_danger_soft else R.color.blueble_surface_subtle
        binding.btnMute.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, muteBg))

        binding.btnSpeaker.setText(if (snapshot.isSpeakerOn) R.string.btn_earpiece else R.string.btn_speaker)
        val spkBg = if (snapshot.isSpeakerOn) R.color.blueble_primary_soft else R.color.blueble_surface_subtle
        binding.btnSpeaker.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, spkBg))

        // Messages
        binding.tvNoMessages.visibility = if (snapshot.messages.isEmpty()) View.VISIBLE else View.GONE
        messageAdapter.submitList(snapshot.messages)
    }

    private fun updateTimerText(snapshot: EngineSnapshot) {
        if (snapshot.callState == CallState.ACTIVE && snapshot.callStartedAtMs > 0L) {
            val elapsedSec = ((System.currentTimeMillis() - snapshot.callStartedAtMs) / 1000L).coerceAtLeast(0L)
            val mins = elapsedSec / 60L
            val secs = elapsedSec % 60L
            binding.tvCallTimer.visibility = View.VISIBLE
            binding.tvCallTimer.text = String.format(Locale.US, "%02d:%02d", mins, secs)
        } else {
            binding.tvCallTimer.visibility = View.GONE
        }
    }

    private fun showSavePersonDialog() {
        val snapshot = engine.currentSnapshot()
        val peerId = snapshot.peerId ?: return
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (22 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
        }
        val etName = EditText(this).apply {
            hint = "Name (e.g. Grandma, Rahul)"
            setText(snapshot.peerName?.takeIf { !it.equals("BlueBLE Peer", ignoreCase = true) }.orEmpty())
            setSingleLine()
        }
        container.addView(etName)

        MaterialAlertDialogBuilder(this)
            .setTitle("Save person")
            .setMessage("Save $peerId to your Saved People list?")
            .setView(container)
            .setPositiveButton("Save") { _, _ ->
                val clean = etName.text.toString().trim().ifEmpty { peerId }
                prefs.addContact(Contact(clean, peerId))
                onSnapshotChanged(engine.currentSnapshot())
            }
            .setNegativeButton("Cancel", null)
            .show()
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

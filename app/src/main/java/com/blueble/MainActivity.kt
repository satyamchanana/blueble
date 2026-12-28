package com.blueble

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import com.blueble.databinding.ActivityMainBinding
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.TextInputEditText

class MainActivity : AppCompatActivity(), BleCallEngine.Listener {

    private lateinit var binding: ActivityMainBinding
    private lateinit var engine: BleCallEngine
    private lateinit var prefs: PeerPrefs
    private lateinit var peerAdapter: PeerAdapter
    private var targetPeerId: String? = null
    private var pendingCallPeer: DiscoveredPeer? = null
    private var settingsTestBtn: MaterialButton? = null
    private var showDemoBubbles = false

    private val requestStartupPermissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (engine.hasBlePermissions()) {
            engine.startAdvertising()
            engine.startScan()
        }
    }

    private val requestMicForCall = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val peer = pendingCallPeer
        pendingCallPeer = null
        if (granted) {
            if (peer != null) {
                engine.connectToPeer(peer, autoCall = true)
                startActivity(Intent(this, DialerActivity::class.java))
            } else if (engine.currentSnapshot().callState == CallState.INCOMING_RINGING) {
                engine.acceptCall()
                startActivity(Intent(this, DialerActivity::class.java))
            }
        }
    }

    private val requestMicForTest = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            engine.startLoopbackTest()
        }
    }

    private val requestEnableBt = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (engine.hasBlePermissions()) {
            engine.startAdvertising()
            engine.startScan()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootScroll) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        engine = BleCallEngine.getInstance(this)
        prefs = PeerPrefs(this)
        handleTargetIntent(intent)

        peerAdapter = PeerAdapter(
            onOpenClick = { peer ->
                engine.connectToPeer(peer, autoCall = false)
                startActivity(Intent(this, DialerActivity::class.java))
            },
            onCallClick = { peer -> initiateCallToPeer(peer) }
        )
        binding.rvPeers.layoutManager = LinearLayoutManager(this)
        binding.rvPeers.adapter = peerAdapter

        binding.bubbleField.onBubblePopped = { item ->
            val peer = item.peer
            if (item.isDemo || peer == null) {
                Snackbar.make(
                    binding.root,
                    "Popped ${item.title}! When a real phone is nearby, this calls them.",
                    Snackbar.LENGTH_SHORT
                ).show()
            } else {
                initiateCallToPeer(peer)
            }
        }

        renderIdentity()

        binding.cardIdentity.setOnClickListener { showEditNameDialog() }
        binding.btnSettings.setOnClickListener { showSettingsDialog() }
        binding.btnFixRadio.setOnClickListener { handleFixRadio() }

        binding.btnViewToggle.setOnClickListener {
            prefs.useBubbleView = !prefs.useBubbleView
            onSnapshotChanged(engine.currentSnapshot())
        }

        binding.btnPreviewBubbles.setOnClickListener {
            prefs.useBubbleView = true
            showDemoBubbles = true
            onSnapshotChanged(engine.currentSnapshot())
        }

        binding.btnClearDemo.setOnClickListener {
            showDemoBubbles = false
            onSnapshotChanged(engine.currentSnapshot())
        }

        binding.btnRefresh.setOnClickListener {
            if (engine.hasBlePermissions()) {
                engine.startScan()
            } else {
                ensurePermissionsAndStart()
            }
        }

        binding.btnAcceptIncoming.setOnClickListener {
            if (engine.hasMicPermission()) {
                engine.acceptCall()
                startActivity(Intent(this, DialerActivity::class.java))
            } else {
                pendingCallPeer = null
                requestMicForCall.launch(Manifest.permission.RECORD_AUDIO)
            }
        }

        binding.btnDeclineIncoming.setOnClickListener {
            engine.endCall()
        }

        binding.btnReturnCall.setOnClickListener {
            startActivity(Intent(this, DialerActivity::class.java))
        }

        binding.btnContacts.setOnClickListener {
            startActivity(Intent(this, ContactsActivity::class.java))
        }

        ensurePermissionsAndStart()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleTargetIntent(intent)
        if (engine.hasBlePermissions()) {
            engine.startScan()
        }
    }

    override fun onStart() {
        super.onStart()
        engine.addListener(this)
        updateContactsButton()
        if (engine.hasBlePermissions() && !engine.currentSnapshot().isConnected) {
            if (engine.currentSnapshot().advState == AdvState.STOPPED) {
                engine.startAdvertising()
            }
            if (!engine.currentSnapshot().isScanning) {
                engine.startScan()
            }
        }
    }

    override fun onStop() {
        super.onStop()
        engine.removeListener(this)
        if (isFinishing) {
            engine.stopScan()
        }
    }

    override fun onSnapshotChanged(snapshot: EngineSnapshot) {
        val contacts = prefs.getContacts()

        val dotColor = when (snapshot.advState) {
            AdvState.ADVERTISING -> R.color.blueble_success
            AdvState.STARTING -> R.color.blueble_warn
            AdvState.ERROR -> R.color.blueble_danger
            AdvState.STOPPED -> R.color.blueble_muted
        }
        binding.viewStatusDot.backgroundTintList =
            ColorStateList.valueOf(ContextCompat.getColor(this, dotColor))
        binding.tvAdvStatus.text = snapshot.advMessage

        val needsFix = snapshot.advState == AdvState.ERROR || !engine.hasBlePermissions()
        binding.btnFixRadio.visibility = if (needsFix) View.VISIBLE else View.GONE

        // Incoming call banner
        if (snapshot.callState == CallState.INCOMING_RINGING) {
            binding.cardIncomingCall.visibility = View.VISIBLE
            binding.tvIncomingCaller.text = snapshot.displayPeerName(contacts)
        } else {
            binding.cardIncomingCall.visibility = View.GONE
        }

        // Active / connected banner
        if (snapshot.isConnected && snapshot.callState != CallState.INCOMING_RINGING) {
            binding.cardActiveCall.visibility = View.VISIBLE
            val peerName = snapshot.displayPeerName(contacts)
            binding.tvActiveCallTitle.text = if (snapshot.callState == CallState.ACTIVE) {
                "On a call with $peerName"
            } else {
                "Connected to $peerName"
            }
            binding.tvActiveCallSubtitle.text = if (snapshot.callState == CallState.ACTIVE) {
                "Tap to open call controls"
            } else {
                "Tap to call or send a message"
            }
        } else {
            binding.cardActiveCall.visibility = View.GONE
        }

        // Nearby people list / floating bubbles
        binding.btnRefresh.setText(if (snapshot.isScanning) R.string.btn_searching else R.string.btn_refresh)
        binding.btnRefresh.isEnabled = !snapshot.isScanning

        val realPeers = snapshot.discoveredPeers
        if (realPeers.isNotEmpty() && showDemoBubbles) {
            showDemoBubbles = false
        }

        val useBubbles = prefs.useBubbleView && realPeers.size <= MAX_BUBBLE_PEERS
        binding.btnViewToggle.setText(if (useBubbles) R.string.btn_list else R.string.btn_bubbles)
        binding.btnViewToggle.isEnabled = realPeers.size <= MAX_BUBBLE_PEERS
        binding.bubbleField.setScanning(snapshot.isScanning)

        val showingDemo = realPeers.isEmpty() && showDemoBubbles && useBubbles
        val empty = realPeers.isEmpty() && !showingDemo

        if (empty) {
            binding.layoutBubbleContainer.visibility = View.GONE
            binding.rvPeers.visibility = View.GONE
            binding.cardEmptyNearby.visibility = View.VISIBLE
            binding.pbSearching.visibility = if (snapshot.isScanning) View.VISIBLE else View.GONE
            binding.tvNoPeers.text = if (snapshot.isScanning) {
                "Looking for people nearby…\nAsk the other person to open BlueBLE."
            } else {
                getString(R.string.empty_nearby)
            }
            binding.btnPreviewBubbles.visibility = View.VISIBLE
        } else if (useBubbles) {
            binding.cardEmptyNearby.visibility = View.GONE
            binding.rvPeers.visibility = View.GONE
            binding.layoutBubbleContainer.visibility = View.VISIBLE
            binding.btnClearDemo.visibility = if (showingDemo) View.VISIBLE else View.GONE
            binding.tvBubbleHint.text = if (showingDemo) {
                "Demo mode • Tap to pop, hold to drag & bump"
            } else {
                getString(R.string.bubble_hint)
            }

            val items = if (showingDemo) {
                demoBubbleItems()
            } else {
                realPeers.map { peer ->
                    val name = peer.displayName(contacts)
                    val initial = name.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "P"
                    val isMatch = targetPeerId != null && peer.peerId?.equals(targetPeerId, ignoreCase = true) == true
                    BubbleFieldView.BubbleItem(
                        id = peer.address,
                        title = name,
                        subtitle = peer.distanceLabel(),
                        initial = initial,
                        signalStrength = BubblePhysics.rssiToStrength(peer.rssi),
                        isHighlighted = isMatch,
                        isDemo = false,
                        peer = peer
                    )
                }
            }
            binding.bubbleField.submitItems(items)
        } else {
            binding.cardEmptyNearby.visibility = View.GONE
            binding.layoutBubbleContainer.visibility = View.GONE
            binding.rvPeers.visibility = View.VISIBLE
            peerAdapter.submitList(realPeers, contacts, targetPeerId)
        }

        settingsTestBtn?.text = if (snapshot.isLoopbackRunning) "Stop Mic Test" else "Check Microphone"
    }

    private fun handleTargetIntent(intent: Intent?) {
        targetPeerId = intent?.getStringExtra("peerId")?.trim()?.takeIf { it.isNotEmpty() }
        val targetName = intent?.getStringExtra("peerName")?.trim()?.takeIf { it.isNotEmpty() }
        if (targetPeerId != null) {
            val label = targetName ?: targetPeerId
            binding.tvTargetHint.visibility = View.VISIBLE
            binding.tvTargetHint.text = "Looking for $label nearby…"
        } else {
            binding.tvTargetHint.visibility = View.GONE
        }
    }

    private fun handleFixRadio() {
        if (!engine.hasBlePermissions()) {
            ensurePermissionsAndStart()
            return
        }
        val btIntent = Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)
        runCatching { requestEnableBt.launch(btIntent) }
            .onFailure { engine.startAdvertising() }
    }

    private fun ensurePermissionsAndStart() {
        val needed = mutableListOf<String>()
        needed.addAll(engine.requiredBlePermissions())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            engine.startAdvertising()
            engine.startScan()
        } else {
            requestStartupPermissions.launch(missing.toTypedArray())
        }
    }

    private fun renderIdentity() {
        val name = engine.getLocalName()
        binding.tvLocalName.text = name
        binding.tvLocalAvatar.text = name.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "M"
    }

    private fun updateContactsButton() {
        val count = prefs.getContacts().size
        binding.btnContacts.text = if (count > 0) {
            "Saved People ($count)"
        } else {
            getString(R.string.btn_saved_people)
        }
    }

    private fun showEditNameDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (22 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
        }
        val etName = EditText(this).apply {
            hint = "Your name (e.g. Grandpa, Mom)"
            setText(engine.getLocalName())
            setSingleLine()
        }
        container.addView(etName)

        MaterialAlertDialogBuilder(this)
            .setTitle("Your Name")
            .setMessage("This is the name other people see when you are nearby.")
            .setView(container)
            .setPositiveButton("Save") { _, _ ->
                engine.updateIdentity(engine.getLocalPeerId(), etName.text.toString())
                renderIdentity()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showSettingsDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_settings, null)
        val etName = view.findViewById<TextInputEditText>(R.id.etSettingsName)
        val tvCode = view.findViewById<TextView>(R.id.tvSettingsCode)
        val tvMicLabel = view.findViewById<TextView>(R.id.tvSettingsMicLabel)
        val sliderGain = view.findViewById<Slider>(R.id.sliderSettingsGain)
        val btnTestMic = view.findViewById<MaterialButton>(R.id.btnSettingsTestMic)
        val switchVisible = view.findViewById<MaterialSwitch>(R.id.switchVisible)
        val switchBubbleMode = view.findViewById<MaterialSwitch>(R.id.switchBubbleMode)
        val btnTech = view.findViewById<MaterialButton>(R.id.btnTechnicalInfo)

        settingsTestBtn = btnTestMic

        etName.setText(engine.getLocalName())
        tvCode.text = "Your phone code: ${engine.getLocalPeerId()}"

        val currentGain = engine.currentSnapshot().micGain
        sliderGain.value = currentGain
        tvMicLabel.text = "Microphone loudness: ${loudnessLabel(currentGain)}"
        sliderGain.addOnChangeListener { _, value, fromUser ->
            tvMicLabel.text = "Microphone loudness: ${loudnessLabel(value)}"
            if (fromUser) engine.setMicGain(value)
        }

        btnTestMic.text = if (engine.currentSnapshot().isLoopbackRunning) "Stop Mic Test" else "Check Microphone"
        btnTestMic.setOnClickListener {
            if (engine.currentSnapshot().isLoopbackRunning) {
                engine.stopLoopbackTest()
            } else if (engine.hasMicPermission()) {
                engine.startLoopbackTest()
            } else {
                requestMicForTest.launch(Manifest.permission.RECORD_AUDIO)
            }
        }

        val isAdv = engine.currentSnapshot().advState == AdvState.ADVERTISING ||
            engine.currentSnapshot().advState == AdvState.STARTING
        switchVisible.isChecked = isAdv
        switchVisible.setOnCheckedChangeListener { _, checked ->
            if (checked) engine.startAdvertising() else engine.stopAdvertising()
        }

        switchBubbleMode.isChecked = prefs.useBubbleView
        switchBubbleMode.setOnCheckedChangeListener { _, checked ->
            prefs.useBubbleView = checked
            onSnapshotChanged(engine.currentSnapshot())
        }

        btnTech.setOnClickListener {
            val s = engine.currentSnapshot()
            MaterialAlertDialogBuilder(this)
                .setTitle("Technical details")
                .setMessage(
                    "Code: ${engine.getLocalPeerId()}\n" +
                        "Role: ${s.linkRole}\n" +
                        "MTU: ${s.mtu} B (voice needs 171+ B)\n" +
                        "PHY: ${s.phyLabel}\n" +
                        "Two-way link: ${if (s.notifyReady) "Yes" else "No"}\n" +
                        "Packets TX/RX/Drop: ${s.txPackets}/${s.rxPackets}/${s.droppedPackets}"
                )
                .setPositiveButton("OK", null)
                .show()
        }

        val dialog: AlertDialog = MaterialAlertDialogBuilder(this)
            .setView(view)
            .setPositiveButton("Save") { _, _ ->
                engine.updateIdentity(engine.getLocalPeerId(), etName.text?.toString().orEmpty())
                renderIdentity()
            }
            .setNegativeButton("Close", null)
            .setOnDismissListener {
                settingsTestBtn = null
                engine.stopLoopbackTest()
            }
            .create()
        dialog.show()
    }

    private fun initiateCallToPeer(peer: DiscoveredPeer) {
        if (engine.hasMicPermission()) {
            engine.connectToPeer(peer, autoCall = true)
            startActivity(Intent(this, DialerActivity::class.java))
        } else {
            pendingCallPeer = peer
            requestMicForCall.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun demoBubbleItems(): List<BubbleFieldView.BubbleItem> = listOf(
        BubbleFieldView.BubbleItem(
            id = "demo-1",
            title = "Maya",
            subtitle = "Very close",
            initial = "M",
            signalStrength = 0.92f,
            isDemo = true
        ),
        BubbleFieldView.BubbleItem(
            id = "demo-2",
            title = "Grandpa",
            subtitle = "Nearby",
            initial = "G",
            signalStrength = 0.62f,
            isDemo = true
        ),
        BubbleFieldView.BubbleItem(
            id = "demo-3",
            title = "Sam",
            subtitle = "Nearby",
            initial = "S",
            signalStrength = 0.48f,
            isDemo = true
        ),
        BubbleFieldView.BubbleItem(
            id = "demo-4",
            title = "Asha",
            subtitle = "Far away",
            initial = "A",
            signalStrength = 0.25f,
            isDemo = true
        )
    )

    private fun loudnessLabel(gain: Float): String = when {
        gain < 1.0f -> "Quiet"
        gain <= 2.0f -> "Normal"
        gain <= 3.0f -> "Loud"
        else -> "Very loud"
    }

    companion object {
        private const val MAX_BUBBLE_PEERS = 8
    }
}

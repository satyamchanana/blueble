package com.blueble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.MotionEvent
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
import com.google.android.material.bottomsheet.BottomSheetDialog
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
    private var settingsSosLocSwitch: MaterialSwitch? = null
    private var showDemoBubbles = false

    // 2-second hold-to-send SOS state
    private val sosHandler = Handler(Looper.getMainLooper())
    private var sosHolding = false
    private var sosHoldStartMs = 0L
    private var sosLastTickPct = -1
    private val sosHoldRunnable = object : Runnable {
        override fun run() {
            if (!sosHolding) return
            val elapsed = SystemClock.uptimeMillis() - sosHoldStartMs
            val pct = ((elapsed * 100L) / SOS_HOLD_DURATION_MS).toInt().coerceIn(0, 100)
            binding.pbSosHold.setProgressCompat(pct, false)
            if (pct / 25 != sosLastTickPct) {
                sosLastTickPct = pct / 25
                binding.btnHoldSos.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }
            if (elapsed >= SOS_HOLD_DURATION_MS) {
                sosHolding = false
                binding.pbSosHold.visibility = View.GONE
                binding.pbSosHold.setProgressCompat(0, false)
                val confirmConst = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    HapticFeedbackConstants.CONFIRM
                } else {
                    HapticFeedbackConstants.LONG_PRESS
                }
                binding.btnHoldSos.performHapticFeedback(confirmConst)
                val alert = engine.sendSosAlert(includeLocation = prefs.includeLocationInSos)
                val hint = if (alert.isSimulated) {
                    "Demo SOS alert triggered — test I'm Coming or Cancel below."
                } else {
                    "SOS sent to connected phone."
                }
                Snackbar.make(binding.root, hint, Snackbar.LENGTH_SHORT).show()
            } else {
                sosHandler.postDelayed(this, 32L)
            }
        }
    }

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

    private val requestLocationForSos = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val granted = results.values.any { it }
        prefs.includeLocationInSos = granted
        settingsSosLocSwitch?.isChecked = granted
        if (!granted) {
            Snackbar.make(binding.root, "SOS will still work as Nearby (no GPS attached).", Snackbar.LENGTH_SHORT).show()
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

    @SuppressLint("ClickableViewAccessibility")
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
            showPeerActionSheet(item)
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

        // Incoming SOS actions
        binding.btnSosComing.setOnClickListener {
            val alert = engine.currentSnapshot().incomingSos ?: return@setOnClickListener
            engine.sendSosComingAck(alert)
            Snackbar.make(binding.root, "Sent: I'm coming", Snackbar.LENGTH_SHORT).show()
        }

        binding.btnSosCallBack.setOnClickListener {
            val alert = engine.currentSnapshot().incomingSos ?: return@setOnClickListener
            engine.dismissIncomingSos()
            if (alert.isSimulated) {
                Snackbar.make(binding.root, "Demo: this calls the sender back when connected.", Snackbar.LENGTH_SHORT).show()
            } else if (engine.currentSnapshot().isConnected) {
                if (engine.hasMicPermission()) {
                    engine.startCall()
                    startActivity(Intent(this, DialerActivity::class.java))
                } else {
                    pendingCallPeer = null
                    requestMicForCall.launch(Manifest.permission.RECORD_AUDIO)
                }
            }
        }

        // Stationary 2-second hold SOS / 1-tap cancel ("I'm OK")
        binding.btnHoldSos.setOnTouchListener { view, event ->
            val hasOutgoing = engine.currentSnapshot().outgoingSos != null
            if (hasOutgoing) {
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    view.performClick()
                    engine.cancelOutgoingSos()
                }
                return@setOnTouchListener true
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    sosHolding = true
                    sosHoldStartMs = SystemClock.uptimeMillis()
                    sosLastTickPct = -1
                    binding.pbSosHold.visibility = View.VISIBLE
                    binding.pbSosHold.setProgressCompat(0, false)
                    binding.btnHoldSos.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    sosHandler.post(sosHoldRunnable)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (sosHolding) {
                        sosHolding = false
                        sosHandler.removeCallbacks(sosHoldRunnable)
                        binding.pbSosHold.visibility = View.GONE
                        binding.pbSosHold.setProgressCompat(0, false)
                    }
                    true
                }
                else -> false
            }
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
        sosHolding = false
        sosHandler.removeCallbacks(sosHoldRunnable)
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

        // Incoming SOS banner (stationary, high-contrast)
        val sosIn = snapshot.incomingSos
        if (sosIn != null && sosIn.isActive) {
            binding.cardSosIncoming.visibility = View.VISIBLE
            val sender = if (sosIn.isSimulated) {
                "Grandpa (Demo)"
            } else {
                contacts.firstOrNull { it.contactId.equals(sosIn.originId, ignoreCase = true) }?.name
                    ?: snapshot.displayPeerName(contacts)
            }
            binding.tvSosHeader.text = if (sosIn.isSimulated) "DEMO SOS ALERT" else "SOS ALERT"
            binding.tvSosSender.text = "$sender needs help"
            val batLabel = sosIn.batteryPct?.let { " • Battery $it%" }.orEmpty()
            binding.tvSosDetails.text = "${sosIn.locationLabel()}$batLabel"
        } else {
            binding.cardSosIncoming.visibility = View.GONE
        }

        // Outgoing SOS trigger card state
        val sosOut = snapshot.outgoingSos
        if (sosOut != null) {
            binding.btnHoldSos.setText(R.string.btn_im_ok)
            binding.btnHoldSos.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.blueble_success))
            binding.cardSosTrigger.strokeColor = ContextCompat.getColor(this, R.color.blueble_success)
            binding.cardSosTrigger.setCardBackgroundColor(ContextCompat.getColor(this, R.color.blueble_success_soft))
            binding.tvSosStatus.text = when {
                snapshot.sosComingAckFrom != null -> "${snapshot.sosComingAckFrom} is on the way"
                sosOut.isSimulated -> "Demo alert active — tap above to clear"
                else -> "Alert sent — tap above once you are safe"
            }
        } else {
            binding.btnHoldSos.setText(R.string.btn_hold_sos)
            binding.btnHoldSos.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.blueble_danger))
            binding.cardSosTrigger.strokeColor = ContextCompat.getColor(this, R.color.blueble_danger)
            binding.cardSosTrigger.setCardBackgroundColor(ContextCompat.getColor(this, R.color.blueble_danger_soft))
            binding.tvSosStatus.text = snapshot.sosComingAckFrom?.let {
                "$it confirmed: on the way"
            } ?: "Hold 2 seconds to prevent accidental alerts"
        }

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
                "Demo mode • Tap to choose Call/Message, hold to drag"
            } else {
                getString(R.string.bubble_hint)
            }

            val items = if (showingDemo) {
                demoBubbleItems(sosActive = sosIn?.isSimulated == true)
            } else {
                realPeers.map { peer ->
                    val name = peer.displayName(contacts)
                    val initial = name.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "P"
                    val isMatch = targetPeerId != null && peer.peerId?.equals(targetPeerId, ignoreCase = true) == true
                    val isSaved = peer.peerId != null &&
                        contacts.any { it.contactId.equals(peer.peerId, ignoreCase = true) }
                    val isSosSender = sosIn != null && sosIn.isActive &&
                        !sosIn.isSimulated &&
                        peer.peerId?.equals(sosIn.originId, ignoreCase = true) == true
                    BubbleFieldView.BubbleItem(
                        id = peer.address,
                        title = name,
                        subtitle = if (isSosSender) "SOS!" else peer.distanceLabel(),
                        initial = initial,
                        signalStrength = BubblePhysics.rssiToStrength(peer.rssi),
                        isHighlighted = isMatch,
                        isSaved = isSaved,
                        isSos = isSosSender,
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

    private fun showPeerActionSheet(item: BubbleFieldView.BubbleItem) {
        val sheet = BottomSheetDialog(this)
        val view = LayoutInflater.from(this).inflate(R.layout.sheet_peer_actions, null)
        val tvAvatar = view.findViewById<TextView>(R.id.tvSheetAvatar)
        val tvName = view.findViewById<TextView>(R.id.tvSheetName)
        val tvSubtitle = view.findViewById<TextView>(R.id.tvSheetSubtitle)
        val btnCall = view.findViewById<MaterialButton>(R.id.btnSheetCall)
        val btnMsg = view.findViewById<MaterialButton>(R.id.btnSheetMessage)
        val btnSave = view.findViewById<MaterialButton>(R.id.btnSheetSave)

        tvAvatar.text = item.initial
        tvName.text = item.title
        tvSubtitle.text = when {
            item.isSos -> "Needs help right now"
            item.isSaved -> "${item.subtitle} • Saved"
            item.isDemo -> "${item.subtitle} • Demo"
            else -> item.subtitle
        }

        val peer = item.peer
        val peerId = peer?.peerId
        val alreadySaved = item.isSaved || (peerId != null &&
            prefs.getContacts().any { it.contactId.equals(peerId, ignoreCase = true) })
        btnSave.visibility = if (!item.isDemo && peerId != null && !alreadySaved) View.VISIBLE else View.GONE

        btnCall.setOnClickListener {
            sheet.dismiss()
            if (item.isDemo || peer == null) {
                Snackbar.make(binding.root, "Demo: calls ${item.title} when a real phone is nearby.", Snackbar.LENGTH_SHORT).show()
            } else {
                initiateCallToPeer(peer)
            }
        }

        btnMsg.setOnClickListener {
            sheet.dismiss()
            if (item.isDemo || peer == null) {
                Snackbar.make(binding.root, "Demo: opens chat with ${item.title} when connected.", Snackbar.LENGTH_SHORT).show()
            } else {
                engine.connectToPeer(peer, autoCall = false)
                startActivity(Intent(this, DialerActivity::class.java))
            }
        }

        btnSave.setOnClickListener {
            sheet.dismiss()
            if (peerId != null) {
                prefs.addContact(Contact(item.title, peerId))
                updateContactsButton()
                onSnapshotChanged(engine.currentSnapshot())
                Snackbar.make(binding.root, "Saved ${item.title}!", Snackbar.LENGTH_SHORT).show()
            }
        }

        sheet.setContentView(view)
        sheet.show()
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

    private fun showMyCodeDialog() {
        val code = engine.getLocalPeerId()
        val name = engine.getLocalName()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            val pad = (24 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad / 2)
        }
        val tvCode = TextView(this).apply {
            text = code
            textSize = 36f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.blueble_primary))
            gravity = Gravity.CENTER
        }
        val tvHint = TextView(this).apply {
            text = "Share this code so $name can be added to Saved People."
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, (12 * resources.displayMetrics.density).toInt(), 0, 0)
        }
        box.addView(tvCode)
        box.addView(tvHint)

        MaterialAlertDialogBuilder(this)
            .setTitle("My BlueBLE Code")
            .setView(box)
            .setPositiveButton("Share") { _, _ ->
                val share = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, "Add me on BlueBLE — Name: $name, Code: $code")
                }
                startActivity(Intent.createChooser(share, "Share phone code"))
            }
            .setNeutralButton("Copy") { _, _ ->
                val cm = getSystemService(ClipboardManager::class.java)
                cm?.setPrimaryClip(ClipData.newPlainText("BlueBLE Code", code))
                Snackbar.make(binding.root, "Copied $code", Snackbar.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showSettingsDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_settings, null)
        val etName = view.findViewById<TextInputEditText>(R.id.etSettingsName)
        val tvCode = view.findViewById<TextView>(R.id.tvSettingsCode)
        val btnShareCode = view.findViewById<MaterialButton>(R.id.btnSettingsShareCode)
        val tvMicLabel = view.findViewById<TextView>(R.id.tvSettingsMicLabel)
        val sliderGain = view.findViewById<Slider>(R.id.sliderSettingsGain)
        val btnTestMic = view.findViewById<MaterialButton>(R.id.btnSettingsTestMic)
        val switchVisible = view.findViewById<MaterialSwitch>(R.id.switchVisible)
        val switchBubbleMode = view.findViewById<MaterialSwitch>(R.id.switchBubbleMode)
        val switchSosLoc = view.findViewById<MaterialSwitch>(R.id.switchSosLocation)
        val btnTech = view.findViewById<MaterialButton>(R.id.btnTechnicalInfo)

        settingsTestBtn = btnTestMic
        settingsSosLocSwitch = switchSosLoc

        etName.setText(engine.getLocalName())
        tvCode.text = "Your phone code: ${engine.getLocalPeerId()}"
        btnShareCode.setOnClickListener { showMyCodeDialog() }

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

        switchSosLoc.isChecked = prefs.includeLocationInSos && OfflineLocationProvider.hasLocationPermission(this)
        switchSosLoc.setOnCheckedChangeListener { _, checked ->
            if (!checked) {
                prefs.includeLocationInSos = false
            } else if (OfflineLocationProvider.hasLocationPermission(this)) {
                prefs.includeLocationInSos = true
            } else {
                requestLocationForSos.launch(
                    arrayOf(
                        Manifest.permission.ACCESS_COARSE_LOCATION,
                        Manifest.permission.ACCESS_FINE_LOCATION
                    )
                )
            }
        }

        btnTech.setOnClickListener {
            val s = engine.currentSnapshot()
            val t23 = engine.runMtuChunkSelfTest(23)
            val t185 = engine.runMtuChunkSelfTest(185)
            val caps = if (s.peerCaps.isEmpty()) "none (legacy)" else s.peerCaps.joinToString(",")
            MaterialAlertDialogBuilder(this)
                .setTitle("Technical details")
                .setMessage(
                    "Local: ${UTConstants.PROTOCOL_VERSION} (${UTConstants.LOCAL_CAPS})\n" +
                        "Code: ${engine.getLocalPeerId()}\n" +
                        "Role: ${s.linkRole}\n" +
                        "Peer proto: ${s.peerProtocolVersion ?: "—"} ($caps)\n" +
                        "MTU: ${s.mtu} B (${s.maxSinglePacketPayload()} B single pkt)\n" +
                        "PHY: ${s.phyLabel} • Two-way: ${if (s.notifyReady) "Yes" else "No"}\n" +
                        "TX/RX/Drop/ACK: ${s.txPackets}/${s.rxPackets}/${s.droppedPackets}/${s.ackedPackets}\n\n" +
                        "Chunk Self-Test:\n$t23\n$t185"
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
                settingsSosLocSwitch = null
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

    private fun demoBubbleItems(sosActive: Boolean): List<BubbleFieldView.BubbleItem> = listOf(
        BubbleFieldView.BubbleItem(
            id = "demo-1",
            title = "Maya",
            subtitle = "Very close",
            initial = "M",
            signalStrength = 0.92f,
            isSaved = true,
            isDemo = true
        ),
        BubbleFieldView.BubbleItem(
            id = "demo-2",
            title = "Grandpa",
            subtitle = if (sosActive) "SOS!" else "Nearby",
            initial = "G",
            signalStrength = 0.62f,
            isSaved = true,
            isSos = sosActive,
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
        private const val SOS_HOLD_DURATION_MS = 2_000L
    }
}

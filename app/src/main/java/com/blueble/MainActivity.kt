package com.blueble

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.blueble.databinding.ActivityMainBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder

class MainActivity : AppCompatActivity(), BleCallEngine.Listener {

    private lateinit var binding: ActivityMainBinding
    private lateinit var engine: BleCallEngine

    private val requestStartupPermissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (engine.hasBlePermissions()) {
            engine.startAdvertising()
        } else {
            binding.tvAdvStatus.text = "Grant Bluetooth permissions to become discoverable"
        }
    }

    private val requestMicForAccept = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            engine.acceptCall()
            startActivity(Intent(this, DialerActivity::class.java))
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
        renderIdentity()

        binding.btnEditIdentity.setOnClickListener { showEditIdentityDialog() }

        binding.btnToggleAdv.setOnClickListener {
            val state = engine.currentSnapshot().advState
            if (state == AdvState.ADVERTISING || state == AdvState.STARTING) {
                engine.stopAdvertising()
            } else {
                ensurePermissionsAndStartRadio()
            }
        }

        binding.btnAcceptIncoming.setOnClickListener {
            if (engine.hasMicPermission()) {
                engine.acceptCall()
                startActivity(Intent(this, DialerActivity::class.java))
            } else {
                requestMicForAccept.launch(Manifest.permission.RECORD_AUDIO)
            }
        }

        binding.btnDeclineIncoming.setOnClickListener {
            engine.endCall()
        }

        binding.btnDialer.setOnClickListener {
            startActivity(Intent(this, DialerActivity::class.java))
        }

        binding.btnContacts.setOnClickListener {
            startActivity(Intent(this, ContactsActivity::class.java))
        }

        ensurePermissionsAndStartRadio()
    }

    override fun onStart() {
        super.onStart()
        engine.addListener(this)
    }

    override fun onStop() {
        super.onStop()
        engine.removeListener(this)
    }

    override fun onSnapshotChanged(snapshot: EngineSnapshot) {
        val badgeText: String
        val badgeColor: Int
        when (snapshot.advState) {
            AdvState.ADVERTISING -> {
                badgeText = "LIVE"
                badgeColor = R.color.blueble_success
                binding.btnToggleAdv.text = "Stop Radio"
            }
            AdvState.STARTING -> {
                badgeText = "STARTING"
                badgeColor = R.color.blueble_warn
                binding.btnToggleAdv.text = "Stop Radio"
            }
            AdvState.ERROR -> {
                badgeText = "ERROR"
                badgeColor = R.color.blueble_danger
                binding.btnToggleAdv.text = "Retry Radio"
            }
            AdvState.STOPPED -> {
                badgeText = "OFF"
                badgeColor = R.color.blueble_muted
                binding.btnToggleAdv.text = "Start Radio"
            }
        }

        binding.tvAdvBadge.text = badgeText
        binding.tvAdvBadge.setTextColor(ContextCompat.getColor(this, badgeColor))
        binding.tvAdvStatus.text = snapshot.advMessage

        binding.tvLinkSummary.text = if (snapshot.isConnected) {
            val peer = snapshot.peerId ?: snapshot.peerName ?: snapshot.peerAddress ?: "Peer"
            val call = if (snapshot.callState == CallState.ACTIVE) " • Call active" else ""
            "Connected ($peer, ${snapshot.linkRole}, MTU ${snapshot.mtu})$call"
        } else {
            "No peer connected"
        }

        if (snapshot.callState == CallState.INCOMING_RINGING) {
            binding.cardIncomingCall.visibility = View.VISIBLE
            val caller = snapshot.peerId ?: snapshot.peerName ?: "BLE Peer"
            binding.tvIncomingCaller.text = "Incoming call from $caller"
        } else {
            binding.cardIncomingCall.visibility = View.GONE
        }
    }

    private fun ensurePermissionsAndStartRadio() {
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
        } else {
            requestStartupPermissions.launch(missing.toTypedArray())
        }
    }

    private fun renderIdentity() {
        binding.tvLocalPeerId.text = engine.getLocalPeerId()
        binding.tvLocalName.text = engine.getLocalName()
    }

    private fun showEditIdentityDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
        }
        val etId = EditText(this).apply {
            hint = "Peer ID (e.g. UT-1234)"
            setText(engine.getLocalPeerId())
        }
        val etName = EditText(this).apply {
            hint = "Display name"
            setText(engine.getLocalName())
        }
        container.addView(etId)
        container.addView(etName)

        MaterialAlertDialogBuilder(this)
            .setTitle("Edit Node Identity")
            .setView(container)
            .setPositiveButton("Save") { _, _ ->
                engine.updateIdentity(etId.text.toString(), etName.text.toString())
                renderIdentity()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}

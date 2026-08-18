package com.blueble

import android.Manifest
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.Bundle
import android.os.ParcelUuid
import android.util.Log
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.blueble.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var voiceTrack: AudioTrack? = null
    private var gattServer: BluetoothGattServer? = null

    private val voiceQueue = java.util.concurrent.ArrayBlockingQueue<ByteArray>(8) // ~160ms buffer, stays under our 200ms budget
    private var isPlaying = false

    private fun startPlaybackThread() {
        if (isPlaying) return
        isPlaying = true
        Thread {
            while (isPlaying) {
                val ulaw = voiceQueue.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue
                val pcm = G711Codec.decode(ulaw)
                voiceTrack?.write(pcm, 0, pcm.size)
            }
        }.start()
    }

    private fun initVoiceTrack() {
        if (voiceTrack != null) return
        val minBufSize = AudioTrack.getMinBufferSize(
            UTConstants.SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        voiceTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(UTConstants.SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
            )
            .setBufferSizeInBytes(minBufSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        voiceTrack?.play()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ensureAdvertisingPermissionThenStart()

        binding.btnDialer.setOnClickListener {
            val intent = Intent(this, DialerActivity::class.java)
            startActivity(intent)
        }

        binding.btnContacts.setOnClickListener {
            startActivity(Intent(this, ContactsActivity::class.java))
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        voiceTrack?.stop()
        voiceTrack?.release()
        voiceTrack = null
        @Suppress("MissingPermission")
        gattServer?.close()
        gattServer = null
    }

    private val requestAdvertisePermission = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results.values.all { it }) startAdvertising()
    }

    private fun ensureAdvertisingPermissionThenStart() {
        val needed = if (Build.VERSION.SDK_INT >= 31) {
            arrayOf(
                Manifest.permission.BLUETOOTH_ADVERTISE,
                Manifest.permission.BLUETOOTH_CONNECT
            )
        } else {
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.BLUETOOTH_ADMIN
            )
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            startAdvertising()
        } else {
            requestAdvertisePermission.launch(missing.toTypedArray())
        }
    }

    @Suppress("MissingPermission")
    private fun startAdvertising() {
        try {
            val btManager = getSystemService(BluetoothManager::class.java) ?: return
            val adapter = btManager.adapter ?: run {
                Toast.makeText(this, "Bluetooth not supported", Toast.LENGTH_SHORT).show()
                return
            }
            if (!adapter.isEnabled) {
                Toast.makeText(this, "Please enable Bluetooth", Toast.LENGTH_SHORT).show()
                return
            }

            val advertiser = adapter.bluetoothLeAdvertiser ?: run {
                Toast.makeText(this, "BLE Advertising not supported", Toast.LENGTH_SHORT).show()
                return
            }

            val settings = AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                .setConnectable(true)
                .build()

            val data = AdvertiseData.Builder()
                .addServiceUuid(ParcelUuid(UTConstants.SERVICE_UUID))
                .setIncludeDeviceName(true)
                .build()

            advertiser.startAdvertising(settings, data, object : AdvertiseCallback() {
                override fun onStartFailure(errorCode: Int) {
                    Log.e("UTComm", "Advertise failed: $errorCode")
                    runOnUiThread {
                        Toast.makeText(this@MainActivity, "Advertise failed: $errorCode", Toast.LENGTH_SHORT).show()
                    }
                }
            })
            startGattServer()
        } catch (e: Exception) {
            Toast.makeText(this, "Error starting advertising: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    @Suppress("MissingPermission")
    private fun startGattServer() {
        try {
            val btManager = getSystemService(BluetoothManager::class.java) ?: return
            gattServer = btManager.openGattServer(this, object : BluetoothGattServerCallback() {
                override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
                    if (newState == BluetoothProfile.STATE_CONNECTED) {
                        runOnUiThread { Toast.makeText(this@MainActivity, "Connected: ${device.address}", Toast.LENGTH_SHORT).show() }
                    }
                }

                override fun onCharacteristicWriteRequest(
                    device: BluetoothDevice, requestId: Int,
                    characteristic: BluetoothGattCharacteristic,
                    preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray
                ) {
                    if (responseNeeded) {
                        gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null)
                    }

                    val packet = UTPacket.decode(value) ?: return
                    when (packet.type) {
                        PacketType.VOICE -> {
                            if (voiceTrack == null) { initVoiceTrack(); startPlaybackThread() }
                            voiceQueue.offer(packet.payload) // if full, drop — never block the Binder thread
                        }
                        else -> runOnUiThread {
                            Toast.makeText(this@MainActivity,
                                "Received packet: seq=${packet.seqNum} type=${packet.type}",
                                Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            })

            val service = BluetoothGattService(UTConstants.SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
            val characteristic = BluetoothGattCharacteristic(
                UTConstants.CHAR_UUID,
                BluetoothGattCharacteristic.PROPERTY_WRITE or
                        BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE or
                        BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_WRITE or BluetoothGattCharacteristic.PERMISSION_READ
            )
            service.addCharacteristic(characteristic)
            gattServer?.addService(service)
        } catch (e: Exception) {
            Toast.makeText(this, "Error starting GATT server: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }
}
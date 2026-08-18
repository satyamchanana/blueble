package com.blueble

import android.Manifest
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.ParcelUuid
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.blueble.databinding.ActivityDialerBinding

class DialerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityDialerBinding
    private var bluetoothGatt: BluetoothGatt? = null
    private val foundDevices = mutableListOf<BluetoothDevice>()
    private var isScanning = false

    private var writeCharacteristic: BluetoothGattCharacteristic? = null
    private var isCallActive = false
//    private var writeInProgress = false

    private val requestPermissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results.values.all { it }) {
            startScan()
        } else {
            binding.tvStatus.text = "Bluetooth permissions are required to connect"
        }
    }

    private fun ensurePermissionsThenScan() {
        val needed = if (Build.VERSION.SDK_INT >= 31) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT
            )
        } else {
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION
            )
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) startScan() else requestPermissions.launch(missing.toTypedArray())
    }

    private fun startScan() {
        if (isScanning) return

        val btManager = getSystemService(BLUETOOTH_SERVICE) as? BluetoothManager ?: return
        val adapter = btManager.adapter ?: return
        if (!adapter.isEnabled) {
            binding.tvStatus.text = "Turn on Bluetooth first"
            return
        }
        val scanner = adapter.bluetoothLeScanner ?: run {
            binding.tvStatus.text = "Bluetooth LE scanning not supported"
            return
        }

        foundDevices.clear()
        binding.tvStatus.text = "Scanning..."
        isScanning = true

        val callback = object : ScanCallback() {
            @Suppress("MissingPermission")
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val device = result.device
                if (foundDevices.none { it.address == device.address }) {
                    foundDevices.add(device)
                    runOnUiThread {
                        binding.tvStatus.text = "Found ${foundDevices.size} device(s) nearby"
                    }
                }
            }
        }

        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(UTConstants.SERVICE_UUID))
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        @Suppress("MissingPermission")
        scanner.startScan(listOf(filter), settings, callback)

        // Stop after 5 seconds for now
        binding.tvStatus.postDelayed({
            @Suppress("MissingPermission")
            scanner.stopScan(callback)
            isScanning = false
            if (foundDevices.isNotEmpty()) {
                connectToDevice(foundDevices[0])
            } else {
                binding.tvStatus.text = "No UT devices found"
            }
        }, 5000)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDialerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        intent.getStringExtra("peerId")?.let { binding.etContactId.setText(it) }

        binding.btnCall.setOnClickListener {
            ensurePermissionsThenScan()
        }
        binding.btnTestMic.setOnClickListener {
            ensureMicPermissionThenTest()
        }

        binding.btnStartVoice.setOnClickListener { startVoiceStream() }
        binding.btnEndVoice.setOnClickListener { stopVoiceStream() }
    }

    override fun onDestroy() {
        super.onDestroy()
        @Suppress("MissingPermission")
        bluetoothGatt?.close()
        bluetoothGatt = null
    }

    @Suppress("MissingPermission")
    private fun connectToDevice(device: BluetoothDevice) {
        binding.tvStatus.text = "Connecting to ${device.address}..."

        val gattCallback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    runOnUiThread { binding.tvStatus.text = "Connected. Requesting MTU..." }
                    gatt.requestMtu(247)
                    gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    runOnUiThread { binding.tvStatus.text = "Disconnected" }
                    gatt.close()
                    bluetoothGatt = null
                    writeCharacteristic = null
                }
            }

            override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                runOnUiThread {
                    binding.tvStatus.text = "MTU negotiated: $mtu bytes. Discovering services..."
                }
                gatt.discoverServices()
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                val service = gatt.getService(UTConstants.SERVICE_UUID)
                val characteristic = service?.getCharacteristic(UTConstants.CHAR_UUID)
                writeCharacteristic = characteristic

                if (characteristic != null) {
                    characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                    
                    val packet = UTPacket(PacketType.CONTROL, 1, "Hello UT".toByteArray())
                    val data = packet.encode()

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        gatt.writeCharacteristic(
                            characteristic,
                            data,
                            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                        )
                    } else {
                        @Suppress("DEPRECATION")
                        characteristic.value = data
                        gatt.writeCharacteristic(characteristic)
                    }
                    runOnUiThread { binding.tvStatus.text = "Sent test message: Hello UT" }
                } else {
                    runOnUiThread { binding.tvStatus.text = "UT service not found on device" }
                }
            }

            override fun onCharacteristicWrite(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int
            ) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    runOnUiThread { binding.tvStatus.text = "Write failed: $status" }
                }
            }
        }

        bluetoothGatt = device.connectGatt(this, false, gattCallback)
    }

    private var isRecording = false

    private val requestMicPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> if (granted) startLoopbackTest() }

    private fun ensureMicPermissionThenTest() {
        val granted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) startLoopbackTest() else requestMicPermission.launch(Manifest.permission.RECORD_AUDIO)
    }

    @Suppress("MissingPermission")
    private fun startLoopbackTest() {
        val minBufSize = AudioRecord.getMinBufferSize(
            UTConstants.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )

        val recorder = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            UTConstants.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBufSize
        )

        val player = AudioTrack.Builder()
            .setAudioAttributes(
                android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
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

        isRecording = true
        binding.tvStatus.text = "Recording... speak now (5 sec)"

        Thread {
            val buffer = ShortArray(minBufSize / 2)
            recorder.startRecording()
            player.play()

            val endTime = System.currentTimeMillis() + 5000
            while (isRecording && System.currentTimeMillis() < endTime) {
                val read = recorder.read(buffer, 0, buffer.size)
                if (read > 0) player.write(buffer, 0, read)
            }

            recorder.stop()
            recorder.release()
            player.stop()
            player.release()
            isRecording = false

            runOnUiThread { binding.tvStatus.text = "Loopback test done" }
        }.start()
    }

    @Suppress("MissingPermission")
    private fun startVoiceStream() {
        val gatt = bluetoothGatt
        val characteristic = writeCharacteristic

        if (gatt == null || characteristic == null) {
            binding.tvStatus.text = "Not connected yet"
            return
        }

        val frameSize = UTConstants.SAMPLE_RATE / 50 // 160 samples = 20ms at 8kHz
        val minBufSize = AudioRecord.getMinBufferSize(
            UTConstants.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            UTConstants.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, minBufSize
        )
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            binding.tvStatus.text = "AudioRecord failed to init (state=${recorder.state})"
            return
        }
        isCallActive = true
        binding.tvStatus.text = "Voice call active"
        var seq = 0

        Thread {
            val pcmBuffer = ShortArray(frameSize)
            recorder.startRecording()
            while (isCallActive) {
                val read = recorder.read(pcmBuffer, 0, frameSize)
                android.util.Log.d("UTComm", "read=$read")
                if (read > 0) {
                    val boosted = G711Codec.applyGain(pcmBuffer, 5.0f) // tune this multiplier by ear
                    val ulaw = G711Codec.encode(boosted, read)
                    val packet = UTPacket(PacketType.VOICE, seq++, ulaw)
                    val data = packet.encode()

                    val success = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        gatt.writeCharacteristic(characteristic, data, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) == BluetoothStatusCodes.SUCCESS
                    } else {
                        @Suppress("DEPRECATION")
                        characteristic.value = data
                        characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                        gatt.writeCharacteristic(characteristic)
                    }
                    android.util.Log.d("UTComm", "write success=$success")
                    if (!success) Thread.sleep(5)
                }
            }
            recorder.stop()
            recorder.release()
        }.start()
    }

    private fun stopVoiceStream() {
        isCallActive = false
        binding.tvStatus.text = "Call ended"
    }
}

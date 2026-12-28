package com.blueble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import androidx.core.content.ContextCompat
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Shared full-duplex BLE + Audio engine for BlueBLE.
 *
 * Wire protocol is designed to match a future iOS CoreBluetooth companion:
 * - Primary Service UUID: UTConstants.SERVICE_UUID
 * - Single duplex characteristic: UTConstants.CHAR_UUID (WRITE | WRITE_NO_RESPONSE | NOTIFY | READ)
 * - Standard CCCD descriptor (0x2902) for Peripheral -> Central notifications
 * - Central -> Peripheral uses GATT Write; Peripheral -> Central uses GATT Notify
 * - Scan response carries UTF-8 local Peer ID under SERVICE_UUID service data (with fallback)
 */
class BleCallEngine private constructor(context: Context) {

    interface Listener {
        fun onSnapshotChanged(snapshot: EngineSnapshot)
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs = PeerPrefs(appContext)
    private val btManager: BluetoothManager? = appContext.getSystemService(BluetoothManager::class.java)
    private val audioManager: AudioManager? = appContext.getSystemService(AudioManager::class.java)

    private val listeners = CopyOnWriteArraySet<Listener>()
    private val lock = Any()

    // Snapshot state
    @Volatile private var snapshot = EngineSnapshot(micGain = prefs.micGain)
    private val discoveredMap = LinkedHashMap<String, DiscoveredPeer>()
    private val messages = ArrayDeque<ChatMessage>()

    // Advertising + GATT Server (Peripheral role)
    private var advertiser: BluetoothLeAdvertiser? = null
    private var advertiseCallback: AdvertiseCallback? = null
    private var gattServer: BluetoothGattServer? = null
    private var serverCharacteristic: BluetoothGattCharacteristic? = null
    private var serverClientDevice: BluetoothDevice? = null
    @Volatile private var serverNotifyEnabled = false
    @Volatile private var serverMtu = UTConstants.DEFAULT_MTU
    // Caches negotiated MTU before promoteServerPeer() assigns serverClientDevice (critical for iOS Central).
    private val pendingMtuByAddress = ConcurrentHashMap<String, Int>()
    private val chunkReassembler = PacketChunker.Reassembler()
    private val chunkMsgCounter = AtomicInteger(1)

    // Scanning + GATT Client (Central role)
    private var scanner: BluetoothLeScanner? = null
    private var scanCallback: ScanCallback? = null
    private val scanTimeoutRunnable = Runnable { stopScan("Tap Refresh to look again") }
    private var bluetoothGatt: BluetoothGatt? = null
    private var clientCharacteristic: BluetoothGattCharacteristic? = null
    @Volatile private var clientNotifyReady = false
    @Volatile private var clientMtu = UTConstants.DEFAULT_MTU

    // Active link metadata
    @Volatile private var linkRole = LinkRole.NONE
    @Volatile private var callState = CallState.IDLE
    @Volatile private var pendingAutoCall = false
    @Volatile private var isMuted = false
    @Volatile private var isSpeakerOn = false
    @Volatile private var micGain = prefs.micGain

    // Write / Notify pacing
    private val writeInFlight = AtomicBoolean(false)
    private val notifyInFlight = AtomicBoolean(false)
    private val writeLock = Object()
    private val notifyLock = Object()
    private val seqCounter = AtomicInteger(0)
    private val txPackets = AtomicLong(0)
    private val rxPackets = AtomicLong(0)
    private val droppedPackets = AtomicLong(0)
    private val ackedPackets = AtomicLong(0)
    private var lastLevelPushMs = 0L

    // Audio engine
    private val isAudioRunning = AtomicBoolean(false)
    private val isLoopbackRunning = AtomicBoolean(false)
    private val voiceQueue = ArrayBlockingQueue<ByteArray>(10)
    private var audioTrack: AudioTrack? = null
    private var playbackThread: Thread? = null
    private var recordThread: Thread? = null
    private var loopbackThread: Thread? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var autoGainControl: AutomaticGainControl? = null

    fun addListener(listener: Listener) {
        listeners.add(listener)
        listener.onSnapshotChanged(snapshot)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun currentSnapshot(): EngineSnapshot = snapshot

    fun hasBlePermissions(): Boolean {
        return requiredBlePermissions().all {
            ContextCompat.checkSelfPermission(appContext, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    fun requiredBlePermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_ADVERTISE
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    fun getLocalPeerId(): String = prefs.localPeerId
    fun getLocalName(): String = prefs.localName

    fun updateIdentity(peerId: String, name: String) {
        prefs.localPeerId = peerId
        prefs.localName = name
        if (snapshot.advState == AdvState.ADVERTISING) {
            stopAdvertising()
            startAdvertising()
        }
        if (snapshot.isConnected) {
            sendHello()
        }
        updateSnapshot { it.copy(statusMessage = "Identity updated: ${prefs.localPeerId}") }
    }

    // -------------------------------------------------------------------------
    // Peripheral Role: Advertising & GATT Server
    // -------------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    fun startAdvertising(includeServiceData: Boolean = true) {
        if (!hasBlePermissions()) {
            updateSnapshot {
                it.copy(advState = AdvState.ERROR, advMessage = "Allow Bluetooth to be found nearby")
            }
            return
        }
        val adapter = btManager?.adapter
        if (adapter == null) {
            updateSnapshot {
                it.copy(advState = AdvState.ERROR, advMessage = "Bluetooth is not available on this phone")
            }
            return
        }
        if (!adapter.isEnabled) {
            updateSnapshot {
                it.copy(advState = AdvState.ERROR, advMessage = "Turn on Bluetooth to call people nearby")
            }
            return
        }
        val adv = adapter.bluetoothLeAdvertiser
        if (adv == null) {
            updateSnapshot {
                it.copy(advState = AdvState.ERROR, advMessage = "This phone cannot be found over Bluetooth")
            }
            return
        }

        stopAdvertisingInternal(resetGatt = false)
        advertiser = adv
        startGattServerIfNeeded()

        updateSnapshot { it.copy(advState = AdvState.STARTING, advMessage = "Getting ready…") }

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .build()

        // Keep primary advertisement minimal (<31 bytes) so Android & iOS never hit DATA_TOO_LARGE.
        val primaryData = AdvertiseData.Builder()
            .addServiceUuid(ParcelUuid(UTConstants.SERVICE_UUID))
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .build()

        val scanResponse = if (includeServiceData) {
            val idBytes = prefs.localPeerId.take(8).toByteArray(Charsets.UTF_8)
            AdvertiseData.Builder()
                .setIncludeDeviceName(false)
                .addServiceData(ParcelUuid(UTConstants.SERVICE_UUID), idBytes)
                .build()
        } else {
            null
        }

        val callback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
                updateSnapshot {
                    it.copy(
                        advState = AdvState.ADVERTISING,
                        advMessage = "Ready — people nearby can call you"
                    )
                }
            }

            override fun onStartFailure(errorCode: Int) {
                Log.e(TAG, "Advertise failed: $errorCode (serviceData=$includeServiceData)")
                if (errorCode == ADVERTISE_FAILED_DATA_TOO_LARGE && includeServiceData) {
                    // Retry cleanly with bare service UUID for stricter BLE controllers.
                    startAdvertising(includeServiceData = false)
                    return
                }
                val reason = when (errorCode) {
                    ADVERTISE_FAILED_DATA_TOO_LARGE -> "Could not start discovery"
                    ADVERTISE_FAILED_TOO_MANY_ADVERTISERS -> "Too many Bluetooth apps active"
                    ADVERTISE_FAILED_ALREADY_STARTED -> "Already ready"
                    ADVERTISE_FAILED_FEATURE_UNSUPPORTED -> "Not supported on this phone"
                    else -> "Please try again"
                }
                updateSnapshot {
                    it.copy(advState = AdvState.ERROR, advMessage = reason)
                }
            }
        }
        advertiseCallback = callback
        try {
            if (scanResponse != null) {
                adv.startAdvertising(settings, primaryData, scanResponse, callback)
            } else {
                adv.startAdvertising(settings, primaryData, callback)
            }
        } catch (e: Exception) {
            Log.e(TAG, "startAdvertising exception", e)
            updateSnapshot {
                it.copy(advState = AdvState.ERROR, advMessage = "Could not start Bluetooth discovery")
            }
        }
    }

    fun stopAdvertising() {
        stopAdvertisingInternal(resetGatt = false)
        updateSnapshot { it.copy(advState = AdvState.STOPPED, advMessage = "Hidden — others cannot find you") }
    }

    @SuppressLint("MissingPermission")
    private fun stopAdvertisingInternal(resetGatt: Boolean) {
        val cb = advertiseCallback
        advertiseCallback = null
        if (cb != null && hasBlePermissions()) {
            runCatching { advertiser?.stopAdvertising(cb) }
        }
        if (resetGatt) {
            runCatching { gattServer?.close() }
            gattServer = null
            serverCharacteristic = null
            serverClientDevice = null
            serverNotifyEnabled = false
        }
    }

    @SuppressLint("MissingPermission")
    private fun startGattServerIfNeeded() {
        if (gattServer != null) return
        val server = btManager?.openGattServer(appContext, gattServerCallback) ?: return
        val service = BluetoothGattService(
            UTConstants.SERVICE_UUID,
            BluetoothGattService.SERVICE_TYPE_PRIMARY
        )
        val characteristic = BluetoothGattCharacteristic(
            UTConstants.CHAR_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE or
                BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE or
                BluetoothGattCharacteristic.PROPERTY_NOTIFY or
                BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_WRITE or
                BluetoothGattCharacteristic.PERMISSION_READ
        )
        val cccd = BluetoothGattDescriptor(
            UTConstants.CCCD_UUID,
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
        )
        characteristic.addDescriptor(cccd)
        service.addCharacteristic(characteristic)

        serverCharacteristic = characteristic
        gattServer = server
        server.addService(service)
    }

    private val gattServerCallback = object : BluetoothGattServerCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            // Android fires this for every OS-level BLE connection (earbuds, watches, etc.).
            // Wait until the device actually interacts with BlueBLE's characteristic/CCCD
            // before treating it as a connected BlueBLE peer.
            if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                if (serverClientDevice?.address == device.address) {
                    serverClientDevice = null
                    serverNotifyEnabled = false
                    serverMtu = UTConstants.DEFAULT_MTU
                    if (linkRole == LinkRole.PERIPHERAL) {
                        handleLinkDisconnected("Peer disconnected")
                    }
                }
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            pendingMtuByAddress[device.address] = mtu
            if (serverClientDevice?.address == device.address) {
                serverMtu = mtu
                if (linkRole == LinkRole.PERIPHERAL) {
                    updateSnapshot { it.copy(mtu = mtu) }
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (characteristic.uuid == UTConstants.CHAR_UUID) {
                val info = "${prefs.localPeerId}|${prefs.localName}".toByteArray(Charsets.UTF_8)
                val slice = if (offset < info.size) info.copyOfRange(offset, info.size) else ByteArray(0)
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, slice)
            } else {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null)
            }
        }

        @SuppressLint("MissingPermission")
        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray
        ) {
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null)
            }
            if (descriptor.uuid == UTConstants.CCCD_UUID &&
                descriptor.characteristic?.uuid == UTConstants.CHAR_UUID
            ) {
                val enabled = value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                if (enabled) {
                    promoteServerPeer(device, notifyEnabled = true)
                    sendHello()
                } else if (serverClientDevice?.address == device.address) {
                    serverNotifyEnabled = false
                    if (linkRole == LinkRole.PERIPHERAL) {
                        updateSnapshot {
                            it.copy(
                                notifyReady = false,
                                statusMessage = "Notifications disabled"
                            )
                        }
                    }
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onDescriptorReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            descriptor: BluetoothGattDescriptor
        ) {
            val value = if (serverNotifyEnabled) {
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            } else {
                BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
            }
            gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
        }

        @SuppressLint("MissingPermission")
        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray
        ) {
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null)
            }
            if (characteristic.uuid == UTConstants.CHAR_UUID) {
                handleIncomingBytes(value, serverDevice = device)
            }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            notifyInFlight.set(false)
            synchronized(notifyLock) { notifyLock.notifyAll() }
        }
    }

    // -------------------------------------------------------------------------
    // Central Role: Scanning & GATT Client
    // -------------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    fun startScan(timeoutMs: Long = 12_000L) {
        if (!hasBlePermissions()) {
            updateSnapshot { it.copy(statusMessage = "Allow Bluetooth to find people nearby") }
            return
        }
        val adapter = btManager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            updateSnapshot { it.copy(statusMessage = "Turn on Bluetooth first") }
            return
        }
        val leScanner = adapter.bluetoothLeScanner
        if (leScanner == null) {
            updateSnapshot { it.copy(statusMessage = "Search is not supported on this phone") }
            return
        }

        stopScan()
        scanner = leScanner
        synchronized(discoveredMap) { discoveredMap.clear() }

        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val device = result.device ?: return
                val serviceData = result.scanRecord
                    ?.getServiceData(ParcelUuid(UTConstants.SERVICE_UUID))
                    ?.toString(Charsets.UTF_8)
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                val name = result.scanRecord?.deviceName?.takeIf { it.isNotBlank() }
                    ?: safeDeviceName(device)
                val peer = DiscoveredPeer(
                    address = device.address,
                    name = name,
                    peerId = serviceData,
                    rssi = result.rssi,
                    lastSeenMs = System.currentTimeMillis(),
                    device = device
                )
                val list = synchronized(discoveredMap) {
                    discoveredMap[device.address] = peer
                    discoveredMap.values.sortedByDescending { it.rssi }
                }
                updateSnapshot {
                    it.copy(
                        discoveredPeers = list,
                        statusMessage = if (list.size == 1) "Found 1 person nearby" else "Found ${list.size} people nearby"
                    )
                }
            }

            override fun onScanFailed(errorCode: Int) {
                updateSnapshot {
                    it.copy(isScanning = false, statusMessage = "Could not search nearby. Try again.")
                }
            }
        }
        scanCallback = cb

        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(UTConstants.SERVICE_UUID))
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        leScanner.startScan(listOf(filter), settings, cb)
        mainHandler.postDelayed(scanTimeoutRunnable, timeoutMs)
        updateSnapshot {
            it.copy(
                isScanning = true,
                discoveredPeers = emptyList(),
                statusMessage = "Looking for people nearby…"
            )
        }
    }

    @SuppressLint("MissingPermission")
    fun stopScan(statusOverride: String? = null) {
        mainHandler.removeCallbacks(scanTimeoutRunnable)
        val cb = scanCallback
        scanCallback = null
        if (cb != null && hasBlePermissions()) {
            runCatching { scanner?.stopScan(cb) }
        }
        val count = synchronized(discoveredMap) { discoveredMap.size }
        updateSnapshot {
            it.copy(
                isScanning = false,
                statusMessage = statusOverride
                    ?: if (it.isScanning && count == 0) "No one found nearby yet" else it.statusMessage
            )
        }
    }

    @SuppressLint("MissingPermission")
    fun connectToPeer(peer: DiscoveredPeer, autoCall: Boolean = false) {
        if (!hasBlePermissions()) {
            updateSnapshot { it.copy(statusMessage = "Allow Bluetooth to connect") }
            return
        }
        stopScan()
        disconnect()

        linkRole = LinkRole.CENTRAL
        pendingAutoCall = autoCall
        clientNotifyReady = false
        clientMtu = UTConstants.DEFAULT_MTU
        resetCounters()

        val label = peer.displayName(prefs.getContacts())
        updateSnapshot {
            it.copy(
                linkRole = LinkRole.CENTRAL,
                peerAddress = peer.address,
                peerName = peer.name,
                peerId = peer.peerId,
                statusMessage = if (autoCall) "Calling $label…" else "Connecting to $label…"
            )
        }

        bluetoothGatt = peer.device.connectGatt(
            appContext,
            false,
            gattClientCallback,
            BluetoothDevice.TRANSPORT_LE
        )
    }

    @SuppressLint("MissingPermission")
    fun disconnect() {
        pendingAutoCall = false
        stopAudioAndService()
        val gatt = bluetoothGatt
        bluetoothGatt = null
        clientCharacteristic = null
        clientNotifyReady = false
        if (gatt != null && hasBlePermissions()) {
            runCatching { gatt.disconnect() }
            runCatching { gatt.close() }
        }
        val serverClient = serverClientDevice
        serverClientDevice = null
        serverNotifyEnabled = false
        if (serverClient != null && hasBlePermissions()) {
            runCatching { gattServer?.cancelConnection(serverClient) }
        }
        handleLinkDisconnected("Disconnected")
    }

    private val gattClientCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_DISCONNECTED) {
                runCatching { gatt.close() }
                if (bluetoothGatt === gatt) {
                    bluetoothGatt = null
                    clientCharacteristic = null
                    handleLinkDisconnected("Connection error ($status)")
                }
                return
            }

            if (newState == BluetoothProfile.STATE_CONNECTED) {
                updateSnapshot {
                    it.copy(
                        isConnected = true,
                        linkRole = LinkRole.CENTRAL,
                        statusMessage = if (pendingAutoCall) "Calling…" else "Connecting…"
                    )
                }
                gatt.requestMtu(UTConstants.REQUESTED_MTU)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                runCatching { gatt.close() }
                if (bluetoothGatt === gatt) {
                    bluetoothGatt = null
                    clientCharacteristic = null
                    handleLinkDisconnected("Disconnected")
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            clientMtu = mtu
            runCatching {
                gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
            }
            runCatching {
                gatt.setPreferredPhy(
                    BluetoothDevice.PHY_LE_2M_MASK,
                    BluetoothDevice.PHY_LE_2M_MASK,
                    BluetoothDevice.PHY_OPTION_NO_PREFERRED
                )
            }
            val voiceCapable = mtu >= UTConstants.MIN_VOICE_MTU
            updateSnapshot {
                it.copy(
                    mtu = mtu,
                    statusMessage = if (voiceCapable) {
                        if (pendingAutoCall) "Calling…" else "Setting up connection…"
                    } else {
                        "Weak connection — move closer for voice"
                    }
                )
            }
            gatt.discoverServices()
        }

        override fun onPhyUpdate(gatt: BluetoothGatt, txPhy: Int, rxPhy: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                val label = when {
                    txPhy == BluetoothDevice.PHY_LE_2M && rxPhy == BluetoothDevice.PHY_LE_2M -> "2M"
                    txPhy == BluetoothDevice.PHY_LE_CODED || rxPhy == BluetoothDevice.PHY_LE_CODED -> "Coded"
                    else -> "1M"
                }
                updateSnapshot { it.copy(phyLabel = label) }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                updateSnapshot { it.copy(statusMessage = "Service discovery failed ($status)") }
                return
            }
            val service = gatt.getService(UTConstants.SERVICE_UUID)
            val characteristic = service?.getCharacteristic(UTConstants.CHAR_UUID)
            if (characteristic == null) {
                updateSnapshot { it.copy(statusMessage = "BlueBLE service not found on peer") }
                return
            }
            clientCharacteristic = characteristic
            gatt.setCharacteristicNotification(characteristic, true)

            val cccd = characteristic.getDescriptor(UTConstants.CCCD_UUID)
            if (cccd != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                } else {
                    @Suppress("DEPRECATION")
                    cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    @Suppress("DEPRECATION")
                    gatt.writeDescriptor(cccd)
                }
            } else {
                // Fallback for older v1.0 peers without CCCD
                clientNotifyReady = false
                updateSnapshot {
                    it.copy(
                        notifyReady = false,
                        statusMessage = "Connected"
                    )
                }
                sendHello()
                if (pendingAutoCall) {
                    pendingAutoCall = false
                    mainHandler.post { startCall() }
                }
            }
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            if (descriptor.uuid == UTConstants.CCCD_UUID) {
                clientNotifyReady = (status == BluetoothGatt.GATT_SUCCESS)
                updateSnapshot {
                    it.copy(
                        notifyReady = clientNotifyReady,
                        statusMessage = if (clientNotifyReady) {
                            "Connected — ready to talk"
                        } else {
                            "Connected (messages only)"
                        }
                    )
                }
                sendHello()
                if (pendingAutoCall) {
                    pendingAutoCall = false
                    mainHandler.post { startCall() }
                }
            }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                droppedPackets.incrementAndGet()
            }
            writeInFlight.set(false)
            synchronized(writeLock) { writeLock.notifyAll() }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (characteristic.uuid == UTConstants.CHAR_UUID) {
                handleIncomingBytes(value)
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (characteristic.uuid == UTConstants.CHAR_UUID) {
                @Suppress("DEPRECATION")
                characteristic.value?.let { handleIncomingBytes(it) }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Packet Routing & Outgoing Writes (Write on Central, Notify on Peripheral)
    // -------------------------------------------------------------------------

    private fun handleIncomingBytes(raw: ByteArray, serverDevice: BluetoothDevice? = null) {
        val packet = UTPacket.decode(raw) ?: run {
            droppedPackets.incrementAndGet()
            return
        }
        if (serverDevice != null) {
            promoteServerPeer(
                serverDevice,
                notifyEnabled = serverNotifyEnabled && serverClientDevice?.address == serverDevice.address
            )
        }
        rxPackets.incrementAndGet()

        when (packet.type) {
            PacketType.VOICE -> {
                if (callState != CallState.ACTIVE) {
                    // Interop with older v1.0 peers that stream VOICE without CALL_START.
                    callState = CallState.ACTIVE
                    startPlaybackOnly()
                    updateSnapshot {
                        it.copy(
                            callState = CallState.ACTIVE,
                            rxPackets = rxPackets.get(),
                            statusMessage = "Receiving voice stream"
                        )
                    }
                }
                if (!voiceQueue.offer(packet.payload)) {
                    // Drop oldest frame so latency stays low (~200 ms budget).
                    voiceQueue.poll()
                    voiceQueue.offer(packet.payload)
                    droppedPackets.incrementAndGet()
                }
            }

            PacketType.CONTROL -> {
                if (PacketChunker.isChunk(packet.payload)) {
                    val assembled = chunkReassembler.accept(packet.payload) ?: return
                    handleControlCommand(String(assembled, Charsets.UTF_8), packet.seqNum)
                } else {
                    handleControlCommand(packet.payloadAsUtf8(), packet.seqNum)
                }
            }

            PacketType.DATA -> {
                val text = packet.payloadAsUtf8()
                val sender = snapshot.displayPeerName(prefs.getContacts())
                addMessage(ChatMessage(sender, text, incoming = true, timestampMs = System.currentTimeMillis()))
                updateSnapshot {
                    it.copy(
                        rxPackets = rxPackets.get(),
                        droppedPackets = droppedPackets.get(),
                        statusMessage = "New message from $sender"
                    )
                }
            }

            else -> Unit
        }
    }

    private fun handleControlCommand(raw: String, seqNum: Int = -1) {
        val parts = raw.split("|")
        val cmd = parts.firstOrNull()?.trim().orEmpty()
        when (cmd) {
            UTConstants.CMD_HELLO, "Hello UT" -> {
                val remoteId = parts.getOrNull(1)?.takeIf { it.isNotBlank() }
                val remoteName = parts.getOrNull(2)?.takeIf { it.isNotBlank() }
                val remoteVer = parts.getOrNull(3)?.takeIf { it.isNotBlank() }
                val remoteCaps = parts.getOrNull(4)
                    ?.split(",")
                    ?.map { it.trim().lowercase() }
                    ?.filter { it.isNotEmpty() }
                    ?.toSet()
                    ?: emptySet()
                updateSnapshot {
                    val updated = it.copy(
                        peerId = remoteId ?: it.peerId,
                        peerName = remoteName ?: it.peerName,
                        peerProtocolVersion = remoteVer ?: it.peerProtocolVersion,
                        peerCaps = remoteCaps.ifEmpty { it.peerCaps }
                    )
                    updated.copy(
                        statusMessage = if (updated.callState == CallState.ACTIVE) {
                            updated.statusMessage
                        } else {
                            "Connected with ${updated.displayPeerName(prefs.getContacts())}"
                        }
                    )
                }
            }

            UTConstants.CMD_ACK -> {
                val acked = ackedPackets.incrementAndGet()
                updateSnapshot { it.copy(ackedPackets = acked) }
            }

            UTConstants.CMD_SOS -> {
                val alert = SosAlert.decode(raw) ?: return
                if (seqNum >= 0 && peerSupportsCap("ack")) {
                    sendControl("${UTConstants.CMD_ACK}|$seqNum")
                }
                handleIncomingSos(alert)
            }

            UTConstants.CMD_CALL_START -> {
                if (seqNum >= 0 && peerSupportsCap("ack")) {
                    sendControl("${UTConstants.CMD_ACK}|$seqNum")
                }
                callState = CallState.INCOMING_RINGING
                updateSnapshot {
                    it.copy(
                        callState = CallState.INCOMING_RINGING,
                        callStartedAtMs = 0L,
                        statusMessage = "${it.displayPeerName(prefs.getContacts())} is calling…"
                    )
                }
            }

            UTConstants.CMD_CALL_ACCEPT -> {
                if (callState == CallState.OUTGOING_RINGING || callState == CallState.IDLE) {
                    callState = CallState.ACTIVE
                    val startedAt = System.currentTimeMillis()
                    startFullDuplexAudio()
                    updateSnapshot {
                        it.copy(
                            callState = CallState.ACTIVE,
                            callStartedAtMs = startedAt,
                            statusMessage = "Call connected"
                        )
                    }
                }
            }

            UTConstants.CMD_CALL_END -> {
                stopAudioAndService()
                callState = CallState.IDLE
                updateSnapshot {
                    it.copy(
                        callState = CallState.IDLE,
                        callStartedAtMs = 0L,
                        micLevel = 0f,
                        statusMessage = "Call ended"
                    )
                }
            }

            UTConstants.CMD_PING -> sendControl(UTConstants.CMD_PONG)
            UTConstants.CMD_PONG -> Unit
        }
    }

    private fun handleIncomingSos(alert: SosAlert) {
        val contacts = prefs.getContacts()
        val sender = contacts.firstOrNull { it.contactId.equals(alert.originId, ignoreCase = true) }?.name
            ?: snapshot.peerName?.takeIf { !it.equals("BlueBLE Peer", ignoreCase = true) }
            ?: alert.originId
        when {
            alert.isCancelOk -> {
                updateSnapshot {
                    val sameAlert = it.incomingSos?.originId.equals(alert.originId, ignoreCase = true)
                    it.copy(
                        incomingSos = if (sameAlert) null else it.incomingSos,
                        statusMessage = "$sender says they're OK"
                    )
                }
            }
            alert.isComingAck -> {
                updateSnapshot {
                    it.copy(
                        sosComingAckFrom = sender,
                        statusMessage = "$sender is on the way"
                    )
                }
            }
            else -> {
                updateSnapshot {
                    it.copy(
                        incomingSos = alert,
                        statusMessage = "SOS from $sender"
                    )
                }
            }
        }
    }

    fun peerSupportsCap(cap: String): Boolean = snapshot.peerCaps.contains(cap.lowercase())

    private fun sendHello() {
        val payload = "${UTConstants.CMD_HELLO}|${prefs.localPeerId}|${prefs.localName}|${UTConstants.PROTOCOL_VERSION}|${UTConstants.LOCAL_CAPS}"
        sendControl(payload)
    }

    fun sendControl(command: String) {
        val bytes = command.toByteArray(Charsets.UTF_8)
        Thread { sendControlBytes(bytes) }.start()
    }

    private fun sendControlBytes(bytes: ByteArray): Boolean {
        val maxUtPayload = (activeMtu() - UTConstants.ATT_HEADER_BYTES - UTConstants.HEADER_SIZE).coerceAtLeast(0)
        if (bytes.size <= maxUtPayload) {
            val packet = UTPacket(PacketType.CONTROL, seqCounter.getAndIncrement(), bytes)
            return sendPacket(packet, reliable = true)
        }
        if (!peerSupportsCap("chk")) {
            droppedPackets.incrementAndGet()
            return false
        }
        val chunks = PacketChunker.split(chunkMsgCounter.getAndIncrement(), bytes, activeMtu())
        if (chunks.isEmpty()) {
            droppedPackets.incrementAndGet()
            return false
        }
        var allOk = true
        for (chunk in chunks) {
            val packet = UTPacket(PacketType.CONTROL, seqCounter.getAndIncrement(), chunk)
            if (!sendPacket(packet, reliable = true)) {
                allOk = false
            }
        }
        return allOk
    }

    /**
     * Triggers an SOS alert over BLE using the compact LoRa-ready SOS wire format.
     * When not connected to a peer, runs a safe simulated local alert for 1-phone preview testing.
     */
    fun sendSosAlert(includeLocation: Boolean, shortMsg: String = "Need help"): SosAlert {
        val latLon = if (includeLocation) OfflineLocationProvider.getLastKnownLatLonE5(appContext) else null
        val bat = OfflineLocationProvider.getBatteryPercent(appContext)
        val connected = snapshot.isConnected
        val alert = SosAlert(
            msgId = SosAlert.newMsgId(),
            originId = prefs.localPeerId,
            latE5 = latLon?.first,
            lonE5 = latLon?.second,
            batteryPct = bat,
            ttl = SosAlert.DEFAULT_TTL,
            flags = SosAlert.FLAG_ACTIVE,
            shortMsg = shortMsg,
            isSimulated = !connected
        )
        updateSnapshot {
            it.copy(
                outgoingSos = alert,
                sosComingAckFrom = null,
                statusMessage = if (connected) "SOS alert sent" else "Demo SOS active (no phone connected)"
            )
        }
        if (connected) {
            sendControl(alert.encode())
        } else {
            // Show simulated incoming alert banner so 1-phone testers can experience the full alert UX.
            val demoIncoming = alert.copy(
                originId = "DEMO-01",
                isSimulated = true,
                shortMsg = "Demo alert — tap I'm Coming"
            )
            updateSnapshot { it.copy(incomingSos = demoIncoming) }
        }
        return alert
    }

    fun cancelOutgoingSos() {
        val current = snapshot.outgoingSos
        if (current != null && !current.isSimulated && snapshot.isConnected) {
            val cancel = current.copy(
                flags = SosAlert.FLAG_CANCEL_OK,
                shortMsg = "I'm OK"
            )
            sendControl(cancel.encode())
        }
        updateSnapshot {
            val clearSim = it.incomingSos?.isSimulated == true
            it.copy(
                outgoingSos = null,
                sosComingAckFrom = null,
                incomingSos = if (clearSim) null else it.incomingSos,
                statusMessage = "Alert cleared — I'm OK"
            )
        }
    }

    fun sendSosComingAck(alert: SosAlert) {
        if (!alert.isSimulated && snapshot.isConnected) {
            val ack = SosAlert(
                msgId = alert.msgId,
                originId = prefs.localPeerId,
                flags = SosAlert.FLAG_ACK_COMING,
                shortMsg = "I'm coming"
            )
            sendControl(ack.encode())
        }
        updateSnapshot {
            it.copy(
                incomingSos = null,
                outgoingSos = if (alert.isSimulated) null else it.outgoingSos,
                sosComingAckFrom = if (alert.isSimulated) "Preview Confirmed" else it.sosComingAckFrom,
                statusMessage = if (alert.isSimulated) "Demo reply sent: I'm coming" else "Sent: I'm coming"
            )
        }
    }

    fun dismissIncomingSos() {
        updateSnapshot { it.copy(incomingSos = null) }
    }

    /** Self-test verifying MTU-aware chunk split/reassemble across MTU=23 and MTU=185. */
    fun runMtuChunkSelfTest(mtu: Int): String {
        val sample = SosAlert(
            msgId = "A1B2C3",
            originId = prefs.localPeerId,
            latE5 = 2861394,
            lonE5 = 7720902,
            batteryPct = 84,
            shortMsg = "Self test alert"
        ).encode().toByteArray(Charsets.UTF_8)

        val singleLimit = (mtu - UTConstants.ATT_HEADER_BYTES - UTConstants.HEADER_SIZE).coerceAtLeast(0)
        if (sample.size <= singleLimit) {
            return "MTU $mtu: fits in 1 packet (${sample.size} B / $singleLimit B max)"
        }
        val chunks = PacketChunker.split(99, sample, mtu)
        val reassembler = PacketChunker.Reassembler()
        var out: ByteArray? = null
        for (c in chunks) {
            out = reassembler.accept(c)
        }
        val ok = out != null && out.contentEquals(sample)
        return "MTU $mtu: ${chunks.size} chunks (${sample.size} B) • ${if (ok) "PASS" else "FAIL"}"
    }

    fun sendTextMessage(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        if (!snapshot.isConnected) {
            updateSnapshot { it.copy(statusMessage = "Not connected to anyone yet") }
            return
        }
        val packet = UTPacket.data(seqCounter.getAndIncrement(), clean)
        addMessage(ChatMessage(prefs.localName, clean, incoming = false, timestampMs = System.currentTimeMillis()))
        Thread {
            val ok = sendPacket(packet, reliable = true)
            updateSnapshot {
                it.copy(
                    txPackets = txPackets.get(),
                    droppedPackets = droppedPackets.get(),
                    statusMessage = if (ok) "Message sent" else "Could not send — try moving closer"
                )
            }
        }.start()
    }

    @SuppressLint("MissingPermission")
    private fun sendPacket(packet: UTPacket, reliable: Boolean): Boolean {
        if (!hasBlePermissions()) return false
        val data = packet.encode()
        val maxPayload = activeMtu() - UTConstants.ATT_HEADER_BYTES
        if (data.size > maxPayload) {
            droppedPackets.incrementAndGet()
            return false
        }

        return when (linkRole) {
            LinkRole.CENTRAL -> {
                val gatt = bluetoothGatt ?: return false
                val ch = clientCharacteristic ?: return false
                val writeType = if (reliable) {
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                } else {
                    BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                }
                val timeoutMs = if (reliable) 250L else 18L
                waitForFlag(writeInFlight, writeLock, timeoutMs)
                writeInFlight.set(true)

                val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    gatt.writeCharacteristic(ch, data, writeType) == BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    ch.writeType = writeType
                    @Suppress("DEPRECATION")
                    ch.value = data
                    @Suppress("DEPRECATION")
                    gatt.writeCharacteristic(ch)
                }
                if (ok) {
                    txPackets.incrementAndGet()
                } else {
                    writeInFlight.set(false)
                    droppedPackets.incrementAndGet()
                }
                ok
            }

            LinkRole.PERIPHERAL -> {
                val server = gattServer ?: return false
                val device = serverClientDevice ?: return false
                val ch = serverCharacteristic ?: return false
                if (!serverNotifyEnabled) {
                    droppedPackets.incrementAndGet()
                    return false
                }
                val timeoutMs = if (reliable) 250L else 18L
                waitForFlag(notifyInFlight, notifyLock, timeoutMs)
                notifyInFlight.set(true)

                val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    server.notifyCharacteristicChanged(device, ch, false, data) == BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    ch.value = data
                    @Suppress("DEPRECATION")
                    server.notifyCharacteristicChanged(device, ch, false)
                }
                if (ok) {
                    txPackets.incrementAndGet()
                } else {
                    notifyInFlight.set(false)
                    droppedPackets.incrementAndGet()
                }
                ok
            }

            LinkRole.NONE -> false
        }
    }

    private fun waitForFlag(flag: AtomicBoolean, monitor: Object, maxWaitMs: Long) {
        if (!flag.get()) return
        val deadline = System.currentTimeMillis() + maxWaitMs
        synchronized(monitor) {
            while (flag.get()) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) break
                try {
                    monitor.wait(remaining)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
    }

    private fun activeMtu(): Int = when (linkRole) {
        LinkRole.CENTRAL -> clientMtu
        LinkRole.PERIPHERAL -> serverMtu
        LinkRole.NONE -> UTConstants.DEFAULT_MTU
    }

    // -------------------------------------------------------------------------
    // Call Controls & Full-Duplex Audio
    // -------------------------------------------------------------------------

    fun startCall() {
        if (!snapshot.isConnected) {
            updateSnapshot { it.copy(statusMessage = "Pick someone nearby first") }
            return
        }
        if (!hasMicPermission()) {
            updateSnapshot { it.copy(statusMessage = "Allow microphone to make calls") }
            return
        }
        stopLoopbackTest()
        resetCounters()
        sendControl(UTConstants.CMD_CALL_START)
        callState = CallState.ACTIVE
        val startedAt = System.currentTimeMillis()
        startFullDuplexAudio()
        val status = if (activeMtu() < UTConstants.MIN_VOICE_MTU) {
            "Move closer — weak connection for voice"
        } else {
            "Call connected"
        }
        updateSnapshot {
            it.copy(
                callState = CallState.ACTIVE,
                callStartedAtMs = startedAt,
                statusMessage = status
            )
        }
    }

    fun acceptCall() {
        if (!snapshot.isConnected) return
        if (!hasMicPermission()) {
            updateSnapshot { it.copy(statusMessage = "Allow microphone to answer calls") }
            return
        }
        stopLoopbackTest()
        sendControl(UTConstants.CMD_CALL_ACCEPT)
        callState = CallState.ACTIVE
        val startedAt = System.currentTimeMillis()
        startFullDuplexAudio()
        updateSnapshot {
            it.copy(
                callState = CallState.ACTIVE,
                callStartedAtMs = startedAt,
                statusMessage = "Call connected"
            )
        }
    }

    fun endCall() {
        if (snapshot.isConnected && callState != CallState.IDLE) {
            sendControl(UTConstants.CMD_CALL_END)
        }
        stopAudioAndService()
        callState = CallState.IDLE
        updateSnapshot {
            it.copy(
                callState = CallState.IDLE,
                callStartedAtMs = 0L,
                micLevel = 0f,
                statusMessage = "Call ended"
            )
        }
    }

    fun toggleMute() {
        isMuted = !isMuted
        updateSnapshot { it.copy(isMuted = isMuted) }
    }

    fun toggleSpeaker() {
        isSpeakerOn = !isSpeakerOn
        applyAudioRouting()
        updateSnapshot { it.copy(isSpeakerOn = isSpeakerOn) }
    }

    fun setMicGain(gain: Float) {
        val clamped = gain.coerceIn(UTConstants.MIN_MIC_GAIN, UTConstants.MAX_MIC_GAIN)
        micGain = clamped
        prefs.micGain = clamped
        updateSnapshot { it.copy(micGain = clamped) }
    }

    private fun startFullDuplexAudio() {
        startPlaybackOnly()
        if (recordThread?.isAlive == true) return
        if (!hasMicPermission()) return

        isAudioRunning.set(true)
        applyAudioRouting()
        CallService.start(appContext, snapshot.displayPeerName(prefs.getContacts()))

        recordThread = Thread({ runRecorderLoop() }, "BlueBLE-TX").apply { start() }
    }

    private fun startPlaybackOnly() {
        if (playbackThread?.isAlive == true) return
        isAudioRunning.set(true)
        voiceQueue.clear()
        initAudioTrack()
        playbackThread = Thread({ runPlaybackLoop() }, "BlueBLE-RX").apply { start() }
    }

    private fun initAudioTrack() {
        if (audioTrack != null) return
        val minBufSize = AudioTrack.getMinBufferSize(
            UTConstants.SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(UTConstants.FRAME_SAMPLES * 4)

        val track = AudioTrack.Builder()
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
        track.play()
        audioTrack = track
    }

    private fun runPlaybackLoop() {
        val pcmOut = ShortArray(UTConstants.FRAME_SAMPLES * 4)
        while (isAudioRunning.get()) {
            val ulaw = try {
                voiceQueue.poll(100, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                break
            } ?: continue
            val samples = G711Codec.decodeInto(ulaw, pcmOut)
            if (samples > 0) {
                runCatching { audioTrack?.write(pcmOut, 0, samples) }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun runRecorderLoop() {
        val minBufSize = AudioRecord.getMinBufferSize(
            UTConstants.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(UTConstants.FRAME_SAMPLES * 4)

        val recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            UTConstants.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBufSize
        )
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { recorder.release() }
            updateSnapshot { it.copy(statusMessage = "AudioRecord failed to initialize") }
            return
        }

        attachVoiceEffects(recorder.audioSessionId)
        val pcmBuffer = ShortArray(UTConstants.FRAME_SAMPLES)
        var statsCounter = 0

        try {
            recorder.startRecording()
            while (isAudioRunning.get() && callState == CallState.ACTIVE) {
                val read = recorder.read(pcmBuffer, 0, UTConstants.FRAME_SAMPLES)
                if (read <= 0) continue

                val level = if (isMuted) 0f else G711Codec.rmsNormalized(pcmBuffer, read, micGain)
                maybePushAudioStats(level)

                if (isMuted) continue

                val ulaw = G711Codec.encodeWithGain(pcmBuffer, read, micGain)
                val packet = UTPacket(PacketType.VOICE, seqCounter.getAndIncrement(), ulaw)
                sendPacket(packet, reliable = false)

                statsCounter++
                if (statsCounter % 25 == 0) {
                    updateSnapshot {
                        it.copy(
                            txPackets = txPackets.get(),
                            rxPackets = rxPackets.get(),
                            droppedPackets = droppedPackets.get(),
                            micLevel = level
                        )
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Recorder loop error", e)
        } finally {
            releaseVoiceEffects()
            runCatching { recorder.stop() }
            runCatching { recorder.release() }
        }
    }

    private fun attachVoiceEffects(sessionId: Int) {
        releaseVoiceEffects()
        runCatching {
            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
            }
        }
        runCatching {
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(sessionId)?.apply { enabled = true }
            }
        }
        runCatching {
            if (AutomaticGainControl.isAvailable()) {
                autoGainControl = AutomaticGainControl.create(sessionId)?.apply { enabled = true }
            }
        }
    }

    private fun releaseVoiceEffects() {
        runCatching { echoCanceler?.release() }
        runCatching { noiseSuppressor?.release() }
        runCatching { autoGainControl?.release() }
        echoCanceler = null
        noiseSuppressor = null
        autoGainControl = null
    }

    private fun stopAudioAndService() {
        isAudioRunning.set(false)
        recordThread?.interrupt()
        playbackThread?.interrupt()
        recordThread = null
        playbackThread = null
        voiceQueue.clear()
        releaseVoiceEffects()
        val track = audioTrack
        audioTrack = null
        if (track != null) {
            runCatching { track.stop() }
            runCatching { track.release() }
        }
        restoreAudioRouting()
        CallService.stop(appContext)
    }

    private fun applyAudioRouting() {
        val mgr = audioManager ?: return
        runCatching {
            mgr.mode = AudioManager.MODE_IN_COMMUNICATION
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val targetType = if (isSpeakerOn) {
                    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                } else {
                    AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                }
                val device = mgr.availableCommunicationDevices.firstOrNull { it.type == targetType }
                if (device != null) {
                    mgr.setCommunicationDevice(device)
                }
            } else {
                @Suppress("DEPRECATION")
                mgr.isSpeakerphoneOn = isSpeakerOn
            }
        }
    }

    private fun restoreAudioRouting() {
        val mgr = audioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                mgr.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                mgr.isSpeakerphoneOn = false
            }
            mgr.mode = AudioManager.MODE_NORMAL
        }
    }

    // -------------------------------------------------------------------------
    // Local Mic Loopback Test
    // -------------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    fun startLoopbackTest() {
        if (!hasMicPermission()) {
            updateSnapshot { it.copy(statusMessage = "Microphone permission required") }
            return
        }
        if (callState == CallState.ACTIVE) {
            updateSnapshot { it.copy(statusMessage = "End active call before loopback test") }
            return
        }
        if (isLoopbackRunning.getAndSet(true)) {
            stopLoopbackTest()
            return
        }

        updateSnapshot {
            it.copy(isLoopbackRunning = true, statusMessage = "Loopback active — speak now (5s)")
        }

        loopbackThread = Thread({
            val minBuf = AudioRecord.getMinBufferSize(
                UTConstants.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(UTConstants.FRAME_SAMPLES * 4)

            val recorder = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                UTConstants.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf
            )
            val player = AudioTrack.Builder()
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
                .setBufferSizeInBytes(minBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()

            val buffer = ShortArray(UTConstants.FRAME_SAMPLES)
            val decoded = ShortArray(UTConstants.FRAME_SAMPLES)
            try {
                recorder.startRecording()
                player.play()
                val endMs = System.currentTimeMillis() + 5_000L
                while (isLoopbackRunning.get() && System.currentTimeMillis() < endMs) {
                    val read = recorder.read(buffer, 0, buffer.size)
                    if (read > 0) {
                        val level = G711Codec.rmsNormalized(buffer, read, micGain)
                        maybePushAudioStats(level)
                        // Run through actual G.711 codec so you hear real call quality.
                        val encoded = G711Codec.encodeWithGain(buffer, read, micGain)
                        val count = G711Codec.decodeInto(encoded, decoded)
                        player.write(decoded, 0, count)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Loopback error", e)
            } finally {
                runCatching { recorder.stop() }
                runCatching { recorder.release() }
                runCatching { player.stop() }
                runCatching { player.release() }
                isLoopbackRunning.set(false)
                updateSnapshot {
                    it.copy(
                        isLoopbackRunning = false,
                        micLevel = 0f,
                        statusMessage = "Loopback test complete"
                    )
                }
            }
        }, "BlueBLE-Loopback").apply { start() }
    }

    fun stopLoopbackTest() {
        isLoopbackRunning.set(false)
        loopbackThread?.interrupt()
        loopbackThread = null
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun promoteServerPeer(device: BluetoothDevice, notifyEnabled: Boolean) {
        if (linkRole == LinkRole.CENTRAL && snapshot.isConnected) return
        val isNewPeer = serverClientDevice?.address != device.address || linkRole != LinkRole.PERIPHERAL || !snapshot.isConnected
        serverClientDevice = device
        serverNotifyEnabled = notifyEnabled
        linkRole = LinkRole.PERIPHERAL
        pendingMtuByAddress[device.address]?.let { cachedMtu ->
            serverMtu = cachedMtu
        }
        if (isNewPeer) {
            resetCounters()
        }
        val name = safeDeviceName(device)
        updateSnapshot {
            it.copy(
                linkRole = LinkRole.PERIPHERAL,
                isConnected = true,
                peerAddress = device.address,
                peerName = it.peerName?.takeIf { !isNewPeer } ?: name,
                peerId = it.peerId?.takeIf { !isNewPeer },
                mtu = serverMtu,
                notifyReady = notifyEnabled,
                statusMessage = if (notifyEnabled) "Connected — ready to talk" else "Connected with $name"
            )
        }
    }

    private fun handleLinkDisconnected(message: String) {
        pendingAutoCall = false
        chunkReassembler.clear()
        pendingMtuByAddress.clear()
        serverMtu = UTConstants.DEFAULT_MTU
        stopAudioAndService()
        linkRole = LinkRole.NONE
        callState = CallState.IDLE
        clientNotifyReady = false
        serverNotifyEnabled = false
        updateSnapshot {
            it.copy(
                linkRole = LinkRole.NONE,
                isConnected = false,
                peerAddress = null,
                peerName = null,
                peerId = null,
                peerProtocolVersion = null,
                peerCaps = emptySet(),
                mtu = UTConstants.DEFAULT_MTU,
                phyLabel = "1M",
                notifyReady = false,
                callState = CallState.IDLE,
                callStartedAtMs = 0L,
                micLevel = 0f,
                statusMessage = message
            )
        }
    }

    private fun resetCounters() {
        txPackets.set(0)
        rxPackets.set(0)
        droppedPackets.set(0)
        ackedPackets.set(0)
    }

    /** Deterministic role tie-breaker when both phones scan and advertise simultaneously. */
    fun shouldActAsCentral(localId: String, remoteId: String): Boolean =
        localId.uppercase() >= remoteId.uppercase()

    private fun addMessage(msg: ChatMessage) {
        synchronized(messages) {
            messages.addLast(msg)
            while (messages.size > UTConstants.MAX_RECENT_MESSAGES) {
                messages.removeFirst()
            }
        }
        val copy = synchronized(messages) { messages.toList() }
        updateSnapshot { it.copy(messages = copy) }
    }

    private fun maybePushAudioStats(level: Float) {
        val now = System.currentTimeMillis()
        if (now - lastLevelPushMs < 80L) return
        lastLevelPushMs = now
        updateSnapshot {
            it.copy(
                micLevel = level,
                txPackets = txPackets.get(),
                rxPackets = rxPackets.get(),
                droppedPackets = droppedPackets.get()
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun safeDeviceName(device: BluetoothDevice): String {
        return try {
            device.name?.takeIf { it.isNotBlank() } ?: "BlueBLE Device"
        } catch (_: SecurityException) {
            "BlueBLE Device"
        }
    }

    private fun updateSnapshot(transform: (EngineSnapshot) -> EngineSnapshot) {
        val updated = synchronized(lock) {
            val next = transform(snapshot)
            snapshot = next
            next
        }
        mainHandler.post {
            for (listener in listeners) {
                listener.onSnapshotChanged(updated)
            }
        }
    }

    companion object {
        private const val TAG = "BlueBLE"

        @Volatile
        private var instance: BleCallEngine? = null

        fun getInstance(context: Context): BleCallEngine {
            return instance ?: synchronized(this) {
                instance ?: BleCallEngine(context).also { instance = it }
            }
        }
    }
}

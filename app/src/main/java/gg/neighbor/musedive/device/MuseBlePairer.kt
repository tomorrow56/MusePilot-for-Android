// Portions adapted from the Muse Gadget SDK (linux/src/musegadget/ble_setup.py) and
// MuseDive for iPhone (Scripts/muse-pair.swift).
// Copyright (c) Meta Platforms, Inc. and affiliates. Licensed under the Apache License, Version 2.0.
package gg.neighbor.musedive.device

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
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
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import gg.neighbor.musedive.core.MuseBleChunkAssembler
import gg.neighbor.musedive.core.MuseBleFraming
import gg.neighbor.musedive.core.MuseConstants
import gg.neighbor.musedive.core.MusePairingException
import gg.neighbor.musedive.core.MusePairingRecord
import gg.neighbor.musedive.core.MusePairingSession
import gg.neighbor.musedive.core.MuseServerHosts
import gg.neighbor.musedive.core.MuseVMSelector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.TimeUnit

enum class BlePairingPhase {
    IDLE,
    ADVERTISING,
    CONNECTED,
    CONFIRMED,
    VERIFYING,
    PAIRED,
    ERROR,
}

data class BlePairingState(
    val phase: BlePairingPhase = BlePairingPhase.IDLE,
    val status: String = "",
    val deviceName: String = "",
    val nodeId: String = "",
)

/**
 * On-device Android BLE Peripheral pairer for Muse Gadget Community Pairing v5.
 * Advertises the Muse Link Setup service UUID (`7fdd3d1c-38ea-46cf-8b46-314ecf5f240c`),
 * completes the P-256 + HKDF + AES-GCM handshake with the Muse app, verifies the
 * provisioned token against `/fetch_vms`, and saves the pairing record directly to [MuseBridge].
 */
class MuseBlePairer(
    private val context: Context,
    private val museBridge: MuseBridge,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private val _state = MutableStateFlow(BlePairingState())
    val state: StateFlow<BlePairingState> = _state.asStateFlow()

    private val lock = Any()
    private val serviceUuid = UUID.fromString(MuseConstants.SERVICE_UUID)
    private val rxUuid = UUID.fromString(MuseConstants.RX_UUID)
    private val txUuid = UUID.fromString(MuseConstants.TX_UUID)
    private val cccdUuid = UUID.fromString(MuseConstants.CCCD_UUID)

    private var btAdapter: BluetoothAdapter? = null
    private var originalAdapterName: String? = null
    private var gattServer: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var txChar: BluetoothGattCharacteristic? = null
    private var session: MusePairingSession? = null
    private var sdkToken: String = ""
    private var pendingAdvStart: (() -> Unit)? = null

    private var subscribedDevice: BluetoothDevice? = null
    private var currentMtu: Int = 23
    private var plaintextBlocked = false
    private var completed = false

    private val assembler = MuseBleChunkAssembler()
    private val txQueue = ArrayDeque<ByteArray>()
    private var txInFlight = false
    private var lastTxValue = ByteArray(0)
    private val preparedWriteBuf = ByteArrayOutputStream()

    fun hasRequiredPermissions(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val adv = ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_ADVERTISE)
        val conn = ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT)
        return adv == PackageManager.PERMISSION_GRANTED && conn == PackageManager.PERMISSION_GRANTED
    }

    fun requiredPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_ADVERTISE,
                Manifest.permission.BLUETOOTH_CONNECT,
            )
        } else {
            emptyArray()
        }

    @SuppressLint("MissingPermission")
    fun start(rawToken: String): String? {
        val token = rawToken.trim()
        if (!token.startsWith("mgst_") || token.length < 12) {
            return "SDK token must start with mgst_"
        }
        if (!hasRequiredPermissions()) {
            return "Bluetooth permissions are required"
        }

        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter: BluetoothAdapter? = btManager?.adapter
        if (adapter == null) {
            return "Bluetooth is not available on this device"
        }
        if (!adapter.isEnabled) {
            return "Please turn Bluetooth on first"
        }
        val leAdvertiser = adapter.bluetoothLeAdvertiser
            ?: return "BLE Peripheral advertising is not supported on this device"

        stop()

        val hex6 = "%06x".format(SecureRandom().nextInt(0x1000000))
        val mac = "02:ad:70:${hex6.substring(0, 2)}:${hex6.substring(2, 4)}:${hex6.substring(4, 6)}"
        val nodeId = "gadget-$hex6"
        val deviceId = "hatch-link:$mac"
        val targetBleName = "MuseGadget${hex6.uppercase()}"

        val prevName = runCatching { adapter.name }.getOrNull()
        val renamed = runCatching { adapter.setName(targetBleName) }.getOrDefault(false)
        val advertisedName = if (renamed) targetBleName else prevName.orEmpty().ifEmpty { targetBleName }

        synchronized(lock) {
            btAdapter = adapter
            if (renamed && !prevName.isNullOrEmpty() && !prevName.startsWith("MuseGadget")) {
                originalAdapterName = prevName
            }
            sdkToken = token
            session = MusePairingSession(
                nodeId = nodeId,
                deviceId = deviceId,
                mac = mac,
                firmwareVersion = "0.2.0",
                sdkToken = token,
            )
            subscribedDevice = null
            currentMtu = 23
            plaintextBlocked = false
            completed = false
            assembler.reset()
            txQueue.clear()
            txInFlight = false
            lastTxValue = ByteArray(0)
            preparedWriteBuf.reset()
        }

        val server = btManager.openGattServer(context, gattCallback)
            ?: return "Failed to open Android BLE GATT server"

        val rx = BluetoothGattCharacteristic(
            rxUuid,
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE,
        )
        val tx = BluetoothGattCharacteristic(
            txUuid,
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ,
        )
        val cccd = BluetoothGattDescriptor(
            cccdUuid,
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
        )
        tx.addDescriptor(cccd)

        val service = BluetoothGattService(serviceUuid, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        service.addCharacteristic(rx)
        service.addCharacteristic(tx)

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setConnectable(true)
            .setTimeout(0)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .build()

        // Primary advertisement carries the 128-bit Muse Link Setup Service UUID;
        // scan response carries the MuseGadgetXXXXXX device name so both fit in 31 bytes.
        val advData = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceUuid(ParcelUuid(serviceUuid))
            .build()

        val scanResp = AdvertiseData.Builder()
            .setIncludeDeviceName(true)
            .build()

        synchronized(lock) {
            gattServer = server
            advertiser = leAdvertiser
            txChar = tx
            pendingAdvStart = {
                scope.launch {
                    if (renamed) delay(300)
                    val activeAdv = synchronized(lock) { advertiser } ?: return@launch
                    val actualName = runCatching { adapter.name }.getOrNull().orEmpty().ifEmpty { advertisedName }
                    _state.update {
                        it.copy(
                            phase = BlePairingPhase.ADVERTISING,
                            status = "Advertising as $actualName ($nodeId)",
                            deviceName = actualName,
                            nodeId = nodeId,
                        )
                    }
                    runCatching {
                        activeAdv.startAdvertising(settings, advData, scanResp, advertiseCallback)
                    }.onFailure { err ->
                        _state.update {
                            it.copy(
                                phase = BlePairingPhase.ERROR,
                                status = "BLE advertising failed: ${err.message}",
                            )
                        }
                        stop()
                    }
                }
            }
        }

        _state.value = BlePairingState(
            phase = BlePairingPhase.ADVERTISING,
            status = "Starting BLE service as $advertisedName ($nodeId)…",
            deviceName = advertisedName,
            nodeId = nodeId,
        )

        if (!server.addService(service)) {
            stop()
            return "Failed to register Muse BLE GATT service"
        }
        return null
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        val adv: BluetoothLeAdvertiser?
        val srv: BluetoothGattServer?
        val adapterToRestore: BluetoothAdapter?
        val origName: String?
        synchronized(lock) {
            adv = advertiser
            srv = gattServer
            adapterToRestore = btAdapter
            origName = originalAdapterName
            advertiser = null
            gattServer = null
            txChar = null
            btAdapter = null
            originalAdapterName = null
            pendingAdvStart = null
            subscribedDevice = null
            txQueue.clear()
            txInFlight = false
            assembler.reset()
            preparedWriteBuf.reset()
            session?.reset()
            session = null
        }
        runCatching { adv?.stopAdvertising(advertiseCallback) }
        runCatching { srv?.clearServices() }
        runCatching { srv?.close() }
        if (!origName.isNullOrEmpty()) {
            runCatching { adapterToRestore?.setName(origName) }
        }
        if (_state.value.phase != BlePairingPhase.PAIRED) {
            _state.value = BlePairingState(phase = BlePairingPhase.IDLE)
        }
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            // Already marked ADVERTISING in start()
        }

        override fun onStartFailure(errorCode: Int) {
            _state.update {
                it.copy(
                    phase = BlePairingPhase.ERROR,
                    status = "BLE advertising failed (code $errorCode)",
                )
            }
            stop()
        }
    }

    @SuppressLint("MissingPermission")
    private val gattCallback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService?) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                _state.update {
                    it.copy(
                        phase = BlePairingPhase.ERROR,
                        status = "Failed to add Muse GATT service (status $status)",
                    )
                }
                stop()
                return
            }
            val startFn = synchronized(lock) {
                val fn = pendingAdvStart
                pendingAdvStart = null
                fn
            }
            startFn?.invoke()
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                synchronized(lock) {
                    if (subscribedDevice?.address == device.address) {
                        subscribedDevice = null
                        txQueue.clear()
                        txInFlight = false
                        if (!completed) {
                            assembler.reset()
                            preparedWriteBuf.reset()
                            plaintextBlocked = false
                            session?.reset()
                            _state.update {
                                it.copy(
                                    phase = BlePairingPhase.ADVERTISING,
                                    status = "Muse app disconnected; still advertising…",
                                )
                            }
                        }
                    }
                }
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            synchronized(lock) {
                currentMtu = mtu.coerceIn(23, 185)
            }
        }

        override fun onDescriptorReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            descriptor: BluetoothGattDescriptor,
        ) {
            val value = synchronized(lock) {
                if (descriptor.uuid == cccdUuid && subscribedDevice?.address == device.address) {
                    BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                } else {
                    BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
                }
            }
            gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            if (descriptor.uuid == cccdUuid) {
                val enable = value != null && (
                    value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ||
                        value.contentEquals(BluetoothGattDescriptor.ENABLE_INDICATION_VALUE)
                    )
                synchronized(lock) {
                    if (enable) {
                        subscribedDevice = device
                        _state.update {
                            it.copy(
                                phase = BlePairingPhase.CONNECTED,
                                status = "Muse app connected via BLE…",
                            )
                        }
                    } else if (subscribedDevice?.address == device.address) {
                        subscribedDevice = null
                        txQueue.clear()
                        txInFlight = false
                        if (!completed) {
                            assembler.reset()
                            plaintextBlocked = false
                            session?.reset()
                        }
                    }
                }
            }
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
            }
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic,
        ) {
            if (characteristic.uuid != txUuid) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_READ_NOT_PERMITTED, offset, null)
                return
            }
            val data = synchronized(lock) { lastTxValue }
            if (offset > data.size) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null)
                return
            }
            val slice = data.copyOfRange(offset, data.size)
            gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, slice)
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            if (characteristic.uuid != rxUuid) {
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_WRITE_NOT_PERMITTED, offset, null)
                }
                return
            }
            val bytes = value ?: ByteArray(0)
            val messageToHandle: ByteArray? = synchronized(lock) {
                val sub = subscribedDevice
                if (sub != null && sub.address != device.address) {
                    if (responseNeeded) {
                        gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_WRITE_NOT_PERMITTED, offset, null)
                    }
                    return
                }
                if (preparedWrite) {
                    if (offset == 0) preparedWriteBuf.reset()
                    preparedWriteBuf.write(bytes)
                    if (responseNeeded) {
                        gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, bytes)
                    }
                    return
                }
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, bytes)
                }
                assembler.feed(bytes)
            }
            if (messageToHandle != null) {
                handleMessage(messageToHandle, decrypted = false)
            }
        }

        override fun onExecuteWrite(device: BluetoothDevice, requestId: Int, execute: Boolean) {
            val assembled: ByteArray? = synchronized(lock) {
                val full = if (execute) preparedWriteBuf.toByteArray() else null
                preparedWriteBuf.reset()
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                if (full != null) assembler.feed(full) else null
            }
            if (assembled != null) {
                handleMessage(assembled, decrypted = false)
            }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            synchronized(lock) {
                txInFlight = false
                drainTxLocked()
            }
        }
    }

    private fun handleMessage(raw: ByteArray, decrypted: Boolean) {
        val obj = try {
            JSONObject(String(raw, Charsets.UTF_8))
        } catch (_: Exception) {
            sendStatus("error_invalid_command")
            return
        }
        val action = obj.optString("action", "")
        val sess = synchronized(lock) { session } ?: return

        if (!decrypted && action == "pairing_client_hello") {
            try {
                val ready = synchronized(lock) {
                    val r = sess.handleHello(obj)
                    plaintextBlocked = true
                    r
                }
                sendJson(ready)
            } catch (e: MusePairingException) {
                sendStatus(e.status)
            } catch (_: Exception) {
                sendStatus("error_pairing_invalid_hello")
            }
        } else if (!decrypted && action == "pairing_encrypted") {
            try {
                val plain = synchronized(lock) { sess.decrypt(obj) }
                handleMessage(plain.toByteArray(Charsets.UTF_8), decrypted = true)
            } catch (e: MusePairingException) {
                sendStatus(e.status)
            } catch (_: Exception) {
                sendStatus("error_pairing_decrypt")
            }
        } else if (action == "get_device_info") {
            sendJson(sess.deviceInfo(networkReady = true))
        } else if (!decrypted && synchronized(lock) { plaintextBlocked }) {
            // Ignore plaintext after pairing started
        } else if (!decrypted && action in SENSITIVE_ACTIONS) {
            sendStatus("error_encryption_required")
        } else if (decrypted && action == "pairing_client_finished") {
            val ok = synchronized(lock) { sess.handleClientFinished(obj) }
            if (ok) {
                _state.update {
                    it.copy(
                        phase = BlePairingPhase.CONFIRMED,
                        status = "Pairing confirmed by Muse app; awaiting credentials…",
                    )
                }
                sendStatus("pairing_confirmed")
            } else {
                sendStatus("error_pairing_decrypt")
            }
        } else if (decrypted && action in SENSITIVE_ACTIONS && !sess.isConfirmed) {
            sendStatus("error_pairing_confirm_required")
        } else if (decrypted && action == "wifi_scan") {
            val resp = JSONObject().apply {
                put("type", "wifi_scan_result")
                put(
                    "networks",
                    JSONArray().put(
                        JSONObject().apply {
                            put("ssid", "Use current connection")
                            put("rssi", -40)
                            put("secure", false)
                        },
                    ),
                )
            }
            sendEncryptedJson(resp)
        } else if (decrypted && action == "provision_v2") {
            handleProvision(obj, sess)
        } else {
            sendStatus("error_unknown_action")
        }
    }

    private fun handleProvision(cmd: JSONObject, sess: MusePairingSession) {
        val ssid = cmd.opt("ssid") as? String
        val password = cmd.opt("password") as? String
        val accessToken = cmd.optString("access_token", "")
        val refreshToken = cmd.optString("refresh_token", "")
        val tokenType = cmd.optString("token_type", "")
        if (ssid == null || password == null || accessToken.isEmpty() || refreshToken.isEmpty() || tokenType != "device") {
            sendStatus("error_missing_credentials")
            return
        }

        val apiUrl = cmd.optString("api_url", "")
        val apiUrlV2 = cmd.optString("api_url_v2", "")
        val noiseHost = cmd.optString("noise_host", "")
        if (!MuseServerHosts.apiAllowed(apiUrl) ||
            !MuseServerHosts.apiAllowed(apiUrlV2) ||
            !MuseServerHosts.noiseAllowed(noiseHost)
        ) {
            sendStatus("error_invalid_host")
            return
        }

        val canProvision = synchronized(lock) { sess.markProvisioning() }
        if (!canProvision) {
            sendStatus("error_pairing_confirm_required")
            return
        }

        val record = MusePairingRecord(
            nodeId = sess.nodeId,
            accessToken = accessToken,
            refreshToken = refreshToken,
            username = cmd.optString("username", ""),
            apiUrl = apiUrl,
            apiUrlV2 = apiUrlV2.ifEmpty { MuseConstants.DEFAULT_API_BASE },
            noiseHost = noiseHost.ifEmpty { MuseConstants.DEFAULT_NOISE_HOST },
            preferredVmId = MuseVMSelector.sanitizePreferredVm(cmd.opt("preferred_vm_id")),
            sdkToken = synchronized(lock) { sdkToken },
        )

        _state.update {
            it.copy(
                phase = BlePairingPhase.VERIFYING,
                status = "Verifying credentials with Muse…",
            )
        }

        sendStatus("wifi_connecting")
        sendStatus("wifi_connected")

        scope.launch {
            val root = MuseServerHosts.apiRoot(record.apiUrlV2)
            val req = Request.Builder()
                .url("$root/fetch_vms")
                .header("Authorization", "Bearer ${record.accessToken}")
                .header("X-API-Version", "1.0.0")
                .header("User-Agent", "musedive-android/0.2.0")
                .get()
                .build()
            val ok = try {
                http.newCall(req).execute().use { resp -> resp.code == 200 }
            } catch (_: Exception) {
                false
            }
            if (!ok) {
                _state.update {
                    it.copy(
                        phase = BlePairingPhase.ERROR,
                        status = "Credential verification failed against Muse API",
                    )
                }
                sendStatus("error_auth_failed")
                return@launch
            }

            synchronized(lock) { completed = true }
            museBridge.savePairingRecord(record)
            sendStatus("auth_ok")
            _state.update {
                it.copy(
                    phase = BlePairingPhase.PAIRED,
                    status = "Paired with Muse (${record.nodeId})",
                    nodeId = record.nodeId,
                )
            }
            delay(1500)
            stop()
        }
    }

    private fun sendJson(obj: JSONObject) {
        val data = obj.toString().toByteArray(Charsets.UTF_8)
        synchronized(lock) {
            val chunks = try {
                MuseBleFraming.encodeChunks(data, mtu = currentMtu)
            } catch (_: Exception) {
                return
            }
            for (pkt in chunks) txQueue.addLast(pkt)
            drainTxLocked()
        }
    }

    private fun sendEncryptedJson(obj: JSONObject) {
        val env = synchronized(lock) { session?.encryptJson(obj.toString()) } ?: return
        sendJson(env)
    }

    private fun sendStatus(status: String) {
        val env = synchronized(lock) { session?.encryptStatus(status) }
        if (env != null) {
            sendJson(env)
        } else {
            synchronized(lock) {
                txQueue.addLast(status.toByteArray(Charsets.UTF_8))
                drainTxLocked()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun drainTxLocked() {
        if (txInFlight || txQueue.isEmpty()) return
        val device = subscribedDevice ?: return
        val server = gattServer ?: return
        val char = txChar ?: return

        val next = txQueue.removeFirst()
        lastTxValue = next
        txInFlight = true
        val sent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            server.notifyCharacteristicChanged(device, char, false, next) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            char.value = next
            @Suppress("DEPRECATION")
            server.notifyCharacteristicChanged(device, char, false)
        }
        if (!sent) {
            txInFlight = false
            txQueue.addFirst(next)
        }
    }

    companion object {
        private val SENSITIVE_ACTIONS = setOf(
            "provision",
            "provision_v2",
            "wifi_scan",
            "ota",
            "device.ota",
            "unpair",
            "set_wifi",
            "set_auth",
        )
    }
}

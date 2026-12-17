// Portions translated from the Muse Gadget SDK (linux/src/musegadget/: pairing.py, ble_framing.py,
// server_hosts.py, ble_setup.py, muse_api.py) and MuseDive for iPhone.
// Copyright (c) Meta Platforms, Inc. and affiliates. Licensed under the Apache License, Version 2.0.
package gg.neighbor.musedive.core

import org.bouncycastle.asn1.sec.SECNamedCurves
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

object MuseConstants {
    const val SERVICE_UUID = "7fdd3d1c-38ea-46cf-8b46-314ecf5f240c"
    const val RX_UUID = "4d593029-28a2-4a6e-a1f0-3c2d5e8f9b01"
    const val TX_UUID = "d75dc4ca-7b2b-4e9c-8f0a-1d2e3f4a5b6c"
    const val CCCD_UUID = "00002902-0000-1000-8000-00805f9b34fb"
    const val DEFAULT_API_BASE = "https://api.muse.ai"
    const val DEFAULT_NOISE_HOST = "hatch.metaaivm.com"
    val ALLOWED_API_URLS = setOf("https://api.muse.ai", "https://hatch-api.meta.ai")
    val ALLOWED_NOISE_HOSTS = setOf("hatch.metaaivm.com")
}

object MuseServerHosts {
    fun apiAllowed(url: String?): Boolean {
        if (url.isNullOrEmpty()) return true
        return url in MuseConstants.ALLOWED_API_URLS
    }

    fun noiseAllowed(host: String?): Boolean {
        if (host.isNullOrEmpty()) return true
        return host in MuseConstants.ALLOWED_NOISE_HOSTS
    }

    fun apiRoot(apiUrlV2: String?): String {
        val chosen = if (apiAllowed(apiUrlV2)) apiUrlV2.orEmpty() else ""
        val base = chosen.ifEmpty { MuseConstants.DEFAULT_API_BASE }
        return if (base.endsWith("/")) base.dropLast(1) else base
    }

    fun noiseHost(saved: String?): String {
        if (saved.isNullOrEmpty() || !noiseAllowed(saved)) {
            return MuseConstants.DEFAULT_NOISE_HOST
        }
        return saved
    }
}

data class MusePairingRecord(
    val nodeId: String,
    val accessToken: String,
    val refreshToken: String,
    val username: String = "",
    val apiUrl: String = "",
    val apiUrlV2: String = MuseConstants.DEFAULT_API_BASE,
    val noiseHost: String = MuseConstants.DEFAULT_NOISE_HOST,
    val preferredVmId: String = "",
    val sdkToken: String? = null,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("node_id", nodeId)
        put("access_token", accessToken)
        put("refresh_token", refreshToken)
        put("username", username)
        put("api_url", apiUrl)
        put("api_url_v2", apiUrlV2)
        put("noise_host", noiseHost)
        put("preferred_vm_id", preferredVmId)
        if (!sdkToken.isNullOrEmpty()) put("sdk_token", sdkToken)
    }

    companion object {
        fun fromJsonString(text: String): MusePairingRecord? {
            return try {
                val obj = JSONObject(text.trim())
                val nodeId = obj.optString("node_id", "").trim()
                val accessToken = obj.optString("access_token", "").trim()
                val refreshToken = obj.optString("refresh_token", "").trim()
                if (nodeId.isEmpty() || accessToken.isEmpty() || refreshToken.isEmpty()) return null
                MusePairingRecord(
                    nodeId = nodeId,
                    accessToken = accessToken,
                    refreshToken = refreshToken,
                    username = obj.optString("username", ""),
                    apiUrl = obj.optString("api_url", ""),
                    apiUrlV2 = obj.optString("api_url_v2", "").ifEmpty { MuseConstants.DEFAULT_API_BASE },
                    noiseHost = obj.optString("noise_host", "").ifEmpty { MuseConstants.DEFAULT_NOISE_HOST },
                    preferredVmId = obj.optString("preferred_vm_id", ""),
                    sdkToken = if (obj.has("sdk_token") && !obj.isNull("sdk_token")) {
                        obj.optString("sdk_token", "").ifEmpty { null }
                    } else null,
                )
            } catch (_: Exception) {
                null
            }
        }
    }
}

data class MuseVM(
    val vmId: String,
    val vmName: String,
    val vmUrl: String,
    val vmAuthToken: String,
    val isDefault: Boolean,
)

object MuseVMSelector {
    fun sessionId(vm: MuseVM): String {
        if (vm.vmId.isNotEmpty()) return vm.vmId
        val schemeIdx = vm.vmUrl.indexOf("://")
        if (schemeIdx < 0) return ""
        val host = vm.vmUrl.substring(schemeIdx + 3)
        val dotIdx = host.indexOf('.')
        if (dotIdx <= 0) return ""
        val label = host.substring(0, dotIdx)
        val valid = label.all { c ->
            (c in 'a'..'z') || (c in 'A'..'Z') || (c in '0'..'9') || c == '-'
        }
        return if (valid) label else ""
    }

    fun select(vms: List<MuseVM>, preferred: String): Pair<MuseVM, String>? {
        val valid = vms.mapNotNull { vm ->
            val sid = sessionId(vm)
            if (sid.isEmpty()) null else vm to sid
        }
        if (valid.isEmpty()) return null
        if (preferred.isNotEmpty()) {
            valid.firstOrNull { it.second == preferred }?.let { return it }
        }
        valid.firstOrNull { it.first.isDefault }?.let { return it }
        return valid.first()
    }

    fun sanitizePreferredVm(value: Any?): String {
        val s = value as? String ?: return ""
        if (s.isEmpty() || s.length > 64) return ""
        if (!s.all { it.code in 0x21..0x7E }) return ""
        return s
    }
}

// MARK: - BLE Chunk Framing

class MusePairingException(val status: String) : Exception(status)

object MuseBleFraming {
    const val CHUNK_MAGIC: Byte = 0xFE.toByte()
    const val HEADER_BYTES = 3
    const val MAX_PACKET_BYTES = 160
    const val MAX_CHUNKS = 255
    const val MAX_MESSAGE_BYTES = 8192

    fun encodeChunks(data: ByteArray, mtu: Int = 23): List<ByteArray> {
        val notifyMax = minOf(if (mtu > 3) mtu - 3 else 20, MAX_PACKET_BYTES)
        val usable = maxOf(1, notifyMax - HEADER_BYTES)
        if (data.isEmpty()) {
            return listOf(byteArrayOf(CHUNK_MAGIC, 0, 1))
        }
        val total = (data.size + usable - 1) / usable
        if (total > MAX_CHUNKS) throw MusePairingException("error_payload_too_large")
        val packets = ArrayList<ByteArray>(total)
        for (i in 0 until total) {
            val start = i * usable
            val end = minOf(start + usable, data.size)
            val pkt = ByteArray(HEADER_BYTES + (end - start))
            pkt[0] = CHUNK_MAGIC
            pkt[1] = i.toByte()
            pkt[2] = total.toByte()
            System.arraycopy(data, start, pkt, HEADER_BYTES, end - start)
            packets.add(pkt)
        }
        return packets
    }
}

class MuseBleChunkAssembler(private val maxBytes: Int = MuseBleFraming.MAX_MESSAGE_BYTES) {
    private val buf = ByteArrayOutputStream()
    private var total = 0
    private var next = 0

    fun reset() {
        buf.reset()
        total = 0
        next = 0
    }

    fun feed(packet: ByteArray): ByteArray? {
        if (packet.size < MuseBleFraming.HEADER_BYTES || packet[0] != MuseBleFraming.CHUNK_MAGIC) {
            return packet
        }
        val index = packet[1].toInt() and 0xFF
        val tot = packet[2].toInt() and 0xFF
        val fragLen = packet.size - MuseBleFraming.HEADER_BYTES
        if (tot == 0) {
            reset()
            return null
        }
        if (index == 0 || tot != total) {
            reset()
            total = tot
        }
        if (index != next || index >= total) {
            reset()
            return null
        }
        if (buf.size() + fragLen > maxBytes) {
            reset()
            return null
        }
        if (fragLen > 0) {
            buf.write(packet, MuseBleFraming.HEADER_BYTES, fragLen)
        }
        next = index + 1
        if (next < total) return null
        val message = buf.toByteArray()
        reset()
        return message
    }
}

// MARK: - Community Pairing v5

object MuseBase64Url {
    fun encode(data: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(data)

    fun decode(value: Any?, maxChars: Int = 4096): ByteArray {
        val s = value as? String ?: throw MusePairingException("error_pairing_invalid_hello")
        if (s.isEmpty() || s.length > maxChars || s.length % 4 == 1) {
            throw MusePairingException("error_pairing_invalid_hello")
        }
        for (c in s) {
            val ok = (c in 'A'..'Z') || (c in 'a'..'z') || (c in '0'..'9') || c == '-' || c == '_'
            if (!ok) throw MusePairingException("error_pairing_invalid_hello")
        }
        return try {
            Base64.getUrlDecoder().decode(s)
        } catch (_: Exception) {
            throw MusePairingException("error_pairing_invalid_hello")
        }
    }
}

data class MusePairingKeys(
    val mobileTx: ByteArray,
    val mobileRx: ByteArray,
    val sessionId: ByteArray,
)

class MusePairingSession(
    val nodeId: String,
    val deviceId: String,
    val mac: String,
    firmwareVersion: String,
    val sdkToken: String?,
) {
    enum class State { IDLE, WAIT_CLIENT_FINISHED, READY, PROVISIONING }

    val firmwareVersion: String = firmwareVersion.ifEmpty { "unknown" }

    private var state: State = State.IDLE
    private var rxKey: ByteArray? = null
    private var txKey: ByteArray? = null
    private var sessionIdB64: String = ""
    private var rxCounter: Long = 0
    private var txCounter: Long = 0

    val currentState: State get() = state
    val isConfirmed: Boolean get() = state == State.READY || state == State.PROVISIONING

    fun reset() {
        state = State.IDLE
        rxKey = null
        txKey = null
        sessionIdB64 = ""
        rxCounter = 0
        txCounter = 0
    }

    fun deviceInfo(networkReady: Boolean = true): JSONObject = JSONObject().apply {
        put("type", "device_info")
        put("node_id", nodeId)
        put("version", firmwareVersion)
        put("device_id", deviceId)
        put("mac", mac)
        put("model", MODEL)
        put("pairing_protocol", VERSION)
        put("pairing_auth", AUTH_COMMUNITY)
        put("pairing_auth_epoch", 0)
        put("pairing_policy", POLICY_APP)
        put("build_sha", "")
        put("network_ready", networkReady)
    }

    fun handleHello(
        message: JSONObject,
        devicePrivateKeyRaw: ByteArray? = null,
        deviceNonce: ByteArray? = null,
    ): JSONObject {
        val verObj = message.opt("version")
        val validVer = (verObj is Number) && verObj.toInt() == VERSION
        if (!validVer ||
            message.optString("pairing_auth", "") != AUTH_COMMUNITY ||
            message.optString("pairing_policy", "") != POLICY_APP
        ) {
            throw MusePairingException("error_pairing_invalid_hello")
        }
        reset()

        val mobilePubData: ByteArray
        val mobileNonceData: ByteArray
        val peerPoint = try {
            mobilePubData = MuseBase64Url.decode(message.opt("mobile_pub"))
            mobileNonceData = MuseBase64Url.decode(message.opt("mobile_nonce"))
            if (mobilePubData.size != 65 || mobilePubData[0] != 0x04.toByte() || mobileNonceData.size != 16) {
                throw MusePairingException("error_pairing_invalid_hello")
            }
            val pt = P256_PARAMS.curve.decodePoint(mobilePubData).normalize()
            if (pt.isInfinity || !pt.isValid) {
                throw MusePairingException("error_pairing_invalid_hello")
            }
            pt
        } catch (e: MusePairingException) {
            reset()
            throw e
        } catch (_: Exception) {
            reset()
            throw MusePairingException("error_pairing_invalid_hello")
        }

        val privScalar = if (devicePrivateKeyRaw != null) {
            BigInteger(1, devicePrivateKeyRaw)
        } else {
            generateP256PrivateScalar()
        }
        val devPubData = P256_PARAMS.g.multiply(privScalar).normalize().getEncoded(false)
        val devNonceData = deviceNonce ?: randomBytes(16)

        val transcript = buildTranscript(
            community = true,
            authEpoch = 0,
            policy = POLICY_APP,
            deviceId = deviceId,
            nodeId = nodeId,
            mac = mac,
            firmwareVersion = firmwareVersion,
            mobilePub = MuseBase64Url.encode(mobilePubData),
            devicePub = MuseBase64Url.encode(devPubData),
            mobileNonce = MuseBase64Url.encode(mobileNonceData),
            deviceNonce = MuseBase64Url.encode(devNonceData),
        )
        val transcriptHash = sha256(transcript.toByteArray(Charsets.UTF_8))

        val sharedPoint = peerPoint.multiply(privScalar).normalize()
        if (sharedPoint.isInfinity) {
            reset()
            throw MusePairingException("error_pairing_invalid_hello")
        }
        val ecdhSecret = sharedPoint.affineXCoord.encoded

        val keys = deriveSessionKeys(
            ecdhSecret = ecdhSecret,
            mobileNonce = mobileNonceData,
            deviceNonce = devNonceData,
            transcriptHash = transcriptHash,
        )
        rxKey = keys.mobileTx
        txKey = keys.mobileRx
        sessionIdB64 = MuseBase64Url.encode(keys.sessionId)
        rxCounter = 0
        txCounter = 0
        state = State.WAIT_CLIENT_FINISHED

        return JSONObject().apply {
            put("type", "pairing_ready")
            put("version", VERSION)
            put("device_id", deviceId)
            put("node_id", nodeId)
            put("mac", mac)
            put("model", MODEL)
            put("firmware_version", firmwareVersion)
            put("pairing_auth", AUTH_COMMUNITY)
            put("pairing_auth_epoch", 0)
            put("pairing_policy", POLICY_APP)
            put("device_pub", MuseBase64Url.encode(devPubData))
            put("device_nonce", MuseBase64Url.encode(devNonceData))
            put("transcript_hash", MuseBase64Url.encode(transcriptHash))
            put("session_id", sessionIdB64)
        }
    }

    fun decrypt(envelope: JSONObject): String {
        val key = rxKey
        if (state == State.IDLE || key == null) {
            reset()
            throw MusePairingException("error_pairing_decrypt")
        }
        return try {
            val sid = envelope.opt("session_id") as? String
            val counterStr = envelope.opt("counter") as? String
            if (sid != sessionIdB64 || counterStr.isNullOrEmpty() || !counterStr.all { it in '0'..'9' }) {
                throw MusePairingException("error_pairing_decrypt")
            }
            val counter = counterStr.toLongOrNull() ?: throw MusePairingException("error_pairing_decrypt")
            if (counter != rxCounter) {
                throw MusePairingException("error_pairing_decrypt")
            }
            val ct = MuseBase64Url.decode(envelope.opt("ciphertext"), maxChars = 16384)
            val tag = MuseBase64Url.decode(envelope.opt("tag"))
            if (tag.size != 16) throw MusePairingException("error_pairing_decrypt")

            val nonce = recordNonce(direction = 0, counter = counter)
            val aad = recordAad(sessionIdB64 = sessionIdB64, direction = 0, counter = counter)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            cipher.updateAAD(aad)
            val combined = ByteArray(ct.size + tag.size)
            System.arraycopy(ct, 0, combined, 0, ct.size)
            System.arraycopy(tag, 0, combined, ct.size, tag.size)
            val plain = cipher.doFinal(combined)
            rxCounter += 1
            String(plain, Charsets.UTF_8)
        } catch (_: Exception) {
            reset()
            throw MusePairingException("error_pairing_decrypt")
        }
    }

    fun handleClientFinished(command: JSONObject): Boolean {
        if (command.length() != 1 ||
            command.optString("action", "") != "pairing_client_finished" ||
            state != State.WAIT_CLIENT_FINISHED ||
            rxCounter != 1L
        ) {
            reset()
            return false
        }
        state = State.READY
        return true
    }

    fun markProvisioning(): Boolean {
        if (state == State.READY) state = State.PROVISIONING
        return state == State.PROVISIONING
    }

    fun encryptJson(plaintext: String): JSONObject? {
        val key = txKey ?: return null
        if (state == State.IDLE) return null
        val counter = txCounter
        return try {
            val nonce = recordNonce(direction = 1, counter = counter)
            val aad = recordAad(sessionIdB64 = sessionIdB64, direction = 1, counter = counter)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            cipher.updateAAD(aad)
            val out = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
            val ct = out.copyOfRange(0, out.size - 16)
            val tag = out.copyOfRange(out.size - 16, out.size)
            txCounter += 1
            JSONObject().apply {
                put("type", "pairing_encrypted")
                put("session_id", sessionIdB64)
                put("counter", counter.toString())
                put("ciphertext", MuseBase64Url.encode(ct))
                put("tag", MuseBase64Url.encode(tag))
            }
        } catch (_: Exception) {
            null
        }
    }

    fun encryptStatus(status: String): JSONObject? {
        val msg = JSONObject().apply {
            put("type", "status")
            put("status", status)
            if (!sdkToken.isNullOrEmpty() && status == "pairing_confirmed") {
                put("sdk_token", sdkToken)
            }
        }
        return encryptJson(msg.toString())
    }

    companion object {
        const val VERSION = 5
        const val MODEL = "hatch_link"
        const val CIPHER_SUITE = "p256-hkdf-sha256-aes-gcm-v1"
        const val POLICY_APP = "confirm_app"
        const val POLICY_BUTTON = "confirm_press"
        const val AUTH_COMMUNITY = "none"
        const val AUTH_OFFICIAL = "fleet_ecdsa_p256_v1"
        const val RECORD_LABEL = "hatch-link ble setup v1"
        private val SESSION_ID_LABEL = "hatch-link session id v1".toByteArray(Charsets.UTF_8)
        private val P256_PARAMS = SECNamedCurves.getByName("secp256r1")
        private val RANDOM = SecureRandom()

        fun buildTranscript(
            community: Boolean,
            authEpoch: Int,
            policy: String,
            deviceId: String,
            nodeId: String,
            mac: String,
            firmwareVersion: String,
            mobilePub: String,
            devicePub: String,
            mobileNonce: String,
            deviceNonce: String,
        ): String {
            val timeout = if (policy == POLICY_BUTTON) 60 else 0
            return listOf(
                "hatch-link-pairing-v$VERSION",
                "version=$VERSION",
                "initiator_role=mobile",
                "responder_role=link",
                "device_id=$deviceId",
                "node_id=$nodeId",
                "mac=$mac",
                "model=$MODEL",
                "firmware_version=$firmwareVersion",
                "selected_cipher_suite=$CIPHER_SUITE",
                "pairing_auth=${if (community) AUTH_COMMUNITY else AUTH_OFFICIAL}",
                "pairing_auth_epoch=$authEpoch",
                "pairing_policy=$policy",
                "confirm_timeout_seconds=$timeout",
                "mobile_pub=$mobilePub",
                "device_pub=$devicePub",
                "mobile_nonce=$mobileNonce",
                "device_nonce=$deviceNonce",
            ).joinToString("\n")
        }

        fun deriveSessionKeys(
            ecdhSecret: ByteArray,
            mobileNonce: ByteArray,
            deviceNonce: ByteArray,
            transcriptHash: ByteArray,
        ): MusePairingKeys {
            val salt = sha256(mobileNonce, deviceNonce, transcriptHash)
            val prk = hmacSha256(salt, ecdhSecret)
            val sessionSecret = hkdfExpand32(prk, RECORD_LABEL.toByteArray(Charsets.UTF_8))
            val mobileTx = hkdfExpand32(sessionSecret, "mobile->device".toByteArray(Charsets.UTF_8))
            val mobileRx = hkdfExpand32(sessionSecret, "device->mobile".toByteArray(Charsets.UTF_8))
            val sessionId = sha256(SESSION_ID_LABEL, transcriptHash, ecdhSecret).copyOf(16)
            return MusePairingKeys(mobileTx = mobileTx, mobileRx = mobileRx, sessionId = sessionId)
        }

        fun recordNonce(direction: Int, counter: Long): ByteArray {
            val buf = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
            buf.put(direction.toByte())
            buf.put(0)
            buf.put(0)
            buf.put(0)
            buf.putLong(counter)
            return buf.array()
        }

        fun recordAad(sessionIdB64: String, direction: Int, counter: Long): ByteArray {
            val arrow = if (direction == 0) "m2d" else "d2m"
            return "$RECORD_LABEL|$sessionIdB64|$arrow|$counter".toByteArray(Charsets.UTF_8)
        }

        fun randomBytes(count: Int): ByteArray = ByteArray(count).also { RANDOM.nextBytes(it) }

        private fun generateP256PrivateScalar(): BigInteger {
            val n = P256_PARAMS.n
            while (true) {
                val candidate = BigInteger(1, randomBytes(32))
                if (candidate >= BigInteger.ONE && candidate < n) return candidate
            }
        }

        private fun sha256(vararg parts: ByteArray): ByteArray {
            val md = MessageDigest.getInstance("SHA-256")
            for (p in parts) md.update(p)
            return md.digest()
        }

        private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key, "HmacSHA256"))
            return mac.doFinal(data)
        }

        private fun hkdfExpand32(prk: ByteArray, info: ByteArray): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            mac.update(info)
            mac.update(0x01.toByte())
            return mac.doFinal()
        }
    }
}

package gg.neighbor.musedive

import gg.neighbor.musedive.core.MuseBase64Url
import gg.neighbor.musedive.core.MuseBleChunkAssembler
import gg.neighbor.musedive.core.MuseBleFraming
import gg.neighbor.musedive.core.MuseConstants
import gg.neighbor.musedive.core.MusePairingException
import gg.neighbor.musedive.core.MusePairingRecord
import gg.neighbor.musedive.core.MusePairingSession
import gg.neighbor.musedive.core.MuseServerHosts
import gg.neighbor.musedive.core.MuseVM
import gg.neighbor.musedive.core.MuseVMSelector
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class MusePairingTest {

    private fun hexToBytes(hex: String): ByteArray {
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }

    private fun bytesToHex(data: ByteArray): String =
        data.joinToString("") { "%02x".format(it) }

    @Test
    fun pairingRecordJsonRoundTrip() {
        val raw = """
            {
              "node_id": "node-123",
              "access_token": "acc-abc",
              "refresh_token": "ref-xyz",
              "username": "tester",
              "api_url_v2": "https://api.muse.ai",
              "noise_host": "hatch.metaaivm.com",
              "preferred_vm_id": "vm-99",
              "sdk_token": "sdk-tok"
            }
        """.trimIndent()
        val parsed = MusePairingRecord.fromJsonString(raw)
        assertNotNull(parsed)
        assertEquals("node-123", parsed!!.nodeId)
        assertEquals("sdk-tok", parsed.sdkToken)

        val reparsed = MusePairingRecord.fromJsonString(parsed.toJson().toString())
        assertEquals(parsed, reparsed)
    }

    @Test
    fun rejectsIncompletePairingJson() {
        assertNull(MusePairingRecord.fromJsonString("""{"node_id":"only"}"""))
        assertNull(MusePairingRecord.fromJsonString("not json"))
    }

    @Test
    fun serverHostAllowlistEnforced() {
        assertTrue(MuseServerHosts.apiAllowed("https://api.muse.ai"))
        assertFalse(MuseServerHosts.apiAllowed("https://evil.example.com"))
        assertEquals(MuseConstants.DEFAULT_API_BASE, MuseServerHosts.apiRoot("https://evil.example.com"))
        assertEquals(MuseConstants.DEFAULT_NOISE_HOST, MuseServerHosts.noiseHost("evil.example.com"))
    }

    @Test
    fun vmSelectorPrefersPreferredThenDefaultThenFirst() {
        val vm1 = MuseVM("", "one", "wss://vm-alpha.metaaivm.com/", "t1", isDefault = false)
        val vm2 = MuseVM("vm-beta", "two", "wss://vm-beta.metaaivm.com/", "t2", isDefault = true)

        assertEquals("vm-alpha", MuseVMSelector.sessionId(vm1))
        assertEquals("vm-alpha", MuseVMSelector.select(listOf(vm1, vm2), "vm-alpha")?.second)
        assertEquals("vm-beta", MuseVMSelector.select(listOf(vm1, vm2), "")?.second)
        assertEquals("vm-alpha", MuseVMSelector.select(listOf(vm1), "")?.second)
    }

    @Test
    fun officialCommunityPairingV5TestVector() {
        // Official link_pairing_v5.json `community_app_v5` test vector from Meta Muse Gadget SDK
        val devicePrivRaw = hexToBytes("0000000000000000000000000000000000000000000000000000000000000002")
        val session = MusePairingSession(
            nodeId = "homelink-000001",
            deviceId = "hatch-link:02:00:00:00:00:01",
            mac = "02:00:00:00:00:01",
            firmwareVersion = "1.0.0",
            sdkToken = "mgst_testtoken",
        )
        val mobilePub = "BGsX0fLhLEJH-Lzm5WOkQPJ3A32BLeszoPShOUXYmMKWT-NC4v4af5uO5-tKfA-eFivOM1drMV7Oy7ZAaDe_UfU"
        val mobileNonce = "AAECAwQFBgcICQoLDA0ODw"
        val deviceNonce = MuseBase64Url.decode("EBESExQVFhcYGRobHB0eHw")

        val hello = JSONObject().apply {
            put("action", "pairing_client_hello")
            put("version", 5)
            put("pairing_auth", "none")
            put("pairing_policy", "confirm_app")
            put("mobile_pub", mobilePub)
            put("mobile_nonce", mobileNonce)
        }
        val ready = session.handleHello(hello, devicePrivateKeyRaw = devicePrivRaw, deviceNonce = deviceNonce)

        assertEquals(
            "BHzyexiNA09-ilI4AwS1GsPAiWnid_IbNaYLSPxHZpl4B3dVENuO0EApPZrGn3Qw27p9reY86YIpngS3nSJ4c9E",
            ready.getString("device_pub"),
        )
        assertEquals(
            "18Rs196tzddPGuj18pZ8rWObWYpwoDUIwocjnUASj_0",
            ready.getString("transcript_hash"),
        )
        assertEquals(
            "z0eNLGw5mczvD4a1F2ubSQ",
            ready.getString("session_id"),
        )

        val keys = MusePairingSession.deriveSessionKeys(
            ecdhSecret = hexToBytes("7cf27b188d034f7e8a52380304b51ac3c08969e277f21b35a60b48fc47669978"),
            mobileNonce = MuseBase64Url.decode(mobileNonce),
            deviceNonce = deviceNonce,
            transcriptHash = MuseBase64Url.decode("18Rs196tzddPGuj18pZ8rWObWYpwoDUIwocjnUASj_0"),
        )
        assertEquals("ee25e7f1eb3c05cc8465634e5f634deed858862b1c4c35fa434dc926f7facaeb", bytesToHex(keys.mobileTx))
        assertEquals("9abb2954b05e2f5f7112e9bfd41fd970602e27ed07453c1cff51f575de5d0b4e", bytesToHex(keys.mobileRx))

        // Decrypt exact client_finished vector
        val decrypted = session.decrypt(
            JSONObject().apply {
                put("type", "pairing_encrypted")
                put("session_id", "z0eNLGw5mczvD4a1F2ubSQ")
                put("counter", "0")
                put("ciphertext", "uwNX3KEkix5T6nWce3s2SKPPh-5E31x-UIHFSK6MpMUg562B")
                put("tag", "zT4kU6XK-rM7rvt3VEITLg")
            },
        )
        assertEquals("""{"action":"pairing_client_finished"}""", decrypted)
        assertTrue(session.handleClientFinished(JSONObject(decrypted)))
        assertTrue(session.isConfirmed)

        // Encrypt pairing_confirmed with sdk_token and verify mobile decrypts it with mobileRx
        val confirmed = session.encryptStatus("pairing_confirmed")
        assertNotNull(confirmed)
        val ct = MuseBase64Url.decode(confirmed!!.getString("ciphertext"))
        val tag = MuseBase64Url.decode(confirmed.getString("tag"))
        val nonce = MusePairingSession.recordNonce(direction = 1, counter = 0)
        val aad = MusePairingSession.recordAad(sessionIdB64 = "z0eNLGw5mczvD4a1F2ubSQ", direction = 1, counter = 0)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keys.mobileRx, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        val plain = cipher.doFinal(ct + tag)
        val obj = JSONObject(String(plain, Charsets.UTF_8))
        assertEquals("pairing_confirmed", obj.getString("status"))
        assertEquals("mgst_testtoken", obj.getString("sdk_token"))
    }

    @Test
    fun bleChunkFramingRoundTrip() {
        val payload = ByteArray(400) { (it and 0xFF).toByte() }
        val chunks = MuseBleFraming.encodeChunks(payload, mtu = 23)
        assertTrue(chunks.size > 10)
        val asm = MuseBleChunkAssembler()
        var reassembled: ByteArray? = null
        for (pkt in chunks) {
            reassembled = asm.feed(pkt)
        }
        assertNotNull(reassembled)
        assertArrayEquals(payload, reassembled)
    }

    @Test
    fun rejectsWrongPairingVersion() {
        val session = MusePairingSession("n", "d", "02:00:00:00:00:01", "1.0.0", "mgst_testtoken")
        try {
            session.handleHello(
                JSONObject().apply {
                    put("action", "pairing_client_hello")
                    put("version", 4)
                    put("pairing_auth", "none")
                    put("pairing_policy", "confirm_app")
                },
            )
            fail("Expected MusePairingException")
        } catch (e: MusePairingException) {
            assertEquals("error_pairing_invalid_hello", e.status)
        }
    }
}

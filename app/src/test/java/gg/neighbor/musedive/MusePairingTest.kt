package gg.neighbor.musedive

import gg.neighbor.musedive.core.MuseConstants
import gg.neighbor.musedive.core.MusePairingRecord
import gg.neighbor.musedive.core.MuseServerHosts
import gg.neighbor.musedive.core.MuseVM
import gg.neighbor.musedive.core.MuseVMSelector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MusePairingTest {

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
}

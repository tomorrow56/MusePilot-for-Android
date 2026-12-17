package gg.neighbor.musedive

import gg.neighbor.musedive.core.MuseApplicationRequest
import gg.neighbor.musedive.core.MuseApplicationResponse
import gg.neighbor.musedive.core.MuseBodyChunk
import gg.neighbor.musedive.core.MuseControlDecoder
import gg.neighbor.musedive.core.MuseControlFraming
import gg.neighbor.musedive.core.MuseHeader
import gg.neighbor.musedive.core.MuseNoiseException
import gg.neighbor.musedive.core.MuseNoiseFrame
import gg.neighbor.musedive.core.MuseNoiseFrameDecoder
import gg.neighbor.musedive.core.MuseNoiseTransport
import gg.neighbor.musedive.core.MuseNoiseXXInitiator
import gg.neighbor.musedive.core.MuseNoiseXXResponder
import gg.neighbor.musedive.core.MuseReset
import gg.neighbor.musedive.core.MuseResetCode
import gg.neighbor.musedive.core.MuseServiceFrame
import gg.neighbor.musedive.core.MuseServiceRequest
import gg.neighbor.musedive.core.MuseServiceResponse
import gg.neighbor.musedive.core.MuseServiceType
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MuseNoiseTest {

    @Test
    fun noiseXXHandshakeAndTransportRoundTrip() {
        val initiator = MuseNoiseXXInitiator()
        val responder = MuseNoiseXXResponder(payload = "hello-muse".toByteArray())

        initiator.initialize()
        responder.initialize()

        val msg1 = initiator.writeMessage1()
        assertEquals(32, msg1.size)

        val msg2 = responder.readMessage1AndWriteMessage2(msg1)
        val payload2 = initiator.readMessage2(msg2)
        assertArrayEquals("hello-muse".toByteArray(), payload2)

        val msg3 = initiator.writeMessage3()
        responder.readMessage3(msg3)

        assertArrayEquals(initiator.handshakeHash, responder.handshakeHash)

        val (iSend, iRecv) = initiator.split()
        val (rSend, rRecv) = responder.split()

        val clientTransport = MuseNoiseTransport(iSend, iRecv)
        val (sid, wireFrames) = clientTransport.encryptHttpRequest(
            method = "POST",
            path = "/fs/upload",
            body = ByteArray(140_000) { (it % 251).toByte() },
            service = MuseServiceType.DAEMON,
            headers = listOf(MuseHeader("content-type", "application/octet-stream")),
        )
        assertEquals(1L, sid)
        assertTrue("large body should split into >= 3 chunks", wireFrames.size >= 3)

        // Responder decrypts all chunks and verifies ServiceRequest
        val frameDecoder = MuseNoiseFrameDecoder()
        var reassembled: ByteArray? = null
        for (wf in wireFrames) {
            val pt = rRecv.decrypt(ByteArray(0), wf)
            reassembled = frameDecoder.decode(pt)
        }
        val svcReq = MuseServiceRequest.decode(reassembled!!)
        assertEquals(MuseServiceType.DAEMON, svcReq.service)
        val inner = MuseServiceFrame.decode(svcReq.payload)
        assertEquals(1L, inner.streamId)
        val appReq = (inner.payload as MuseServiceFrame.Payload.Request).req
        assertEquals("POST", appReq.verb)
        assertEquals("/fs/upload", appReq.path)
        assertEquals(140_000, appReq.body.size)
        assertTrue(appReq.endBody)

        // Server sends ServiceResponse back to client
        val respFrame = MuseServiceFrame(
            streamId = 1L,
            payload = MuseServiceFrame.Payload.Response(
                MuseApplicationResponse(status = 200, body = """{"ok":true}""".toByteArray(), endBody = true)
            ),
        )
        val svcRespBytes = MuseServiceResponse(respFrame.encode()).encode()
        val respChunks = MuseNoiseFrame.split(svcRespBytes)
        var decodedResp: MuseServiceFrame? = null
        for (c in respChunks) {
            val ct = rSend.encrypt(ByteArray(0), c)
            decodedResp = clientTransport.decryptFrame(ct)
        }
        val appResp = (decodedResp!!.payload as MuseServiceFrame.Payload.Response).resp
        assertEquals(200, appResp.status)
        assertEquals("""{"ok":true}""", appResp.body.toString(Charsets.UTF_8))
    }

    @Test
    fun controlFramingSplitsAndReassembles() {
        val obj1 = JSONObject().put("method", "link.register").put("id", "1")
        val obj2 = JSONObject().put("method", "link.invoke").put("command", "phone.screen")
        val combined = MuseControlFraming.encode(obj1) + MuseControlFraming.encode(obj2)

        val decoder = MuseControlDecoder()
        val firstHalf = decoder.feed(combined.copyOfRange(0, 7))
        assertTrue(firstHalf.isEmpty())
        val rest = decoder.feed(combined.copyOfRange(7, combined.size))
        assertEquals(2, rest.size)
        assertEquals("link.register", rest[0].getString("method"))
        assertEquals("phone.screen", rest[1].getString("command"))
    }

    @Test
    fun protoResetAndBodyChunkRoundTrip() {
        val chunk = MuseServiceFrame(42L, MuseServiceFrame.Payload.BodyChunk(MuseBodyChunk("abc".toByteArray(), true)))
        val decodedChunk = MuseServiceFrame.decode(chunk.encode())
        assertEquals(42L, decodedChunk.streamId)
        val bc = (decodedChunk.payload as MuseServiceFrame.Payload.BodyChunk).chunk
        assertArrayEquals("abc".toByteArray(), bc.data)
        assertTrue(bc.endBody)

        val reset = MuseServiceFrame(9L, MuseServiceFrame.Payload.Reset(MuseReset(MuseResetCode.TIMEOUT, "slow")))
        val decodedReset = MuseServiceFrame.decode(reset.encode())
        val r = (decodedReset.payload as MuseServiceFrame.Payload.Reset).reset
        assertEquals(MuseResetCode.TIMEOUT, r.code)
        assertEquals("slow", r.reason)
    }

    @Test(expected = MuseNoiseException.Protocol::class)
    fun tamperedCiphertextFailsAndPoisons() {
        val initiator = MuseNoiseXXInitiator()
        val responder = MuseNoiseXXResponder()
        initiator.initialize()
        responder.initialize()
        val m1 = initiator.writeMessage1()
        val m2 = responder.readMessage1AndWriteMessage2(m1)
        m2[40] = (m2[40].toInt() xor 0xFF).toByte()
        initiator.readMessage2(m2)
    }
}

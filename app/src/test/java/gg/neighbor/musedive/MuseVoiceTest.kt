package gg.neighbor.musedive

import gg.neighbor.musedive.core.MuseChatAck
import gg.neighbor.musedive.core.MuseChatRow
import gg.neighbor.musedive.core.MuseChatTurn
import gg.neighbor.musedive.core.MuseVoiceNote
import gg.neighbor.musedive.core.VoiceEndDetector
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class MuseVoiceTest {

    @Test
    fun buildsValid16kMonoWavAndJsonBody() {
        val pcm = ShortArray(160) { i -> (i * 10).toShort() }
        val bodyBytes = MuseVoiceNote.body("node-123", pcm)
        val obj = JSONObject(String(bodyBytes, Charsets.UTF_8))

        assertEquals("node-123", obj.getString("node_id"))
        assertEquals("text", obj.getString("output_modality"))
        assertEquals("mcu-wearable", obj.getString("device"))

        val items = obj.getJSONArray("items")
        assertEquals(1, items.length())
        val item = items.getJSONObject(0)
        assertEquals("audio/wav", item.getString("mime_type"))
        assertEquals("voice_note.wav", item.getString("filename"))

        val wav = Base64.getDecoder().decode(item.getString("data_base64"))
        assertEquals(44 + pcm.size * 2, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))
    }

    @Test
    fun bodyIncludesSessionIdOnlyWhenGiven() {
        val pcm = ShortArray(16) { 0 }
        val plain = JSONObject(String(MuseVoiceNote.body("node-123", pcm), Charsets.UTF_8))
        assertEquals(false, plain.has("session_id"))

        val sided = JSONObject(String(MuseVoiceNote.body("node-123", pcm, "side-chat-id"), Charsets.UTF_8))
        assertEquals("side-chat-id", sided.getString("session_id"))
    }

    @Test
    fun parsesAckAndStreamsRepliesWithEarlyBuffering() {
        val ack = MuseChatAck.parse("""{"result":{"message_id":"m-user-1","reply_to_message_id":"m-parent"}}""".toByteArray())
        assertNotNull(ack)
        assertEquals("m-user-1", ack!!.noteId)
        assertEquals("m-parent", ack.parentId)

        val turn = MuseChatTurn()
        // Early row before ack is buffered
        val earlyStart = MuseChatRow.parse("""{"type":"event","event":"delta.message_start","payload":{"message_id":"m-ai-1","reply_to_message_id":"m-user-1"}}""")!!
        val earlyAppend = MuseChatRow.parse("""{"type":"event","event":"delta.text_append","payload":{"message_id":"m-ai-1","text":"見つけたよ。"}}""")!!
        val earlyDone = MuseChatRow.parse("""{"type":"event","event":"delta.message_done","payload":{"message_id":"m-ai-1"}}""")!!

        assertNull(turn.accept(earlyStart))
        assertNull(turn.accept(earlyAppend))
        assertNull(turn.accept(earlyDone))

        val flushed = turn.acknowledged(ack)
        assertEquals(listOf("見つけたよ。"), flushed)

        // Duplicate assistant message with same id is ignored
        val dup = MuseChatRow.parse("""{"type":"event","event":"message.assistant","payload":{"message_id":"m-ai-1","reply_to_message_id":"m-user-1","display_text":"見つけたよ。","display_text_ready":true}}""")!!
        assertNull(turn.accept(dup))

        // User transcription updates heard
        val userRow = MuseChatRow.parse("""{"type":"event","event":"message.user","payload":{"message_id":"m-user-1","content":"昨日の海の写真を探して\n[file: voice_note.wav]"}}""")!!
        assertNull(turn.accept(userRow))
        assertEquals("昨日の海の写真を探して", turn.heard)
    }

    @Test
    fun voiceEndDetectorStopsAfterSpeechAndQuiet() {
        val detector = VoiceEndDetector(16000)
        val quiet = ShortArray(1600) { 50 } // 0.1s quiet
        val loud = ShortArray(1600) { 2000 } // 0.1s speech

        // Initial silence does not end early
        repeat(15) {
            assertFalse(detector.feed(quiet))
        }
        assertFalse(detector.heardSpeech)

        // Speech heard
        repeat(5) {
            assertFalse(detector.feed(loud))
        }
        assertTrue(detector.heardSpeech)

        // 1.2s of silence triggers end
        var ended = false
        repeat(13) {
            if (detector.feed(quiet)) ended = true
        }
        assertTrue(ended)
    }
}

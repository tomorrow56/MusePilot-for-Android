package gg.neighbor.musedive

import gg.neighbor.musedive.core.MuseReplayScope
import gg.neighbor.musedive.core.MuseTurn
import gg.neighbor.musedive.core.MuseTurnEvent
import gg.neighbor.musedive.core.MuseTurnReader
import gg.neighbor.musedive.core.MuseVoiceNote
import gg.neighbor.musedive.core.VoiceEndDetector
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    private fun evt(json: String) = JSONObject(json)

    private fun turnOnChat(now: () -> Long): Pair<MuseTurn, MuseTurnReader> {
        val turn = MuseTurn("chat-1", ownsChat = true, replayScope = MuseReplayScope(), clock = now)
        return turn to MuseTurnReader(turn)
    }

    @Test
    fun turnAnswersAfterAckAndTaskStatus() {
        var now = 1_000L
        val scope = MuseReplayScope()
        val turn = MuseTurn("chat-1", ownsChat = true, replayScope = scope, clock = { now })
        val reader = MuseTurnReader(turn)

        // Replayed history is held while the ack is outstanding.
        reader.take(evt("""{"type":"event","event":"message.user","seq":5,"payload":{"session_id":"chat-1","message_id":"m-old","content":"old question"}}"""))
        reader.take(evt("""{"type":"event","event":"message.assistant","seq":6,"payload":{"session_id":"chat-1","message_id":"assistant-msg-m-old-a","reply_to_message_id":"m-old","display_text":"old answer","display_text_ready":true}}"""))

        // A repeated row seq is dropped outright.
        assertTrue(reader.take(evt("""{"type":"event","event":"message.assistant","seq":6,"payload":{"session_id":"chat-1","message_id":"assistant-msg-m-old-a","display_text":"old answer","display_text_ready":true}}""")).isEmpty())

        val ackEvents = reader.acknowledge(
            evt("""{"result":{"message_id":"m-user-1","reply_to_message_id":"m-parent","session_id":"chat-1","is_thread":true}}"""),
            fresh = false,
        )
        // History belongs to other messages: none of it answers this request.
        assertTrue(ackEvents.isEmpty())
        assertEquals("", reader.heard)

        // Our note's own user row opens the answer and carries the transcription.
        reader.take(evt("""{"type":"event","event":"message.user","seq":7,"payload":{"session_id":"chat-1","message_id":"m-user-1","content":"昨日の海の写真を探して\n[file: voice_note.wav]"}}"""))
        assertEquals("昨日の海の写真を探して", reader.heard)

        // A foreign-parent message never enters the turn.
        reader.take(evt("""{"type":"event","event":"delta.text_append","seq":8,"payload":{"session_id":"chat-1","message_id":"m-foreign","reply_to_message_id":"m-other","text":"not ours"}}"""))
        assertTrue(turn.replyMap.isEmpty())

        // Streamed reply bound to our note.
        reader.take(evt("""{"type":"event","event":"delta.message_start","seq":9,"payload":{"session_id":"chat-1","message_id":"m-ai-1","reply_to_message_id":"m-user-1"}}"""))
        reader.take(evt("""{"type":"event","event":"delta.text_append","seq":10,"payload":{"session_id":"chat-1","message_id":"m-ai-1","text":"見つけたよ。"}}"""))
        val done = reader.take(evt("""{"type":"event","event":"delta.message_done","seq":11,"payload":{"session_id":"chat-1","message_id":"m-ai-1"}}"""))
        val reply = (done.single() as MuseTurnEvent.ReplyChanged).value
        assertTrue(reply.done)
        assertEquals("見つけたよ。", reply.text)
        assertEquals("見つけたよ。", reader.replyText())

        // A running task holds the turn open past the reply's quiet window.
        now += 10_000L
        reader.take(evt("""{"type":"event","event":"task.status","seq":12,"payload":{"session_id":"chat-1","task_id":"t1","status":"running","reply_to_message_id":"m-user-1"}}"""))
        assertTrue(turn.busy)
        assertFalse(turn.complete(now))

        val finished = reader.take(evt("""{"type":"event","event":"task.status","seq":13,"payload":{"session_id":"chat-1","task_id":"t1","status":"completed","reply_to_message_id":"m-user-1"}}"""))
        assertTrue(turn.taskFinished)
        assertFalse(turn.busy)
        assertTrue(finished.contains(MuseTurnEvent.TaskFinished))
        assertTrue(turn.complete(now))
        assertFalse(turn.settled(now)) // grace for late text while replies exist
        now += MuseTurn.EMPTY_REPLY_GRACE_MS
        assertTrue(turn.settled(now))

        // Retiring publishes every observed id to the shared replay scope.
        turn.retire()
        assertTrue(scope.ids.contains("message" to "m-user-1"))
        assertTrue(scope.ids.contains("message" to "m-ai-1"))
        assertTrue(scope.ids.contains("task" to "t1"))
    }

    @Test
    fun replayScopeDropsEarlierTurnEvents() {
        var now = 0L
        val scope = MuseReplayScope()
        val turn1 = MuseTurn("chat-1", ownsChat = true, replayScope = scope, clock = { now })
        val reader1 = MuseTurnReader(turn1)
        reader1.acknowledge(
            evt("""{"result":{"message_id":"m-user-1","session_id":"chat-1","is_thread":true}}"""),
            fresh = true,
        )
        reader1.take(evt("""{"type":"event","event":"delta.message_done","seq":3,"payload":{"session_id":"chat-1","message_id":"m-ai-1","reply_to_message_id":"m-user-1","display_text":"first answer"}}"""))
        turn1.retire()

        // Second turn on the same connection: the retired first-answer ids are replays.
        val turn2 = MuseTurn("chat-1", ownsChat = true, replayScope = scope, clock = { now })
        val reader2 = MuseTurnReader(turn2)
        reader2.acknowledge(
            evt("""{"result":{"message_id":"m-user-2","session_id":"chat-1","is_thread":true}}"""),
            fresh = false,
        )
        reader2.take(evt("""{"type":"event","event":"message.user","seq":4,"payload":{"session_id":"chat-1","message_id":"m-user-2"}}"""))
        assertTrue(
            reader2.take(evt("""{"type":"event","event":"delta.text_append","seq":5,"payload":{"session_id":"chat-1","message_id":"m-ai-1","text":"first answer"}}""")).isEmpty(),
        )
        assertTrue(turn2.replyMap.isEmpty())
    }

    @Test
    fun canonicalRowFinalizesReplyText() {
        var now = 0L
        val (turn, reader) = turnOnChat { now }
        reader.acknowledge(
            evt("""{"result":{"message_id":"m-user-1","session_id":"chat-1","is_thread":true}}"""),
            fresh = true,
        )
        reader.take(evt("""{"type":"event","event":"message.user","seq":1,"payload":{"session_id":"chat-1","message_id":"m-user-1"}}"""))
        reader.take(evt("""{"type":"event","event":"delta.message_done","seq":2,"payload":{"session_id":"chat-1","message_id":"m-ai-1","reply_to_message_id":"m-user-1","display_text":"draft"}}"""))
        // The canonical row's "assistant-msg-" form names the same message and wins.
        val row = reader.take(evt("""{"type":"event","event":"message.assistant","seq":3,"payload":{"session_id":"chat-1","message_id":"assistant-msg-m-ai-1","reply_to_message_id":"m-user-1","display_text":"final text","display_text_ready":true}}"""))
        val reply = (row.single() as MuseTurnEvent.ReplyChanged).value
        assertEquals("final text", reply.text)
        assertEquals(1, turn.replyMap.size)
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

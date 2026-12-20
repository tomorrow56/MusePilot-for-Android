// Translated from MuseDive for iPhone (Sources/Core/MuseVoice.swift).
// Licensed under the Apache License, Version 2.0.
package gg.neighbor.musedive.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlin.math.abs

/**
 * Encodes a 16 kHz mono PCM voice note into the `/chat/stream` JSON body expected by Muse.
 */
object MuseVoiceNote {
    const val SAMPLE_RATE = 16000

    fun buildWav(pcm16k: ShortArray): ByteArray {
        val dataBytes = pcm16k.size * 2
        val buf = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray(Charsets.US_ASCII))
        buf.putInt(36 + dataBytes)
        buf.put("WAVEfmt ".toByteArray(Charsets.US_ASCII))
        buf.putInt(16) // fmt chunk size
        buf.putShort(1) // PCM
        buf.putShort(1) // mono
        buf.putInt(SAMPLE_RATE)
        buf.putInt(SAMPLE_RATE * 2) // byte rate
        buf.putShort(2) // block align
        buf.putShort(16) // bits per sample
        buf.put("data".toByteArray(Charsets.US_ASCII))
        buf.putInt(dataBytes)
        for (sample in pcm16k) {
            buf.putShort(sample)
        }
        return buf.array()
    }

    fun body(nodeId: String, pcm16k: ShortArray, sessionId: String = ""): ByteArray {
        val wavB64 = Base64.getEncoder().encodeToString(buildWav(pcm16k))
        val item = JSONObject()
            .put("type", "file")
            .put("mime_type", "audio/wav")
            .put("filename", "voice_note.wav")
            .put("data_base64", wavB64)
        val obj = JSONObject()
            .put("node_id", nodeId)
            .put("message", "")
            .put("output_modality", "text")
            .put("device", "mcu-wearable")
            .put("items", JSONArray().put(item))
        if (sessionId.isNotEmpty()) {
            obj.put("session_id", sessionId)
        }
        return obj.toString().toByteArray(Charsets.UTF_8)
    }
}

data class MuseChatAck(
    val noteId: String,
    val parentId: String,
) {
    companion object {
        fun parse(data: ByteArray): MuseChatAck? {
            return try {
                val root = JSONObject(String(data, Charsets.UTF_8))
                val fields = root.optJSONObject("result") ?: root
                val id = fields.optString("message_id", "")
                if (id.isEmpty()) return null
                MuseChatAck(
                    noteId = id,
                    parentId = fields.optString("reply_to_message_id", ""),
                )
            } catch (_: Exception) {
                null
            }
        }
    }
}

data class MuseChatRow(
    val event: String = "",
    val messageId: String = "",
    val replyTo: String = "",
    val text: String = "",
    val ready: Boolean = true,
) {
    companion object {
        fun parse(line: String): MuseChatRow? {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return null
            return try {
                val root = JSONObject(trimmed)
                if (root.optString("type", "") != "event") return null
                val fields = root.optJSONObject("payload") ?: root
                val event = firstNonEmpty(
                    root.optString("event", ""),
                    root.optString("event_name", ""),
                    fields.optString("event", ""),
                    fields.optString("event_name", ""),
                )
                val messageId = firstNonEmpty(
                    fields.optString("message_id", ""),
                    fields.optString("id", ""),
                )
                val replyTo = firstNonEmpty(
                    fields.optString("reply_to_message_id", ""),
                    fields.optString("parent_message_id", ""),
                )
                val text = firstNonEmpty(
                    fields.optString("display_text", ""),
                    fields.optString("content", ""),
                    fields.optString("text", ""),
                )
                val ready = if (fields.has("display_text_ready") && !fields.isNull("display_text_ready")) {
                    fields.optBoolean("display_text_ready", true)
                } else {
                    true
                }
                MuseChatRow(
                    event = event,
                    messageId = messageId,
                    replyTo = replyTo,
                    text = text,
                    ready = ready,
                )
            } catch (_: Exception) {
                null
            }
        }

        private fun firstNonEmpty(vararg values: String): String =
            values.firstOrNull { it.isNotEmpty() } ?: ""
    }
}

class MuseChatTurn {
    private data class Piece(var replyTo: String, var text: String)

    var ack: MuseChatAck? = null
        private set
    var heard: String = ""
        private set
    private val _replies = mutableListOf<String>()
    val replies: List<String> get() = _replies

    private val spoken = HashSet<String>()
    private val early = ArrayDeque<MuseChatRow>()
    private val pieces = HashMap<String, Piece>()

    fun acknowledged(ack: MuseChatAck): List<String> {
        this.ack = ack
        val waiting = early.toList()
        early.clear()
        return waiting.mapNotNull { accept(it) }
    }

    fun accept(row: MuseChatRow): String? {
        val currentAck = ack
        if (currentAck == null) {
            early.addLast(row)
            if (early.size > EARLY_ROWS) early.removeFirst()
            return null
        }

        return when (row.event) {
            "message.user" -> {
                if (row.messageId == currentAck.noteId || row.messageId == currentAck.parentId) {
                    val words = row.text.substringBefore("\n[file:")
                    if (words.isNotEmpty() && words != "[Voice note]") {
                        heard = words
                    }
                }
                null
            }
            "delta.message_start", "delta.text_append" -> {
                val piece = pieces.getOrPut(row.messageId) { Piece("", "") }
                if (row.replyTo.isNotEmpty()) piece.replyTo = row.replyTo
                if (row.event == "delta.text_append") piece.text += row.text
                null
            }
            "delta.message_done", "message.assistant" -> {
                if (row.event == "message.assistant" && !row.ready) return null
                val piece = pieces[row.messageId]
                val text = row.text.ifEmpty { piece?.text.orEmpty() }
                // Once the note is acknowledged, accept assistant rows regardless of their parent:
                // Muse's working replies may chain off its own intermediate messages rather than
                // the note itself, and a strict parent filter silently drops the final answer.
                if (text.isEmpty() || !spoken.add(row.messageId)) return null
                pieces.remove(row.messageId)
                _replies.add(text)
                text
            }
            else -> null
        }
    }

    companion object {
        const val EARLY_ROWS = 64
    }
}

/**
 * Detects end-of-speech once speech has been heard and followed by quiet, or at max length.
 */
class VoiceEndDetector(private val sampleRate: Int = MuseVoiceNote.SAMPLE_RATE) {
    var heardSpeech: Boolean = false
        private set
    private var quietSeconds: Double = 0.0
    private var totalSeconds: Double = 0.0

    fun feed(samples: ShortArray, count: Int = samples.size): Boolean {
        if (count <= 0) return false
        val seconds = count.toDouble() / sampleRate.toDouble()
        totalSeconds += seconds
        var sum = 0.0
        for (i in 0 until count) {
            sum += abs(samples[i].toDouble())
        }
        val level = sum / count.toDouble()
        if (level >= SPEECH_LEVEL) {
            heardSpeech = true
            quietSeconds = 0.0
        } else if (heardSpeech) {
            quietSeconds += seconds
        }
        return totalSeconds >= MAX_SECONDS || (heardSpeech && quietSeconds >= QUIET_SECONDS)
    }

    companion object {
        const val SPEECH_LEVEL = 700.0
        const val QUIET_SECONDS = 1.2
        const val MAX_SECONDS = 20.0
    }
}

sealed class MuseVoiceOutcome {
    data class Replied(val count: Int) : MuseVoiceOutcome()
    data object NoReply : MuseVoiceOutcome()
    data class Failed(val reason: String) : MuseVoiceOutcome()
}

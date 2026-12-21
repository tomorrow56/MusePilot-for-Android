// Translated from MuseDive for iPhone (Sources/Core/MuseVoice.swift).
// Licensed under the Apache License, Version 2.0.
package gg.neighbor.musedive.core

import org.json.JSONArray
import org.json.JSONObject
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

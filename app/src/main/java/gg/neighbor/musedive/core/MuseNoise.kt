// Portions translated from the Muse Gadget SDK (linux/src/musegadget/noise/) and MuseDive for iPhone.
// Licensed under the Apache License, Version 2.0.
package gg.neighbor.musedive.core

import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

sealed class MuseNoiseException(message: String) : Exception(message) {
    class Proto(msg: String) : MuseNoiseException("Muse protobuf error: $msg")
    class Protocol(msg: String) : MuseNoiseException("Muse Noise error: $msg")
    class Poisoned : MuseNoiseException("Muse Noise state poisoned after prior failure")
    class PayloadTooLarge(size: Int) : MuseNoiseException("Muse payload too large ($size bytes)")
}

// MARK: - Protobuf wire helpers

object MuseProto {
    const val WIRE_VARINT = 0
    const val WIRE_FIXED64 = 1
    const val WIRE_DELIMITED = 2
    const val WIRE_FIXED32 = 5

    fun encodeVarint(value: Long): ByteArray {
        val out = ByteArrayOutputStream(10)
        var v = value
        while (true) {
            val byte = (v and 0x7FL).toInt()
            v = v ushr 7
            if (v != 0L) {
                out.write(byte or 0x80)
            } else {
                out.write(byte)
                return out.toByteArray()
            }
        }
    }

    fun encodeKey(field: Int, wireType: Int): ByteArray =
        encodeVarint(((field shl 3) or wireType).toLong())

    fun varintField(field: Int, value: Long): ByteArray =
        encodeKey(field, WIRE_VARINT) + encodeVarint(value)

    fun int64Field(field: Int, value: Long): ByteArray = varintField(field, value)

    fun int32Field(field: Int, value: Int): ByteArray = varintField(field, value.toLong())

    fun uint32Field(field: Int, value: Long): ByteArray = varintField(field, value and 0xFFFFFFFFL)

    fun boolField(field: Int, value: Boolean): ByteArray = varintField(field, if (value) 1L else 0L)

    fun delimitedField(field: Int, payload: ByteArray): ByteArray =
        encodeKey(field, WIRE_DELIMITED) + encodeVarint(payload.size.toLong()) + payload

    fun stringField(field: Int, value: String): ByteArray =
        delimitedField(field, value.toByteArray(Charsets.UTF_8))

    class Reader(private val data: ByteArray) {
        var offset: Int = 0
            private set

        val hasRemaining: Boolean get() = offset < data.size

        fun readVarint(): Long {
            var value = 0L
            var shift = 0
            for (i in 0 until 10) {
                if (offset >= data.size) throw MuseNoiseException.Proto("truncated varint")
                val b = data[offset++].toInt() and 0xFF
                if (i == 9 && (b and 0xFE) != 0) throw MuseNoiseException.Proto("malformed varint")
                value = value or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return value
                shift += 7
            }
            throw MuseNoiseException.Proto("malformed varint")
        }

        fun readKey(): Pair<Int, Int> {
            val key = readVarint()
            val field = (key ushr 3).toInt()
            val wire = (key and 0x07L).toInt()
            if (field <= 0 || field > (1 shl 29) - 1 || field in 19000..19999) {
                throw MuseNoiseException.Proto("invalid field number $field")
            }
            if (wire != WIRE_VARINT && wire != WIRE_FIXED64 && wire != WIRE_DELIMITED && wire != WIRE_FIXED32) {
                throw MuseNoiseException.Proto("invalid wire type $wire")
            }
            return field to wire
        }

        fun readDelimited(): ByteArray {
            val len64 = readVarint()
            if (len64 < 0 || len64 > (data.size - offset).toLong()) {
                throw MuseNoiseException.Proto("truncated delimited field")
            }
            val len = len64.toInt()
            val slice = data.copyOfRange(offset, offset + len)
            offset += len
            return slice
        }

        fun readString(): String = readDelimited().toString(Charsets.UTF_8)

        fun skipField(wireType: Int) {
            when (wireType) {
                WIRE_VARINT -> readVarint()
                WIRE_FIXED64 -> {
                    if (offset + 8 > data.size) throw MuseNoiseException.Proto("truncated fixed64")
                    offset += 8
                }
                WIRE_DELIMITED -> readDelimited()
                WIRE_FIXED32 -> {
                    if (offset + 4 > data.size) throw MuseNoiseException.Proto("truncated fixed32")
                    offset += 4
                }
                else -> throw MuseNoiseException.Proto("invalid wire type")
            }
        }
    }
}

// MARK: - Service envelopes

enum class MuseServiceType(val raw: Long) {
    DAEMON(0),
    SENTINEL(1),
    VAULT(2),
    AUTHD(3),
    GADGET(6);

    companion object {
        fun fromRaw(raw: Long): MuseServiceType =
            entries.firstOrNull { it.raw == raw }
                ?: throw MuseNoiseException.Proto("unknown service $raw")
    }
}

enum class MuseResetCode(val raw: Int) {
    UNSPECIFIED(0),
    CANCELLED(1),
    TIMEOUT(2),
    PROTOCOL_ERROR(3),
    REFUSED_STREAM(4),
    INTERNAL_ERROR(5),
    SERVICE_UNAVAILABLE(6);

    companion object {
        fun fromRaw(raw: Int): MuseResetCode =
            entries.firstOrNull { it.raw == raw }
                ?: throw MuseNoiseException.Proto("Reset.code unknown")
    }
}

data class MuseHeader(val key: String, val value: String) {
    fun encode(): ByteArray {
        val out = ByteArrayOutputStream()
        if (key.isNotEmpty()) out.write(MuseProto.stringField(1, key))
        if (value.isNotEmpty()) out.write(MuseProto.stringField(2, value))
        return out.toByteArray()
    }

    companion object {
        fun decode(data: ByteArray): MuseHeader {
            var key = ""
            var value = ""
            val r = MuseProto.Reader(data)
            while (r.hasRemaining) {
                val (f, w) = r.readKey()
                when (f) {
                    1 -> {
                        if (w != MuseProto.WIRE_DELIMITED) throw MuseNoiseException.Proto("Header.key")
                        key = r.readString()
                    }
                    2 -> {
                        if (w != MuseProto.WIRE_DELIMITED) throw MuseNoiseException.Proto("Header.value")
                        value = r.readString()
                    }
                    else -> r.skipField(w)
                }
            }
            return MuseHeader(key, value)
        }
    }
}

data class MuseApplicationRequest(
    val verb: String,
    val path: String,
    val headers: List<MuseHeader> = emptyList(),
    val body: ByteArray = ByteArray(0),
    val endBody: Boolean = false,
) {
    fun encode(): ByteArray {
        val out = ByteArrayOutputStream()
        if (verb.isNotEmpty()) out.write(MuseProto.stringField(1, verb))
        if (path.isNotEmpty()) out.write(MuseProto.stringField(2, path))
        for (h in headers) out.write(MuseProto.delimitedField(3, h.encode()))
        if (body.isNotEmpty()) out.write(MuseProto.delimitedField(4, body))
        if (endBody) out.write(MuseProto.boolField(5, true))
        return out.toByteArray()
    }

    companion object {
        fun decode(data: ByteArray): MuseApplicationRequest {
            var verb = ""
            var path = ""
            val headers = mutableListOf<MuseHeader>()
            var body = ByteArray(0)
            var endBody = false
            val r = MuseProto.Reader(data)
            while (r.hasRemaining) {
                val (f, w) = r.readKey()
                when (f) {
                    1 -> {
                        if (w != MuseProto.WIRE_DELIMITED) throw MuseNoiseException.Proto("Req.verb")
                        verb = r.readString()
                    }
                    2 -> {
                        if (w != MuseProto.WIRE_DELIMITED) throw MuseNoiseException.Proto("Req.path")
                        path = r.readString()
                    }
                    3 -> {
                        if (w != MuseProto.WIRE_DELIMITED) throw MuseNoiseException.Proto("Req.headers")
                        headers.add(MuseHeader.decode(r.readDelimited()))
                    }
                    4 -> {
                        if (w != MuseProto.WIRE_DELIMITED) throw MuseNoiseException.Proto("Req.body")
                        body = r.readDelimited()
                    }
                    5 -> {
                        if (w != MuseProto.WIRE_VARINT) throw MuseNoiseException.Proto("Req.end_body")
                        endBody = r.readVarint() != 0L
                    }
                    else -> r.skipField(w)
                }
            }
            return MuseApplicationRequest(verb, path, headers, body, endBody)
        }
    }
}

data class MuseApplicationResponse(
    val status: Int,
    val headers: List<MuseHeader> = emptyList(),
    val body: ByteArray = ByteArray(0),
    val endBody: Boolean = false,
) {
    fun encode(): ByteArray {
        val out = ByteArrayOutputStream()
        if (status != 0) out.write(MuseProto.int32Field(1, status))
        for (h in headers) out.write(MuseProto.delimitedField(2, h.encode()))
        if (body.isNotEmpty()) out.write(MuseProto.delimitedField(3, body))
        if (endBody) out.write(MuseProto.boolField(4, true))
        return out.toByteArray()
    }

    companion object {
        fun decode(data: ByteArray): MuseApplicationResponse {
            var status = 0
            val headers = mutableListOf<MuseHeader>()
            var body = ByteArray(0)
            var endBody = false
            val r = MuseProto.Reader(data)
            while (r.hasRemaining) {
                val (f, w) = r.readKey()
                when (f) {
                    1 -> {
                        if (w != MuseProto.WIRE_VARINT) throw MuseNoiseException.Proto("Resp.status")
                        val raw = r.readVarint()
                        if (raw < Int.MIN_VALUE || raw > Int.MAX_VALUE) {
                            throw MuseNoiseException.Proto("Resp.status range")
                        }
                        status = raw.toInt()
                    }
                    2 -> {
                        if (w != MuseProto.WIRE_DELIMITED) throw MuseNoiseException.Proto("Resp.headers")
                        headers.add(MuseHeader.decode(r.readDelimited()))
                    }
                    3 -> {
                        if (w != MuseProto.WIRE_DELIMITED) throw MuseNoiseException.Proto("Resp.body")
                        body = r.readDelimited()
                    }
                    4 -> {
                        if (w != MuseProto.WIRE_VARINT) throw MuseNoiseException.Proto("Resp.end_body")
                        endBody = r.readVarint() != 0L
                    }
                    else -> r.skipField(w)
                }
            }
            return MuseApplicationResponse(status, headers, body, endBody)
        }
    }
}

data class MuseBodyChunk(val data: ByteArray, val endBody: Boolean) {
    fun encode(): ByteArray {
        val out = ByteArrayOutputStream()
        if (data.isNotEmpty()) out.write(MuseProto.delimitedField(1, data))
        if (endBody) out.write(MuseProto.boolField(2, true))
        return out.toByteArray()
    }

    companion object {
        fun decode(data: ByteArray): MuseBodyChunk {
            var chunk = ByteArray(0)
            var endBody = false
            val r = MuseProto.Reader(data)
            while (r.hasRemaining) {
                val (f, w) = r.readKey()
                when (f) {
                    1 -> {
                        if (w != MuseProto.WIRE_DELIMITED) throw MuseNoiseException.Proto("BodyChunk.data")
                        chunk = r.readDelimited()
                    }
                    2 -> {
                        if (w != MuseProto.WIRE_VARINT) throw MuseNoiseException.Proto("BodyChunk.end_body")
                        endBody = r.readVarint() != 0L
                    }
                    else -> r.skipField(w)
                }
            }
            return MuseBodyChunk(chunk, endBody)
        }
    }
}

data class MuseReset(val code: MuseResetCode, val reason: String) {
    fun encode(): ByteArray {
        val out = ByteArrayOutputStream()
        if (code != MuseResetCode.UNSPECIFIED) out.write(MuseProto.int32Field(1, code.raw))
        if (reason.isNotEmpty()) out.write(MuseProto.stringField(2, reason))
        return out.toByteArray()
    }

    companion object {
        fun decode(data: ByteArray): MuseReset {
            var code = MuseResetCode.UNSPECIFIED
            var reason = ""
            val r = MuseProto.Reader(data)
            while (r.hasRemaining) {
                val (f, w) = r.readKey()
                when (f) {
                    1 -> {
                        if (w != MuseProto.WIRE_VARINT) throw MuseNoiseException.Proto("Reset.code")
                        val raw = r.readVarint()
                        if (raw < Int.MIN_VALUE || raw > Int.MAX_VALUE) {
                            throw MuseNoiseException.Proto("Reset.code unknown")
                        }
                        code = MuseResetCode.fromRaw(raw.toInt())
                    }
                    2 -> {
                        if (w != MuseProto.WIRE_DELIMITED) throw MuseNoiseException.Proto("Reset.reason")
                        reason = r.readString()
                    }
                    else -> r.skipField(w)
                }
            }
            return MuseReset(code, reason)
        }
    }
}

data class MuseServiceFrame(
    val streamId: Long,
    val payload: Payload?,
) {
    sealed class Payload {
        data class Request(val req: MuseApplicationRequest) : Payload()
        data class Response(val resp: MuseApplicationResponse) : Payload()
        data class BodyChunk(val chunk: MuseBodyChunk) : Payload()
        data class Reset(val reset: MuseReset) : Payload()
    }

    fun encode(): ByteArray {
        val out = ByteArrayOutputStream()
        if (streamId != 0L) out.write(MuseProto.int64Field(1, streamId))
        when (payload) {
            is Payload.Request -> out.write(MuseProto.delimitedField(2, payload.req.encode()))
            is Payload.Response -> out.write(MuseProto.delimitedField(3, payload.resp.encode()))
            is Payload.BodyChunk -> out.write(MuseProto.delimitedField(4, payload.chunk.encode()))
            is Payload.Reset -> out.write(MuseProto.delimitedField(5, payload.reset.encode()))
            null -> {}
        }
        return out.toByteArray()
    }

    companion object {
        fun decode(data: ByteArray): MuseServiceFrame {
            var streamId = 0L
            var payload: Payload? = null
            val r = MuseProto.Reader(data)
            while (r.hasRemaining) {
                val (f, w) = r.readKey()
                when (f) {
                    1 -> {
                        if (w != MuseProto.WIRE_VARINT) throw MuseNoiseException.Proto("Frame.stream_id")
                        streamId = r.readVarint()
                    }
                    2 -> {
                        if (w != MuseProto.WIRE_DELIMITED) throw MuseNoiseException.Proto("Frame.request")
                        payload = Payload.Request(MuseApplicationRequest.decode(r.readDelimited()))
                    }
                    3 -> {
                        if (w != MuseProto.WIRE_DELIMITED) throw MuseNoiseException.Proto("Frame.response")
                        payload = Payload.Response(MuseApplicationResponse.decode(r.readDelimited()))
                    }
                    4 -> {
                        if (w != MuseProto.WIRE_DELIMITED) throw MuseNoiseException.Proto("Frame.body_chunk")
                        payload = Payload.BodyChunk(MuseBodyChunk.decode(r.readDelimited()))
                    }
                    5 -> {
                        if (w != MuseProto.WIRE_DELIMITED) throw MuseNoiseException.Proto("Frame.reset")
                        payload = Payload.Reset(MuseReset.decode(r.readDelimited()))
                    }
                    else -> r.skipField(w)
                }
            }
            return MuseServiceFrame(streamId, payload)
        }
    }
}

data class MuseServiceRequest(val service: MuseServiceType, val payload: ByteArray) {
    fun encode(): ByteArray {
        val out = ByteArrayOutputStream()
        if (service != MuseServiceType.DAEMON) out.write(MuseProto.varintField(1, service.raw))
        if (payload.isNotEmpty()) out.write(MuseProto.delimitedField(2, payload))
        return out.toByteArray()
    }

    companion object {
        fun decode(data: ByteArray): MuseServiceRequest {
            var service = MuseServiceType.DAEMON
            var payload = ByteArray(0)
            val r = MuseProto.Reader(data)
            while (r.hasRemaining) {
                val (f, w) = r.readKey()
                when (f) {
                    1 -> {
                        if (w != MuseProto.WIRE_VARINT) throw MuseNoiseException.Proto("SvcReq.service")
                        service = MuseServiceType.fromRaw(r.readVarint())
                    }
                    2 -> {
                        if (w != MuseProto.WIRE_DELIMITED) throw MuseNoiseException.Proto("SvcReq.payload")
                        payload = r.readDelimited()
                    }
                    else -> r.skipField(w)
                }
            }
            return MuseServiceRequest(service, payload)
        }
    }
}

data class MuseServiceResponse(val payload: ByteArray) {
    fun encode(): ByteArray =
        if (payload.isEmpty()) ByteArray(0) else MuseProto.delimitedField(1, payload)

    companion object {
        fun decode(data: ByteArray): MuseServiceResponse {
            var payload = ByteArray(0)
            val r = MuseProto.Reader(data)
            while (r.hasRemaining) {
                val (f, w) = r.readKey()
                when (f) {
                    1 -> {
                        if (w != MuseProto.WIRE_DELIMITED) throw MuseNoiseException.Proto("SvcResp.payload")
                        payload = r.readDelimited()
                    }
                    else -> r.skipField(w)
                }
            }
            return MuseServiceResponse(payload)
        }
    }
}

// MARK: - Noise chunk framing

data class MuseNoiseFrame(
    val chunkId: Long,
    val chunkIndex: Int,
    val totalChunks: Int,
    val payload: ByteArray,
) {
    fun encode(): ByteArray {
        val out = ByteArrayOutputStream()
        if (chunkId != 0L) out.write(MuseProto.int64Field(1, chunkId))
        if (chunkIndex != 0) out.write(MuseProto.uint32Field(2, chunkIndex.toLong()))
        if (totalChunks != 0) out.write(MuseProto.uint32Field(3, totalChunks.toLong()))
        if (payload.isNotEmpty()) out.write(MuseProto.delimitedField(4, payload))
        return out.toByteArray()
    }

    companion object {
        const val MAX_CHUNK_PAYLOAD = 65489
        const val MAX_TOTAL_CHUNKS = 256
        const val MAX_ASSEMBLY_BYTES = 16 * 1024 * 1024
        const val MAX_PENDING_ASSEMBLIES = 16
        private val rng = SecureRandom()

        fun decode(data: ByteArray): MuseNoiseFrame {
            var chunkId = 0L
            var chunkIndex = 0
            var totalChunks = 1
            var payload = ByteArray(0)
            val r = MuseProto.Reader(data)
            while (r.hasRemaining) {
                val (f, w) = r.readKey()
                when (f) {
                    1 -> {
                        if (w != MuseProto.WIRE_VARINT) throw MuseNoiseException.Proto("NoiseFrame.chunk_id")
                        chunkId = r.readVarint()
                    }
                    2 -> {
                        if (w != MuseProto.WIRE_VARINT) throw MuseNoiseException.Proto("NoiseFrame.chunk_index")
                        val v = r.readVarint()
                        if (v < 0 || v > Int.MAX_VALUE) throw MuseNoiseException.Proto("chunk_index range")
                        chunkIndex = v.toInt()
                    }
                    3 -> {
                        if (w != MuseProto.WIRE_VARINT) throw MuseNoiseException.Proto("NoiseFrame.total_chunks")
                        val v = r.readVarint()
                        if (v < 0 || v > Int.MAX_VALUE) throw MuseNoiseException.Proto("total_chunks range")
                        totalChunks = v.toInt()
                    }
                    4 -> {
                        if (w != MuseProto.WIRE_DELIMITED) throw MuseNoiseException.Proto("NoiseFrame.payload")
                        payload = r.readDelimited()
                    }
                    else -> r.skipField(w)
                }
            }
            return MuseNoiseFrame(chunkId, chunkIndex, totalChunks, payload)
        }

        fun split(data: ByteArray, chunkId: Long? = null): List<ByteArray> {
            val id = chunkId ?: rng.nextLong()
            if (data.isEmpty()) {
                return listOf(MuseNoiseFrame(id, 0, 1, ByteArray(0)).encode())
            }
            val total = (data.size + MAX_CHUNK_PAYLOAD - 1) / MAX_CHUNK_PAYLOAD
            if (total > MAX_TOTAL_CHUNKS) throw MuseNoiseException.PayloadTooLarge(data.size)
            val frames = ArrayList<ByteArray>(total)
            for (i in 0 until total) {
                val start = i * MAX_CHUNK_PAYLOAD
                val end = minOf(start + MAX_CHUNK_PAYLOAD, data.size)
                frames.add(MuseNoiseFrame(id, i, total, data.copyOfRange(start, end)).encode())
            }
            return frames
        }
    }
}

class MuseNoiseFrameDecoder {
    private data class Assembly(
        val chunks: MutableMap<Int, ByteArray>,
        val total: Int,
        var totalBytes: Int,
        val createdAtMs: Long,
    )

    private val pending = LinkedHashMap<Long, Assembly>()
    private var poisoned = false

    fun decode(frameBytes: ByteArray): ByteArray? {
        if (poisoned) throw MuseNoiseException.Poisoned()
        try {
            val frame = MuseNoiseFrame.decode(frameBytes)
            if (frame.totalChunks < 1 || frame.totalChunks > MuseNoiseFrame.MAX_TOTAL_CHUNKS) {
                throw MuseNoiseException.Protocol("invalid totalChunks ${frame.totalChunks}")
            }
            if (frame.chunkIndex < 0 || frame.chunkIndex >= frame.totalChunks) {
                throw MuseNoiseException.Protocol("chunkIndex out of range")
            }
            if (frame.payload.size > MuseNoiseFrame.MAX_CHUNK_PAYLOAD) {
                throw MuseNoiseException.PayloadTooLarge(frame.payload.size)
            }
            val now = System.currentTimeMillis()
            pending.entries.removeIf { now - it.value.createdAtMs > 60_000L }

            val assembly = pending[frame.chunkId] ?: run {
                if (pending.size >= MuseNoiseFrame.MAX_PENDING_ASSEMBLIES) {
                    throw MuseNoiseException.Protocol("too many pending noise assemblies")
                }
                Assembly(HashMap(), frame.totalChunks, 0, now)
            }
            if (assembly.total != frame.totalChunks) {
                pending.remove(frame.chunkId)
                throw MuseNoiseException.Protocol("inconsistent totalChunks")
            }
            if (assembly.chunks.containsKey(frame.chunkIndex)) {
                pending.remove(frame.chunkId)
                throw MuseNoiseException.Protocol("duplicate chunkIndex")
            }
            assembly.totalBytes += frame.payload.size
            if (assembly.totalBytes > MuseNoiseFrame.MAX_ASSEMBLY_BYTES) {
                pending.remove(frame.chunkId)
                throw MuseNoiseException.PayloadTooLarge(assembly.totalBytes)
            }
            assembly.chunks[frame.chunkIndex] = frame.payload
            if (assembly.chunks.size < assembly.total) {
                pending[frame.chunkId] = assembly
                return null
            }
            pending.remove(frame.chunkId)
            if (assembly.total == 1) return assembly.chunks[0] ?: ByteArray(0)
            val out = ByteArrayOutputStream(assembly.totalBytes)
            for (i in 0 until assembly.total) {
                out.write(assembly.chunks[i] ?: ByteArray(0))
            }
            return out.toByteArray()
        } catch (e: Exception) {
            poisoned = true
            throw e
        }
    }
}

// MARK: - Noise_XX_25519_AESGCM_SHA256

class MuseCipherState {
    private var key: SecretKeySpec? = null
    private var nonce: Long = 0L
    private var poisoned = false

    val hasKey: Boolean get() = key != null

    fun initializeKey(raw: ByteArray) {
        if (poisoned) throw MuseNoiseException.Poisoned()
        if (raw.size != 32) throw MuseNoiseException.Protocol("AES-GCM key must be 32 bytes")
        key = SecretKeySpec(raw.copyOf(), "AES")
        nonce = 0L
    }

    fun encrypt(ad: ByteArray, plaintext: ByteArray): ByteArray {
        if (poisoned) throw MuseNoiseException.Poisoned()
        val k = key ?: return plaintext.copyOf()
        val n = nextNonce()
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, k, GCMParameterSpec(128, nonceIV(n)))
            if (ad.isNotEmpty()) cipher.updateAAD(ad)
            cipher.doFinal(plaintext)
        } catch (e: Exception) {
            poisoned = true
            throw MuseNoiseException.Protocol("encrypt failed: ${e.message}")
        }
    }

    fun decrypt(ad: ByteArray, ciphertext: ByteArray): ByteArray {
        if (poisoned) throw MuseNoiseException.Poisoned()
        val k = key ?: return ciphertext.copyOf()
        if (ciphertext.size < 16) {
            poisoned = true
            throw MuseNoiseException.Protocol("ciphertext shorter than AEAD tag")
        }
        val n = nextNonce()
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, nonceIV(n)))
            if (ad.isNotEmpty()) cipher.updateAAD(ad)
            cipher.doFinal(ciphertext)
        } catch (_: Exception) {
            poisoned = true
            throw MuseNoiseException.Protocol("decrypt failed")
        }
    }

    private fun nextNonce(): Long {
        if (nonce >= MAX_SAFE_NONCE) {
            poisoned = true
            throw MuseNoiseException.Protocol("nonce exhausted")
        }
        val current = nonce
        nonce += 1L
        return current
    }

    companion object {
        const val MAX_SAFE_NONCE: Long = (1L shl 53) - 1L

        fun nonceIV(nonce: Long): ByteArray {
            val buf = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
            buf.putInt(0)
            buf.putLong(nonce)
            return buf.array()
        }
    }
}

private object MuseNoiseCrypto {
    val PROTOCOL_NAME = "Noise_XX_25519_AESGCM_SHA256".toByteArray(Charsets.UTF_8)
    const val DH_KEY_LEN = 32
    const val AEAD_TAG_LEN = 16
    const val MIN_MSG2_LEN = DH_KEY_LEN + (DH_KEY_LEN + AEAD_TAG_LEN) + AEAD_TAG_LEN
    const val MIN_MSG3_LEN = DH_KEY_LEN + AEAD_TAG_LEN + AEAD_TAG_LEN
    val ALL_ZEROS_32 = ByteArray(32)
    val rng = SecureRandom()

    val LOW_ORDER_POINTS: List<ByteArray> = listOf(
        ByteArray(32),
        ByteArray(32).apply { this[0] = 1 },
        byteArrayOf(
            0xE0.toByte(), 0xEB.toByte(), 0x7A, 0x7C, 0x3B, 0x41, 0xB8.toByte(), 0xAE.toByte(),
            0x16, 0x56, 0xE3.toByte(), 0xFA.toByte(), 0xF1.toByte(), 0x9F.toByte(), 0xC4.toByte(), 0x6A,
            0xDA.toByte(), 0x09, 0x8D.toByte(), 0xEB.toByte(), 0x9C.toByte(), 0x32, 0xB1.toByte(), 0xFD.toByte(),
            0x86.toByte(), 0x62, 0x05, 0x16, 0x5F, 0x49, 0xB8.toByte(), 0x00
        ),
        byteArrayOf(
            0x5F, 0x9C.toByte(), 0x95.toByte(), 0xBC.toByte(), 0xA3.toByte(), 0x50, 0x8C.toByte(), 0x24,
            0xB1.toByte(), 0xD0.toByte(), 0xB1.toByte(), 0x55, 0x9C.toByte(), 0x83.toByte(), 0xEF.toByte(), 0x5B,
            0x04, 0x44, 0x5C, 0xC4.toByte(), 0x58, 0x1C, 0x8E.toByte(), 0x86.toByte(),
            0xD8.toByte(), 0x22, 0x4E, 0xDD.toByte(), 0xD0.toByte(), 0x9F.toByte(), 0x11, 0x57
        ),
        ByteArray(32) { i -> when (i) { 0 -> 0xEC.toByte(); 31 -> 0x7F; else -> 0xFF.toByte() } },
        ByteArray(32) { i -> when (i) { 0 -> 0xED.toByte(); 31 -> 0x7F; else -> 0xFF.toByte() } },
        ByteArray(32) { i -> when (i) { 0 -> 0xEE.toByte(); 31 -> 0x7F; else -> 0xFF.toByte() } },
    )

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    fun hkdf2(chainingKey: ByteArray, ikm: ByteArray): Pair<ByteArray, ByteArray> {
        val tempKey = hmacSha256(chainingKey, ikm)
        val out1 = hmacSha256(tempKey, byteArrayOf(0x01))
        val out2 = hmacSha256(tempKey, out1 + byteArrayOf(0x02))
        return out1 to out2
    }

    fun generateKeyPair(): X25519PrivateKeyParameters = X25519PrivateKeyParameters(rng)

    fun x25519DH(privateKey: X25519PrivateKeyParameters, publicKeyBytes: ByteArray): ByteArray {
        if (publicKeyBytes.size != DH_KEY_LEN) {
            throw MuseNoiseException.Protocol("x25519 invalid public key length")
        }
        if (LOW_ORDER_POINTS.any { constantTimeEqual(it, publicKeyBytes) }) {
            throw MuseNoiseException.Protocol("x25519 rejected low-order public key")
        }
        val pub = X25519PublicKeyParameters(publicKeyBytes, 0)
        val shared = ByteArray(DH_KEY_LEN)
        privateKey.generateSecret(pub, shared, 0)
        if (constantTimeEqual(shared, ALL_ZEROS_32)) {
            throw MuseNoiseException.Protocol("x25519 DH produced all-zeros")
        }
        return shared
    }

    fun constantTimeEqual(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (i in a.indices) {
            diff = diff or (a[i].toInt() xor b[i].toInt())
        }
        return diff == 0
    }
}

private class MuseSymmetricState {
    var ck = ByteArray(32)
    var h = ByteArray(32)
    var cipher = MuseCipherState()

    fun initialize() {
        val padded = ByteArray(32)
        MuseNoiseCrypto.PROTOCOL_NAME.copyInto(padded, 0, 0, MuseNoiseCrypto.PROTOCOL_NAME.size)
        h = padded
        ck = padded.copyOf()
        mixHash(ByteArray(0))
    }

    fun mixHash(data: ByteArray) {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(h)
        md.update(data)
        h = md.digest()
    }

    fun mixKey(ikm: ByteArray) {
        val (newCk, tempK) = MuseNoiseCrypto.hkdf2(ck, ikm)
        ck = newCk
        val next = MuseCipherState()
        next.initializeKey(tempK)
        cipher = next
    }

    fun encryptAndHash(plaintext: ByteArray): ByteArray {
        val ct = cipher.encrypt(h, plaintext)
        mixHash(ct)
        return ct
    }

    fun decryptAndHash(ciphertext: ByteArray): ByteArray {
        val pt = cipher.decrypt(h, ciphertext)
        mixHash(ciphertext)
        return pt
    }

    fun split(): Pair<MuseCipherState, MuseCipherState> {
        val (k1, k2) = MuseNoiseCrypto.hkdf2(ck, ByteArray(0))
        ck = ByteArray(32)
        h = ByteArray(32)
        val c1 = MuseCipherState().apply { initializeKey(k1) }
        val c2 = MuseCipherState().apply { initializeKey(k2) }
        return c1 to c2
    }
}

class MuseNoiseXXInitiator {
    private enum class Phase { CREATED, INITIALIZED, MSG1_SENT, MSG2_READ, MSG3_SENT, SPLIT, DEAD }

    private val ss = MuseSymmetricState()
    private var e: X25519PrivateKeyParameters? = null
    private var s: X25519PrivateKeyParameters? = null
    private var re: ByteArray? = null
    private var rs: ByteArray? = null
    private var phase = Phase.CREATED

    val handshakeHash: ByteArray get() = ss.h.copyOf()

    fun initialize() {
        if (phase != Phase.CREATED) throw MuseNoiseException.Protocol("wrong phase")
        ss.initialize()
        phase = Phase.INITIALIZED
    }

    fun writeMessage1(): ByteArray {
        if (phase != Phase.INITIALIZED) throw MuseNoiseException.Protocol("wrong phase")
        return try {
            val key = MuseNoiseCrypto.generateKeyPair()
            e = key
            val pub = key.generatePublicKey().encoded
            ss.mixHash(pub)
            ss.encryptAndHash(ByteArray(0))
            phase = Phase.MSG1_SENT
            pub
        } catch (ex: Exception) {
            phase = Phase.DEAD
            throw ex
        }
    }

    fun readMessage2(msg: ByteArray): ByteArray {
        if (phase != Phase.MSG1_SENT) throw MuseNoiseException.Protocol("wrong phase")
        if (msg.size < MuseNoiseCrypto.MIN_MSG2_LEN) {
            phase = Phase.DEAD
            throw MuseNoiseException.Protocol("message 2 too short (${msg.size})")
        }
        return try {
            val reBytes = msg.copyOfRange(0, 32)
            re = reBytes
            ss.mixHash(reBytes)
            val eKey = e ?: throw MuseNoiseException.Protocol("missing ephemeral key")
            val ee = MuseNoiseCrypto.x25519DH(eKey, reBytes)
            ss.mixKey(ee)

            val rsEnd = 32 + 32 + 16
            val rsBytes = ss.decryptAndHash(msg.copyOfRange(32, rsEnd))
            rs = rsBytes
            val es = MuseNoiseCrypto.x25519DH(eKey, rsBytes)
            ss.mixKey(es)

            val payload = ss.decryptAndHash(msg.copyOfRange(rsEnd, msg.size))
            phase = Phase.MSG2_READ
            payload
        } catch (ex: Exception) {
            phase = Phase.DEAD
            throw ex
        }
    }

    fun writeMessage3(): ByteArray {
        if (phase != Phase.MSG2_READ) throw MuseNoiseException.Protocol("wrong phase")
        return try {
            val key = MuseNoiseCrypto.generateKeyPair()
            s = key
            val encS = ss.encryptAndHash(key.generatePublicKey().encoded)
            val reBytes = re ?: throw MuseNoiseException.Protocol("missing remote ephemeral key")
            val se = MuseNoiseCrypto.x25519DH(key, reBytes)
            ss.mixKey(se)
            val encPayload = ss.encryptAndHash(ByteArray(0))
            phase = Phase.MSG3_SENT
            encS + encPayload
        } catch (ex: Exception) {
            phase = Phase.DEAD
            throw ex
        }
    }

    fun split(): Pair<MuseCipherState, MuseCipherState> {
        if (phase != Phase.MSG3_SENT) throw MuseNoiseException.Protocol("wrong phase")
        phase = Phase.SPLIT
        e = null; s = null; re = null; rs = null
        return ss.split()
    }
}

/** Test responder for verifying MuseNoiseXXInitiator in unit tests. */
class MuseNoiseXXResponder(private val payload: ByteArray = ByteArray(0)) {
    private enum class Phase { CREATED, INITIALIZED, MSG2_SENT, MSG3_READ, SPLIT, DEAD }

    private val ss = MuseSymmetricState()
    private var e: X25519PrivateKeyParameters? = null
    private var s: X25519PrivateKeyParameters? = null
    private var re: ByteArray? = null
    private var phase = Phase.CREATED

    val handshakeHash: ByteArray get() = ss.h.copyOf()

    fun initialize() {
        if (phase != Phase.CREATED) throw MuseNoiseException.Protocol("wrong phase")
        ss.initialize()
        phase = Phase.INITIALIZED
    }

    fun readMessage1AndWriteMessage2(msg1: ByteArray): ByteArray {
        if (phase != Phase.INITIALIZED) throw MuseNoiseException.Protocol("wrong phase")
        if (msg1.size < 32) {
            phase = Phase.DEAD
            throw MuseNoiseException.Protocol("msg1 too short")
        }
        return try {
            val reBytes = msg1.copyOfRange(0, 32)
            re = reBytes
            ss.mixHash(reBytes)
            ss.decryptAndHash(msg1.copyOfRange(32, msg1.size))

            val eKey = MuseNoiseCrypto.generateKeyPair()
            e = eKey
            val ePub = eKey.generatePublicKey().encoded
            ss.mixHash(ePub)
            val ee = MuseNoiseCrypto.x25519DH(eKey, reBytes)
            ss.mixKey(ee)

            val sKey = MuseNoiseCrypto.generateKeyPair()
            s = sKey
            val encS = ss.encryptAndHash(sKey.generatePublicKey().encoded)
            val es = MuseNoiseCrypto.x25519DH(sKey, reBytes)
            ss.mixKey(es)

            val encPayload = ss.encryptAndHash(payload)
            phase = Phase.MSG2_SENT
            ePub + encS + encPayload
        } catch (ex: Exception) {
            phase = Phase.DEAD
            throw ex
        }
    }

    fun readMessage3(msg3: ByteArray) {
        if (phase != Phase.MSG2_SENT) throw MuseNoiseException.Protocol("wrong phase")
        if (msg3.size < MuseNoiseCrypto.MIN_MSG3_LEN) {
            phase = Phase.DEAD
            throw MuseNoiseException.Protocol("msg3 too short")
        }
        try {
            val rsBytes = ss.decryptAndHash(msg3.copyOfRange(0, 48))
            val eKey = e ?: throw MuseNoiseException.Protocol("missing responder ephemeral key")
            val se = MuseNoiseCrypto.x25519DH(eKey, rsBytes)
            ss.mixKey(se)
            ss.decryptAndHash(msg3.copyOfRange(48, msg3.size))
            phase = Phase.MSG3_READ
        } catch (ex: Exception) {
            phase = Phase.DEAD
            throw ex
        }
    }

    fun split(): Pair<MuseCipherState, MuseCipherState> {
        if (phase != Phase.MSG3_READ) throw MuseNoiseException.Protocol("wrong phase")
        phase = Phase.SPLIT
        val (c1, c2) = ss.split()
        e = null; s = null; re = null
        return c2 to c1 // send=c2, recv=c1
    }
}

// MARK: - Transport & Control stream framing

class MuseNoiseTransport(
    private val send: MuseCipherState,
    private val recv: MuseCipherState,
) {
    private val decoder = MuseNoiseFrameDecoder()
    private var nextStreamId = 1L
    private var dead = false

    @Synchronized
    fun encryptHttpRequest(
        method: String,
        path: String,
        body: ByteArray = ByteArray(0),
        service: MuseServiceType = MuseServiceType.DAEMON,
        headers: List<MuseHeader> = emptyList(),
    ): Pair<Long, List<ByteArray>> =
        sendApplicationRequest(method, path, body, service, headers, endBody = true)

    @Synchronized
    fun startStreamRequest(
        method: String,
        path: String,
        service: MuseServiceType = MuseServiceType.DAEMON,
        headers: List<MuseHeader> = emptyList(),
    ): Pair<Long, List<ByteArray>> =
        sendApplicationRequest(method, path, ByteArray(0), service, headers, endBody = false)

    @Synchronized
    fun encryptBodyChunk(
        streamId: Long,
        data: ByteArray,
        service: MuseServiceType = MuseServiceType.DAEMON,
        endBody: Boolean = false,
    ): List<ByteArray> {
        if (dead) throw MuseNoiseException.Poisoned()
        return try {
            val frame = MuseServiceFrame(streamId, MuseServiceFrame.Payload.BodyChunk(MuseBodyChunk(data, endBody)))
            encryptRequest(service, frame)
        } catch (e: Exception) {
            dead = true
            throw e
        }
    }

    @Synchronized
    fun encryptReset(
        streamId: Long,
        service: MuseServiceType = MuseServiceType.DAEMON,
        code: MuseResetCode = MuseResetCode.CANCELLED,
        reason: String = "",
    ): List<ByteArray> {
        if (dead) throw MuseNoiseException.Poisoned()
        return try {
            val frame = MuseServiceFrame(streamId, MuseServiceFrame.Payload.Reset(MuseReset(code, reason)))
            encryptRequest(service, frame)
        } catch (e: Exception) {
            dead = true
            throw e
        }
    }

    @Synchronized
    fun decryptFrame(ciphertext: ByteArray): MuseServiceFrame? {
        if (dead) throw MuseNoiseException.Poisoned()
        return try {
            val plain = recv.decrypt(ByteArray(0), ciphertext)
            val reassembled = decoder.decode(plain) ?: return null
            val svcResp = MuseServiceResponse.decode(reassembled)
            if (svcResp.payload.isEmpty()) throw MuseNoiseException.Protocol("empty ServiceResponse")
            val frame = MuseServiceFrame.decode(svcResp.payload)
            if (frame.payload is MuseServiceFrame.Payload.Request) {
                throw MuseNoiseException.Protocol("unexpected request frame from server")
            }
            frame
        } catch (e: Exception) {
            dead = true
            throw e
        }
    }

    private fun sendApplicationRequest(
        method: String,
        path: String,
        body: ByteArray,
        service: MuseServiceType,
        headers: List<MuseHeader>,
        endBody: Boolean,
    ): Pair<Long, List<ByteArray>> {
        if (dead) throw MuseNoiseException.Poisoned()
        return try {
            val sid = nextStreamId++
            val req = MuseApplicationRequest(method, path, headers, body, endBody)
            val frame = MuseServiceFrame(sid, MuseServiceFrame.Payload.Request(req))
            sid to encryptRequest(service, frame)
        } catch (e: Exception) {
            dead = true
            throw e
        }
    }

    private fun encryptRequest(service: MuseServiceType, frame: MuseServiceFrame): List<ByteArray> {
        val reqBytes = MuseServiceRequest(service, frame.encode()).encode()
        val protoFrames = MuseNoiseFrame.split(reqBytes)
        return protoFrames.map { send.encrypt(ByteArray(0), it) }
    }
}

object MuseControlFraming {
    const val MAX_CONTROL_MESSAGE_BYTES = 256 * 1024
    const val MAX_INBOUND_MESSAGE_BYTES = 4 * 1024 * 1024

    fun encode(obj: JSONObject): ByteArray = encodeRaw(obj.toString().toByteArray(Charsets.UTF_8))

    fun encodeRaw(jsonBytes: ByteArray): ByteArray {
        val out = ByteArray(4 + jsonBytes.size)
        val len = jsonBytes.size
        out[0] = (len and 0xFF).toByte()
        out[1] = ((len ushr 8) and 0xFF).toByte()
        out[2] = ((len ushr 16) and 0xFF).toByte()
        out[3] = ((len ushr 24) and 0xFF).toByte()
        jsonBytes.copyInto(out, 4)
        return out
    }
}

class MuseControlDecoder {
    private var buffer = ByteArray(0)

    fun feed(data: ByteArray): List<JSONObject> {
        if (data.isNotEmpty()) {
            buffer = buffer + data
        }
        val out = mutableListOf<JSONObject>()
        while (buffer.size >= 4) {
            val b0 = buffer[0].toInt() and 0xFF
            val b1 = buffer[1].toInt() and 0xFF
            val b2 = buffer[2].toInt() and 0xFF
            val b3 = buffer[3].toInt() and 0xFF
            val length = b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
            if (length < 0 || length > MuseControlFraming.MAX_INBOUND_MESSAGE_BYTES) {
                throw MuseNoiseException.PayloadTooLarge(length)
            }
            if (buffer.size < 4 + length) break
            val raw = buffer.copyOfRange(4, 4 + length)
            buffer = buffer.copyOfRange(4 + length, buffer.size)
            if (raw.isEmpty()) continue
            try {
                out.add(JSONObject(raw.toString(Charsets.UTF_8)))
            } catch (_: Exception) {
                // Ignore malformed JSON frames
            }
        }
        return out
    }
}

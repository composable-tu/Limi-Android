package dev.tear.host.wire

import dev.tear.host.json.JsonObject
import dev.tear.host.json.JsonParseException
import dev.tear.host.json.JsonParser
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/** The overhead a chunk envelope reserves for itself: 128 bytes. */
private const val CHUNK_OVERHEAD: Int = 128

/**
 * Splits an encoded JSON-line `frame` into one or more wire lines, each at most `limit` bytes.
 * Frames that already fit are returned unchanged as a single element. Larger frames are split
 * into base64-encoded `{"v":4,"chunk":{...}}` lines.
 */
fun encodeChunkedFrame(
    frame: String,
    streamId: Long,
    limit: Int = MAX_FRAME_BYTES,
): List<String> {
    val raw = frame.toByteArray(Charsets.UTF_8)
    if (raw.size <= limit) return listOf(frame)
    if (streamId < 0 || streamId > MAX_ID) {
        refuse(null, "chunk: id " + streamId + " is past 2^53 - 1, which a JavaScript host can't read")
    }
    if (limit <= CHUNK_OVERHEAD + 4) {
        refuse(null, "frame too large: " + raw.size + " bytes exceeds limit " + limit)
    }
    val maxB64 = limit - CHUNK_OVERHEAD
    val rawPerChunk = (maxB64 / 4) * 3
    if (rawPerChunk == 0) {
        refuse(null, "frame too large: " + raw.size + " bytes exceeds limit " + limit)
    }
    val totalLong = (raw.size.toLong() + rawPerChunk - 1) / rawPerChunk
    if (totalLong > 0xFFFF_FFFFL) refuse(null, "frame requires too many chunks")
    val total = totalLong.toInt()
    val id = streamId.toString()
    val lines = ArrayList<String>(total)
    for (seq in 0 until total) {
        val start = seq * rawPerChunk
        val end = minOf(start + rawPerChunk, raw.size)
        val data = encodeBase64(raw, start, end)
        val line = "{\"v\":" + PROTOCOL_VERSION + ",\"chunk\":{\"id\":\"" + id +
            "\",\"seq\":" + seq + ",\"total\":" + total + ",\"data\":\"" + data + "\"}}\n"
        if (line.toByteArray(Charsets.UTF_8).size > limit) {
            refuse(null, "frame too large: " + line.length + " bytes exceeds limit " + limit)
        }
        lines.add(line)
    }
    return lines
}

/**
 * Pure, I/O-free reassembler for chunked host-protocol frames. Ordinary non-chunk lines pass
 * straight through; chunk lines are validated and reassembled deterministically.
 */
class FrameReassembler(
    val maxFrameBytes: Int = MAX_FRAME_BYTES,
    val maxReassembledBytes: Int = DEFAULT_MAX_REASSEMBLED_BYTES,
) {
    private class PartialFrame(
        val total: Int,
        var received: Int,
        var bytes: Int,
        val parts: Array<ByteArray?>,
    )

    private var totalInFlightBytes: Int = 0
    private val inFlight = LinkedHashMap<ULong, PartialFrame>()

    /** The number of chunked frames still being assembled. */
    val inFlightCount: Int
        get() = inFlight.size

    /** Feeds one raw line (with or without a trailing newline). */
    fun pushLine(line: String): String? {
        val trimmed = checkFrame(line, maxFrameBytes)
        val envelope = tryParseEnvelope(trimmed) ?: return line
        if (envelope.v != PROTOCOL_VERSION) {
            refuse(null, "unsupported protocol version: " + envelope.v + " (expected " + PROTOCOL_VERSION + ")")
        }
        val id = envelope.id
        if (id > MAX_ID.toULong()) {
            refuse(null, "chunk: id " + id + " is past 2^53 - 1, which a JavaScript host can't read")
        }
        val total = envelope.total
        if (total == 0) refuse(null, "chunk: 'total' must be at least 1")
        val maxChunks = minOf(MAX_CHUNKS_PER_FRAME, maxOf(1, maxReassembledBytes))
        if (total > maxChunks) {
            refuse(null, "chunk: 'total' " + total + " exceeds limit " + maxChunks)
        }
        val seq = envelope.seq
        if (seq < 0 || seq >= total) {
            refuse(null, "chunk: seq " + seq + " is out of range for total " + total)
        }
        val decoded = decodeBase64(envelope.data)
            ?: refuse(null, "chunk: invalid base64 payload")
        if (total > 1 && decoded.isEmpty()) {
            refuse(null, "chunk: empty payload in multi-chunk frame")
        }
        if (!inFlight.containsKey(id) && inFlight.size >= MAX_IN_FLIGHT_STREAMS) {
            refuse(null, "chunk: too many concurrent in-flight streams (limit " + MAX_IN_FLIGHT_STREAMS + ")")
        }
        val existing = inFlight[id]
        if (existing != null) {
            if (existing.total != total) {
                removeStream(id)
                refuse(null, "chunk: stream " + id + " changed total from " + existing.total + " to " + total)
            }
            if (existing.parts[seq] != null) {
                removeStream(id)
                refuse(null, "chunk: duplicate seq " + seq + " for stream " + id)
            }
        }
        val nextTotalBytes = totalInFlightBytes + decoded.size
        if (nextTotalBytes < 0 || nextTotalBytes > maxReassembledBytes) {
            removeStream(id)
            refuse(null, "frame too large: " + nextTotalBytes + " bytes exceeds limit " + maxReassembledBytes)
        }
        val entry = existing ?: PartialFrame(total, 0, 0, arrayOfNulls(total)).also { inFlight[id] = it }
        entry.bytes += decoded.size
        totalInFlightBytes = nextTotalBytes
        entry.parts[seq] = decoded
        entry.received += 1
        if (entry.received < entry.total) return null

        val finished = removeStream(id) ?: refuse(null, "chunk: stream " + id + " vanished")
        val out = ByteArrayOutputStream(finished.bytes)
        for (part in finished.parts) {
            if (part == null) refuse(null, "chunk: stream " + id + " is missing a part")
            out.write(part, 0, part.size)
        }
        return decodeUtf8(out.toByteArray())
    }

    /** Fails loudly if any chunked frame was truncated at EOF. */
    fun finish() {
        if (inFlight.isNotEmpty()) {
            refuse(null, "truncated chunked frame at EOF (" + inFlight.size + " incomplete stream(s))")
        }
    }

    private fun removeStream(id: ULong): PartialFrame? {
        val removed = inFlight.remove(id) ?: return null
        totalInFlightBytes -= removed.bytes
        if (totalInFlightBytes < 0) totalInFlightBytes = 0
        return removed
    }

    private class Envelope(val v: Int, val id: ULong, val seq: Int, val total: Int, val data: String)

    /** A chunk envelope, or `null` when the line is an ordinary frame (as serde treats it). */
    private fun tryParseEnvelope(trimmed: String): Envelope? {
        val value = try {
            JsonParser.parse(trimmed, MAX_JSON_DEPTH)
        } catch (e: JsonParseException) {
            return null
        } catch (e: IllegalArgumentException) {
            return null
        }
        val obj = value as? JsonObject ?: return null
        if (obj.entries.size != 2 || !obj.entries.containsKey("v") || !obj.entries.containsKey("chunk")) {
            return null
        }
        val v = obj.entries["v"].asUInt() ?: return null
        val chunk = obj.entries["chunk"] as? JsonObject ?: return null
        if (chunk.entries.size != 4) return null
        if (!chunk.entries.containsKey("id") || !chunk.entries.containsKey("seq") ||
            !chunk.entries.containsKey("total") || !chunk.entries.containsKey("data")
        ) {
            return null
        }
        val idText = chunk.entries["id"].asString() ?: return null
        val id = try {
            JsonParser.parseDecimalU64(idText, "chunk.id")
        } catch (e: JsonParseException) {
            return null
        } catch (e: IllegalArgumentException) {
            return null
        }
        val seq = chunk.entries["seq"].asUInt() ?: return null
        val total = chunk.entries["total"].asUInt() ?: return null
        val data = chunk.entries["data"].asString() ?: return null
        return Envelope(v, id, seq, total, data)
    }

    private fun decodeUtf8(bytes: ByteArray): String {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (e: Exception) {
            refuse(null, "chunk: reassembled frame is not valid UTF-8")
        }
    }
}

private const val BASE64_ALPHABET =
    "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

/** Pure-Kotlin RFC-4648 base64 encoder (compatible with JVM 17+ and Android API 24+ without java.util.Base64). */
internal fun encodeBase64(bytes: ByteArray, start: Int = 0, end: Int = bytes.size): String {
    val len = end - start
    if (len <= 0) return ""
    val out = StringBuilder(((len + 2) / 3) * 4)
    var i = start
    while (i < end) {
        val b0 = bytes[i].toInt() and 0xFF
        val rem = end - i
        if (rem >= 3) {
            val b1 = bytes[i + 1].toInt() and 0xFF
            val b2 = bytes[i + 2].toInt() and 0xFF
            out.append(BASE64_ALPHABET[b0 ushr 2])
            out.append(BASE64_ALPHABET[((b0 and 0x03) shl 4) or (b1 ushr 4)])
            out.append(BASE64_ALPHABET[((b1 and 0x0F) shl 2) or (b2 ushr 6)])
            out.append(BASE64_ALPHABET[b2 and 0x3F])
            i += 3
        } else if (rem == 2) {
            val b1 = bytes[i + 1].toInt() and 0xFF
            out.append(BASE64_ALPHABET[b0 ushr 2])
            out.append(BASE64_ALPHABET[((b0 and 0x03) shl 4) or (b1 ushr 4)])
            out.append(BASE64_ALPHABET[(b1 and 0x0F) shl 2])
            out.append('=')
            i += 2
        } else {
            out.append(BASE64_ALPHABET[b0 ushr 2])
            out.append(BASE64_ALPHABET[(b0 and 0x03) shl 4])
            out.append("==")
            i += 1
        }
    }
    return out.toString()
}

/** Strict base64: length a multiple of 4, the standard alphabet, `=` only as final padding. */
internal fun decodeBase64(text: String): ByteArray? {
    val bytes = text.toByteArray(Charsets.US_ASCII)
    if (bytes.size % 4 != 0) return null
    fun value(b: Byte): Int = when (b.toInt() and 0xFF) {
        in 'A'.code..'Z'.code -> (b.toInt() and 0xFF) - 'A'.code
        in 'a'.code..'z'.code -> (b.toInt() and 0xFF) - 'a'.code + 26
        in '0'.code..'9'.code -> (b.toInt() and 0xFF) - '0'.code + 52
        '+'.code -> 62
        '/'.code -> 63
        else -> -1
    }
    val out = ByteArrayOutputStream((bytes.size / 4) * 3)
    var i = 0
    while (i < bytes.size) {
        val isLast = i + 4 == bytes.size
        val a = value(bytes[i])
        val b = value(bytes[i + 1])
        if (a < 0 || b < 0) return null
        val c = bytes[i + 2]
        val d = bytes[i + 3]
        if (c == '='.code.toByte()) {
            if (!isLast || d != '='.code.toByte()) return null
            out.write((a shl 2) or (b shr 4))
        } else if (d == '='.code.toByte()) {
            if (!isLast) return null
            val cv = value(c)
            if (cv < 0) return null
            out.write((a shl 2) or (b shr 4))
            out.write(((b and 0xF) shl 4) or (cv shr 2))
        } else {
            val cv = value(c)
            val dv = value(d)
            if (cv < 0 || dv < 0) return null
            out.write((a shl 2) or (b shr 4))
            out.write(((b and 0xF) shl 4) or (cv shr 2))
            out.write(((cv and 0x3) shl 6) or dv)
        }
        i += 4
    }
    return out.toByteArray()
}
package org.siloserver.silo.common.player.video

import java.nio.ByteBuffer
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger

/**
 * Removes HDR10+ registered-user-data SEI NAL units from an unencrypted,
 * Annex-B Dolby Vision Profile 8 sample before it reaches a native DV decoder.
 *
 * Some Fire TV Dolby Vision decoders fail when the same sample carries both a
 * Dolby Vision RPU and HDR10+ dynamic metadata. The guard intentionally does
 * nothing for length-prefixed or malformed samples and preserves every SEI
 * payload that does not carry the standardized HDR10+ T.35 signature.
 *
 * This runs on the playback thread for every frame, and without tunneling that
 * thread also paces the picture. So it reads only the NAL units in front of the
 * first slice, where HDR10+ is carried, and moves the rest of the sample in bulk.
 * HDR10+ that a faulty muxer put after a slice is left in place: finding it would
 * mean reading the whole picture again.
 */
internal object DolbyVisionHdr10PlusSanitizer {
    fun sanitize(data: ByteBuffer): Boolean {
        val edits = findHdr10PlusEdits(data)
        if (edits.isEmpty()) return false

        val start = data.position()
        val limit = data.limit()
        var writePosition = edits.first().from
        for ((index, edit) in edits.withIndex()) {
            for (byte in edit.replacement) data.put(writePosition++, byte)
            val keepUntil = edits.getOrNull(index + 1)?.from ?: limit
            writePosition = data.moveBytes(edit.to, keepUntil, writePosition)
        }
        data.limit(writePosition)
        data.position(start)
        return true
    }

    /** Walks the NAL units in front of the first slice. Empty when nothing has to change. */
    private fun findHdr10PlusEdits(data: ByteBuffer): List<Edit> {
        val limit = data.limit()
        var offset = data.position()
        var edits: MutableList<Edit>? = null
        while (offset < limit) {
            val startCodeLength = startCodeLengthAt(data, offset, limit)
            if (startCodeLength == 0) break
            val nalStart = offset + startCodeLength
            val payloadStart = nalStart + HEVC_NAL_HEADER_SIZE
            if (payloadStart > limit) break
            val nalType = (data.get(nalStart).toInt() ushr 1) and 0x3f
            if (nalType <= LAST_SLICE_NAL_TYPE) break
            val nalEnd = nextStartCode(data, nalStart, limit)
            if (nalType == PREFIX_SEI_NAL_TYPE && payloadStart <= nalEnd) {
                val edit = when (classifySeiNal(data, payloadStart, nalEnd)) {
                    SeiClassification.HDR10_PLUS_ONLY -> Edit(offset, nalEnd)
                    SeiClassification.NEEDS_REWRITE -> rewriteSeiNal(data, offset, payloadStart, nalEnd)
                    SeiClassification.UNRELATED -> null
                }
                if (edit != null) edits = (edits ?: mutableListOf()).apply { add(edit) }
            }
            offset = nalEnd
        }
        return edits.orEmpty()
    }

    /** Drops only the HDR10+ message from a SEI NAL unit that carries others too. */
    private fun rewriteSeiNal(data: ByteBuffer, nalOffset: Int, payloadStart: Int, nalEnd: Int): Edit? {
        val payload = ByteArray(nalEnd - payloadStart)
        data.duplicate().apply { position(payloadStart) }.get(payload)
        val sanitized = sanitizeSeiRbsp(payload, 0, payload.size) ?: return null
        if (sanitized.isEmpty()) return Edit(nalOffset, nalEnd)
        val escaped = escapeRbsp(sanitized)
        // The edit is made in place, so it must not run into bytes that are still to be moved.
        return if (escaped.size <= payload.size) Edit(payloadStart, nalEnd, escaped) else null
    }

    /**
     * Copies [from, to) down to [destination] and returns the position after it. The ranges can
     * overlap: Android's bulk put is a memmove.
     */
    private fun ByteBuffer.moveBytes(from: Int, to: Int, destination: Int): Int {
        if (from == to || from == destination) return destination + (to - from)
        val source = duplicate().apply {
            limit(to)
            position(from)
        }
        duplicate().apply { position(destination) }.put(source)
        return destination + (to - from)
    }

    private fun startCodeLengthAt(data: ByteBuffer, index: Int, limit: Int): Int = when {
        index + 2 >= limit || data.get(index) != 0.toByte() || data.get(index + 1) != 0.toByte() -> 0
        data.get(index + 2) == 1.toByte() -> 3
        index + 3 < limit && data.get(index + 2) == 0.toByte() && data.get(index + 3) == 1.toByte() -> 4
        else -> 0
    }

    private fun nextStartCode(data: ByteBuffer, from: Int, limit: Int): Int {
        for (index in from until limit) {
            if (startCodeLengthAt(data, index, limit) != 0) return index
        }
        return limit
    }

    private fun classifySeiNal(data: ByteBuffer, from: Int, to: Int): SeiClassification {
        var cursor = from
        val type = readExtendedValue(data, to, cursor) ?: return SeiClassification.UNRELATED
        cursor = type.next
        val size = readExtendedValue(data, to, cursor) ?: return SeiClassification.UNRELATED
        cursor = size.next
        val signatureMatches = type.value == USER_DATA_REGISTERED_ITU_T_T35 &&
            size.value >= HDR10_PLUS_SIGNATURE.size + 1 &&
            cursor + HDR10_PLUS_SIGNATURE.size < to &&
            HDR10_PLUS_SIGNATURE.indices.all { offset ->
                data.get(cursor + offset) == HDR10_PLUS_SIGNATURE[offset]
            } && (data.get(cursor + HDR10_PLUS_SIGNATURE.size).toInt() and 0xff) in 0..1
        if (!signatureMatches) {
            return if (containsHdr10PlusSignature(data, from, to)) {
                SeiClassification.NEEDS_REWRITE
            } else SeiClassification.UNRELATED
        }

        cursor = advanceRbspBytes(data, cursor, size.value, to)
            ?: return SeiClassification.NEEDS_REWRITE
        if (cursor >= to || (data.get(cursor).toInt() and 0xff) != 0x80) {
            return SeiClassification.NEEDS_REWRITE
        }
        cursor++
        while (cursor < to && data.get(cursor) == 0.toByte()) cursor++
        return if (cursor == to) SeiClassification.HDR10_PLUS_ONLY else SeiClassification.NEEDS_REWRITE
    }

    private fun advanceRbspBytes(data: ByteBuffer, start: Int, count: Int, limit: Int): Int? {
        var cursor = start
        var consumed = 0
        var zeroRun = 0
        while (cursor < limit && consumed < count) {
            val value = data.get(cursor).toInt() and 0xff
            val next = if (cursor + 1 < limit) data.get(cursor + 1).toInt() and 0xff else null
            if (zeroRun >= 2 && value == 0x03 && next != null && next <= 0x03) {
                zeroRun = 0
                cursor++
                continue
            }
            consumed++
            zeroRun = if (value == 0) zeroRun + 1 else 0
            cursor++
        }
        return cursor.takeIf { consumed == count }
    }

    private fun containsHdr10PlusSignature(data: ByteBuffer, from: Int, to: Int): Boolean {
        val needed = HDR10_PLUS_SIGNATURE.size + 1
        for (index in from..(to - needed)) {
            if (HDR10_PLUS_SIGNATURE.indices.all { offset ->
                    data.get(index + offset) == HDR10_PLUS_SIGNATURE[offset]
                } && (data.get(index + HDR10_PLUS_SIGNATURE.size).toInt() and 0xff) in 0..1
            ) return true
        }
        return false
    }

    /** Null means unchanged; an empty array means the SEI NAL has no messages left. */
    private fun sanitizeSeiRbsp(source: ByteArray, from: Int, to: Int): ByteArray? {
        val rbsp = ByteArray((to - from).coerceAtLeast(0))
        var rbspSize = 0
        var zeroRun = 0
        for (index in from until to) {
            val value = source[index].toInt() and 0xff
            val next = source.getOrNull(index + 1)?.toInt()?.and(0xff)
            if (zeroRun >= 2 && value == 0x03 && next != null && next <= 0x03) {
                zeroRun = 0
                continue
            }
            rbsp[rbspSize++] = source[index]
            zeroRun = if (value == 0) zeroRun + 1 else 0
        }

        var cursor = 0
        var removed = false
        var keptMessage = false
        val filtered = ByteArrayOutputStream(rbspSize)
        while (cursor < rbspSize) {
            if ((rbsp[cursor].toInt() and 0xff) == 0x80) {
                filtered.write(rbsp, cursor, rbspSize - cursor)
                break
            }
            val messageStart = cursor
            val type = readExtendedValue(rbsp, rbspSize, cursor) ?: return null
            cursor = type.next
            val size = readExtendedValue(rbsp, rbspSize, cursor) ?: return null
            cursor = size.next
            if (size.value < 0 || cursor + size.value > rbspSize) return null
            val isHdr10Plus = type.value == USER_DATA_REGISTERED_ITU_T_T35 &&
                size.value >= HDR10_PLUS_SIGNATURE.size + 1 &&
                HDR10_PLUS_SIGNATURE.indices.all { offset ->
                    rbsp[cursor + offset] == HDR10_PLUS_SIGNATURE[offset]
                } && (rbsp[cursor + HDR10_PLUS_SIGNATURE.size].toInt() and 0xff) in 0..1
            val messageEnd = cursor + size.value
            if (isHdr10Plus) {
                removed = true
            } else {
                filtered.write(rbsp, messageStart, messageEnd - messageStart)
                keptMessage = true
            }
            cursor = messageEnd
        }
        if (!removed) return null
        return if (keptMessage) filtered.toByteArray() else byteArrayOf()
    }

    private fun escapeRbsp(rbsp: ByteArray): ByteArray {
        val output = ByteArrayOutputStream(rbsp.size)
        var zeroRun = 0
        for (value in rbsp) {
            val unsigned = value.toInt() and 0xff
            if (zeroRun >= 2 && unsigned <= 0x03) {
                output.write(0x03)
                zeroRun = 0
            }
            output.write(unsigned)
            zeroRun = if (unsigned == 0) zeroRun + 1 else 0
        }
        return output.toByteArray()
    }

    private fun readExtendedValue(data: ByteArray, limit: Int, start: Int): ExtendedValue? {
        var cursor = start
        var value = 0
        while (cursor < limit && (data[cursor].toInt() and 0xff) == 0xff) {
            value += 0xff
            cursor++
        }
        if (cursor >= limit) return null
        value += data[cursor].toInt() and 0xff
        return ExtendedValue(value, cursor + 1)
    }

    private fun readExtendedValue(data: ByteBuffer, limit: Int, start: Int): ExtendedValue? {
        var cursor = start
        var value = 0
        while (cursor < limit && (data.get(cursor).toInt() and 0xff) == 0xff) {
            value += 0xff
            cursor++
        }
        if (cursor >= limit) return null
        value += data.get(cursor).toInt() and 0xff
        return ExtendedValue(value, cursor + 1)
    }

    /** Bytes [from, to) of the sample give way to [replacement]. */
    private class Edit(val from: Int, val to: Int, val replacement: ByteArray = NO_BYTES)
    private data class ExtendedValue(val value: Int, val next: Int)
    private enum class SeiClassification { HDR10_PLUS_ONLY, UNRELATED, NEEDS_REWRITE }

    private const val HEVC_NAL_HEADER_SIZE = 2
    private const val LAST_SLICE_NAL_TYPE = 31
    private const val USER_DATA_REGISTERED_ITU_T_T35 = 4
    private const val PREFIX_SEI_NAL_TYPE = 39
    private val NO_BYTES = ByteArray(0)
    private val HDR10_PLUS_SIGNATURE = byteArrayOf(
        0xB5.toByte(), // ITU-T country code: United States
        0x00,
        0x3C, // terminal provider code
        0x00,
        0x01, // provider-oriented code
        0x04, // ST 2094-40 application identifier
    )
}

object PlaybackRuntimeCorrectionMetrics {
    private val sanitizedSamples = AtomicInteger(0)

    fun recordDolbyVisionHdr10PlusSample() {
        sanitizedSamples.incrementAndGet()
    }

    fun consumeDolbyVisionHdr10PlusSamples(): Int = sanitizedSamples.getAndSet(0)

    fun reset() {
        sanitizedSamples.set(0)
    }
}

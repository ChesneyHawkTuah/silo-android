package org.siloserver.silo.common.player.video

import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DolbyVisionHdr10PlusSanitizerTest {
    @Test
    fun compactsStandaloneHdr10PlusNalInPlace() {
        val first = nal(type = 32, payload = byteArrayOf(1, 2, 3))
        val hdr10Plus = seiNal(byteArrayOf(0xB5.toByte(), 0, 0x3C, 0, 1, 4, 1, 9))
        val last = nal(type = 1, payload = byteArrayOf(7, 8, 9))
        val buffer = ByteBuffer.allocateDirect(first.size + hdr10Plus.size + last.size)
            .put(first + hdr10Plus + last)
            .apply { flip() }

        assertTrue(DolbyVisionHdr10PlusSanitizer.sanitize(buffer))
        val actual = ByteArray(buffer.remaining()).also(buffer::get)
        assertContentEquals(first + last, actual)
    }

    @Test
    fun preservesUnrelatedRegisteredUserData() {
        val source = seiNal(byteArrayOf(0xB5.toByte(), 0, 0x31, 0, 1, 4))
        assertNull(sanitized(source))
    }

    @Test
    fun preservesOtherMessagesInTheSameSeiNal() {
        val hdrPayload = byteArrayOf(0xB5.toByte(), 0, 0x3C, 0, 1, 4, 1)
        val unrelatedMessage = byteArrayOf(5, 3, 7, 8, 9)
        val source = nal(
            type = 39,
            payload = byteArrayOf(4, hdrPayload.size.toByte()) + hdrPayload +
                unrelatedMessage + byteArrayOf(0x80.toByte()),
        )
        val expected = nal(type = 39, payload = unrelatedMessage + byteArrayOf(0x80.toByte()))

        assertContentEquals(expected, sanitized(source))
    }

    @Test
    fun leavesLengthPrefixedAndMalformedSamplesUntouched() {
        val lengthPrefixed = byteArrayOf(0, 0, 0, 4, 0x4e, 1, 4, 0)
        val truncatedSei = nal(type = 39, payload = byteArrayOf(4, 20, 0xB5.toByte()))

        assertNull(sanitized(lengthPrefixed))
        assertNull(sanitized(truncatedSei))
    }

    @Test
    fun recognizesEscapedHdr10PlusPayload() {
        val escaped = byteArrayOf(0xB5.toByte(), 0, 0x3C, 0, 1, 4, 0, 0, 3, 1)
        val source = seiNalRaw(payloadSize = 9, payload = escaped)

        assertContentEquals(byteArrayOf(), sanitized(source))
    }

    @Test
    fun stopsAtTheFirstSlice() {
        val hdr10Plus = seiNal(byteArrayOf(0xB5.toByte(), 0, 0x3C, 0, 1, 4, 1, 9))
        val slice = nal(type = 1, payload = byteArrayOf(7, 8, 9))
        assertNull(sanitized(slice + hdr10Plus))
        assertContentEquals(slice + hdr10Plus, sanitized(hdr10Plus + slice + hdr10Plus))
    }

    @Test
    fun appliesSeveralEditsInOneSample() {
        val hdr10Plus = byteArrayOf(0xB5.toByte(), 0, 0x3C, 0, 1, 4, 1, 9)
        val otherMessage = byteArrayOf(5, 3, 7, 8, 9)
        val end = byteArrayOf(0x80.toByte())
        val shared = nal(39, byteArrayOf(4, hdr10Plus.size.toByte()) + hdr10Plus + otherMessage + end)
        val parameterSet = nal(type = 32, payload = byteArrayOf(1, 2, 3))
        val picture = nal(type = 19, payload = ByteArray(5_000) { (it % 251 + 4).toByte() })

        assertContentEquals(
            nal(39, otherMessage + end) + parameterSet + nal(39, otherMessage + end) + picture,
            sanitized(shared + seiNal(hdr10Plus) + parameterSet + seiNal(hdr10Plus) + shared + picture),
        )
    }

    @Test
    fun keepsBytesOutsideTheSampleAndLargePicturesIntact() {
        val hdr10Plus = seiNal(byteArrayOf(0xB5.toByte(), 0, 0x3C, 0, 1, 4, 1, 9))
        val parameterSet = nal(type = 32, payload = byteArrayOf(1, 2, 3))
        val picture = nal(type = 19, payload = ByteArray(300_000) { (it % 251 + 4).toByte() })
        val rpu = nal(type = 62, payload = byteArrayOf(0x19, 8, 9))
        val sample = parameterSet + hdr10Plus + picture + rpu
        for (buffer in listOf(ByteBuffer.allocateDirect(sample.size + 8), ByteBuffer.allocate(sample.size + 8))) {
            buffer.put(4, 77)
            buffer.put(5 + sample.size, 88)
            buffer.position(5)
            buffer.put(sample)
            buffer.flip()
            buffer.position(5)

            assertTrue(DolbyVisionHdr10PlusSanitizer.sanitize(buffer))
            assertEquals(5, buffer.position())
            assertEquals(77, buffer.get(4))
            assertEquals(88, buffer.duplicate().apply { clear() }.get(5 + sample.size))
            assertContentEquals(parameterSet + picture + rpu, ByteArray(buffer.remaining()).also(buffer::get))
        }
    }

    /** The sanitized sample, or null when it was left alone. Direct and heap buffers must agree. */
    private fun sanitized(source: ByteArray): ByteArray? {
        val (direct, heap) = listOf(ByteBuffer.allocateDirect(source.size), ByteBuffer.allocate(source.size))
            .map { buffer ->
                buffer.put(source).flip()
                val changed = DolbyVisionHdr10PlusSanitizer.sanitize(buffer)
                val result = ByteArray(buffer.remaining()).also(buffer::get)
                if (!changed) assertContentEquals(source, result)
                result.takeIf { changed }
            }
        assertContentEquals(direct, heap)
        return direct
    }

    private fun seiNal(payload: ByteArray): ByteArray = seiNalRaw(payload.size, payload)

    private fun seiNalRaw(payloadSize: Int, payload: ByteArray): ByteArray =
        nal(type = 39, payload = byteArrayOf(4, payloadSize.toByte()) + payload + byteArrayOf(0x80.toByte()))

    private fun nal(type: Int, payload: ByteArray): ByteArray =
        byteArrayOf(0, 0, 0, 1, (type shl 1).toByte(), 1) + payload
}

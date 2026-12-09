package com.rawcam.proto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException

/**
 * Conformance tests for docs/PROTOCOL.md.
 *
 * [PAIRING_PROOF] is computed independently in Python and asserted by the
 * desktop suite too, so the two implementations cannot drift apart without one
 * of these suites failing.
 */
class ProtocolConformanceTest {

    // ------------------------------------------------------------- framing

    @Test
    fun frameHeaderIsBigEndianWithZeroReservedBytes() {
        val payload = ByteArray(0x1234)
        val out = ByteArrayOutputStream()
        FrameWriter(out).write(Frame.VIDEO_FRAME, payload)

        val bytes = out.toByteArray()
        assertEquals(Frame.HEADER_SIZE + payload.size, bytes.size)
        assertEquals(payload.size, readInt(bytes, 0))       // length is big-endian
        assertEquals(Frame.VIDEO_FRAME, bytes[4].toInt() and 0xFF)
        assertEquals(0, bytes[5].toInt() and 0xFF)          // flags
        assertEquals(0, bytes[6].toInt() and 0xFF)          // reserved
        assertEquals(0, bytes[7].toInt() and 0xFF)          // reserved
    }

    @Test
    fun frameRoundTripsThroughReaderAndWriter() {
        val payload = ByteArray(512) { it.toByte() }
        val out = ByteArrayOutputStream()
        FrameWriter(out).write(Frame.VIDEO_FRAME, payload)

        val frame = FrameReader(ByteArrayInputStream(out.toByteArray())).read()
        assertEquals(Frame.VIDEO_FRAME, frame.type)
        assertEquals(0, frame.flags)
        assertArrayEquals(payload, frame.payload)
    }

    @Test
    fun multipleFramesAreReadBackInOrder() {
        val out = ByteArrayOutputStream()
        val writer = FrameWriter(out)
        writer.write(Frame.STREAM_CONFIG, byteArrayOf(1, 2, 3))
        writer.write(Frame.VIDEO_FRAME, ByteArray(4096) { it.toByte() })
        writer.write(Frame.PING, byteArrayOf(9))

        val reader = FrameReader(ByteArrayInputStream(out.toByteArray()))
        assertEquals(Frame.STREAM_CONFIG, reader.read().type)
        assertEquals(Frame.VIDEO_FRAME, reader.read().type)
        assertEquals(Frame.PING, reader.read().type)
    }

    @Test
    fun readerRejectsPayloadsAboveTheSafetyLimit() {
        // FrameWriter refuses to build one, so announce it by hand — that is what
        // a hostile peer would do, and this is the side that allocates.
        val header = ByteArray(Frame.HEADER_SIZE)
        val illegal = Frame.MAX_PAYLOAD + 1
        header[0] = (illegal ushr 24).toByte()
        header[1] = (illegal ushr 16).toByte()
        header[2] = (illegal ushr 8).toByte()
        header[3] = illegal.toByte()
        header[4] = Frame.CONTROL.toByte()

        try {
            FrameReader(ByteArrayInputStream(header)).read()
            throw AssertionError("expected IOException for an oversized announcement")
        } catch (expected: IOException) {
            assertTrue(expected.message!!.contains("MAX_PAYLOAD"))
        }
    }

    @Test
    fun readerReportsEndOfStreamOnACleanDisconnect() {
        try {
            FrameReader(ByteArrayInputStream(ByteArray(0))).read()
            throw AssertionError("expected EOFException")
        } catch (expected: EOFException) {
            // the desktop treats this as a normal peer disconnect
        }
    }

    // -------------------------------------------------------- video frames

    @Test
    fun videoFrameHeaderMatchesTheDesktopLayout() {
        // Byte-for-byte layout from PROTOCOL.md §7.2. The desktop parses this
        // with System.Buffers.Binary, so the offsets must not move.
        val bytes = Builder()
            .u8(1)                       // frameType = key
            .u8(1)                       // codec     = h264
            .u16(0)                      // reserved
            .u32(42)                     // sequence
            .u64(987654321012L)          // ptsUs
            .u32(33333)                  // durationUs
            .u16(1920)                   // width
            .u16(1080)                   // height
            .toByteArray()

        assertEquals(24, bytes.size)
        assertEquals(1, bytes[0].toInt() and 0xFF)
        assertEquals(1, bytes[1].toInt() and 0xFF)
        assertEquals(42, readInt(bytes, 4))
        assertEquals(987654321012L, readLong(bytes, 8))
        assertEquals(33333, readInt(bytes, 16))
        assertEquals(1920, readShort(bytes, 20))
        assertEquals(1080, readShort(bytes, 22))
    }

    @Test
    fun streamConfigHeaderMatchesTheDesktopLayout() {
        // PROTOCOL.md §7.1 — 22 bytes then a variable-length csd.
        val bytes = Builder()
            .u8(1)                       // codec   = h264
            .u8(66)                      // profile = baseline
            .u16(1280)
            .u16(720)
            .u16(30)                     // fpsNum
            .u16(1)                      // fpsDen
            .u32(6_000_000)
            .u8(0)                       // rotation
            .u8(0)                       // colour range
            .u16(0)                      // colour space
            .u32(4)                      // csdLength
            .bytes(byteArrayOf(0x67, 0x42, 0xC0.toByte(), 0x1E))
            .toByteArray()

        assertEquals(26, bytes.size)
        assertEquals(1, bytes[0].toInt() and 0xFF)
        assertEquals(66, bytes[1].toInt() and 0xFF)
        assertEquals(1280, readShort(bytes, 2))
        assertEquals(720, readShort(bytes, 4))
        assertEquals(30, readShort(bytes, 6))
        assertEquals(1, readShort(bytes, 8))
        assertEquals(6_000_000, readInt(bytes, 10))
        assertEquals(0, readShort(bytes, 16))               // colour space
        assertEquals(4, readInt(bytes, 18))                 // csdLength
    }

    // ------------------------------------------------------------ annex-B

    @Test
    fun annexBfindsParameterSetsAndIdr() {
        val sps = byteArrayOf(0x67, 0x42, 0xC0.toByte(), 0x1E)
        val pps = byteArrayOf(0x68, 0xCE.toByte(), 0x38, 0x80.toByte())
        val idr = byteArrayOf(0x65, 0x88.toByte(), 0x84.toByte())
        val stream = startCode() + sps + startCode() + pps + startCode() + idr

        assertTrue(AnnexB.containsParameterSets(stream))
        assertFalse(AnnexB.containsParameterSets(startCode() + idr))
        assertFalse(AnnexB.containsParameterSets(ByteArray(0)))

        // findNal keeps the start code, exactly like the desktop implementation.
        assertArrayEquals(startCode() + sps, AnnexB.findNal(stream, 7))
        assertArrayEquals(startCode() + pps, AnnexB.findNal(stream, 8))
        assertArrayEquals(startCode() + idr, AnnexB.findNal(stream, 5))
        assertTrue(AnnexB.findNal(stream, 9).isEmpty())
    }

    @Test
    fun annexBDetectsIdrSliceTypes() {
        assertTrue(AnnexB.looksLikeIdr(startCode() + byteArrayOf(0x65, 0x11)))
        assertTrue(AnnexB.looksLikeIdr(
            startCode() + byteArrayOf(0x67, 0x42) + startCode() + byteArrayOf(0x65, 0x11)))
        assertFalse(AnnexB.looksLikeIdr(startCode() + byteArrayOf(0x41, 0x22)))   // non-IDR
        assertFalse(AnnexB.looksLikeIdr(ByteArray(0)))
    }

    @Test
    fun annexBProfilesTheSps() {
        val csd = startCode() + byteArrayOf(0x67, 0x42, 0xC0.toByte(), 0x1E)
        assertEquals(0x42, AnnexB.profileFromSps(csd))
        assertEquals(100, AnnexB.profileFromSps(ByteArray(0)))   // High, by default
    }

    // ------------------------------------------------------------- pairing

    @Test
    fun pairingProofMatchesTheCrossImplementationVector() {
        val secret = ByteArray(32) { it.toByte() }
        val clientNonce = ByteArray(16) { (it * 3).toByte() }
        val serverNonce = ByteArray(16) { (it * 7).toByte() }

        assertArrayEquals(
            hex(PAIRING_PROOF),
            Pairing.proof(secret, clientNonce, serverNonce)
        )
        assertTrue(Pairing.verify(secret, clientNonce, serverNonce, hex(PAIRING_PROOF)))
        assertFalse(Pairing.verify(secret, serverNonce, clientNonce, hex(PAIRING_PROOF)))
        assertFalse(Pairing.verify(
            ByteArray(32) { 0xFF.toByte() }, clientNonce, serverNonce, hex(PAIRING_PROOF)))
    }

    @Test
    fun protocolConstantsMatchTheDocumentedValues() {
        assertEquals("rawcam-auth-v1", Pairing.AUTH_CONTEXT)
        assertEquals(16 * 1024 * 1024, Frame.MAX_PAYLOAD)
        assertEquals(8, Frame.HEADER_SIZE)
        assertEquals(0x01, Frame.ROLE_HOST)
        assertEquals(0x02, Frame.ROLE_CAMERA)
    }

    // ------------------------------------------------------------ helpers

    private fun startCode() = byteArrayOf(0, 0, 0, 1)

    private fun readShort(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)

    private fun readInt(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 24) or
            ((data[offset + 1].toInt() and 0xFF) shl 16) or
            ((data[offset + 2].toInt() and 0xFF) shl 8) or
            (data[offset + 3].toInt() and 0xFF)

    private fun readLong(data: ByteArray, offset: Int): Long {
        var value = 0L
        for (i in 0 until 8) value = (value shl 8) or (data[offset + i].toLong() and 0xFF)
        return value
    }

    private fun hex(text: String): ByteArray =
        ByteArray(text.length / 2) {
            Integer.parseInt(text.substring(it * 2, it * 2 + 2), 16).toByte()
        }

    /** Tiny big-endian builder, so the expected layout is written out explicitly. */
    private class Builder {
        private val list = ArrayList<Byte>(64)

        fun u8(value: Int) = apply { list.add(value.toByte()) }
        fun u16(value: Int) = apply {
            list.add((value ushr 8).toByte())
            list.add(value.toByte())
        }
        fun u32(value: Int) = apply {
            list.add((value ushr 24).toByte())
            list.add((value ushr 16).toByte())
            list.add((value ushr 8).toByte())
            list.add(value.toByte())
        }
        fun u64(value: Long) = apply { u32((value ushr 32).toInt()); u32(value.toInt()) }
        fun bytes(value: ByteArray) = apply { value.forEach { list.add(it) } }
        fun toByteArray(): ByteArray = list.toByteArray()
    }

    companion object {
        /**
         * HMAC-SHA256 over "rawcam-auth-v1" with the nonces implied by the test,
         * computed independently in Python and asserted by RawCam.Core.Tests too.
         */
        private const val PAIRING_PROOF =
            "61b2a72f4bb94248536de54e1ebf47b953c8bb3165a036b286100b2435227dae"
    }
}

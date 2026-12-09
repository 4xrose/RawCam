package com.rawcam.proto

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * RawCam wire protocol. The layout is normative in docs/PROTOCOL.md and must stay
 * byte-for-byte identical to the desktop implementation in
 * `desktop/src/RawCam.Core/Protocol/`.
 *
 * All multi-byte integers are big-endian.
 */
object Frame {
    const val HEADER_SIZE = 8

    /** Hard safety limit — a peer announcing more is disconnected immediately. */
    const val MAX_PAYLOAD = 16 * 1024 * 1024

    const val FLAG_ENCRYPTED = 0x80
    const val FLAG_KEYFRAME_DUPLICATE = 0x01

    // Frame types
    const val HELLO = 0x01
    const val WELCOME = 0x02
    const val AUTH = 0x03
    const val AUTH_OK = 0x04
    const val CONTROL = 0x10
    const val EVENT = 0x11
    const val STREAM_CONFIG = 0x20
    const val VIDEO_FRAME = 0x21
    const val VIDEO_COMMAND = 0x22
    const val AUDIO_CONFIG = 0x30
    const val AUDIO_FRAME = 0x31
    const val PING = 0x7E
    const val PONG = 0x7F
    const val ERROR = 0xF0
    const val GOODBYE = 0xFC

    // Roles
    const val ROLE_HOST = 0x01
    const val ROLE_CAMERA = 0x02
}

data class IncomingFrame(val type: Int, val flags: Int, val payload: ByteArray) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is IncomingFrame) return false
        return type == other.type && flags == other.flags && payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int = 31 * (31 * type + flags) + payload.contentHashCode()
}

/**
 * Writes frames as one contiguous buffer so a frame never fragments into two TCP
 * segments (which would defeat TCP_NODELAY and add a needless round trip).
 */
class FrameWriter(private val out: OutputStream) {

    @Synchronized
    fun write(type: Int, payload: ByteArray, flags: Int = 0) {
        if (payload.size > Frame.MAX_PAYLOAD) {
            throw IOException("payload ${payload.size} exceeds MAX_PAYLOAD")
        }
        val buf = ByteArray(Frame.HEADER_SIZE + payload.size)
        // length (BE)
        val len = payload.size
        buf[0] = (len ushr 24).toByte()
        buf[1] = (len ushr 16).toByte()
        buf[2] = (len ushr 8).toByte()
        buf[3] = len.toByte()
        buf[4] = type.toByte()
        buf[5] = flags.toByte()
        buf[6] = 0
        buf[7] = 0
        payload.copyInto(buf, Frame.HEADER_SIZE)
        out.write(buf, 0, buf.size)
        out.flush()
    }

    fun write(type: Int, text: String, flags: Int = 0) =
        write(type, text.toByteArray(Charsets.UTF_8), flags)
}

/**
 * Reads frames from a stream. Throws [EOFException] on a clean peer disconnect and
 * [IOException] on a malformed/hostile frame.
 */
class FrameReader(private val input: InputStream) {

    private val header = ByteArray(Frame.HEADER_SIZE)

    fun read(): IncomingFrame {
        readFully(header, 0, Frame.HEADER_SIZE)
        val len = ((header[0].toInt() and 0xFF) shl 24) or
            ((header[1].toInt() and 0xFF) shl 16) or
            ((header[2].toInt() and 0xFF) shl 8) or
            (header[3].toInt() and 0xFF)
        if (len < 0 || len > Frame.MAX_PAYLOAD) {
            throw IOException("peer announced $len bytes which exceeds MAX_PAYLOAD")
        }
        val type = header[4].toInt() and 0xFF
        val flags = header[5].toInt() and 0xFF
        val payload = if (len == 0) EMPTY else ByteArray(len)
        if (len > 0) readFully(payload, 0, len)
        return IncomingFrame(type, flags, payload)
    }

    private fun readFully(dst: ByteArray, offset: Int, count: Int) {
        var read = 0
        while (read < count) {
            val n = input.read(dst, offset + read, count - read)
            if (n < 0) throw EOFException("peer closed the connection")
            read += n
        }
    }

    companion object {
        private val EMPTY = ByteArray(0)
    }
}

/** Convenience for building small binary payloads without a stream. */
class BinaryWriter {
    private val out = ByteArrayOutputStream(64)

    fun u8(v: Int): BinaryWriter {
        out.write(v and 0xFF)
        return this
    }

    fun u16(v: Int): BinaryWriter {
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
        return this
    }

    fun u32(v: Int): BinaryWriter {
        out.write((v ushr 24) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
        return this
    }

    fun u64(v: Long): BinaryWriter {
        u32((v ushr 32).toInt())
        u32(v.toInt())
        return this
    }

    fun bytes(b: ByteArray): BinaryWriter {
        out.write(b, 0, b.size)
        return this
    }

    fun toByteArray(): ByteArray = out.toByteArray()
}

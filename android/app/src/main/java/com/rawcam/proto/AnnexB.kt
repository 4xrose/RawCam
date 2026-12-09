package com.rawcam.proto

/**
 * Annex-B bitstream helpers.
 *
 * Kept free of Android dependencies and mirrored by
 * `desktop/src/RawCam.Core/Protocol/MediaPayloads.cs` — both sides must agree on
 * where a NAL starts, or the desktop will prepend parameter sets the phone
 * already sent.
 */
object AnnexB {

    /** True if the buffer starts with a three- or four-byte start code. */
    fun hasStartCode(data: ByteArray): Boolean =
        data.size >= 4 && data[0] == 0.toByte() && data[1] == 0.toByte() &&
            (data[2] == 1.toByte() || (data[2] == 0.toByte() && data[3] == 1.toByte()))

    /**
     * Returns the NAL of [nalType] **including its start code**, or an empty
     * array when it is not present. Empty, never null, so callers cannot forget
     * to check.
     */
    fun findNal(data: ByteArray, nalType: Int): ByteArray {
        var i = 0
        while (i + 3 < data.size) {
            val startCodeLength = startCodeAt(data, i)
            if (startCodeLength == 0) {
                i++
                continue
            }
            val headerIndex = i + startCodeLength
            if (headerIndex >= data.size) break

            val type = data[headerIndex].toInt() and 0x1F
            if (type == nalType) {
                val next = nextStartCode(data, headerIndex + 1)
                return data.copyOfRange(i, if (next < 0) data.size else next)
            }
            i = headerIndex + 1
        }
        return EMPTY
    }

    /** True when the access unit carries an SPS or PPS anywhere inside it. */
    fun containsParameterSets(data: ByteArray): Boolean =
        findNal(data, 7).isNotEmpty() || findNal(data, 8).isNotEmpty()

    /** True for IDR slice types (5, 19, 20). */
    fun looksLikeIdr(data: ByteArray): Boolean {
        var i = 0
        while (i + 3 < data.size) {
            val startCodeLength = startCodeAt(data, i)
            if (startCodeLength == 0) {
                i++
                continue
            }
            val headerIndex = i + startCodeLength
            if (headerIndex >= data.size) break
            when (data[headerIndex].toInt() and 0x1F) {
                5, 19, 20 -> return true
            }
            i = headerIndex + 1
        }
        return false
    }

    /** `profile_idc` of the SPS, used to report the profile to the desktop. */
    fun profileFromSps(csd: ByteArray): Int {
        val sps = findNal(csd, 7)
        if (sps.size < 6) return 100                    // High profile by default

        // Distinguish 00 00 00 01 from 00 00 01 before stepping over the start
        // code — otherwise the nal header is mistaken for part of it.
        val fourByteStart = sps.size >= 4 &&
            sps[0] == 0.toByte() && sps[1] == 0.toByte() &&
            sps[2] == 0.toByte() && sps[3] == 1.toByte()
        val startCodeLength = if (fourByteStart) 4 else 3

        val profileIndex = startCodeLength + 1          // skip the nal header byte
        return if (profileIndex < sps.size) sps[profileIndex].toInt() and 0xFF else 100
    }

    /** Length of the start code at [index], or 0 when there is none. */
    private fun startCodeAt(data: ByteArray, index: Int): Int = when {
        index + 3 < data.size &&
            data[index] == 0.toByte() && data[index + 1] == 0.toByte() &&
            data[index + 2] == 0.toByte() && data[index + 3] == 1.toByte() -> 4

        index + 2 < data.size &&
            data[index] == 0.toByte() && data[index + 1] == 0.toByte() &&
            data[index + 2] == 1.toByte() -> 3

        else -> 0
    }

    private fun nextStartCode(data: ByteArray, from: Int): Int {
        var i = from
        while (i + 2 < data.size) {
            if (startCodeAt(data, i) != 0) return i
            i++
        }
        return -1
    }

    private val EMPTY = ByteArray(0)
}

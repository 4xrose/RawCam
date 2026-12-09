package com.rawcam.proto

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Pairing proofs — the part of the handshake that proves the phone is allowed
 * to use this PC.
 *
 * Deliberately free of any Android dependency so it can be unit tested on a
 * plain JVM, and so the value can be checked against the desktop implementation
 * with a shared test vector (see docs/PROTOCOL.md §4.3).
 */
object Pairing {

    /**
     * Context string mixed into every proof. A captured proof must not be
     * replayable against some other service that happens to use HMAC-SHA256.
     */
    const val AUTH_CONTEXT = "rawcam-auth-v1"

    /** HMAC-SHA256(secret, AUTH_CONTEXT ‖ clientNonce ‖ serverNonce). */
    fun proof(secret: ByteArray, clientNonce: ByteArray, serverNonce: ByteArray): ByteArray {
        require(secret.size >= 16) { "pairing secret must be at least 16 bytes" }
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret, "HmacSHA256"))
        mac.update(AUTH_CONTEXT.toByteArray(Charsets.US_ASCII))
        mac.update(clientNonce)
        mac.update(serverNonce)
        return mac.doFinal()
    }

    /**
     * Constant-time comparison of a presented proof against the expected one.
     * A byte-by-byte compare would leak how much of an attempt was right.
     */
    fun verify(secret: ByteArray, clientNonce: ByteArray, serverNonce: ByteArray,
               presented: ByteArray): Boolean {
        val expected = proof(secret, clientNonce, serverNonce)
        if (expected.size != presented.size) return false
        var diff = 0
        for (i in expected.indices) diff = diff or (expected[i].toInt() xor presented[i].toInt())
        return diff == 0
    }
}

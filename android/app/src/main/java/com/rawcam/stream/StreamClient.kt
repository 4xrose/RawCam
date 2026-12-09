package com.rawcam.stream

import android.os.SystemClock
import com.rawcam.proto.Frame
import com.rawcam.proto.FrameReader
import com.rawcam.proto.FrameWriter
import com.rawcam.proto.Pairing
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

data class Endpoint(val host: String, val port: Int) {
    override fun toString() = "$host:$port"
}

/**
 * One RawCam session: a control channel (handshake + commands + telemetry) and a
 * separate media channel opened after authentication.
 *
 * Two sockets rather than one is deliberate — a 400 KB keyframe on the media
 * channel must never add latency to a `set zoom` command or a keep-alive.
 */
class StreamClient(
    private val endpoint: Endpoint,
    private val pairingSecret: ByteArray?,
    private val listener: Listener,
) {

    interface Listener {
        fun onSessionReady(sessionId: String) {}
        fun onControlResponse(id: Int, payload: JSONObject) {}
        fun onEvent(payload: JSONObject) {}
        fun onPong(clientMonoUs: Long, serverMonoUs: Long) {}
        fun onVideoCommand(payload: JSONObject) {}
        fun onError(code: String, message: String, fatal: Boolean) {}
        fun onDisconnected(reason: String) {}
    }

    @Volatile
    var sessionId: String = ""
        private set

    @Volatile
    var connected: Boolean = false
        private set

    /** Monotonic offset: serverMono ≈ clientMono + clockOffsetUs. */
    @Volatile
    var clockOffsetUs: Long = 0

    @Volatile
    var rttMs: Double = 0.0

    private var controlSocket: Socket? = null
    private var mediaSocket: Socket? = null
    private var controlWriter: FrameWriter? = null
    private var mediaWriter: FrameWriter? = null
    private var readerThread: Thread? = null
    private var pingThread: Thread? = null

    private val pinner: TlsPinner by lazy { TlsPinner(appContext) }

    /// <summary>SHA-256 fingerprint the host's certificate was pinned to, if any.</summary>
    fun hostFingerprint(): String? = pinner.pinnedFingerprint(endpoint.host)

    private val controlIds = AtomicInteger(1)
    private val pending = ConcurrentHashMap<Int, (JSONObject) -> Unit>()
    private val clockSamples = ArrayDeque<Long>()

    val control: FrameWriter
        get() = controlWriter ?: throw IOException("control channel not open")

    val media: FrameWriter
        get() = mediaWriter ?: throw IOException("media channel not open")

    /**
     * Runs the full handshake and opens both channels. Blocking; call off the main
     * thread. Throws [IOException] with a human-readable reason on failure.
     */
    fun connect() {
        val socket = Socket().apply {
            tcpNoDelay = true
            keepAlive = true
            connect(InetSocketAddress(endpoint.host, endpoint.port), CONNECT_TIMEOUT_MS)
            soTimeout = HANDSHAKE_TIMEOUT_MS
        }

        // Everything below this line is inside TLS: the pairing proof and the
        // video both travel over it, so nothing is readable on the wire.
        val transport: Socket = try {
            TlsPinner.wrap(socket, endpoint.host, endpoint.port, pinner)
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw IOException("secure connection to ${endpoint.host} failed: ${e.message}")
        }
        transport.soTimeout = HANDSHAKE_TIMEOUT_MS
        controlSocket = transport

        val out = BufferedOutputStream(transport.getOutputStream(), 64 * 1024)
        val input = BufferedInputStream(transport.getInputStream(), 64 * 1024)
        val writer = FrameWriter(out)
        val reader = FrameReader(input)
        controlWriter = writer

        // ---- HELLO -------------------------------------------------------
        val clientNonce = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
        val hello = JSONObject()
            .put("v", PROTOCOL_VERSION)
            .put("role", Frame.ROLE_CAMERA)
            .put("device", deviceInfo())
            .put("caps", capabilities())
            .put("nonce", clientNonce.encodeBase64())
        writer.write(Frame.HELLO, hello.toString())

        // ---- WELCOME -----------------------------------------------------
        val welcome = readJson(reader, Frame.WELCOME)
        val serverNonce = welcome.optString("nonce", welcome.optString("sessionId", ""))
        sessionId = welcome.getString("sessionId")
        if (welcome.optInt("v", 1) > PROTOCOL_VERSION) {
            throw IOException("PC app speaks protocol v${welcome.optInt("v")} which is newer " +
                "than this app (v$PROTOCOL_VERSION). Update RawCam on your phone.")
        }

        // ---- AUTH --------------------------------------------------------
        if (welcome.optBoolean("requireAuth", false)) {
            val secret = pairingSecret
                ?: throw IOException("This PC requires pairing — scan the QR code in the RawCam app.")
            val proof = Pairing.proof(secret, clientNonce, serverNonce.decodeBase64())
            val auth = JSONObject()
                .put("proof", proof.encodeBase64())
                .put("clientNonce", clientNonce.encodeBase64())
            writer.write(Frame.AUTH, auth.toString())
            val authOk = readJson(reader, Frame.AUTH_OK)
            if (!authOk.optBoolean("ok", false)) {
                throw IOException("Pairing was rejected by the PC.")
            }
        }

        // ---- media channel ----------------------------------------------
        val media = Socket().apply {
            tcpNoDelay = true
            keepAlive = true
            connect(InetSocketAddress(endpoint.host, endpoint.port), CONNECT_TIMEOUT_MS)
        }
        val mediaTransport: Socket = try {
            TlsPinner.wrap(media, endpoint.host, endpoint.port, pinner)
        } catch (e: Exception) {
            runCatching { media.close() }
            throw IOException("secure media channel failed: ${e.message}")
        }
        mediaTransport.soTimeout = 0
        mediaSocket = mediaTransport
        val mediaOut = BufferedOutputStream(mediaTransport.getOutputStream(), 256 * 1024)
        val mediaWriterLocal = FrameWriter(mediaOut)
        mediaWriter = mediaWriterLocal

        val attach = JSONObject()
            .put("v", PROTOCOL_VERSION)
            .put("kind", "media")
            .put("sessionId", sessionId)
        mediaWriterLocal.write(Frame.HELLO, attach.toString())

        // The host acknowledges the attach on the media channel before it starts
        // forwarding our frames; reading it here keeps the first video frame from
        // racing the session setup.
        val mediaReader = FrameReader(
            BufferedInputStream(mediaTransport.getInputStream(), 64 * 1024))
        val ack = mediaReader.read()
        if (ack.type != Frame.WELCOME) {
            throw IOException("media channel was not accepted (type=0x${ack.type.toString(16)})")
        }

        socket.soTimeout = 0
        connected = true

        readerThread = Thread({ readLoop(reader) }, "rawcam-control-reader").apply {
            isDaemon = true
            start()
        }

        // Keep a round trip running so the HUD shows a live RTT instead of a
        // permanent 0 ms, and so the host's clock estimate keeps refreshing.
        pingThread = Thread({
            while (connected && !Thread.currentThread().isInterrupted) {
                ping()
                try {
                    Thread.sleep(PING_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "rawcam-ping").apply {
            isDaemon = true
            start()
        }

        listener.onSessionReady(sessionId)
    }

    private fun readLoop(reader: FrameReader) {
        try {
            while (connected) {
                val frame = reader.read()
                when (frame.type) {
                    Frame.PONG -> {
                        if (frame.payload.size >= 16) {
                            val clientMono = readLongBE(frame.payload, 0)
                            val serverMono = readLongBE(frame.payload, 8)
                            onClockSample(clientMono, serverMono)
                            listener.onPong(clientMono, serverMono)
                        }
                    }

                    Frame.CONTROL -> {
                        val json = JSONObject(String(frame.payload, Charsets.UTF_8))
                        val id = json.optInt("id", -1)
                        if (id >= 0) {
                            pending.remove(id)?.invoke(json)
                                ?: listener.onControlResponse(id, json)
                        }
                    }

                    Frame.EVENT -> listener.onEvent(
                        JSONObject(String(frame.payload, Charsets.UTF_8))
                    )

                    Frame.VIDEO_COMMAND -> listener.onVideoCommand(
                        JSONObject(String(frame.payload, Charsets.UTF_8))
                    )

                    Frame.ERROR -> {
                        val json = JSONObject(String(frame.payload, Charsets.UTF_8))
                        listener.onError(
                            json.optString("code", "internal"),
                            json.optString("message", "unknown error"),
                            json.optBoolean("fatal", true)
                        )
                    }

                    Frame.GOODBYE -> {
                        listener.onDisconnected(String(frame.payload, Charsets.UTF_8))
                        break
                    }

                    Frame.PING -> {
                        // Answer with the echoed ping plus our own monotonic stamp so
                        // the host can solve for the clock offset and the RTT.
                        val echoed = if (frame.payload.size >= 8) readLongBE(frame.payload, 0) else 0L
                        val payload = com.rawcam.proto.BinaryWriter()
                            .u64(echoed)
                            .u64(SystemClock.elapsedRealtime() * 1000)
                            .toByteArray()
                        control?.write(Frame.PONG, payload)
                    }
                }
            }
        } catch (_: EOFException) {
            listener.onDisconnected("PC closed the connection")
        } catch (t: Throwable) {
            listener.onDisconnected(t.message ?: "control channel failed")
        } finally {
            connected = false
        }
    }

    private fun onClockSample(clientMonoUs: Long, serverMonoUs: Long) {
        // Round trip is measured on the phone: we stamp the pong the moment it lands.
        val now = SystemClock.elapsedRealtime() * 1000
        val rtt = (now - clientMonoUs).coerceAtLeast(0)
        val offset = serverMonoUs - clientMonoUs - rtt / 2
        synchronized(clockSamples) {
            clockSamples.addLast(offset)
            while (clockSamples.size > MAX_CLOCK_SAMPLES) clockSamples.removeFirst()
            // Median is robust against a single Wi-Fi hiccup corrupting the estimate.
            val sorted = clockSamples.sorted()
            clockOffsetUs = sorted[sorted.size / 2]
        }
        rttMs = rtt / 1000.0
    }

    fun sendControl(payload: JSONObject, onResponse: ((JSONObject) -> Unit)? = null): Int {
        val id = controlIds.getAndIncrement()
        payload.put("id", id)
        if (onResponse != null) {
            pending[id] = onResponse
            // Never leak a pending continuation if the PC never answers.
            handler.postDelayed({ pending.remove(id) }, RESPONSE_TIMEOUT_MS)
        }
        control.write(Frame.CONTROL, payload.toString())
        return id
    }

    fun requestKeyframe() {
        val json = JSONObject().put("op", "requestKeyframe")
        try {
            media.write(Frame.VIDEO_COMMAND, json.toString())
        } catch (_: IOException) {
            // Best effort: the next periodic IDR will recover us anyway.
        }
    }

    fun sendEvent(payload: JSONObject) {
        try {
            control.write(Frame.EVENT, payload.toString())
        } catch (_: IOException) {
            /* telemetry is never worth breaking a stream over */
        }
    }

    fun ping() {
        val payload = com.rawcam.proto.BinaryWriter()
            .u64(SystemClock.elapsedRealtime() * 1000)
            .toByteArray()
        try {
            control.write(Frame.PING, payload)
        } catch (_: IOException) {
        }
    }

    fun close(reason: String = "client closed") {
        if (!connected && controlSocket == null) return
        connected = false
        pingThread?.interrupt()
        pingThread = null
        try {
            control?.write(Frame.GOODBYE, reason.toByteArray(Charsets.UTF_8))
        } catch (_: IOException) {
        }
        runCatching { mediaSocket?.close() }
        runCatching { controlSocket?.close() }
        mediaSocket = null
        controlSocket = null
        pending.clear()
    }

    private fun readJson(reader: FrameReader, expectedType: Int): JSONObject {
        val frame = reader.read()
        if (frame.type == Frame.ERROR) {
            val err = JSONObject(String(frame.payload, Charsets.UTF_8))
            throw IOException(err.optString("message", err.optString("code", "rejected")))
        }
        if (frame.type != expectedType) {
            throw IOException("expected frame 0x${expectedType.toString(16)}, got 0x${frame.type.toString(16)}")
        }
        return JSONObject(String(frame.payload, Charsets.UTF_8))
    }

    private fun deviceInfo(): JSONObject {
        val id = android.provider.Settings.Secure.getString(
            contentResolver, android.provider.Settings.Secure.ANDROID_ID
        ) ?: "unknown"
        return JSONObject()
            .put("id", id)
            .put("name", android.os.Build.MODEL)
            .put("manufacturer", android.os.Build.MANUFACTURER)
            .put("model", android.os.Build.MODEL)
            .put("android", android.os.Build.VERSION.SDK_INT)
            .put("abi", android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: "")
    }

    private fun capabilities(): JSONObject = JSONObject()
        .put("codecs", org.json.JSONArray(listOf("h264")))
        .put("audio", true)
        .put(
            "controls",
            org.json.JSONArray(
                listOf("zoom", "focus", "exposure", "wb", "lens", "torch", "iso", "ev")
            )
        )

    private val contentResolver: android.content.ContentResolver
        get() = appContext.contentResolver

    companion object {
        const val PROTOCOL_VERSION = 1
        const val CONNECT_TIMEOUT_MS = 5_000
        const val HANDSHAKE_TIMEOUT_MS = 8_000
        const val RESPONSE_TIMEOUT_MS = 5_000L
        const val PING_INTERVAL_MS = 2_000L
        private const val MAX_CLOCK_SAMPLES = 8
        private const val MAX_CLOCK_DRIFT_US = 50_000_000L

        private lateinit var appContext: android.content.Context
        private lateinit var handler: android.os.Handler

        fun init(context: android.content.Context) {
            if (::appContext.isInitialized) return
            appContext = context.applicationContext
            handler = android.os.Handler(android.os.Looper.getMainLooper())
        }

        fun readLongBE(b: ByteArray, off: Int): Long =
            ((b[off].toLong() and 0xFF) shl 56) or
                ((b[off + 1].toLong() and 0xFF) shl 48) or
                ((b[off + 2].toLong() and 0xFF) shl 40) or
                ((b[off + 3].toLong() and 0xFF) shl 32) or
                ((b[off + 4].toLong() and 0xFF) shl 24) or
                ((b[off + 5].toLong() and 0xFF) shl 16) or
                ((b[off + 6].toLong() and 0xFF) shl 8) or
                (b[off + 7].toLong() and 0xFF)
    }
}

fun ByteArray.encodeBase64(): String =
    android.util.Base64.encodeToString(this, android.util.Base64.NO_WRAP)

fun String.decodeBase64(): ByteArray =
    android.util.Base64.decode(this, android.util.Base64.NO_WRAP)

fun ByteArray.toHexString(): String =
    joinToString("") { "%02x".format(it) }

fun sha256(data: ByteArray): ByteArray =
    MessageDigest.getInstance("SHA-256").digest(data)

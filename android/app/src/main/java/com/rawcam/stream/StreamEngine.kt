package com.rawcam.stream

import android.content.Context
import android.os.SystemClock
import android.util.Log
import android.util.Size
import com.rawcam.proto.Frame
import com.rawcam.proto.FrameWriter
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

enum class EngineState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    STREAMING,
    FAILED,
}

private const val TAG = "RawCam"

/**
 * Owns one connection to a PC: session handshake, control plane, camera lifecycle
 * and telemetry. The UI talks only to this class.
 */
class StreamEngine(
    private val context: Context,
    private val listener: Listener,
) : StreamClient.Listener, CameraStream.Listener {

    interface Listener {
        fun onState(state: EngineState, detail: String)
        fun onStats(stats: StreamStats)
        fun onPreviewSize(size: Size)
        fun onEvent(event: JSONObject)
    }

    @Volatile
    var state: EngineState = EngineState.DISCONNECTED
        private set

    private var client: StreamClient? = null
    private var camera: CameraStream? = null
    private var previewSurface: android.view.Surface? = null
    private var settings: StreamSettings? = null
    private var worker: Thread? = null

    @Volatile
    private var autoStart = true

    var previewSize: Size? = null
        private set

    // ============================================================= lifecycle

    fun connect(endpoint: Endpoint, pairingSecret: ByteArray?, startStreaming: Boolean = true) {
        if (state != EngineState.DISCONNECTED && state != EngineState.FAILED) return
        autoStart = startStreaming
        setState(EngineState.CONNECTING, endpoint.toString())

        worker = Thread({
            val newClient = StreamClient(endpoint, pairingSecret, this)
            // Assign before connect(): onSessionReady fires from inside it and the
            // engine must already be able to see the client to start the camera.
            client = newClient
            Log.i(TAG, "connecting to $endpoint")
            try {
                newClient.connect()
                // onSessionReady fires inside connect() and may already have started
                // the camera; writing CONNECTED unconditionally would clobber
                // STREAMING and leave the HUD claiming the stream is down while it
                // is very much up.
                if (state != EngineState.STREAMING) {
                    setState(EngineState.CONNECTED, newClient.sessionId)
                }
                tryStartPending()
            } catch (e: IOException) {
                client = null
                runCatching { newClient.close() }
                Log.e(TAG, "connect failed: ${e.message}")
                setState(EngineState.FAILED, e.message ?: "connection failed")
            } catch (t: Throwable) {
                client = null
                runCatching { newClient.close() }
                Log.e(TAG, "connect failed: ${t.javaClass.simpleName} ${t.message}")
                setState(EngineState.FAILED, t.message ?: "connection failed")
            }
        }, "rawcam-connect").apply {
            isDaemon = true
            start()
        }
    }

    /** Starts a stream that was requested before its prerequisites were met. */
    private fun tryStartPending() {
        if (!pendingStart) return
        pendingStart = false
        val params = pendingParams
        pendingParams = null
        startStream(params)
    }

    fun setPreviewSurface(surface: android.view.Surface?) {
        previewSurface = surface
        if (surface != null && pendingStart && client != null) {
            pendingStart = false
            val params = pendingParams
            pendingParams = null
            Thread({
                startStream(params)
            }, "rawcam-deferred-start").apply { isDaemon = true; start() }
        }
    }

    fun disconnect(reason: String = "user stopped") {
        stopStream()
        val c = client
        client = null
        Thread({
            runCatching { c?.close(reason) }
        }, "rawcam-close").apply { isDaemon = true; start() }
        setState(EngineState.DISCONNECTED, reason)
    }

    fun shutdown() {
        disconnect("app closing")
    }

    // ============================================================= streaming

    /** Set when a start was requested before the preview surface existed. */
    @Volatile
    private var pendingStart = false

    private var pendingParams: JSONObject? = null

    private fun startStream(params: JSONObject? = null) {
        if (state == EngineState.STREAMING) return

        // The preview surface is part of the capture session and the session needs a
        // live client; starting without either would give a black screen or throw.
        if (previewSurface == null || client == null) {
            Log.i(TAG, "start deferred: preview=${previewSurface != null} client=${client != null}")
            pendingStart = true
            pendingParams = params
            return
        }
        val c = client ?: return

        val requested = settings ?: defaultSettings()
        val resolved = if (params != null) mergeSettings(requested, params) else requested
        settings = resolved

        val cam = CameraStream(
            context = context,
            settings = resolved,
            previewSurface = previewSurface,
            client = c,
            listener = this,
        )
        camera = cam
        cam.start()
        if (cam.isRunning) {
            Log.i(TAG, "streaming ${resolved.width}x${resolved.height}@${resolved.fps} " +
                "camera=${resolved.cameraId}")
            setState(EngineState.STREAMING, "${resolved.width}x${resolved.height}@${resolved.fps}")
        } else {
            Log.w(TAG, "camera engine did not start (see fatal callback)")
        }
    }

    private fun stopStream() {
        val cam = camera ?: return
        Log.i(TAG, "stopping stream (state=$state)")
        camera = null
        Thread({
            runCatching { cam.stop() }
        }, "rawcam-camstop").apply { isDaemon = true; start() }
        if (state == EngineState.STREAMING) {
            setState(EngineState.CONNECTED, "stopped")
        }
    }

    fun restartStream(params: JSONObject) {
        if (state != EngineState.STREAMING && state != EngineState.CONNECTED) return
        stopStream()
        settings = null
        startStream(params)
    }

    /**
     * Applies parameters originating from the phone's own UI. Stream-shape keys
     * (resolution, fps, camera …) require a restart; camera controls are pushed
     * straight into the live capture request.
     *
     * A restart must fully stop the previous session before opening the camera
     * again — Android rejects a second client while the first still holds the
     * device, and racing them left the stream stopped with no error surfaced.
     */
    fun applyLocalParams(params: JSONObject): JSONObject {
        val restartKeys = listOf("width", "height", "fps", "bitrate", "cameraId", "codec")
        val needsRestart = restartKeys.any { params.has(it) }

        if (needsRestart) {
            val merged = mergeSettings(settings ?: defaultSettings(), params)
            settings = merged
            if (state == EngineState.STREAMING) {
                restartStream()
            }
            return JSONObject()
                .put("width", merged.width)
                .put("height", merged.height)
                .put("fps", merged.fps)
                .put("bitrate", merged.bitrate)
                .put("cameraId", merged.cameraId)
        }

        val cam = camera ?: return JSONObject()
        return cam.applyParams(params)
    }

    private fun restartStream() {
        val previous = camera
        Log.i(TAG, "restarting stream (previous=${previous != null})")
        camera = null
        setState(EngineState.CONNECTED, "restarting")
        Thread({
            runCatching { previous?.stop() }
            startStream(null)
        }, "rawcam-restart").apply {
            isDaemon = true
            start()
        }
    }

    fun currentSettings(): StreamSettings = settings ?: defaultSettings()

    private fun defaultSettings(): StreamSettings {
        val cameraId = preferredCameraId()
        return StreamSettings(
            cameraId = cameraId,
            width = 1280,
            height = 720,
            fps = 30,
            bitrate = 6_000_000,
        )
    }

    private fun preferredCameraId(): String {
        val manager = context.getSystemService(android.hardware.camera2.CameraManager::class.java)
        return try {
            manager.cameraIdList.firstOrNull { id ->
                manager.getCameraCharacteristics(id)
                    .get(android.hardware.camera2.CameraCharacteristics.LENS_FACING) ==
                    android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK
            } ?: manager.cameraIdList.first()
        } catch (t: Throwable) {
            "0"
        }
    }

    private fun mergeSettings(base: StreamSettings, params: JSONObject): StreamSettings {
        return StreamSettings(
            cameraId = params.optString("cameraId", base.cameraId),
            width = params.optInt("width", base.width),
            height = params.optInt("height", base.height),
            fps = params.optInt("fps", base.fps),
            bitrate = params.optInt("bitrate", base.bitrate),
            codec = when (params.optString("codec", "")) {
                "hevc" -> android.media.MediaFormat.MIMETYPE_VIDEO_HEVC
                else -> base.codec
            },
        )
    }

    // ======================================================== StreamClient

    override fun onSessionReady(sessionId: String) {
        if (autoStart) startStream(null)
    }

    override fun onControlResponse(id: Int, payload: JSONObject) {
        // Responses to requests we made are handled by their continuation; anything
        // else arriving unsolicited is a host-initiated change we simply accept.
    }

    override fun onEvent(payload: JSONObject) {
        handleHostCommand(payload)
    }

    override fun onVideoCommand(payload: JSONObject) {
        when (payload.optString("op")) {
            "requestKeyframe" -> camera?.requestKeyframe()
        }
    }

    override fun onPong(clientMonoUs: Long, serverMonoUs: Long) {}

    override fun onError(code: String, message: String, fatal: Boolean) {
        if (fatal) {
            stopStream()
            setState(EngineState.FAILED, message)
        } else {
            listener.onEvent(JSONObject().put("error", code).put("message", message))
        }
    }

    override fun onDisconnected(reason: String) {
        stopStream()
        client = null
        setState(EngineState.DISCONNECTED, reason)
    }

    // ======================================================== CameraStream

    override fun onStreamConfig(payload: ByteArray) {
        try {
            client?.media?.write(Frame.STREAM_CONFIG, payload)
        } catch (_: IOException) {
        }
    }

    override fun onStats(stats: StreamStats) {
        listener.onStats(stats)
        val c = client ?: return
        val now = SystemClock.elapsedRealtime()
        val event = JSONObject()
            .put("t", System.currentTimeMillis())
            .put(
                "stream", JSONObject()
                    .put("fps", round2(stats.fps))
                    .put("bitrate", stats.bitrate)
                    .put("frames", stats.frames)
                    .put("dropped", stats.dropped)
                    .put("queueDepth", stats.queueDepth)
            )
            .put(
                "net", JSONObject()
                    .put("rttMs", round2(stats.rttMs))
                    .put("retransmits", 0)
            )
            .put(
                "device", JSONObject()
                    .put("thermal", thermalStatus())
                    .put("monoUptimeMs", now)
            )
        c.sendEvent(event)
    }

    override fun onPreviewSize(size: Size) {
        previewSize = size
        listener.onPreviewSize(size)
    }

    override fun onFatal(message: String) {
        Log.e(TAG, "fatal: $message")
        val c = client
        stopStream()
        try {
            c?.control?.write(
                Frame.ERROR,
                JSONObject()
                    .put("code", "stream_error")
                    .put("message", message)
                    .put("fatal", true)
                    .toString()
            )
        } catch (_: IOException) {
        }
        setState(EngineState.FAILED, message)
    }

    // ======================================================== control plane

    /** Handles `EVENT`-framed host commands as well as direct control requests. */
    private fun handleHostCommand(json: JSONObject) {
        val op = json.optString("op")
        val id = json.optInt("id", -1)
        when (op) {
            "ping" -> reply(id, JSONObject().put("ok", true)
                .put("result", JSONObject().put("t", System.currentTimeMillis())))

            "start" -> {
                startStream(json.optJSONObject("params"))
                reply(id, JSONObject().put("ok", true))
            }

            "stop" -> {
                stopStream()
                reply(id, JSONObject().put("ok", true))
            }

            "set" -> {
                val params = json.optJSONObject("params")
                val target = json.optString("target", "camera")
                if (params == null) {
                    reply(id, JSONObject().put("ok", false)
                        .put("error", JSONObject().put("code", "bad_request")
                            .put("message", "missing params")))
                    return
                }
                when (target) {
                    // One entry point for both live camera controls and stream-shape
                    // changes: applyLocalParams restarts only when it has to.
                    "camera", "stream" -> {
                        val applied = applyLocalParams(params)
                        reply(id, JSONObject().put("ok", true).put("result", applied))
                    }

                    else -> reply(id, JSONObject().put("ok", false)
                        .put("error", JSONObject().put("code", "unsupported")
                            .put("message", "unknown target '$target'")))
                }
            }

            "get" -> reply(id, JSONObject().put("ok", true)
                .put("result", describe(json.optString("target", "device"))))

            "list" -> reply(id, JSONObject().put("ok", true)
                .put("result", listCameras()))

            "switch" -> {
                val cameraId = json.optString("cameraId", "")
                if (cameraId.isEmpty()) {
                    reply(id, JSONObject().put("ok", false)
                        .put("error", JSONObject().put("code", "bad_request")
                            .put("message", "missing cameraId")))
                    return
                }
                val wasStreaming = state == EngineState.STREAMING
                stopStream()
                settings = (settings ?: defaultSettings()).copy(cameraId = cameraId)
                if (wasStreaming) startStream(null)
                reply(id, JSONObject().put("ok", true)
                    .put("result", JSONObject().put("cameraId", cameraId)))
            }

            "requestKeyframe" -> camera?.requestKeyframe()

            else -> if (id >= 0) {
                reply(id, JSONObject().put("ok", false)
                    .put("error", JSONObject().put("code", "unsupported")
                        .put("message", "unknown op '$op'")))
            }
        }
    }

    private fun reply(id: Int, payload: JSONObject) {
        if (id < 0) return
        payload.put("id", id)
        val c = client ?: return
        try {
            c.control.write(Frame.CONTROL, payload.toString())
        } catch (_: IOException) {
        }
    }

    private fun describe(target: String): JSONObject = when (target) {
        "stream" -> {
            val s = settings ?: defaultSettings()
            JSONObject()
                .put("cameraId", s.cameraId)
                .put("width", s.width)
                .put("height", s.height)
                .put("fps", s.fps)
                .put("bitrate", s.bitrate)
                .put("state", state.name)
        }

        "capabilities" -> capabilities()

        else -> JSONObject()
            .put("name", android.os.Build.MODEL)
            .put("manufacturer", android.os.Build.MANUFACTURER)
            .put("android", android.os.Build.VERSION.SDK_INT)
            .put("battery", batteryPercent())
            .put("tempC", temperatureC())
            .put("thermal", thermalStatus())
    }

    private fun capabilities(): JSONObject {
        val manager = context.getSystemService(android.hardware.camera2.CameraManager::class.java)
        val caps = JSONObject().put("cameras", JSONArray())
        try {
            for (id in manager.cameraIdList) {
                val chars = manager.getCameraCharacteristics(id)
                val entry = JSONObject()
                    .put("id", id)
                    .put(
                        "facing", when (chars.get(android.hardware.camera2.CameraCharacteristics.LENS_FACING)) {
                            android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK -> "back"
                            android.hardware.camera2.CameraCharacteristics.LENS_FACING_FRONT -> "front"
                            else -> "external"
                        }
                    )
                chars.get(android.hardware.camera2.CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    ?.getOutputSizes(android.graphics.SurfaceTexture::class.java)
                    ?.let { sizes ->
                        val arr = JSONArray()
                        sizes.sortedByDescending { it.width * it.height }.forEach {
                            arr.put(JSONObject().put("width", it.width).put("height", it.height))
                        }
                        entry.put("sizes", arr)
                    }
                caps.getJSONArray("cameras").put(entry)
            }
        } catch (_: Throwable) {
        }
        return caps
    }

    private fun listCameras(): JSONObject = capabilities()

    // ============================================================= helpers

    private fun setState(next: EngineState, detail: String) {
        state = next
        listener.onState(next, detail)
    }

    private fun batteryPercent(): Int = try {
        val bm = context.getSystemService(android.content.Context.BATTERY_SERVICE)
            as android.os.BatteryManager
        bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
    } catch (t: Throwable) {
        -1
    }

    /**
     * Device temperature in °C, or NaN when the platform does not expose it.
     * `BatteryManager` has no temperature property, so we read the kernel's
     * power-supply node directly and fall back gracefully.
     */
    private fun temperatureC(): Double = try {
        val path = listOf(
            "/sys/class/power_supply/battery/temp",
            "/sys/class/thermal/thermal_zone0/temp"
        ).firstOrNull { java.io.File(it).canRead() } ?: return Double.NaN
        val raw = java.io.File(path).readText().trim().toDouble()
        // Both nodes report tenths of a degree Celsius.
        if (raw > 1000) raw / 1000.0 else raw / 10.0
    } catch (t: Throwable) {
        Double.NaN
    }

    private fun thermalStatus(): String {
        return try {
            val pm = context.getSystemService(android.content.Context.POWER_SERVICE)
                as android.os.PowerManager
            when (pm.currentThermalStatus) {
                android.os.PowerManager.THERMAL_STATUS_NONE -> "none"
                android.os.PowerManager.THERMAL_STATUS_LIGHT -> "light"
                android.os.PowerManager.THERMAL_STATUS_MODERATE -> "moderate"
                android.os.PowerManager.THERMAL_STATUS_SEVERE -> "severe"
                android.os.PowerManager.THERMAL_STATUS_CRITICAL -> "critical"
                android.os.PowerManager.THERMAL_STATUS_EMERGENCY -> "emergency"
                android.os.PowerManager.THERMAL_STATUS_SHUTDOWN -> "shutdown"
                else -> "unknown"
            }
        } catch (t: Throwable) {
            "unknown"
        }
    }

    private fun round2(v: Double): Double = kotlin.math.round(v * 100) / 100.0
}

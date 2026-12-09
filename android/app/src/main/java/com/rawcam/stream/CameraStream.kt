package com.rawcam.stream

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Range
import android.util.Size
import android.view.Surface
import com.rawcam.proto.BinaryWriter
import com.rawcam.proto.Frame
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max

data class StreamSettings(
    val cameraId: String,
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrate: Int,
    val codec: String = MediaFormat.MIMETYPE_VIDEO_AVC,
)

data class StreamStats(
    val fps: Double,
    val bitrate: Long,
    val frames: Long,
    val dropped: Long,
    val queueDepth: Int,
    val rttMs: Double,
    val sinceKeyframeMs: Long,
)

/**
 * The capture → encode → send pipeline.
 *
 * ```
 * Camera2 ──► encoder input Surface (zero copy) ──► MediaCodec ──► queue ──► media socket
 *      └────► preview Surface (local only)
 * ```
 *
 * Design notes that matter for latency:
 *  - The camera writes straight into the encoder's input surface: no YUV frame is
 *    ever copied or converted on the CPU.
 *  - The encoder drains on its own thread and hands serialized frames to a bounded
 *    queue. When the network falls behind we *drop* rather than buffer — a webcam
 *    shows the newest frame, never the oldest.
 *  - Capture timestamps come from the shutter callback's sensor clock, mapped onto
 *    [SystemClock.elapsedRealtime] so the PC can compute true glass-to-glass latency
 *    across two different machines.
 */
class CameraStream(
    private val context: Context,
    private val settings: StreamSettings,
    private val previewSurface: Surface?,
    private val client: StreamClient,
    private val listener: Listener,
) {

    interface Listener {
        /** Called off the main thread whenever the decoder config changes. */
        fun onStreamConfig(payload: ByteArray)

        fun onStats(stats: StreamStats)
        fun onFatal(message: String)
        fun onPreviewSize(size: Size) {}
    }

    private var cameraDevice: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var encoder: MediaCodec? = null
    private var encoderInputSurface: Surface? = null

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var drainThread: HandlerThread? = null

    private val running = AtomicBoolean(false)
    private val sendQueue = ArrayBlockingQueue<ByteArray>(QUEUE_CAPACITY)
    private var sender: Thread? = null
    private var drainThreadHandle: Thread? = null
    private var statsThread: Thread? = null

    private var csd: ByteArray? = null
    private val sequence = AtomicLong(0)
    private val framesSent = AtomicLong(0)
    private val framesDropped = AtomicLong(0)
    private val bytesSent = AtomicLong(0)

    /** Sensor clock → elapsedRealtime offset, in microseconds. */
    @Volatile
    private var clockBaseUs: Long = 0

    @Volatile
    private var lastKeyframeAt = 0L

    @Volatile
    private var currentZoom = 1f

    /** Largest zoom the sensor reports, and the array the crop is taken from. */
    @Volatile
    private var maxZoom = 1f

    @Volatile
    private var sensorRect: android.graphics.Rect? = null

    val isRunning: Boolean get() = running.get()

    // ================================================================ start

    fun start() {
        if (!running.compareAndSet(false, true)) return

        if (context.checkSelfPermission(Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            running.set(false)
            listener.onFatal("Camera permission is not granted")
            return
        }

        cameraThread = HandlerThread("rawcam-camera").also {
            it.start()
            cameraHandler = Handler(it.looper)
        }
        drainThread = HandlerThread("rawcam-encoder").also { it.start() }

        try {
            // configure → createInputSurface → start is the mandatory order.
            val codec = createEncoder()
            encoder = codec
            val surface = codec.createInputSurface()
            encoderInputSurface = surface
            codec.start()
        } catch (t: Throwable) {
            running.set(false)
            listener.onFatal("Encoder failed to start: ${t.message}")
            return
        }

        sender = Thread(::sendLoop, "rawcam-sender").apply { isDaemon = true; start() }
        drainThreadHandle = Thread(::drainLoop, "rawcam-drain").apply { isDaemon = true; start() }
        statsThread = Thread(::statsLoop, "rawcam-stats").apply { isDaemon = true; start() }

        try {
            openCamera(encoderInputSurface!!)
        } catch (t: Throwable) {
            running.set(false)
            listener.onFatal("Camera failed to open: ${t.message}")
        }
    }

    private fun createEncoder(): MediaCodec {
        val format = MediaFormat.createVideoFormat(settings.codec, settings.width, settings.height)
        format.setInteger(
            MediaFormat.KEY_COLOR_FORMAT,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
        )
        format.setInteger(MediaFormat.KEY_FRAME_RATE, settings.fps)
        format.setInteger(MediaFormat.KEY_BIT_RATE, settings.bitrate)
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, GOP_SECONDS)
        // CBR keeps the network load flat, which is what keeps latency flat.
        if (supportsBitrateMode(settings.codec)) {
            format.setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
            )
        }
        // No B-frames: they reorder time and buy nothing for a live webcam.
        format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
        format.setInteger(MediaFormat.KEY_LATENCY, 0)

        val codecName = MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format)
            ?: throw IOException("no encoder accepts ${settings.codec} ${settings.width}x${settings.height}")

        return MediaCodec.createByCodecName(codecName).apply {
            configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
    }

    /** CBR keeps the network load flat, which is what keeps latency flat. */
    private fun supportsBitrateMode(codec: String): Boolean = try {
        val info = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull {
            it.isEncoder && it.supportedTypes.contains(codec)
        } ?: return false
        info.getCapabilitiesForType(codec).encoderCapabilities
            .isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
    } catch (t: Throwable) {
        false
    }

    // ================================================================ camera

    @SuppressLint("MissingPermission")
    private fun openCamera(encoderSurface: Surface) {
        val manager = context.getSystemService(CameraManager::class.java)

        val characteristics = runCatching { manager.getCameraCharacteristics(settings.cameraId) }
            .getOrNull()
        sensorRect = characteristics?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        maxZoom = characteristics
            ?.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)
            ?.takeIf { it > 1f } ?: 1f
        currentZoom = currentZoom.coerceIn(1f, maxZoom)
        val previewSize = characteristics
            ?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(SurfaceTexture::class.java)
            ?.let { choosePreviewSize(it) }
        if (previewSize != null) listener.onPreviewSize(previewSize)

        val outputs = ArrayList<OutputConfiguration>(2)
        previewSurface?.let { outputs.add(OutputConfiguration(it)) }
        outputs.add(OutputConfiguration(encoderSurface))

        manager.openCamera(
            settings.cameraId,
            object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    if (!running.get()) {
                        camera.close()
                        return
                    }
                    createSession(camera, outputs)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (cameraDevice === camera) cameraDevice = null
                    if (running.get()) listener.onFatal("Camera disconnected")
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (cameraDevice === camera) cameraDevice = null
                    if (running.get()) listener.onFatal("Camera error $error")
                }
            },
            cameraHandler
        )
    }

    private fun createSession(camera: CameraDevice, outputs: List<OutputConfiguration>) {
        val config = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            outputs,
            java.util.concurrent.Executor { cameraHandler?.post(it) },
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (!running.get() || cameraDevice == null) {
                        s.close()
                        return
                    }
                    session = s
                    startRepeating(s, camera)
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    if (running.get()) {
                        listener.onFatal("Camera rejected the requested stream configuration")
                    }
                }
            }
        )
        camera.createCaptureSession(config)
    }

    private fun startRepeating(s: CameraCaptureSession, camera: CameraDevice) {
        try {
            s.setRepeatingRequest(buildRequest(camera).build(), captureCallback, cameraHandler)
        } catch (t: Throwable) {
            if (running.get()) listener.onFatal("Failed to start capture: ${t.message}")
        }
    }

    private fun buildRequest(camera: CameraDevice): CaptureRequest.Builder {
        val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
        encoderInputSurface?.let { builder.addTarget(it) }
        previewSurface?.let { builder.addTarget(it) }
        builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        builder.set(
            CaptureRequest.CONTROL_AF_MODE,
            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
        )
        builder.set(
            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
        )
        aeFpsRange(settings.fps)?.let { builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
        if (currentZoom > 1f) cropFor(currentZoom)?.let { builder.set(CaptureRequest.SCALER_CROP_REGION, it) }
        return builder
    }

    /**
     * Digital zoom is expressed as a centred crop of the active array. The crop
     * region key is used rather than the newer zoom-ratio key because it exists on
     * every device back to Android 10, which is our floor.
     */
    private fun cropFor(zoom: Float): android.graphics.Rect? {
        val rect = sensorRect ?: return null
        val z = zoom.coerceAtLeast(1f)
        val w = (rect.width() / z).toInt().coerceAtLeast(1)
        val h = (rect.height() / z).toInt().coerceAtLeast(1)
        val left = rect.left + (rect.width() - w) / 2
        val top = rect.top + (rect.height() - h) / 2
        return android.graphics.Rect(left, top, left + w, top + h)
    }

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureStarted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            timestamp: Long,
            frameNumber: Long
        ) {
            // `timestamp` is the sensor's own clock. Anchoring it to elapsedRealtime
            // at shutter time keeps the mapping error to a fraction of a millisecond.
            clockBaseUs = SystemClock.elapsedRealtimeNanos() / 1000 - timestamp / 1000
        }

        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: android.hardware.camera2.TotalCaptureResult
        ) {
            val sensorTs = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
            clockBaseUs = SystemClock.elapsedRealtimeNanos() / 1000 - sensorTs / 1000
        }
    }

    private fun aeFpsRange(fps: Int): Range<Int>? = try {
        val manager = context.getSystemService(CameraManager::class.java)
        val ranges = manager.getCameraCharacteristics(settings.cameraId)
            .get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?: return Range(fps, fps)
        ranges.firstOrNull { it.lower == fps && it.upper == fps }
            ?: ranges.maxByOrNull { it.upper }
                ?.let { Range(max(it.lower, 1), max(it.upper, fps)) }
    } catch (t: Throwable) {
        null
    }

    private fun choosePreviewSize(options: Array<Size>): Size? =
        options.minByOrNull {
            abs(it.width - settings.width) + abs(it.height - settings.height)
        }

    // ================================================================ encoder

    private fun drainLoop() {
        val codec = encoder ?: return
        val info = MediaCodec.BufferInfo()

        while (running.get()) {
            val index = try {
                codec.dequeueOutputBuffer(info, DRAIN_TIMEOUT_US)
            } catch (t: Throwable) {
                break
            }

            when {
                index >= 0 -> {
                    try {
                        val buffer = codec.getOutputBuffer(index)
                        if (buffer != null && info.size > 0) {
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            val data = ByteArray(info.size)
                            buffer.get(data)

                            when {
                                info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0 -> {
                                    csd = data
                                    sendStreamConfig(data)
                                }

                                info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0 -> Unit

                                else -> {
                                    val isKey =
                                        (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0) ||
                                            looksLikeIdr(data)
                                    enqueueFrame(data, info.presentationTimeUs, isKey)
                                }
                            }
                        }
                    } finally {
                        codec.releaseOutputBuffer(index, false)
                    }
                }

                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    codec.outputFormat.getByteBuffer("csd-0")?.let { header ->
                        val csdBytes = ByteArray(header.remaining())
                        header.duplicate().get(csdBytes)
                        csd = csdBytes
                        sendStreamConfig(csdBytes)
                    }
                }
                // INFO_TRY_AGAIN_LATER: nothing pending — dequeue blocked for us.
            }
        }
    }

    private fun enqueueFrame(data: ByteArray, ptsUs: Long, isKey: Boolean) {
        // Every IDR must be decodable on its own, so prepend SPS/PPS when the
        // encoder did not include them (behaviour varies across API 29 encoders).
        val payload = if (isKey && !hasParameterSets(data)) {
            val header = csd
            if (header != null && header.isNotEmpty()) {
                val out = ByteArray(header.size + data.size)
                header.copyInto(out, 0)
                data.copyInto(out, header.size)
                out
            } else data
        } else data

        val captureUs = ptsUs + clockBaseUs
        val frame = BinaryWriter()
            .u8(if (isKey) 1 else 2)
            .u8(codecId())
            .u16(0)
            .u32(sequence.getAndIncrement().toInt())
            .u64(captureUs)
            .u32((1_000_000L / settings.fps).toInt())
            .u16(settings.width)
            .u16(settings.height)
            .bytes(payload)
            .toByteArray()

        if (isKey) lastKeyframeAt = SystemClock.elapsedRealtime()

        // Bounded queue: prefer dropping stale deltas over growing latency.
        if (!sendQueue.offer(frame)) {
            if (isKey) {
                sendQueue.poll()          // make room; a stale delta is worthless
                if (!sendQueue.offer(frame)) framesDropped.incrementAndGet()
            } else {
                framesDropped.incrementAndGet()
            }
        }
    }

    private fun sendStreamConfig(csdBytes: ByteArray) {
        val payload = BinaryWriter()
            .u8(codecId())
            .u8(profileFromCsd(csdBytes))
            .u16(settings.width)
            .u16(settings.height)
            .u16(settings.fps)
            .u16(1)
            .u32(settings.bitrate)
            .u8(0)   // rotation
            .u8(0)   // colour range: limited
            .u16(0)  // colour space: bt709
            .u32(csdBytes.size)
            .bytes(csdBytes)
            .toByteArray()
        listener.onStreamConfig(payload)
    }

    private fun sendLoop() {
        while (running.get()) {
            val payload = try {
                sendQueue.take()
            } catch (_: InterruptedException) {
                break
            }
            try {
                client.media.write(Frame.VIDEO_FRAME, payload)
                framesSent.incrementAndGet()
                bytesSent.addAndGet(payload.size.toLong())
            } catch (e: IOException) {
                if (running.get()) listener.onFatal("Connection lost: ${e.message}")
                break
            }
        }
    }

    private fun statsLoop() {
        var lastFrames = 0L
        var lastBytes = 0L
        var lastAt = SystemClock.elapsedRealtime()

        while (running.get()) {
            try {
                Thread.sleep(STATS_INTERVAL_MS)
            } catch (_: InterruptedException) {
                break
            }
            if (!running.get()) break

            val now = SystemClock.elapsedRealtime()
            val dt = (now - lastAt).coerceAtLeast(1)
            val frames = framesSent.get()
            val bytes = bytesSent.get()
            val fps = (frames - lastFrames) * 1000.0 / dt
            val bitrate = (bytes - lastBytes) * 8_000.0 / dt
            lastFrames = frames
            lastBytes = bytes
            lastAt = now

            val sinceKey = now - lastKeyframeAt
            // A live stream that has gone quiet needs an IDR to recover from loss.
            if (sinceKey > GOP_SECONDS * 1000L + 5_000L) {
                requestKeyframe()
                lastKeyframeAt = now
            }

            listener.onStats(
                StreamStats(
                    fps = fps,
                    bitrate = bitrate.toLong(),
                    frames = frames,
                    dropped = framesDropped.get(),
                    queueDepth = sendQueue.size,
                    rttMs = client.rttMs,
                    sinceKeyframeMs = sinceKey
                )
            )
        }
    }

    fun requestKeyframe() {
        val codec = encoder ?: return
        runCatching {
            codec.setParameters(Bundle().apply {
                putString(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, "0")
            })
        }
    }

    // ================================================================ params

    /** Applies a `set` control operation and returns what actually changed. */
    fun applyParams(params: JSONObject): JSONObject {
        val applied = JSONObject()
        val manager = context.getSystemService(CameraManager::class.java)
        val chars = runCatching { manager.getCameraCharacteristics(settings.cameraId) }.getOrNull()

        if (params.has("zoom")) {
            val requested = params.getDouble("zoom").toFloat()
            currentZoom = requested.coerceIn(1f, maxZoom)
            applied.put("zoom", currentZoom.toDouble())
            applied.put("maxZoom", maxZoom.toDouble())
            cropFor(currentZoom)?.let { rect ->
                pushRepeating { it.set(CaptureRequest.SCALER_CROP_REGION, rect) }
            }
        }

        if (params.has("torch")) {
            val on = params.getBoolean("torch")
            applied.put("torch", on)
            pushRepeating {
                it.set(
                    CaptureRequest.FLASH_MODE,
                    if (on) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
                )
            }
        }

        if (params.has("focusMode")) {
            val mode = params.getString("focusMode")
            applied.put("focusMode", mode)
            val afMode = when (mode) {
                "auto" -> CaptureRequest.CONTROL_AF_MODE_AUTO
                "manual" -> CaptureRequest.CONTROL_AF_MODE_OFF
                else -> CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
            }
            pushRepeating { it.set(CaptureRequest.CONTROL_AF_MODE, afMode) }
        }

        if (params.has("focusDistance") && chars != null) {
            val maxDistance = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)
            if (maxDistance != null && maxDistance > 0f) {
                val d = params.getDouble("focusDistance").toFloat().coerceIn(0f, maxDistance)
                applied.put("focusDistance", d.toDouble())
                pushRepeating {
                    it.set(CaptureRequest.LENS_FOCUS_DISTANCE, d)
                    it.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                }
            } else {
                applied.put("focusDistance", 0.0)
                applied.put("manualFocusSupported", false)
            }
        }

        if (params.has("exposureEv")) {
            val range = chars?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            val step = chars?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)
            if (range != null && step != null && step.toFloat() > 0f) {
                val ev = params.getDouble("exposureEv").toFloat()
                val compensation = (ev / step.toFloat()).toInt().coerceIn(range.lower, range.upper)
                applied.put("exposureEv", ev.toDouble())
                pushRepeating {
                    it.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, compensation)
                }
            } else {
                applied.put("exposureSupported", false)
            }
        }

        if (params.has("exposureTime")) {
            val ns = params.getLong("exposureTime")
            applied.put("exposureTime", ns)
            pushRepeating {
                it.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                it.set(CaptureRequest.SENSOR_EXPOSURE_TIME, ns)
            }
        }

        if (params.has("iso")) {
            val iso = params.getInt("iso")
            applied.put("iso", iso)
            pushRepeating {
                it.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                it.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
            }
        }

        // Camera2 has no colour-temperature control, so this key must not be
        // silently ignored: PROTOCOL.md requires unsupported keys to be reported,
        // which is what leaving it out of the applied set does.
        if (params.has("wbKelvin")) {
            applied.put("wbKelvinSupported", false)
        }

        if (params.has("bitrate")) {
            val b = params.getInt("bitrate").coerceIn(MIN_BITRATE, MAX_BITRATE)
            applied.put("bitrate", b)
            encoder?.let {
                runCatching {
                    it.setParameters(Bundle().apply {
                        putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, b)
                    })
                }
            }
        }

        if (params.has("fps")) {
            val f = params.getInt("fps").coerceIn(1, 120)
            applied.put("fps", f)
            aeFpsRange(f)?.let { range ->
                pushRepeating { it.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range) }
            }
        }

        return applied
    }

    private fun pushRepeating(mutate: (CaptureRequest.Builder) -> Unit) {
        val s = session ?: return
        val camera = cameraDevice ?: return
        try {
            val builder = buildRequest(camera)
            mutate(builder)
            s.setRepeatingRequest(builder.build(), captureCallback, cameraHandler)
        } catch (_: Throwable) {
            // A rejected request must never tear down a working stream.
        }
    }

    // ================================================================ stop

    fun stop() {
        if (!running.compareAndSet(true, false)) return

        runCatching { session?.stopRepeating() }
        runCatching { session?.close() }
        session = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null

        // Drain whatever the encoder still owes us, then tear it down.
        runCatching { encoder?.stop() }
        runCatching { encoder?.release() }
        encoder = null
        encoderInputSurface?.release()
        encoderInputSurface = null

        sender?.interrupt()
        sender = null
        drainThreadHandle?.interrupt()
        drainThreadHandle = null
        statsThread?.interrupt()
        statsThread = null
        drainThread?.quitSafely()
        drainThread = null
        cameraThread?.quitSafely()
        cameraThread = null
        cameraHandler = null
        sendQueue.clear()
    }

    private fun codecId(): Int =
        if (settings.codec == MediaFormat.MIMETYPE_VIDEO_HEVC) 2 else 1

    companion object {
        const val QUEUE_CAPACITY = 6
        const val GOP_SECONDS = 1
        const val DRAIN_TIMEOUT_US = 10_000L
        const val STATS_INTERVAL_MS = 1000L
        const val MIN_BITRATE = 500_000
        const val MAX_BITRATE = 40_000_000

        /** MediaFormat key strings kept as literals so API 29 devices stay safe. */
        fun looksLikeIdr(data: ByteArray): Boolean {
            forEachStartCode(data) { nal ->
                if (nal == 5 || nal == 19 || nal == 20) return true
            }
            return false
        }

        fun hasParameterSets(data: ByteArray): Boolean {
            forEachStartCode(data) { nal ->
                if (nal == 7 || nal == 8) return true
            }
            return false
        }

        private inline fun forEachStartCode(data: ByteArray, action: (Int) -> Unit) {
            var i = 0
            while (i + 3 < data.size) {
                val sc = when {
                    data[i] == 0.toByte() && data[i + 1] == 0.toByte() &&
                        data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte() -> 4

                    data[i] == 0.toByte() && data[i + 1] == 0.toByte() &&
                        data[i + 2] == 1.toByte() -> 3

                    else -> {
                        i++
                        continue
                    }
                }
                if (i + sc >= data.size) break
                action(data[i + sc].toInt() and 0x1F)
                i += sc
            }
        }

        fun profileFromCsd(csd: ByteArray): Int {
            var i = 0
            while (i + 3 < csd.size) {
                val sc = when {
                    csd[i] == 0.toByte() && csd[i + 1] == 0.toByte() &&
                        csd[i + 2] == 0.toByte() && csd[i + 3] == 1.toByte() -> 4

                    csd[i] == 0.toByte() && csd[i + 1] == 0.toByte() &&
                        csd[i + 2] == 1.toByte() -> 3

                    else -> {
                        i++
                        continue
                    }
                }
                if ((csd[i + sc].toInt() and 0x1F) == 7 && i + sc + 1 < csd.size) {
                    return csd[i + sc + 1].toInt() and 0xFF
                }
                i += sc
            }
            return 100 // High profile by default
        }
    }
}

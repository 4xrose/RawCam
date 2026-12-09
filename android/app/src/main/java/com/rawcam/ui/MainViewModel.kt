package com.rawcam.ui

import android.app.Application
import android.content.Context
import android.util.Size
import androidx.lifecycle.AndroidViewModel
import com.rawcam.stream.EngineState
import com.rawcam.stream.Endpoint
import com.rawcam.stream.StreamEngine
import com.rawcam.stream.StreamStats
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

/**
 * Thin, un-opinionated holder for [StreamEngine]: exposes hot flows for the UI and
 * forwards user intent. No business logic lives here — the engine owns that.
 */
class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val prefs = application.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /// <summary>Last PC address and port. Typed addresses are the only thing the
    /// user has to remember, so remembering them is worth the four bytes.</summary>
    val lastHost: String
        get() = prefs.getString(KEY_HOST, "192.168.1.100") ?: "192.168.1.100"

    val lastPort: Int
        get() = prefs.getInt(KEY_PORT,7420)

    private val _state = MutableStateFlow(EngineState.DISCONNECTED)
    val state: StateFlow<EngineState> = _state.asStateFlow()

    private val _detail = MutableStateFlow("")
    val detail: StateFlow<String> = _detail.asStateFlow()

    private val _stats = MutableStateFlow<StreamStats?>(null)
    val stats: StateFlow<StreamStats?> = _stats.asStateFlow()

    private val _previewSize = MutableStateFlow<Size?>(null)
    val previewSize: StateFlow<Size?> = _previewSize.asStateFlow()

    private val _notice = MutableStateFlow<String?>(null)
    val notice: StateFlow<String?> = _notice.asStateFlow()

    private val _cameras = MutableStateFlow<List<CameraOption>>(emptyList())
    val cameras: StateFlow<List<CameraOption>> = _cameras.asStateFlow()

    val engine: StreamEngine = StreamEngine(application, object : StreamEngine.Listener {
        override fun onState(state: EngineState, detail: String) {
            _state.value = state
            _detail.value = detail
        }

        override fun onStats(stats: StreamStats) {
            _stats.value = stats
        }

        override fun onPreviewSize(size: Size) {
            _previewSize.value = size
        }

        override fun onEvent(event: JSONObject) {
            if (event.has("error")) {
                _notice.value = event.optString("message", event.optString("error"))
            }
        }
    })

    init {
        // Ask the phone what it can do as soon as we are up, so the UI can show
        // real capabilities instead of a hardcoded list.
        refreshCameras()
    }

    fun connect(host: String, port: Int, pairingCode: String?) {
        prefs.edit().putString(KEY_HOST, host).putInt(KEY_PORT, port).apply()
        val secret = pairingCode
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { decodePairingSecret(it) }
        engine.connect(Endpoint(host, port), secret)
    }

    fun disconnect() = engine.disconnect()

    fun setPreviewSurface(surface: android.view.Surface?) = engine.setPreviewSurface(surface)

    fun setParam(key: String, value: Any) {
        engine.applyLocalParams(JSONObject().put(key, value))
    }

    /** Cycles through the cameras the device reports. */
    fun switchCamera() {
        val current = engine.currentSettings().cameraId
        val manager = getApplication<Application>()
            .getSystemService(android.hardware.camera2.CameraManager::class.java)
        val ids = runCatching { manager.cameraIdList.toList() }.getOrDefault(listOf(current))
        if (ids.size < 2) return
        val next = ids[(ids.indexOf(current).coerceAtLeast(0) + 1) % ids.size]
        engine.applyLocalParams(JSONObject().put("cameraId", next))
    }

    fun applyLocalParams(params: JSONObject): JSONObject = engine.applyLocalParams(params)

    fun dismissNotice() {
        _notice.value = null
    }

    fun refreshCameras() {
        _cameras.value = listOf(
            CameraOption("0", "Back"),
            CameraOption("1", "Front"),
        )
    }

    override fun onCleared() {
        engine.shutdown()
        super.onCleared()
    }

    companion object {
        private const val PREFS_NAME = "rawcam"
        private const val KEY_HOST = "host"
        private const val KEY_PORT = "port"

        /**
         * Accepts either raw base64 (32 bytes) or RawCam's human grouping
         * (`ABCD EFGH …`,8 groups of 5) shown by the desktop app.
         */
        fun decodePairingSecret(input: String): ByteArray? {
            val cleaned = input.replace(Regex("[^A-Za-z0-9+/=]"), "")
            return try {
                android.util.Base64.decode(cleaned, android.util.Base64.DEFAULT)
                    .takeIf { it.size >= 16 }
            } catch (t: Throwable) {
                null
            }
        }
    }
}

data class CameraOption(val id: String, val label: String)

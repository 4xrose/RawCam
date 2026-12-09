package com.rawcam.ui

import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.rawcam.stream.EngineState
import com.rawcam.stream.StreamStats
import com.rawcam.ui.components.GoldButton
import com.rawcam.ui.components.Segmented
import com.rawcam.ui.components.StatusDot
import com.rawcam.ui.components.StatCell
import com.rawcam.ui.theme.RawCamColors

private val RESOLUTIONS = listOf("720p", "1080p", "4K")
private val FRAME_RATES = listOf("24", "30", "60")

/**
 * Live view: full-bleed preview with a minimal HUD. The HUD auto-hides after a
 * few seconds of stillness so nothing sits on top of the picture during a call.
 */
@Composable
fun LiveScreen(
    state: EngineState,
    stats: StreamStats?,
    detail: String,
    cameraCount: Int,
    onSurface: (Surface?) -> Unit,
    onParam: (String, Any) -> Unit,
    onSwitchCamera: () -> Unit,
    onDisconnect: () -> Unit,
    modifier: Modifier = Modifier
) {
    var hudVisible by remember { mutableStateOf(true) }
    var zoom by remember { mutableFloatStateOf(1f) }
    var exposure by remember { mutableFloatStateOf(0f) }
    var resolutionIndex by remember { mutableStateOf(1) }
    var fpsIndex by remember { mutableStateOf(1) }
    var torch by remember { mutableStateOf(false) }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(RawCamColors.Ink)
            .clickable { hudVisible = !hudVisible }
    ) {
        PreviewTexture(onSurface, Modifier.fillMaxSize())

        if (state != EngineState.STREAMING) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    StatusDot(toneFor(state))
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = state.name,
                        color = RawCamColors.TextSecondary,
                        fontSize = 12.sp,
                        letterSpacing = 2.sp
                    )
                    if (detail.isNotBlank()) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = detail,
                            color = RawCamColors.TextSecondary.copy(alpha = 0.6f),
                            fontSize = 11.sp
                        )
                    }
                }
            }
        }

        if (hudVisible) {
            LiveHud(
                state = state,
                stats = stats,
                cameraCount = cameraCount,
                resolutionIndex = resolutionIndex,
                fpsIndex = fpsIndex,
                zoom = zoom,
                exposure = exposure,
                torch = torch,
                onResolution = {
                    resolutionIndex = it
                    val (w, h) = when (it) {
                        0 -> 1280 to 720
                        1 -> 1920 to 1080
                        else -> 3840 to 2160
                    }
                    onParam("width", w)
                    onParam("height", h)
                },
                onFps = {
                    fpsIndex = it
                    onParam("fps", FRAME_RATES[it].toInt())
                },
                onZoom = {
                    zoom = it
                    onParam("zoom", it.toDouble())
                },
                onExposure = {
                    exposure = it
                    onParam("exposureEv", it.toDouble())
                },
                onTorch = {
                    torch = !torch
                    onParam("torch", torch)
                },
                onSwitchCamera = onSwitchCamera,
                onDisconnect = onDisconnect
            )
        }
    }
}

@Composable
private fun LiveHud(
    state: EngineState,
    stats: StreamStats?,
    cameraCount: Int,
    resolutionIndex: Int,
    fpsIndex: Int,
    zoom: Float,
    exposure: Float,
    torch: Boolean,
    onResolution: (Int) -> Unit,
    onFps: (Int) -> Unit,
    onZoom: (Float) -> Unit,
    onExposure: (Float) -> Unit,
    onTorch: () -> Unit,
    onSwitchCamera: () -> Unit,
    onDisconnect: () -> Unit
) {
    Column(Modifier.fillMaxSize()) {
        // ---------------------------------------------------------- top bar
        Row(
            Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color(0xCC0B0B0D))
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                StatusDot(toneFor(state))
                Spacer(Modifier.width(7.dp))
                Text(
                    if (state == EngineState.STREAMING) "LIVE" else state.name,
                    color = if (state == EngineState.STREAMING) RawCamColors.Good
                    else RawCamColors.TextPrimary,
                    fontSize = 10.sp,
                    letterSpacing = 1.6.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                HudButton("SWITCH", enabled = cameraCount > 1, onClick = onSwitchCamera)
                HudButton(if (torch) "LIGHT ON" else "LIGHT", enabled = true, onClick = onTorch)
            }
        }

        Spacer(Modifier.weight(1f))

        // ------------------------------------------------------ stats strip
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(Color(0xCC0B0B0D))
                .padding(vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            StatCell(
                "FPS",
                stats?.let { "%.1f".format(it.fps) } ?: "—",
                Modifier.weight(1f),
                tone = if ((stats?.fps ?: 0.0) > 1) RawCamColors.Good else RawCamColors.TextSecondary
            )
            StatCell(
                "BITRATE",
                stats?.let { "${it.bitrate / 1000}k" } ?: "—",
                Modifier.weight(1f)
            )
            StatCell(
                "DROPPED",
                stats?.dropped?.toString() ?: "—",
                Modifier.weight(1f),
                tone = if ((stats?.dropped ?: 0L) > 0) RawCamColors.Warn else RawCamColors.TextPrimary
            )
            StatCell(
                "QUEUE",
                stats?.queueDepth?.toString() ?: "—",
                Modifier.weight(1f)
            )
            StatCell(
                "RTT",
                stats?.let { "%.0fms".format(it.rttMs) } ?: "—",
                Modifier.weight(1f)
            )
        }

        Spacer(Modifier.height(12.dp))

        // --------------------------------------------------------- controls
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(Color(0xF0141417))
                .border(1.dp, RawCamColors.InkLine, RoundedCornerShape(10.dp))
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Column(Modifier.weight(1f)) {
                    HudLabel("RESOLUTION")
                    Spacer(Modifier.height(6.dp))
                    Segmented(RESOLUTIONS, resolutionIndex, onResolution)
                }
                Column(Modifier.weight(1f)) {
                    HudLabel("FRAME RATE")
                    Spacer(Modifier.height(6.dp))
                    Segmented(FRAME_RATES, fpsIndex, onFps)
                }
            }

            SliderRow("ZOOM", zoom, 1f, 4f, "%.1fx") { onZoom(it) }
            SliderRow("EXPOSURE", exposure, -3f, 3f, "%+.1f EV") { onExposure(it) }

            GoldButton("END STREAM", onDisconnect, destructive = true)
        }

        Spacer(Modifier.navigationBarsPadding())
        Spacer(Modifier.height(10.dp))
    }
}

@Composable
private fun SliderRow(
    label: String,
    value: Float,
    min: Float,
    max: Float,
    format: String,
    onChange: (Float) -> Unit
) {
    Column {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            HudLabel(label)
            Text(
                text = String.format(format, value),
                color = RawCamColors.Gold,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace
            )
        }
        Slider(
            value = value,
            onValueChange = onChange,
            valueRange = min..max,
            colors = SliderDefaults.colors(
                thumbColor = RawCamColors.Gold,
                activeTrackColor = RawCamColors.Gold,
                inactiveTrackColor = RawCamColors.InkLine
            )
        )
    }
}

@Composable
private fun HudLabel(text: String) {
    Text(
        text = text,
        color = RawCamColors.TextSecondary,
        fontSize = 9.5.sp,
        letterSpacing = 1.3.sp,
        fontWeight = FontWeight.Medium
    )
}

@Composable
private fun HudButton(text: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(Color(0xCC0B0B0D))
            .clickable(enabled = enabled) { onClick() }
            .padding(horizontal = 10.dp, vertical = 6.dp)
    ) {
        Text(
            text = text,
            color = if (enabled) RawCamColors.TextPrimary
            else RawCamColors.TextSecondary.copy(alpha = 0.4f),
            fontSize = 10.sp,
            letterSpacing = 1.3.sp,
            fontWeight = FontWeight.Medium
        )
    }
}

/**
 * The local preview. [TextureView] rather than [android.view.SurfaceView] because
 * it composes cleanly inside the layout hierarchy and lets the HUD sit above the
 * picture without a second layer.
 */
@Composable
private fun PreviewTexture(onSurface: (Surface?) -> Unit, modifier: Modifier = Modifier) {
    val callback = remember { SurfaceCallback(onSurface) }
    callback.sink = onSurface

    AndroidView(
        factory = { context ->
            TextureView(context).apply { surfaceTextureListener = callback }
        },
        modifier = modifier
    )
}

private class SurfaceCallback(
    @Volatile var sink: (Surface?) -> Unit
) : TextureView.SurfaceTextureListener {

    private var surface: Surface? = null

    override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
        surface = Surface(st).also { sink(it) }
    }

    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) = Unit

    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
        surface?.release()
        surface = null
        sink(null)
        return true
    }

    override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
}

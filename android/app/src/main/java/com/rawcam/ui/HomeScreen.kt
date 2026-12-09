package com.rawcam.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rawcam.stream.EngineState
import com.rawcam.ui.components.Body
import com.rawcam.ui.components.GoldButton
import com.rawcam.ui.components.KeyValueRow
import com.rawcam.ui.components.Panel
import com.rawcam.ui.components.SectionLabel
import com.rawcam.ui.components.Segmented
import com.rawcam.ui.components.StatusDot
import com.rawcam.ui.theme.RawCamColors

private val TRANSPORTS = listOf("USB", "Wi-Fi")

/**
 * Default RawCam port. Deliberately not 5555 — that is adbd's own listener on
 * devices exposing TCP debugging, and it collides with `adb reverse`.
 */
const val DefaultPort = "7420"

/**
 * The connection screen. One decision (how is the phone attached), one action
 * (connect) — everything else sits behind the details link.
 */
@Composable
fun HomeScreen(
    state: EngineState,
    detail: String,
    initialHost: String,
    initialPort: Int,
    cameraGranted: Boolean,
    onConnect: (host: String, port: Int, pairing: String?) -> Unit,
    onDisconnect: () -> Unit,
    onRequestCameraPermission: () -> Unit,
    modifier: Modifier = Modifier
) {
    var transport by remember { mutableIntStateOf(0) }
    var host by remember { mutableStateOf(initialHost) }
    var port by remember { mutableStateOf(initialPort.toString()) }
    var pairing by remember { mutableStateOf("") }
    var pairingVisible by remember { mutableStateOf(false) }
    var showDetails by remember { mutableStateOf(false) }

    val busy = state == EngineState.CONNECTING || state == EngineState.CONNECTED ||
        state == EngineState.STREAMING

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .statusBarsPadding()
            .padding(horizontal = 22.dp, vertical = 26.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        BrandHeader(state)

        Panel {
            SectionLabel("Transport")
            Spacer(Modifier.height(12.dp))
            Segmented(TRANSPORTS, transport, onSelect = { transport = it })
            Spacer(Modifier.height(14.dp))
            if (transport == 0) {
                Body(
                    "Plug the phone in and enable USB debugging. RawCam finds the " +
                        "wired link automatically — no address, no configuration."
                )
            } else {
                Body("Enter the address shown in the RawCam desktop app.")
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Field(
                        value = host,
                        onValueChange = { host = it },
                        label = "HOST",
                        modifier = Modifier.weight(2f),
                        keyboard = KeyboardType.Uri
                    )
                    Field(
                        value = port,
                        onValueChange = { port = it },
                        label = "PORT",
                        modifier = Modifier.weight(1f),
                        keyboard = KeyboardType.Number
                    )
                }
            }
        }

        Panel {
            SectionLabel("Pairing")
            Spacer(Modifier.height(12.dp))
            if (!pairingVisible) {
                Body("Not required for a trusted computer. Leave empty to connect openly.")
                Spacer(Modifier.height(10.dp))
                TextLink("ENTER PAIRING CODE") { pairingVisible = true }
            } else {
                Field(
                    value = pairing,
                    onValueChange = { pairing = it },
                    label = "PAIRING CODE",
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                Body(
                    "Shown as a QR code on the desktop app. RawCam never stores it.",
                    fontSize = 12.sp
                )
            }
        }

        if (!cameraGranted) {
            Panel {
                SectionLabel("Camera access")
                Spacer(Modifier.height(10.dp))
                Body("RawCam needs the camera to stream. The microphone is requested separately.")
                Spacer(Modifier.height(14.dp))
                GoldButton("ALLOW CAMERA", onRequestCameraPermission)
            }
        }

        if (busy) {
            Panel {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        StatusDot(toneFor(state))
                        Spacer(Modifier.width(9.dp))
                        Text(
                            text = state.name,
                            color = RawCamColors.TextPrimary,
                            fontWeight = FontWeight.Medium
                        )
                    }
                    Text(
                        text = detail,
                        color = RawCamColors.TextSecondary,
                        fontSize = 12.sp
                    )
                }
                Spacer(Modifier.height(14.dp))
                GoldButton("DISCONNECT", onDisconnect, destructive = true)
            }
        } else {
            GoldButton(
                text = "CONNECT",
                enabled = cameraGranted,
                onClick = {
                    val target = if (transport == 0) "127.0.0.1" else host.trim()
                    val code = pairing.trim().takeIf { it.isNotBlank() }
                    onConnect(target, port.toIntOrNull() ?: 5555, code)
                }
            )
        }

        TextLink(if (showDetails) "HIDE DETAILS" else "CONNECTION DETAILS") {
            showDetails = !showDetails
        }

        if (showDetails) {
            Panel {
                KeyValueRow("Protocol", "RawCam v1")
                Spacer(Modifier.height(8.dp))
                KeyValueRow("Encryption", "TLS 1.3 + session binding")
                Spacer(Modifier.height(8.dp))
                KeyValueRow("Transports", "USB · LAN · Internet")
                Spacer(Modifier.height(8.dp))
                KeyValueRow("Minimum Android", "10 (API 29)")
            }
        }

        Spacer(Modifier.height(4.dp))
        Text(
            text = "RAWCAM · CAMERA ENGINE",
            color = RawCamColors.TextSecondary.copy(alpha = 0.4f),
            fontSize = 10.sp,
            letterSpacing = 1.6.sp
        )
    }
}

@Composable
private fun BrandHeader(state: EngineState) {
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .width(26.dp)
                    .height(2.dp)
                    .background(RawCamColors.Gold)
            )
            Spacer(Modifier.width(10.dp))
            Text(
                text = "RAWCAM",
                color = RawCamColors.TextPrimary,
                fontSize = 24.sp,
                letterSpacing = 6.sp,
                fontWeight = FontWeight.Light
            )
        }
        Spacer(Modifier.height(10.dp))
        Text(
            text = when (state) {
                EngineState.DISCONNECTED, EngineState.FAILED -> "Ready to pair"
                EngineState.CONNECTING -> "Negotiating"
                EngineState.CONNECTED -> "Connected"
                EngineState.STREAMING -> "Live"
            },
            color = RawCamColors.Gold,
            fontSize = 13.sp,
            letterSpacing = 2.sp,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
private fun Field(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    keyboard: KeyboardType = KeyboardType.Text
) {
    TextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label, fontSize = 10.sp, letterSpacing = 1.4.sp) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard),
        colors = TextFieldDefaults.colors(
            focusedContainerColor = RawCamColors.Ink,
            unfocusedContainerColor = RawCamColors.Ink,
            focusedIndicatorColor = RawCamColors.Gold,
            unfocusedIndicatorColor = RawCamColors.InkLine,
            focusedLabelColor = RawCamColors.Gold,
            unfocusedLabelColor = RawCamColors.TextSecondary,
            cursorColor = RawCamColors.Gold,
            focusedTextColor = RawCamColors.TextPrimary,
            unfocusedTextColor = RawCamColors.TextPrimary
        ),
        modifier = modifier
            .height(58.dp)
            .clip(RoundedCornerShape(8.dp))
    )
}

@Composable
private fun TextLink(text: String, onClick: () -> Unit) {
    Box(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .clickable { onClick() }
            .padding(vertical = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            color = RawCamColors.TextSecondary.copy(alpha = 0.75f),
            fontSize = 11.sp,
            letterSpacing = 1.4.sp
        )
    }
}

internal fun toneFor(state: EngineState): Color = when (state) {
    EngineState.STREAMING -> RawCamColors.Good
    EngineState.CONNECTED -> RawCamColors.Gold
    EngineState.CONNECTING -> RawCamColors.Warn
    EngineState.FAILED -> RawCamColors.Bad
    EngineState.DISCONNECTED -> RawCamColors.TextSecondary
}

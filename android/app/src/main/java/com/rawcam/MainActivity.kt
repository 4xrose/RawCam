package com.rawcam

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import com.rawcam.stream.EngineState
import com.rawcam.ui.HomeScreen
import com.rawcam.ui.LiveScreen
import com.rawcam.ui.MainViewModel
import com.rawcam.ui.theme.RawCamColors
import com.rawcam.ui.theme.RawCamTheme

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()

    private var cameraGranted by mutableStateOf(false)

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        cameraGranted = results[Manifest.permission.CAMERA] == true
        viewModel.refreshCameras()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        cameraGranted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED

        setContent {
            RawCamTheme {
                AppRoot(
                    viewModel = viewModel,
                    cameraGranted = cameraGranted,
                    onRequestPermissions = ::requestPermissions
                )
            }
        }
    }

    private fun requestPermissions() {
        permissionLauncher.launch(
            arrayOf(
                Manifest.permission.CAMERA,
                Manifest.permission.RECORD_AUDIO,
                Manifest.permission.POST_NOTIFICATIONS
            )
        )
    }

    override fun onStart() {
        super.onStart()
        cameraGranted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
    }
}

@Composable
private fun AppRoot(
    viewModel: MainViewModel,
    cameraGranted: Boolean,
    onRequestPermissions: () -> Unit
) {
    val state by viewModel.state.collectAsState()
    val detail by viewModel.detail.collectAsState()
    val stats by viewModel.stats.collectAsState()
    val cameras by viewModel.cameras.collectAsState()

    Box(
        Modifier
            .fillMaxSize()
            .background(RawCamColors.Ink)
    ) {
        val live = state == EngineState.CONNECTING || state == EngineState.CONNECTED ||
            state == EngineState.STREAMING

        if (live) {
            LiveScreen(
                state = state,
                stats = stats,
                detail = detail,
                cameraCount = cameras.size,
                onSurface = viewModel::setPreviewSurface,
                onParam = viewModel::setParam,
                onSwitchCamera = { viewModel.switchCamera() },
                onDisconnect = viewModel::disconnect
            )
        } else {
            HomeScreen(
                state = state,
                detail = detail,
                initialHost = viewModel.lastHost,
                initialPort = viewModel.lastPort,
                cameraGranted = cameraGranted,
                onConnect = viewModel::connect,
                onDisconnect = viewModel::disconnect,
                onRequestCameraPermission = onRequestPermissions
            )
        }
    }
}

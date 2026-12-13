package dev.camx.remote.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.camx.remote.app.ui.CamxTheme
import dev.camx.remote.app.ui.DiscoverScreen
import dev.camx.remote.app.ui.RemoteScreen
import dev.camx.remote.app.ui.TokenDialog
import dev.camx.remote.session.SessionState

class MainActivity : ComponentActivity() {
    private val viewModel: CamxViewModel by viewModels {
        CamxViewModel.factory(applicationContext)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            CamxTheme {
                CamxApp(viewModel)
            }
        }
    }
}

@Composable
internal fun CamxApp(viewModel: CamxViewModel) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val lifecycleOwner = LocalLifecycleOwner.current

    LaunchedEffect(viewModel, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            viewModel.effects.collect { effect ->
                when (effect) {
                    is CamxUiEffect.ShowMessage -> snackbarHostState.showSnackbar(effect.text)
                }
            }
        }
    }

    AnimatedContent(
        targetState = uiState.activeDevice,
        transitionSpec = { fadeIn() togetherWith fadeOut() },
        contentKey = { it?.key },
        label = "screen",
    ) { activeDevice ->
        if (activeDevice == null) {
            DiscoverScreen(
                devices = uiState.devices,
                discoveryError = uiState.discoveryError,
                now = viewModel::now,
                snackbarHostState = snackbarHostState,
                onStartDiscovery = viewModel::startDiscovery,
                onStopDiscovery = viewModel::stopDiscovery,
                onConnect = viewModel::connect,
                onForget = viewModel::forget,
                onAddManual = viewModel::addManual,
            )
        } else {
            RemoteScreen(
                activeDevice = activeDevice,
                sessionState = uiState.sessionState ?: SessionState(),
                snackbarHostState = snackbarHostState,
                onDisconnect = viewModel::disconnect,
                onRequestToken = { viewModel.requestToken(activeDevice) },
                onSend = viewModel::send,
                onStop = viewModel::stop,
                onJog = viewModel::jog,
                onNudge = viewModel::nudge,
            )
        }
    }

    BackHandler(enabled = uiState.activeDevice != null) {
        viewModel.disconnect()
    }

    uiState.tokenRequest?.let { device ->
        TokenDialog(
            device = device,
            onDismiss = viewModel::dismissToken,
            onSubmit = { viewModel.submitToken(device, it) },
        )
    }
}

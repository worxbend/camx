package dev.camx.remote.app

import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.camx.remote.app.ui.CamxTheme
import dev.camx.remote.app.ui.DiscoverAction
import dev.camx.remote.app.ui.DiscoverScreen
import dev.camx.remote.app.ui.RemoteAction
import dev.camx.remote.app.ui.RemoteRouteState
import dev.camx.remote.app.ui.RemoteScreen
import dev.camx.remote.app.ui.TokenDialog
import dev.camx.remote.discovery.FoundDevice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private val viewModel: CamxViewModel by viewModels {
        camxViewModelFactory(applicationContext)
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
    val currentActiveDevice by viewModel.activeDevice.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val lifecycleOwner = LocalLifecycleOwner.current

    // Composed before the routes so its ON_START check runs before DiscoverScreen starts discovery.
    if (isLocalNetworkPermissionRequired(Build.VERSION.SDK_INT)) {
        LocalNetworkAccessEffect(onAccessChanged = viewModel::onLocalNetworkAccessChanged)
    }

    LaunchedEffect(viewModel, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            // Immediate dispatch prevents dropping a buffered Channel notice right at ON_STOP.
            withContext(Dispatchers.Main.immediate) {
                var snackbarJob: Job? = null
                viewModel.effects.collect { effect ->
                    when (effect) {
                        is CamxUiEffect.ShowMessage -> {
                            snackbarJob?.cancel()
                            snackbarHostState.currentSnackbarData?.dismiss()
                            snackbarJob = launch {
                                snackbarHostState.showSnackbar(effect.text)
                            }
                        }
                    }
                }
            }
        }
    }

    AnimatedContent(
        targetState = currentActiveDevice,
        transitionSpec = { fadeIn() togetherWith fadeOut() },
        contentKey = { it?.key },
        label = "screen",
    ) { targetDevice ->
        if (targetDevice == null) {
            DiscoverRoute(
                isActive = currentActiveDevice == null,
                viewModel = viewModel,
                snackbarHostState = snackbarHostState,
            )
        } else {
            RemoteRoute(
                targetDevice = targetDevice,
                isActive = currentActiveDevice?.key == targetDevice.key,
                viewModel = viewModel,
                snackbarHostState = snackbarHostState,
            )
        }
    }

    BackHandler(enabled = currentActiveDevice != null) {
        viewModel.onRemoteAction(RemoteAction.Disconnect)
    }

    TokenPromptHost(viewModel = viewModel)
}

@Composable
private fun DiscoverRoute(
    isActive: Boolean,
    viewModel: CamxViewModel,
    snackbarHostState: SnackbarHostState,
) {
    val discoverUiState by viewModel.discoverUiState.collectAsStateWithLifecycle()
    DiscoverScreen(
        uiState = discoverUiState,
        snackbarHostState = snackbarHostState.takeIf { isActive },
        onAction = { action ->
            when (action) {
                DiscoverAction.StartDiscovery,
                DiscoverAction.StopDiscovery,
                -> viewModel.onDiscoverAction(action)
                is DiscoverAction.Connect,
                is DiscoverAction.Forget,
                is DiscoverAction.AddManual,
                -> if (isActive) viewModel.onDiscoverAction(action)
            }
        },
        isActive = isActive,
    )
}

@Composable
private fun RemoteRoute(
    targetDevice: FoundDevice,
    isActive: Boolean,
    viewModel: CamxViewModel,
    snackbarHostState: SnackbarHostState,
) {
    val liveRouteState by viewModel.remoteRouteState.collectAsStateWithLifecycle()
    val retainedState = remember(targetDevice.key) { RouteStateHolder() }
    val matchingState = liveRouteState?.takeIf { it.device.key == targetDevice.key }
    SideEffect {
        if (matchingState != null) {
            retainedState.value = matchingState
        }
    }
    val routeState = matchingState ?: retainedState.value ?: return

    RemoteScreen(
        routeState = routeState,
        snackbarHostState = snackbarHostState.takeIf { isActive },
        onAction = { action -> if (isActive) viewModel.onRemoteAction(action) },
        isActive = isActive,
    )
}

/**
 * Reports ACCESS_LOCAL_NETWORK on every start (it may be granted from Settings meanwhile) and asks for
 * it once per launch; the system stops showing the prompt after repeated denials.
 */
@Composable
private fun LocalNetworkAccessEffect(onAccessChanged: (Boolean) -> Unit) {
    val context = LocalContext.current
    val latestOnAccessChanged by rememberUpdatedState(onAccessChanged)
    var requested by rememberSaveable { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        latestOnAccessChanged(granted)
    }
    LifecycleStartEffect(context) {
        val granted = context.hasLocalNetworkAccess()
        latestOnAccessChanged(granted)
        if (!granted && !requested) {
            requested = true
            launcher.launch(ACCESS_LOCAL_NETWORK_PERMISSION)
        }
        onStopOrDispose {}
    }
}

@Composable
private fun TokenPromptHost(viewModel: CamxViewModel) {
    val tokenRequest by viewModel.tokenRequest.collectAsStateWithLifecycle()
    tokenRequest?.let { device ->
        TokenDialog(
            device = device,
            onDismiss = viewModel::dismissToken,
            onSubmit = { viewModel.submitToken(device, it) },
        )
    }
}

private class RouteStateHolder(var value: RemoteRouteState? = null)

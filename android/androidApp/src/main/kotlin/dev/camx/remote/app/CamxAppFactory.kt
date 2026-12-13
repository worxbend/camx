package dev.camx.remote.app

import android.content.Context
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import dev.camx.remote.beaconDatagrams
import dev.camx.remote.camxHttpClient
import dev.camx.remote.client.CamxClient
import kotlin.time.TimeSource

internal fun camxViewModelFactory(context: Context): ViewModelProvider.Factory {
    val appContext = context.applicationContext ?: context
    return object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(CamxViewModel::class.java)) {
                "Unsupported ViewModel class: ${modelClass.name}"
            }
            val origin = TimeSource.Monotonic.markNow()
            val http = camxHttpClient()
            return CamxViewModel(
                tokenRepository = TokenStore(appContext),
                savedCameras = SavedCameras(appContext),
                beaconFlowProvider = { beaconDatagrams(appContext) },
                transportFactory = { device, token -> CamxClient(http, device.baseUrl, token) },
                clock = { origin.elapsedNow().inWholeMilliseconds },
                processLifecycle = ProcessLifecycleOwner.get().lifecycle,
                onClose = http::close,
            ) as T
        }
    }
}

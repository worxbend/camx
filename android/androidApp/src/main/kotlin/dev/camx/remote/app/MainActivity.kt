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
import dev.camx.remote.app.ui.CamxTheme
import dev.camx.remote.app.ui.DiscoverScreen
import dev.camx.remote.app.ui.RemoteScreen
import dev.camx.remote.app.ui.TokenDialog

class MainActivity : ComponentActivity() {
    private val viewModel: CamxViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            CamxTheme {
                val connection = viewModel.connection
                AnimatedContent(connection, transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "screen") {
                    if (it == null) DiscoverScreen(viewModel) else RemoteScreen(viewModel, it)
                }
                if (connection != null) BackHandler { viewModel.disconnect() }
                viewModel.tokenRequest?.let { device ->
                    TokenDialog(device, onDismiss = viewModel::dismissToken, onSubmit = { viewModel.submitToken(device, it) })
                }
            }
        }
    }
}

package dev.camx.remote.app

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dev.camx.remote.discovery.parseManualAddress
import kotlinx.coroutines.flow.first

private val Context.cameras by preferencesDataStore(name = "camx_cameras")

/** Cameras added by IP, as "host:port", so they are listed again at the next launch. */
class SavedCameras(private val context: Context) {
    suspend fun all(): List<Pair<String, Int>> =
        context.cameras.data.first()[MANUAL].orEmpty().mapNotNull(::parseManualAddress)

    suspend fun add(host: String, port: Int) {
        context.cameras.edit { it[MANUAL] = it[MANUAL].orEmpty() + "$host:$port" }
    }

    suspend fun remove(host: String, port: Int) {
        context.cameras.edit { it[MANUAL] = it[MANUAL].orEmpty() - "$host:$port" }
    }

    private companion object {
        val MANUAL = stringSetPreferencesKey("manual")
    }
}

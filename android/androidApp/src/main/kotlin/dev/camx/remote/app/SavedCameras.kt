package dev.camx.remote.app

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dev.camx.remote.discovery.parseManualAddress
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.cameras by preferencesDataStore(
    name = "camx_cameras",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

internal interface SavedCameraRepository {
    val addresses: Flow<List<Pair<String, Int>>>
    suspend fun add(host: String, port: Int)
    suspend fun remove(host: String, port: Int)
}

/** Cameras added by IP, as "host:port", so they are listed again at the next launch. */
internal class SavedCameras internal constructor(
    private val store: DataStore<Preferences>,
) : SavedCameraRepository {
    constructor(context: Context) : this((context.applicationContext ?: context).cameras)

    override val addresses: Flow<List<Pair<String, Int>>> = store.data.map { prefs ->
        prefs[MANUAL]
            .orEmpty()
            .mapNotNull(::parseManualAddress)
            .distinct()
            .sortedWith(compareBy<Pair<String, Int>>({ it.first }, { it.second }))
    }

    override suspend fun add(host: String, port: Int) {
        require(parseManualAddress("$host:$port") == (host to port)) {
            "Invalid camera address"
        }
        store.edit { prefs ->
            prefs[MANUAL] = prefs[MANUAL].orEmpty() + "$host:$port"
        }
    }

    override suspend fun remove(host: String, port: Int) {
        val target = host to port
        val exact = "$host:$port"
        store.edit { prefs ->
            val existing = prefs[MANUAL] ?: return@edit
            prefs[MANUAL] = existing.filterNotTo(LinkedHashSet()) { entry ->
                entry == exact || parseManualAddress(entry) == target
            }
        }
    }

    private companion object {
        val MANUAL = stringSetPreferencesKey("manual")
    }
}

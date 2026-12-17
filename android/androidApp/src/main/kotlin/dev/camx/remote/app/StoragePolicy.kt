package dev.camx.remote.app

import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences

/**
 * Corruption policy for every app DataStore (API tokens, saved cameras): a corrupt file is replaced by an empty
 * one. Without it every read and edit throws CorruptionException until the user clears app data, so tokens
 * could never be saved again. Storage tests build their stores with this same handler.
 */
internal val resetOnCorruption: ReplaceFileCorruptionHandler<Preferences> =
    ReplaceFileCorruptionHandler { emptyPreferences() }

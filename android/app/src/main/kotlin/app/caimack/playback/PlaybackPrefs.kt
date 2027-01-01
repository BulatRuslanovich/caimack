// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.playback

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

class PlaybackPrefs(private val context: Context) {
    private val preferences = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    private val smart = MutableStateFlow(preferences.getBoolean(SMART_TRANSITIONS, true))

    val smartTransitions: StateFlow<Boolean> = smart

    fun setSmartTransitions(enabled: Boolean) {
        preferences.edit { putBoolean(SMART_TRANSITIONS, enabled) }
        smart.value = enabled
    }

    private val normalize = MutableStateFlow(preferences.getBoolean(NORMALIZE_VOLUME, false))

    val normalizeVolume: StateFlow<Boolean> = normalize

    fun setNormalizeVolume(enabled: Boolean) {
        preferences.edit { putBoolean(NORMALIZE_VOLUME, enabled) }
        normalize.value = enabled
    }

    private val autoDownload = MutableStateFlow(preferences.getBoolean(AUTO_DOWNLOAD, false))

    val autoDownloads: StateFlow<Boolean> = autoDownload

    private val limit = MutableStateFlow(favoriteLimit(preferences.getInt("favorite_limit", 100)))
    val favoritesLimit: StateFlow<Int> = limit

    fun setFavoritesLimit(value: Int) {
        val next = favoriteLimit(value)
        preferences.edit { putInt("favorite_limit", next) }
        limit.value = next
    }

    fun setAutoDownloads(enabled: Boolean) {
        preferences.edit { putBoolean(AUTO_DOWNLOAD, enabled) }
        autoDownload.value = enabled
        Background.schedule(context)
    }

    private companion object {
        const val FILE = "playback"
        const val SMART_TRANSITIONS = "smart_transitions"
        const val NORMALIZE_VOLUME = "normalize_volume"
        const val AUTO_DOWNLOAD = "auto_download"
    }
}

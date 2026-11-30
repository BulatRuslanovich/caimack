// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.playback

import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import app.caimack.api.RadioBatch
import app.caimack.api.RadioEntry
import kotlinx.serialization.json.Json

private const val RADIO_ENTRY = "app.caimack.radio.entry"
private val radioJson = Json { ignoreUnknownKeys = true }

internal fun radioSource(mode: String): String = if (mode == "personal") "radio" else "radio:$mode"

internal fun MediaItem.radioEntry(): RadioEntry? {
    val encoded = mediaMetadata.extras?.getString(RADIO_ENTRY) ?: return null
    return runCatching { radioJson.decodeFromString<RadioEntry>(encoded) }.getOrNull()?.takeIf { it.trackId == mediaId }
}

internal fun MediaItem.withRadioEntry(entry: RadioEntry?): MediaItem {
    if (entry?.trackId != mediaId) return this
    val extras = Bundle(mediaMetadata.extras ?: Bundle.EMPTY)
    extras.putString(RADIO_ENTRY, radioJson.encodeToString(RadioEntry.serializer(), entry))
    return buildUpon().setMediaMetadata(mediaMetadata.buildUpon().setExtras(extras).build()).build()
}

internal fun RadioBatch.radioEntries(): Map<String, RadioEntry> {
    val radioMode = mode ?: return emptyMap()
    return tracks.mapNotNull { item ->
        item.signals?.impressionId?.let { id ->
            item.track.id to RadioEntry(item.track.id, id, radioMode, sessionId = sessionId)
        }
    }.toMap()
}

internal fun Player.radioEntries(signals: Signals): Map<String, RadioEntry> = buildMap {
    for (index in 0 until mediaItemCount) {
        val entry = getMediaItemAt(index).radioEntry() ?: continue
        put(index.toString(), signals.tracker.snapshot(entry).copy(accepted = signals.accepted(entry)))
    }
}

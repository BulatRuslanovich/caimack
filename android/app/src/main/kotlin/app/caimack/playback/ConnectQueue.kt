// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.playback

import app.caimack.api.ConnectCommand
import app.caimack.api.ConnectState

internal const val CONNECT_QUEUE_LIMIT = 10_000

internal fun ConnectState.handoff(position: Double) = takeIf { trackIds.isNotEmpty() }?.let {
    ConnectCommand.Play(
        trackIds, index, position, isPlaying, shuffle, repeat,
        order = order, radio = radio, collection = collection,
    )
}

/** Remap by occurrence, not by ID. A repeated song may have different radio entries. */
internal fun ConnectCommand.Play.availableQueue(available: (String) -> Boolean): ConnectCommand.Play? {
    val saved = trackIds.indices.filter { available(trackIds[it]) }
    val localIndex = saved.indexOf(index)
    if (localIndex < 0) return null
    val positions = saved.withIndex().associate { (new, old) -> old to new }
    val entries = radio?.entries?.mapNotNull { (position, entry) ->
        positions[position.toIntOrNull()]?.let { it.toString() to entry }
    }?.toMap().orEmpty()
    return copy(trackIds = saved.map { trackIds[it] }, index = localIndex,
        order = order?.mapNotNull(positions::get), radio = radio?.copy(entries = entries))
}

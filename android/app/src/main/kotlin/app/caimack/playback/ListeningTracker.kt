// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.playback

import app.caimack.api.RadioEntry
import java.util.UUID

data class ListeningEvent(
    val type: String,
    val trackId: String,
    val durationSeconds: Int,
    val positionSeconds: Int? = null,
    val listenedSeconds: Int? = null,
    val source: String? = null,
    val impressionId: String? = null,
    val attemptId: String? = null,
    val eventId: String? = null,
    val endReason: String? = null,
    val segmentId: String? = null,
    val segmentListenedMs: Int? = null,
)

class ListeningTracker(
    private val nanoTime: () -> Long = System::nanoTime,
    private val sourceOf: (String) -> String? = PlaySources::of,
    private val record: (ListeningEvent) -> Unit,
) {
    private var trackId = ""
    private var source: String? = null
    private var duration = 0
    private var listened = 0.0
    val listenedSeconds: Int get() = listened.toInt()
    private var sampledAt = nanoTime()
    private var position = 0.0
    private var heartbeatAt = 0.0
    private val heard = mutableSetOf<String>()
    private val finishedImpressions = mutableSetOf<String>()
    private var entry: RadioEntry? = null
    private var segmentId: String? = null
    private var segmentSeconds = 0.0

    fun begin(id: String, durationSeconds: Int, attribution: RadioEntry? = null) {
        entry = attribution?.takeUnless { it.finished || it.impressionId in finishedImpressions }?.let {
            if (it.attemptId != null) it else it.copy(attemptId = UUID.randomUUID().toString())
        }
        trackId = id
        duration = durationSeconds
        listened = entry?.listenedSeconds ?: 0.0
        segmentId = entry?.let { UUID.randomUUID().toString() }
        segmentSeconds = 0.0
        reposition(0.0)
        heartbeatAt = listened
        source = attribution?.let { if (it.mode == "personal") "radio" else "radio:${it.mode}" } ?: sourceOf(id)

        record(ListeningEvent("trackStarted", id, durationSeconds, source = source,
            impressionId = entry?.impressionId, attemptId = entry?.attemptId, eventId = entry?.attemptId))
        // A song returned by radio must not manufacture its own positive feedback.
        if (heard.size >= 2048) heard.remove(heard.first())
        if (!heard.add(id) && source?.startsWith("radio") != true) {
            record(ListeningEvent("trackReplayed", id, durationSeconds, source = source))
        }
    }

    fun accumulate(seconds: Double) {
        if (trackId.isEmpty()) return

        val delta = seconds - position
        val now = nanoTime()
        val elapsed = (now - sampledAt).coerceAtLeast(0) / 1_000_000_000.0
        sampledAt = now
        // Discontinuities reset the baseline. Allow normal position sampling jitter.
        if (delta > 0 && delta <= maxOf(1.5, elapsed + 0.5)) {
            listened += delta
            segmentSeconds += delta
        }
        position = seconds

        if (listened - heartbeatAt >= HEARTBEAT_INTERVAL_SECONDS) {
            heartbeatAt = listened
            progress("trackPlayed")
        }
    }

    fun reposition(seconds: Double) {
        sampledAt = nanoTime()
        position = seconds
    }

    fun finish(type: String) {
        if (trackId.isEmpty()) return
        when (type) {
            COMPLETED -> progress(type, "completed")
            SKIPPED -> progress(type, "skip")
            else -> progress("trackPlayed", "interrupted")
        }
        entry?.impressionId?.let(finishedImpressions::add)
        entry = null
        trackId = ""
    }

    fun snapshot(metadata: RadioEntry): RadioEntry {
        val active = entry?.takeIf { it.impressionId == metadata.impressionId }
        if (active != null) return active.copy(listenedSeconds = listened)
        return metadata.copy(finished = metadata.finished || metadata.impressionId in finishedImpressions)
    }

    internal fun retainImpressions(active: Set<String>) { finishedImpressions.retainAll(active) }

    fun checkpoint() {
        if (trackId.isNotEmpty() && listened > 0) progress("trackPlayed")
    }

    fun discard() {
        heard.remove(trackId)
        trackId = ""
        listened = 0.0
        position = 0.0
        heartbeatAt = 0.0
        entry = null
    }

    private fun progress(type: String, reason: String? = null) = record(
        ListeningEvent(type, trackId, duration, positionSeconds = position.toInt(), listenedSeconds = listened.toInt(),
            source = source, impressionId = entry?.impressionId, attemptId = entry?.attemptId, endReason = reason,
            segmentId = segmentId, segmentListenedMs = segmentId?.let { (segmentSeconds * 1000).toInt() }),
    )

    companion object {
        const val COMPLETED = "trackCompleted"
        const val SKIPPED = "trackSkipped"
        const val INTERRUPTED = "interrupted"

        private const val HEARTBEAT_INTERVAL_SECONDS = 30.0
        private const val HISTORY_THRESHOLD_SECONDS = 30

        fun historyThreshold(durationSeconds: Int): Int = minOf(HISTORY_THRESHOLD_SECONDS, maxOf(durationSeconds - 1, 1))
    }
}

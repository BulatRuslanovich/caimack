// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.playback

import app.caimack.api.CaimackApi
import app.caimack.api.HistoryEntryRequest
import app.caimack.api.PlaybackSignal
import app.caimack.api.RadioEntry
import app.caimack.api.SignalBatch
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject

class Signals(private val api: CaimackApi, private val scope: CoroutineScope, private val sessionId: String,
    private val persist: (String,JsonObject,String) -> Boolean = { _,_,_ -> false }) {
    private val outbox = mutableListOf<PlaybackSignal>()
    private val sending = Mutex()
    private var timer: Job? = null
    private var recorded: String? = null
    private var trackSessionId: String? = null
    private val acceptedImpressions = mutableSetOf<String>()
    private val changes = MutableSharedFlow<PlaybackSignal>(extraBufferCapacity = 64)
    val reactions = changes.asSharedFlow()

    val tracker = ListeningTracker { event ->
        add(
            PlaybackSignal(
                event.type, event.trackId, event.durationSeconds, event.positionSeconds, event.listenedSeconds,
                Instant.now().toString(), trackSessionId ?: sessionId, event.source,
                eventId = event.eventId, impressionId = event.impressionId, attemptId = event.attemptId, endReason = event.endReason,
                segmentId = event.segmentId, segmentListenedMs = event.segmentListenedMs,
            ),
        )
    }

    fun add(input: PlaybackSignal) {
        val signal = if (input.eventId != null) input else input.copy(eventId = UUID.randomUUID().toString())
        if(persist("signal",Json.encodeToJsonElement(signal).jsonObject,signal.occurredAt)) {
            changes.tryEmit(signal)
            return
        }
        synchronized(outbox) { outbox += signal }
        changes.tryEmit(signal)
        timer = timer ?: scope.launch {
            delay(FLUSH_INTERVAL_MS)
            timer = null
            flush()
        }
    }

    fun choice(type: String, trackId: String, duration: Int) {
        add(PlaybackSignal(type, trackId, duration, occurredAt = Instant.now().toString(),
            sessionId = PlaySources.sessionOf(trackId) ?: sessionId, source = PlaySources.of(trackId)))
    }

    fun accept(entry: RadioEntry) {
        if (!acceptedImpressions.add(entry.impressionId) || entry.accepted) return
        add(PlaybackSignal("radioQueueAccepted", entry.trackId, 0, occurredAt = Instant.now().toString(),
            sessionId = entry.sessionId ?: sessionId, source = radioSource(entry.mode), impressionId = entry.impressionId))
    }

    internal fun retainImpressions(active: Set<String>) {
        acceptedImpressions.retainAll(active)
        tracker.retainImpressions(active)
    }

    fun accepted(entry: RadioEntry) = entry.accepted || entry.impressionId in acceptedImpressions

    fun progress(trackId: String, durationSeconds: Int, positionSeconds: Double) {
        tracker.accumulate(positionSeconds)
        val listened = tracker.listenedSeconds
        if (recorded == trackId || listened < ListeningTracker.historyThreshold(durationSeconds)) return

        recorded = trackId
        val entry = HistoryEntryRequest(trackId, positionSeconds.toInt(), listened)
        if(persist("history",Json.encodeToJsonElement(entry).jsonObject,Instant.now().toString())) return
        scope.launch { runCatching { api.recordPlay(entry) } }
    }

    fun begin(trackId: String, durationSeconds: Int, attribution: RadioEntry? = null) {
        trackSessionId = attribution?.sessionId ?: PlaySources.sessionOf(trackId)
        recorded = null
        tracker.begin(trackId, durationSeconds, attribution)
    }

    internal fun hasSameSession(trackId: String): Boolean = trackSessionId == PlaySources.sessionOf(trackId)

    fun flush() {
        scope.launch { send() }
    }

    suspend fun send() {
        sending.withLock {
            while(true) {
                val batch = synchronized(outbox) { outbox.take(100).also { repeat(it.size) { outbox.removeAt(0) } } }
                if (batch.isEmpty()) return@withLock
                if(runCatching { api.signals(SignalBatch(batch)) }.isFailure) {
                    synchronized(outbox) { outbox.addAll(0, batch) }
                    return@withLock
                }
            }
        }
    }

    private companion object {
        const val FLUSH_INTERVAL_MS = 10_000L
    }
}

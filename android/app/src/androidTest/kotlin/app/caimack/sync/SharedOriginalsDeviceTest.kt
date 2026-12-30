// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.sync

import androidx.annotation.OptIn
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.test.platform.app.InstrumentationRegistry
import app.caimack.api.Track
import app.caimack.api.UserSettings
import app.caimack.playback.Downloads
import app.caimack.playback.LibraryAudio
import app.caimack.storage.sha256
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class SharedOriginalsDeviceTest {
    @Test fun stoppedAutomaticRequestIsReconciledBeforeResuming() = runBlocking {
        withLibrarySync {
            val mp3 = InstrumentationRegistry.getInstrumentation().context.assets.open("sync/tone.mp3").use { it.readBytes() }
            val hash = sha256(mp3)
            val track = Track("changed", "Title", "artist", "Artist", durationSeconds = 2, mediaVersion = hash)
            val settings = UserSettings(quality = "Original")
            web.enqueue(MockResponse.Builder().body(Buffer().write(mp3))
                .bodyDelay(2, TimeUnit.SECONDS).build())
            web.enqueue(MockResponse.Builder().body(Buffer().write(mp3)).build())

            store.enable(false)
            downloads.addInBackground(listOf(track.copy(mediaVersion = "1".repeat(64))), settings)
            assertNotNull(web.takeRequest(10, TimeUnit.SECONDS))
            downloads.stopSelective()
            assertTrue(downloads.selected(track.id)?.pending == true)
            store.enable(true)
            store.enable(false)
            downloads.resumeSelective()
            downloads.awaitIdle()
            assertEquals(1, web.requestCount)
            assertEquals(listOf(track.id), downloads.addInBackground(listOf(track), settings))
            downloads.awaitIdle()
            assertEquals(2, web.requestCount)
            assertEquals(hash, downloads.selected(track.id)?.track?.mediaVersion)
            assertNotNull(downloads.completed(track.id))
        }
    }

    @Test fun pinsAutomaticAndFullCopiesAcrossModeChangesWithoutFetchingAnOriginalTwice() = runBlocking {
        withLibrarySync {
            val mp3 = InstrumentationRegistry.getInstrumentation().context.assets.open("sync/tone.mp3").use { it.readBytes() }
            val hash = sha256(mp3)
            val owner = checkNotNull(store.downloadOwner)
            val original = Track("first", "First", "artist", "Artist", durationSeconds = 2, mediaVersion = hash)
            val compressed = original.copy(id = "compressed", title = "Compressed")
            val fullOnly = original.copy(id = "third", title = "Third")
            val songs = listOf(original, compressed)
            val originals = UserSettings(quality = "Original")
            val wanted = AtomicReference(songs)
            val requested = ConcurrentLinkedQueue<String>()
            val selective = ConcurrentLinkedQueue<String>()
            web.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val response = MockResponse.Builder()
                    when (val path = request.url.encodedPath) {
                        "/api/tracks/first/stream" -> {
                            selective += path
                            response.addHeader("Content-Type","audio/mpeg").body(Buffer().write(mp3))
                        }
                        "/api/tracks/compressed/hls/master.m3u8" -> response.body(
                            "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=64000,CODECS=\"mp4a.40.34\"\nindex.m3u8\n",
                        )
                        "/api/tracks/compressed/hls/index.m3u8" -> response.body(
                            "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXTINF:2,\nmedia.mp3\n#EXT-X-ENDLIST\n",
                        )
                        "/api/tracks/compressed/hls/media.mp3" -> {
                            selective += path
                            response.addHeader("Content-Type","audio/mpeg").body(Buffer().write(mp3))
                        }
                        "/api/sync/status" -> return statusResponse()
                        "/api/sync/snapshot" -> return snapshotResponse {
                            put("tracks", json.encodeToJsonElement(wanted.get()))
                            putJsonArray("files") {
                                for (song in wanted.get()) addJsonObject {
                                    put("id", song.id)
                                    put("fileHash", hash)
                                    put("audioVersion", hash)
                                    put("extension", "mp3")
                                    put("size", mp3.size)
                                }
                            }
                        }
                        else -> if (path.endsWith("/audio")) {
                            requested += request.url.pathSegments[3]
                            response.addHeader("ETag", "\"$hash\"").body(Buffer().write(mp3))
                        } else response.code(404)
                    }
                    return response.build()
                }
            }

            store.enable(false)
            downloads.addInBackground(listOf(original), originals)
            downloads.addInBackground(listOf(compressed), UserSettings(quality = "Normal"))
            downloads.awaitIdle()
            val key = checkNotNull(downloads.completed(original.id)).request.customCacheKey
            assertEquals(MimeTypes.APPLICATION_M3U8, downloads.completed(compressed.id)?.request?.mimeType)
            downloads.addManual(songs, originals, { true }, Downloads.ManualBatch())
            assertEquals(setOf(original.id, compressed.id), downloads.pinned(owner))
            downloads.stopSelective()
            store.enable(true)
            val plan = downloads.library.plan(owner, songs.map { song ->
                LibraryAudio(song, checkNotNull(server.resolve("api/sync/tracks/" + song.id + "/audio")), hash, mp3.size.toLong())
            }, false, downloads::selected) { true }
            assertEquals(setOf(original.id), plan.reused)
            assertEquals(1, plan.count)
            assertEquals(mp3.size.toLong(), plan.bytes)
            assertEquals(SyncOutcome.SUCCESS, sync.run())
            assertEquals(listOf(compressed.id), requested.toList())
            assertEquals(key, downloads.completed(original.id)?.request?.customCacheKey)
            assertNull(downloads.completed(compressed.id)?.request?.mimeType)
            val ready = downloads.available()
            assertEquals(songs.map { it.id }.toSet(), downloads.originalIds(ready))
            assertEquals(songs.size, ready.size)
            ready.forEach { (id, entry) ->
                assertEquals(downloads.completed(id)?.request?.id, entry.download.request.id)
            }
            sync.pause()
            assertEquals(SyncOutcome.PAUSED, sync.run())
            store.paused = false
            revision = "c2"
            wanted.set(songs + fullOnly)
            assertEquals(SyncOutcome.SUCCESS, sync.run())
            assertEquals(listOf(compressed.id, fullOnly.id), requested.toList())

            store.enable(false)
            restartDownloads()
            downloads.resumeSelective()
            downloads.addManual(listOf(fullOnly), originals, { true }, Downloads.ManualBatch())
            withContext(Dispatchers.Main) { downloads.pruneAutomatic(setOf("another")) { true } }
            val ids = (songs + fullOnly).map { it.id }.toSet()
            assertEquals(ids, downloads.pinned(owner))
            assertTrue(ids.all { downloads.completed(it) != null })
            downloads.stopSelective()
            store.enable(true)
            revision = "c3"
            wanted.set(emptyList())
            assertEquals(SyncOutcome.SUCCESS, sync.run())
            store.enable(false)
            restartDownloads()
            assertEquals(ids, downloads.pinned(owner))
            assertTrue(ids.all { downloads.completed(it) != null })
            assertEquals(2, requested.size)
            assertEquals(2, selective.size)
        }
    }
}

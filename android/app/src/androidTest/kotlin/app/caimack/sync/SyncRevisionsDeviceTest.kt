// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.sync

import androidx.test.platform.app.InstrumentationRegistry
import app.caimack.api.Track
import app.caimack.storage.sha256
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import okio.Buffer
import okio.GzipSink
import okio.buffer
import org.junit.Assert.*
import org.junit.Test

class SyncRevisionsDeviceTest {
    @Test fun sessionRefreshRejectsRedirectsAndUnrelatedOwnersBeforeRetrying() = runBlocking {
        withLibrarySync {
            val edit = SyncAction(kind = "favorite", entityId = "song", payload = buildJsonObject { put("value", true) })
            val refresh = AtomicReference<MockResponse>()
            val paths = ConcurrentLinkedQueue<String>()
            web.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    paths += request.url.encodedPath
                    return if (request.url.encodedPath == "/api/auth/refresh") refresh.get()
                    else MockResponse.Builder().code(401).build()
                }
            }
            store.accept(manifest {
                putJsonArray("tracks") { addJsonObject { put("id", "song") } }
                putJsonArray("files") { addJsonObject { put("id", "song") } }
            })
            assertTrue(store.enqueue(edit))
            for ((reply, expected) in listOf(
                MockResponse.Builder().code(302).addHeader("Location", "https://other.invalid/").build() to SyncOutcome.INVALID,
                MockResponse.Builder().addHeader("Set-Cookie", "ms_access=other").body("""{"id":"other"}""").build() to SyncOutcome.INVALID,
                MockResponse.Builder().code(404).build() to SyncOutcome.UNAUTHORIZED,
                MockResponse.Builder().code(429).addHeader("Retry-After", "90").build() to SyncOutcome.RETRY,
            )) {
                paths.clear()
                refresh.set(reply)
                assertEquals(expected, sync.run(manual = true))
                assertEquals(listOf("/api/sync/status", "/api/auth/refresh"), paths.toList())
                assertEquals(listOf(edit), store.pending())
            }
            assertTrue(store.retryAt > System.currentTimeMillis() + 80_000)
        }
    }

    @Test fun preservesReceiptsAndPendingLikesUntilAValidStateIsPublished() = runBlocking {
        withLibrarySync {
            val mp3 = InstrumentationRegistry.getInstrumentation().context.assets.open("sync/tone.mp3").use { it.readBytes() }
            val hash = sha256(mp3)
            val track = Track("track", "Title", "artist", "Artist", durationSeconds = 2, mediaVersion = hash)
            val calls = ConcurrentLinkedQueue<String>()
            val revision = AtomicReference("s1")
            val catalog = AtomicReference("c1")
            val statusCode = AtomicReference(200)
            val account = AtomicReference(user.id)
            val favorites = AtomicReference(listOf(track.id))
            val rejectStateOnce = AtomicBoolean(false)
            val truncate = AtomicBoolean(false)
            val later = SyncAction(kind = "favorite", entityId = track.id, payload = buildJsonObject { put("value", false) })
            val sent = ConcurrentLinkedQueue<String>()
            fun status() = buildJsonObject {
                put("serverId", "sync-server")
                put("userId", account.get())
                put("catalogRevision", catalog.get())
                put("stateRevision", revision.get())
                put("statusVersion", 1)
            }
            fun export(full: Boolean) = manifest {
                putJsonObject("settings") {}
                putJsonArray("recent") {}
                putJsonArray("savedLibrary") {}
                putJsonArray("libraryFolders") {}
                putJsonObject("libraryOrder") {}
                putJsonArray("playlists") {}
                putJsonObject("playlistTracks") {}
                putJsonObject("playlistTrackAddedAt") {}
                put("recommendationsEnabled", true)
                putJsonObject("mixes") {}
                putJsonObject("radio") { putJsonArray("tracks") {} }
                putJsonObject("feed") { putJsonArray("blocks") {} }
                if (full) {
                    put("generatedAt", "2026-01-02T00:00:00Z")
                    put("vectorVersion", "v1")
                    put("tracks", json.encodeToJsonElement(listOf(track)))
                    putJsonArray("files") {
                        addJsonObject {
                            put("id", track.id)
                            put("fileHash", hash)
                            put("audioVersion", hash)
                            put("size", mp3.size)
                            put("extension", "mp3")
                        }
                    }
                    putJsonArray("artists") { addJsonObject { put("id", track.artistId) } }
                    putJsonArray("albums") {}
                    putJsonArray("assets") {}
                    putJsonArray("genres") {}
                    putJsonObject("lyrics") { putJsonObject(track.id) { put("plain", "Hello") } }
                    putJsonObject("waveforms") {}
                } else {
                    status().forEach { (key, value) -> put(key, value) }
                    put("favoriteIds", json.encodeToJsonElement(favorites.get()))
                    putJsonArray("playlistAssets") {}
                }
            }

            web.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.url.encodedPath.substringAfterLast('/')
                    calls += path
                    val response = MockResponse.Builder()
                    when (path) {
                        "status" -> response.code(statusCode.get()).body(status().toString()).addHeader("Retry-After", "90")
                        "actions" -> {
                            val incoming = json.parseToJsonElement(request.body!!.utf8()).jsonObject.objects("actions")
                            response.body(buildJsonObject {
                                putJsonArray("results") {
                                    for (action in incoming) {
                                        sent += action.string("id")
                                        addJsonObject { put("id", action.string("id")); put("status", "applied") }
                                    }
                                }
                            }.toString())
                            if (sent.size == 1) store.enqueue(later)
                        }
                        "snapshot", "state" -> {
                            if (path == "state" && rejectStateOnce.getAndSet(false)) {
                                catalog.set("c2")
                                return response.code(412).build()
                            }
                            if (request.headers["Accept-Encoding"] != "gzip") return response.code(400).build()
                            val encoded = Buffer()
                            GzipSink(encoded).buffer().use { it.writeUtf8(export(path == "snapshot").toString()) }
                            response.addHeader("Content-Encoding", "gzip")
                                .addHeader("X-Caimack-Catalog-Revision", catalog.get())
                                .addHeader("X-Caimack-State-Revision", revision.get())
                                .body(if (truncate.get()) Buffer().apply { write(encoded, encoded.size - 6) } else encoded)
                        }
                        "audio" -> {
                            if (request.headers["Accept-Encoding"] != "identity") return response.code(400).build()
                            response.addHeader("ETag", "\"$hash\"").body(Buffer().write(mp3))
                        }
                        else -> return response.code(404).build()
                    }
                    return response.build()
                }
            }
            assertEquals(SyncOutcome.SUCCESS, sync.run())
            assertEquals(listOf("status", "snapshot", "audio"), calls.toList())
            val before = store.snapshot
            val completed = store.status.value.lastSync
            calls.clear()
            repeat(3) { assertEquals(SyncOutcome.SUCCESS, sync.run()) }
            assertEquals(List(3) { "status" }, calls.toList())
            assertSame(before, store.snapshot)
            assertEquals(completed, store.status.value.lastSync)

            val edit = SyncAction(kind = "favorite", entityId = track.id, payload = buildJsonObject { put("value", true) })
            assertTrue(store.enqueue(edit))
            calls.clear()
            account.set("someone-else")
            assertEquals(SyncOutcome.INVALID, sync.run())
            assertEquals(listOf("status"), calls.toList())
            account.set(user.id)
            favorites.set(listOf("unknown"))
            calls.clear()
            assertEquals(SyncOutcome.INVALID, sync.run())
            assertEquals(listOf("status", "actions", "status", "state"), calls.toList())
            assertSame(before, store.snapshot)
            assertEquals(listOf(edit.id), sent.toList())
            val restored = SyncStore(context, json, server).apply { session(user) }
            assertTrue(restored.awaitingState())
            assertEquals(listOf(later), restored.pending())
            assertEquals(false, restored.favorite(track.id))

            calls.clear()
            favorites.set(listOf(track.id))
            assertEquals(SyncOutcome.SUCCESS, sync.run())
            assertEquals(listOf(edit.id, later.id), sent.toList())
            assertFalse(store.awaitingState())
            assertTrue(store.pending().isEmpty())
            assertTrue(store.favorite(track.id) == true)
            assertFalse(calls.contains("audio"))
            assertFalse(calls.contains("snapshot"))
            assertEquals("Hello", store.snapshot!!.getValue("lyrics").jsonObject.getValue(track.id).jsonObject.string("plain"))

            calls.clear()
            revision.set("s2")
            rejectStateOnce.set(true)
            assertEquals(SyncOutcome.SUCCESS, sync.run())
            assertEquals(listOf("status", "state", "status", "snapshot"), calls.toList())
            val valid = store.snapshot
            truncate.set(true)
            assertNotEquals(SyncOutcome.SUCCESS, sync.run(repair = true))
            assertSame(valid, store.snapshot)
            assertNotNull(downloads.completed(track.id))

            for (code in listOf(401, 403, 429, 503)) {
                calls.clear()
                statusCode.set(code)
                assertNotEquals(SyncOutcome.SUCCESS, sync.run(manual = true))
                assertEquals(if (code == 401) listOf("status", "refresh") else listOf("status"), calls.toList())
                assertSame(valid, store.snapshot)
            }
            calls.clear()
            assertTrue(store.retryAt > System.currentTimeMillis() + 80_000)
            assertEquals(SyncOutcome.RETRY, sync.run())
            assertTrue(calls.isEmpty())

            // Simulate process death after committing a full manifest that removed a song,
            // before the file index caught up. A newer state arrives during the restart.
            statusCode.set(200)
            truncate.set(false)
            catalog.set("c3")
            store.accept(checkNotNull(valid).with(
                "catalogRevision" to JsonPrimitive(catalog.get()),
                "tracks" to JsonArray(emptyList()),
                "files" to JsonArray(emptyList()),
                "lyrics" to JsonObject(emptyMap()),
            ))
            restartDownloads()
            assertNotNull(downloads.completed(track.id))
            val reopened = SyncStore(context, json, server).apply { session(user) }
            assertEquals("c2", reopened.index.catalog)
            revision.set("s3")
            favorites.set(emptyList())
            val worker = LibrarySync(context, reopened, server, { downloads }) { okhttp3.OkHttpClient() }
            assertEquals(SyncOutcome.SUCCESS, worker.run(manual = true))
            assertEquals(listOf("status", "state"), calls.toList())
            assertEquals("c3", reopened.index.catalog)
            assertNull(downloads.completed(track.id))
        }
    }
}

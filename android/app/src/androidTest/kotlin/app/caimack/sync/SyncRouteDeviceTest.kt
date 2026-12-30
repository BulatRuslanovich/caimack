// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.sync

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import app.caimack.api.Track
import app.caimack.storage.sha256
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import okio.Buffer
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class SyncRouteDeviceTest {
    /** Explicitly opt in on a disposable phone emulator with Wi-Fi and cellular radios. */
    @Test fun changingTheActiveNetworkStopsAnOngoingDownloadAndKeepsItsPrefix() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("switchNetwork") == "true")
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        withLibrarySync {
            val ui = InstrumentationRegistry.getInstrumentation().uiAutomation
            fun shell(command: String): String = android.os.ParcelFileDescriptor.AutoCloseInputStream(
                ui.executeShellCommand(command),
            ).bufferedReader().use { it.readText().trim() }
            val connection = context.getSystemService(ConnectivityManager::class.java)
            fun active(transport: Int) = connection.activeNetwork?.let {
                connection.getNetworkCapabilities(it)?.hasTransport(transport)
            } == true
            val mobile = shell("settings get global mobile_data")
            val bytes = ByteArray(1024 * 1024) { (it % 213).toByte() }
            val hash = sha256(bytes)
            val track = Track("long", "Long", "artist", "Artist", durationSeconds = 120, mediaVersion = hash)
            val offsets = ConcurrentLinkedQueue<Int>()
            web.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val response = MockResponse.Builder()
                    when (request.url.encodedPath) {
                        "/api/sync/status" -> return statusResponse()
                        "/api/sync/snapshot" -> return snapshotResponse {
                            put("tracks", json.encodeToJsonElement(listOf(track)))
                            putJsonArray("files") {
                                addJsonObject {
                                    put("id", track.id)
                                    put("fileHash", hash)
                                    put("audioVersion", hash)
                                    put("extension", "mp3")
                                    put("size", bytes.size)
                                }
                            }
                        }
                        "/api/sync/tracks/long/audio" -> {
                            val offset = request.headers["Range"]?.substringAfter("=")?.substringBefore("-")?.toInt() ?: 0
                            offsets.add(offset)
                            response.addHeader("ETag", "\"$hash\"").body(Buffer().write(bytes, offset, bytes.size - offset))
                            if (offset > 0) response.code(206)
                                .addHeader("Content-Range", "bytes " + offset + "-" + bytes.lastIndex + "/" + bytes.size)
                            else if (offsets.size == 1) response.throttleBody(8192, 200, TimeUnit.MILLISECONDS)
                        }
                        else -> response.code(404)
                    }
                    return response.build()
                }
            }
            try {
                assertTrue(active(NetworkCapabilities.TRANSPORT_WIFI))
                shell("svc data enable")
                val work = async(Dispatchers.IO) { sync.run(manual = true) }
                withTimeout(30_000) {
                    while (store.status.value.bytes < 32_768 && work.isActive) delay(100)
                }
                assertTrue(work.isActive)
                shell("svc wifi disable")
                withTimeout(25_000) { while (!active(NetworkCapabilities.TRANSPORT_CELLULAR)) delay(200) }
                assertEquals(SyncOutcome.RETRY, withTimeout(15_000) { work.await() })
                assertEquals(0L, store.status.value.lastSync)
                assertTrue(store.status.value.unfinished > 0)
                val stopped = web.requestCount
                assertEquals(SyncOutcome.RETRY, sync.run(manual = true))
                assertEquals(stopped, web.requestCount)
                restartDownloads()
                shell("svc wifi enable")
                withTimeout(40_000) { while (!active(NetworkCapabilities.TRANSPORT_WIFI)) delay(200) }
                assertEquals(SyncOutcome.SUCCESS, sync.run(manual = true))
                assertEquals(0, offsets.first())
                assertEquals(offsets.toString(), 2, offsets.size)
                assertTrue(offsets.toString(), offsets.last() in 1 until bytes.size)
                assertNotNull(downloads.completed(track.id))
            } finally {
                shell("svc wifi enable")
                if (mobile == "0") shell("svc data disable")
            }
        }
    }
}

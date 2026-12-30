// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.sync

import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import app.caimack.api.User
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Optional two-client traffic fixture. See scripts/offline/README.md. */
class OfflineTrafficDeviceTest {
    private class Metric {
        val calls = AtomicLong()
        val bytes = AtomicLong()
        val partial = AtomicLong()
        val offset = AtomicLong()
        val retries = AtomicLong()
        val retryBytes = AtomicLong()
        @Volatile var encoding: String? = null
    }

    private val traffic = ConcurrentHashMap<String, Metric>()
    // Count at the network layer, before transparent gzip. responseBodyEnd
    // alone misses the prefix of a response that terminated prematurely.
    private val network = Interceptor { chain ->
        val response = chain.proceed(chain.request())
        val route = response.request.url.encodedPath.substringAfterLast('/')
        if (route == "fixture") return@Interceptor response
        val item = traffic.computeIfAbsent(route) { Metric() }
        item.calls.incrementAndGet()
        if (response.code == 206) {
            item.partial.incrementAndGet()
            item.offset.set(response.header("Content-Range")!!.substringAfter("bytes ").substringBefore("-").toLong())
        }
        val retry = route == "audio" && response.code == 503
        if (retry) item.retries.incrementAndGet()
        item.encoding = response.header("Content-Encoding")
        val body = response.body
        val counted = object : ForwardingSource(body.source()) {
            override fun read(sink: Buffer, byteCount: Long): Long {
                val n = super.read(sink, byteCount)
                if (n > 0) {
                    item.bytes.addAndGet(n)
                    if (retry) item.retryBytes.addAndGet(n)
                }
                return n
            }
        }
        response.newBuilder().body(counted.buffer().asResponseBody(body.contentType(), body.contentLength())).build()
    }

    // Only the test's localhost client trusts the disposable Caddy CA.
    private fun fixtureClient(certificate: String?): OkHttpClient {
        val builder = OkHttpClient.Builder().addNetworkInterceptor(network)
        if (certificate != null) {
            val pem = android.util.Base64.decode(certificate, android.util.Base64.DEFAULT)
            val root = CertificateFactory.getInstance("X.509").generateCertificate(pem.inputStream())
            val anchors = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, null)
                setCertificateEntry("fixture", root)
            }
            val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            factory.init(anchors)
            val trust = factory.trustManagers.filterIsInstance<X509TrustManager>().single()
            val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
            builder.sslSocketFactory(tls.socketFactory, trust)
        }
        return builder.followRedirects(false).build()
    }

    // BEGIN versioned client
    @Test fun meteredHttpsOnlySendsPendingActionsWithoutLocalPermission() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("meteredFixture") == "true")
        val client = fixtureClient(args.getString("offlineFixtureCa"))
        val api = "https://localhost:58444"
        withLibrarySync(grantLocal = false) {
            assertTrue(context.getSystemService(android.net.ConnectivityManager::class.java).isActiveNetworkMetered)
            if (android.os.Build.VERSION.SDK_INT >= 37) {
                assertEquals(android.content.pm.PackageManager.PERMISSION_DENIED,
                    context.checkSelfPermission("android.permission.ACCESS_LOCAL_NETWORK"))
            }
            val request = Request.Builder().url("$api/api/fixture?stage=first").build()
            val fixture = client.newCall(request).execute().use {
                check(it.isSuccessful)
                Json.parseToJsonElement(it.body.string()).jsonObject
            }
            val account = json.decodeFromJsonElement<User>(fixture.getValue("user"))
            val trackId = fixture.string("trackId")
            server.remember(api)
            store.configure(account)
            store.enable(true)
            store.setPolicy(account.id, SyncPolicy(remote = true, metered = TransferLevel.ACTIONS))
            store.accept(buildJsonObject {
                put("protocol", 1)
                put("serverId", fixture.string("serverId"))
                put("user", fixture.getValue("user"))
                putJsonArray("tracks") { addJsonObject { put("id", trackId) } }
                putJsonArray("files") { addJsonObject { put("id", trackId) } }
            })
            val worker = LibrarySync(context, store, server, { downloads }) { client }
            val last = store.status.value.lastSync
            assertEquals(SyncOutcome.SUCCESS, worker.run(manual = true))
            assertTrue(traffic.isEmpty())
            val action = SyncAction(kind = "favorite", entityId = trackId, payload = buildJsonObject { put("value", true) })
            assertTrue(store.enqueue(action))
            store.setPolicy(account.id, SyncPolicy(remote = true))
            assertEquals(SyncOutcome.RETRY, worker.run(manual = true))
            assertTrue(traffic.isEmpty())
            assertEquals(listOf(action), store.pending())
            store.setPolicy(account.id, SyncPolicy(remote = true, metered = TransferLevel.ACTIONS))
            assertEquals(SyncOutcome.SUCCESS, worker.run(manual = true))
            assertEquals(setOf("status", "actions"), traffic.keys)
            assertTrue(traffic.values.all { it.calls.get() == 1L })
            assertTrue(store.pending().isEmpty())
            assertTrue(store.awaitingState())
            assertEquals(last, store.status.value.lastSync)
            traffic.clear()
            assertEquals(SyncOutcome.SUCCESS, worker.run())
            assertTrue(traffic.isEmpty())
        }
    }

    @Test fun playsAfterProcessRestartInAirplaneMode() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("restoreOffline") == "true")
        withLibrarySync(grantLocal = false, restart = SyncRestart.RESTORE) {
            val connectivity = context.getSystemService(android.net.ConnectivityManager::class.java)
            assertNull(connectivity.activeNetwork)
            assertEquals(1, android.provider.Settings.Global.getInt(
                context.contentResolver, android.provider.Settings.Global.AIRPLANE_MODE_ON, 0,
            ))
            assertTrue(store.active)
            val snapshot = checkNotNull(store.snapshot)
            val tracks = snapshot.objects("tracks")
            val initial = args.getString("trackCount")?.toInt() ?: 2500
            assertEquals(initial + 2, tracks.size)
            assertEquals(true, store.favorite(tracks.first().string("id")))
            val playlist = snapshot.objects("playlists").single().string("id")
            val members = snapshot.getValue("playlistTracks").jsonObject.getValue(playlist).jsonArray
            assertEquals(tracks[initial - 1].getValue("id"), members.first())
            for (song in listOf(tracks.first(), tracks.last())) {
                playCached(context, downloads, song.string("id"))
            }
        }
    }
    // END versioned client

    @Test fun measuresLibraryTransfers() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val mode = args.getString("offlineTraffic")
        assumeTrue(mode in setOf("plain", "gzip", "https"))
        val remote = mode == "https"
        val api = if (remote) "https://localhost:58444" else "http://10.0.2.2:28481"
        val iterations = args.getString("idlePasses")?.toInt() ?: 96
        val client = fixtureClient(if (remote) args.getString("offlineFixtureCa") else null)
        fun select(stage: String): JsonObject {
            val url = if (stage.isEmpty()) "$api/api/fixture" else "$api/api/fixture?stage=$stage&mode=$mode"
            val request = Request.Builder().url(url).build()
            return client.newCall(request).execute().use {
                check(it.isSuccessful)
                Json.parseToJsonElement(it.body.string()).jsonObject
            }
        }
        withLibrarySync(
            // BEGIN versioned client
            restart = if (args.getString("offlinePlayback") == "true") SyncRestart.PREPARE else null,
            // END versioned client
        ) {
            val fixture = select("first")
            val count = fixture.getValue("count").jsonPrimitive.int
            val account = json.decodeFromJsonElement<User>(fixture.getValue("user"))
            server.remember(api)
            store.configure(account)
            store.enable(true)
            var disk = store
            var worker = LibrarySync(context, disk, server, { downloads }) { client }
            // BEGIN versioned client
            store.setPolicy(account.id, SyncPolicy(remote = remote))
            // END versioned client
            var prefix = 0L
            for (stage in listOf("first", "idle", "like", "add", "break", "resume")) {
                select(stage)
                if (stage == "resume") {
                    restartDownloads()
                    disk = SyncStore(context, json, server).apply { session(account) }
                    worker = LibrarySync(context, disk, server, { downloads }) { client }
                }
                traffic.clear()
                val runs = if (stage == "idle") iterations else 1
                val start = SystemClock.elapsedRealtime()
                repeat(runs) {
                    var outcome = worker.run(manual = stage == "resume")
                    // BEGIN versioned client
                    if (stage == "first" && remote) {
                        assertEquals(disk.status.value.message, SyncOutcome.PAUSED, outcome)
                        assertEquals(count, disk.status.value.estimate?.count)
                        assertEquals(0L, traffic["audio"]?.calls?.get() ?: 0L)
                        assertTrue(worker.confirm(true))
                        disk.paused = false
                        outcome = worker.run(manual = true)
                    }
                    // END versioned client
                    if (stage != "break") assertEquals("$stage ${disk.status.value.message}", SyncOutcome.SUCCESS, outcome)
                    else assertNotEquals(SyncOutcome.SUCCESS, outcome)
                }
                val time = SystemClock.elapsedRealtime() - start
                val counters = select("")
                assertEquals(stage, counters.string("stage"))
                assertEquals(traffic["snapshot"]?.calls?.get() ?: 0L, counters.getValue("snapshotBuilds").jsonPrimitive.long)
                assertEquals(0, counters.getValue("repeatedAudio").jsonPrimitive.int)
                val report = buildJsonObject {
                    put("snapshotBuilds", counters.getValue("snapshotBuilds"))
                    put("repeatedAudio", counters.getValue("repeatedAudio"))
                    put("mode", mode)
                    put("count", count)
                    put("stage", stage)
                    put("iterations", runs)
                    put("ms", time)
                    put("requests", traffic.values.sumOf { it.calls.get() })
                    put("bytes", traffic.values.sumOf { it.bytes.get() })
                    putJsonObject("traffic") {
                        for ((route, item) in traffic) putJsonObject(route) {
                            put("calls", item.calls.get())
                            put("bytes", item.bytes.get())
                            if (item.retries.get() > 0) {
                                put("retries", item.retries.get())
                                put("retryBytes", item.retryBytes.get())
                            }
                            if (item.partial.get() > 0) {
                                put("partial", item.partial.get())
                                put("offset", item.offset.get())
                            }
                            if (item.encoding != null) put("encoding", item.encoding)
                        }
                    }
                }
                InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply { putString("stream", "\n$report\n") })
                if (stage == "first") {
                    assertEquals(1L, traffic["snapshot"]?.calls?.get())
                    assertEquals(count.toLong(), traffic["audio"]?.calls?.get())
                }
                if (stage == "like") assertTrue(disk.snapshot!!.objects("tracks").first().getValue("isFavorite").jsonPrimitive.boolean)
                if (stage == "add") assertEquals(1L, traffic["audio"]?.calls?.get())
                if (stage == "break") {
                    val audio = traffic.getValue("audio")
                    prefix = audio.bytes.get() - audio.retryBytes.get()
                    assertTrue(prefix > 0)
                }
                if (stage == "resume") {
                    val audio = traffic.getValue("audio")
                    assertEquals(1L, audio.partial.get())
                    assertEquals(prefix, audio.offset.get())
                }
                // BEGIN versioned client
                if (stage == "idle") {
                    assertEquals(setOf("status"), traffic.keys)
                    assertEquals(runs.toLong(), traffic.getValue("status").calls.get())
                    assertTrue(traffic.getValue("status").bytes.get() <= 1024L * runs)
                }
                if (stage == "like") assertEquals(setOf("status", "state"), traffic.keys)
                if (stage == "resume") assertFalse("snapshot" in traffic.keys)
                // END versioned client
            }
            // BEGIN versioned client
            restartDownloads()
            val restored = SyncStore(context, json, server).apply { session(account) }
            val songs = restored.snapshot!!.objects("tracks")
            for (song in listOf(songs.first(), songs.last())) {
                val id = song.string("id")
                assertNotNull(downloads.completed(id))
            }
            // END versioned client
        }
    }
}

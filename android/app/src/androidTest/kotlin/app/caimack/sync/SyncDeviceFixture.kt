// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.sync

import android.content.ContextWrapper
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.platform.app.InstrumentationRegistry
import app.caimack.api.User
import app.caimack.playback.Downloads
import app.caimack.session.Server
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.Assume.assumeNotNull

internal class SyncDeviceFixture(
    val context: ContextWrapper,
    val server: Server,
    val web: MockWebServer,
) {
    val json = Json { ignoreUnknownKeys = true }
    val user = User("sync-user", "Sync test")
    val store = SyncStore(context, json, server)
    private val http = OkHttpClient()
    var downloads = newDownloads()
        private set
    val sync = LibrarySync(context, store, server, { downloads }) { http }

    private fun newDownloads() = Downloads(context, http, server, json, { store.downloadOwner }) { !store.active }

    fun manifest(content: JsonObjectBuilder.() -> Unit): JsonObject = buildJsonObject {
        put("protocol", 1)
        put("serverId", "sync-server")
        put("user", json.encodeToJsonElement(user))
        content()
    }

    var revision = "c1"

    fun statusResponse() = MockResponse.Builder().body(buildJsonObject {
        put("statusVersion", 1)
        put("serverId", "sync-server")
        put("userId", user.id)
        put("catalogRevision", revision)
        put("stateRevision", "s1")
    }.toString()).build()

    fun snapshotResponse(content: JsonObjectBuilder.() -> Unit) = MockResponse.Builder()
        .addHeader("X-Caimack-Catalog-Revision", revision)
        .addHeader("X-Caimack-State-Revision", "s1")
        .body(manifest {
            put("generatedAt", "2026-01-02T00:00:00Z")
            put("vectorVersion", "v1")
            put("recommendationsEnabled", false)
            for (field in listOf("recent", "savedLibrary", "libraryFolders", "playlists", "artists", "albums", "assets", "genres"))
                putJsonArray(field) {}
            for (field in listOf("settings", "libraryOrder", "playlistTracks", "playlistTrackAddedAt", "mixes", "lyrics", "waveforms"))
                putJsonObject(field) {}
            putJsonObject("radio") { putJsonArray("tracks") {} }
            putJsonObject("feed") { putJsonArray("blocks") {} }
            content()
        }.toString()).build()

    suspend fun restartDownloads() = withContext(Dispatchers.Main) {
        downloads.release()
        downloads = newDownloads()
    }
}

internal enum class SyncRestart { PREPARE, RESTORE }

internal suspend fun withLibrarySync(
    grantLocal: Boolean = true,
    restart: SyncRestart? = null,
    usableSpace: (() -> Long)? = null,
    test: suspend SyncDeviceFixture.() -> Unit,
) {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val target = instrumentation.targetContext
    check(target.packageName.endsWith(".uitest"))
    if (grantLocal && Build.VERSION.SDK_INT >= 37) instrumentation.uiAutomation.grantRuntimePermission(target.packageName, "android.permission.ACCESS_LOCAL_NETWORK")
    val connectivity = target.getSystemService(ConnectivityManager::class.java)
    @Suppress("DEPRECATION")
    val network = connectivity.allNetworks.firstOrNull { network ->
        connectivity.getNetworkCapabilities(network)?.let {
            !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                (it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || it.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
        } == true
    }
    val address = network?.let { connectivity.getLinkProperties(it)?.linkAddresses }
        ?.firstOrNull { it.address is Inet4Address && LocalNetwork.isLocal(it.address) }?.address?.hostAddress
    val restoring = restart == SyncRestart.RESTORE
    if (!restoring) assumeNotNull(address)

    val name = if (restart != null) "sync-playback-restart" else "sync-${UUID.randomUUID()}"
    val directory = object : File(target.cacheDir, name) {
        override fun getUsableSpace() = usableSpace?.invoke() ?: super.getUsableSpace()
    }
    fun cleanup() {
        target.deleteSharedPreferences("$name-library-sync")
        directory.deleteRecursively()
    }
    if (restart == SyncRestart.PREPARE) cleanup()
    if (restoring) check(directory.isDirectory) { "Run the transfer test with offlinePlayback first" }
    else check(directory.mkdirs())
    val isolated = object : ContextWrapper(target) {
        override fun getFilesDir() = directory
        override fun getDatabasePath(name: String) = File(directory, name)
        override fun getSharedPreferences(name: String, mode: Int) = target.getSharedPreferences("${directory.name}-$name", mode)
    }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val prefs = PreferenceDataStoreFactory.create(scope = scope) { File(directory, "server.preferences_pb") }
    val server = Server(prefs)
    val web = MockWebServer()
    if (restoring) {
        server.restore()
    } else {
        web.start(InetAddress.getByName("0.0.0.0"), 0)
        server.remember(web.url("/").newBuilder().host(checkNotNull(address)).build().toString())
    }
    val fixture = withContext(Dispatchers.Main) { SyncDeviceFixture(isolated, server, web) }
    var keep = false
    try {
        if (restoring) {
            fixture.store.session(checkNotNull(fixture.store.offlineUser()))
        } else {
            fixture.store.configure(fixture.user)
            fixture.store.enable(true)
        }
        fixture.test()
        keep = restart == SyncRestart.PREPARE
    } finally {
        if (!keep) fixture.sync.pause()
        withContext(Dispatchers.Main) { fixture.downloads.release() }
        if (!restoring) web.close()
        scope.coroutineContext.job.cancelAndJoin()
        if (!keep) cleanup()
    }
}

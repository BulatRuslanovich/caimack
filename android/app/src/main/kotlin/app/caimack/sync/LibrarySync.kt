// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.sync

import android.content.Context
import android.util.AtomicFile
import app.caimack.R
import app.caimack.api.Track
import app.caimack.playback.Downloads
import app.caimack.playback.LibraryAudio
import app.caimack.session.Server
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.*
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

enum class SyncOutcome { SUCCESS, RETRY, UNAUTHORIZED, CONFLICT, PAUSED, BUSY, INACTIVE, INVALID }
private class SyncHttpError(val code: Int, message: String) : IOException(message)

internal class VectorRequest(source: HttpUrl, private val version: String) {
    val request = Request.Builder()
        .url(source.newBuilder().addQueryParameter("version", version).build())
        // Compression proxies can rewrite the ETag for encoded representations.
        .header("Accept-Encoding", "identity")
        .build()

    fun matches(response: Response) = response.code == 200 && response.header("ETag") == "\"$version\""
}

@OptIn(ExperimentalSerializationApi::class)
class LibrarySync(
    private val context: Context,
    val store: SyncStore,
    private val server: Server,
    private val downloads: () -> Downloads,
    private val baseClient: () -> OkHttpClient,
) {
    val network = LocalNetwork(context, server)
    private val running = Mutex()
    @Volatile private var work: Job? = null
    @Volatile private var currentCall: Call? = null

    fun pause() {
        store.paused = true
        work?.cancel()
        currentCall?.cancel()
        store.status.update { it.copy(message = context.getString(R.string.sync_paused)) }
    }

    suspend fun run(includeVectors: Boolean = false, activityOnly: Boolean = false): SyncOutcome = withContext(Dispatchers.IO) {
        if (store.paused) return@withContext SyncOutcome.PAUSED
        if (!app.caimack.ui.localNetworkGranted(context)) {
            store.status.update { it.copy(message = context.getString(R.string.auth_local_network_denied)) }
            return@withContext SyncOutcome.UNAUTHORIZED
        }
        if (!store.active) return@withContext SyncOutcome.INACTIVE
        if (!running.tryLock()) return@withContext SyncOutcome.BUSY
        work = currentCoroutineContext().job
        var client: OkHttpClient? = null
        store.status.update { it.copy(running = true, message = null, bytes = 0, totalBytes = 0) }
        try {
            checkActive()
            val owner = checkNotNull(store.downloadOwner)
            client = network.client(baseClient())
            uploadActions(client)
            if (activityOnly) return@withContext SyncOutcome.SUCCESS
            var incomplete = syncSnapshot(client, owner, includeVectors)
            val pending = store.pending()
            if (pending.isNotEmpty()) {
                uploadActions(client)
                if (pending.any { it.kind != "signal" && it.kind != "history" })
                    incomplete = syncSnapshot(client, owner, includeVectors)
            }
            checkActive()
            store.finish()
            if (incomplete) store.status.update { it.copy(message = context.getString(R.string.sync_metadata_incomplete)) }
            SyncOutcome.SUCCESS
        } catch (error: CancellationException) {
            store.status.update { it.copy(message = context.getString(R.string.sync_paused)) }
            throw error
        } catch (error: Exception) {
            android.util.Log.w("CaimackSync", "Synchronization interrupted", error)
            store.status.update {
                it.copy(message = if (store.paused) context.getString(R.string.sync_paused) else error.message ?: error.javaClass.simpleName)
            }
            when {
                store.paused -> SyncOutcome.PAUSED
                error is SyncHttpError && error.code in listOf(401, 403) -> SyncOutcome.UNAUTHORIZED
                error is SyncHttpError && error.code in listOf(409, 412) -> SyncOutcome.CONFLICT
                error is IOException -> SyncOutcome.RETRY
                else -> SyncOutcome.INVALID
            }
        } finally {
            currentCall?.cancel()
            currentCall = null
            client?.dispatcher?.cancelAll()
            client?.connectionPool?.evictAll()
            work = null
            store.status.update { it.copy(running = false) }
            running.unlock()
        }
    }

    private suspend fun syncSnapshot(client: OkHttpClient, owner: String, includeVectors: Boolean): Boolean {
        val snapshot = execute(client, Request.Builder().url(url("api/sync/snapshot")).build()).use {
            SnapshotJson(store.json).read(it.body.byteStream())
        }
        val tracks = store.json.decodeFromJsonElement<List<Track>>(snapshot.getValue("tracks")).associateBy { it.id }
        val files = snapshot.objects("files").map { file ->
            val id = file.string("id")
            val version = file.string("fileHash")
            val size = file.getValue("size").jsonPrimitive.long
            require(version.isNotEmpty() && size > 0) { "Incomplete audio manifest" }
            val source = url("api/sync/tracks/$id/audio").newBuilder().addQueryParameter("version", version).build()
            LibraryAudio(tracks.getValue(id), source, version, size)
        }
        checkActive()
        store.accept(snapshot)
        store.updateIndex { it.copy(files = it.files.filterKeys { id -> id in tracks }) }
        val library = withContext(Dispatchers.Main) { downloads().library }
        library.sync({ required -> store.status.update { it.copy(reserveBytes = required) } }, owner, files, client, { store.active && !store.paused && store.downloadOwner == owner }) { count, bytes, total ->
            store.status.update { it.copy(completed = count, bytes = bytes, totalBytes = total) }
        }
        // Existing exports stay in the user's folder. Playback can now use the private copies.
        store.updateIndex { it.copy(files = emptyMap()) }
        checkActive()
        var incomplete = syncAssets(client, snapshot)
        if (includeVectors) try {
            syncVectors(client, snapshot.string("vectorVersion"))
        } catch (_: IOException) {
            checkActive()
            incomplete = true
        }
        return incomplete
    }

    private suspend fun checkActive() {
        currentCoroutineContext().ensureActive()
        if (store.paused || !store.active) throw CancellationException("Sync stopped")
    }

    private fun url(path: String) = server.resolve(path) ?: throw IOException("No server address")

    private suspend fun execute(
        client: OkHttpClient,
        request: Request,
        allowPreconditionFailed: Boolean = false,
    ): Response {
        checkActive()
        val call = client.newCall(request)
        currentCall = call
        checkActive()
        val response = call.execute()
        if (!response.isSuccessful && !(allowPreconditionFailed && response.code == 412)) {
            val code = response.code
            response.close()
            throw SyncHttpError(code, if (code == 401) context.getString(R.string.sync_sign_in_again) else "Sync HTTP $code")
        }
        return response
    }

    private suspend fun uploadActions(client: OkHttpClient) {
        val snapshot = store.snapshot ?: return
        while (true) {
            checkActive()
            val batch = store.pending().take(100)
            if (batch.isEmpty()) return
            val payload = buildJsonObject {
                put("serverId", snapshot.string("serverId"))
                put("userId", store.boundUser)
                put("actions", store.json.encodeToJsonElement(batch))
            }
            val request = Request.Builder().url(url("api/sync/actions"))
                .post(payload.toString().toRequestBody("application/json".toMediaType())).build()
            val result = execute(client, request).use {
                store.json.decodeFromStream<JsonObject>(it.body.byteStream()).actionResults()
            }
            checkActive()
            store.acknowledge(result, batch)
        }
    }

    private suspend fun syncAssets(client: OkHttpClient, snapshot: JsonObject): Boolean {
        var incomplete = false
        val desired = snapshot.objects("assets").associate { it.string("path") to it.string("version") }
        val previous = store.index.assets
        val saved = previous.toMutableMap()
        var changed = false
        try {
            for ((path, version) in desired) {
                checkActive()
                val target = store.assetFile(path, version)
                if (previous[path] == version && target.isFile) continue
                try {
                    execute(client, Request.Builder().url(url(path)).build()).use { save(it, AtomicFile(target)) }
                } catch (_: IOException) {
                    checkActive()
                    incomplete = true
                    continue
                }
                saved[path] = version
                changed = true
            }
            saved.keys.retainAll(desired.keys)
        } finally {
            if (saved != previous) {
                store.updateIndex { it.copy(assets = saved) }
                // Old assets can still belong to an archived generation. Reconcile on explicit cleanup.
                changed = true
            }
            if (changed) store.artworkRevision.update { it + 1 }
        }
        return incomplete
    }

    private suspend fun syncVectors(client: OkHttpClient, version: String) {
        if (version.isEmpty() || (store.index.vectorVersion == version && store.vectorFile.baseFile.isFile)) return
        val vectors = VectorRequest(url("api/sync/vectors"), version)
        execute(client, vectors.request, allowPreconditionFailed = true).use { response ->
            // Retry with the next snapshot if the server cannot confirm this version.
            if (!vectors.matches(response)) return
            save(response, store.vectorFile)
        }
        store.updateIndex { it.copy(vectorVersion = version) }
    }

    private suspend fun save(response: Response, file: AtomicFile) {
        val output = file.startWrite()
        try {
            response.body.byteStream().use { input ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    checkActive()
                    val count = input.read(buffer)
                    if (count == -1) break
                    output.write(buffer, 0, count)
                }
            }
            checkActive()
            file.finishWrite(output)
        } catch (error: Throwable) {
            file.failWrite(output)
            throw error
        }
    }
}

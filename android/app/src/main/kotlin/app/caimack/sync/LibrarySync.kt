// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.sync

import android.content.Context
import android.util.AtomicFile
import app.caimack.R
import app.caimack.api.Track
import app.caimack.api.User
import app.caimack.playback.Downloads
import app.caimack.playback.LibraryAudio
import app.caimack.session.Server
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLException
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
import okhttp3.EventListener
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

enum class SyncOutcome { SUCCESS, RETRY, UNAUTHORIZED, CONFLICT, PAUSED, BUSY, INACTIVE, INVALID }
private class UpdateRequired : IOException()
internal class SpaceRequired : IOException()
internal const val SYNC_RESERVE_BYTES = 32L * 1024 * 1024

internal class VectorRequest(source: HttpUrl, private val version: String) {
    val request = Request.Builder()
        .url(source.newBuilder().addQueryParameter("version", version).build())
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
    private val onAccepted: () -> Unit = {},
    private val baseClient: () -> OkHttpClient,
) {
    val network = LocalNetwork(context, server)
    private val running = Mutex()
    @Volatile private var pass: Pass? = null
    private data class Candidate(val owner: String, val data: JsonObject)
    @Volatile private var staged: Candidate? = null
    private var lastSweep = 0L
    private var sweptOwner: String? = null

    fun stop() {
        staged = null
        pass?.cancel()
        store.status.update { it.copy(estimate = null) }
    }

    suspend fun awaitStopped() {
        running.lock()
        running.unlock()
    }

    fun pause() {
        store.paused = true
        stop()
        message(R.string.sync_paused)
    }

    fun confirm(accept: Boolean): Boolean {
        if (!accept || !store.active || staged?.owner != store.downloadOwner || store.status.value.estimate == null) {
            pause()
            return false
        }
        store.confirmedTransfer = true
        store.status.update { it.copy(estimate = null) }
        return true
    }

    private fun message(resource: Int) = store.status.update { it.copy(message = context.getString(resource)) }

    suspend fun run(
        includeVectors: Boolean = false,
        activityOnly: Boolean = false,
        repair: Boolean = false,
        manual: Boolean = false,
    ): SyncOutcome = withContext(Dispatchers.IO) {
        if (!store.active) return@withContext SyncOutcome.INACTIVE
        if (store.paused) return@withContext SyncOutcome.PAUSED
        if (!running.tryLock()) return@withContext SyncOutcome.BUSY
        var operation: Pass? = null
        try {
            val owner = store.downloadOwner ?: return@withContext SyncOutcome.INACTIVE
            val pending = store.pending()
            if (activityOnly && pending.isEmpty()) return@withContext SyncOutcome.SUCCESS
            if (!manual && !repair && store.retryAt > System.currentTimeMillis()) return@withContext SyncOutcome.RETRY
            val route = network.route(store.policy())
            val onlyActions = activityOnly || route.level == TransferLevel.ACTIONS
            if (onlyActions && pending.isEmpty()) {
                message(R.string.sync_wait_network)
                return@withContext SyncOutcome.SUCCESS
            }
            store.status.update { it.copy(running = true, message = null, bytes = 0, totalBytes = 0) }
            val run = Pass(owner, checkNotNull(store.boundUser), route, currentCoroutineContext().job)
            operation = run
            pass = run
            route.observe { run.disconnect() }.use {
                run.open()
                val result = run.exchange(pending, onlyActions, repair, manual, includeVectors)
                store.resetRetry()
                return@withContext result
            }
        } catch (error: CancellationException) {
            message(if (store.paused) R.string.sync_paused else R.string.sync_wait_network)
            currentCoroutineContext().ensureActive()
            if (operation?.lost == true) return@withContext SyncOutcome.RETRY
            throw error
        } catch (error: Exception) {
            if (store.paused) return@withContext SyncOutcome.PAUSED
            if (!store.active) return@withContext SyncOutcome.INACTIVE
            val code = (error as? SyncHttpError)?.code
            val (reason, outcome) = when {
                operation?.lost == true || error is NetworkUnavailable -> R.string.sync_wait_network to SyncOutcome.RETRY
                error is app.caimack.session.LocalHttpPolicy.Denied ->
                    (if (error.disabled) R.string.auth_local_http_disabled else R.string.auth_non_local_http) to SyncOutcome.INVALID
                error is LocalAccessRequired -> R.string.auth_local_network_denied to SyncOutcome.UNAUTHORIZED
                error is WrongDestination || error is BindingMismatch -> R.string.sync_wrong_owner to SyncOutcome.INVALID
                error is UpdateRequired -> R.string.sync_update_server to SyncOutcome.INVALID
                error is SSLException -> R.string.sync_bad_certificate to SyncOutcome.INVALID
                error is SpaceRequired -> R.string.sync_space_low to SyncOutcome.INVALID
                code == 401 || code == 403 -> R.string.sync_sign_in_again to SyncOutcome.UNAUTHORIZED
                code == 409 || code == 412 -> R.string.sync_conflict to SyncOutcome.CONFLICT
                (code != null && code < 500 && code != 429 && code != 408) || error !is IOException ->
                    R.string.sync_invalid to SyncOutcome.INVALID
                else -> R.string.sync_retry to SyncOutcome.RETRY
            }
            if (outcome == SyncOutcome.RETRY && reason != R.string.sync_wait_network)
                store.retry((error as? SyncHttpError)?.retryAfter ?: 0L)
            val text = context.getString(reason)
            store.status.update { it.copy(message = if (code != null) "$text (HTTP $code)" else text) }
            outcome
        } finally {
            operation?.close()
            pass = null
            store.status.update { it.copy(running = false, reserveBytes = 0) }
            running.unlock()
        }
    }

    private inner class Pass(
        val owner: String,
        val user: String,
        val route: LocalNetwork.Route,
        private val job: Job,
    ) {
        private var connection: OkHttpClient? = null
        @Volatile var lost = false
        private val settings = store.status.value.updateVersion
        // Dispatcher.cancelAll() no longer sees a call once headers have been delivered.
        private val transfers = ConcurrentHashMap.newKeySet<Call>()

        fun open() {
            connection = route.client(baseClient(), user, ::active).newBuilder()
                .eventListener(object : EventListener() {
                    override fun callStart(call: Call) {
                        transfers.add(call)
                        if (!active()) call.cancel()
                    }

                    override fun callEnd(call: Call) { transfers.remove(call) }
                    override fun callFailed(call: Call, ioe: IOException) { transfers.remove(call) }
                }).build()
        }

        fun disconnect() {
            lost = true
            transfers.forEach { it.cancel() }
            connection?.dispatcher?.cancelAll()
        }

        fun cancel() {
            job.cancel()
            disconnect()
        }

        fun close() {
            connection?.dispatcher?.cancelAll()
            connection?.connectionPool?.evictAll()
        }

        private fun active(): Boolean = job.isActive && !lost && !store.paused && store.active &&
            store.downloadOwner == owner && settings == store.status.value.updateVersion

        private fun checkActive() {
            job.ensureActive()
            if (!active()) throw NetworkUnavailable()
        }

        private fun url(path: String) = server.resolve(path) ?: throw WrongDestination()

        private fun execute(request: Request): Response {
            checkActive()
            val response = checkNotNull(connection).newCall(request).execute()
            if (!response.isSuccessful) {
                response.use { throw SyncHttpError(it) }
            }
            return response
        }

        private fun read(url: HttpUrl): JsonObject = execute(Request.Builder().url(url).build()).use {
            SnapshotJson(store.json).read(ExportInput(it.body.byteStream()))
        }

        private fun status(): SyncVersions {
            message(R.string.sync_checking)
            return try {
                read(url("api/sync/status")).versions(user, store.serverId)
            } catch (error: SyncHttpError) {
                if (error.code != 404 && error.code != 405) throw error
                val identity = read(url("api/sync/identity")).versions(user, store.serverId, legacy = true)
                if (route.policy.remote) throw UpdateRequired()
                identity
            }
        }

        suspend fun exchange(
            pending: List<SyncAction>,
            onlyActions: Boolean,
            repair: Boolean,
            manual: Boolean,
            includeVectors: Boolean,
        ): SyncOutcome {
            val ids = pending.mapTo(hashSetOf()) { it.id }
            var retried = false
            while (true) {
                try {
                    var current = status()
                    val batch = store.pending().filter { it.id in ids }
                    if (batch.isNotEmpty()) {
                        message(R.string.sync_uploading)
                        uploadActions(current.server, batch)
                    }
                    if (onlyActions) {
                        checkActive()
                        store.checked(store.status.value.unfinished)
                        message(if (route.level == TransferLevel.ACTIONS) R.string.sync_wait_network else R.string.sync_actions_sent)
                        return SyncOutcome.SUCCESS
                    }
                    if (batch.isNotEmpty() && !current.legacy) current = status()
                    return reconcile(current, repair, manual, includeVectors)
                } catch (error: SyncHttpError) {
                    if (retried || (error.code != 409 && error.code != 412)) throw error
                    retried = true
                }
            }
        }

        private fun uploadActions(identity: String, actions: List<SyncAction>) {
            for (batch in actions.chunked(100)) {
                val payload = buildJsonObject {
                    put("serverId", identity)
                    put("userId", user)
                    put("actions", store.json.encodeToJsonElement(batch))
                }
                val request = Request.Builder().url(url("api/sync/actions"))
                    .post(payload.toString().toRequestBody("application/json".toMediaType())).build()
                val results = execute(request).use {
                    store.json.decodeFromStream<JsonObject>(ExportInput(it.body.byteStream(), 4L shl 20)).actionResults()
                }
                checkActive()
                store.acknowledge(results, batch)
            }
        }

        private fun snapshot(current: SyncVersions): JsonObject {
            val request = Request.Builder().url(url("api/sync/snapshot")).build()
            return execute(request).use { response ->
                val data = SnapshotJson(store.json).read(ExportInput(response.body.byteStream()))
                if (data.requiredText("serverId") != current.server ||
                    data.getValue("user").jsonObject.requiredText("id") != user) throw BindingMismatch()
                if (current.legacy) data else data.with(
                    "catalogRevision" to JsonPrimitive(response.header("X-Caimack-Catalog-Revision")),
                    "stateRevision" to JsonPrimitive(response.header("X-Caimack-State-Revision")),
                ).also { it.validateVersioned(user, current.server) }
            }
        }

        private suspend fun reconcile(
            current: SyncVersions,
            repair: Boolean,
            manual: Boolean,
            includeVectors: Boolean,
        ): SyncOutcome {
            val previous = store.snapshot
            val candidate = staged?.takeIf { it.owner == owner }?.data
            staged = null
            val full = repair || current.legacy || previous == null ||
                previous.string("catalogRevision") != current.catalog || previous.string("stateRevision").isEmpty()
            val data = when {
                full && candidate != null && !store.awaitingState() &&
                    candidate.string("catalogRevision") == current.catalog && candidate.string("stateRevision") == current.state ->
                    candidate
                full -> snapshot(current)
                previous.string("stateRevision") != current.state || store.awaitingState() -> {
                    val source = url("api/sync/state").newBuilder().addQueryParameter("catalogRevision", current.catalog).build()
                    previous.replaceState(read(source), user)
                }
                else -> previous
            }
            checkActive()
            val catalog = data.string("catalogRevision")
            val state = data.string("stateRevision")
            val index = store.index
            val vectors = includeVectors || index.vectorsRequested
            val vectorVersion = data.string("vectorVersion")
            val needVectors = vectors && vectorVersion.isNotEmpty() &&
                (index.vectorVersion != vectorVersion || store.vectorFile.baseFile.length() <= 0)
            val changed = data !== previous || catalog != index.catalog || state != index.state
            if (!changed && !manual && !repair && !needVectors && store.status.value.unfinished == 0 &&
                sweptOwner == owner && android.os.SystemClock.elapsedRealtime() - lastSweep < 60 * 60_000L
            ) {
                store.checked(0)
                store.status.update { it.copy(message = null) }
                return SyncOutcome.SUCCESS
            }

            store.json.decodeFromJsonElement<User>(data.getValue("user"))
            val tracks = store.json.decodeFromJsonElement<List<Track>>(data.getValue("tracks")).associateBy { it.id }
            val identifier = Regex("[a-zA-Z0-9_-]+")
            val files = data.objects("files").map { file ->
                val id = file.requiredText("id")
                val version = file.requiredText("fileHash")
                val size = file.getValue("size").jsonPrimitive.long
                require(size > 0 && id.matches(identifier))
                val source = url("api/sync/tracks/$id/audio").newBuilder().addQueryParameter("version", version).build()
                LibraryAudio(tracks.getValue(id), source, version, size)
            }
            val manager = withContext(Dispatchers.Main) { downloads() }
            val library = manager.library
            val plan = library.plan(owner, files, repair, manager::selected, ::active)
            val desired = data.objects("assets").associate { it.string("path") to it.string("version") }
            val missing = desired.filter { (path, version) ->
                index.assets[path] != version || store.assetFile(path, version).length() <= 0
            }
            val extras = missing.size + if (needVectors) 1 else 0
            checkActive()
            if (route.policy.remote && plan.count > 0 && !store.confirmedTransfer) {
                val estimate = SyncEstimate(plan.count, plan.bytes, context.filesDir.usableSpace)
                staged = Candidate(owner, data)
                store.paused = true
                store.status.update { it.copy(estimate = estimate, message = context.getString(R.string.sync_confirm_needed)) }
                return SyncOutcome.PAUSED
            }
            if (plan.bytes > 0 && context.filesDir.usableSpace - SYNC_RESERVE_BYTES < plan.bytes) throw SpaceRequired()
            checkActive()
            manager.retainOriginals(owner, plan.reused)
            if (data !== previous) {
                store.accept(data, ::checkActive)
                checkActive()
                onAccepted()
            }
            checkActive()
            val outstanding = plan.count + extras
            val updating = changed || outstanding != 0 || store.status.value.unfinished > 0
            store.checked(outstanding)
            store.updateIndex { it.copy(files = it.files.filterKeys { id -> id in tracks }, vectorsRequested = needVectors) }
            store.status.update { it.copy(total = files.size, completed = files.size - plan.count) }
            if (outstanding > 0) message(R.string.sync_downloading)
            // Only a full manifest can change the catalog revision. If its reconciliation was
            // interrupted, a later state refresh still uses that same validated list of files.
            val prune = full || index.catalog != catalog
            if (plan.count > 0 || prune) {
                library.sync(
                    { required -> store.status.update { it.copy(reserveBytes = required) } },
                    owner, files, checkNotNull(connection), plan, prune, current.legacy, ::active,
                ) { count, bytes, total ->
                    store.status.update { it.copy(completed = count, bytes = bytes, totalBytes = total) }
                    val remaining = files.size - count + extras
                    if (remaining != store.status.value.unfinished) store.unfinished(remaining)
                }
            }
            checkActive()
            // Existing SAF exports stay in the user's folder.
            store.updateIndex { it.copy(files = emptyMap()) }
            var incomplete = syncAssets(desired, missing, current.legacy)
            if (needVectors) {
                try {
                    syncVectors(vectorVersion)
                    store.unfinished(store.status.value.unfinished - 1)
                } catch (error: IOException) {
                    if (!current.legacy || error is SyncHttpError && error.code != 412) throw error
                    incomplete = true
                }
            }
            checkActive()
            if (incomplete) {
                // Older servers can omit the vector ETag. Keep the pending work for the next local pass.
                message(R.string.sync_metadata_incomplete)
                return SyncOutcome.SUCCESS
            }
            store.updateIndex { it.copy(catalog = catalog, state = state, vectorsRequested = false) }
            if (updating) store.finish() else store.status.update { it.copy(message = null) }
            lastSweep = android.os.SystemClock.elapsedRealtime()
            sweptOwner = owner
            return SyncOutcome.SUCCESS
        }

        private fun syncAssets(desired: Map<String, String>, missing: Map<String, String>, legacy: Boolean): Boolean {
            var incomplete = false
            val previous = store.index.assets
            val saved = previous.toMutableMap()
            try {
                for ((path, version) in missing) {
                    checkActive()
                    val target = store.assetFile(path, version)
                    try {
                        execute(Request.Builder().url(url(path)).build()).use { save(it, AtomicFile(target)) }
                    } catch (error: SyncHttpError) {
                        if (!legacy || error.code != 404) throw error
                        incomplete = true
                        continue
                    }
                    saved[path] = version
                    store.unfinished(store.status.value.unfinished - 1)
                }
                saved.keys.retainAll(desired.keys)
            } finally {
                if (active() && saved != previous) store.updateIndex { it.copy(assets = saved) }
                if (missing.isNotEmpty() || saved != previous) store.artworkRevision.update { it + 1 }
            }
            return incomplete
        }

        private fun syncVectors(version: String) {
            val vectors = VectorRequest(url("api/sync/vectors"), version)
            execute(vectors.request).use { response ->
                if (!vectors.matches(response)) throw IOException("Different vector version")
                save(response, store.vectorFile)
            }
            store.updateIndex { it.copy(vectorVersion = version, vectorsRequested = false) }
        }

        private fun save(response: Response, file: AtomicFile) {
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
                if (output.channel.position() <= 0) throw IOException("Empty offline file")
                file.finishWrite(output)
            } catch (error: Throwable) {
                file.failWrite(output)
                throw error
            }
        }
    }
}

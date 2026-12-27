// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.sync

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import app.caimack.R
import app.caimack.api.Lyrics
import app.caimack.api.Track
import app.caimack.api.User
import app.caimack.session.Server
import app.caimack.storage.sha256
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.Serializable
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.*

internal fun JsonObject.string(key: String): String =
    (get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()

internal fun JsonObject.objects(key: String): List<JsonObject> =
    (get(key) as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }

internal fun JsonObject.with(vararg values: Pair<String, JsonElement>): JsonObject =
    JsonObject(this + values)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class SyncAction(
    // Re-evaluating clock/random defaults when serializing can change a retry's payload.
    @EncodeDefault val id: String = UUID.randomUUID().toString(),
    val kind: String,
    val entityId: String? = null,
    @EncodeDefault val occurredAt: String = Instant.now().toString(),
    val payload: JsonObject,
)

@Serializable
data class SyncedFile(
    val uri: String,
    val relativePath: String,
    val audioVersion: String,
    val fileHash: String,
    val prefixBytes: Long,
    val suffixBytes: Long,
    val payloadSize: Long,
    val metadataKey: String = "",
    val companions: List<String> = emptyList(),
) {
    val sizeBytes: Long get() = prefixBytes + payloadSize + suffixBytes
}

@Serializable
data class FileIndex(
    val files: Map<String, SyncedFile> = emptyMap(),
    val assets: Map<String, String> = emptyMap(),
    val vectorVersion: String = "",
    val catalog: String? = null,
    val state: String? = null,
    val vectorsRequested: Boolean = false,
)

data class SyncEstimate(val count: Int, val bytes: Long, val freeBytes: Long)

data class SyncStatus(
    val enabled: Boolean = false,
    val running: Boolean = false,
    val completed: Int = 0,
    val total: Int = 0,
    val bytes: Long = 0,
    val totalBytes: Long = 0,
    val pending: Int = 0,
    val rejected: Int = 0,
    val message: String? = null,
    val lastSync: Long = 0,
    val lastCheck: Long = 0,
    val unfinished: Int = 0,
    val estimate: SyncEstimate? = null,
    val paused: Boolean = false,
    val updateVersion: Long = 0,
    val reserveBytes: Long = 0,
)

/** Private metadata and action log. The old document index is used during migration. */
@OptIn(ExperimentalSerializationApi::class)
class SyncStore(private val context: Context, val json: Json, private val server: Server, deferLoad: Boolean = false) {
    val catalogRevision = MutableStateFlow(0L)
    val artworkRevision = MutableStateFlow(0L)
    private var tracksRevision = -1L
    private var cachedAvailability = emptySet<String>()
    private var cachedTracks = emptyList<Track>()
    private var sourceRevision = 0L
    private var viewRevision = -1L
    private var projectedCatalog: CatalogView? = null
    private var decodedRevision = -1L
    private var decodedTracks = emptyList<Track>()
    private fun catalogChanged(metadata: Boolean = false) {
        if (metadata) sourceRevision++
        catalogRevision.update { it + 1 }
    }
    private val prefs = context.getSharedPreferences("library-sync", Context.MODE_PRIVATE)
    val directory = File(context.filesDir, "library-sync")
    private val snapshotFile = AtomicFile(File(directory, "snapshot.json"))
    private val indexFile = AtomicFile(File(directory, "files.json"))
    internal val vectorFile = AtomicFile(File(directory, "vectors.json"))
    private val actionsFile = AtomicFile(File(directory, "actions.json"))
    private val confirmedFile = AtomicFile(File(directory, "confirmed.json"))
    private val rejectedFile = AtomicFile(File(directory, "rejected.json"))
    private val unreadable = mutableSetOf<AtomicFile>()
    private fun damagedJournal() = unreadable.any { it == actionsFile || it == confirmedFile || it == rejectedFile }

    private fun checkJournals() {
        if (damagedJournal())
            throw IOException("Cannot modify damaged sync journal")
    }

    private inline fun <T> recover(file: AtomicFile, decode: () -> T): T? {
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return null
        return try {
            decode()
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            unreadable.add(file)
            preserveDamaged(file.baseFile)
            null
        }
    }

    @Volatile var snapshot: JsonObject? = null
        private set
    val recommendationsEnabled: Boolean
        get() = snapshot?.get("recommendationsEnabled")?.jsonPrimitive?.booleanOrNull ?: false

    @Volatile var index = FileIndex()
        private set
    private var actions = emptyList<SyncAction>()
    private var confirmed = emptyList<SyncAction>()
    private var rejected = emptyList<JsonObject>()
    @Volatile private var signedIn: String? = null
    @Volatile private var ownerKey: String? = null
    val status = MutableStateFlow(SyncStatus())
    val enabledState = MutableStateFlow(false)
    private var initialized = false

    init { if (!deferLoad) initialize() }

    @Synchronized internal fun initialize() {
        if (initialized) return
        directory.mkdirs()
        ownerKey = boundAddress?.let { address -> boundUser?.let { owner(address, it) } }
        snapshot = recover(snapshotFile) {
            snapshotFile.openRead().use { SnapshotJson(json).read(it) }.also {
                validate(it)
                json.decodeFromJsonElement<User>(it.getValue("user"))
                decodedTracks = json.decodeFromJsonElement<List<Track>>(it.getValue("tracks"))
            }
        }
        index = read(indexFile) ?: FileIndex()
        actions = read(actionsFile) ?: emptyList()
        confirmed = read(confirmedFile) ?: emptyList()
        rejected = read(rejectedFile) ?: emptyList()
        status.value = SyncStatus(
            enabled = enabled,
            message = unreadable.takeIf { it.isNotEmpty() }?.joinToString { it.baseFile.name },
            pending = actions.size, rejected = rejected.size,
            completed = index.files.size, total = decodedTracks.size,
            lastSync = prefs.getLong("lastSync", 0),
            lastCheck = prefs.getLong("lastCheck", 0),
            unfinished = prefs.getInt("unfinished", 0),
            paused = paused,
        )
        enabledState.value = enabled
        initialized = true
        catalogChanged(metadata = true)
    }

    val enabled
        get() = prefs.getBoolean("enabled", false)

    var paused: Boolean
        get() = prefs.getBoolean("paused", false)
        set(value) {
            prefs.edit().putBoolean("paused", value).commit()
            status.update { it.copy(paused = value) }
        }

    internal fun policy(user: String? = boundUser): SyncPolicy {
        val key = owner(server.url.value?.toString() ?: return SyncPolicy(), user ?: return SyncPolicy())
        return SyncPolicy(
            remote = prefs.getBoolean("remote:$key", false) && server.url.value?.isHttps == true,
            metered = TransferLevel.entries.getOrNull(prefs.getInt("metered:$key", 0)) ?: TransferLevel.BLOCKED,
            roaming = prefs.getBoolean("roaming:$key", false),
        )
    }

    internal fun setPolicy(user: String, policy: SyncPolicy) {
        val url = server.url.value ?: return
        require(!policy.remote || url.isHttps)
        val key = owner(url.toString(), user)
        prefs.edit().putBoolean("remote:$key", policy.remote).putInt("metered:$key", policy.metered.ordinal)
            .putBoolean("roaming:$key", policy.roaming).apply()
        status.update { it.copy(updateVersion = it.updateVersion + 1, estimate = null) }
    }

    internal val serverId: String? get() = snapshot?.string("serverId") ?: prefs.getString("serverId", null)

    internal var confirmedTransfer: Boolean
        get() = prefs.getBoolean("transfer:$downloadOwner", false)
        set(value) { prefs.edit().putBoolean("transfer:$downloadOwner", value).commit() }

    internal val retryAt: Long get() = prefs.getLong("retryAt", 0)

    internal fun retry(minimum: Long) {
        val attempts = prefs.getInt("attempts", 0)
        val now = System.currentTimeMillis()
        val delay = retryDelay(attempts, minimum).coerceAtMost(Long.MAX_VALUE - now)
        prefs.edit().putLong("retryAt", now + delay).putInt("attempts", attempts + 1).apply()
    }

    internal fun resetRetry() {
        if (retryAt != 0L) prefs.edit().remove("attempts").remove("retryAt").apply()
    }

    internal fun checked(unfinished: Int) {
        val now = System.currentTimeMillis()
        prefs.edit().putLong("lastCheck", now).putInt("unfinished", unfinished).apply()
        status.update { it.copy(lastCheck = now, unfinished = unfinished) }
    }

    internal fun unfinished(count: Int) {
        prefs.edit().putInt("unfinished", count).apply()
        status.update { it.copy(unfinished = count) }
    }

    val boundAddress
        get() = prefs.getString("address", null)

    val boundUser
        get() = prefs.getString("user", null)

    internal val downloadOwner: String?
        get() = ownerKey.takeIf {
            signedIn != null && signedIn == boundUser && server.url.value?.toString() == boundAddress &&
                !prefs.getBoolean("signedOut", false)
        }

    val active: Boolean get() = enabled && downloadOwner != null

    fun session(user: User?) {
        if (signedIn == user?.id) return
        signedIn = user?.id
        catalogChanged()
    }

    fun offlineUser(): User? {
        if (
            !enabled ||
                server.url.value?.toString() != boundAddress ||
                prefs.getBoolean("signedOut", false)
        )
            return null
        return snapshot?.get("user")?.let { json.decodeFromJsonElement<User>(it) }
    }

    fun logout() {
        signedIn = null
        prefs.edit().putBoolean("signedOut", true).commit()
        catalogChanged()
    }

    fun login(user: User) {
        signedIn = user.id
        prefs.edit().putBoolean("signedOut", false).commit()
        catalogChanged()
    }

    @Synchronized
    fun configure(user: User) {
        checkJournals()
        val address = server.url.value?.toString() ?: throw IOException("No server address")
        if (boundUser != user.id || boundAddress != address) {
            check(!status.value.running) { context.getString(R.string.sync_change_while_running) }
            if (actions.isNotEmpty() || confirmed.isNotEmpty())
                throw IOException(context.getString(R.string.sync_pending_before_change))
            val archive =
                File(directory, "archive-${System.currentTimeMillis()}").apply { mkdirs() }
            val files = listOf(
                    snapshotFile,
                    indexFile,
                    actionsFile,
                    confirmedFile,
                    rejectedFile,
                    AtomicFile(File(directory, "transfer.json")),
                    AtomicFile(File(directory, "creating.json")),
                )
            // A failed copy must leave every live file in place.
            files.forEach { file ->
                if (file.baseFile.exists()) file.baseFile.copyTo(File(archive, file.baseFile.name))
            }
            ownerKey?.let { File(archive, "owner").writeText(it) }
            files.forEach { it.delete() }
            vectorFile.delete()
            snapshot = null
            index = FileIndex()
            actions = emptyList()
            confirmed = emptyList()
            rejected = emptyList()
            resetRetry()
            prefs.edit().remove("serverId").remove("lastCheck").remove("lastSync").remove("unfinished")
                .remove("paused").commit()
            status.value = SyncStatus(enabled = enabled)
        }
        prefs
            .edit()
            .remove("folder")
            .putString("address", address)
            .putString("user", user.id)
            .putBoolean("signedOut", false)
            .commit()
        ownerKey = owner(address, user.id)
        signedIn = user.id
        catalogChanged(metadata = true)
        status.value =
            status.value.copy(
                completed = index.files.size,
                total = snapshot?.objects("tracks")?.size ?: 0,
            )
    }

    private fun archives() = directory.listFiles().orEmpty().filter {
        it.isDirectory && it.name.matches(Regex("archive-[0-9]+"))
    }

    private fun archiveOwner(folder: File): String? =
        runCatching { File(folder, "owner").readText() }.getOrNull()?.takeIf { it.matches(Regex("[a-f0-9]{64}")) }

    @Synchronized internal fun archivedOwners(): Set<String> {
        val current = downloadOwner ?: return emptySet()
        if (snapshot == null || status.value.running || unreadable.isNotEmpty()) return emptySet()
        return archives().mapNotNullTo(hashSetOf(), ::archiveOwner) - current
    }

    /** Only replaceable snapshots and artwork are candidates. Keep export indexes and every journal. */
    @Synchronized internal fun reclaimable(): List<File> {
        if (snapshot == null || downloadOwner == null || status.value.running || unreadable.isNotEmpty()) return emptyList()
        val referenced = index.assets.mapTo(hashSetOf()) { (path, version) -> assetFile(path, version).name }
        val candidates = mutableListOf<File>()
        for (folder in archives()) {
            val files = File(folder, "files.json")
            val archived = try {
                if (files.exists()) json.decodeFromString<FileIndex>(files.readText()) else FileIndex()
            } catch (_: Exception) { return emptyList() }
            val pending = File(folder, "actions.json")
            val clean = try {
                !pending.exists() || json.decodeFromString<List<SyncAction>>(pending.readText()).isEmpty()
            } catch (_: Exception) { false }
            if (archiveOwner(folder) == null || !clean || archived.files.isNotEmpty()) {
                archived.assets.forEach { (path, version) -> referenced += assetFile(path, version).name }
                continue
            }
            candidates += listOf(files, File(folder, "snapshot.json")).filter { it.isFile }
        }
        candidates += directory.listFiles().orEmpty().filter {
            it.isFile && it.name.matches(Regex("asset-[a-f0-9]{64}-[A-Za-z0-9_-]+")) && it.name !in referenced
        }
        return candidates
    }

    @Synchronized internal fun clearUnused(owner: String) {
        if (owner != downloadOwner) return
        reclaimable().forEach { it.delete() }
        artworkRevision.update { it + 1 }
    }

    fun enable(value: Boolean) {
        if (value && downloadOwner == null)
            throw IOException(context.getString(R.string.sync_sign_in_again))
        prefs.edit().putBoolean("enabled", value).commit()
        catalogChanged()
        enabledState.value = value
        status.value = status.value.copy(enabled = value, message = null, estimate = null)
    }

    @Synchronized
    fun enqueue(action: SyncAction): Boolean {
        checkJournals()
        if (!active || snapshot == null) return false
        return append(listOf(action), downloadOwner)
    }

    @Synchronized
    internal fun append(batch: List<SyncAction>, owner: String?): Boolean {
        if (owner == null || downloadOwner != owner || !active || snapshot == null) return false
        // The background writer can still use the per-account playback journal.
        // Explicit edits go through enqueue(), which must report a storage failure.
        if (damagedJournal()) return false
        val updated = actions + batch
        write(
            actionsFile,
            updated,
        ) // persist before acknowledging optimistic UI
        actions = updated
        if (batch.any { it.kind != "signal" }) catalogChanged(metadata = true)
        status.value = status.value.copy(pending = actions.size)
        return true
    }

    @Synchronized fun pending(): List<SyncAction> = actions.toList()

    @Synchronized fun awaitingState() = confirmed.isNotEmpty()

    @Synchronized fun edits(): List<SyncAction> = (confirmed + actions).distinctBy { it.id }

    @Synchronized
    fun rejectionMessages(): String =
        rejected.takeLast(5).joinToString("\n") { it.string("message") }

    @Synchronized
    fun acknowledge(results: List<JsonObject>, batch: List<SyncAction> = actions.take(100)) {
        checkJournals()
        val accepted = checkedReplies(batch, results).keys
        val failures =
            results
                .filter { it.string("status") == "rejected" }
                .map { result ->
                    result.with(
                        "action" to
                            (actions
                                .find { it.id == result.string("id") }
                                ?.let { json.encodeToJsonElement(it) } ?: JsonNull)
                    )
                }
        // Write failures first. Replaying after a crash is harmless and retains
        // the reason for a rejected edit instead of silently dropping it.
        rejected = (rejected + failures).distinctBy { it.string("id") }
        write(rejectedFile, rejected)
        confirmed =
            (confirmed +
                    actions.filter { action ->
                        action.kind != "signal" && results.any {
                            it.string("id") == action.id && it.string("status") == "applied"
                        }
                    })
                .distinctBy { it.id }
        write(confirmedFile, confirmed)
        val updated = actions.filter { it.id !in accepted }
        write(actionsFile, updated)
        actions = updated
        if (batch.any { it.kind != "signal" }) catalogChanged(metadata = true)
        status.value = status.value.copy(pending = actions.size, rejected = rejected.size)
    }

    @Synchronized
    fun accept(value: JsonObject, checkOwner: () -> Unit = {}) {
        checkJournals()
        validate(value)
        checkOwner()
        write(snapshotFile, value, checkOwner)
        snapshot = value
        prefs.edit().putString("serverId", value.string("serverId")).commit()
        unreadable.remove(snapshotFile)
        confirmedFile.delete()
        confirmed = emptyList()
        catalogChanged(metadata = true)
        status.value = status.value.copy(total = value.objects("tracks").size)
    }

    private fun validate(value: JsonObject) {
        require(value["protocol"]?.jsonPrimitive?.int == 1) { "Unsupported sync protocol" }
        require(value["user"]?.jsonObject?.string("id") == boundUser) { "Different sync account" }
        val prior = serverId
        require(prior.isNullOrEmpty() || prior == value.string("serverId")) {
            "Different sync server"
        }
        require(
            value.string("serverId").isNotEmpty() &&
                value["tracks"] is JsonArray &&
                value["files"] is JsonArray
        ) {
            "Incomplete library manifest"
        }
        if (value.containsKey("catalogRevision") || value.containsKey("stateRevision"))
            value.validateVersioned(checkNotNull(boundUser), value.string("serverId"))
        value.validateAssets()
        val tracks = value.objects("tracks").map { it.string("id") }.toSet()
        val files = value.objects("files").map { it.string("id") }.toSet()
        require(
            tracks == files &&
                "" !in tracks &&
                tracks.size == value.getValue("tracks").jsonArray.size &&
                files.size == value.getValue("files").jsonArray.size
        ) {
            "Incomplete library manifest"
        }
    }

    @Synchronized
    fun updateIndex(transform: (FileIndex) -> FileIndex) {
        val before = index
        val next = transform(before)
        if (next == before) return
        write(indexFile, next)
        index = next
        if (next.files != before.files) catalogChanged()
    }

    fun finish() {
        val now = System.currentTimeMillis()
        prefs.edit().putLong("lastSync", now).putInt("unfinished", 0).commit()
        status.value = status.value.copy(lastSync = now, message = null, unfinished = 0)
    }

    fun reportAvailable(count: Int) {
        if (active) status.update { if (it.running) it else it.copy(completed = count) }
    }

    fun audio(id: String, version: String? = null): Uri? {
        if (!active) return null
        val file = index.files[id] ?: return null
        return if (version == null || file.fileHash == version) Uri.parse(file.uri) else null
    }

    @Synchronized
    internal fun catalogIndex(): CatalogView? {
        if (!active) return null
        if (viewRevision != sourceRevision) {
            projectedCatalog = snapshot?.let { OfflineCatalog.project(it, edits()) }
            viewRevision = sourceRevision
        }
        return projectedCatalog
    }

    internal fun catalogView(): JsonObject? = catalogIndex()?.data

    /** The legacy index keeps previously exported audio playable while local downloads are prepared. */
    @Synchronized fun audioBytes(): Long = if (active) index.files.values.sumOf { it.sizeBytes } else 0L

    @Synchronized internal fun favorite(id: String): Boolean? =
        catalogIndex()?.byId?.get(id)?.get("isFavorite")?.jsonPrimitive?.booleanOrNull

    @Synchronized fun tracks(available: Set<String> = emptySet()): List<Track> {
        if (!active) return emptyList()
        val revision = catalogRevision.value
        if (tracksRevision != revision || cachedAvailability != available) {
            if (decodedRevision != sourceRevision) {
                decodedTracks = catalogView()?.get("tracks")?.let { json.decodeFromJsonElement<List<Track>>(it) }.orEmpty()
                decodedRevision = sourceRevision
            }
            cachedTracks = decodedTracks.filter { track -> track.id in index.files || track.id in available }
            cachedAvailability = available
            tracksRevision = revision
        }
        return cachedTracks
    }

    fun lyrics(id: String): Lyrics? = if (downloadOwner != null) {
        (snapshot?.get("lyrics") as? JsonObject)?.get(id)?.let { json.decodeFromJsonElement<Lyrics>(it) }
    } else null

    internal fun assetFile(path: String, version: String) = File(directory, "asset-${sha256(path)}-$version")

    fun asset(path: String): String? {
        if (downloadOwner == null) return null
        val resolved =
            if (path.startsWith("api/tracks/")) {
                val track =
                    snapshot?.objects("tracks")?.find {
                        it.string("id") == path.split('/').getOrNull(2)
                    }
                "api/albums/${track?.string("albumId")}/cover"
            } else path
        val version = index.assets[resolved] ?: return null
        return assetFile(resolved, version)
            .takeIf { it.isFile }
            ?.toURI()
            ?.toString()
    }

    private fun owner(address: String, user: String) = sha256("$address\n$user")

    private inline fun <reified T> read(file: AtomicFile): T? =
        recover(file) { file.openRead().use { json.decodeFromStream<T>(it) } }

    private inline fun <reified T> write(file: AtomicFile, value: T, beforeCommit: () -> Unit = {}) {
        val stream = file.startWrite()
        try {
            json.encodeToStream(value, stream)
            beforeCommit()
            file.finishWrite(stream)
        } catch (error: Throwable) {
            file.failWrite(stream)
            throw error
        }
    }
}

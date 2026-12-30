// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.session

import app.caimack.api.CaimackApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl
import retrofit2.HttpException

internal class ServerConfig(private val server: Server, private val api: CaimackApi) {
    data class Version(val address: HttpUrl, val version: String?)

    private val recommendations = MutableStateFlow(false)
    private val networkVersion = MutableStateFlow<Version?>(null)
    private val refreshLock = Mutex()
    private var loadedFrom: HttpUrl? = null

    val recommendationsEnabled = recommendations.asStateFlow()
    val version = networkVersion.asStateFlow()

    fun applyOffline(enabled: Boolean) {
        recommendations.value = enabled
    }

    suspend fun refresh() = refreshLock.withLock {
        val address = server.url.value ?: return@withLock
        if (address != loadedFrom) {
            recommendations.value = false
            networkVersion.value = null
        }
        try {
            val response = api.capabilities()
            val config = response.body() ?: throw HttpException(response)
            if (server.url.value != address) return@withLock
            loadedFrom = address
            recommendations.value = config.recommendationsEnabled
            // Offline sync can synthesize config. Only a network response identifies a server version.
            networkVersion.value = if (response.raw().networkResponse != null) {
                Version(address, config.version?.trim())
            } else null
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (server.url.value == address) networkVersion.value = null
            throw error
        }
    }
}

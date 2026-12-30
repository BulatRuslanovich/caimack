// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import app.caimack.session.Server
import app.caimack.session.SessionAuthenticator
import app.caimack.ui.localNetworkGranted
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.OkHttpClient

internal enum class TransferLevel { BLOCKED, ACTIONS, FULL }

internal data class SyncPolicy(
    val remote: Boolean = false,
    val metered: TransferLevel = TransferLevel.BLOCKED,
    val roaming: Boolean = false,
) {
    fun level(wifiOrEthernet: Boolean, cellular: Boolean, vpn: Boolean, unmetered: Boolean, notRoaming: Boolean): TransferLevel {
        if (!remote && (vpn || cellular || !wifiOrEthernet || !unmetered)) return TransferLevel.BLOCKED
        if ((cellular || !wifiOrEthernet) && !notRoaming && !roaming) return TransferLevel.BLOCKED
        return if (wifiOrEthernet && !cellular && unmetered) TransferLevel.FULL else metered
    }
}

internal class NetworkUnavailable : IOException("Waiting for an allowed network")
internal class LocalAccessRequired : IOException("Local network permission required")
internal class WrongDestination : IOException("The sync destination changed")

internal fun sameDestination(base: HttpUrl, url: HttpUrl): Boolean =
    url.scheme == base.scheme && url.host == base.host && url.port == base.port &&
        url.username.isEmpty() && url.password.isEmpty() &&
        url.encodedPath.startsWith(base.encodedPath.trimEnd('/') + "/api/") &&
        !Regex("%(2f|5c|2e)", RegexOption.IGNORE_CASE).containsMatchIn(url.encodedPath)

class LocalNetwork(private val context: Context, private val server: Server) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)

    // Playback and radio retain the existing transport availability semantics.
    @Suppress("DEPRECATION")
    fun available(): Boolean = connectivity.allNetworks.any { route ->
        val caps = connectivity.getNetworkCapabilities(route) ?: return@any false
        !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
            (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
    }

    private fun level(route: Network, policy: SyncPolicy): TransferLevel {
        if (!policy.remote && connectivity.activeNetwork?.let { connectivity.getNetworkCapabilities(it) }
                ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) return TransferLevel.BLOCKED
        val caps = connectivity.getNetworkCapabilities(route) ?: return TransferLevel.BLOCKED
        val vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        return policy.level(
            wifiOrEthernet = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
            cellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
            vpn = vpn,
            unmetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
            notRoaming = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING),
        )
    }

    internal inner class Route(
        val network: Network,
        val policy: SyncPolicy,
        val level: TransferLevel,
        private val target: HttpUrl,
    ) {
        fun valid(): Boolean = server.url.value == target &&
            (!policy.remote || connectivity.activeNetwork == network) &&
            this@LocalNetwork.level(network, policy) >= level

        fun observe(onChange: () -> Unit): AutoCloseable {
            fun listener() = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) { if (!valid()) onChange() }
                override fun onLost(network: Network) { if (!valid()) onChange() }
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    if (!valid()) onChange()
                }
            }
            val callback = listener()
            val local = if (policy.remote) null else listener()
            connectivity.registerDefaultNetworkCallback(callback)
            if (local != null) {
                try {
                    // A local server may be on a non-default Wi-Fi without internet access.
                    connectivity.registerNetworkCallback(android.net.NetworkRequest.Builder()
                        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                        .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET).build(), local)
                } catch (error: RuntimeException) {
                    connectivity.unregisterNetworkCallback(callback)
                    throw error
                }
            }
            return AutoCloseable {
                connectivity.unregisterNetworkCallback(callback)
                if (local != null) connectivity.unregisterNetworkCallback(local)
            }
        }

        fun client(base: OkHttpClient, user: String, active: () -> Boolean): OkHttpClient {
            fun guard() {
                if (!active() || !valid()) throw NetworkUnavailable()
            }
            fun destination(address: InetAddress) {
                if (!policy.remote && !isLocal(address)) throw NetworkUnavailable()
                if (isLocal(address) && !localNetworkGranted(context)) throw LocalAccessRequired()
            }
            val dns = Dns { host ->
                guard()
                if (host != target.host) throw WrongDestination()
                val addresses = if (policy.remote) Dns.SYSTEM.lookup(host) else network.getAllByName(host).toList()
                if (addresses.isEmpty()) throw NetworkUnavailable()
                addresses.onEach(::destination)
            }
            // OkHttp skips DNS for literals. Validate them before creating a socket.
            if (!policy.remote || app.caimack.session.LocalHttpPolicy.isLocalHost(target.host))
                dns.lookup(target.host)
            val builder = base.newBuilder()
            // Bypass catalog and playback interception. Preserve the application's
            // network guard for the user's existing local HTTP opt-in.
            builder.interceptors().clear()
            if (!policy.remote) builder.socketFactory(network.socketFactory).proxy(Proxy.NO_PROXY)
            lateinit var client: OkHttpClient
            client = builder
                .dns(dns)
                .dispatcher(Dispatcher())
                .connectionPool(okhttp3.ConnectionPool())
                .followRedirects(false)
                .followSslRedirects(false)
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(45, TimeUnit.SECONDS)
                .addInterceptor { chain ->
                    guard()
                    if (!sameDestination(target, chain.request().url)) throw WrongDestination()
                    val request = chain.request().newBuilder().header("X-Caimack-Sync", "1")
                    val path = chain.request().url.encodedPath
                    if (!path.endsWith("/sync/snapshot") && !path.endsWith("/sync/state"))
                        request.header("Accept-Encoding", "identity")
                    chain.proceed(request.build())
                }
                .addNetworkInterceptor { chain ->
                    guard()
                    val request = chain.request()
                    if (!sameDestination(target, request.url)) throw WrongDestination()
                    val connection = chain.connection() ?: throw NetworkUnavailable()
                    if (connection.route().proxy.type() == Proxy.Type.DIRECT)
                        destination(connection.route().socketAddress.address ?: throw NetworkUnavailable())
                    val response = chain.proceed(request)
                    try {
                        guard()
                        // Validate before OkHttp saves Set-Cookie or retries the original request.
                        if (response.isRedirect) throw WrongDestination()
                        if (request.url.encodedPath.endsWith("/api/auth/refresh")) {
                            if (response.code == 429 || response.code >= 500) throw SyncHttpError(response)
                            if (response.isSuccessful) {
                                val body = response.peekBody(64L * 1024).string()
                                val id = runCatching { Json.parseToJsonElement(body).jsonObject.requiredText("id") }
                                if (id.getOrNull() != user) throw BindingMismatch()
                                guard()
                            }
                        }
                        response
                    } catch (error: IOException) {
                        response.close()
                        throw error
                    }
                }
                .authenticator(SessionAuthenticator(server, { client }, propagateErrors = true) {})
                .build()
            return client
        }
    }

    @Suppress("DEPRECATION")
    internal fun route(policy: SyncPolicy): Route {
        val target = server.url.value ?: throw WrongDestination()
        if (policy.remote && !target.isHttps) throw WrongDestination()
        if (!policy.remote && !localNetworkGranted(context)) throw LocalAccessRequired()
        val network = if (policy.remote) connectivity.activeNetwork
            else connectivity.allNetworks.firstOrNull { level(it, policy) == TransferLevel.FULL }
        network ?: throw NetworkUnavailable()
        val access = level(network, policy)
        if (access == TransferLevel.BLOCKED) throw NetworkUnavailable()
        return Route(network, policy, access, target)
    }

    companion object {
        fun isLocal(address: InetAddress): Boolean {
            if (
                address.isLoopbackAddress || address.isAnyLocalAddress || address.isMulticastAddress
            )
                return false
            val bytes = address.address
            return address.isSiteLocalAddress ||
                address.isLinkLocalAddress ||
                (bytes.size == 16 && (bytes[0].toInt() and 0xfe) == 0xfc)
        }
    }
}

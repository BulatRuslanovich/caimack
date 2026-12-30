// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack

import app.caimack.playback.Background
import android.app.Application
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.crossfade
import kotlinx.coroutines.launch

class CaimackApp : Application(), SingletonImageLoader.Factory {
    val container by lazy { AppContainer(this) }

    override fun onCreate() {
        super.onCreate()
        container.scope.launch { container.restore() }
        container.connect.start()
        container.years.start()
        app.caimack.widget.observeWidgetPlayback(this, container)
        getSystemService(android.net.ConnectivityManager::class.java).registerDefaultNetworkCallback(
            object : android.net.ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) {
                    container.years.refresh()
                    container.libraryCache.networkChanged()
                    container.refreshDownloadMetadata()
                    container.refreshLibraryConnection()
                }
                override fun onLost(network: android.net.Network) {
                    container.libraryCache.networkChanged()
                    container.refreshLibraryConnection()
                }
            },
        )
        Background.schedule(this)
        app.caimack.sync.SyncScheduler.observe(this)
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader {
        val artwork = container.http.newBuilder().dispatcher(okhttp3.Dispatcher()).build()
        return ImageLoader.Builder(context)
            .components { add(OkHttpNetworkFetcherFactory(callFactory = { artwork })) }
            .crossfade(true)
            .build()
    }
}

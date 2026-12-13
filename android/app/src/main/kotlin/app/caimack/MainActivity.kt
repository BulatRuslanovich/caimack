// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack

import app.caimack.playback.Background
import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.media.AudioManager
import android.os.Bundle
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.caimack.session.SessionState
import app.caimack.audiobooks.AudiobookPlayback
import app.caimack.ui.App
import app.caimack.ui.Appearance
import app.caimack.ui.CaimackTheme
import app.caimack.ui.LocalContainer
import app.caimack.ui.LocalRemote
import app.caimack.ui.LoginScreen
import app.caimack.ui.Remote

class MainActivity : ComponentActivity() {
    private val localNetworkPermission = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { }

    override fun onResume() {
        super.onResume()
        (application as CaimackApp).container.refreshDownloadMetadata()
        (application as CaimackApp).container.refreshLibraryConnection()
        (application as CaimackApp).container.updates.check()
    }

    override fun attachBaseContext(newBase: Context) = super.attachBaseContext(Appearance.localized(newBase))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        volumeControlStream = AudioManager.STREAM_MUSIC
        val container = (application as CaimackApp).container
        val initialDark = container.appearance.palette().dark
        applySystemBars(initialDark, initialDark)
        if(android.os.Build.VERSION.SDK_INT>=37 && androidx.core.content.ContextCompat.checkSelfPermission(this,"android.permission.ACCESS_LOCAL_NETWORK") != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            localNetworkPermission.launch("android.permission.ACCESS_LOCAL_NETWORK")
        }

        if (savedInstanceState == null) {
            playFromSearch(intent)
            openFromNotification(intent)
        }

        setContent {
            val state by container.session.state.collectAsStateWithLifecycle()
            val address by container.server.url.collectAsStateWithLifecycle()
            val theme by container.appearance.theme.collectAsStateWithLifecycle()
            val dark = Appearance.isDark(theme, isSystemInDarkTheme())
            val colorway by container.appearance.colorway.collectAsStateWithLifecycle()
            val updateSystemBars = remember { ::applySystemBars }

            CompositionLocalProvider(LocalContainer provides container) {
                val current = state
                if (current is SessionState.SignedIn) {
                    key(address, current.user.id) {
                        val remote = remember { Remote() }
                        CompositionLocalProvider(LocalRemote provides remote) {
                            App(current.user, dark, colorway, updateSystemBars)
                        }
                    }
                } else {
                    LaunchedEffect(dark) { applySystemBars(dark, dark) }
                    CaimackTheme(dark = dark, colorway = colorway) {
                        Surface(Modifier.fillMaxSize()) {
                            if (current is SessionState.SignedOut) LoginScreen(
                                session = container.session,
                                lastAddress = address?.toString()?.trimEnd('/').orEmpty(),
                                expired = current.expired,
                            )
                        }
                    }
                }
            }
        }
    }

    private fun applySystemBars(darkStatus: Boolean, darkNavigation: Boolean) {
        fun style(dark: Boolean) = if (dark) SystemBarStyle.dark(Color.TRANSPARENT)
            else SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        enableEdgeToEdge(style(darkStatus), style(darkNavigation))
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        playFromSearch(intent)
        openFromNotification(intent)
    }

    private fun openFromNotification(intent: Intent) {
        val container = (application as CaimackApp).container
        if (intent.getStringExtra(Background.EXTRA_OPEN) == Background.OPEN_RECAP) {
            container.openRecap.value = true
        }
        if (intent.action == AudiobookPlayback.OPEN && container.audiobooksEnabled.value) {
            container.audiobookPlayback.openFromNotification.value = true
        }
    }

    private fun playFromSearch(intent: Intent) {
        if (intent.action != MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH) return
        (application as CaimackApp).container.player.playFromSearch(intent.getStringExtra(SearchManager.QUERY).orEmpty())
    }
}

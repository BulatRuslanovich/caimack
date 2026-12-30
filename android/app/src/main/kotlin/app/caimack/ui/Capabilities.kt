package app.caimack.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun recommendationsEnabled(): Boolean {
    val enabled by LocalContainer.current.serverConfig.recommendationsEnabled.collectAsStateWithLifecycle()
    return enabled
}

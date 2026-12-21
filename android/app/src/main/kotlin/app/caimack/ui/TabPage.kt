// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.compose.rememberLifecycleOwner
import androidx.navigation.NavBackStackEntry
import java.util.UUID

internal val LocalTabVisible = compositionLocalOf { true }

/**
 * NavHost owns the stack and slide, including predictive back. Its lightweight destination
 * positions an already composed page in the same viewport. Only the three tab roots do this.
 */
internal class TabPage {
    private var session by mutableStateOf<String?>(null)
    private var lifecycle by mutableStateOf<Lifecycle?>(null)
    private var reselection by mutableIntStateOf(0)
    private var category by mutableStateOf<SearchCategory?>(null)
    private var x by mutableFloatStateOf(0f)
    private var viewport: LayoutCoordinates? = null

    @Composable
    fun Destination(entry: NavBackStackEntry, selected: SearchCategory? = null) {
        val id = rememberSaveable { UUID.randomUUID().toString() }
        val reset = entry.reselection()
        SideEffect {
            session = id
            reselection = reset
            category = selected
        }
        DisposableEffect(entry) {
            lifecycle = entry.lifecycle
            onDispose { if (lifecycle === entry.lifecycle) lifecycle = null }
        }
        Spacer(Modifier.fillMaxSize().onGloballyPositioned { position ->
            viewport?.takeIf { it.isAttached }?.let {
                x = it.localPositionOf(position, Offset.Zero).x
            }
        })
    }

    @Composable
    fun Content(content: @Composable (Int, SearchCategory?) -> Unit) {
        val id = session
        val active = lifecycle
        // After recreation an unvisited tab still needs its previous saveable state.
        val saved = rememberSaveableStateHolder()
        Layout(
            modifier = Modifier.fillMaxSize().onGloballyPositioned { viewport = it }
                .then(if (active == null) Modifier.clearAndSetSemantics {} else Modifier),
            content = {
                if (id != null) saved.SaveableStateProvider("root") {
                    val state = active?.currentStateAsState()?.value ?: Lifecycle.State.CREATED
                    val owner = rememberLifecycleOwner(maxLifecycle = maxOf(state, Lifecycle.State.CREATED))
                    CompositionLocalProvider(LocalLifecycleOwner provides owner, LocalTabVisible provides (active != null)) {
                        key(id) {
                            Box(Modifier.fillMaxSize()) { content(reselection, category) }
                        }
                    }
                }
            },
        ) { children, constraints ->
            // A parked tab is neither measured nor placed. During a slide, only its
            // graphics layer moves, keeping list layout out of the per-frame path.
            val page = if (active == null) null else children.singleOrNull()?.measure(constraints)
            layout(constraints.maxWidth, constraints.maxHeight) {
                page?.placeWithLayer(0, 0) { translationX = x }
            }
        }
    }
}

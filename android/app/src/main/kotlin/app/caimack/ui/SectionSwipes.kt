// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.ui

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import app.caimack.haptics.PlayerHaptic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.sign

/** Short, resisted movement before a page transition takes over on release. */
internal class PagePull(private val scope: CoroutineScope) {
    var offset by mutableFloatStateOf(0f)
        private set
    private var settle: Job? = null

    fun begin() {
        settle?.cancel()
        offset = 0f
    }

    fun move(distance: Float, limit: Float) {
        offset = limit * distance / (abs(distance) + limit * 2)
    }

    fun finish(committed: Boolean) {
        if (offset == 0f) return
        settle = scope.launch {
            // Hold until the incoming page starts moving. Cancelled drags return immediately.
            val spec = if (committed) tween<Float>(180, delayMillis = 60) else tween(180)
            animate(offset, 0f, animationSpec = spec) { value, _ -> offset = value }
        }
    }

    companion object {
        val Limit = 40.dp
    }
}

/** The viewport and bottom bar share one drag, but the mini-player owns its own gestures. */
internal class SectionSwipes(scope: CoroutineScope) {
    private val pull = PagePull(scope)
    val pageOffset get() = pull.offset
    var drawerOffset by mutableFloatStateOf(0f)
        private set
    var dragging = false
        private set

    fun begin() {
        dragging = true
        pull.begin()
    }

    fun move(drawer: Boolean, distance: Float, direction: Float, limit: Float) {
        if (drawer) drawerOffset = distance
        else pull.move(direction * distance, limit)
    }

    fun finish(changedTab: Boolean) {
        dragging = false
        drawerOffset = 0f
        pull.finish(changedTab)
    }
}

@Composable
internal fun Modifier.sectionSwipes(
    swipes: SectionSwipes,
    nav: NavController,
    entry: NavBackStackEntry,
    openSettings: () -> Unit,
): Modifier {
    val focus = LocalFocusManager.current
    val open by rememberUpdatedState(openSettings)
    val haptic by rememberUpdatedState(LocalUiHaptics.current)
    return pointerInput(swipes, entry) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            if (swipes.dragging || down.type != PointerType.Touch || entry.lifecycle.currentState != Lifecycle.State.RESUMED)
                return@awaitEachGesture
            val start = awaitSectionDrag(down) ?: return@awaitEachGesture
            if (swipes.dragging || nav.currentBackStackEntry != entry) return@awaitEachGesture
            val tab = nav.selectedTab() ?: return@awaitEachGesture
            val direction = sign(start.position.x - down.position.x)
            val drawer = tab == 0 && direction > 0
            val step = if (direction > 0) -1 else 1
            val route = adjacentTab(tab, step)
            // Even at the last tab, a drag over a clickable item must cancel the tap.
            start.consume()
            if (!drawer && route == null) return@awaitEachGesture
            swipes.begin()
            var changedTab = false
            try {
                val limit = PagePull.Limit.toPx()
                val threshold = if (drawer) minOf(132.dp.toPx(), size.width * 0.32f)
                    else minOf(96.dp.toPx(), size.width * 0.22f)
                val commit = trackSectionDrag(down, start, direction, threshold) { distance ->
                    swipes.move(drawer, distance, direction, limit)
                }
                if (commit && nav.currentBackStackEntry == entry) {
                    focus.clearFocus()
                    if (drawer) open() else if (route != null) {
                        nav.openSection(route)
                        changedTab = nav.selectedTab() == tab + step
                    }
                    if (drawer || changedTab) haptic(PlayerHaptic.Selection)
                }
            } finally {
                swipes.finish(changedTab)
            }
        }
    }
}

// The Main pass runs after inner lists and filters. Lock the axis once, before a long press.
private suspend fun AwaitPointerEventScope.awaitSectionDrag(down: PointerInputChange): PointerInputChange? {
    val slop = viewConfiguration.touchSlop
    while (true) {
        val change = awaitPointerEvent().changes.singleOrNull() ?: return null
        if (change.id != down.id || !change.pressed || change.isConsumed ||
            change.uptimeMillis - down.uptimeMillis >= viewConfiguration.longPressTimeoutMillis) return null
        val delta = change.position - down.position
        if (abs(delta.x) < slop && abs(delta.y) < slop) continue
        return change.takeIf { abs(delta.x) >= 1.65f * abs(delta.y) }
    }
}

private suspend fun AwaitPointerEventScope.trackSectionDrag(
    down: PointerInputChange,
    start: PointerInputChange,
    direction: Float,
    threshold: Float,
    move: (Float) -> Unit,
): Boolean {
    val velocity = VelocityTracker().apply { addPosition(down.uptimeMillis, Offset.Zero) }
    var total = start.position - down.position
    var change = start
    while (true) {
        velocity.addPosition(change.uptimeMillis, total)
        val distance = (direction * total.x - viewConfiguration.touchSlop).coerceAtLeast(0f)
        if (!change.pressed) {
            val speed = velocity.calculateVelocity().x * direction
            val fling = 750.dp.toPx()
            return distance > abs(total.y) && speed > -fling &&
                (distance >= threshold || (distance >= 24.dp.toPx() && speed >= fling))
        }
        move(distance)
        change = awaitPointerEvent().changes.singleOrNull() ?: return false
        if (change.id != down.id || change.isConsumed) return false
        // Opening the drawer moves our parent, so accumulate physical deltas.
        total += change.positionChange()
        change.consume()
    }
}

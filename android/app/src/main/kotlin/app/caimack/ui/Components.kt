// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.ui

import app.caimack.api.withNetworkRetries
import android.util.Log
import android.util.LruCache
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.caimack.AppContainer
import app.caimack.R
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first

val LocalContainer = staticCompositionLocalOf<AppContainer> { error("No container") }
val LocalOfflineLibrary = staticCompositionLocalOf { false }
internal val LocalTabResults = compositionLocalOf<LruCache<String, Any>?> { null }
val LocalAvailableTracks = compositionLocalOf<Set<String>> { emptySet() }
val LocalAvailableCollections = compositionLocalOf<Map<Pair<String, String>, Int>> { emptyMap() }
@Composable
internal fun catalogApi() = LocalContainer.current.api

val LocalSnackbar = staticCompositionLocalOf<androidx.compose.material3.SnackbarHostState> { error("No snackbar host") }
internal val LocalRemote = staticCompositionLocalOf { Remote.standalone }

internal class Remote {
    val cache: MutableMap<String, Any> = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<String, Any>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Any>?): Boolean = size > 64
        },
    )
    val updates = MutableSharedFlow<Pair<String, Any>>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val invalidations = MutableSharedFlow<String>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    fun update(key: String, value: Any) {
        cache[key] = value
        updates.tryEmit(key to value)
    }

    fun invalidate(key: String) {
        cache.remove(key)
        invalidations.tryEmit(key)
    }

    companion object {
        val standalone = Remote()
    }
}
@Composable
fun <T : Any> Load(
    key: String,
    load: suspend () -> T,
    isEmpty: (T) -> Boolean = { false },
    empty: @Composable () -> Unit = {},
    error: @Composable (() -> Unit) -> Unit = { Failure(it) },
    loading: @Composable () -> Unit = { Loading() },
    staleContentModifier: Modifier = Modifier,
    revision: Long = 0,
    tabContent: Boolean = false,
    content: @Composable (T) -> Unit,
) {
    val remote = LocalRemote.current
    val local = LocalOfflineLibrary.current
    val tabResults = if (local && tabContent) LocalTabResults.current else null
    val artworkRevision = if (local) LocalArtworkRevision.current else 0L
    @Suppress("UNCHECKED_CAST")
    var value by remember(remote, key, local, tabResults) {
        mutableStateOf((if (local) tabResults?.get(key) else remote.cache[key]) as T?)
    }
    var failed by remember(remote, key, local) { mutableStateOf(false) }
    var attempt by remember(remote, key) { mutableIntStateOf(0) }

    LaunchedEffect(remote, key) {
        remote.invalidations.collect { if (it == key) attempt++ }
    }

    LaunchedEffect(remote, key, local) {
        if (local) return@LaunchedEffect
        remote.updates.collect { (updatedKey, updatedValue) ->
            if (updatedKey == key) {
                @Suppress("UNCHECKED_CAST")
                value = updatedValue as T
            }
        }
    }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val visible = LocalTabVisible.current
    LaunchedEffect(remote, key, attempt, artworkRevision, local, revision, tabResults, lifecycle, visible) {
        if (!visible) return@LaunchedEffect
        failed = false
        // A tab with content can finish sliding into view before refreshing its catalog.
        if (tabContent && value != null) {
            lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.RESUMED) }
        }
        val cachedBeforeRequest = remote.cache[key]
        runCatching { withNetworkRetries(load) }
            .onSuccess {
                // A completed edit takes precedence over an older in-flight read.
                val edited = if (local) null else remote.cache[key]
                if (edited != null && edited !== cachedBeforeRequest) {
                    @Suppress("UNCHECKED_CAST")
                    value = edited as T
                } else {
                    if (local) tabResults?.put(key, it) else remote.cache[key] = it
                    value = it
                }
            }
            .onFailure {
                if (it is CancellationException) throw it
                Log.w("Caimack", "Loading $key failed", it)
                failed = true
            }
    }

    val shown = value
    when {
        shown != null -> if (failed) Column(staleContentModifier) {
            RefreshFailure { attempt++ }
            if (isEmpty(shown)) empty() else content(shown)
        } else if (isEmpty(shown)) empty() else content(shown)
        failed -> error { attempt++ }
        else -> loading()
    }
}

@Composable
internal fun Loading() {
    if (!LocalTabVisible.current) return
    var show by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { delay(180); show = true }
    Box(Modifier.fillMaxWidth().progressSemantics().padding(vertical = 64.dp).height(44.dp), contentAlignment = Alignment.Center) {
        if (show) RecordLoading(44.dp)
    }
}

@Composable
private fun RefreshFailure(retry: () -> Unit) {
    val palette = LocalPalette.current
    Column(Modifier.fillMaxWidth().background(palette.card).padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(stringResource(R.string.error_refresh), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            style = Type.small, color = palette.foreground)
        TextButton(onClick = retry) { Text(stringResource(R.string.action_try_again)) }
    }
}
@Composable
fun Failure(retry: () -> Unit) {
    val palette = LocalPalette.current
    Column(
        Modifier.fillMaxWidth().padding(vertical = 48.dp, horizontal = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(Lucide.TriangleAlert, null, tint = palette.warning, modifier = Modifier.size(32.dp))
        Text(stringResource(R.string.error_load), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            style = Type.track, textAlign = TextAlign.Center)
        androidx.compose.material3.Button(onClick = retry) { Text(stringResource(R.string.action_try_again)) }
    }
}
@Composable
fun Empty(title: String, description: String? = null) {
    val palette = LocalPalette.current
    Column(
        Modifier.fillMaxWidth().padding(vertical = 48.dp, horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(Lucide.Disc3, null, tint = palette.primary, modifier = Modifier.padding(bottom = 8.dp).size(36.dp))
        Text(title, style = Type.section, textAlign = TextAlign.Center)
        description?.let { Text(it, style = Type.small, color = palette.muted, textAlign = TextAlign.Center) }
    }
}
@Composable
fun RecordLoading(size: Dp) {
    if (!LocalTabVisible.current) return
    val palette = LocalPalette.current
    val festive = LocalNewYearActive.current
    val pressing = if (festive) ImageBitmap.imageResource(R.drawable.new_year_cherry_vinyl) else null
    val armed = size > 24.dp
    val spin = rememberInfiniteTransition(label = "record")
    val angle by spin.animateFloat(0f, 360f, infiniteRepeatable(tween(1800, easing = LinearEasing)), label = "spin")
    val track by spin.animateFloat(35f, 41f, infiniteRepeatable(tween(3000), RepeatMode.Reverse), label = "track")
    val drop = remember { Animatable(6f) }
    LaunchedEffect(Unit) { drop.animateTo(37f, tween(700)) }

    Canvas(Modifier.width(if (armed) size * 1.3f else size).height(size)) {
        val disc = this.size.height
        val radius = disc / 2
        val center = Offset(radius, radius)

        if (pressing != null) {
            rotate(angle, center) { drawCherryPressing(pressing, radius, center) }
        } else {
            drawCircle(Color(0xFF121010), radius, center)
            var groove = radius * 0.42f
            while (groove < radius * 0.96f) {
                drawCircle(Color(0xFF221E1C), groove, center, style = Stroke(width = 1f))
                groove += 2.4f
            }
            drawCircle(palette.borderStrong, radius, center, style = Stroke(width = 1.dp.toPx()))
        }
        drawCircle(if (festive) CherryLabel else palette.primary, radius * 0.36f, center)
        drawCircle(if (festive) CherrySpindle else palette.background, radius * 0.08f, center)

        rotate(angle, center) {
            if (armed) {
                drawRect(palette.onPrimary, Offset(radius - disc * 0.02f, disc * 0.34f), Size(disc * 0.04f, disc * 0.09f))
            } else {
                drawRoundRect(
                    palette.primary,
                    Offset(radius - disc * 0.07f, disc * 0.06f),
                    Size(disc * 0.14f, disc * 0.18f),
                    CornerRadius(disc * 0.07f),
                )
            }
        }

        if (armed) {
            val pivot = Offset(disc * 1.18f + disc * 0.0225f, disc * 0.06f)
            val swing = if (drop.isRunning) drop.value else track
            rotate(swing, pivot) {
                drawLine(palette.faint, pivot, pivot + Offset(0f, disc * 0.83f), disc * 0.045f, StrokeCap.Round)
                drawCircle(palette.faint, disc * 0.08f, pivot)
                drawRect(palette.primary, pivot + Offset(-disc * 0.045f, disc * 0.83f - disc * 0.105f), Size(disc * 0.09f, disc * 0.15f))
            }
        }
    }
}

package dev.sysmoon.ferry.ui

import android.view.LayoutInflater
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Animatable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.runtime.derivedStateOf
import android.view.View
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import dev.sysmoon.ferry.player.Zoom
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import dev.sysmoon.ferry.R
import dev.sysmoon.ferry.data.displayName
import dev.sysmoon.ferry.data.shownNumber
import dev.sysmoon.ferry.graph
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

val MINI_WIDTH: Dp = 208.dp
val MINI_HEIGHT: Dp = 117.dp
private val MINI_END = 24.dp
/** Space to leave at the right of anything drawn level with the corner mini player. */
val MINI_CLEARANCE: Dp = MINI_WIDTH + MINI_END + 12.dp
private val MINI_TOP = 12.dp
private val MINI_CORNER = 12.dp

/**
 * The one video surface. Full screen while watching; Back shrinks it into the top-right corner
 * (the mini player) over the guide, and picking the channel grows it back, so the picture never
 * cuts out or jumps. It never takes focus.
 *
 * It is always laid out full size and only drawn smaller: moving and scaling a layer costs next to
 * nothing, where resizing the video's surface on every frame made half of them late.
 * [animate] false: jump straight to the new size (launching directly into a stream).
 */
@androidx.annotation.OptIn(UnstableApi::class)
@Composable
fun VideoLayer(full: Boolean, show: Boolean, animate: Boolean = true) {
    val graph = LocalContext.current.graph
    val zoom by graph.player.zoom.collectAsState()
    val anim = remember { Animatable(if (full) 1f else 0f) }
    val animateNow by rememberUpdatedState(animate)
    val fullNow by rememberUpdatedState(full)
    LaunchedEffect(full) {
        val target = if (full) 1f else 0f
        if (animateNow) anim.animateTo(target, tween(280, easing = FastOutSlowInEasing)) else anim.snapTo(target)
    }
    // While not animating, draw the target straight away (the effect snaps a frame later).
    val progress = { if (animateNow) anim.value else if (fullNow) 1f else 0f }
    val large by remember { derivedStateOf { progress() > 0.98f } }
    val small by remember { derivedStateOf { progress() < 0.02f } }
    val visible = show || !small
    // The first channel chosen shouldn't wait for the video view to be built, so that happens once
    // the first screen has settled.
    var built by remember { mutableStateOf(visible) }
    LaunchedEffect(visible) { if (!visible) kotlinx.coroutines.delay(1_500); built = true }
    if (!built && !visible) return
    Box(Modifier.fillMaxSize()) {
        Box(
            Modifier.fillMaxSize().graphicsLayer {
                val p = progress()
                val scale = lerp(MINI_WIDTH.toPx() / size.width, 1f, p)
                transformOrigin = TransformOrigin(0f, 0f)
                scaleX = scale
                scaleY = scale
                translationX = lerp(size.width - (MINI_WIDTH + MINI_END).toPx(), 0f, p)
                translationY = lerp(MINI_TOP.toPx(), 0f, p)
                shape = RoundedCornerShape(CornerSize(MINI_CORNER.toPx() * (1f - p) / scale))
                clip = p < 1f
            }.then(if (visible) Modifier.background(Color.Black) else Modifier)
        ) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    (LayoutInflater.from(ctx).inflate(R.layout.mini_player_view, null) as PlayerView).apply {
                        isFocusable = false
                        player = graph.player.player
                    }
                },
                update = { view ->
                    view.visibility = if (visible) View.VISIBLE else View.INVISIBLE
                    // Zoom only applies full screen; the mini picture always fits.
                    view.resizeMode = when {
                        !large -> AspectRatioFrameLayout.RESIZE_MODE_FIT
                        zoom == Zoom.FILL -> AspectRatioFrameLayout.RESIZE_MODE_FILL
                        zoom == Zoom.ZOOM -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                        else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
                    }
                },
                onRelease = { it.player = null },
            )
        }
        if (show && small) MiniCaption(Modifier.align(Alignment.TopEnd).padding(top = MINI_TOP, end = MINI_END).size(MINI_WIDTH, MINI_HEIGHT))
    }
}

/** What's drawn over the corner player: its outline, and what it is showing for a moment after that changes. */
@Composable
private fun MiniCaption(modifier: Modifier) {
    val np by LocalContext.current.graph.player.state.collectAsState()
    val channel = np.channel ?: return
    val shape = RoundedCornerShape(MINI_CORNER)
    Box(modifier.clip(shape).border(BorderStroke(1.5.dp, Color.White.copy(alpha = 0.45f)), shape)) {
        np.error?.let {
            Text("Can't play this channel", color = FerryColors.Muted, style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.align(Alignment.Center).padding(12.dp))
        }
        var caption by remember { mutableStateOf(true) }
        LaunchedEffect(channel.id, np.now?.start) {
            caption = true
            kotlinx.coroutines.delay(6_000)
            caption = false
        }
        androidx.compose.animation.AnimatedVisibility(
            visible = caption,
            enter = androidx.compose.animation.fadeIn(tween(200)),
            exit = androidx.compose.animation.fadeOut(tween(600)),
            modifier = Modifier.align(Alignment.BottomStart),
        ) {
            Column(
                Modifier.fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.85f))))
                    .padding(start = 8.dp, end = 8.dp, top = 14.dp, bottom = 4.dp)
            ) {
                Text(channel.displayName.uppercase(), color = FerryColors.Muted,
                    style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                np.now?.let {
                    Text((if (np.catchup) "Catch-up · " else "") + it.title, color = FerryColors.Text,
                        style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

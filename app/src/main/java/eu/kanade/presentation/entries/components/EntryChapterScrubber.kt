package eu.kanade.presentation.entries.components

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Horizontal scrobbler for the chapter/episode card carousel — a slim
 * track + thumb rendered above the cards when the list is long enough
 * that flicking through it is a chore. Dragging maps the finger's x
 * fraction across the bar onto the row's scroll range; taps do nothing
 * on purpose (a stray tap must never teleport the list). The range is
 * whatever the carousel currently shows, so on grouped entries the
 * scope is the selected season/volume, not the whole work.
 *
 * Two things keep the drag smooth on thousand-item lists: the thumb is
 * driven by the finger position (not read back from the row, which lags
 * a frame), and the row is jumped with `scrollToItem` at most once per
 * frame — a synchronous `dispatchRawDelta` per pointer event pays a
 * full layout pass at pointer rate and stutters badly.
 */
@Composable
fun EntryChapterScrubber(
    listState: LazyListState,
    itemCount: Int,
    accentColor: Color?,
    modifier: Modifier = Modifier,
) {
    if (itemCount < SCRUBBER_MIN_ITEMS) return

    val scope = rememberCoroutineScope()
    val accent = accentColor ?: MaterialTheme.colorScheme.primary
    // The carousel's uniform stride: 0.75×screen card + 12dp spacing.
    val stridePx = with(LocalDensity.current) {
        (LocalConfiguration.current.screenWidthDp.dp * 0.75f + 12.dp).toPx()
    }
    val maxScrollPx = stridePx * (itemCount - 1).coerceAtLeast(1)
    // <0 = not dragging. Read in the offset lambda only, so drag events
    // re-layout the thumb instead of recomposing the scrubber.
    var dragFraction by remember { mutableStateOf(-1f) }
    val listFraction by remember {
        derivedStateOf {
            (
                (
                    listState.firstVisibleItemIndex * stridePx +
                        listState.firstVisibleItemScrollOffset
                    ) / maxScrollPx
                ).coerceIn(0f, 1f)
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(32.dp)
            .padding(horizontal = 16.dp),
    ) {
        val trackW = constraints.maxWidth.toFloat()
        val thumbW = with(LocalDensity.current) { 36.dp.toPx() }
        // The freshest drag target (-1 = none pending) plus the job that
        // applies it — one index jump per frame, intermediates collapse.
        val pendingIndex = remember { mutableIntStateOf(-1) }
        val scrollJob = remember { mutableStateOf<Job?>(null) }

        // Track
        Box(
            modifier = Modifier
                .align(Alignment.Center)
                .fillMaxWidth()
                .height(4.dp)
                .clip(CircleShape)
                .background(accent.copy(alpha = 0.25f)),
        )
        // Thumb
        Box(
            modifier = Modifier
                .align(Alignment.CenterStart)
                .offset {
                    val f = if (dragFraction >= 0f) dragFraction else listFraction
                    IntOffset(
                        x = (f * (trackW - thumbW)).toInt(),
                        y = 0,
                    )
                }
                .width(36.dp)
                .height(14.dp)
                .clip(CircleShape)
                .background(accent),
        )
        // Drag surface over the whole bar — press-and-drag only; a tap
        // is ignored so brushing past the bar can't move the list.
        Box(
            modifier = Modifier
                .matchParentSize()
                .pointerInput(itemCount, trackW) {
                    detectHorizontalDragGestures(
                        onDragStart = { down ->
                            dragFraction = (down.x / trackW).coerceIn(0f, 1f)
                        },
                        onDragEnd = {
                            // Apply any unconsumed target, then settle on
                            // the nearest card like the snap-fling does.
                            val nearest = pendingIndex.intValue
                                .takeIf { it >= 0 }
                                ?: (
                                    (
                                        listState.firstVisibleItemIndex * stridePx +
                                            listState.firstVisibleItemScrollOffset
                                        ) / stridePx
                                    ).toInt()
                            pendingIndex.intValue = -1
                            scrollJob.value?.cancel()
                            dragFraction = -1f
                            scope.launch {
                                listState.animateScrollToItem(nearest.coerceIn(0, itemCount - 1))
                            }
                        },
                        onDragCancel = {
                            pendingIndex.intValue = -1
                            scrollJob.value?.cancel()
                            dragFraction = -1f
                        },
                    ) { change, _ ->
                        change.consume()
                        val f = (change.position.x / trackW).coerceIn(0f, 1f)
                        dragFraction = f
                        pendingIndex.intValue =
                            (f * (itemCount - 1)).roundToInt().coerceIn(0, itemCount - 1)
                        if (scrollJob.value?.isActive != true) {
                            scrollJob.value = scope.launch {
                                while (isActive) {
                                    val idx = pendingIndex.intValue
                                    if (idx < 0) break
                                    pendingIndex.intValue = -1
                                    listState.scrollToItem(idx)
                                    withFrameNanos { }
                                }
                            }
                        }
                    }
                },
        )
    }
}

/** Show the scrubber only when the card row is long enough to need it. */
const val SCRUBBER_MIN_ITEMS = 40

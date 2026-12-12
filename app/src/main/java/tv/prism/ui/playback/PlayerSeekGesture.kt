package tv.prism.ui.playback

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import kotlin.math.abs

/**
 * Unified tap-and-scrub gesture handler for [PlayerTransportDeck], [Immersion], [AmbientGallery], and [MvBottomControlDeck].
 *
 * Unlike [androidx.compose.foundation.gestures.detectHorizontalDragGestures], whose `onDragEnd()`
 * omits the final `ACTION_UP` pointer coordinates (causing fast flicks or `input swipe` where
 * `UP` carries the terminal delta to commit a stale `MOVE` position), this reads the exact
 * `change.position.x` from the terminal release event itself while rejecting vertical swipes and
 * system `ACTION_CANCEL` events (which arrive pre-consumed with `!pressed`).
 */
internal fun Modifier.seekRailPointerInput(
    key1: Any?,
    key2: Any?,
    canScrub: () -> Boolean,
    durationMs: () -> Long,
    onTapWhenDisabled: (() -> Unit)? = null,
    onPreview: (Long?) -> Unit,
    onDraggingChange: (Boolean) -> Unit,
    onInteraction: () -> Unit,
    onCommitSeek: (Long) -> Unit,
): Modifier = pointerInput(key1, key2) {
    val touchSlop = viewConfiguration.touchSlop
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = true)
        val pointerId = down.id
        if (!canScrub() || durationMs() <= 0L || size.width <= 0) {
            val up = waitForUpOrCancellation()
            if (up != null) {
                val upDx = abs(up.position.x - down.position.x)
                val upDy = abs(up.position.y - down.position.y)
                if (upDy <= touchSlop || upDx >= upDy) {
                    onTapWhenDisabled?.invoke()
                }
            }
            return@awaitEachGesture
        }
        fun xToTargetMs(x: Float, dur: Long): Long =
            (dur * (x / size.width.toFloat()).coerceIn(0f, 1f)).toLong()

        var dragging = false
        var latestX = down.position.x
        var completedUp = false
        try {
            while (true) {
                val event = awaitPointerEvent()
                val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                // System ACTION_CANCEL pre-consumes all changes before dispatching to pointerInput;
                // never commit seek on cancelled or externally consumed pointers.
                if (change.isConsumed) {
                    break
                }
                val dx = abs(change.position.x - down.position.x)
                val dy = abs(change.position.y - down.position.y)
                if (change.changedToUp()) {
                    if (!dragging && dy > touchSlop && dy > dx) {
                        break
                    }
                    latestX = change.position.x
                    change.consume()
                    completedUp = true
                    break
                }
                if (!change.pressed || (event.type != PointerEventType.Move && event.type != PointerEventType.Release)) {
                    if (!change.pressed) break
                    continue
                }
                if (!dragging) {
                    if (dy > touchSlop && dy > dx) {
                        break
                    }
                    if (dx > touchSlop && dx >= dy) {
                        dragging = true
                        onDraggingChange(true)
                        onInteraction()
                    }
                }
                if (dragging) {
                    latestX = change.position.x
                    val dur = durationMs()
                    if (!canScrub() || dur <= 0L || size.width <= 0) {
                        dragging = false
                        onPreview(null)
                        onDraggingChange(false)
                        break
                    }
                    change.consume()
                    onPreview(xToTargetMs(latestX, dur))
                }
            }
            if (completedUp) {
                val dur = durationMs()
                if (canScrub() && dur > 0L && size.width > 0) {
                    val finalTarget = xToTargetMs(latestX, dur).coerceIn(0L, dur)
                    if (dragging) {
                        onCommitSeek(finalTarget)
                        onPreview(null)
                        onDraggingChange(false)
                        onInteraction()
                    } else {
                        onInteraction()
                        onCommitSeek(finalTarget)
                    }
                } else if (dragging) {
                    onPreview(null)
                    onDraggingChange(false)
                }
            } else if (dragging) {
                onPreview(null)
                onDraggingChange(false)
                onInteraction()
            }
        } finally {
            if (dragging) {
                onPreview(null)
                onDraggingChange(false)
            }
        }
    }
}

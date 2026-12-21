package tv.prism.ui.widgets

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay

internal enum class PrismQrState { Loading, Waiting, Scanned, Connected, Saving, Confirmed, Expired, Failed }

/** Clean rounded frame for QR cards: quiet hairline while waiting, subtle pulse and veil for state feedback. */
@Composable
internal fun PrismQrFrame(
    state: PrismQrState = PrismQrState.Waiting, modifier: Modifier = Modifier,
    pulseToken: Int = 0,
    dimOnUnavailable: Boolean = true,
    onConfirmationFinished: (() -> Unit)? = null, content: @Composable () -> Unit,
) {
    val c = LocalPrismColors.current
    val motion = LocalAuraMotion.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val pulse = remember { Animatable(1f) }
    val active = state == PrismQrState.Scanned || state == PrismQrState.Connected || state == PrismQrState.Saving
    LaunchedEffect(state, pulseToken, motion) {
        if (motion && (active || state == PrismQrState.Confirmed || pulseToken > 0)) {
            pulse.snapTo(0f)
            pulse.animateTo(1f, tween(780, easing = FastOutSlowInEasing))
        } else pulse.snapTo(1f)
    }
    val borderColor by animateColorAsState(
        when {
            active || state == PrismQrState.Confirmed -> c.accent.copy(alpha = 0.65f)
            else -> c.line
        },
        tween(if (motion) 280 else 0),
        label = "二维码边框",
    )
    val completion = remember { Animatable(0f) }
    val onFinished by rememberUpdatedState(onConfirmationFinished)
    val veilAlphaState = animateFloatAsState(
        if (dimOnUnavailable && (state == PrismQrState.Expired || state == PrismQrState.Failed)) .66f else 0f,
        tween(if (motion) 280 else 0),
        label = "二维码失效",
    )
    LaunchedEffect(state, motion, lifecycle) {
        if (state != PrismQrState.Confirmed) completion.snapTo(0f)
        else {
            var delivered = false
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                if (motion) completion.animateTo(1f, tween((880 * (1f - completion.value)).toInt(), easing = LinearEasing))
                else completion.snapTo(1f)
                if (!delivered) {
                    delay(if (motion) 220L else 450L)
                    delivered = true
                    onFinished?.invoke()
                }
            }
        }
    }
    val shape = RoundedCornerShape(16.dp)
    Box(modifier.drawWithCache {
        val inset = 8.dp.toPx()
        val cardW = (size.width - 2 * inset).coerceAtLeast(0f)
        val cardH = (size.height - 2 * inset).coerceAtLeast(0f)
        val cardCorner = CornerRadius(16.dp.toPx())
        val borderStroke = Stroke(1.dp.toPx())
        val pulseStroke = Stroke(2.dp.toPx())
        val halfMin = size.minDimension * 0.5f

        onDrawBehind {
            if (cardW > 0f && cardH > 0f) {
                drawRoundRect(
                    color = borderColor,
                    topLeft = Offset(inset, inset),
                    size = Size(cardW, cardH),
                    cornerRadius = cardCorner,
                    style = borderStroke,
                )
            }
            // Subtle warm ripple expanding once when a phone scans or connects.
            val p = pulse.value
            if (p > 0f && p < 1f) {
                val expand = (halfMin - inset) + (inset + 4.dp.toPx()) * p
                val rippleAlpha = (1f - p) * (1f - p) * 0.62f
                drawRoundRect(
                    color = c.accent.copy(alpha = rippleAlpha),
                    topLeft = Offset(center.x - expand, center.y - expand),
                    size = Size(expand * 2f, expand * 2f),
                    cornerRadius = CornerRadius(16.dp.toPx() + 6.dp.toPx() * p),
                    style = pulseStroke,
                )
            }
        }
    }.padding(8.dp).graphicsLayer().clip(shape)
        .drawWithCache {
            val paper = Brush.verticalGradient(listOf(lerp(Color.White, c.accent, .045f), lerp(Color.White, c.accent, .10f)))
            val check = Path().apply {
                moveTo(size.width * .31f, size.height * .52f)
                lineTo(size.width * .46f, size.height * .66f)
                lineTo(size.width * .70f, size.height * .36f)
            }
            val measure = PathMeasure().apply { setPath(check, false) }
            val segment = Path()
            val checkStroke = Stroke(4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)

            onDrawWithContent {
                drawContent()
                val elapsed = completion.value * 880f
                val cover = ((elapsed - 260f) / 240f).coerceIn(0f, 1f)
                if (cover > 0f) drawRect(paper, alpha = cover)
                val progress = ((elapsed - 500f) / 380f).coerceIn(0f, 1f)
                if (progress > 0f) {
                    segment.reset()
                    measure.getSegment(0f, measure.length * progress, segment, true)
                    drawPath(segment, Color.Black.copy(alpha = .86f), style = checkStroke)
                }
                val veilAlpha = veilAlphaState.value
                if (veilAlpha > 0f) drawRect(Color(0xFF120E08).copy(alpha = veilAlpha))
            }
        }, contentAlignment = Alignment.Center) {
        Box(Modifier.graphicsLayer()) { content() }
    }
}

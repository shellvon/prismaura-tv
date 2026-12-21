package tv.prism.ui.widgets

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.nativeCanvas
import tv.prism.remote.PrismQr
import tv.prism.remote.QR_DURATION_MS

/** Plays the QR entrance once per dialog open; refreshes while the dialog stays open render immediately. */
@Composable
internal fun PrismQrImage(qr: PrismQr, contentDescription: String, modifier: Modifier = Modifier) {
    val motion = LocalAuraMotion.current
    val progress = remember { Animatable(if (motion) 0f else 1f) }
    LaunchedEffect(motion) {
        if (motion && progress.value < 1f) progress.animateTo(1f, tween(QR_DURATION_MS, easing = LinearEasing))
        else progress.snapTo(1f)
    }
    Canvas(modifier, contentDescription) {
        qr.draw(drawContext.canvas.nativeCanvas, size.minDimension, if (motion) progress.value else 1f)
    }
}

package tv.prism.remote

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withSave
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.google.zxing.qrcode.encoder.Encoder
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sin

// One timeline for the whole symbol. Time is expressed in milliseconds of the original artwork.
internal const val QR_DURATION_MS = 1050

private fun ease(t: Float): Float {
    val x = 1f - t.coerceIn(0f, 1f)
    return 1f - x * x * x
}

private fun pop(t: Float): Float {
    val x = (t - 1f).coerceIn(-1f, 0f)
    return 1f + x * x * (1.35f + 2.35f * x)
}

internal class PrismQr private constructor(text: String?, private val original: Bitmap?, branded: Boolean) {
    constructor(text: String, branded: Boolean = true) : this(text, null, branded)
    constructor(original: Bitmap) : this(null, original, false)

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val bounds = RectF()
    private val path = Path()
    private val glow = RadialGradient(.7f, .3f, 2.5f, 0xffffb349.toInt(), 0x00ffb349, Shader.TileMode.CLAMP)
    private class Dot(val x: Float, val y: Float, val delay: Float)
    private val dots = ArrayList<Dot>()
    private val half: Int
    private val clear: Int

    init {
        val matrix = text?.let {
            Encoder.encode(it, ErrorCorrectionLevel.H, mapOf(EncodeHintType.CHARACTER_SET to "UTF-8")).matrix
        }
        val n = matrix?.width ?: 0
        half = n / 2
        clear = if (branded) (n * .105f).toInt().coerceIn(3, 4) else -1
        if (matrix != null) for (row in 0 until n) for (col in 0 until n) {
            if (matrix.get(col, row).toInt() != 1) continue
            if ((row < 7 && col >= n - 7) || (col < 7 && (row < 7 || row >= n - 7))) continue
            val x = (col - half).toFloat()
            val y = (row - half).toFloat()
            if (abs(x) <= clear && abs(y) <= clear) continue
            val delay = 85f + hypot(x, y) * 144f / half + 17f * (1f + sin((row * n + col) * 93f))
            dots.add(Dot(x, y, delay))
        }
    }

    fun draw(canvas: Canvas, size: Float, progress: Float) = canvas.withSave {
        val t = progress * 1050f
        translate(size / 2, size / 2)
        val s = size * (.87f + .13f * pop(t / 320f))
        if (original != null) {
            // Provider images may contain a signature or logo. Preserve every pixel and the aspect ratio.
            val ratio = s / maxOf(original.width, original.height)
            val w = original.width * ratio / 2
            val h = original.height * ratio / 2
            bounds.set(-w, -h, w, h)
            paint.alpha = (255 * ease(t / 240f)).toInt()
            drawBitmap(original, null, bounds, paint)
        } else {
            val cell = s / (2 * half + 5)
            scale(cell, cell)
            paint.style = Paint.Style.FILL
            paint.color = Color.WHITE
            paint.alpha = (255 * ease(t / 175f)).toInt()
            drawRect(-half - 2.5f, -half - 2.5f, half + 2.5f, half + 2.5f, paint)
            paint.color = INK
            for (i in dots.indices) {
                val dot = dots[i]
                val k = pop((t - dot.delay) / 204f)
                if (k <= 0f) continue
                val r = .42f * k
                val x = dot.x * k
                val y = dot.y * k
                drawRoundRect(x - r, y - r, x + r, y + r, .36f * k, .36f * k, paint)
            }
            val d = half - 3f
            finder(this, -d, -d, t - 45f)
            finder(this, d, -d, t - 98f)
            finder(this, -d, d, t - 151f)
            if (clear >= 0 && t > 160f) prism(this, t)
        }
    }

    private fun finder(canvas: Canvas, x: Float, y: Float, time: Float) = canvas.withSave {
        if (time <= 0f) return@withSave
        val k = pop(time / 280f)
        translate(x, y)
        rotate(-24f * (1 - k))
        scale(k, k)
        paint.color = INK
        drawRoundRect(-3.5f, -3.5f, 3.5f, 3.5f, 1.6f, 1.6f, paint)
        paint.color = Color.WHITE
        drawRoundRect(-2.5f, -2.5f, 2.5f, 2.5f, 1.05f, 1.05f, paint)
        val r = 1.5f * pop((time - 68f) / 232f)
        paint.color = INK
        drawRoundRect(-r, -r, r, r, .8f, .8f, paint)
    }

    private fun prism(canvas: Canvas, t: Float) = canvas.withSave {
        val k = pop((t - 160f) / 330f) * (clear + .5f) / 3.5f
        scale(k, k)
        paint.color = INK
        drawCircle(0f, 0f, 3.26f, paint)
        rotate(-31f * (1 - ease((t - 185f) / 370f)))
        val light = sin(Math.PI * ((t - 410) / 640f).coerceIn(0f, 1f)).toFloat()
        paint.shader = glow
        paint.alpha = (38 + 122 * light * light).toInt()
        drawCircle(.7f, .3f, 2.5f, paint)
        paint.shader = null
        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeJoin = Paint.Join.ROUND
        paint.strokeWidth = .08f
        paint.color = 0x80ebbc76.toInt()
        drawArc(-2.57f, -2.57f, 2.57f, 2.57f, -86f, 346f * ease((t - 225) / 500f), false, paint)
        val p = ease((t - 215) / 438f) * 3
        paint.color = 0xffffdb91.toInt()
        paint.strokeWidth = .24f
        path.rewind()
        path.moveTo(1.55f, 1.28f)
        val a = p.coerceAtMost(1f)
        path.lineTo(1.55f * (1 - a), 1.28f - 3.08f * a)
        if (p > 1) {
            val b = (p - 1).coerceAtMost(1f)
            path.lineTo(-1.55f * b, -1.8f + 3.08f * b)
        }
        if (p > 2) path.lineTo(-1.55f + 2.43f*(p - 2), 1.28f)
        drawPath(path, paint)
        paint.strokeWidth = .11f + .05f * light
        val start = .91f - 4f * (1 - ease((t - 407) / 238f))
        val alpha = (125 + 130 * light).toInt()
        paint.alpha = alpha
        drawLine(-3.09f, .55f, start, .55f - (start + 3.09f) * .13f, paint)
        val beam = ease((t - 559) / 255f)
        for (i in -1..1) {
            paint.color = SPECTRUM[i + 1]
            paint.alpha = alpha
            drawLine(.91f, .03f, .91f + 1.91f * beam, .03f+(.77f + .56f * i) * beam, paint)
        }
    }

    private companion object {
        const val INK = 0xff101114.toInt()
        val SPECTRUM = intArrayOf(0xffffad57.toInt(), 0xffffdf8b.toInt(), 0xff9fe8db.toInt())
    }
}

fun qrCodeBitmap(text: String, size: Int = 320, reserveCenter: Boolean = false): Bitmap =
    createBitmap(size, size).also {
        PrismQr(text, reserveCenter).draw(Canvas(it), size.toFloat(), 1f)
    }

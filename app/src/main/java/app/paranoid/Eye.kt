package app.paranoid

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics

private val EASE = CubicBezierEasing(0.25f, 0.1f, 0.25f, 1f)
private val DART = CubicBezierEasing(0.1f, 0.7f, 0.2f, 1f)

private const val BLINK_MS = 6100L
private const val GLANCE_MS = 7900L

private val BLINK = listOf(
    0f to 1f, 900f to 1f, 980f to 0.05f, 1090f to 1f, 3300f to 1f, 3380f to 0.05f, 3480f to 1f,
    3560f to 1f, 3640f to 0.05f, 3760f to 1f, 5200f to 1f, 5280f to 0.05f, 5390f to 1f, 6100f to 1f,
)

private class Gaze(val at: Float, val x: Float, val y: Float)

private val GLANCE = listOf(
    Gaze(0f, -41f, -10f), Gaze(420f, -39f, -9f),
    Gaze(530f, 39f, 9f), Gaze(1150f, 42f, 8f),
    Gaze(1250f, 26f, -12f), Gaze(1500f, 27f, -11f),
    Gaze(1620f, -44f, 4f), Gaze(2300f, -42f, 6f),
    Gaze(2400f, -25f, 12f), Gaze(2620f, -23f, 12f),
    Gaze(2740f, 32f, -9f), Gaze(3420f, 31f, -8f),
    Gaze(3510f, 20f, -13f), Gaze(3700f, 18f, -12f),
    Gaze(3820f, -39f, 10f), Gaze(4350f, -42f, 9f),
    Gaze(4470f, 46f, 1f), Gaze(4720f, 44f, 1f),
    Gaze(4830f, -46f, -2f), Gaze(5080f, -44f, -3f),
    Gaze(5200f, 38f, 11f), Gaze(5900f, 40f, 10f),
    Gaze(6000f, 10f, 13f), Gaze(6220f, 8f, 12f),
    Gaze(6330f, 28f, -11f), Gaze(6950f, 29f, -11f),
    Gaze(7070f, -30f, -12f), Gaze(7350f, -31f, -12f),
    Gaze(7460f, 43f, 5f), Gaze(7780f, 42f, 4f),
    Gaze(7900f, -41f, -10f),
)

private fun lidsAt(ms: Long): Float {
    val t = (ms % BLINK_MS).toFloat()
    val i = BLINK.indexOfLast { it.first <= t }.coerceIn(0, BLINK.size - 2)
    val (a, va) = BLINK[i]
    val (b, vb) = BLINK[i + 1]
    return va + (vb - va) * EASE.transform(((t - a) / (b - a)).coerceIn(0f, 1f))
}

private fun gazeAt(ms: Long): Offset {
    val t = (ms % GLANCE_MS).toFloat()
    val i = GLANCE.indexOfLast { it.at <= t }.coerceIn(0, GLANCE.size - 2)
    val a = GLANCE[i]
    val b = GLANCE[i + 1]
    val k = DART.transform(((t - a.at) / (b.at - a.at)).coerceIn(0f, 1f))
    return Offset(a.x + (b.x - a.x) * k, a.y + (b.y - a.y) * k)
}

private fun gradient(x: Float, y: Float, w: Float) = Brush.linearGradient(
    0f to Color(0xFFF40C18), 0.5f to Color(0xFFC50512), 1f to Color(0xFF8A000B),
    start = Offset(x + 0.15f * w, y + 0.08f * w),
    end = Offset(x + 0.85f * w, y + 0.95f * w),
)

private val EYE = Path().apply {
    moveTo(89f, 200f)
    quadraticBezierTo(200f, 82f, 311f, 200f)
    quadraticBezierTo(200f, 318f, 89f, 200f)
    close()
}

@Composable
fun EyeLogo(modifier: Modifier = Modifier) {
    var ms by remember { mutableLongStateOf(0L) }
    LaunchedEffect(Unit) {
        val start = withFrameMillis { it }
        while (true) withFrameMillis { ms = it - start }
    }
    Canvas(modifier.aspectRatio(1f).semantics { contentDescription = "Paranoid" }) {
        val lids = lidsAt(ms)
        val gaze = gazeAt(ms)
        scale(size.minDimension / 400f, pivot = Offset.Zero) { drawEye(lids, gaze) }
    }
}

private fun DrawScope.drawEye(lids: Float, gaze: Offset) {
    drawCircle(gradient(0f, 0f, 400f), radius = 200f, center = Offset(200f, 200f))
    scale(scaleX = 1f, scaleY = lids, pivot = Offset(200f, 200f)) {
        drawPath(EYE, Color.White)
        clipPath(EYE) {
            translate(left = gaze.x, top = gaze.y) {
                drawCircle(gradient(156f, 156f, 88f), radius = 44f, center = Offset(200f, 200f))
                drawCircle(Color.White, radius = 14.8f, center = Offset(223.6f, 178.8f))
            }
        }
    }
}

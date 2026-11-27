package com.akshat.claudebot

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import kotlinx.coroutines.delay
import kotlin.math.max
import kotlin.random.Random

/** Shape parameters for one emotion. */
data class EyeSpec(
    val open: Float = 1f,        // eye height factor
    val width: Float = 1f,       // eye width factor
    val leftScale: Float = 1f,
    val rightScale: Float = 1f,
    val angry: Float = 0f,       // inner-top eyelid slant
    val sad: Float = 0f,         // outer-top eyelid slant
    val happy: Float = 0f,       // bottom cut -> ^ ^ eyes
    val color: Color = Cyan,
    val gaze: Offset? = null,    // fixed gaze, null = wander
    val mouth: String = "flat",  // smile | frown | o | flat
)

val Cyan = Color(0xFF5EEBFF)

val EMOTIONS: Map<String, EyeSpec> = mapOf(
    "neutral" to EyeSpec(),
    "happy" to EyeSpec(happy = 1f, mouth = "smile"),
    "excited" to EyeSpec(open = 1.05f, width = 1.05f, happy = 1f, color = Color(0xFF7DF9FF), mouth = "smile"),
    "curious" to EyeSpec(leftScale = 0.85f, rightScale = 1.15f, mouth = "o"),
    "thinking" to EyeSpec(open = 0.8f, gaze = Offset(0.8f, -0.8f), mouth = "flat"),
    "love" to EyeSpec(color = Color(0xFFFF6FB5), mouth = "smile"),
    "sleepy" to EyeSpec(open = 0.15f, width = 1.1f, sad = 0.3f, color = Color(0xFF2E8B99), gaze = Offset(0f, 0.5f), mouth = "flat"),
    "sad" to EyeSpec(open = 0.85f, sad = 1f, color = Color(0xFF6FA8FF), gaze = Offset(0f, 0.6f), mouth = "frown"),
    "confused" to EyeSpec(leftScale = 0.65f, rightScale = 1.1f, mouth = "flat"),
    "surprised" to EyeSpec(open = 1.25f, width = 0.85f, gaze = Offset.Zero, mouth = "o"),
    "angry" to EyeSpec(open = 0.9f, width = 1.05f, angry = 1f, color = Color(0xFFFF4D4D), mouth = "frown"),
)

@Composable
fun RobotFace(emotion: String, speaking: Boolean, modifier: Modifier = Modifier) {
    val spec = EMOTIONS[emotion] ?: EMOTIONS.getValue("neutral")

    val open by animateFloatAsState(spec.open, tween(250), label = "open")
    val width by animateFloatAsState(spec.width, tween(250), label = "width")
    val leftScale by animateFloatAsState(spec.leftScale, tween(250), label = "ls")
    val rightScale by animateFloatAsState(spec.rightScale, tween(250), label = "rs")
    val angry by animateFloatAsState(spec.angry, tween(250), label = "angry")
    val sad by animateFloatAsState(spec.sad, tween(250), label = "sad")
    val happy by animateFloatAsState(spec.happy, tween(250), label = "happy")
    val color by animateColorAsState(spec.color, tween(300), label = "color")

    // Blinking
    val blink = remember { Animatable(1f) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(Random.nextLong(2500, 6000))
            blink.animateTo(0.05f, tween(70))
            blink.animateTo(1f, tween(110))
        }
    }

    // Gaze: fixed for some emotions, otherwise wanders like a curious pet
    val gaze = remember { Animatable(Offset.Zero, Offset.VectorConverter) }
    LaunchedEffect(emotion) {
        val fixed = spec.gaze
        if (fixed != null) {
            gaze.animateTo(fixed, tween(300))
        } else {
            while (true) {
                gaze.animateTo(
                    Offset(Random.nextFloat() * 2f - 1f, Random.nextFloat() * 1.2f - 0.6f),
                    tween(400)
                )
                delay(Random.nextLong(1200, 3500))
            }
        }
    }

    val infinite = rememberInfiniteTransition(label = "loop")
    val bounce by infinite.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(
            tween(if (emotion == "excited") 350 else 1800, easing = FastOutSlowInEasing),
            RepeatMode.Reverse
        ), label = "bounce"
    )
    val talk by infinite.animateFloat(
        initialValue = 0.25f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(140), RepeatMode.Reverse), label = "talk"
    )

    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val bob = (bounce - 0.5f) * h * (if (emotion == "excited") 0.04f else 0.012f)
        val baseEw = w * 0.2f
        val baseEh = h * 0.42f
        val cy = h * 0.42f + bob
        val gx = gaze.value.x * w * 0.035f
        val gy = gaze.value.y * h * 0.05f

        for (side in listOf(-1, 1)) {
            val sideScale = if (side < 0) leftScale else rightScale
            val cx = w * 0.5f + side * w * 0.2f + gx
            val ew = baseEw * sideScale * width
            val eh = max(baseEh * open * sideScale * blink.value, 4f)
            val top = cy + gy - eh / 2f
            val left = cx - ew / 2f

            if (emotion == "love") {
                drawHeart(Offset(cx, cy + gy), ew * 1.1f * blink.value.coerceAtLeast(0.2f), color)
            } else {
                drawRoundRect(color, Offset(left, top), Size(ew, eh), CornerRadius(ew * 0.32f))
            }

            val pad = ew * 0.15f
            val innerX = if (side < 0) left + ew + pad else left - pad
            val outerX = if (side < 0) left - pad else left + ew + pad
            if (angry > 0.01f) {
                val p = Path().apply {
                    moveTo(outerX, top - pad)
                    lineTo(innerX, top - pad)
                    lineTo(innerX, top + eh * 0.6f * angry)
                    close()
                }
                drawPath(p, Color.Black)
            }
            if (sad > 0.01f) {
                val p = Path().apply {
                    moveTo(innerX, top - pad)
                    lineTo(outerX, top - pad)
                    lineTo(outerX, top + eh * 0.5f * sad)
                    close()
                }
                drawPath(p, Color.Black)
            }
            if (happy > 0.01f && emotion != "love") {
                drawOval(
                    Color.Black,
                    Offset(left - pad, top + eh * (1f - 0.5f * happy)),
                    Size(ew + 2 * pad, eh * 1.2f)
                )
            }
        }

        // Mouth
        val my = cy + baseEh * 0.5f + h * 0.1f
        val mw = w * 0.08f
        val stroke = Stroke(width = h * 0.015f, cap = StrokeCap.Round)
        if (speaking) {
            val mh = h * 0.08f * talk
            drawOval(color, Offset(w / 2f - mw / 2f, my - mh / 2f), Size(mw, mh))
        } else {
            when (spec.mouth) {
                "smile" -> drawArc(color, 20f, 140f, false, Offset(w / 2f - mw / 2f, my - h * 0.06f), Size(mw, h * 0.08f), style = stroke)
                "frown" -> drawArc(color, 200f, 140f, false, Offset(w / 2f - mw / 2f, my), Size(mw, h * 0.08f), style = stroke)
                "o" -> drawCircle(color, h * 0.03f, Offset(w / 2f, my), style = stroke)
                else -> drawLine(color, Offset(w / 2f - mw / 3f, my), Offset(w / 2f + mw / 3f, my), h * 0.015f, StrokeCap.Round)
            }
        }
    }
}

private fun DrawScope.drawHeart(center: Offset, size: Float, color: Color) {
    val s = size / 2f
    val p = Path().apply {
        moveTo(center.x, center.y + s * 0.9f)
        cubicTo(center.x - s * 1.4f, center.y - s * 0.1f, center.x - s * 0.7f, center.y - s * 1.1f, center.x, center.y - s * 0.4f)
        cubicTo(center.x + s * 0.7f, center.y - s * 1.1f, center.x + s * 1.4f, center.y - s * 0.1f, center.x, center.y + s * 0.9f)
        close()
    }
    drawPath(p, color)
}

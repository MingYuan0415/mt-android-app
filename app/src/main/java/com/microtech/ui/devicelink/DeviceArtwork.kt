package com.microtech.ui.devicelink

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp

enum class Scene { WELCOME, DEVICE, SCAN, PAIR, NETWORK, WORKING, SUCCESS, TROUBLE }

@Composable
internal fun DeviceArtwork(scene: Scene, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val dark = colors.background.luminance() < .5f
    val pulse = if (scene == Scene.SCAN || scene == Scene.WORKING) {
        rememberInfiniteTransition(label = "signal").animateFloat(
            0f, 1f, infiniteRepeatable(tween(2200, easing = LinearEasing), RepeatMode.Restart), label = "range",
        )
    } else null
    val haptic = LocalHapticFeedback.current
    val check = remember { Animatable(0f) }
    LaunchedEffect(scene) {
        if (scene == Scene.SUCCESS) {
            haptic.performHapticFeedback(HapticFeedbackType.Confirm)
            check.animateTo(1f, tween(360))
        }
    }
    Canvas(modifier.widthIn(max = 400.dp).fillMaxWidth().aspectRatio(1.55f)) {
        scale(size.width / 340f, pivot = Offset.Zero) {
            val mint = if (dark) Color(0xff253e36) else Color(0xffdcefe6)
            val warm = if (dark) Color(0xff533d29) else Color(0xffffe4c2)
            val amber = Color(0xffffad60)
            val ink = colors.primary
            drawCircle(warm, 58f, Offset(241f, 109f))
            drawCircle(mint, 91f, Offset(145f, 108f))
            drawCircle(mint, 49f, Offset(85f, 131f))
            drawOval(colors.onBackground.copy(alpha = .075f), Offset(46f, 171f), Size(246f, 20f))
            drawCircle(amber, 5f, Offset(86f, 39f))
            drawCircle(ink, 3f, Offset(304f, 131f))
            sparkle(51f, 86f, ink, 8f)
            sparkle(274f, 43f, amber, 11f)
            sparkle(284f, 163f, ink, 6f)
            pulse?.let {
                drawCircle(ink.copy(alpha = .45f * (1 - it.value)), 64f + it.value * 43f,
                    Offset(170f, 110f), style = Stroke(2f))
            }
            val duo = scene == Scene.WELCOME || scene == Scene.PAIR
            val network = scene == Scene.WORKING || scene == Scene.NETWORK
            if (duo) {
                rotate(-10f, Offset(117f, 108f)) {
                    box(73f, 34f, 87f, 144f, 19f, Color(0xff637f79))
                    box(76f, 33f, 86f, 143f, 19f, Color(0xff233c3a))
                    box(81f, 38f, 76f, 133f, 15f, Color(0xfff7fdf7))
                    box(106f, 42f, 24f, 5f, 3f, Color(0xff233c3a))
                    drawCircle(Color(0xffd6f2e0), 25f, Offset(119f, 99f))
                    if (scene == Scene.PAIR) code(119f, 99f) else signal(119f, 109f, Color(0xff007565))
                    box(97f, 144f, 44f, 8f, 4f, Color(0xff54b4a0))
                }
            }
            val x = if (duo) 208f else if (network) 133f else 170f
            rotate(if (duo) 9f else -5f, Offset(x, 115f)) {
                translate(x - 53f, 52f) { device(scene == Scene.PAIR) }
            }
            if (network) {
                box(198f, 120f, 79f, 31f, 12f, Color(0xff84a9a2))
                box(198f, 116f, 79f, 29f, 12f, Color(0xfffafff5))
                repeat(3) { drawCircle(Color(0xff008475), 2.4f, Offset(215f + 9f * it, 131f)) }
                signal(237f, 100f, ink)
            }
            if (scene == Scene.SUCCESS || scene == Scene.TROUBLE) {
                val ok = scene == Scene.SUCCESS
                val center = Offset(220f, 149f)
                scale(if (ok) .85f + .15f * check.value else 1f, pivot = center) {
                    drawCircle(colors.background, 34f, center)
                    drawCircle(if (ok) Color(0xff007764) else Color(0xffb53636), 30f, center)
                    if (ok) {
                        drawLine(Color.White, Offset(207f, 149f), Offset(216f, 158f), 5f, StrokeCap.Round)
                        drawLine(Color.White, Offset(216f, 158f), Offset(216f + check.value * 18f, 158f - check.value * 19f), 5f, StrokeCap.Round)
                    } else {
                        box(217f, 134f, 6f, 19f, 3f, Color.White)
                        drawCircle(Color.White, 3f, Offset(220f, 161f))
                    }
                }
            }
        }
    }
}

private fun DrawScope.device(pairing: Boolean) {
    box(-4f, 3f, 108f, 128f, 30f, Color(0xff73958e))
    box(103f, 45f, 7f, 25f, 4f, Color(0xff63857f))
    box(0f, 0f, 106f, 128f, 29f, Color(0xff253f3e))
    box(4f, 4f, 98f, 120f, 26f, Color(0xff122d2e))
    drawRoundRect(Brush.verticalGradient(listOf(Color(0xffffb47b), Color(0xffffebbb)), 12f, 91f),
        Offset(10f, 10f), Size(86f, 108f), CornerRadius(21f))
    drawCircle(Color(0xfffff8d9), 16f, Offset(61f, 46f))
    val hills = Path().apply {
        moveTo(10f, 56f); cubicTo(30f, 39f, 53f, 94f, 96f, 56f)
        lineTo(96f, 92f); lineTo(10f, 92f); close()
    }
    drawPath(hills, Color(0xff74c6ab))
    drawPath(Path().apply {
        moveTo(10f, 77f); cubicTo(38f, 89f, 58f, 49f, 96f, 72f)
        lineTo(96f, 97f); quadraticTo(96f, 118f, 75f, 118f)
        lineTo(31f, 118f); quadraticTo(10f, 118f, 10f, 97f); close()
    }, Color(0xff127e71))
    box(37f, 105f, 32f, 3f, 2f, Color.White.copy(alpha = .85f))
    if (pairing) {
        box(23f, 48f, 60f, 26f, 10f, Color.White)
        code(53f, 61f)
    }
}

private fun DrawScope.code(x: Float, y: Float) = repeat(6) {
    drawCircle(Color(0xff006b5b), 2.5f, Offset(x - 17.5f + 7f * it, y))
}

private fun DrawScope.signal(x: Float, y: Float, color: Color) {
    drawCircle(color, 3f, Offset(x, y))
    for (r in listOf(10f, 18f)) {
        drawArc(color, 225f, 90f, false, Offset(x - r, y - r), Size(r * 2, r * 2),
            style = Stroke(4f, cap = StrokeCap.Round))
    }
}

private fun DrawScope.sparkle(x: Float, y: Float, color: Color, r: Float) {
    drawLine(color, Offset(x - r, y), Offset(x + r, y), 3f, StrokeCap.Round)
    drawLine(color, Offset(x, y - r), Offset(x, y + r), 3f, StrokeCap.Round)
}

private fun DrawScope.box(x: Float, y: Float, w: Float, h: Float, r: Float, color: Color) =
    drawRoundRect(color, Offset(x, y), Size(w, h), CornerRadius(r))

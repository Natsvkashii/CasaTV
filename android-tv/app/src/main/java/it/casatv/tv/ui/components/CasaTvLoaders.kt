package it.casatv.tv.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import it.casatv.tv.ui.LocalAppStrings
import it.casatv.tv.ui.theme.CasaText
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.isActive

private class LoaderPathCache {
    val screenClip = Path()
    val wave = Path()
    var clipW = -1f
    var clipH = -1f
}

/**
 * Loading state for channel/VOD lists:
 * CasaTV retro TV rapidly zapping channels + "CARICAMENTO..." with 3 sequential dots.
 * Uses draw-phase / graphicsLayer reads only -> zero recompositions per frame.
 */
@Composable
fun CasaTvZappingLoader(
    modifier: Modifier = Modifier,
    tvSize: Dp = 104.dp,
    showLabel: Boolean = true,
    labelOverride: String? = null,
) {
    val strings = LocalAppStrings.current
    val strokeColor = CasaText
    val elapsedNsState = remember { mutableLongStateOf(0L) }
    val pathCache = remember { LoaderPathCache() }

    LaunchedEffect(Unit) {
        var lastNs = 0L
        var accumNs = 0L
        while (isActive) {
            withFrameNanos { frameNs ->
                if (lastNs == 0L) {
                    lastNs = frameNs
                    return@withFrameNanos
                }
                val dtNs = (frameNs - lastNs).coerceIn(1_000_000L, 40_000_000L)
                lastNs = frameNs
                accumNs += dtNs
                elapsedNsState.longValue = accumNs
            }
        }
    }

    val baseLabel = remember(labelOverride, strings.language) {
        val custom = labelOverride?.trim()?.trimEnd('.', '…')?.takeIf { it.isNotEmpty() }
        if (custom != null) custom.uppercase() else strings.t("CARICAMENTO", "LOADING", "CARGANDO")
    }

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Canvas(modifier = Modifier.size(tvSize)) {
            val elapsedSec = elapsedNsState.longValue / 1_000_000_000f
            val zapStepMs = 185L
            val elapsedMs = elapsedNsState.longValue / 1_000_000L
            val channelIdx = ((elapsedMs / zapStepMs) % 6L).toInt()
            val withinZapMs = (elapsedMs % zapStepMs)
            val inStatic = withinZapMs < 28L
            val knobDeg = ((elapsedMs / zapStepMs) * 36f) % 360f
            val jitter = if (inStatic) sin(elapsedSec * 90.0).toFloat() * 1.4f else 0f

            drawRetroTvChassis(
                strokeColor = strokeColor,
                leftAntDeg = jitter,
                rightAntDeg = jitter * 0.7f,
                knob1Deg = knobDeg,
                knob2Deg = -34f,
                pathCache = pathCache,
            ) { crtLeft, crtTop, crtW, crtH, u ->
                if (inStatic) {
                    drawAnalogSnow(crtLeft, crtTop, crtW, crtH, seed = (elapsedMs / 16L).toInt())
                } else {
                    drawMiniChannel(
                        idx = channelIdx,
                        left = crtLeft,
                        top = crtTop,
                        width = crtW,
                        height = crtH,
                        u = u,
                        elapsedSec = elapsedSec,
                        wave = pathCache.wave,
                    )
                }
                drawCrtScanlines(crtLeft, crtTop, crtW, crtH, u)
            }
        }

        if (showLabel) {
            Spacer(Modifier.height(10.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                Text(
                    text = baseLabel,
                    color = CasaText.copy(alpha = 0.88f),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 2.4.sp,
                )
                for (dotIdx in 1..3) {
                    Text(
                        text = ".",
                        color = CasaText.copy(alpha = 0.88f),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.graphicsLayer {
                            val step = ((elapsedNsState.longValue / 340_000_000L) % 4L).toInt()
                            alpha = if (step >= dotIdx) 1f else 0f
                        },
                    )
                }
            }
        }
    }
}

/**
 * Signal indicator using the CasaTV retro TV logo:
 * - [seeking] == true: V-antennas animate side to side searching for signal inside Player tuning.
 * - [seeking] == false: antennas stopped, CRT displays classic analog gray no-signal snow.
 */
@Composable
fun CasaTvSignalLoader(
    seeking: Boolean,
    modifier: Modifier = Modifier,
    tvSize: Dp = 112.dp,
    strokeColor: Color = Color.White,
) {
    val elapsedNsState = remember { mutableLongStateOf(0L) }
    val pathCache = remember { LoaderPathCache() }

    LaunchedEffect(seeking) {
        if (!seeking) return@LaunchedEffect
        var lastNs = 0L
        var accumNs = 0L
        while (isActive) {
            withFrameNanos { frameNs ->
                if (lastNs == 0L) {
                    lastNs = frameNs
                    return@withFrameNanos
                }
                val dtNs = (frameNs - lastNs).coerceIn(1_000_000L, 40_000_000L)
                lastNs = frameNs
                accumNs += dtNs
                elapsedNsState.longValue = accumNs
            }
        }
    }

    Canvas(modifier = modifier.size(tvSize)) {
        val elapsedSec = if (seeking) elapsedNsState.longValue / 1_000_000_000f else 0f
        val leftAntDeg = if (seeking) sin(elapsedSec * 5.2).toFloat() * 19f else 0f
        val rightAntDeg = if (seeking) -cos(elapsedSec * 4.4).toFloat() * 16f else 0f

        drawRetroTvChassis(
            strokeColor = strokeColor,
            leftAntDeg = leftAntDeg,
            rightAntDeg = rightAntDeg,
            knob1Deg = if (seeking) elapsedSec * 28f else 0f,
            knob2Deg = if (seeking) -36f else 0f,
            pathCache = pathCache,
        ) { crtLeft, crtTop, crtW, crtH, u ->
            if (seeking) {
                drawRect(Color(0xFF0A0D12), Offset(crtLeft, crtTop), Size(crtW, crtH))
                val cx = crtLeft + crtW / 2f
                val cy = crtTop + crtH / 2f
                val phase = (elapsedSec * 1.45f) % 1f
                for (k in 0 until 3) {
                    val p = (phase + k * 0.33f) % 1f
                    drawCircle(
                        color = Color.White.copy(alpha = (1f - p) * 0.85f),
                        radius = (10f + p * 64f) * u,
                        center = Offset(cx, cy),
                        style = Stroke(width = 4.2f * u),
                    )
                }
                drawCircle(Color.White, 8.5f * u, Offset(cx, cy))
                drawCrtScanlines(crtLeft, crtTop, crtW, crtH, u)
            } else {
                // Classic analog gray no-signal TV snow (TV antennas stopped)
                drawAnalogSnow(crtLeft, crtTop, crtW, crtH, seed = 42)
                drawCrtScanlines(crtLeft, crtTop, crtW, crtH, u)
            }
        }
    }
}

private fun DrawScope.drawRetroTvChassis(
    strokeColor: Color,
    leftAntDeg: Float,
    rightAntDeg: Float,
    knob1Deg: Float,
    knob2Deg: Float,
    pathCache: LoaderPathCache,
    drawScreenContent: DrawScope.(crtLeft: Float, crtTop: Float, crtW: Float, crtH: Float, u: Float) -> Unit,
) {
    val u = size.minDimension / 512f
    val ox = (size.width - 512f * u) / 2f
    val oy = (size.height - 512f * u) / 2f
    fun px(x: Float, y: Float) = Offset(ox + x * u, oy + y * u)

    val antPivot = px(256f, 175f)
    rotate(degrees = leftAntDeg, pivot = antPivot) {
        drawLine(strokeColor, antPivot, px(175f, 75f), 11f * u, StrokeCap.Round)
    }
    rotate(degrees = rightAntDeg, pivot = antPivot) {
        drawLine(strokeColor, antPivot, px(345f, 60f), 11f * u, StrokeCap.Round)
    }

    val legStroke = 12f * u
    drawLine(strokeColor, px(148f, 390f), px(122f, 445f), legStroke, StrokeCap.Round)
    drawLine(strokeColor, px(186f, 390f), px(172f, 430f), legStroke, StrokeCap.Round)
    drawLine(strokeColor, px(326f, 390f), px(340f, 430f), legStroke, StrokeCap.Round)
    drawLine(strokeColor, px(364f, 390f), px(390f, 445f), legStroke, StrokeCap.Round)

    drawRoundRect(
        color = Color(0xFF0A0A0A),
        topLeft = px(66f, 175f),
        size = Size(380f * u, 215f * u),
        cornerRadius = CornerRadius(36f * u, 36f * u),
    )
    drawRoundRect(
        color = strokeColor,
        topLeft = px(66f, 175f),
        size = Size(380f * u, 215f * u),
        cornerRadius = CornerRadius(36f * u, 36f * u),
        style = Stroke(width = 11f * u, cap = StrokeCap.Round, join = StrokeJoin.Round),
    )

    val crtLeft = ox + 90f * u
    val crtTop = oy + 198f * u
    val crtW = 218f * u
    val crtH = 169f * u
    val crtCorner = 26f * u

    if (pathCache.clipW != size.width || pathCache.clipH != size.height) {
        pathCache.clipW = size.width
        pathCache.clipH = size.height
        pathCache.screenClip.reset()
        pathCache.screenClip.addRoundRect(
            RoundRect(
                rect = Rect(crtLeft, crtTop, crtLeft + crtW, crtTop + crtH),
                cornerRadius = CornerRadius(crtCorner, crtCorner),
            ),
        )
    }

    clipPath(pathCache.screenClip) {
        drawScreenContent(crtLeft, crtTop, crtW, crtH, u)
    }

    drawRoundRect(
        color = strokeColor,
        topLeft = Offset(crtLeft, crtTop),
        size = Size(crtW, crtH),
        cornerRadius = CornerRadius(crtCorner, crtCorner),
        style = Stroke(width = 10f * u, cap = StrokeCap.Round, join = StrokeJoin.Round),
    )

    val dial1 = px(377f, 230f)
    drawCircle(strokeColor, 18f * u, dial1, style = Stroke(8f * u))
    rotate(degrees = knob1Deg, pivot = dial1) {
        drawLine(strokeColor, Offset(dial1.x, dial1.y - 10f * u), Offset(dial1.x, dial1.y + 4f * u), 6f * u, StrokeCap.Round)
    }

    val dial2 = px(377f, 282f)
    drawCircle(strokeColor, 18f * u, dial2, style = Stroke(8f * u))
    rotate(degrees = knob2Deg, pivot = dial2) {
        drawLine(strokeColor, Offset(dial2.x + 8f * u, dial2.y), Offset(dial2.x - 4f * u, dial2.y), 6f * u, StrokeCap.Round)
    }

    val spkStroke = 7f * u
    drawLine(strokeColor, px(346f, 316f), px(408f, 316f), spkStroke, StrokeCap.Round)
    drawLine(strokeColor, px(346f, 331f), px(408f, 331f), spkStroke, StrokeCap.Round)
    drawLine(strokeColor, px(346f, 346f), px(408f, 346f), spkStroke, StrokeCap.Round)
    drawLine(strokeColor, px(346f, 361f), px(408f, 361f), spkStroke, StrokeCap.Round)
}

private val ANALOG_GRAY_SHADES = arrayOf(
    Color(0xFF202020),
    Color(0xFF3E3E3E),
    Color(0xFF666666),
    Color(0xFF909090),
    Color(0xFFB8B8B8),
    Color(0xFFDADADA),
)

private fun DrawScope.drawAnalogSnow(
    left: Float,
    top: Float,
    width: Float,
    height: Float,
    seed: Int,
) {
    drawRect(Color(0xFF555555), Offset(left, top), Size(width, height))
    val cols = 18
    val rows = 14
    val cellW = width / cols
    val cellH = height / rows
    for (r in 0 until rows) {
        for (c in 0 until cols) {
            val h = ((r * 73856093) xor (c * 19349663) xor (seed * 83492791)) and 0x7FFFFFFF
            val shade = ANALOG_GRAY_SHADES[h % ANALOG_GRAY_SHADES.size]
            drawRect(
                color = shade,
                topLeft = Offset(left + c * cellW, top + r * cellH),
                size = Size(cellW + 0.6f, cellH + 0.6f),
            )
        }
    }
    // Classic analog interference bar near lower-middle
    drawRect(
        color = Color(0x2EFFFFFF),
        topLeft = Offset(left, top + height * 0.62f),
        size = Size(width, cellH * 1.1f),
    )
}

private fun DrawScope.drawCrtScanlines(
    left: Float,
    top: Float,
    width: Float,
    height: Float,
    u: Float,
) {
    val step = 11f * u
    var sy = top + step
    while (sy < top + height) {
        drawLine(Color.Black.copy(alpha = 0.22f), Offset(left, sy), Offset(left + width, sy), 1.5f * u)
        sy += step
    }
}

private fun DrawScope.drawMiniChannel(
    idx: Int,
    left: Float,
    top: Float,
    width: Float,
    height: Float,
    u: Float,
    elapsedSec: Float,
    wave: Path,
) {
    val cx = left + width / 2f
    val cy = top + height / 2f
    val white = Color.White
    val dim = Color.White.copy(alpha = 0.34f)
    when (idx % 6) {
        0 -> {
            drawRect(Color(0xFF141414), Offset(left, top), Size(width, height))
            drawLine(dim, Offset(left, cy), Offset(left + width, cy), 2.5f * u)
            drawLine(dim, Offset(cx, top), Offset(cx, top + height), 2.5f * u)
            drawCircle(white, 46f * u, Offset(cx, cy), style = Stroke(4f * u))
            drawCircle(white, 7f * u, Offset(cx, cy))
        }
        1 -> {
            drawRect(Color(0xFF0A0E16), Offset(left, top), Size(width, height))
            drawRect(Color.Black, Offset(left, top), Size(width, 26f * u))
            drawRect(Color.Black, Offset(left, top + height - 26f * u), Size(width, 26f * u))
            wave.reset()
            wave.moveTo(cx - 12f * u, cy - 16f * u)
            wave.lineTo(cx + 18f * u, cy)
            wave.lineTo(cx - 12f * u, cy + 16f * u)
            wave.close()
            drawPath(wave, white)
        }
        2 -> {
            drawRect(Color(0xFF0D1812), Offset(left, top), Size(width, height))
            val ballT = (elapsedSec * 2.4f) % 1f
            val bx = (left + 28f * u) + (width - 56f * u) * ballT
            val by = (top + height - 30f * u) - sin(ballT * PI).toFloat() * (height * 0.54f)
            drawLine(dim, Offset(left + 20f * u, top + height - 28f * u), Offset(left + width - 20f * u, top + height - 28f * u), 3f * u)
            drawCircle(white, 10f * u, Offset(bx, by))
        }
        3 -> {
            drawRect(Color(0xFF181012), Offset(left, top), Size(width, height))
            drawCircle(white, 34f * u, Offset(cx, cy - 10f * u), style = Stroke(3.5f * u))
            drawRect(white, Offset(left + 20f * u, top + height - 34f * u), Size(width - 40f * u, 11f * u))
            drawCircle(Color(0xFFE50914), 6f * u, Offset(left + 26f * u, top + 20f * u))
        }
        4 -> {
            drawRect(Color(0xFF14111B), Offset(left, top), Size(width, height))
            val barW = 14f * u
            val gap = 10f * u
            val startX = cx - ((5 * barW + 4 * gap) / 2f)
            val bottomY = top + height - 34f * u
            for (i in 0 until 5) {
                val hFrac = 0.35f + 0.60f * ((sin(elapsedSec * 9.0 + i * 1.4) + 1.0) * 0.5).toFloat()
                val bh = (height * 0.56f) * hFrac
                drawRoundRect(white, Offset(startX + i * (barW + gap), bottomY - bh), Size(barW, bh), CornerRadius(4f * u, 4f * u))
            }
        }
        else -> {
            drawRect(Color(0xFF0C161D), Offset(left, top), Size(width, height))
            drawCircle(white, 16f * u, Offset(left + width * 0.72f, top + 34f * u))
            wave.reset()
            wave.moveTo(left, cy + 16f * u)
            wave.quadraticTo(left + width * 0.35f, cy - 12f * u, cx + 10f * u, cy + 16f * u)
            wave.quadraticTo(left + width * 0.80f, cy + 36f * u, left + width, cy + 8f * u)
            drawPath(wave, white, style = Stroke(5f * u, cap = StrokeCap.Round))
        }
    }
}

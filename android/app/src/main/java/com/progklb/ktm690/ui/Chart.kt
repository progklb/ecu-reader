package com.progklb.ktm690.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

class ChartLine(val label: String, val color: Color, val t: DoubleArray, val v: DoubleArray)
class ChartMark(val t: Double, val color: Color)

/** The visible time range of a zoomable chart, shared by every panel in the viewer. */
class TimeWindow(val start: Double, val end: Double) {
    val span get() = end - start
}

private fun niceStep(range: Double, target: Int): Double {
    if (range <= 0) return 1.0
    val raw = range / target
    val mag = 10.0.pow(floor(log10(raw)))
    val n = raw / mag
    return mag * when {
        n < 1.5 -> 1.0
        n < 3.5 -> 2.0
        n < 7.5 -> 5.0
        else -> 10.0
    }
}

private fun fmtNum(v: Double, step: Double) = when {
    step >= 1 -> "%.0f".format(v)
    step >= 0.1 -> "%.1f".format(v)
    else -> "%.2f".format(v)
}

private fun fmtTime(t: Double, step: Double): String {
    val s = if (kotlin.math.abs(t) < 1e-6) 0.0 else t
    if (s >= 60 && step >= 1) {
        val m = (s / 60).toInt()
        return "%d:%02d".format(m, (s - m * 60).toInt())
    }
    return if (step >= 1) "%.0fs".format(s) else "%.1fs".format(s)
}

/**
 * A time-series chart drawn on a Canvas. Draws only the visible samples and,
 * when there are more samples than pixels, a min/max band per pixel column,
 * so a long ride still draws quickly. A gap of more than [gapS] seconds
 * between readings (a reconnect) breaks the line.
 */
@Composable
fun TimeChart(
    lines: List<ChartLine>,
    xStart: Double,
    xEnd: Double,
    modifier: Modifier = Modifier,
    height: Dp = 170.dp,
    yMin: Double? = null,
    yMax: Double? = null,
    yFloorSpan: Double = 1.0,
    marks: List<ChartMark> = emptyList(),
    cursor: Double? = null,
    gapS: Double = 2.5,
    onZoom: ((TimeWindow) -> Unit)? = null,
    onTap: ((Double) -> Unit)? = null,
    onDoubleTap: (() -> Unit)? = null,
) {
    val measurer = rememberTextMeasurer()
    val labelStyle = TextStyle(color = Color(0xFF9AA3AD), fontSize = 10.sp)
    // Gesture handlers read the latest window through these, so a pinch isn't
    // restarted every time the window it changes is redrawn.
    val range by rememberUpdatedState(xStart to xEnd)
    val zoomCb by rememberUpdatedState(onZoom)
    val tapCb by rememberUpdatedState(onTap)
    val doubleCb by rememberUpdatedState(onDoubleTap)
    var gestures = Modifier.fillMaxWidth()
    if (onZoom != null) {
        gestures = gestures.pointerInput(Unit) {
            detectTransformGestures { centroid, pan, zoom, _ ->
                val (x0, x1) = range
                val w = size.width.toDouble().coerceAtLeast(1.0)
                val span = x1 - x0
                val newSpan = (span / zoom).coerceAtLeast(0.5)
                val anchor = x0 + centroid.x / w * span
                val s = anchor - centroid.x / w * newSpan - pan.x / w * newSpan
                zoomCb?.invoke(TimeWindow(s, s + newSpan))
            }
        }
    }
    if (onTap != null || onDoubleTap != null) {
        gestures = gestures.pointerInput(Unit) {
            detectTapGestures(
                onTap = { p -> val (x0, x1) = range; tapCb?.invoke(x0 + p.x / size.width * (x1 - x0)) },
                onDoubleTap = { doubleCb?.invoke() },
            )
        }
    }
    Box(
        modifier
            .fillMaxWidth()
            .height(height)
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xFF181B1F))
    ) {
        Canvas(gestures.height(height)) {
            val left = 44f
            val bottom = size.height - 30f
            val top = 10f
            val right = size.width - 6f
            val w = right - left
            val h = bottom - top
            val span = (xEnd - xStart).coerceAtLeast(1e-6)

            // Y range: fixed, or from the visible data.
            var lo = yMin ?: Double.POSITIVE_INFINITY
            var hi = yMax ?: Double.NEGATIVE_INFINITY
            if (yMin == null || yMax == null) {
                for (l in lines) {
                    val i0 = lowerBound(l.t, xStart); val i1 = lowerBound(l.t, xEnd)
                    for (i in i0 until min(i1 + 1, l.t.size)) {
                        if (yMin == null) lo = min(lo, l.v[i])
                        if (yMax == null) hi = max(hi, l.v[i])
                    }
                }
                if (lo == Double.POSITIVE_INFINITY) lo = yMin ?: 0.0
                if (hi == Double.NEGATIVE_INFINITY) hi = yMax ?: (lo + yFloorSpan)
                if (hi - lo < yFloorSpan) {
                    val mid = (hi + lo) / 2
                    lo = if (yMin != null) lo else mid - yFloorSpan / 2
                    hi = lo + yFloorSpan
                } else {
                    val pad = (hi - lo) * 0.08
                    if (yMin == null) lo -= pad
                    if (yMax == null) hi += pad
                }
            }
            val yr = (hi - lo).coerceAtLeast(1e-9)
            fun xp(t: Double) = (left + (t - xStart) / span * w).toFloat()
            fun yp(v: Double) = (bottom - (v - lo) / yr * h).toFloat()

            // Grid and labels.
            val ys = niceStep(yr, 4)
            var gy = ceil(lo / ys) * ys
            while (gy <= hi + 1e-9) {
                val y = yp(gy)
                drawLine(Color(0xFF2A2F35), Offset(left, y), Offset(right, y), 1f)
                drawText(measurer, fmtNum(gy, ys), Offset(2f, y - 7f), labelStyle)
                gy += ys
            }
            val xs = niceStep(span, 5)
            var gx = ceil(xStart / xs) * xs
            while (gx <= xEnd + 1e-9) {
                val x = xp(gx)
                drawLine(Color(0xFF23272C), Offset(x, top), Offset(x, bottom), 1f)
                drawText(measurer, fmtTime(gx, xs), Offset(x - 10f, bottom + 2f), labelStyle)
                gx += xs
            }

            // Marker and flag lines.
            for (m in marks) {
                if (m.t < xStart || m.t > xEnd) continue
                val x = xp(m.t)
                drawLine(m.color, Offset(x, top), Offset(x, bottom), 2f,
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 5f)))
            }

            clipRect(left, top, right, bottom) {
                for (l in lines) drawSeries(l, xStart, xEnd, left, w, gapS, ::xp, ::yp)
            }

            cursor?.let {
                if (it in xStart..xEnd) drawLine(Color.White, Offset(xp(it), top), Offset(xp(it), bottom), 1.5f)
            }
        }
    }
}

private fun lowerBound(t: DoubleArray, x: Double): Int {
    var lo = 0; var hi = t.size
    while (lo < hi) { val m = (lo + hi) ushr 1; if (t[m] < x) lo = m + 1 else hi = m }
    return lo
}

private fun DrawScope.drawSeries(
    l: ChartLine, xStart: Double, xEnd: Double, left: Float, w: Float, gapS: Double,
    xp: (Double) -> Float, yp: (Double) -> Float,
) {
    if (l.t.isEmpty()) return
    val i0 = max(0, lowerBound(l.t, xStart) - 1)
    val i1 = min(l.t.size, lowerBound(l.t, xEnd) + 1)
    if (i1 - i0 <= 0) return
    val path = Path()
    val cols = w.toInt().coerceAtLeast(1)
    if (i1 - i0 > cols * 2) {
        // Min/max per pixel column.
        val mins = DoubleArray(cols) { Double.NaN }
        val maxs = DoubleArray(cols) { Double.NaN }
        val span = xEnd - xStart
        for (i in i0 until i1) {
            val c = ((l.t[i] - xStart) / span * cols).toInt()
            if (c < 0 || c >= cols) continue
            val v = l.v[i]
            if (mins[c].isNaN() || v < mins[c]) mins[c] = v
            if (maxs[c].isNaN() || v > maxs[c]) maxs[c] = v
        }
        var started = false
        for (c in 0 until cols) {
            if (mins[c].isNaN()) { started = false; continue }
            val x = left + c
            if (!started) { path.moveTo(x, yp(mins[c])); started = true } else path.lineTo(x, yp(mins[c]))
            if (maxs[c] != mins[c]) path.lineTo(x, yp(maxs[c]))
        }
    } else {
        var prevT = Double.NaN
        for (i in i0 until i1) {
            val x = xp(l.t[i]); val y = yp(l.v[i])
            if (prevT.isNaN() || abs(l.t[i] - prevT) > gapS) path.moveTo(x, y) else path.lineTo(x, y)
            prevT = l.t[i]
        }
        if (i1 - i0 == 1) drawCircle(l.color, 3f, Offset(xp(l.t[i0]), yp(l.v[i0])))
    }
    drawPath(path, l.color, style = Stroke(width = 3f))
}

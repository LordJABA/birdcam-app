package com.local.birdcam

import kotlin.math.roundToInt

data class Roi(
    val x: Float = 46f,
    val y: Float = 18f,
    val w: Float = 34f,
    val h: Float = 36f
)

enum class Corner {
    NW, NE, SW, SE
}

typealias Shutter = String

val SHUTTERS = listOf("1/8000", "1/4000", "1/2000", "1/1000", "1/500", "Auto")
val ISOS = listOf(100, 200, 400, 800, 1600, 3200)

data class Sense(val label: String, val value: Int)

val SENSES = listOf(
    Sense("Hair", 5),
    Sense("Light", 14),
    Sense("Normal", 22),
    Sense("Firm", 45),
    Sense("Heavy", 75)
)

private val MARK_D = floatArrayOf(0f, 0.33f, 0.67f, 1f, 1.43f, 2.22f, 3.33f, 5f, 6.67f)

fun marksFor(maxD: Float): List<Float> {
    val body = MARK_D.filter { it > 0f && it < maxD - 0.05f }
    return listOf(0f) + body + maxD
}

fun sliderToDiopter(progress: Int, marks: List<Float>): Float {
    if (marks.size < 2) return 0f
    val clampedProgress = progress.coerceIn(0, 1000)
    val t = (clampedProgress / 1000f) * (marks.size - 1)
    val i = (marks.size - 2).coerceAtMost(t.toInt())
    val f = t - i
    return marks[i] * (1f - f) + marks[i + 1] * f
}

fun diopterToSlider(diopter: Float, marks: List<Float>): Int {
    if (marks.size < 2) return 0
    val clamped = diopter.coerceIn(marks.first(), marks.last())
    var i = 0
    while (i < marks.size - 2 && clamped > marks[i + 1] + 1e-6f) {
        i++
    }
    val span = if (marks[i + 1] - marks[i] != 0f) marks[i + 1] - marks[i] else 1f
    val f = ((clamped - marks[i]) / span).coerceIn(0f, 1f)
    return (((i + f) / (marks.size - 1)) * 1000).roundToInt()
}

fun formatFocus(diopter: Float): String {
    if (diopter < 0.08f) return "Infinity"
    val cm = (100f / diopter).roundToInt()
    if (cm >= 100) {
        val meters = cm / 100f
        val rounded = if (meters >= 10f) meters.roundToInt().toFloat() else (meters * 10f).roundToInt() / 10f
        return "$rounded m"
    }
    return "$cm cm"
}

fun engineerFocus(diopter: Float): String {
    if (diopter < 0.08f) return "0.00D (infinity)"
    val approxM = 1f / diopter
    return String.format(java.util.Locale.US, "%.2fD (~%.2fm)", diopter, approxM)
}

data class FocusTick(val pct: Float, val label: String)

fun focusTicks(marks: List<Float>): List<FocusTick> {
    val all = marks.mapIndexed { i, d ->
        FocusTick(
            pct = (i.toFloat() / (marks.size - 1)) * 100f,
            label = if (d < 0.08f) "∞" else formatFocus(d)
        )
    }
    if (all.isEmpty()) return emptyList()
    val picked = mutableListOf(all.first())
    for (tick in all.drop(1).dropLast(1)) {
        if (tick.pct - picked.last().pct >= 18f) {
            picked.add(tick)
        }
    }
    val last = all.last()
    if (picked.size > 1 && last.pct - picked.last().pct < 18f) {
        picked.removeAt(picked.size - 1)
    }
    picked.add(last)
    return picked
}

fun thresholdHint(value: Int): String {
    return when {
        value <= 10 -> "Catches a twitch. Twigs will too."
        value <= 18 -> "Small movement counts."
        value <= 32 -> "Ignores a little wind."
        value <= 60 -> "Waits for a real visitor."
        else -> "Only a large move."
    }
}

fun senseLabel(value: Int): String {
    return SENSES.find { it.value == value }?.label ?: value.toString()
}

enum class LightWord(val label: String) {
    UNKNOWN("Waiting"), EVEN("Even"), DARK("Dark"), HOT("Hot")
}

data class ExposureResult(val word: LightWord, val line: String)

fun exposure(meanLuma: Int, clippedHighlightPercent: Float): ExposureResult {
    if (meanLuma < 0) return ExposureResult(LightWord.UNKNOWN, "EV:--")
    return when {
        clippedHighlightPercent >= 2f -> {
            val clip = clippedHighlightPercent.coerceIn(0.5f, 100f)
            ExposureResult(LightWord.HOT, String.format(java.util.Locale.US, "EV:CLIP(%.1f%%)", clip))
        }
        meanLuma < 35 -> ExposureResult(LightWord.DARK, "EV:DARK($meanLuma)")
        meanLuma > 215 -> ExposureResult(LightWord.HOT, "EV:BRIGHT($meanLuma)")
        else -> ExposureResult(LightWord.EVEN, "EV:OK($meanLuma)")
    }
}

fun clampRoi(roi: Roi): Roi {
    val w = roi.w.coerceIn(10f, 100f)
    val h = roi.h.coerceIn(10f, 100f)
    val x = roi.x.coerceIn(0f, 100f - w)
    val y = roi.y.coerceIn(0f, 100f - h)
    return Roi(x, y, w, h)
}

fun roiWithinFillCenterCrop(roi: Roi, viewAspect: Float, viewportAspect: Float): Roi {
    if (viewAspect <= 0f || viewportAspect <= 0f) return roi

    val visibleWidth = if (viewAspect < viewportAspect) viewAspect / viewportAspect else 1f
    val visibleHeight = if (viewAspect > viewportAspect) viewportAspect / viewAspect else 1f
    val left = (1f - visibleWidth) / 2f
    val top = (1f - visibleHeight) / 2f

    return Roi(
        x = (left + roi.x / 100f * visibleWidth) * 100f,
        y = (top + roi.y / 100f * visibleHeight) * 100f,
        w = roi.w / 100f * visibleWidth * 100f,
        h = roi.h / 100f * visibleHeight * 100f
    )
}

fun resizeRoi(start: Roi, corner: Corner, dx: Float, dy: Float): Roi {
    var x = start.x
    var y = start.y
    var w = start.w
    var h = start.h

    if (corner == Corner.NW || corner == Corner.SW) {
        x += dx
        w -= dx
    } else {
        w += dx
    }

    if (corner == Corner.NW || corner == Corner.NE) {
        y += dy
        h -= dy
    } else {
        h += dy
    }

    if (w < 10f) {
        if (corner == Corner.NW || corner == Corner.SW) x -= (10f - w)
        w = 10f
    }
    if (h < 10f) {
        if (corner == Corner.NW || corner == Corner.NE) y -= (10f - h)
        h = 10f
    }

    return Roi(x, y, w, h)
}

fun <T> nextOf(list: List<T>, current: T): T {
    val idx = list.indexOf(current)
    if (idx == -1) return list.first()
    return list[(idx + 1) % list.size]
}

fun formatDelay(seconds: Float): String {
    if (seconds <= 0f) return "Off"
    return String.format(java.util.Locale.US, "%.1fs", seconds)
}

package io.github.hirojbagde8.focusstackpro.camera

import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.RggbChannelVector
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Focus range of a bracket in dioptres. [near] is the larger number. */
data class FocusRange(val near: Float, val far: Float) {
    val span: Float get() = abs(near - far)

    /**
     * Lens positions from near to far. Equal steps in dioptres give every frame the same share of
     * in-focus depth, so the overlap between neighbours is even across the whole range.
     */
    fun positions(frames: Int): List<Float> =
        if (frames <= 1) listOf(near) else List(frames) { near + (far - near) * it / (frames - 1) }
}

object Optics {
    const val MIN_FRAMES = 2
    const val MAX_FRAMES = 200

    /** Blur, in photo pixels, allowed halfway between two neighbouring frames. */
    private const val SHARP_PIXELS = 1.5f

    /** Frames needed to cover [range] with no soft gaps: blur diameter = f^2 / N * defocus in dioptres. */
    fun framesFor(lens: Lens, range: FocusRange, extraZoom: Float = 1f): Int {
        val f = lens.focalLength / 1000f
        val step = 2f * SHARP_PIXELS * (lens.pixelPitchMm / extraZoom / 1000f) * lens.aperture / (f * f)
        return (ceil(range.span / step).toInt() + 1).coerceIn(3, MAX_FRAMES)
    }

    /** Focus as a point on the lens travel: 0.00 is as close as the lens goes, 1.00 is infinity. */
    fun position(lens: Lens, dioptres: Float): String =
        String.format(Locale.US, "%.2f", if (lens.closest > 0) (1 - dioptres / lens.closest).coerceIn(0f, 1f) else 1f)

    fun distance(lens: Lens, dioptres: Float): String = when {
        !lens.calibrated -> "${(100 * dioptres / lens.closest).roundToInt()}"
        dioptres < 0.05f -> "∞"
        dioptres < 1f -> String.format(Locale.US, "%.1f m", 1 / dioptres)
        else -> String.format(Locale.US, "%.1f cm", 100 / dioptres)
    }

    fun shutter(ns: Long): String {
        val s = ns / 1e9
        return if (s >= 0.4) String.format(Locale.US, "%.1f s", s) else "1/${(1 / s).roundToInt()}"
    }

    private val ISO = listOf(
        25, 32, 40, 50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000, 1250, 1600, 2000,
        2500, 3200, 4000, 5000, 6400, 8000, 10000, 12800,
    )
    private val SHUTTER = listOf(
        8000, 6400, 5000, 4000, 3200, 2500, 2000, 1600, 1250, 1000, 800, 640, 500, 400, 320, 250, 200, 160, 125,
        100, 80, 60, 50, 40, 30, 25, 20, 15, 13, 10, 8, 6, 5, 4, 3,
    ).map { 1_000_000_000L / it } + listOf(400L, 500L, 600L, 800L, 1000L, 1300L, 1600L, 2000L, 2500L, 3200L, 4000L)
        .map { it * 1_000_000L }

    fun isoStops(lens: Lens): List<Int> {
        val r = lens.isoRange ?: return emptyList()
        return (listOf(r.lower) + ISO.filter { it > r.lower && it < r.upper } + r.upper).distinct()
    }

    fun shutterStops(lens: Lens): List<Long> {
        val r = lens.shutterRange ?: return emptyList()
        return SHUTTER.filter { it in r.lower..r.upper }
    }

    val kelvinStops: List<Int> = (2300..9000 step 100).toList()

    /** Channel gains that make a surface lit by a [kelvin] light source look neutral. */
    fun gains(lens: Lens, kelvin: Int): RggbChannelVector {
        val (x, y) = chromaticity(kelvin.toDouble())
        val xyz = doubleArrayOf(x / y, 1.0, (1 - x - y) / y)
        val transforms = lens.colourTransforms
        val rgb = if (transforms != null) {
            // The phone's own calibration, blended between its warm (2856 K) and daylight (6504 K) entries.
            val warm = multiply(transforms.first, xyz)
            val cool = transforms.second?.let { multiply(it, xyz) } ?: warm
            val t = ((1.0 / 2856 - 1.0 / kelvin) / (1.0 / 2856 - 1.0 / 6504)).coerceIn(0.0, 1.0)
            DoubleArray(3) { warm[it] * (1 - t) + cool[it] * t }
        } else {
            doubleArrayOf(
                (3.2406 * xyz[0] - 1.5372 * xyz[1] - 0.4986 * xyz[2]) / 2.0,
                -0.9689 * xyz[0] + 1.8758 * xyz[1] + 0.0415 * xyz[2],
                (0.0557 * xyz[0] - 0.2040 * xyz[1] + 1.0570 * xyz[2]) / 1.7,
            )
        }
        val g = max(rgb[1], 0.05)
        val r = (g / max(rgb[0], 0.05)).coerceIn(0.4, 6.0)
        val b = (g / max(rgb[2], 0.05)).coerceIn(0.4, 6.0)
        val floor = min(1.0, min(r, b))
        return RggbChannelVector((r / floor).toFloat(), (1 / floor).toFloat(), (1 / floor).toFloat(), (b / floor).toFloat())
    }

    /** Built-in setting closest to a colour temperature, for phones without manual white balance. */
    fun nearestMode(lens: Lens, kelvin: Int): Int = listOf(
        CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT to 2800,
        CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT to 4200,
        CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT to 5500,
        CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT to 6500,
        CameraMetadata.CONTROL_AWB_MODE_SHADE to 7500,
    ).filter { it.first in lens.whiteBalanceModes }
        .minByOrNull { abs(it.second - kelvin) }?.first ?: CameraMetadata.CONTROL_AWB_MODE_AUTO

    private fun multiply(m: ColorSpaceTransform, v: DoubleArray) = DoubleArray(3) { row ->
        (0..2).sumOf { column -> m.getElement(column, row).toDouble() * v[column] }
    }

    /** CIE xy of a black body, cubic approximation by Kim et al. */
    private fun chromaticity(t: Double): Pair<Double, Double> {
        val x = if (t <= 4000) {
            -0.2661239e9 / (t * t * t) - 0.2343589e6 / (t * t) + 0.8776956e3 / t + 0.179910
        } else {
            -3.0258469e9 / (t * t * t) + 2.1070379e6 / (t * t) + 0.2226347e3 / t + 0.240390
        }
        val y = when {
            t <= 2222 -> -1.1063814 * x * x * x - 1.34811020 * x * x + 2.18555832 * x - 0.20219683
            t <= 4000 -> -0.9549476 * x * x * x - 1.37418593 * x * x + 2.09137015 * x - 0.16748867
            else -> 3.0817580 * x * x * x - 5.87338670 * x * x + 3.75112997 * x - 0.37001483
        }
        return x to y
    }
}

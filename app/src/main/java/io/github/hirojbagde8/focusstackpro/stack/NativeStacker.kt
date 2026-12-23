package io.github.hirojbagde8.focusstackpro.stack

import android.graphics.Bitmap
import java.nio.ByteBuffer

/** Thin binding to the C++ engine in `src/main/cpp`. Use [StackEngine] instead of calling this directly. */
internal object NativeStacker {
    const val HISTOGRAM_BINS = 64
    const val TILES_X = 12
    const val TILES_Y = 9
    const val TILES = TILES_X * TILES_Y

    init {
        System.loadLibrary("focusstack")
    }

    @JvmStatic external fun create(
        frames: Int, width: Int, height: Int, method: Int, radius: Int, smoothing: Int,
        align: Boolean, anchor: Int, matchExposure: Boolean,
    ): Long

    @JvmStatic external fun destroy(handle: Long)
    @JvmStatic external fun addAlignmentFrame(handle: Long, bitmap: Bitmap): Boolean
    @JvmStatic external fun finishAlignment(handle: Long)
    @JvmStatic external fun addFrame(handle: Long, pass: Int, index: Int, bitmap: Bitmap)
    @JvmStatic external fun finishPass(handle: Long, pass: Int)
    @JvmStatic external fun outputWidth(handle: Long): Int
    @JvmStatic external fun outputHeight(handle: Long): Int
    @JvmStatic external fun isUsed(handle: Long, index: Int): Boolean
    @JvmStatic external fun sharpestFrame(handle: Long): Int
    @JvmStatic external fun render(
        handle: Long, bitmap: Bitmap, rotation: Int,
        light: Float, sharpness: Float, clarity: Float, colour: Float, noise: Float,
    )
    @JvmStatic external fun renderDepth(handle: Long, bitmap: Bitmap, rotation: Int, grey: Boolean)
    @JvmStatic external fun loadBrush(handle: Long, index: Int, frame: Bitmap)
    @JvmStatic external fun paint(handle: Long, points: FloatArray, radius: Float, rotation: Int)
    @JvmStatic external fun undoPaint(handle: Long): Boolean
    @JvmStatic external fun renderFrame(handle: Long, index: Int, frame: Bitmap, out: Bitmap, rotation: Int)

    @JvmStatic external fun toNv21(
        y: ByteBuffer, yStride: Int, u: ByteBuffer, v: ByteBuffer, chromaStride: Int, chromaStep: Int,
        width: Int, height: Int, out: ByteArray,
    ): Boolean

    @JvmStatic external fun analysePreview(
        luma: ByteBuffer, width: Int, height: Int, stride: Int, rotation: Int, mirror: Boolean,
        threshold: Int, colour: Int, zebra: Boolean, overlay: Bitmap?, histogram: IntArray, tiles: FloatArray,
    )
}

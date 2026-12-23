package io.github.hirojbagde8.focusstackpro.edit

import android.graphics.Bitmap

/** Thin binding to `photo_editor.cpp`. */
internal object NativeEditor {
    init {
        System.loadLibrary("focusstack")
    }

    @JvmStatic external fun adjustmentCount(): Int
    @JvmStatic external fun adjust(src: Bitmap, depth: Bitmap?, settings: FloatArray, scale: Float, dst: Bitmap)
    @JvmStatic external fun suggest(src: Bitmap): FloatArray
    @JvmStatic external fun findPatch(src: Bitmap, x: Float, y: Float, radius: Float): FloatArray
    @JvmStatic external fun heal(bitmap: Bitmap, x: Float, y: Float, radius: Float, fromX: Float, fromY: Float)
    @JvmStatic external fun transform(src: Bitmap, dst: Bitmap, matrix: DoubleArray)
}

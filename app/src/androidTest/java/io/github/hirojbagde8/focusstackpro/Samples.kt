package io.github.hirojbagde8.focusstackpro

import android.graphics.Bitmap
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import java.io.File

object Samples {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    /** Pictures the tests leave behind, for looking at afterwards. */
    val output: File
        get() = File(instrumentation.targetContext.getExternalFilesDir(null), "test-output").apply { mkdirs() }

    fun pcbFrames(into: (Int) -> File): List<File> {
        val assets = instrumentation.context.assets
        return assets.list("pcb").orEmpty().filter { it.endsWith(".jpg") }.sorted().mapIndexed { i, name ->
            into(i).also { file -> assets.open("pcb/$name").use { input -> file.outputStream().use { input.copyTo(it) } } }
        }
    }

    fun save(bitmap: Bitmap, name: String) =
        File(output, "$name.jpg").outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it) }

    fun screenshot(name: String) {
        UiDevice.getInstance(instrumentation).takeScreenshot(File(output, "$name.png"))
        Log.i("FocusStackTest", "screenshot $name")
    }

    /** Mean absolute Laplacian of the green channel: higher means more in-focus detail. */
    fun detail(b: Bitmap): Double {
        val w = b.width
        val h = b.height
        val px = IntArray(w * h).also { b.getPixels(it, 0, w, 0, 0, w, h) }
        fun g(x: Int, y: Int) = px[y * w + x] shr 8 and 0xFF
        var sum = 0L
        for (y in 1 until h - 1 step 2) for (x in 1 until w - 1 step 2) {
            sum += kotlin.math.abs(4 * g(x, y) - g(x - 1, y) - g(x + 1, y) - g(x, y - 1) - g(x, y + 1))
        }
        return sum / ((h - 2) / 2.0 * ((w - 2) / 2.0))
    }
}

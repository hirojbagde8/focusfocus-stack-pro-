package io.github.hirojbagde8.focusstackpro

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.hirojbagde8.focusstackpro.camera.CameraController
import io.github.hirojbagde8.focusstackpro.camera.FocusRange
import io.github.hirojbagde8.focusstackpro.stack.Finish
import io.github.hirojbagde8.focusstackpro.stack.NativeStacker
import io.github.hirojbagde8.focusstackpro.stack.StackEngine
import io.github.hirojbagde8.focusstackpro.stack.StackMethod
import io.github.hirojbagde8.focusstackpro.stack.StackOptions
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StackEngineTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun everyMethodBeatsTheSharpestFrame() = runBlocking {
        val dir = File(context.cacheDir, "pcb").apply { mkdirs() }
        val frames = Samples.pcbFrames { File(dir, "frame_$it.jpg") }
        val sharpest = frames.maxOf { Samples.detail(BitmapFactory.decodeFile(it.path)) }
        for (method in StackMethod.entries) {
            val started = System.currentTimeMillis()
            var last = 0f
            val engine = StackEngine.build(frames, StackOptions(method), 50_000_000) { last = it.fraction }
            val result = engine.render(Finish(0f, 0f, 0f, 0f, 0f))!!
            val detail = Samples.detail(result)
            Log.i("FocusStackTest", "$method detail $detail, best frame $sharpest, ${System.currentTimeMillis() - started} ms")
            assertTrue("$method: $detail should beat $sharpest", detail > sharpest * 1.25)
            assertTrue(engine.leftOut.isEmpty())
            assertTrue(last > 0.8f)
            Samples.save(result, "pcb_$method")
            Samples.save(engine.render(Finish())!!, "pcb_${method}_developed")
            assertEquals(result.width / 2, engine.renderDepth()!!.width)
            assertEquals(result.width, engine.renderSingle()!!.width)
            engine.close()
        }
    }

    @Test
    fun picturesOfSomethingElseAreLeftOut() = runBlocking {
        val dir = File(context.cacheDir, "mixed").apply { mkdirs() }
        val frames = Samples.pcbFrames { File(dir, "frame_$it.jpg") }.toMutableList()
        val size = BitmapFactory.decodeFile(frames[0].path)
        val other = Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888)
        val paint = Paint()
        Canvas(other).apply {
            drawColor(Color.LTGRAY)
            repeat(60) { i ->
                paint.color = Color.rgb(i * 4, 255 - i * 3, i * 37 % 255)
                drawCircle((i * 397 % size.width).toFloat(), (i * 211 % size.height).toFloat(), 40f + i, paint)
            }
        }
        val stranger = File(dir, "stranger.jpg").also { f -> f.outputStream().use { other.compress(Bitmap.CompressFormat.JPEG, 95, it) } }
        frames.add(3, stranger)
        val engine = StackEngine.build(frames, StackOptions(), 50_000_000) {}
        assertEquals(listOf(3), engine.leftOut)
        engine.close()
    }

    /** The subject spans steps 6 to 9 in the middle of the view; a wall sits far behind it at step 15. */
    @Test
    fun rangeFinderKeepsToTheSubject() {
        val positions = FocusRange(10f, 0f).positions(21)
        val columns = NativeStacker.TILES_X
        val sweep = Array(21) { step ->
            FloatArray(NativeStacker.TILES) { tile ->
                val x = tile % columns
                val y = tile / columns
                val peak = when {
                    x in 3..8 && y in 2..6 -> 6 + (x + y) % 4
                    y == 0 -> 15
                    else -> -1
                }
                if (peak < 0) 1f else 100_000f / (1 + (step - peak) * (step - peak))
            }
        }
        val subject = CameraController.rangeFrom(sweep, positions)!!
        assertEquals(positions[5], subject.near, 0.01f)
        assertEquals(positions[10], subject.far, 0.01f)
        val wall = CameraController.rangeFrom(sweep, positions, 0.5f, 0.02f)!!
        assertEquals(positions[14], wall.near, 0.01f)
        assertEquals(positions[16], wall.far, 0.01f)
        assertNull(CameraController.rangeFrom(Array(21) { FloatArray(NativeStacker.TILES) { 1f } }, positions))
    }
}

package io.github.hirojbagde8.focusstackpro

import android.graphics.BitmapFactory
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.hirojbagde8.focusstackpro.camera.CameraController
import io.github.hirojbagde8.focusstackpro.camera.FocusRange
import io.github.hirojbagde8.focusstackpro.stack.Finish
import io.github.hirojbagde8.focusstackpro.stack.StackEngine
import io.github.hirojbagde8.focusstackpro.stack.StackMethod
import io.github.hirojbagde8.focusstackpro.stack.StackOptions
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
            val result = engine.render(Finish(sharpness = 0f))!!
            val detail = Samples.detail(result)
            Log.i("FocusStackTest", "$method detail $detail, best frame $sharpest, ${System.currentTimeMillis() - started} ms")
            assertTrue("$method: $detail should beat $sharpest", detail > sharpest * 1.25)
            assertTrue(engine.unaligned.isEmpty())
            assertTrue(last > 0.8f)
            Samples.save(result, "pcb_$method")
            assertEquals(result.width / 2, engine.renderDepth()!!.width)
            assertEquals(result.width, engine.renderSingle()!!.width)
            engine.close()
        }
    }

    @Test
    fun rangeFinderIgnoresFlatTiles() {
        val positions = FocusRange(10f, 0f).positions(21)
        // Tiles 0-5 peak at step 6, tiles 6-11 at step 14, the rest hold nothing but noise.
        val sweep = Array(21) { step ->
            FloatArray(40) { tile ->
                val peak = when (tile) { in 0..5 -> 6; in 6..11 -> 14; else -> -1 }
                if (peak < 0) 1f else 100_000f / (1 + (step - peak) * (step - peak))
            }
        }
        val range = CameraController.rangeFrom(sweep, positions)
        assertNotNull(range)
        assertEquals(7.5f, range!!.near, 0.01f)
        assertEquals(2.5f, range.far, 0.01f)
    }
}

package io.github.hirojbagde8.focusstackpro

import android.Manifest
import android.util.Log
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import io.github.hirojbagde8.focusstackpro.stack.StackMethod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Walks through the app the way a person would, with the emulator's camera. */
@RunWith(AndroidJUnit4::class)
class AppFlowTest {
    @get:Rule val permission: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.CAMERA)

    private fun waitFor(what: String, seconds: Int = 60, test: () -> Boolean) {
        val end = System.currentTimeMillis() + seconds * 1000L
        while (System.currentTimeMillis() < end) {
            if (test()) return
            Thread.sleep(200)
        }
        Samples.screenshot("timeout")
        throw AssertionError("Timed out waiting for $what")
    }

    @Test
    fun takeStackAndReview() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var model: AppViewModel
            scenario.onActivity { model = ViewModelProvider(it)[AppViewModel::class.java] }
            waitFor("camera") { model.camera.ready.value && model.camera.frame.value != null }
            Thread.sleep(2500)
            val lens = model.bracket.value.lens!!
            Log.i("FocusStackTest", "lenses ${model.bracket.value.lenses}")
            Samples.screenshot("1_camera")

            if (lens.manualExposure) {
                model.camera.settings.value = model.camera.settings.value.copy(iso = 200, shutterNs = 10_000_000L, kelvin = 5000)
                Thread.sleep(1500)
                Log.i("FocusStackTest", "manual readout ${model.camera.readout.value}")
                Samples.screenshot("2_manual")
                model.camera.settings.value = model.camera.settings.value.copy(iso = null, shutterNs = null, kelvin = null)
            }
            if (lens.manualFocus) {
                scenario.onActivity { model.scanRange() }
                waitFor("range finder") { model.bracket.value.scan == null }
                Log.i("FocusStackTest", "range ${model.bracket.value.range}")
                scenario.onActivity { model.setFrames(6); model.shutter() }
                waitFor("bracket", 120) { (model.bracket.value.capture?.taken ?: 0) >= 3 }
                Samples.screenshot("3_bracket")
                waitFor("stack", 180) { model.result.value?.let { it.stacked != null && it.progress == null } == true }
                assertEquals(6, model.result.value!!.stack.frames.size)
                Thread.sleep(800)
                Samples.screenshot("4_captured_stack")
                scenario.onActivity { model.showCamera() }
            }
        }
    }

    /** Leaving the camera while live frames are still being analysed must not bring the app down. */
    @Test
    fun cameraSurvivesQuickSwitching() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var model: AppViewModel
            scenario.onActivity { model = ViewModelProvider(it)[AppViewModel::class.java] }
            repeat(40) { round ->
                waitFor("camera, round $round") { model.camera.ready.value && model.camera.frame.value != null }
                Thread.sleep((round * 7L) % 60)
                scenario.onActivity { model.showLibrary() }
                Thread.sleep((round * 13L) % 90)
                scenario.onActivity { model.showCamera() }
            }
            Log.i("FocusStackTest", "switched the camera 40 times")
        }
    }

    @Test
    fun stackRealPictures() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var model: AppViewModel
            scenario.onActivity { model = ViewModelProvider(it)[AppViewModel::class.java] }
            Thread.sleep(1500)
            val dir = model.store.begin()
            Samples.pcbFrames { model.store.frameFile(dir, it) }
            val stack = model.store.finish(dir, imported = true, notes = "7 imported pictures")
            scenario.onActivity { model.open(stack) }
            waitFor("progress") { model.result.value?.progress?.stage == "Combining" || model.result.value?.stacked != null }
            Samples.screenshot("5_stacking")
            waitFor("stack", 180) { model.result.value?.let { it.stacked != null && it.progress == null } == true }
            Thread.sleep(1200)
            Samples.screenshot("6_result")
            scenario.onActivity { model.setView(ResultView.Single) }
            waitFor("single") { model.result.value?.single != null }
            Thread.sleep(800)
            Samples.screenshot("7_single")
            scenario.onActivity { model.setView(ResultView.Depth) }
            waitFor("depth") { model.result.value?.depth != null }
            Thread.sleep(800)
            Samples.screenshot("8_depth")

            waitFor("saved result") { stack.result.exists() }
            scenario.onActivity { model.saveJpeg() }
            waitFor("gallery") { model.message.value?.startsWith("Saved") == true }
            scenario.onActivity {
                model.toggleFrame(0)
                model.setOptions(model.result.value!!.options.copy(method = StackMethod.Pyramid))
            }
            assertTrue(model.result.value!!.needsRestack)
            scenario.onActivity { model.restack() }
            waitFor("second stack", 180) { model.result.value?.let { it.progress == null && !it.needsRestack } == true }
            assertNotNull(model.result.value!!.stacked)
            scenario.onActivity { model.showLibrary() }
            Thread.sleep(2000)
            Samples.screenshot("9_library")
        }
    }
}

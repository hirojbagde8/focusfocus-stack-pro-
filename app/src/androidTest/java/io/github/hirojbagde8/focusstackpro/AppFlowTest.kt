package io.github.hirojbagde8.focusstackpro

import android.Manifest
import android.content.ContentValues
import android.graphics.BitmapFactory
import android.provider.MediaStore
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import io.github.hirojbagde8.focusstackpro.camera.Shooting
import io.github.hirojbagde8.focusstackpro.edit.Edit
import io.github.hirojbagde8.focusstackpro.edit.Editor
import io.github.hirojbagde8.focusstackpro.edit.Look
import io.github.hirojbagde8.focusstackpro.edit.NativeEditor
import io.github.hirojbagde8.focusstackpro.edit.Panel
import io.github.hirojbagde8.focusstackpro.edit.Ratio
import io.github.hirojbagde8.focusstackpro.edit.Tool
import io.github.hirojbagde8.focusstackpro.stack.StackMethod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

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

    private val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())

    private fun tap(label: String, byText: Boolean = false) {
        val found = device.wait(Until.findObject(if (byText) By.text(label) else By.desc(label)), 8000)
        assertNotNull("$label is on screen", found)
        found.click()
        Thread.sleep(500)
    }

    /** Fingers on the glass: the spot touched on screen must be the spot that changes in the picture. */
    private fun touchPicture(scenario: ActivityScenario<MainActivity>, editor: Editor) {
        scenario.onActivity { editor.change("plain") { Edit() }; editor.show(Panel.Light) }
        tap("Retouch", byText = true)
        val stage = device.findObject(By.desc("Picture being edited")).visibleBounds
        val scale = minOf(stage.width().toFloat() / editor.width, stage.height().toFloat() / editor.height)
        fun x(share: Float) = (stage.exactCenterX() + (share - 0.5f) * editor.width * scale).toInt()
        fun y(share: Float) = (stage.exactCenterY() + (share - 0.5f) * editor.height * scale).toInt()

        device.click(x(0.7f), y(0.6f))
        waitFor("spot under the finger") { editor.state.value.edit.spots.size == 1 }
        val spot = editor.state.value.edit.spots[0]
        assertEquals(0.7f, spot.x, 0.01f)
        assertEquals(0.6f, spot.y, 0.01f)
        device.click(x(0.5f), stage.top + 8)  // the black border is not part of the picture
        Thread.sleep(600)
        assertEquals(1, editor.state.value.edit.spots.size)

        tap("Repair from a frame", byText = true)
        scenario.onActivity { editor.chooseRepairFrame(editor.repairFrames.last()) }
        waitFor("repair frame") { editor.state.value.repairFrame != null && editor.state.value.busy == null }
        val before = editor.original
        device.swipe(x(0.3f), y(0.4f), x(0.5f), y(0.4f), 30)
        waitFor("repair by finger") { editor.state.value.repairs == 1 && editor.state.value.busy == null }
        val after = editor.original
        // The largest change of any colour in a small square, out of 255.
        fun change(cx: Float, cy: Float) = (-6..6).maxOf { dy ->
            (-6..6).maxOf { dx ->
                val p = before.getPixel((cx * before.width).toInt() + dx, (cy * before.height).toInt() + dy)
                val q = after.getPixel((cx * before.width).toInt() + dx, (cy * before.height).toInt() + dy)
                listOf(0, 8, 16).maxOf { abs((p shr it and 255) - (q shr it and 255)) }
            }
        }
        val under = change(0.4f, 0.4f)
        val elsewhere = maxOf(change(0.4f, 0.7f), change(0.8f, 0.4f))
        Log.i("FocusStackTest", "repair by finger: changed $under under the stroke, $elsewhere elsewhere")
        assertTrue("changed under the stroke", under > 12)
        // The automatic tone looks at the whole picture, so a repair may shift the rest by a rounding step.
        assertTrue("untouched elsewhere", elsewhere <= 1)
        scenario.onActivity { editor.undoRepair() }
        waitFor("repair undone") { editor.state.value.repairs == 0 && editor.state.value.busy == null }

        tap("Crop", byText = true)
        Thread.sleep(400)
        val margin = 38 * InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics.density
        val shown = minOf((stage.width() - 2 * margin) / editor.width, (stage.height() - 2 * margin) / editor.height)
        val left = (stage.exactCenterX() - editor.width * shown / 2).toInt()
        val top = (stage.exactCenterY() - editor.height * shown / 2).toInt()
        device.swipe(left, top, left + (editor.width * shown * 0.25f).toInt(), top + (editor.height * shown * 0.2f).toInt(), 30)
        Thread.sleep(500)
        Samples.screenshot("27_crop_drag")
        val frame = editor.state.value.edit.frame
        assertEquals(0.25f, frame.left, 0.03f)
        assertEquals(0.20f, frame.top, 0.03f)
        assertEquals(1f, frame.right, 0.001f)
        tap("Mirror")
        tap("Turn a quarter")
        assertTrue(editor.state.value.edit.frame.mirrored && editor.state.value.edit.frame.quarterTurns == 1)
        tap("Undo")
        tap("Undo")
        assertEquals(frame, editor.state.value.edit.frame)
        scenario.onActivity { editor.change("plain") { Edit() } }
    }

    /** Every kind of edit on a real stack, then saving, reopening and removing it again. */
    private fun editPicture(scenario: ActivityScenario<MainActivity>, model: AppViewModel) {
        fun open(): Editor {
            scenario.onActivity { model.edit() }
            waitFor("editor") { model.editor.value?.state?.value?.picture != null }
            return model.editor.value!!
        }
        fun settled(editor: Editor) = waitFor("full-size preview") { editor.state.value.picture!!.bitmap.width == editor.width }

        var editor = open()
        val stack = editor.stack
        assertEquals(Edit.SLOTS, NativeEditor.adjustmentCount())
        waitFor("looks") { editor.state.value.looks.size == Look.entries.size + 1 }
        settled(editor)
        touchPicture(scenario, editor)
        scenario.onActivity { editor.show(Panel.Light) }
        tap("Auto", byText = true)
        waitFor("auto") { !editor.state.value.edit.isNeutral }
        Thread.sleep(1000)
        Samples.screenshot("20_edit_light")
        scenario.onActivity { editor.undo() }
        assertTrue(editor.state.value.edit.isNeutral)
        scenario.onActivity { editor.redo() }
        assertFalse(editor.state.value.edit.isNeutral)

        scenario.onActivity { editor.show(Panel.Looks); editor.change("look") { it.copy(look = Look.Vivid) } }
        Thread.sleep(1500)
        Samples.screenshot("21_edit_looks")
        scenario.onActivity { editor.show(Panel.Colour); editor.change("mix") { e -> e.copy(mixer = List(24) { if (it == 11) 60 else 0 }) } }
        Thread.sleep(1200)
        Samples.screenshot("22_edit_colour")
        scenario.onActivity { editor.show(Panel.Background) }
        Thread.sleep(1200)
        Samples.screenshot("23_edit_background_guide")
        scenario.onActivity {
            editor.change("b") { it.with(Tool.BackStart, 45).with(Tool.BackLight, -65).with(Tool.BackBlur, 50) }
            editor.show(Panel.Retouch)
        }
        // One spot healed, then a stroke copied from the last frame of the bracket.
        scenario.onActivity { editor.heal(0.3f, 0.75f, 0.03f) }
        waitFor("healed spot") { editor.state.value.edit.spots.size == 1 }
        scenario.onActivity { editor.chooseRepairFrame(editor.repairFrames.last()) }
        waitFor("repair frame") { editor.state.value.repairFrame != null && editor.state.value.busy == null }
        scenario.onActivity { editor.paint(floatArrayOf(0.3f, 0.3f, 0.5f, 0.35f), 0.05f) }
        waitFor("repair") { editor.state.value.repairs == 1 && editor.state.value.busy == null }
        scenario.onActivity { editor.undoRepair() }
        waitFor("repair undone") { editor.state.value.repairs == 0 && editor.state.value.busy == null }
        Thread.sleep(1200)
        Samples.screenshot("24_edit_retouch")
        scenario.onActivity {
            editor.show(Panel.Crop)
            editor.change("crop") { it.copy(frame = it.frame.copy(angle = 4f).shaped(Ratio.Portrait, editor.width, editor.height)) }
        }
        Thread.sleep(1200)
        Samples.screenshot("25_edit_crop")
        val made = editor.state.value.edit
        assertEquals("settings survive being written down", made, Edit.fromJson(made.toJson()))

        scenario.onActivity { model.closeEditor(keep = true) }
        waitFor("saved edit", 60) { model.screen.value is Screen.Result && stack.edited.exists() && stack.editFile.exists() }
        val edited = model.result.value!!.edited!!
        assertEquals("4:5 crop", 0.8f, edited.width.toFloat() / edited.height, 0.01f)
        Samples.save(edited, "edited")
        Thread.sleep(1000)
        Samples.screenshot("26_edited_result")

        // Reopening brings the same settings back, and clearing them removes the edited picture.
        editor = open()
        assertEquals(made, editor.state.value.edit)
        scenario.onActivity { editor.change("clear") { Edit() }; model.closeEditor(keep = true) }
        waitFor("edit removed", 60) { model.screen.value is Screen.Result && !stack.edited.exists() }
        assertNull(model.result.value!!.edited)
    }

    private fun result(model: AppViewModel) = model.result.value?.takeIf { it.stacked != null && it.progress == null }

    @Test
    fun takeStacks() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var model: AppViewModel
            scenario.onActivity { model = ViewModelProvider(it)[AppViewModel::class.java] }
            waitFor("camera") { model.camera.ready.value && model.camera.frame.value != null }
            Thread.sleep(2500)
            Log.i("FocusStackTest", model.cameraReport())
            val lens = model.bracket.value.lens!!
            Samples.screenshot("1_camera")
            tap("Magnify")
            tap("Grid and level")
            assertNotNull("magnifier inset", device.wait(Until.findObject(By.desc("Magnifier. Drag to look around.")), 5000))
            Thread.sleep(700)
            Samples.screenshot("13_loupe_level")
            tap("Magnify")
            tap("Grid and level")
            tap("More settings")
            Thread.sleep(500)
            Samples.screenshot("14_options")
            device.pressBack()
            Thread.sleep(500)

            // Handheld: the shutter measures the subject by itself, then takes exactly the frames asked for.
            scenario.onActivity { model.setShooting(Shooting.Handheld); model.setFrames(12) }
            waitFor("camera") { model.camera.ready.value && model.camera.frame.value != null }
            val pressed = System.currentTimeMillis()
            scenario.onActivity { model.shutter() }
            waitFor("burst", 60) {
                // The emulated camera never blurs, so now and then it looks as if the subject were too close.
                if (model.message.value?.startsWith("Too close") == true && model.bracket.value.scan == null && model.bracket.value.capture == null) {
                    scenario.onActivity { model.message.value = null; model.shutter() }
                }
                model.bracket.value.capture != null
            }
            val started = System.currentTimeMillis()
            waitFor("result screen", 60) { model.screen.value is Screen.Result }
            Log.i("FocusStackTest", "measured in ${started - pressed} ms, 12 frames in ${System.currentTimeMillis() - started} ms, range ${model.bracket.value.lastRange}")
            waitFor("stack", 180) { result(model) != null }
            val burst = model.result.value!!.stack
            assertEquals(12, burst.frames.size)
            val upright = ExifInterface(burst.frames[0]).rotationDegrees
            Log.i("FocusStackTest", "frame ${BitmapFactory.decodeFile(burst.frames[0].path).let { "${it.width}x${it.height}" }} rotation $upright, left out ${model.result.value!!.leftOut}")
            assertEquals(lens.sensorRotation, upright)
            Thread.sleep(800)
            Samples.screenshot("4_handheld_stack")

            // Tripod: near and far set by hand, one careful photo at a time.
            scenario.onActivity {
                model.showCamera()
                model.setShooting(Shooting.Tripod)
                model.setNear(lens.closest * 0.8f)
                model.setFar(lens.closest * 0.3f)
                model.setFrames(6)
            }
            waitFor("camera") { model.camera.ready.value && model.camera.frame.value != null }
            Thread.sleep(1500)
            Samples.screenshot("2_range")
            scenario.onActivity { model.shutter() }
            waitFor("bracket", 120) { (model.bracket.value.capture?.taken ?: 0) >= 3 }
            Samples.screenshot("3_bracket")
            waitFor("stack", 180) { result(model) != null }
            assertEquals(6, model.result.value!!.stack.frames.size)
        }
    }

    @Test
    fun manualControlsAndEveryLens() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var model: AppViewModel
            scenario.onActivity { model = ViewModelProvider(it)[AppViewModel::class.java] }
            waitFor("camera") { model.camera.ready.value && model.camera.frame.value != null }
            for (lens in model.bracket.value.lenses) {
                scenario.onActivity { model.setLens(lens) }
                waitFor("lens ${lens.key}") { model.camera.ready.value && model.camera.frame.value != null }
                Log.i("FocusStackTest", "lens ${lens.label} ${lens.key} works")
            }
            scenario.onActivity { model.setLens(model.bracket.value.lenses.first { !it.front }) }
            waitFor("camera") { model.camera.ready.value && model.camera.frame.value != null }
            if (model.bracket.value.lens!!.manualExposure) {
                model.camera.settings.value = model.camera.settings.value.copy(iso = 200, shutterNs = 10_000_000L, kelvin = 5000)
                Thread.sleep(1500)
                val now = model.camera.readout.value
                Log.i("FocusStackTest", "manual readout $now")
                assertEquals(200, now.iso)
            }
            scenario.onActivity { model.zoomBy(1.5f) }
            Thread.sleep(800)
            assertNull(model.camera.error.value)
        }
    }

    /** Photos that another camera app leaves behind are found and stacked. */
    @Test
    fun stackPhotosFromThePhoneCamera() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var model: AppViewModel
            scenario.onActivity { model = ViewModelProvider(it)[AppViewModel::class.java] }
            waitFor("camera") { model.camera.ready.value }
            scenario.onActivity { model.showPhoneCamera(true) }
            Thread.sleep(800)
            Samples.screenshot("10_phone_camera")
            scenario.onActivity { model.leaveForPhoneCamera() }
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val dir = File(context.cacheDir, "phone").apply { mkdirs() }
            for (frame in Samples.pcbFrames { File(dir, "IMG_$it.jpg") }) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, "${System.nanoTime()}.jpg")
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/Camera")
                }
                val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)!!
                context.contentResolver.openOutputStream(uri)!!.use { out -> frame.inputStream().use { it.copyTo(out) } }
            }
            scenario.onActivity { model.collectPhonePhotos() }
            waitFor("new photos") { model.bracket.value.phoneCamera?.photos?.size == 7 }
            Thread.sleep(1200)
            Samples.screenshot("11_phone_photos")
            scenario.onActivity { model.stackPhonePhotos() }
            waitFor("stack", 180) { result(model) != null }
            assertEquals(7, model.result.value!!.stack.frames.size)
            assertTrue(model.result.value!!.leftOut.isEmpty())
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
            assertTrue("depth is kept for the editor", stack.depth.exists())
            editPicture(scenario, model)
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
                model.setAnchor(3)
                model.setOptions(model.result.value!!.options.copy(method = StackMethod.Pyramid))
            }
            assertTrue(model.result.value!!.needsRestack)
            scenario.onActivity { model.restack() }
            waitFor("second stack", 180) { model.result.value?.let { it.progress == null && !it.needsRestack } == true }
            assertNotNull(model.result.value!!.stacked)
            scenario.onActivity { model.showFrame(3) }
            waitFor("frame") { model.result.value?.frame != null }
            Thread.sleep(600)
            Samples.screenshot("12_anchor")
            scenario.onActivity { model.showLibrary() }
            Thread.sleep(2000)
            Samples.screenshot("9_library")
        }
    }
}

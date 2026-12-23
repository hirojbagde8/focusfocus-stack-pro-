package io.github.hirojbagde8.focusstackpro

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.hirojbagde8.focusstackpro.camera.BurstRefused
import io.github.hirojbagde8.focusstackpro.camera.CameraController
import io.github.hirojbagde8.focusstackpro.camera.FocusRange
import io.github.hirojbagde8.focusstackpro.camera.Lens
import io.github.hirojbagde8.focusstackpro.camera.Optics
import io.github.hirojbagde8.focusstackpro.camera.Setup
import io.github.hirojbagde8.focusstackpro.camera.Shooting
import io.github.hirojbagde8.focusstackpro.edit.Edit
import io.github.hirojbagde8.focusstackpro.edit.EditRenderer
import io.github.hirojbagde8.focusstackpro.edit.Editor
import io.github.hirojbagde8.focusstackpro.stack.Finish
import io.github.hirojbagde8.focusstackpro.stack.Stack
import io.github.hirojbagde8.focusstackpro.stack.StackEngine
import io.github.hirojbagde8.focusstackpro.stack.StackOptions
import io.github.hirojbagde8.focusstackpro.stack.StackProgress
import io.github.hirojbagde8.focusstackpro.stack.StackStore
import io.github.hirojbagde8.focusstackpro.ui.loadThumbnail
import java.io.File
import kotlin.math.max
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface Screen {
    data object Camera : Screen
    data object Library : Screen
    data class Result(val stackId: String) : Screen
    data object Edit : Screen
}

data class BracketUi(
    val lenses: List<Lens> = emptyList(),
    val lens: Lens? = null,
    val shooting: Shooting = Shooting.Handheld,
    /** Null finds the subject's near and far edge each time the shutter is pressed. */
    val chosenRange: FocusRange? = null,
    /** The range used last, for showing where the frames went. */
    val lastRange: FocusRange? = null,
    val frames: Int = 15,
    val pixels: Long = 0,
    val timerSeconds: Int = 0,
    val settleMs: Int = 150,
    val grid: Boolean = false,
    /** Stops after the capture so the anchor frame can be picked before stacking. */
    val chooseAnchor: Boolean = false,
    val capture: CaptureUi? = null,
    val scan: Float? = null,
    val importing: String? = null,
    val phoneCamera: PhoneCameraUi? = null,
) {
    val range: FocusRange get() = chosenRange ?: lastRange ?: FocusRange(lens?.closest?.takeIf { it > 0 } ?: 1f, 0f)
}

/** The route through the phone's own camera app. */
data class PhoneCameraUi(
    val waiting: Boolean = false,
    val photos: List<Uri> = emptyList(),
    val excluded: Set<Uri> = emptySet(),
)

data class CaptureUi(val countdown: Int, val taken: Int, val total: Int)

enum class ResultView { Edited, Stacked, Single, Depth, Frame }

data class ResultUi(
    val stack: Stack,
    val options: StackOptions = StackOptions(),
    /** Balances light, colour and sharpness of the merged picture. Off shows the merged pixels as they are. */
    val polish: Boolean = true,
    val excluded: Set<Int> = emptySet(),
    /** Settings the picture on screen was made with; null when it was loaded from disk. */
    val builtWith: Pair<StackOptions, Set<Int>>? = null,
    val progress: StackProgress? = null,
    val view: ResultView = ResultView.Stacked,
    val edited: Bitmap? = null,
    val stacked: Bitmap? = null,
    val single: Bitmap? = null,
    val depth: Bitmap? = null,
    /** One frame, shown large while choosing the anchor. */
    val frame: Bitmap? = null,
    val frameIndex: Int = -1,
    val error: String? = null,
    val leftOut: List<Int> = emptyList(),
    val saving: Boolean = false,
) {
    val finish: Finish get() = if (polish) Finish() else Finish.Plain
    val final: Bitmap? get() = edited ?: stacked
    val needsRestack: Boolean get() = progress == null && builtWith != null && builtWith != (options to excluded)
}

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val maxPixels = StackEngine.maxPixels(app)
    val store = StackStore(app)
    val camera = CameraController(app)

    val screen = MutableStateFlow<Screen>(Screen.Camera)
    val bracket = MutableStateFlow(
        BracketUi(
            shooting = Shooting.entries[prefs.getInt("shooting", 0).coerceIn(0, 1)],
            frames = prefs.getInt("frames", 15),
            pixels = prefs.getLong("pixels", 0),
            timerSeconds = prefs.getInt("timer", 0),
            settleMs = prefs.getInt("settle", 150),
            grid = prefs.getBoolean("grid", false),
            chooseAnchor = prefs.getBoolean("chooseAnchor", false),
        ),
    )
    val result = MutableStateFlow<ResultUi?>(null)
    val library = MutableStateFlow<List<Stack>>(emptyList())
    val message = MutableStateFlow<String?>(null)

    /** Clockwise rotation of the phone from upright, in steps of 90 degrees. */
    @Volatile var deviceRotation = 0

    /** Where the subject is in the viewfinder: the last place tapped, or the middle. */
    private var subject = 0.5f to 0.5f
    private var warnedClose = false
    /** Lenses that promised full-speed bursts and then failed to deliver one. */
    private val slowLenses = HashSet(prefs.getStringSet("slowLenses", emptySet()).orEmpty())
    private var texture: SurfaceTexture? = null
    private var resumed = false
    private var captureJob: Job? = null
    private var stackJob: Job? = null
    private var renderJob: Job? = null
    private var engine: StackEngine? = null

    init {
        camera.settings.update { it.copy(natural = prefs.getBoolean("natural", true)) }
        camera.peaking.update { it.copy(zebra = prefs.getBoolean("zebra", false)) }
        viewModelScope.launch { message.collect { if (it != null) Log.i(TAG, "Told the user: $it") } }
        viewModelScope.launch(Dispatchers.IO) {
            store.removeUnfinished()
            library.value = store.list()
        }
    }

    // ------------------------------------------------------------------ camera

    fun hasCameraPermission(): Boolean = ContextCompat.checkSelfPermission(
        getApplication(), Manifest.permission.CAMERA,
    ) == PackageManager.PERMISSION_GRANTED

    fun onSurface(surface: SurfaceTexture?) {
        texture = surface
        connectCamera()
    }

    fun onResumed(value: Boolean) {
        resumed = value
        connectCamera()
    }

    private fun connectCamera() {
        val surface = texture
        if (surface == null || !resumed || !hasCameraPermission()) {
            captureJob?.cancel()
            camera.disconnect()
            return
        }
        if (bracket.value.lenses.isEmpty()) {
            val manager = getApplication<Application>().getSystemService(CameraManager::class.java)
            val lenses = runCatching { Lens.all(manager, maxPixels) }.getOrDefault(emptyList())
            // Start with the main back camera that can move its lens.
            val start = lenses.firstOrNull { !it.front && it.manualFocus } ?: lenses.firstOrNull()
            bracket.update { it.copy(lenses = lenses, lens = start) }
            camera.settings.update { it.copy(zoom = start?.zoom ?: 1f) }
        }
        val ui = bracket.value
        ui.lens?.let { camera.connect(surface, Setup(it, ui.shooting, ui.pixels, fast = it.key !in slowLenses)) }
    }

    fun setLens(lens: Lens) {
        if (lens.key == bracket.value.lens?.key || captureJob?.isActive == true) return
        subject = 0.5f to 0.5f
        warnedClose = false
        camera.settings.update { it.copy(focus = null, iso = null, shutterNs = null, ev = 0, zoom = lens.zoom) }
        bracket.update { it.copy(lens = lens, chosenRange = null, lastRange = null) }
        connectCamera()
    }

    /** Pinch: multiplies the zoom within what the open camera can do. */
    fun zoomBy(factor: Float) {
        val range = bracket.value.lens?.zoomRange ?: return
        camera.settings.update { it.copy(zoom = (it.zoom * factor).coerceIn(range.lower, minOf(range.upper, 20f))) }
    }

    fun setShooting(shooting: Shooting) {
        if (shooting == bracket.value.shooting || captureJob?.isActive == true) return
        prefs.edit { putInt("shooting", shooting.ordinal) }
        bracket.update { it.copy(shooting = shooting) }
        connectCamera()
    }

    fun setPixels(pixels: Long) {
        prefs.edit { putLong("pixels", pixels) }
        bracket.update { it.copy(pixels = pixels) }
        connectCamera()
    }

    fun setNatural(natural: Boolean) {
        prefs.edit { putBoolean("natural", natural) }
        camera.settings.update { it.copy(natural = natural) }
    }

    fun cameraReport(): String =
        Lens.report(getApplication<Application>().getSystemService(CameraManager::class.java), maxPixels)

    fun setNear(dioptres: Float) = bracket.update { it.copy(chosenRange = ordered(dioptres, it.range.far)) }
    fun setFar(dioptres: Float) = bracket.update { it.copy(chosenRange = ordered(it.range.near, dioptres)) }
    fun automaticRange() = bracket.update { it.copy(chosenRange = null, lastRange = null) }
    private fun ordered(a: Float, b: Float) = FocusRange(max(a, b), minOf(a, b))

    fun setFrames(count: Int) = bracket.update {
        val frames = count.coerceIn(Optics.MIN_FRAMES, Optics.MAX_FRAMES)
        prefs.edit { putInt("frames", frames) }
        it.copy(frames = frames)
    }

    /** Frames that would leave no soft gaps between them. */
    fun suggestedFrames(ui: BracketUi, zoom: Float): Int? {
        val lens = ui.lens ?: return null
        val range = ui.chosenRange ?: ui.lastRange ?: return null
        return Optics.framesFor(lens, range, zoom / lens.zoom)
    }

    fun setTimer(seconds: Int) {
        prefs.edit { putInt("timer", seconds) }
        bracket.update { it.copy(timerSeconds = seconds) }
    }

    fun setSettle(ms: Int) {
        prefs.edit { putInt("settle", ms) }
        bracket.update { it.copy(settleMs = ms) }
    }

    fun setChooseAnchor(choose: Boolean) {
        prefs.edit { putBoolean("chooseAnchor", choose) }
        bracket.update { it.copy(chooseAnchor = choose) }
    }

    fun setZebra(on: Boolean) {
        prefs.edit { putBoolean("zebra", on) }
        camera.peaking.update { it.copy(zebra = on) }
    }

    fun toggleGrid() = bracket.update {
        prefs.edit { putBoolean("grid", !it.grid) }
        it.copy(grid = !it.grid)
    }

    fun focusAt(x: Float, y: Float) {
        if (captureJob?.isActive == true) return
        subject = x to y
        warnedClose = false
        // A new subject needs its own range, unless near and far were set by hand.
        bracket.update { it.copy(lastRange = null) }
        viewModelScope.launch {
            runCatching { camera.focusAt(x, y) }.onSuccess { found ->
                if (found != null && bracket.value.lens?.manualFocus == true) camera.settings.update { it.copy(focus = found) }
            }
        }
    }

    /** Sweeps the lens and sets near and far around the subject. */
    fun scanRange() {
        if (captureJob?.isActive == true) return
        captureJob = viewModelScope.launch {
            try {
                val found = scan()
                val lens = bracket.value.lens
                when {
                    found == null -> message.value = NOTHING_IN_FOCUS
                    lens != null && tooClose(lens, found) -> message.value = tooCloseText(lens)
                    else -> bracket.update { it.copy(chosenRange = found) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                report(e)
            }
        }
    }

    private suspend fun scan(): FocusRange? {
        bracket.update { it.copy(scan = 0f) }
        try {
            val (x, y) = subject
            return camera.findRange(x, y) { p -> bracket.update { it.copy(scan = p) } }
        } finally {
            bracket.update { it.copy(scan = null) }
        }
    }

    fun shutter() {
        if (captureJob?.isActive == true) {
            captureJob?.cancel()
            return
        }
        val ui = bracket.value
        val lens = ui.lens ?: return
        if (!lens.manualFocus) {
            message.value = "This lens cannot change focus. Try another lens, or shoot with your phone's camera app."
            return
        }
        val total = ui.frames
        val rotation = if (lens.front) (lens.sensorRotation - deviceRotation + 360) % 360
        else (lens.sensorRotation + deviceRotation) % 360
        captureJob = viewModelScope.launch {
            val dir = withContext(Dispatchers.IO) { store.begin() }
            var saved: Stack? = null
            try {
                for (left in ui.timerSeconds downTo 1) {
                    bracket.update { it.copy(capture = CaptureUi(left, 0, total)) }
                    delay(1000)
                }
                val range = ui.chosenRange ?: ui.lastRange ?: scan() ?: aroundFocus(lens).also { message.value = NOTHING_IN_FOCUS }
                if (ui.chosenRange == null && tooClose(lens, range) && !warnedClose) {
                    warnedClose = true
                    message.value = tooCloseText(lens) + " Press again to shoot anyway."
                    return@launch
                }
                bracket.update { it.copy(lastRange = range, capture = CaptureUi(0, 0, total)) }
                val taken = camera.bracket(
                    range.positions(total), ui.shooting, ui.settleMs.toLong(), rotation, { store.frameFile(dir, it) },
                ) { n -> bracket.update { it.copy(capture = CaptureUi(0, n, total)) } }
                if (taken < total) message.value = "The camera delivered $taken of $total frames"
                val notes = listOf(
                    "$taken frames", "${Optics.distance(lens, range.near)} to ${Optics.distance(lens, range.far)}", lens.label,
                ).joinToString(" · ")
                saved = withContext(Dispatchers.IO) { store.finish(dir, imported = false, notes = notes) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: BurstRefused) {
                slowLenses += lens.key
                prefs.edit { putStringSet("slowLenses", slowLenses.toSet()) }
                message.value = "Switched to a mode that suits this phone better. Press the shutter again."
                connectCamera()
            } catch (e: Exception) {
                report(e)
            } finally {
                bracket.update { it.copy(capture = null) }
                if (saved == null) withContext(NonCancellable + Dispatchers.IO) { dir.deleteRecursively() }
            }
            saved?.let { refreshLibrary(); open(it, stackNow = !ui.chooseAnchor) }
        }
    }

    /** The best focus lies at the very end of the lens travel, so the subject is nearer than the lens can reach. */
    private fun tooClose(lens: Lens, range: FocusRange) =
        range.near >= lens.closest * 0.999f && range.far >= lens.closest * 0.89f

    private fun tooCloseText(lens: Lens): String {
        val reach = if (lens.calibrated) "It focuses from about ${Optics.distance(lens, lens.closest)}." else ""
        return "Too close for this lens. $reach Move back a little and zoom in, or use Phone camera for macro."
    }

    /** A modest span around the current focus, for scenes too plain to measure. */
    private fun aroundFocus(lens: Lens): FocusRange {
        val here = camera.settings.value.focus ?: camera.readout.value.focus ?: (lens.closest / 2)
        val reach = lens.closest * 0.12f
        return FocusRange((here + reach).coerceAtMost(lens.closest), (here - reach).coerceAtLeast(0f))
    }

    // ------------------------------------------------------------------ the phone's own camera app

    fun showPhoneCamera(show: Boolean) {
        if (!show) prefs.edit { remove("phoneCameraSince") }
        bracket.update { it.copy(phoneCamera = if (show) PhoneCameraUi() else null) }
    }

    /** Remembers the moment, so the photos taken from now on can be collected afterwards. */
    fun leaveForPhoneCamera() {
        if (bracket.value.phoneCamera?.waiting != true) {
            prefs.edit { putLong("phoneCameraSince", System.currentTimeMillis()) }
        }
        bracket.update { it.copy(phoneCamera = (it.phoneCamera ?: PhoneCameraUi()).copy(waiting = true)) }
    }

    fun collectPhonePhotos() {
        val since = prefs.getLong("phoneCameraSince", 0L)
        if (since == 0L) return
        if (System.currentTimeMillis() - since > 3 * 3_600_000L) {
            prefs.edit { remove("phoneCameraSince") }
            return
        }
        // Android may have closed this app while the camera app was in front.
        bracket.update { it.copy(phoneCamera = (it.phoneCamera ?: PhoneCameraUi()).copy(waiting = true)) }
        viewModelScope.launch {
            // Phones finish processing the last photo a moment after it is taken.
            var photos = emptyList<Uri>()
            repeat(6) {
                val now = runCatching { store.newPhotos(since) }.getOrDefault(emptyList())
                if (now.size >= 2 && now.size == photos.size) return@repeat
                photos = now
                bracket.update { ui -> ui.copy(phoneCamera = ui.phoneCamera?.copy(photos = photos)) }
                delay(700)
            }
        }
    }

    fun togglePhonePhoto(uri: Uri) = bracket.update { ui ->
        val phone = ui.phoneCamera ?: return@update ui
        ui.copy(phoneCamera = phone.copy(excluded = if (uri in phone.excluded) phone.excluded - uri else phone.excluded + uri))
    }

    fun stackPhonePhotos() {
        val phone = bracket.value.phoneCamera ?: return
        prefs.edit { remove("phoneCameraSince") }
        bracket.update { it.copy(phoneCamera = null) }
        import(phone.photos.filter { it !in phone.excluded })
    }

    // ------------------------------------------------------------------ import and library

    fun import(uris: List<Uri>) {
        if (uris.isEmpty()) return
        if (uris.size < 2) {
            message.value = "Pick at least two pictures of the same subject"
            return
        }
        viewModelScope.launch {
            bracket.update { it.copy(importing = "Copying 0 of ${uris.size}") }
            try {
                val done = store.import(uris) { n -> bracket.update { it.copy(importing = "Copying $n of ${uris.size}") } }
                if (done.skipped > 0) message.value = "Left out ${done.skipped} pictures of a different size"
                refreshLibrary()
                open(done.stack, stackNow = !bracket.value.chooseAnchor)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                report(e)
            } finally {
                bracket.update { it.copy(importing = null) }
            }
        }
    }

    private suspend fun refreshLibrary() {
        library.value = withContext(Dispatchers.IO) { store.list() }
    }

    fun showLibrary() {
        leaveResult()
        screen.value = Screen.Library
        viewModelScope.launch { refreshLibrary() }
    }

    fun showCamera() {
        leaveResult()
        screen.value = Screen.Camera
    }

    fun delete(stack: Stack) {
        viewModelScope.launch {
            leaveResult()
            withContext(Dispatchers.IO) { store.delete(stack) }
            refreshLibrary()
            if (screen.value is Screen.Result) screen.value = Screen.Library
        }
    }

    // ------------------------------------------------------------------ results

    fun open(stack: Stack, stackNow: Boolean = true) {
        leaveResult()
        result.value = ResultUi(stack)
        screen.value = Screen.Result(stack.id)
        if (stack.result.exists()) {
            viewModelScope.launch {
                val (stacked, edited) = withContext(Dispatchers.IO) {
                    BitmapFactory.decodeFile(stack.result.path) to
                        stack.edited.takeIf { it.exists() }?.let { BitmapFactory.decodeFile(it.path) }
                }
                update(stack) {
                    if (it.stacked != null) it
                    else it.copy(stacked = stacked, edited = edited, view = if (edited != null) ResultView.Edited else ResultView.Stacked)
                }
            }
        } else if (stackNow) {
            restack()
        } else {
            showFrame(stack.frames.size / 2)
        }
    }

    /** Shows one frame large, as it came from the camera. */
    fun showFrame(index: Int) {
        val ui = result.value ?: return
        val file = ui.stack.frames.getOrNull(index) ?: return
        viewModelScope.launch {
            val picture = withContext(Dispatchers.IO) { loadThumbnail(file, 1400) }
            update(ui.stack) { it.copy(frame = picture, frameIndex = index, view = ResultView.Frame) }
        }
    }

    fun setAnchor(index: Int) = result.update { ui ->
        ui?.copy(options = ui.options.copy(anchor = if (ui.options.anchor == index) -1 else index))
    }

    private fun leaveResult() {
        renderJob?.cancel()
        stackJob?.cancel()
        editor.value?.close()
        editor.value = null
        val old = engine
        engine = null
        result.value = null
        if (old != null) viewModelScope.launch(NonCancellable) { old.close() }
    }

    private fun update(stack: Stack, change: (ResultUi) -> ResultUi) =
        result.update { if (it != null && it.stack.id == stack.id) change(it) else it }

    fun setOptions(options: StackOptions) = result.update { it?.copy(options = options) }

    fun toggleFrame(index: Int) = result.update { ui ->
        ui?.copy(excluded = if (index in ui.excluded) ui.excluded - index else ui.excluded + index)
    }

    fun restack() {
        val ui = result.value ?: return
        stackJob?.cancel()
        renderJob?.cancel()
        val old = engine
        engine = null
        val used = ui.stack.frames.indices.filter { it !in ui.excluded }
        val frames = used.map { ui.stack.frames[it] }
        stackJob = viewModelScope.launch {
            old?.close()
            update(ui.stack) { it.copy(progress = StackProgress("Starting", 0, frames.size, 0f), error = null) }
            try {
                val built = StackEngine.build(frames, ui.options.copy(anchor = used.indexOf(ui.options.anchor)), maxPixels) { p ->
                    update(ui.stack) { it.copy(progress = p) }
                }
                if (result.value?.stack?.id != ui.stack.id) {
                    built.close()
                    return@launch
                }
                engine = built
                update(ui.stack) {
                    it.copy(
                        builtWith = ui.options to ui.excluded, single = null, depth = null,
                        view = ResultView.Stacked, leftOut = built.leftOut,
                    )
                }
                val picture = checkNotNull(built.render(result.value?.finish ?: ui.finish))
                val depth = built.renderDepth(grey = true)
                // An earlier edit carries over to the new stack.
                val edit = savedEdit(ui.stack)
                val edited = if (edit.isNeutral) null else EditRenderer(picture, depth).export(edit)
                update(ui.stack) {
                    it.copy(stacked = picture, edited = edited, progress = null, view = if (edited != null) ResultView.Edited else ResultView.Stacked)
                }
                store.saveResult(ui.stack, picture)
                if (depth != null) store.saveDepth(ui.stack, depth)
                store.saveEdited(ui.stack, edited, if (edited != null) edit.toJson() else null)
                refreshLibrary()
            } catch (e: CancellationException) {
                update(ui.stack) { it.copy(progress = null) }
                throw e
            } catch (e: Throwable) {
                Log.w(TAG, "Stacking failed", e)
                val text = if (e is OutOfMemoryError) "Not enough memory. Close other apps, or leave out some frames."
                else e.message ?: "Stacking failed"
                update(ui.stack) { it.copy(progress = null, error = text) }
            }
        }
    }

    fun cancelStacking() {
        stackJob?.cancel()
    }

    fun setPolish(on: Boolean) {
        val ui = result.value ?: return
        result.value = ui.copy(polish = on)
        val current = engine ?: return
        renderJob?.cancel()
        renderJob = viewModelScope.launch {
            val picture = current.render(if (on) Finish() else Finish.Plain) ?: return@launch
            val edit = savedEdit(ui.stack)
            val edited = if (edit.isNeutral) null else EditRenderer(picture, readDepth(ui.stack)).export(edit)
            update(ui.stack) { it.copy(stacked = picture, edited = edited) }
            store.saveResult(ui.stack, picture)
            if (edited != null) store.saveEdited(ui.stack, edited, edit.toJson())
        }
    }

    private suspend fun savedEdit(stack: Stack): Edit = withContext(Dispatchers.IO) {
        if (stack.editFile.exists()) Edit.fromJson(stack.editFile.readText()) else Edit()
    }

    private suspend fun readDepth(stack: Stack): Bitmap? = withContext(Dispatchers.IO) {
        if (stack.depth.exists()) BitmapFactory.decodeFile(stack.depth.path) else null
    }

    // ------------------------------------------------------------------ editing

    val editor = MutableStateFlow<Editor?>(null)

    fun edit() {
        val ui = result.value ?: return
        val base = ui.stacked ?: return
        if (ui.progress != null || editor.value != null) return
        viewModelScope.launch {
            renderJob?.join()
            val opened = Editor(
                viewModelScope, ui.stack, result.value?.stacked ?: base, readDepth(ui.stack), savedEdit(ui.stack), engine, ui.finish,
            ) { e ->
                Log.w(TAG, "Editing failed", e)
                message.value = if (e is OutOfMemoryError) "Not enough memory. Close other apps and try again." else e.message
            }
            editor.value = opened
            screen.value = Screen.Edit
        }
    }

    /** Leaves the editor. Keeping the changes writes the edited picture next to the stack. */
    fun closeEditor(keep: Boolean) {
        val open = editor.value ?: return
        val stack = open.stack
        if (!keep) {
            if (open.repaired != null) keepRepairs(open)
            leaveEditor(open)
            return
        }
        if (result.value?.saving == true) return
        viewModelScope.launch {
            update(stack) { it.copy(saving = true) }
            try {
                val edit = open.state.value.edit
                val edited = if (edit.isNeutral) null else open.finish()
                val base = open.repaired
                update(stack) {
                    it.copy(edited = edited, stacked = base ?: it.stacked, view = if (edited != null) ResultView.Edited else ResultView.Stacked)
                }
                leaveEditor(open)
                if (base != null) store.saveResult(stack, base)
                store.saveEdited(stack, edited, if (edited != null) edit.toJson() else null)
                refreshLibrary()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                report(e as? Exception ?: IllegalStateException("Not enough memory to finish the picture"))
            } finally {
                update(stack) { it.copy(saving = false) }
            }
        }
    }

    /** Repairs change the stack itself, so they stay even when the other edits are dropped. */
    private fun keepRepairs(open: Editor) {
        val base = open.repaired ?: return
        update(open.stack) { it.copy(stacked = base) }
        viewModelScope.launch { store.saveResult(open.stack, base) }
    }

    private fun leaveEditor(open: Editor) {
        open.close()
        editor.value = null
        screen.value = Screen.Result(open.stack.id)
    }

    fun setView(view: ResultView) {
        val ui = result.value ?: return
        result.value = ui.copy(view = view)
        val current = engine ?: return
        viewModelScope.launch {
            when {
                view == ResultView.Single && ui.single == null -> {
                    val picture = runCatching { current.renderSingle() }.getOrNull()
                    update(ui.stack) { it.copy(single = picture) }
                }
                view == ResultView.Depth && ui.depth == null -> {
                    val picture = current.renderDepth()
                    update(ui.stack) { it.copy(depth = picture) }
                }
            }
        }
    }

    /** True while the stack is in memory, so comparisons and repairs are available. */
    val canAdjust: Boolean get() = engine != null

    fun saveJpeg(then: ((Uri) -> Unit)? = null) = save { stack, picture ->
        renderJob?.join()
        if (!stack.picture.exists()) store.saveResult(stack, picture)
        val uri = store.exportJpeg(stack)
        if (then != null) then(uri) else message.value = "Saved to Pictures / Focus Stack Pro"
    }

    fun savePng() = save { stack, picture ->
        store.exportPng(stack, picture)
        message.value = "Saved a lossless PNG to Pictures / Focus Stack Pro"
    }

    fun saveFrames() = save { stack, _ ->
        store.exportFrames(stack) { n -> message.value = "Saving frame $n of ${stack.frames.size}" }
        message.value = "Saved ${stack.frames.size} frames to Pictures / Focus Stack Pro / ${stack.id}"
    }

    private fun save(block: suspend (Stack, Bitmap) -> Unit) {
        val ui = result.value ?: return
        val picture = ui.final ?: return
        if (ui.saving) return
        viewModelScope.launch {
            update(ui.stack) { it.copy(saving = true) }
            try {
                block(ui.stack, picture)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                report(e)
            } finally {
                update(ui.stack) { it.copy(saving = false) }
            }
        }
    }

    private fun report(e: Exception) {
        Log.w(TAG, "Something went wrong", e)
        message.value = e.message ?: "Something went wrong"
    }

    override fun onCleared() {
        camera.disconnect()
    }

    companion object {
        private const val TAG = "FocusStackPro"
        private const val NOTHING_IN_FOCUS =
            "Nothing came into focus clearly. Move back a little, add light, or set near and far by hand."
        val TIMERS = listOf(0, 2, 5, 10)
        val SETTLE = listOf(150, 400, 800, 1500)
    }
}

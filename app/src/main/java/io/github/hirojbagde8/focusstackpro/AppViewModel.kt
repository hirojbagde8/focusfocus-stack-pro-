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
import io.github.hirojbagde8.focusstackpro.camera.CameraController
import io.github.hirojbagde8.focusstackpro.camera.FocusRange
import io.github.hirojbagde8.focusstackpro.camera.Lens
import io.github.hirojbagde8.focusstackpro.camera.Optics
import io.github.hirojbagde8.focusstackpro.stack.Finish
import io.github.hirojbagde8.focusstackpro.stack.Stack
import io.github.hirojbagde8.focusstackpro.stack.StackEngine
import io.github.hirojbagde8.focusstackpro.stack.StackOptions
import io.github.hirojbagde8.focusstackpro.stack.StackProgress
import io.github.hirojbagde8.focusstackpro.stack.StackStore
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
}

data class BracketUi(
    val lenses: List<Lens> = emptyList(),
    val lens: Lens? = null,
    val range: FocusRange = FocusRange(1f, 0f),
    /** Null follows the suggestion for the chosen range. */
    val frames: Int? = null,
    val timerSeconds: Int = 0,
    val settleMs: Int = 150,
    val grid: Boolean = false,
    val capture: CaptureUi? = null,
    val scan: Float? = null,
    val importing: String? = null,
) {
    val suggestedFrames: Int get() = lens?.let { Optics.framesFor(it, range) } ?: 20
    val frameCount: Int get() = frames ?: suggestedFrames
}

data class CaptureUi(val countdown: Int, val taken: Int, val total: Int)

enum class ResultView { Stacked, Single, Depth }

data class ResultUi(
    val stack: Stack,
    val options: StackOptions = StackOptions(),
    val finish: Finish = Finish(),
    val excluded: Set<Int> = emptySet(),
    /** Settings the picture on screen was made with; null when it was loaded from disk. */
    val builtWith: Pair<StackOptions, Set<Int>>? = null,
    val progress: StackProgress? = null,
    val view: ResultView = ResultView.Stacked,
    val stacked: Bitmap? = null,
    val single: Bitmap? = null,
    val depth: Bitmap? = null,
    val error: String? = null,
    val unaligned: Int = 0,
    val saving: Boolean = false,
) {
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
            timerSeconds = prefs.getInt("timer", 0),
            settleMs = prefs.getInt("settle", 150),
            grid = prefs.getBoolean("grid", false),
        ),
    )
    val result = MutableStateFlow<ResultUi?>(null)
    val library = MutableStateFlow<List<Stack>>(emptyList())
    val message = MutableStateFlow<String?>(null)

    /** Clockwise rotation of the phone from upright, in steps of 90 degrees. */
    @Volatile var deviceRotation = 0

    private var texture: SurfaceTexture? = null
    private var resumed = false
    private var captureJob: Job? = null
    private var stackJob: Job? = null
    private var renderJob: Job? = null
    private var engine: StackEngine? = null

    init {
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
            bracket.update { it.copy(lenses = lenses, lens = start, range = fullRange(start)) }
        }
        bracket.value.lens?.let { camera.connect(surface, it) }
    }

    private fun fullRange(lens: Lens?) = FocusRange(lens?.closest?.takeIf { it > 0 } ?: 1f, 0f)

    fun nextLens() {
        val ui = bracket.value
        if (ui.lenses.size < 2) return
        val lens = ui.lenses[(ui.lenses.indexOf(ui.lens) + 1) % ui.lenses.size]
        camera.settings.update { it.copy(focus = null, iso = null, shutterNs = null, ev = 0) }
        bracket.update { it.copy(lens = lens, range = fullRange(lens)) }
        connectCamera()
    }

    fun setNear(dioptres: Float) = bracket.update { it.copy(range = ordered(dioptres, it.range.far)) }
    fun setFar(dioptres: Float) = bracket.update { it.copy(range = ordered(it.range.near, dioptres)) }
    private fun ordered(a: Float, b: Float) = FocusRange(max(a, b), minOf(a, b))

    fun setFrames(count: Int?) = bracket.update { it.copy(frames = count) }

    fun cycleTimer() = bracket.update {
        val next = TIMERS[(TIMERS.indexOf(it.timerSeconds) + 1) % TIMERS.size]
        prefs.edit { putInt("timer", next) }
        it.copy(timerSeconds = next)
    }

    fun cycleSettle() = bracket.update {
        val next = SETTLE[(SETTLE.indexOf(it.settleMs) + 1) % SETTLE.size]
        prefs.edit { putInt("settle", next) }
        it.copy(settleMs = next)
    }

    fun toggleGrid() = bracket.update {
        prefs.edit { putBoolean("grid", !it.grid) }
        it.copy(grid = !it.grid)
    }

    fun focusAt(x: Float, y: Float) {
        if (captureJob?.isActive == true) return
        viewModelScope.launch {
            runCatching { camera.focusAt(x, y) }.onSuccess { found ->
                if (found != null && bracket.value.lens?.manualFocus == true) camera.settings.update { it.copy(focus = found) }
            }
        }
    }

    /** Sweeps the lens and sets near and far around what it finds. */
    fun scanRange() {
        if (captureJob?.isActive == true) return
        captureJob = viewModelScope.launch {
            bracket.update { it.copy(scan = 0f) }
            try {
                val found = camera.findRange { p -> bracket.update { it.copy(scan = p) } }
                if (found == null) message.value = "Nothing stood out clearly. Set near and far by hand."
                else bracket.update { it.copy(range = found) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                report(e)
            } finally {
                bracket.update { it.copy(scan = null) }
            }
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
            message.value = "This camera has a fixed lens and cannot focus stack. Try another camera, or import pictures."
            return
        }
        val total = ui.frameCount
        val positions = ui.range.positions(total)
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
                bracket.update { it.copy(capture = CaptureUi(0, 0, total)) }
                camera.bracket(positions, ui.settleMs.toLong(), rotation, { store.frameFile(dir, it) }) { i ->
                    bracket.update { it.copy(capture = CaptureUi(0, i + 1, total)) }
                }
                val notes = listOf(
                    "$total frames",
                    "${Optics.distance(lens, ui.range.near)} to ${Optics.distance(lens, ui.range.far)}",
                    lens.label,
                ).joinToString(" · ")
                saved = withContext(Dispatchers.IO) { store.finish(dir, imported = false, notes = notes) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                report(e)
            } finally {
                bracket.update { it.copy(capture = null) }
                if (saved == null) withContext(NonCancellable + Dispatchers.IO) { dir.deleteRecursively() }
            }
            saved?.let { refreshLibrary(); open(it) }
        }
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
                val stack = store.import(uris) { n -> bracket.update { it.copy(importing = "Copying $n of ${uris.size}") } }
                refreshLibrary()
                open(stack)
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

    fun open(stack: Stack) {
        leaveResult()
        result.value = ResultUi(stack)
        screen.value = Screen.Result(stack.id)
        if (stack.result.exists()) {
            viewModelScope.launch {
                val picture = withContext(Dispatchers.IO) { BitmapFactory.decodeFile(stack.result.path) }
                update(stack) { if (it.stacked == null) it.copy(stacked = picture) else it }
            }
        } else {
            restack()
        }
    }

    private fun leaveResult() {
        renderJob?.cancel()
        stackJob?.cancel()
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
        val frames = ui.stack.frames.filterIndexed { i, _ -> i !in ui.excluded }
        stackJob = viewModelScope.launch {
            old?.close()
            update(ui.stack) { it.copy(progress = StackProgress("Starting", 0, frames.size, 0f), error = null) }
            try {
                val built = StackEngine.build(frames, ui.options, maxPixels) { p ->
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
                        view = ResultView.Stacked, unaligned = built.unaligned.size,
                    )
                }
                val picture = built.render(result.value?.finish ?: ui.finish)
                update(ui.stack) { it.copy(stacked = picture, progress = null) }
                if (picture != null) store.saveResult(ui.stack, picture)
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

    fun setFinish(finish: Finish) {
        val ui = result.value ?: return
        result.value = ui.copy(finish = finish)
        val current = engine ?: return
        renderJob?.cancel()
        renderJob = viewModelScope.launch {
            delay(60)
            val picture = current.render(finish) ?: return@launch
            update(ui.stack) { it.copy(stacked = picture) }
            delay(600)
            store.saveResult(ui.stack, picture)
        }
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

    /** True while the stack is in memory, so sharpness, clarity and comparisons are available. */
    val canAdjust: Boolean get() = engine != null

    fun saveJpeg(then: ((Uri) -> Unit)? = null) = save { stack, picture ->
        renderJob?.join()
        store.saveResult(stack, picture)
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
        val picture = ui.stacked ?: return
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

    private companion object {
        const val TAG = "FocusStackPro"
        val TIMERS = listOf(0, 2, 5, 10)
        val SETTLE = listOf(150, 400, 800, 1500)
    }
}

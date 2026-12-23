package io.github.hirojbagde8.focusstackpro.edit

import android.graphics.Bitmap
import io.github.hirojbagde8.focusstackpro.stack.Finish
import io.github.hirojbagde8.focusstackpro.stack.Stack
import io.github.hirojbagde8.focusstackpro.stack.StackEngine
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class Panel(val title: String) {
    Looks("Looks"), Light("Light"), Colour("Colour"), Detail("Detail"), Background("Background"), Crop("Crop"), Retouch("Retouch")
}

/** A rendered picture. A new wrapper each time tells the screen to redraw, even when the pixels are reused. */
class Shown(val bitmap: Bitmap)

data class EditorUi(
    val edit: Edit,
    val panel: Panel = Panel.Light,
    val canUndo: Boolean = false,
    val canRedo: Boolean = false,
    val picture: Shown? = null,
    val looks: Map<Look?, Bitmap> = emptyMap(),
    val showBackground: Boolean = false,
    val repairFrame: File? = null,
    val repairPicture: Bitmap? = null,
    val repairs: Int = 0,
    val busy: String? = null,
)

/** One editing session. Changes are kept as settings with full undo; pixels are only written by [finish]. */
class Editor(
    private val scope: CoroutineScope,
    val stack: Stack,
    base: Bitmap,
    depth: Bitmap?,
    start: Edit,
    private val engine: StackEngine?,
    private val finish: Finish,
    private val onError: (Throwable) -> Unit,
) {
    val state = MutableStateFlow(EditorUi(start))
    private val renderer = EditRenderer(base, depth)
    private val undo = ArrayList<Edit>()
    private val redo = ArrayList<Edit>()
    private var lastKey: Any? = null
    private var lastTime = 0L
    private val pictureVersion = MutableStateFlow(0)
    private val jobs = ArrayList<Job>()

    val width: Int get() = renderer.width
    val height: Int get() = renderer.height
    val hasDepth: Boolean get() = renderer.hasDepth
    val original: Bitmap get() = renderer.original
    /** Frames to repair from; empty when the stack is not in memory. */
    val repairFrames: List<File> get() = engine?.repairFrames.orEmpty()

    init {
        jobs += scope.launch {
            combine(
                state.map { ui ->
                    // Turning and cropping happen on screen; only a vignette needs new pixels for them.
                    val e = ui.edit
                    (if (e[Tool.Vignette] == 0 && e.look?.settings?.containsKey(Tool.Vignette.slot) != true) e.copy(frame = Frame()) else e) to
                        (ui.showBackground && ui.panel == Panel.Background)
                }.distinctUntilChanged(),
                pictureVersion,
            ) { settings, _ -> settings }.collectLatest { (edit, guide) ->
                attempt {
                    val quick = renderer.preview(edit, guide)
                    state.update { it.copy(picture = Shown(quick)) }
                    if (!guide) {
                        delay(450)
                        val full = renderer.fullSize(edit)
                        state.update { it.copy(picture = Shown(full)) }
                    }
                }
            }
        }
        jobs += scope.launch {
            attempt {
                for (look in listOf(null) + Look.entries.filter { !it.needsDepth || renderer.hasDepth }) {
                    val thumb = renderer.look(look, 150)
                    state.update { it.copy(looks = it.looks + (look to thumb)) }
                }
            }
        }
    }

    private suspend fun attempt(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: OutOfMemoryError) {
            onError(e)
        } catch (e: IllegalStateException) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            onError(e)
        }
    }

    /** Changes with the same [key] in quick succession, such as one slider move, count as one undo step. */
    fun change(key: Any, edit: (Edit) -> Edit) {
        val before = state.value.edit
        val after = edit(before)
        if (after == before) return
        val now = System.currentTimeMillis()
        if (key != lastKey || now - lastTime > 1200) {
            undo += before
            if (undo.size > 100) undo.removeAt(0)
        }
        lastKey = key
        lastTime = now
        redo.clear()
        state.update { it.copy(edit = after, canUndo = undo.isNotEmpty(), canRedo = false) }
    }

    fun undo() = step(undo, redo)
    fun redo() = step(redo, undo)

    private fun step(from: MutableList<Edit>, to: MutableList<Edit>) {
        if (from.isEmpty()) return
        to += state.value.edit
        val edit = from.removeAt(from.size - 1)
        lastKey = null
        state.update { it.copy(edit = edit, canUndo = undo.isNotEmpty(), canRedo = redo.isNotEmpty()) }
    }

    fun show(panel: Panel) = state.update { it.copy(panel = panel, showBackground = false) }
    fun showBackground(show: Boolean) = state.update { it.copy(showBackground = show) }

    fun automatic() {
        scope.launch {
            attempt {
                val better = renderer.suggest(state.value.edit)
                change("auto") { better }
            }
        }
    }

    fun heal(x: Float, y: Float, radius: Float) {
        scope.launch {
            attempt {
                val spot = renderer.spot(state.value.edit, x.coerceIn(0f, 1f), y.coerceIn(0f, 1f), radius)
                change(spot) { it.copy(spots = it.spots + spot) }
            }
        }
    }

    // ------------------------------------------------------------------ repairing the stack from one of its frames

    fun chooseRepairFrame(frame: File) = busy("Lining up the frame") {
        val picture = engine?.loadBrush(frame)
        state.update { it.copy(repairFrame = frame, repairPicture = picture) }
    }

    fun releaseRepairFrame() = state.update { it.copy(repairFrame = null, repairPicture = null) }

    fun paint(points: FloatArray, radius: Float) = busy("Repairing") {
        engine?.paint(points, radius)
        state.update { it.copy(repairs = it.repairs + 1) }
        reload()
    }

    fun undoRepair() = busy("Undoing") {
        if (engine?.undoPaint() == true) state.update { it.copy(repairs = maxOf(0, it.repairs - 1)) }
        reload()
    }

    private suspend fun reload() {
        val base = engine?.render(finish) ?: return
        renderer.replaceBase(base)
        repaired = base
        pictureVersion.value++
    }

    /** The merged picture after repairs, or null if nothing was repaired. */
    var repaired: Bitmap? = null
        private set

    private fun busy(what: String, block: suspend () -> Unit) {
        if (state.value.busy != null) return
        scope.launch {
            state.update { it.copy(busy = what) }
            try {
                attempt(block)
            } finally {
                state.update { it.copy(busy = null) }
            }
        }
    }

    suspend fun finish(): Bitmap = renderer.export(state.value.edit)

    fun close() {
        jobs.forEach { it.cancel() }
    }
}

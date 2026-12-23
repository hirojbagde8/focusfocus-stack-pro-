package io.github.hirojbagde8.focusstackpro.edit

import android.graphics.Bitmap
import android.graphics.Matrix
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Applies an [Edit] to a picture. A reduced copy answers slider moves at once; the full picture follows
 * when the person pauses, and is what gets saved.
 */
class EditRenderer(base: Bitmap, private val depth: Bitmap?) {
    private val lock = Mutex()
    private var full: Bitmap = base
    private var small: Bitmap = reduce(base)
    private val healed = HashMap<Boolean, Pair<List<Spot>, Bitmap>>()
    private val buffers = arrayOfNulls<Bitmap>(3)
    private var next = 0

    val width: Int get() = full.width
    val height: Int get() = full.height
    val hasDepth: Boolean get() = depth != null

    /** The unedited picture at screen size. */
    val original: Bitmap get() = small

    suspend fun replaceBase(bitmap: Bitmap) = work {
        full = bitmap
        small = reduce(bitmap)
        healed.clear()
    }

    /** The whole picture with light, colour and healing applied, but not yet turned or cropped. */
    suspend fun preview(edit: Edit, showBackground: Boolean): Bitmap = work {
        val source = healed(edit.spots, small, false)
        next = (next + 1) % buffers.size
        val out = buffers[next]?.takeIf { it.width == source.width && it.height == source.height }
            ?: Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888).also { buffers[next] = it }
        NativeEditor.adjust(source, depth, edit.settings(source.width, source.height, showBackground), source.width.toFloat() / full.width, out)
        out
    }

    suspend fun fullSize(edit: Edit): Bitmap = work { develop(edit) }

    /** The finished picture, turned, straightened and cropped. */
    suspend fun export(edit: Edit): Bitmap = work {
        val developed = develop(edit)
        val frame = edit.frame
        if (frame.copy(ratio = Ratio.Free) == Frame()) return@work developed
        val w = developed.width
        val h = developed.height
        val (outW, outH) = frame.outputSize(w, h)
        val toPicture = Matrix()
        frame.matrix(w, h).invert(toPicture)
        val x0 = frame.left * frame.turnedWidth(w, h)
        val y0 = frame.top * frame.turnedHeight(w, h)
        val sx = (frame.right - frame.left) * frame.turnedWidth(w, h) / outW
        val sy = (frame.bottom - frame.top) * frame.turnedHeight(w, h) / outH
        val m = FloatArray(9).also(toPicture::getValues).map { it.toDouble() }
        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        NativeEditor.transform(
            developed, out,
            doubleArrayOf(m[0] * sx, m[1] * sy, m[0] * x0 + m[1] * y0 + m[2], m[3] * sx, m[4] * sy, m[3] * x0 + m[4] * y0 + m[5]),
        )
        developed.recycle()
        out
    }

    suspend fun look(look: Look?, size: Int): Bitmap = work {
        val k = size.toFloat() / minOf(small.width, small.height)
        val source = Bitmap.createScaledBitmap(small, max(8, (small.width * k).roundToInt()), max(8, (small.height * k).roundToInt()), true).soft()
        val out = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        NativeEditor.adjust(source, depth, Edit(look = look).settings(source.width, source.height), 0.3f, out)
        out
    }

    suspend fun suggest(edit: Edit): Edit = work {
        val values = NativeEditor.suggest(healed(edit.spots, small, false))
        Tool.automatic.foldIndexed(edit) { i, e, tool -> e.with(tool, (values[i] * 100).roundToInt()) }
    }

    /** Chooses what to cover a spot with. Decided once, on the full picture, so preview and result agree. */
    suspend fun spot(edit: Edit, x: Float, y: Float, radius: Float): Spot = work {
        val from = NativeEditor.findPatch(healed(edit.spots, full, true), x, y, radius)
        Spot(x, y, radius, from[0], from[1])
    }

    private fun develop(edit: Edit): Bitmap {
        val source = healed(edit.spots, full, true)
        val out = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        NativeEditor.adjust(source, depth, edit.settings(source.width, source.height), 1f, out)
        return out
    }

    private fun healed(spots: List<Spot>, source: Bitmap, isFull: Boolean): Bitmap {
        if (spots.isEmpty()) return source.also { healed.remove(isFull) }
        val (done, bitmap) = healed[isFull] ?: (emptyList<Spot>() to source)
        if (done == spots) return bitmap
        // Adding one more spot continues from the last picture; anything else starts over.
        val more = done.isNotEmpty() && spots.size > done.size && spots.subList(0, done.size) == done
        val target = if (more) bitmap else source.copy(Bitmap.Config.ARGB_8888, true)
        for (s in if (more) spots.drop(done.size) else spots) NativeEditor.heal(target, s.x, s.y, s.radius, s.fromX, s.fromY)
        healed[isFull] = spots to target
        return target
    }

    private suspend fun <T> work(block: () -> T): T = withContext(Dispatchers.Default) { lock.withLock { block() } }

    private companion object {
        fun reduce(b: Bitmap): Bitmap {
            val k = 1600f / max(b.width, b.height)
            return if (k >= 1f) b.soft() else Bitmap.createScaledBitmap(b, (b.width * k).roundToInt(), (b.height * k).roundToInt(), true).soft()
        }

        /** The native code reads plain ARGB pixels. */
        fun Bitmap.soft(): Bitmap = if (config == Bitmap.Config.ARGB_8888) this else copy(Bitmap.Config.ARGB_8888, false)
    }
}

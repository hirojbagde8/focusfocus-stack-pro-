package io.github.hirojbagde8.focusstackpro.stack

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import androidx.exifinterface.media.ExifInterface
import java.io.File
import kotlin.math.max
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class StackMethod(val title: String, val summary: String) {
    Detail("Detail", "Finest detail with a clean background. Best for most subjects."),
    DepthMap("Depth map", "Copies pixels straight from the sharpest frame. Most natural colour on smooth surfaces."),
    Pyramid("Pyramid", "For hair, bristles and edges that cross in front of each other."),
}

/** How carefully frames are lined up: the long side, in pixels, of the copies that get compared. */
enum class Alignment(val title: String, val pixels: Int) { Off("Off", 0), Fast("Fast", 1200), Balanced("Balanced", 2200), Precise("Precise", 3300) }

data class StackOptions(
    val method: StackMethod = StackMethod.Detail,
    val radius: Int = 4,
    val smoothing: Int = 2,
    val alignment: Alignment = Alignment.Balanced,
    /** The frame the others are lined up with, or -1 to choose automatically. */
    val anchor: Int = -1,
)

/** How the finished picture is developed. All 0..1, except colour from -1 to 1. */
data class Finish(
    val light: Float = 0.7f,
    val sharpness: Float = 0.45f,
    val clarity: Float = 0.15f,
    val colour: Float = 0.1f,
    val noise: Float = 0.3f,
) {
    companion object {
        /** The merged pixels as they are. */
        val Plain = Finish(0f, 0f, 0f, 0f, 0f)
    }
}

data class StackProgress(val stage: String, val done: Int, val total: Int, val fraction: Float)

/**
 * A finished stack held in native memory, so sharpness and clarity can be changed without stacking again.
 * Call [close] when done with it: a 12-megapixel stack keeps about 100 MB.
 */
class StackEngine private constructor(
    private var handle: Long,
    private val frames: List<File>,
    private val sample: Int,
    val rotation: Int,
    /** Frames that did not fit the others and were left out. */
    val leftOut: List<Int>,
) {
    private val lock = Mutex()

    private fun sizeForOutput(divide: Int = 1): Pair<Int, Int> {
        val w = NativeStacker.outputWidth(handle) / divide
        val h = NativeStacker.outputHeight(handle) / divide
        return if (rotation % 180 == 0) w to h else h to w
    }

    suspend fun render(finish: Finish): Bitmap? = locked {
        val (w, h) = sizeForOutput()
        Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
            NativeStacker.render(
                handle, it, rotation, finish.light, finish.sharpness, finish.clarity, finish.colour, finish.noise,
            )
        }
    }

    /** Depth in colour for looking at, or as plain grey (0 near, 255 far) for the editor. */
    suspend fun renderDepth(grey: Boolean = false): Bitmap? = locked {
        val (w, h) = sizeForOutput(2)
        Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { NativeStacker.renderDepth(handle, it, rotation, grey) }
    }

    /** The sharpest frame of the bracket on its own, lined up with the result for comparison. */
    suspend fun renderSingle(): Bitmap? = locked { renderFrame(NativeStacker.sharpestFrame(handle)) }

    /** Frames that can repair the stack: those that made it into it. */
    val repairFrames: List<File> get() = frames.filterIndexed { i, _ -> i !in leftOut }

    /** Gets one frame ready for painting from, and returns it lined up with the result. */
    suspend fun loadBrush(frame: File): Bitmap? = locked {
        val index = frames.indexOf(frame)
        val source = decode(frame, sample)
        NativeStacker.loadBrush(handle, index, source)
        source.recycle()
        renderFrame(index)
    }

    /** Copies the loaded frame into the stack along a stroke. [points] are x, y pairs in the upright picture (0..1). */
    suspend fun paint(points: FloatArray, radius: Float) = locked { NativeStacker.paint(handle, points, radius, rotation) }

    suspend fun undoPaint(): Boolean = locked { NativeStacker.undoPaint(handle) } == true

    private fun renderFrame(index: Int): Bitmap {
        val source = decode(frames[index], sample)
        val (w, h) = sizeForOutput()
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
            NativeStacker.renderFrame(handle, index, source, it, rotation)
            source.recycle()
        }
    }

    suspend fun close() = withContext(Dispatchers.Default) {
        lock.withLock {
            if (handle != 0L) NativeStacker.destroy(handle)
            handle = 0L
        }
    }

    private suspend fun <T> locked(block: () -> T): T? = withContext(Dispatchers.Default) {
        lock.withLock { if (handle == 0L) null else block() }
    }

    companion object {
        /** Native bytes needed per output pixel at the busiest moment. */
        private const val BYTES_PER_PIXEL = 32L

        /** Largest frame this device can stack comfortably. */
        fun maxPixels(context: Context): Long {
            val info = ActivityManager.MemoryInfo()
            context.getSystemService(ActivityManager::class.java).getMemoryInfo(info)
            return (info.totalMem / 10 / BYTES_PER_PIXEL).coerceIn(8_000_000L, 52_000_000L)
        }

        suspend fun build(
            frames: List<File>,
            options: StackOptions,
            maxPixels: Long,
            onProgress: (StackProgress) -> Unit,
        ): StackEngine {
            var built: StackEngine? = null
            try {
                withContext(Dispatchers.Default) { built = stack(frames, options, maxPixels, onProgress) }
                return checkNotNull(built)
            } catch (t: Throwable) {
                // Cancelled at the last moment: nobody will receive the engine, so free its memory here.
                withContext(NonCancellable) { built?.close() }
                throw t
            }
        }

        private suspend fun stack(
            frames: List<File>,
            options: StackOptions,
            maxPixels: Long,
            onProgress: (StackProgress) -> Unit,
        ): StackEngine {
            require(frames.size >= 2) { "Pick at least two frames to stack" }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(frames[0].path, bounds)
            require(bounds.outWidth > 0) { "The first frame could not be read" }
            var sample = 1
            while (bounds.outWidth.toLong() * bounds.outHeight / (sample * sample) > maxPixels) sample *= 2
            val rotation = rotationOf(frames[0], bounds.outMimeType)

            val first = decode(frames[0], sample)
            val width = first.width
            val height = first.height
            first.recycle()

            val n = frames.size
            val align = options.alignment != Alignment.Off
            val alignWork = if (align) n else 0
            val total = alignWork + n * 4f
            var worked = 0f
            fun report(stage: String, done: Int) = onProgress(StackProgress(stage, done, n, worked / total))

            val handle = NativeStacker.create(
                n, width, height, options.method.ordinal, options.radius, options.smoothing,
                align = align, anchor = options.anchor, matchExposure = true,
            )
            return try {
                if (align) {
                    var reduce = 1
                    while (max(width, height) / reduce > options.alignment.pixels) reduce *= 2
                    eachFrame(frames, sample * reduce) { i, bitmap ->
                        report("Aligning", i + 1)
                        NativeStacker.addAlignmentFrame(handle, bitmap)
                        worked += 1f
                    }
                }
                NativeStacker.finishAlignment(handle)
                val leftOut = frames.indices.filter { !NativeStacker.isUsed(handle, it) }
                check(frames.size - leftOut.size >= 2) {
                    "These pictures do not show the same subject from the same place, so they cannot be stacked"
                }
                for (pass in 0..1) {
                    eachFrame(frames, sample) { i, bitmap ->
                        report(if (pass == 0) "Finding focus" else "Combining", i + 1)
                        require(bitmap.width == width && bitmap.height == height) {
                            "Frame ${i + 1} is a different size from the others"
                        }
                        NativeStacker.addFrame(handle, pass, i, bitmap)
                        worked += 2f
                    }
                    NativeStacker.finishPass(handle, pass)
                }
                StackEngine(handle, frames, sample, rotation, leftOut)
            } catch (t: Throwable) {
                NativeStacker.destroy(handle)
                throw t
            }
        }

        /** Decodes the next frame while the current one is being processed. */
        private suspend fun eachFrame(frames: List<File>, sample: Int, use: (Int, Bitmap) -> Unit) = coroutineScope {
            var spare: Bitmap? = null
            var upcoming = async(Dispatchers.IO) { decode(frames[0], sample) }
            for (i in frames.indices) {
                val bitmap = upcoming.await()
                if (i + 1 < frames.size) {
                    val reuse = spare
                    spare = null
                    upcoming = async(Dispatchers.IO) { decode(frames[i + 1], sample, reuse) }
                }
                ensureActive()
                use(i, bitmap)
                spare = bitmap
            }
        }

        private fun decode(file: File, sample: Int, reuse: Bitmap? = null): Bitmap {
            fun options(target: Bitmap?) = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
                inMutable = true
                inBitmap = target
            }
            val bitmap = if (reuse == null) null else try {
                BitmapFactory.decodeFile(file.path, options(reuse))
            } catch (_: IllegalArgumentException) {
                null
            }
            return bitmap ?: BitmapFactory.decodeFile(file.path, options(null))
                ?: throw IllegalStateException("${file.name} could not be read")
        }

        fun rotationOf(file: File, mime: String?): Int {
            // The system decoder already turns HEIC pictures upright.
            if (mime == "image/heif" || mime == "image/heic" || mime == "image/avif") return 0
            return runCatching { ExifInterface(file).rotationDegrees }.getOrDefault(0)
        }
    }
}

package io.github.hirojbagde8.focusstackpro.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata as M
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import io.github.hirojbagde8.focusstackpro.stack.NativeStacker
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Everything the person can set by hand. A null value means automatic. */
data class ProSettings(
    val focus: Float? = null,
    val iso: Int? = null,
    val shutterNs: Long? = null,
    val kelvin: Int? = null,
    val ev: Int = 0,
    val torch: Boolean = false,
) {
    val manualExposure: Boolean get() = iso != null && shutterNs != null
}

/** What the camera is doing right now. */
data class Readout(
    val iso: Int? = null,
    val shutterNs: Long? = null,
    val focus: Float? = null,
)

data class PeakingOptions(val enabled: Boolean = true, val threshold: Int = 60, val argb: Int = 0xFF5CFFB0.toInt())

/** One analysed viewfinder frame. [overlay] marks in-focus edges and is already upright. */
class ViewfinderFrame(val overlay: Bitmap?, val histogram: IntArray, val tiles: FloatArray, val timestamp: Long)

/** Drives Camera2: live view, manual controls, tap to focus, range finding and focus bracketing. */
class CameraController(context: Context) {
    private val manager = context.getSystemService(CameraManager::class.java)
    private val thread = HandlerThread("camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val dispatcher = handler.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val analysisThread = HandlerThread("viewfinder").apply { start() }
    private val analysisHandler = Handler(analysisThread.looper)

    val settings = MutableStateFlow(ProSettings())
    val peaking = MutableStateFlow(PeakingOptions())

    private val _readout = MutableStateFlow(Readout())
    val readout: StateFlow<Readout> = _readout.asStateFlow()
    private val _frame = MutableStateFlow<ViewfinderFrame?>(null)
    val frame: StateFlow<ViewfinderFrame?> = _frame.asStateFlow()
    private val _ready = MutableStateFlow(false)
    val ready: StateFlow<Boolean> = _ready.asStateFlow()
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private class Session(
        val lens: Lens,
        val device: CameraDevice,
        val capture: CameraCaptureSession,
        val preview: Surface,
        val analysis: ImageReader,
        val photo: ImageReader,
    )

    private val mutex = Mutex()
    private var connection: Job? = null
    private var session: Session? = null
    private var lastResult: TotalCaptureResult? = null
    private var pendingPhoto: CompletableDeferred<ByteArray>? = null
    private var busy = false
    private var tagCounter = 0
    private val results = MutableSharedFlow<TotalCaptureResult>(0, 32, BufferOverflow.DROP_OLDEST)

    init {
        scope.launch {
            settings.collect {
                if (!busy) showPreview()
                delay(25)
            }
        }
    }

    fun connect(texture: SurfaceTexture, lens: Lens) {
        connection?.cancel()
        connection = scope.launch {
            mutex.withLock {
                closeSession()
                _error.value = null
                try {
                    openSession(texture, lens)
                    showPreview()
                    _ready.value = true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Camera did not start", e)
                    closeSession()
                    _error.value = "The camera did not start. Close other camera apps and try again."
                }
            }
        }
    }

    fun disconnect() {
        connection?.cancel()
        connection = scope.launch { withContext(NonCancellable) { mutex.withLock { closeSession() } } }
    }

    private fun closeSession() {
        _ready.value = false
        _frame.value = null
        lastResult = null
        pendingPhoto?.cancel()
        pendingPhoto = null
        session?.let {
            runCatching { it.capture.close() }
            runCatching { it.device.close() }
            it.photo.close()
            // Closing the reader frees the memory behind its images, so let a running analysis finish.
            synchronized(analysisLock) { it.analysis.close() }
            it.preview.release()
        }
        session = null
    }

    @SuppressLint("MissingPermission")
    private suspend fun openDevice(id: String): CameraDevice = suspendCancellableCoroutine { waiting ->
        manager.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(device: CameraDevice) {
                if (waiting.isActive) waiting.resume(device) else device.close()
            }

            override fun onDisconnected(device: CameraDevice) = lost(device, "Another app is using the camera.", waiting)

            override fun onError(device: CameraDevice, code: Int) =
                lost(device, "The camera stopped working (code $code). Reopen the app to try again.", waiting)
        }, handler)
    }

    private fun lost(device: CameraDevice, message: String, waiting: CancellableContinuation<CameraDevice>) {
        device.close()
        if (waiting.isActive) {
            waiting.resumeWithException(IllegalStateException(message))
        } else if (session?.device === device) {
            closeSession()
            _error.value = message
        }
    }

    private suspend fun openSession(texture: SurfaceTexture, lens: Lens) {
        val device = openDevice(lens.id)
        texture.setDefaultBufferSize(lens.previewSize.width, lens.previewSize.height)
        val preview = Surface(texture)
        val analysis = ImageReader.newInstance(
            lens.analysisSize.width, lens.analysisSize.height, ImageFormat.YUV_420_888, 2,
        )
        val photo = ImageReader.newInstance(lens.photoSize.width, lens.photoSize.height, ImageFormat.JPEG, 2)
        analysis.setOnImageAvailableListener({ analyse(it, lens) }, analysisHandler)
        photo.setOnImageAvailableListener({ reader ->
            reader.acquireNextImage()?.use { image ->
                val buffer = image.planes[0].buffer
                val bytes = ByteArray(buffer.remaining()).also(buffer::get)
                pendingPhoto?.complete(bytes)
            }
        }, handler)
        try {
            val capture = suspendCancellableCoroutine { waiting ->
                @Suppress("DEPRECATION")
                device.createCaptureSession(
                    listOf(preview, analysis.surface, photo.surface),
                    object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(s: CameraCaptureSession) {
                            if (waiting.isActive) waiting.resume(s) else s.close()
                        }

                        override fun onConfigureFailed(s: CameraCaptureSession) {
                            if (waiting.isActive) waiting.resumeWithException(IllegalStateException("Streams refused"))
                        }
                    },
                    handler,
                )
            }
            session = Session(lens, device, capture, preview, analysis, photo)
        } catch (t: Throwable) {
            device.close()
            synchronized(analysisLock) { analysis.close() }
            photo.close()
            preview.release()
            throw t
        }
    }

    // ------------------------------------------------------------------ requests

    /** Exposure held constant through a bracket, so every frame has the same brightness. */
    private class Exposure(val iso: Int, val shutterNs: Long, val boost: Int?)

    private fun build(
        s: Session,
        template: Int,
        exposure: Exposure? = null,
        focus: Float? = null,
        lock: Boolean = false,
    ): CaptureRequest.Builder {
        val pro = settings.value
        val lens = s.lens
        val still = template == CameraDevice.TEMPLATE_STILL_CAPTURE
        return s.device.createCaptureRequest(template).apply {
            set(CaptureRequest.CONTROL_MODE, M.CONTROL_MODE_AUTO)

            val position = focus ?: pro.focus
            if (position != null && lens.manualFocus) {
                set(CaptureRequest.CONTROL_AF_MODE, M.CONTROL_AF_MODE_OFF)
                set(CaptureRequest.LENS_FOCUS_DISTANCE, position)
            } else if (M.CONTROL_AF_MODE_CONTINUOUS_PICTURE in lens.focusModes) {
                set(CaptureRequest.CONTROL_AF_MODE, M.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }

            val manual = exposure ?: if (pro.manualExposure) Exposure(pro.iso!!, pro.shutterNs!!, null) else null
            if (manual != null && lens.manualExposure) {
                var iso = manual.iso
                var shutter = manual.shutterNs
                if (!still && shutter > PREVIEW_LIMIT_NS) {
                    // Keep live view fluid during long exposures by trading time for sensitivity.
                    iso = min(iso.toLong() * shutter / PREVIEW_LIMIT_NS, lens.isoRange!!.upper.toLong()).toInt()
                    shutter = PREVIEW_LIMIT_NS
                }
                set(CaptureRequest.CONTROL_AE_MODE, M.CONTROL_AE_MODE_OFF)
                set(CaptureRequest.SENSOR_SENSITIVITY, iso)
                set(CaptureRequest.SENSOR_EXPOSURE_TIME, shutter)
                set(CaptureRequest.SENSOR_FRAME_DURATION, max(shutter, 33_333_333L))
                manual.boost?.let { set(CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST, it) }
            } else {
                set(CaptureRequest.CONTROL_AE_MODE, M.CONTROL_AE_MODE_ON)
                set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, pro.ev.coerceIn(lens.evRange.lower, lens.evRange.upper))
                set(CaptureRequest.CONTROL_AE_LOCK, lock)
            }

            val kelvin = pro.kelvin
            if (kelvin == null) {
                set(CaptureRequest.CONTROL_AWB_MODE, M.CONTROL_AWB_MODE_AUTO)
                set(CaptureRequest.CONTROL_AWB_LOCK, lock)
            } else if (lens.manualWhiteBalance) {
                set(CaptureRequest.CONTROL_AWB_MODE, M.CONTROL_AWB_MODE_OFF)
                set(CaptureRequest.COLOR_CORRECTION_MODE, M.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
                set(CaptureRequest.COLOR_CORRECTION_GAINS, Optics.gains(lens, kelvin))
                lastResult?.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)
                    ?.let { set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, it) }
            } else {
                set(CaptureRequest.CONTROL_AWB_MODE, Optics.nearestMode(lens, kelvin))
            }

            set(CaptureRequest.FLASH_MODE, if (pro.torch && lens.torch) M.FLASH_MODE_TORCH else M.FLASH_MODE_OFF)
            if (lens.stabilised) set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, M.LENS_OPTICAL_STABILIZATION_MODE_ON)
            set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, M.CONTROL_VIDEO_STABILIZATION_MODE_OFF)

            if (still) {
                addTarget(s.photo.surface)
                set(CaptureRequest.JPEG_QUALITY, 100.toByte())
                // Zero-shutter-lag would return a frame from before the lens moved.
                set(CaptureRequest.CONTROL_ENABLE_ZSL, false)
                if (M.NOISE_REDUCTION_MODE_HIGH_QUALITY in lens.noiseModes) {
                    set(CaptureRequest.NOISE_REDUCTION_MODE, M.NOISE_REDUCTION_MODE_HIGH_QUALITY)
                }
                if (M.EDGE_MODE_HIGH_QUALITY in lens.edgeModes) {
                    set(CaptureRequest.EDGE_MODE, M.EDGE_MODE_HIGH_QUALITY)
                }
            } else {
                addTarget(s.preview)
                addTarget(s.analysis.surface)
            }
        }
    }

    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        private var count = 0
        override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            lastResult = result
            results.tryEmit(result)
            if (count++ % 4 == 0) {
                _readout.value = Readout(
                    result.get(CaptureResult.SENSOR_SENSITIVITY),
                    result.get(CaptureResult.SENSOR_EXPOSURE_TIME),
                    result.get(CaptureResult.LENS_FOCUS_DISTANCE),
                )
            }
        }
    }

    private fun repeat(s: Session, builder: CaptureRequest.Builder): Int {
        val tag = ++tagCounter
        builder.setTag(tag)
        s.capture.setRepeatingRequest(builder.build(), previewCallback, handler)
        return tag
    }

    private fun showPreview() {
        val s = session ?: return
        try {
            repeat(s, build(s, CameraDevice.TEMPLATE_PREVIEW))
        } catch (e: Exception) {
            Log.w(TAG, "Preview update failed", e)
        }
    }

    // ------------------------------------------------------------------ viewfinder analysis

    private val overlays = arrayOfNulls<Bitmap>(3)
    private var overlayIndex = 0
    private val analysisLock = Any()

    private fun analyse(reader: ImageReader, lens: Lens) = synchronized(analysisLock) {
        val image = try {
            reader.acquireLatestImage()
        } catch (_: IllegalStateException) {
            null
        }
        image?.use {
            val rotation = lens.sensorRotation
            val w = if (rotation % 180 == 0) image.width else image.height
            val h = if (rotation % 180 == 0) image.height else image.width
            val options = peaking.value
            // Three buffers in turn, so the one on screen is never written to.
            overlayIndex = (overlayIndex + 1) % overlays.size
            val overlay = if (!options.enabled) null else {
                overlays[overlayIndex]?.takeIf { it.width == w && it.height == h }
                    ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { overlays[overlayIndex] = it }
            }
            val histogram = IntArray(NativeStacker.HISTOGRAM_BINS)
            val tiles = FloatArray(NativeStacker.TILES)
            val plane = image.planes[0]
            val c = options.argb
            val abgr = (c and 0xFF00FF00.toInt()) or ((c and 0xFF) shl 16) or ((c shr 16) and 0xFF)
            NativeStacker.analysePreview(
                plane.buffer, image.width, image.height, plane.rowStride, rotation, lens.front,
                options.threshold, abgr, overlay, histogram, tiles,
            )
            if (session?.analysis === reader) _frame.value = ViewfinderFrame(overlay, histogram, tiles, image.timestamp)
        }
    }

    // ------------------------------------------------------------------ focusing

    /** Autofocuses on a point given in upright view coordinates (0..1) and returns the distance found. */
    suspend fun focusAt(x: Float, y: Float): Float? = exclusive { s ->
        val lens = s.lens
        if (M.CONTROL_AF_MODE_AUTO !in lens.focusModes) return@exclusive null
        val vx = if (lens.front) 1 - x else x
        val (sx, sy) = when (lens.sensorRotation) {
            90 -> y to 1 - vx
            180 -> 1 - vx to 1 - y
            270 -> 1 - y to vx
            else -> vx to y
        }
        val a = lens.activeArray
        val half = (min(a.width(), a.height()) * 0.05f).toInt()
        val cx = (sx * a.width()).toInt().coerceIn(half, a.width() - half - 1)
        val cy = (sy * a.height()).toInt().coerceIn(half, a.height() - half - 1)
        val area = arrayOf(
            MeteringRectangle(Rect(cx - half, cy - half, cx + half, cy + half), MeteringRectangle.METERING_WEIGHT_MAX - 1),
        )
        fun request() = build(s, CameraDevice.TEMPLATE_PREVIEW).apply {
            set(CaptureRequest.CONTROL_AF_MODE, M.CONTROL_AF_MODE_AUTO)
            if (lens.maxFocusAreas > 0) set(CaptureRequest.CONTROL_AF_REGIONS, area)
            if (lens.maxMeteringAreas > 0) set(CaptureRequest.CONTROL_AE_REGIONS, area)
        }
        val tag = repeat(s, request())
        withTimeoutOrNull(1500) { results.first { it.request.tag == tag } }
        val trigger = request().apply { set(CaptureRequest.CONTROL_AF_TRIGGER, M.CONTROL_AF_TRIGGER_START) }
        s.capture.capture(trigger.build(), previewCallback, handler)
        var scanned = false
        val done = withTimeoutOrNull(3500) {
            results.first { r ->
                when (r.get(CaptureResult.CONTROL_AF_STATE)) {
                    M.CONTROL_AF_STATE_ACTIVE_SCAN -> { scanned = true; false }
                    M.CONTROL_AF_STATE_FOCUSED_LOCKED, M.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> true
                    M.CONTROL_AF_STATE_INACTIVE -> scanned
                    else -> false
                }
            }
        }
        (done ?: lastResult)?.get(CaptureResult.LENS_FOCUS_DISTANCE)?.coerceIn(0f, lens.closest)
    }

    /** Sweeps the lens and returns the span in which something in the scene comes into focus. */
    suspend fun findRange(onProgress: (Float) -> Unit): FocusRange? = exclusive { s ->
        val lens = s.lens
        if (!lens.manualFocus) return@exclusive null
        val exposure = freezeExposure(s)
        val steps = 21
        val sharpness = Array(steps) { FloatArray(NativeStacker.TILES) }
        val positions = FocusRange(lens.closest, 0f).positions(steps)
        for (i in 0 until steps) {
            val settled = moveLens(s, positions[i], exposure, first = i == 0)
            val since = settled?.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L
            val view = withTimeoutOrNull(600) { frame.first { it != null && it.timestamp >= since } }
            view?.tiles?.copyInto(sharpness[i])
            onProgress((i + 1f) / steps)
        }
        rangeFrom(sharpness, positions)
    }

    /** Moves the lens and waits until it has arrived. Returns the first settled result. */
    private suspend fun moveLens(s: Session, position: Float, exposure: Exposure?, first: Boolean): TotalCaptureResult? {
        val tag = repeat(s, build(s, CameraDevice.TEMPLATE_PREVIEW, exposure, position, lock = true))
        val tolerance = max(0.04f, s.lens.closest * 0.01f)
        var steady = 0
        return withTimeoutOrNull(if (first) 1600L else 900L) {
            results.first { r ->
                val here = r.get(CaptureResult.LENS_FOCUS_DISTANCE)
                val still = r.get(CaptureResult.LENS_STATE) != M.LENS_STATE_MOVING
                val arrived = r.request.tag == tag && still && (here == null || abs(here - position) <= tolerance)
                steady = if (arrived) steady + 1 else 0
                steady >= 2
            }
        }
    }

    // ------------------------------------------------------------------ taking pictures

    private fun freezeExposure(s: Session): Exposure? {
        if (!s.lens.manualExposure) return null
        val pro = settings.value
        if (pro.manualExposure) return Exposure(pro.iso!!, pro.shutterNs!!, null)
        val r = lastResult ?: return null
        return Exposure(
            r.get(CaptureResult.SENSOR_SENSITIVITY) ?: return null,
            r.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return null,
            r.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST),
        )
    }

    /**
     * Takes one full-size photo at each lens position with exposure and white balance held constant.
     * [target] names the file for each frame.
     */
    suspend fun bracket(
        positions: List<Float>,
        settleMs: Long,
        jpegRotation: Int,
        target: (Int) -> File,
        onFrame: (Int) -> Unit,
    ): Unit = exclusive { s ->
        val exposure = freezeExposure(s)
        val writes = ArrayList<Job>()
        withContext(dispatcher) {
            positions.forEachIndexed { i, position ->
                moveLens(s, position, exposure, first = i == 0)
                delay(if (i == 0) settleMs + 250 else settleMs)
                val bytes = photograph(s, position, exposure, jpegRotation)
                writes += launch(Dispatchers.IO) { target(i).writeBytes(bytes) }
                onFrame(i)
            }
        }
        writes.forEach { it.join() }
    }

    private suspend fun photograph(s: Session, position: Float, exposure: Exposure?, jpegRotation: Int): ByteArray {
        val photo = CompletableDeferred<ByteArray>()
        pendingPhoto = photo
        val request = build(s, CameraDevice.TEMPLATE_STILL_CAPTURE, exposure, position, lock = true).apply {
            set(CaptureRequest.JPEG_ORIENTATION, jpegRotation)
        }
        s.capture.capture(request.build(), object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureFailed(c: CameraCaptureSession, r: CaptureRequest, failure: CaptureFailure) {
                photo.completeExceptionally(IllegalStateException("The camera dropped a frame"))
            }
        }, handler)
        val limit = 12_000L + 2 * (exposure?.shutterNs ?: 0L) / 1_000_000L
        return withTimeoutOrNull(limit) { photo.await() }
            ?: throw IllegalStateException("The camera took too long to deliver a photo. Try again.")
    }

    /** Runs work that needs the camera to itself, then restores live view. */
    private suspend fun <T> exclusive(block: suspend (Session) -> T): T = withContext(dispatcher) {
        val s = checkNotNull(session) { "The camera is not ready yet" }
        check(!busy) { "The camera is busy" }
        busy = true
        try {
            block(s)
        } finally {
            busy = false
            pendingPhoto = null
            showPreview()
        }
    }

    companion object {
        private const val TAG = "CameraController"
        private const val PREVIEW_LIMIT_NS = 125_000_000L

        /**
         * Works out the in-focus span from a sweep. Each viewfinder tile that has a clear sharpness peak
         * votes for the lens position of that peak; the outermost votes, plus a small margin, set the range.
         */
        fun rangeFrom(sharpness: Array<FloatArray>, positions: List<Float>): FocusRange? {
            val tiles = sharpness.firstOrNull()?.size ?: return null
            val strongest = FloatArray(tiles) { t -> sharpness.maxOf { it[t] } }
            val limit = strongest.sorted()[tiles * 9 / 10] * 0.02f
            val votes = (0 until tiles).mapNotNull { t ->
                val mean = sharpness.sumOf { it[t].toDouble() } / sharpness.size
                if (strongest[t] <= limit || strongest[t] < 1.6 * mean) null
                else sharpness.indices.maxBy { sharpness[it][t] }
            }.sorted()
            if (votes.size < 3) return null
            val trim = votes.size / 25
            val near = (votes[trim] - 1).coerceAtLeast(0)
            val far = (votes[votes.size - 1 - trim] + 1).coerceAtMost(positions.size - 1)
            return FocusRange(positions[near], positions[far])
        }
    }
}

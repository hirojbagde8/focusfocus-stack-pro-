package io.github.hirojbagde8.focusstackpro.camera

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.graphics.YuvImage
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata as M
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import androidx.exifinterface.media.ExifInterface
import io.github.hirojbagde8.focusstackpro.stack.NativeStacker
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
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
import kotlinx.coroutines.sync.Semaphore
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
    /** Absolute zoom of the open camera. */
    val zoom: Float = 1f,
    /** Keeps fine texture by filtering noise lightly; stacking lowers the noise instead. */
    val natural: Boolean = true,
) {
    val manualExposure: Boolean get() = iso != null && shutterNs != null
}

/** What the camera is doing right now. */
data class Readout(
    val iso: Int? = null,
    val shutterNs: Long? = null,
    val focus: Float? = null,
) {
    /** Too dark for a sharp, clean handheld frame. */
    val dim: Boolean get() = (iso ?: 0) >= 1000 || (shutterNs ?: 0L) > 26_000_000L
}

data class PeakingOptions(val enabled: Boolean = true, val threshold: Int = 60, val argb: Int = 0xFF5CFFB0.toInt(), val zebra: Boolean = false)

enum class Shooting { Handheld, Tripod }

/** How to set up the camera. A change of any of these restarts it. */
data class Setup(val lens: Lens, val shooting: Shooting, val pixels: Long, val fast: Boolean = true)

/** The phone accepted a burst but did not deliver it. */
class BurstRefused : IllegalStateException("The camera did not deliver the burst")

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
    private val photoThread = HandlerThread("photos").apply { start() }
    private val photoHandler = Handler(photoThread.looper)
    private val memoryMb = context.getSystemService(ActivityManager::class.java).largeMemoryClass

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
        val photoSize: Size,
        val photoFormat: Int,
    )

    private val mutex = Mutex()
    private var connection: Job? = null
    private var session: Session? = null
    private var lastResult: TotalCaptureResult? = null
    /** Receives full-size frames on the photo thread. The receiver must be done with the image when it returns. */
    @Volatile private var onPhoto: ((Image) -> Unit)? = null
    private var photoWaiting: CompletableDeferred<ByteArray>? = null
    private val photoLock = Any()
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

    fun connect(texture: SurfaceTexture, setup: Setup) {
        connection?.cancel()
        connection = scope.launch {
            mutex.withLock {
                closeSession()
                _error.value = null
                try {
                    openSession(texture, setup)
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
        photoWaiting?.cancel()
        photoWaiting = null
        onPhoto = null
        session?.let {
            runCatching { it.capture.close() }
            runCatching { it.device.close() }
            // Closing a reader frees the memory behind its images, so let whoever is reading one finish.
            synchronized(photoLock) { it.photo.close() }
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

    private suspend fun openSession(texture: SurfaceTexture, setup: Setup) {
        val lens = setup.lens
        val burst = if (setup.shooting == Shooting.Handheld && lens.fastBurst && setup.fast) lens.burstSize(setup.pixels) else null
        val photo = lens.photoSize(setup.pixels)
        // Fastest arrangement first, then ones that every phone supports.
        val attempts = buildList {
            if (burst != null) {
                add(Triple(ImageFormat.YUV_420_888, burst, lens.analysisSize(burst, small = false)))
                add(Triple(ImageFormat.YUV_420_888, burst, lens.analysisSize(burst, small = true)))
            }
            add(Triple(ImageFormat.JPEG, photo, lens.analysisSize(photo, small = false)))
            add(Triple(ImageFormat.JPEG, photo, lens.analysisSize(photo, small = true)))
        }.distinct()
        val device = openDevice(lens.id)
        var failure: Exception? = null
        for ((format, size, analysisSize) in attempts) {
            val previewSize = lens.previewSize(size)
            texture.setDefaultBufferSize(previewSize.width, previewSize.height)
            val preview = Surface(texture)
            val analysis = ImageReader.newInstance(analysisSize.width, analysisSize.height, ImageFormat.YUV_420_888, 3)
            val photos = ImageReader.newInstance(size.width, size.height, format, if (format == ImageFormat.JPEG) 3 else 4)
            analysis.setOnImageAvailableListener({ analyse(it, lens) }, analysisHandler)
            photos.setOnImageAvailableListener({ receive(it) }, photoHandler)
            try {
                val capture = suspendCancellableCoroutine { waiting ->
                    @Suppress("DEPRECATION")
                    device.createCaptureSession(
                        listOf(preview, analysis.surface, photos.surface),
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
                session = Session(lens, device, capture, preview, analysis, photos, size, format)
                Log.i(TAG, "Open ${lens.key}: ${if (format == ImageFormat.JPEG) "JPEG" else "YUV"} $size, analysis $analysisSize")
                return
            } catch (e: Exception) {
                synchronized(analysisLock) { analysis.close() }
                photos.close()
                preview.release()
                if (e is CancellationException) {
                    device.close()
                    throw e
                }
                Log.w(TAG, "Arrangement $format $size with $analysisSize was refused", e)
                failure = e
            }
        }
        device.close()
        throw failure ?: IllegalStateException("No usable arrangement")
    }

    private fun receive(reader: ImageReader) = synchronized(photoLock) {
        try {
            reader.acquireNextImage()?.use { image -> onPhoto?.invoke(image) }
        } catch (e: IllegalStateException) {
            Log.w(TAG, "A photo arrived after the camera closed", e)
        }
        Unit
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
        photo: Boolean = false,
    ): CaptureRequest.Builder {
        val pro = settings.value
        val lens = s.lens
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
                if (!photo && shutter > PREVIEW_LIMIT_NS) {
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

            if (Build.VERSION.SDK_INT >= 30) {
                set(CaptureRequest.CONTROL_ZOOM_RATIO, pro.zoom.coerceIn(lens.zoomRange.lower, lens.zoomRange.upper))
            } else if (pro.zoom > 1f) {
                set(CaptureRequest.SCALER_CROP_REGION, crop(lens, pro.zoom))
            }

            if (photo) {
                addTarget(s.photo.surface)
                set(CaptureRequest.JPEG_QUALITY, 98.toByte())
                // Zero-shutter-lag would return a frame from before the lens moved.
                set(CaptureRequest.CONTROL_ENABLE_ZSL, false)
                // Heavy filtering turns fine texture into watercolour, and stacking averages noise anyway.
                val noise = if (pro.natural) NATURAL_NOISE else PHONE_NOISE
                noise.firstOrNull { it in lens.noiseModes }?.let { set(CaptureRequest.NOISE_REDUCTION_MODE, it) }
                val edge = if (pro.natural) NATURAL_EDGE else PHONE_EDGE
                edge.firstOrNull { it in lens.edgeModes }?.let { set(CaptureRequest.EDGE_MODE, it) }
            } else {
                addTarget(s.analysis.surface)
            }
            if (!photo || template == CameraDevice.TEMPLATE_PREVIEW) addTarget(s.preview)
        }
    }

    private fun crop(lens: Lens, zoom: Float): Rect {
        val a = lens.activeArray
        val w = (a.width() / zoom).toInt()
        val h = (a.height() / zoom).toInt()
        val x = (a.width() - w) / 2
        val y = (a.height() - h) / 2
        return Rect(x, y, x + w, y + h)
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
    /** While set, no viewfinder frame is skipped and each one is handed over. */
    @Volatile private var onAnalysis: ((ViewfinderFrame) -> Unit)? = null

    private fun analyse(reader: ImageReader, lens: Lens) = synchronized(analysisLock) {
        val everyFrame = onAnalysis
        val image = try {
            if (everyFrame != null) reader.acquireNextImage() else reader.acquireLatestImage()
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
            val overlay = if (!options.enabled && !options.zebra) null else {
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
                if (options.enabled) options.threshold else Int.MAX_VALUE, abgr, options.zebra, overlay, histogram, tiles,
            )
            if (session?.analysis === reader) {
                val analysed = ViewfinderFrame(overlay, histogram, tiles, image.timestamp)
                _frame.value = analysed
                everyFrame?.invoke(analysed)
            }
        }
    }

    // ------------------------------------------------------------------ focusing

    /** Upright view coordinates (0..1) to sensor coordinates (0..1). */
    private fun toSensor(lens: Lens, x: Float, y: Float): Pair<Float, Float> {
        val vx = if (lens.front) 1 - x else x
        return when (lens.sensorRotation) {
            90 -> y to 1 - vx
            180 -> 1 - vx to 1 - y
            270 -> 1 - y to vx
            else -> vx to y
        }
    }

    /** Autofocuses on a point given in upright view coordinates (0..1) and returns the distance found. */
    suspend fun focusAt(x: Float, y: Float): Float? = exclusive { s ->
        val lens = s.lens
        if (M.CONTROL_AF_MODE_AUTO !in lens.focusModes) return@exclusive null
        val (sx, sy) = toSensor(lens, x, y)
        // From Android 11 on, areas are given within the zoomed picture; before that, within the whole sensor.
        val a = if (Build.VERSION.SDK_INT >= 30) Rect(0, 0, lens.activeArray.width(), lens.activeArray.height())
        else crop(lens, max(1f, settings.value.zoom))
        val half = (min(a.width(), a.height()) * 0.05f).toInt()
        val cx = a.left + (sx * a.width()).toInt().coerceIn(half, a.width() - half - 1)
        val cy = a.top + (sy * a.height()).toInt().coerceIn(half, a.height() - half - 1)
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

    /**
     * Sweeps the lens and returns the span that keeps the subject sharp from front to back. The subject
     * is whatever lies at ([x], [y]) in the viewfinder.
     */
    suspend fun findRange(x: Float, y: Float, onProgress: (Float) -> Unit): FocusRange? = exclusive { s ->
        val lens = s.lens
        if (!lens.manualFocus) return@exclusive null
        val exposure = manualExposure(s)
        val steps = 21
        val positions = FocusRange(lens.closest, 0f).positions(steps)
        val (sx, sy) = toSensor(lens, x, y)
        sweep(s, positions, exposure, onProgress)?.let { return@exclusive rangeFrom(it, positions, sx, sy) }

        // The quick way did not work on this phone: go one position at a time.
        val sharpness = Array(steps) { FloatArray(NativeStacker.TILES) }
        for (i in 0 until steps) {
            val settled = moveLens(s, positions[i], exposure, first = i == 0)
            val since = settled?.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L
            val view = withTimeoutOrNull(600) { frame.first { it != null && it.timestamp >= since } }
            view?.tiles?.copyInto(sharpness[i])
            onProgress((i + 1f) / steps)
        }
        rangeFrom(sharpness, positions, sx, sy)
    }

    /** Steps the lens through [positions] at full frame rate and measures sharpness at each, or null if frames went missing. */
    private suspend fun sweep(
        s: Session, positions: List<Float>, exposure: Exposure?, onProgress: (Float) -> Unit,
    ): Array<FloatArray>? {
        val travel = if (s.lens.exactFrames) 2 else 4
        val order = ConcurrentHashMap<Long, Int>()
        val measured = ConcurrentHashMap<Long, FloatArray>()
        moveLens(s, positions[0], exposure, first = true)
        onAnalysis = { measured[it.timestamp] = it.tiles }
        try {
            val callback = object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureStarted(c: CameraCaptureSession, r: CaptureRequest, timestamp: Long, number: Long) {
                    (r.tag as? Shot)?.let {
                        order[timestamp] = it.index
                        onProgress((it.index + 1f) / positions.size)
                    }
                }
            }
            for (chunk in positions.withIndex().chunked(7)) {
                s.capture.captureBurst(chunk.flatMap { (i, position) ->
                    val request = build(s, CameraDevice.TEMPLATE_PREVIEW, exposure, position, lock = true)
                    val moving = request.build()
                    request.setTag(Shot(i))
                    List(travel - 1) { moving } + request.build()
                }, callback, handler)
            }
            repeat(s, build(s, CameraDevice.TEMPLATE_PREVIEW, exposure, positions.last(), lock = true))
            withTimeoutOrNull(1500L + 90L * travel * positions.size) {
                while (order.size < positions.size || order.keys.count { measured.containsKey(it) } < positions.size) delay(20)
            }
        } finally {
            onAnalysis = null
        }
        val found = arrayOfNulls<FloatArray>(positions.size)
        for ((time, index) in order) measured[time]?.let { found[index] = it }
        val have = found.count { it != null }
        Log.i(TAG, "Sweep measured $have of ${positions.size} positions")
        if (have < positions.size * 0.8f) return null
        // A gap borrows from its nearest neighbour.
        return Array(positions.size) { i ->
            found[i] ?: found.indices.filter { found[it] != null }.minBy { abs(it - i) }.let { found[it]!! }
        }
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

    private fun manualExposure(s: Session): Exposure? {
        val pro = settings.value
        return if (pro.manualExposure && s.lens.manualExposure) Exposure(pro.iso!!, pro.shutterNs!!, null) else null
    }

    private fun brightness(): Float? = frame.value?.histogram?.let { h ->
        val total = h.sum()
        if (total == 0) null else h.indices.sumOf { (it * 4 + 2) * h[it].toLong() }.toFloat() / total
    }

    /**
     * On a tripod, light can be gathered with time instead of amplification: lowest ISO, longer shutter.
     * Phones add hidden brightening in automatic exposure, so the result is checked against live view
     * and corrected until it looks equally bright.
     */
    private suspend fun cleanExposure(s: Session): Exposure? {
        val lens = s.lens
        if (!lens.manualExposure) return null
        val auto = lastResult ?: return null
        val iso = auto.get(CaptureResult.SENSOR_SENSITIVITY) ?: return null
        val shutter = auto.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return null
        val goal = brightness() ?: return null
        val lowest = max(lens.isoRange!!.lower, 50)
        if (iso <= lowest * 1.5f) return null
        val longest = min(lens.shutterRange!!.upper, 1_000_000_000L)
        var light = iso.toDouble() * (auto.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) ?: 100) / 100 * shutter
        var chosen: Exposure? = null
        for (attempt in 0 until 4) {
            val time = (light / lowest).toLong().coerceIn(shutter, longest)
            val gain = (light / time).toInt().coerceIn(lowest, lens.isoRange.upper)
            chosen = Exposure(gain, time, null)
            val tag = repeat(s, build(s, CameraDevice.TEMPLATE_PREVIEW, chosen, lock = true))
            val patience = 1500L + 8 * time / 1_000_000L
            var seen = 0
            val settled = withTimeoutOrNull(patience) { results.first { it.request.tag == tag && ++seen >= 2 } } ?: break
            val since = settled.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L
            withTimeoutOrNull(patience) { frame.first { it != null && it.timestamp >= since } } ?: break
            val now = brightness() ?: break
            val error = (goal / max(now, 1f)).toDouble()
            if (error in 0.93..1.08) break
            light *= Math.pow(error, 2.0).coerceIn(0.35, 3.0)
        }
        return chosen
    }

    /**
     * Takes one full-size photo at each lens position, with exposure and white balance held constant.
     * [target] names the file for each frame. Returns how many were saved.
     */
    suspend fun bracket(
        positions: List<Float>,
        shooting: Shooting,
        settleMs: Long,
        jpegRotation: Int,
        target: (Int) -> File,
        onFrame: (Int) -> Unit,
    ): Int = exclusive { s ->
        if (shooting == Shooting.Handheld) burst(s, positions, jpegRotation, target, onFrame)
        else steady(s, positions, settleMs, jpegRotation, target, onFrame)
    }

    /** One careful photo at a time: move the lens, let it and the phone come to rest, then expose. */
    private suspend fun steady(
        s: Session, positions: List<Float>, settleMs: Long, jpegRotation: Int, target: (Int) -> File, onFrame: (Int) -> Unit,
    ): Int = withContext(dispatcher) {
        val exposure = manualExposure(s) ?: cleanExposure(s)
        val writes = ArrayList<Job>()
        positions.forEachIndexed { i, position ->
            moveLens(s, position, exposure, first = i == 0)
            delay(if (i == 0) settleMs + 250 else settleMs)
            val bytes = photograph(s, position, exposure, jpegRotation)
            writes += launch(Dispatchers.IO) { target(i).writeBytes(bytes) }
            onFrame(i + 1)
        }
        writes.forEach { it.join() }
        positions.size
    }

    private suspend fun photograph(s: Session, position: Float, exposure: Exposure?, jpegRotation: Int): ByteArray {
        val arrived = CompletableDeferred<ByteArray>()
        photoWaiting = arrived
        onPhoto = { image -> arrived.complete(if (image.format == ImageFormat.JPEG) jpegBytes(image) else encode(image, jpegRotation)) }
        val request = build(s, CameraDevice.TEMPLATE_STILL_CAPTURE, exposure, position, lock = true, photo = true).apply {
            set(CaptureRequest.JPEG_ORIENTATION, jpegRotation)
        }
        s.capture.capture(request.build(), object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureFailed(c: CameraCaptureSession, r: CaptureRequest, failure: CaptureFailure) {
                arrived.completeExceptionally(IllegalStateException("The camera dropped a frame"))
            }
        }, handler)
        val limit = 12_000L + 2 * (exposure?.shutterNs ?: 0L) / 1_000_000L
        return withTimeoutOrNull(limit) { arrived.await() }
            ?: throw IllegalStateException("The camera took too long to deliver a photo. Try again.")
    }

    /**
     * Streams full-size frames while the lens steps through its positions, so a whole bracket takes a
     * second or two and hand movement stays small.
     */
    private suspend fun burst(
        s: Session, positions: List<Float>, jpegRotation: Int, target: (Int) -> File, onFrame: (Int) -> Unit,
    ): Int = withContext(dispatcher) {
        val exposure = manualExposure(s)
        moveLens(s, positions[0], exposure, first = true)
        delay(120)

        val yuv = s.photoFormat != ImageFormat.JPEG
        val frameMb = max(1, s.photoSize.width * s.photoSize.height / 700_000)
        val slots = if (yuv) (memoryMb * 4 / 10 / frameMb).coerceIn(2, 8) else 6
        val room = Semaphore(slots)
        val buffers = ArrayBlockingQueue<ByteArray>(slots)
        val order = ConcurrentHashMap<Long, Int>()     // sensor timestamp -> position
        val unnamed = AtomicInteger(0)
        val saved = AtomicInteger(0)
        val pending = AtomicInteger(positions.size)
        val finished = CompletableDeferred<Unit>()
        val owner = this
        fun done(success: Boolean) {
            room.release()
            if (success) onFrame(saved.incrementAndGet())
            if (pending.decrementAndGet() == 0) finished.complete(Unit)
        }

        onPhoto = { image ->
            val arrival = unnamed.getAndIncrement()
            val index = order.remove(image.timestamp) ?: arrival
            // Copy out at once: the camera needs its buffer back to keep up the pace.
            val bytes = if (yuv) copy(image, buffers.poll()) else jpegBytes(image)
            val width = image.width
            val height = image.height
            owner.launch(Dispatchers.Default) {
                val ok = runCatching {
                    val file = target(index)
                    if (yuv) {
                        file.outputStream().buffered(1 shl 16).use {
                            YuvImage(bytes, ImageFormat.NV21, width, height, null).compressToJpeg(Rect(0, 0, width, height), 97, it)
                        }
                        buffers.offer(bytes)
                        turn(file, jpegRotation)
                    } else {
                        file.writeBytes(bytes)
                    }
                }.onFailure { Log.w(TAG, "Frame $index was not saved", it) }.isSuccess
                done(ok)
            }
        }
        val callback = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureStarted(c: CameraCaptureSession, r: CaptureRequest, timestamp: Long, number: Long) {
                (r.tag as? Shot)?.let { order[timestamp] = it.index }
            }

            override fun onCaptureFailed(c: CameraCaptureSession, r: CaptureRequest, failure: CaptureFailure) {
                if (r.tag is Shot) done(false)
            }
        }
        // Frames given to the lens to arrive before the one that counts.
        val travel = if (s.lens.exactFrames) 1 else 3
        val template = if (yuv) CameraDevice.TEMPLATE_PREVIEW else CameraDevice.TEMPLATE_STILL_CAPTURE
        for (chunk in positions.withIndex().chunked(min(3, slots))) {
            for (slot in chunk) room.acquire()
            val requests = chunk.flatMap { (i, position) ->
                val moving = build(s, CameraDevice.TEMPLATE_PREVIEW, exposure, position, lock = true).build()
                val shot = build(s, template, exposure, position, lock = true, photo = true).apply {
                    set(CaptureRequest.JPEG_ORIENTATION, jpegRotation)
                    setTag(Shot(i))
                }.build()
                List(travel) { moving } + shot
            }
            s.capture.captureBurst(requests, callback, handler)
            // Live view waits at the last position, so the lens never swings back between groups.
            repeat(s, build(s, CameraDevice.TEMPLATE_PREVIEW, exposure, chunk.last().value, lock = true))
        }
        val limit = 8_000L + 400L * positions.size + 4 * (exposure?.shutterNs ?: 0L) / 1_000_000L
        withTimeoutOrNull(limit) { finished.await() }
        onPhoto = null
        val count = saved.get()
        Log.i(TAG, "Burst saved $count of ${positions.size} ${if (yuv) "YUV" else "JPEG"} frames")
        if (count < max(2, positions.size / 3)) throw BurstRefused()
        count
    }

    private class Shot(val index: Int)

    private fun jpegBytes(image: Image): ByteArray {
        val buffer = image.planes[0].buffer
        return ByteArray(buffer.remaining()).also(buffer::get)
    }

    private fun copy(image: Image, reuse: ByteArray?): ByteArray {
        val w = image.width
        val h = image.height
        val size = w * h + 2 * (w / 2) * (h / 2)
        val out = reuse?.takeIf { it.size == size } ?: ByteArray(size)
        val (y, u, v) = image.planes
        check(NativeStacker.toNv21(y.buffer, y.rowStride, u.buffer, v.buffer, u.rowStride, u.pixelStride, w, h, out)) {
            "Unexpected frame layout"
        }
        return out
    }

    private fun encode(image: Image, jpegRotation: Int): ByteArray {
        val out = ByteArrayOutputStream(image.width * image.height / 3)
        YuvImage(copy(image, null), ImageFormat.NV21, image.width, image.height, null)
            .compressToJpeg(Rect(0, 0, image.width, image.height), 97, out)
        return withOrientation(out.toByteArray(), jpegRotation)
    }

    private fun orientation(rotation: Int) = when (rotation) {
        90 -> ExifInterface.ORIENTATION_ROTATE_90
        180 -> ExifInterface.ORIENTATION_ROTATE_180
        270 -> ExifInterface.ORIENTATION_ROTATE_270
        else -> ExifInterface.ORIENTATION_NORMAL
    }

    /** Notes which way up the picture goes; the pixels stay as the sensor delivered them. */
    private fun turn(file: File, rotation: Int) {
        if (rotation == 0) return
        ExifInterface(file).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, orientation(rotation).toString())
            saveAttributes()
        }
    }

    /** Puts a minimal EXIF block with the orientation right after the JPEG start marker. */
    private fun withOrientation(jpeg: ByteArray, rotation: Int): ByteArray {
        if (rotation == 0) return jpeg
        val head = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE1.toByte(), 0, 34,
            'E'.code.toByte(), 'x'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte(), 0, 0,
            'M'.code.toByte(), 'M'.code.toByte(), 0, 42, 0, 0, 0, 8,
            0, 1, 1, 0x12, 0, 3, 0, 0, 0, 1, 0, orientation(rotation).toByte(), 0, 0, 0, 0, 0, 0,
        )
        return head + jpeg.copyOfRange(2, jpeg.size)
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
            photoWaiting = null
            onPhoto = null
            showPreview()
        }
    }

    companion object {
        private const val TAG = "CameraController"
        private const val PREVIEW_LIMIT_NS = 125_000_000L

        private val NATURAL_NOISE = listOf(M.NOISE_REDUCTION_MODE_MINIMAL, M.NOISE_REDUCTION_MODE_FAST, M.NOISE_REDUCTION_MODE_OFF)
        private val PHONE_NOISE = listOf(M.NOISE_REDUCTION_MODE_HIGH_QUALITY, M.NOISE_REDUCTION_MODE_FAST)
        private val NATURAL_EDGE = listOf(M.EDGE_MODE_OFF, M.EDGE_MODE_FAST)
        private val PHONE_EDGE = listOf(M.EDGE_MODE_HIGH_QUALITY, M.EDGE_MODE_FAST)

        /**
         * Works out the span of the subject from a sweep. Each viewfinder tile with a clear sharpness peak
         * votes for the lens position of that peak. Starting from the votes around ([x], [y]), given in
         * sensor coordinates, the span grows for as long as neighbouring positions have votes too. A
         * background behind a gap in depth is left out.
         */
        fun rangeFrom(sharpness: Array<FloatArray>, positions: List<Float>, x: Float = 0.5f, y: Float = 0.5f): FocusRange? {
            val tiles = sharpness.firstOrNull()?.size ?: return null
            val strongest = FloatArray(tiles) { t -> sharpness.maxOf { it[t] } }
            val limit = strongest.sorted()[tiles * 9 / 10] * 0.02f
            val votes = IntArray(tiles) { t ->
                val mean = sharpness.sumOf { it[t].toDouble() } / sharpness.size
                if (strongest[t] <= limit || strongest[t] < 1.6 * mean) -1 else sharpness.indices.maxBy { sharpness[it][t] }
            }
            if (votes.count { it >= 0 } < 3) return null
            val columns = NativeStacker.TILES_X
            fun distance(t: Int): Float {
                val dx = (t % columns + 0.5f) / columns - x
                val dy = ((t / columns) + 0.5f) / (tiles / columns) - y
                return dx * dx + dy * dy
            }
            val near = votes.indices.filter { votes[it] >= 0 }.sortedBy(::distance).take(5).map { votes[it] }.sorted()
            val start = near[near.size / 2]
            val count = IntArray(positions.size).also { c -> votes.forEach { if (it >= 0) c[it]++ } }
            // One stray tile is not a surface once many tiles have voted.
            val enough = if (votes.count { it >= 0 } > 40) 2 else 1
            fun grow(step: Int): Int {
                var edge = start
                var at = start
                while (true) {
                    at += step
                    if (at !in positions.indices || abs(at - edge) > 2) return edge
                    if (count[at] >= enough) edge = at
                }
            }
            return FocusRange(positions[(grow(-1) - 1).coerceAtLeast(0)], positions[(grow(1) + 1).coerceAtMost(positions.size - 1)])
        }
    }
}

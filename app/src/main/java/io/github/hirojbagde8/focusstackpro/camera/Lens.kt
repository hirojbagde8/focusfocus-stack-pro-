package io.github.hirojbagde8.focusstackpro.camera

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics as C
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata as M
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.StreamConfigurationMap
import android.os.Build
import android.util.Range
import android.util.Size
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * One lens the person can choose. Several lenses can live behind the same camera [id]: the phone then
 * switches between them by zoom, and [zoom] is the ratio at which this one takes over.
 */
data class Lens(
    val id: String,
    val label: String,
    val front: Boolean,
    val zoom: Float,
    val zoomRange: Range<Float>,
    /** Focal length as it would be on a full-frame camera. */
    val equivalent: Int,
    val sensorRotation: Int,
    val activeArray: Rect,
    /** Closest focus in dioptres (1 / metres). Zero means the lens cannot move. */
    val closest: Float,
    /** True when the reported focus distances mean real centimetres. */
    val calibrated: Boolean,
    val focalLength: Float,
    val aperture: Float,
    val sensorWidthMm: Float,
    val isoRange: Range<Int>?,
    val shutterRange: Range<Long>?,
    val evRange: Range<Int>,
    val evStep: Float,
    val manualExposure: Boolean,
    val manualWhiteBalance: Boolean,
    val whiteBalanceModes: Set<Int>,
    val focusModes: Set<Int>,
    val maxFocusAreas: Int,
    val maxMeteringAreas: Int,
    val torch: Boolean,
    val stabilised: Boolean,
    val noiseModes: Set<Int>,
    val edgeModes: Set<Int>,
    /** Full-size frames can be streamed quickly, with the lens moving between them. */
    val fastBurst: Boolean,
    /** Every frame gets exactly the settings asked for, without delay. */
    val exactFrames: Boolean,
    /** Full-view photo sizes this phone can stack, smallest first. */
    val photoSizes: List<Size>,
    val burstSizes: List<Size>,
    val previewSizes: List<Size>,
    val analysisSizes: List<Size>,
    val colourTransforms: Pair<ColorSpaceTransform, ColorSpaceTransform?>?,
) {
    val key: String get() = "$id@$zoom"
    val manualFocus: Boolean get() = closest > 0f && M.CONTROL_AF_MODE_OFF in focusModes
    val pixelPitchMm: Float get() = sensorWidthMm / photoSize(0).width

    /** The size nearest to [pixels]; zero picks the usual one, where the sensor is cleanest. */
    fun photoSize(pixels: Long): Size =
        if (pixels > 0) photoSizes.minBy { abs(it.pixels() - pixels) }
        else photoSizes.lastOrNull { it.pixels() <= USUAL_PIXELS } ?: photoSizes.first()

    fun burstSize(pixels: Long): Size? {
        val photo = photoSize(pixels)
        return burstSizes.filter { abs(it.aspect() - photo.aspect()) < 0.03f && it.pixels() <= photo.pixels() * 1.05 }
            .maxByOrNull { it.pixels() }?.takeIf { it.pixels() > photo.pixels() * 0.6 }
    }

    fun previewSize(photo: Size): Size = bestMatch(previewSizes, photo)
    fun analysisSize(photo: Size, small: Boolean): Size =
        bestMatch(analysisSizes.filter { !small || it.width <= 640 && it.height <= 480 }.ifEmpty { analysisSizes }, photo)

    private fun bestMatch(sizes: List<Size>, photo: Size): Size =
        sizes.filter { abs(it.aspect() - photo.aspect()) < 0.03f }.maxByOrNull { it.pixels() }
            ?: sizes.minBy { abs(it.aspect() - photo.aspect()) }

    companion object {
        /** About 12 megapixels: high-resolution sensors group their pixels here, which gives the least noise. */
        private const val USUAL_PIXELS = 17_000_000L

        fun Size.pixels() = width.toLong() * height
        fun Size.aspect() = width.toFloat() / height

        private fun ids(manager: CameraManager): List<String> {
            val listed = manager.cameraIdList.toList()
            // Some phones leave extra lenses out of the official list but still describe them.
            val extra = (0..9).map { "$it" }.filter { it !in listed && runCatching { manager.getCameraCharacteristics(it) }.isSuccess }
            return listed + extra
        }

        fun all(manager: CameraManager, maxPixels: Long): List<Lens> {
            val cameras = ids(manager).mapNotNull { id ->
                runCatching { read(manager, id, manager.getCameraCharacteristics(id), maxPixels) }.getOrNull()
            }
            val main = cameras.firstOrNull { !it.front && it.manualFocus } ?: cameras.firstOrNull { !it.front }
            val found = ArrayList<Lens>()
            for (camera in cameras.sortedBy { it.id.toIntOrNull() ?: 99 }) {
                // Skip a second entry for the same glass; a separate camera beats a zoom step on a shared one.
                if (found.any { it.front == camera.front && it.id == camera.id }) continue
                if (!camera.front && found.any { !it.front && abs(it.equivalent - camera.equivalent) <= 2 }) continue
                if (camera.front && found.any { it.front }) continue
                found += camera
            }
            for (camera in cameras.filter { !it.front }) {
                for (hidden in behind(manager, camera, maxPixels)) {
                    if (found.none { !it.front && abs(it.equivalent - hidden.equivalent) <= maxOf(2, hidden.equivalent / 12) }) found += hidden
                }
            }
            // A tighter crop of the main lens frames small subjects from a comfortable distance.
            if (main != null && main.zoomRange.upper >= 2f && found.none { !it.front && it.equivalent in main.equivalent * 3 / 2..main.equivalent * 3 }) {
                found += main.copy(zoom = 2f, equivalent = main.equivalent * 2, sensorWidthMm = main.sensorWidthMm / 2)
            }
            val base = main?.equivalent?.takeIf { it > 0 } ?: 26
            return found.sortedWith(compareBy<Lens>({ it.front }, { it.equivalent })).map { lens ->
                lens.copy(label = if (lens.front) "Front" else ratio(lens.equivalent.toFloat() / base))
            }
        }

        fun ratio(value: Float): String =
            (if (abs(value - value.roundToInt()) < 0.06f) "${value.roundToInt()}" else String.format(Locale.US, "%.1f", value)) + "×"

        /** Lenses that share one camera id and take over as the zoom changes. */
        private fun behind(manager: CameraManager, camera: Lens, maxPixels: Long): List<Lens> {
            if (Build.VERSION.SDK_INT < 30) return emptyList()
            val physical = runCatching { manager.getCameraCharacteristics(camera.id).physicalCameraIds }.getOrNull().orEmpty()
            return physical.mapNotNull { id ->
                val part = runCatching { read(manager, id, manager.getCameraCharacteristics(id), maxPixels, partial = true) }.getOrNull()
                    ?: return@mapNotNull null
                val zoom = part.equivalent.toFloat() / camera.equivalent
                if (zoom < camera.zoomRange.lower * 0.98f || zoom > camera.zoomRange.upper || abs(zoom - 1) < 0.08f) return@mapNotNull null
                camera.copy(
                    zoom = zoom.coerceIn(camera.zoomRange.lower, camera.zoomRange.upper), equivalent = part.equivalent,
                    closest = part.closest, calibrated = part.calibrated, focalLength = part.focalLength,
                    aperture = part.aperture, sensorWidthMm = part.sensorWidthMm,
                )
            }
        }

        private fun read(manager: CameraManager, id: String, c: C, maxPixels: Long, partial: Boolean = false): Lens? {
            val capabilities = c.get(C.REQUEST_AVAILABLE_CAPABILITIES)?.toSet().orEmpty()
            if (!partial && M.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE !in capabilities) return null
            val map = c.get(C.SCALER_STREAM_CONFIGURATION_MAP)
            val active = c.get(C.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return null
            if (map == null && !partial) return null

            val physicalSize = c.get(C.SENSOR_INFO_PHYSICAL_SIZE)
            val focal = c.get(C.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 4.5f
            val equivalent = physicalSize?.let { (focal * 43.27f / hypot(it.width, it.height)).roundToInt() } ?: 26
            val calibration = c.get(C.LENS_INFO_FOCUS_DISTANCE_CALIBRATION)
            val iso = c.get(C.SENSOR_INFO_SENSITIVITY_RANGE)
            val shutter = c.get(C.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            val aeModes = c.get(C.CONTROL_AE_AVAILABLE_MODES)?.toSet().orEmpty()
            val awb = c.get(C.CONTROL_AWB_AVAILABLE_MODES)?.toSet().orEmpty()
            val maxDigital = c.get(C.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
            val zoomRange = (if (Build.VERSION.SDK_INT >= 30) c.get(C.CONTROL_ZOOM_RATIO_RANGE) else null) ?: Range(1f, maxOf(1f, maxDigital))
            val first = c.get(C.SENSOR_COLOR_TRANSFORM1)
            val view = active.width().toFloat() / active.height()

            val photos = fullView(map, ImageFormat.JPEG, view, maxPixels)
            val preview = sizes(map, SurfaceTexture::class.java).filter { it.width <= 1920 && it.height <= 1080 }
            val analysis = map?.getOutputSizes(ImageFormat.YUV_420_888).orEmpty().filter { it.width <= 1024 && it.height <= 768 }
            if (!partial && (photos.isEmpty() || preview.isEmpty() || analysis.isEmpty())) return null

            return Lens(
                id = id,
                label = id,
                front = c.get(C.LENS_FACING) == M.LENS_FACING_FRONT,
                zoom = 1f,
                zoomRange = zoomRange,
                equivalent = equivalent,
                sensorRotation = c.get(C.SENSOR_ORIENTATION) ?: 90,
                activeArray = active,
                closest = c.get(C.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f,
                calibrated = calibration != null && calibration != M.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_UNCALIBRATED,
                focalLength = focal,
                aperture = c.get(C.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull() ?: 2f,
                sensorWidthMm = physicalSize?.width ?: 5.6f,
                isoRange = iso,
                shutterRange = shutter,
                evRange = c.get(C.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0),
                evStep = c.get(C.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f,
                manualExposure = M.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in capabilities && iso != null &&
                    shutter != null && M.CONTROL_AE_MODE_OFF in aeModes,
                manualWhiteBalance = M.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING in capabilities &&
                    M.CONTROL_AWB_MODE_OFF in awb,
                whiteBalanceModes = awb,
                focusModes = c.get(C.CONTROL_AF_AVAILABLE_MODES)?.toSet().orEmpty(),
                maxFocusAreas = c.get(C.CONTROL_MAX_REGIONS_AF) ?: 0,
                maxMeteringAreas = c.get(C.CONTROL_MAX_REGIONS_AE) ?: 0,
                torch = c.get(C.FLASH_INFO_AVAILABLE) == true,
                stabilised = c.get(C.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                    ?.contains(M.LENS_OPTICAL_STABILIZATION_MODE_ON) == true,
                noiseModes = c.get(C.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)?.toSet().orEmpty(),
                edgeModes = c.get(C.EDGE_AVAILABLE_EDGE_MODES)?.toSet().orEmpty(),
                fastBurst = M.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE in capabilities,
                exactFrames = c.get(C.SYNC_MAX_LATENCY) == M.SYNC_MAX_LATENCY_PER_FRAME_CONTROL,
                photoSizes = photos,
                burstSizes = fullView(map, ImageFormat.YUV_420_888, view, maxPixels),
                previewSizes = preview,
                analysisSizes = analysis,
                colourTransforms = first?.let { it to c.get(C.SENSOR_COLOR_TRANSFORM2) },
            )
        }

        private fun sizes(map: StreamConfigurationMap?, type: Class<*>): List<Size> = map?.getOutputSizes(type).orEmpty().toList()

        /** Sizes that use the whole sensor, from small to large. */
        private fun fullView(map: StreamConfigurationMap?, format: Int, view: Float, maxPixels: Long): List<Size> {
            val every = map?.getOutputSizes(format).orEmpty().toList() + map?.getHighResolutionOutputSizes(format).orEmpty()
            val whole = every.distinct().filter { abs(it.aspect() - view) < 0.04f }.ifEmpty { every }.sortedBy { it.pixels() }
            val fitting = whole.filter { it.pixels() <= maxPixels }.ifEmpty { whole.take(1) }
            val large = fitting.filter { it.pixels() >= 7_000_000 }
            return large.ifEmpty { fitting.takeLast(1) }
        }

        /** Plain-text description of every camera the phone shows to apps, for solving problems from afar. */
        fun report(manager: CameraManager, maxPixels: Long): String = buildString {
            appendLine("${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}")
            appendLine("Listed cameras: ${manager.cameraIdList.joinToString()}")
            for (id in ids(manager)) {
                val c = runCatching { manager.getCameraCharacteristics(id) }.getOrNull() ?: continue
                val lens = runCatching { read(manager, id, c, maxPixels) }.getOrNull()
                append("[$id] level ${c.get(C.INFO_SUPPORTED_HARDWARE_LEVEL)}")
                append(", behind it ${c.physicalCameraIds.ifEmpty { setOf("none") }.joinToString()}")
                if (lens == null) { appendLine(", not usable"); continue }
                append(", ${if (lens.front) "front" else "back"} ${lens.equivalent} mm f/${lens.aperture}")
                append(", closest ${lens.closest} D${if (lens.calibrated) "" else " (uncalibrated)"}, zoom ${lens.zoomRange}")
                append(", manual focus ${lens.manualFocus}, exposure ${lens.manualExposure}, burst ${lens.fastBurst}, exact ${lens.exactFrames}")
                append(", noise ${lens.noiseModes}, edge ${lens.edgeModes}, ISO ${lens.isoRange}")
                appendLine(", photos ${lens.photoSizes.joinToString()}, burst sizes ${lens.burstSizes.joinToString()}")
            }
            appendLine("Offered: " + all(manager, maxPixels).joinToString { "${it.label} (${it.key}, ${it.equivalent} mm)" })
        }
    }
}

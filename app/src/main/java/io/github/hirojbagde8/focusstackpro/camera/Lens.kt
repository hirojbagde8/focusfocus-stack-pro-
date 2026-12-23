package io.github.hirojbagde8.focusstackpro.camera

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics as C
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata as M
import android.hardware.camera2.params.ColorSpaceTransform
import android.util.Range
import android.util.Size
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/** What one camera on this phone can do. */
data class Lens(
    val id: String,
    val label: String,
    val front: Boolean,
    val sensorRotation: Int,
    val activeArray: Rect,
    /** Closest focus in dioptres (1 / metres). Zero means the lens cannot move. */
    val closest: Float,
    /** True when the reported focus distances mean real centimetres. */
    val calibrated: Boolean,
    val focalLength: Float,
    val aperture: Float,
    val pixelPitchMm: Float,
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
    val photoSize: Size,
    val previewSize: Size,
    val analysisSize: Size,
    val colourTransforms: Pair<ColorSpaceTransform, ColorSpaceTransform?>?,
) {
    val manualFocus: Boolean get() = closest > 0f && M.CONTROL_AF_MODE_OFF in focusModes

    companion object {
        fun all(manager: CameraManager, maxPixels: Long): List<Lens> {
            val found = manager.cameraIdList.mapNotNull { id ->
                runCatching { read(id, manager.getCameraCharacteristics(id), maxPixels) }.getOrNull()
            }
            return found.sortedWith(compareBy<Lens>({ it.front }, { it.id.toIntOrNull() ?: 99 }))
        }

        private fun read(id: String, c: C, maxPixels: Long): Lens? {
            val capabilities = c.get(C.REQUEST_AVAILABLE_CAPABILITIES)?.toSet().orEmpty()
            if (M.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE !in capabilities) return null
            val map = c.get(C.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
            val active = c.get(C.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return null
            val sensorAspect = active.width().toFloat() / active.height()

            val photos = map.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()
            if (photos.isEmpty()) return null
            fun Size.pixels() = width.toLong() * height
            fun Size.aspect() = width.toFloat() / height
            val fullView = photos.filter { abs(it.aspect() - sensorAspect) < 0.04f }.ifEmpty { photos }
            val photo = fullView.filter { it.pixels() <= maxPixels }.maxByOrNull { it.pixels() }
                ?: fullView.minBy { it.pixels() }

            fun pick(sizes: Array<Size>?, maxWidth: Int, maxHeight: Int): Size? {
                val fitting = sizes.orEmpty().filter { it.width <= maxWidth && it.height <= maxHeight }
                return fitting.filter { abs(it.aspect() - photo.aspect()) < 0.03f }.maxByOrNull { it.pixels() }
                    ?: fitting.minByOrNull { abs(it.aspect() - photo.aspect()) }
            }
            // 1080 lines is the largest live view every camera guarantees next to a full-size photo stream.
            val preview = pick(map.getOutputSizes(SurfaceTexture::class.java), 1920, 1080) ?: return null
            val analysis = pick(map.getOutputSizes(ImageFormat.YUV_420_888), 1024, 768) ?: return null

            val focal = c.get(C.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 4.5f
            val physical = c.get(C.SENSOR_INFO_PHYSICAL_SIZE)
            val equivalent = physical?.let { (focal * 43.27f / hypot(it.width, it.height)).roundToInt() }
            val front = c.get(C.LENS_FACING) == M.LENS_FACING_FRONT
            val calibration = c.get(C.LENS_INFO_FOCUS_DISTANCE_CALIBRATION)
            val manualSensor = M.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in capabilities
            val iso = c.get(C.SENSOR_INFO_SENSITIVITY_RANGE)
            val shutter = c.get(C.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            val aeModes = c.get(C.CONTROL_AE_AVAILABLE_MODES)?.toSet().orEmpty()
            val awb = c.get(C.CONTROL_AWB_AVAILABLE_MODES)?.toSet().orEmpty()
            val first = c.get(C.SENSOR_COLOR_TRANSFORM1)

            return Lens(
                id = id,
                label = (if (front) "Front" else "Back") + (equivalent?.let { " $it mm" } ?: " $id"),
                front = front,
                sensorRotation = c.get(C.SENSOR_ORIENTATION) ?: 90,
                activeArray = active,
                closest = c.get(C.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f,
                calibrated = calibration != null && calibration != M.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_UNCALIBRATED,
                focalLength = focal,
                aperture = c.get(C.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull() ?: 2f,
                pixelPitchMm = (physical?.width ?: 5.6f) / photo.width,
                isoRange = iso,
                shutterRange = shutter,
                evRange = c.get(C.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0),
                evStep = c.get(C.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f,
                manualExposure = manualSensor && iso != null && shutter != null && M.CONTROL_AE_MODE_OFF in aeModes,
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
                photoSize = photo,
                previewSize = preview,
                analysisSize = analysis,
                colourTransforms = first?.let { it to c.get(C.SENSOR_COLOR_TRANSFORM2) },
            )
        }
    }
}

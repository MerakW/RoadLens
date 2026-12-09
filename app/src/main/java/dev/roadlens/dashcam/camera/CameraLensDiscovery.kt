package dev.roadlens.dashcam.camera

import android.hardware.camera2.CameraCharacteristics
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import dev.roadlens.dashcam.camera.DashCamRecorder.CameraRole

@androidx.annotation.OptIn(markerClass = [ExperimentalCamera2Interop::class])
internal object CameraLensDiscovery {
    data class Option(val selector: CameraSelector, val initialZoomRatio: Float)

    fun options(provider: ProcessCameraProvider): Map<CameraRole, List<Option>> = buildMap {
        val cameraInfos = provider.availableCameraInfos
        val backCameras = CameraSelector.DEFAULT_BACK_CAMERA.filter(cameraInfos)
        backCameras.firstOrNull()?.let { main ->
            put(CameraRole.REAR_MAIN, listOf(Option(main.cameraSelector, 1f)))
            val mainScore = fieldOfViewScore(main)
            val wide = buildList {
                val minimumZoom = main.zoomState.value?.minZoomRatio ?: 1f
                if (isWideZoom(minimumZoom)) add(Option(main.cameraSelector, minimumZoom))
                backCameras.drop(1).rankedWideCameras(mainScore).forEach {
                    add(Option(it.cameraSelector, 1f))
                }
                backCameras.forEach { parent ->
                    addAll(physicalWideOptions(provider, parent, mainScore))
                }
            }
            if (wide.isNotEmpty()) put(CameraRole.REAR_ULTRA_WIDE, wide)
        }
        CameraSelector.DEFAULT_FRONT_CAMERA.filter(cameraInfos)
            .firstOrNull()?.let { front ->
                put(CameraRole.FRONT, listOf(Option(front.cameraSelector, 1f)))
            }
    }

    private fun isWideZoom(ratio: Float): Boolean = ratio > 0f && ratio < ULTRA_WIDE_ZOOM_THRESHOLD

    private fun physicalCameras(parent: CameraInfo): List<CameraInfo> = runCatching {
        if (parent.isLogicalMultiCameraSupported) parent.physicalCameraInfos.toList()
        else emptyList()
    }.getOrDefault(emptyList())

    private fun physicalWideOptions(
        provider: ProcessCameraProvider,
        parent: CameraInfo,
        mainScore: Float?,
    ): List<Option> {
        val parentId = cameraId(parent) ?: return emptyList()
        return physicalCameras(parent).rankedWideCameras(mainScore).mapNotNull { physical ->
            val physicalId = cameraId(physical) ?: return@mapNotNull null
            // A physical camera selector must target its logical parent.
            val selector = CameraSelector.Builder()
                .requireLensFacing(CameraSelector.LENS_FACING_BACK)
                .addCameraFilter { infos -> infos.filter { cameraId(it) == parentId } }
                .setPhysicalCameraId(physicalId)
                .build()
            if (runCatching { provider.hasCamera(selector) }.getOrDefault(false)) {
                Option(selector, 1f)
            } else null
        }
    }

    private fun List<CameraInfo>.rankedWideCameras(mainScore: Float?): List<CameraInfo> =
        mapNotNull { info ->
            val zoom = runCatching { info.intrinsicZoomRatio }.getOrNull()
            val relativeFov = mainScore?.let { main -> fieldOfViewScore(info)?.div(main) }
            val score = when {
                zoom != null && isWideZoom(zoom) -> 1f / zoom
                relativeFov != null && relativeFov > MINIMUM_FOV_GAIN -> relativeFov
                else -> return@mapNotNull null
            }
            info to score
        }.sortedByDescending { it.second }.map { it.first }

    private fun cameraId(info: CameraInfo): String? =
        runCatching { Camera2CameraInfo.from(info).cameraId }.getOrNull()

    private fun fieldOfViewScore(info: CameraInfo): Float? = runCatching {
        val camera2Info = Camera2CameraInfo.from(info)
        val width = camera2Info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            ?.width?.takeIf { it.isFinite() && it > 0f } ?: return null
        val focalLength = camera2Info.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            ?.minOrNull()?.takeIf { it.isFinite() && it > 0f } ?: return null
        width / focalLength
    }.getOrNull()

    private const val ULTRA_WIDE_ZOOM_THRESHOLD = 0.95f
    private const val MINIMUM_FOV_GAIN = 1.15f
}

package dev.roadlens.dashcam.camera

import androidx.annotation.StringRes
import dev.roadlens.dashcam.R

internal enum class HdrRecordingResult(@get:StringRes val message: Int) {
    ACTIVE(R.string.hdr_result_active),
    ANDROID_UNSUPPORTED(R.string.hdr_result_android),
    CAMERA_QUERY_FAILED(R.string.hdr_result_camera_query),
    CAMERA_PROFILE_MISSING(R.string.hdr_result_camera_profile),
    QUALITY_MISSING(R.string.hdr_result_quality),
    SESSION_REJECTED(R.string.hdr_result_session),
    STREAM_NOT_HLG(R.string.hdr_result_stream),
    GPU_COLORSPACE_MISSING(R.string.hdr_result_gpu_colorspace),
    GPU_10BIT_MISSING(R.string.hdr_result_gpu_depth),
    GPU_YUV_MISSING(R.string.hdr_result_gpu_yuv),
    OVERLAY_FAILED(R.string.hdr_result_overlay),
    ENCODER_FAILED(R.string.hdr_result_encoder),
    ENCODER_COLOR_MISSING(R.string.hdr_result_encoder_color),
    START_TIMEOUT(R.string.hdr_result_timeout),
}

internal class HdrPipelineFailure(
    val result: HdrRecordingResult,
    message: String,
) : IllegalStateException(message)

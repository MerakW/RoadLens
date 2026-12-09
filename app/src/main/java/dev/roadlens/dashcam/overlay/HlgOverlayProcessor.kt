package dev.roadlens.dashcam.overlay

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLUtils
import android.os.Handler
import android.os.SystemClock
import android.view.Surface
import androidx.camera.core.CameraEffect
import androidx.camera.core.DynamicRange
import androidx.camera.core.ProcessingException
import androidx.camera.core.SurfaceOutput
import androidx.camera.core.SurfaceProcessor
import androidx.camera.core.SurfaceRequest
import dev.roadlens.dashcam.camera.HdrPipelineFailure
import dev.roadlens.dashcam.camera.HdrRecordingResult
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executor

internal class HlgOverlayProcessor(
    private val handler: Handler,
    private val drawWatermark: (Canvas, Rect, Boolean) -> Unit,
    private val onError: (Throwable) -> Unit,
) : SurfaceProcessor {
    private val executor = Executor { command -> check(handler.post(command)) }
    val effect: CameraEffect = object : CameraEffect(
        CameraEffect.PREVIEW or CameraEffect.VIDEO_CAPTURE,
        executor, this@HlgOverlayProcessor, { fail(it) },
    ) {}

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var scratch: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var rgbProgram = 0
    private val inputs = mutableSetOf<Input>()
    private val outputs = linkedMapOf<SurfaceOutput, Output>()
    private var activeInput: Input? = null
    private var failure: Throwable? = null
    private var closing = false
    private var onClosed: (() -> Unit)? = null
    private val cameraMatrix = FloatArray(16)
    private val outputMatrix = FloatArray(16)
    private val vertices = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder())
        .asFloatBuffer().apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }

    private class Input(
        val request: SurfaceRequest,
        val textureId: Int,
        val texture: SurfaceTexture,
        val surface: Surface,
    ) {
        var isYuv: Boolean? = null
        var isMirroring = false
    }

    private class Output(val window: EGLSurface, val bitmap: Bitmap, val textureId: Int) {
        val canvas = Canvas(bitmap)
        var lastDrawNanos = 0L
        var textureAllocated = false
    }

    override fun onInputSurface(request: SurfaceRequest) {
        if (closing) {
            request.willNotProvideSurface()
            return
        }
        try {
            failure?.let { throw it }
            if (request.dynamicRange != DynamicRange.HLG_10_BIT) {
                throw HdrPipelineFailure(HdrRecordingResult.STREAM_NOT_HLG, "The watermark input is not HLG")
            }
            initialize()
            makeCurrent(scratch)
            val textureId = createTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
            val texture = SurfaceTexture(textureId)
            texture.setDefaultBufferSize(request.resolution.width, request.resolution.height)
            val surface = Surface(texture)
            val input = Input(request, textureId, texture, surface)
            inputs.add(input)
            activeInput = input
            request.setTransformationInfoListener(executor) { info ->
                input.isYuv = info.hasCameraTransform()
                input.isMirroring = info.isMirroring
            }
            texture.setOnFrameAvailableListener({ render(input) }, handler)
            request.provideSurface(surface, executor) {
                request.clearTransformationInfoListener()
                texture.setOnFrameAvailableListener(null)
                surface.release()
                texture.release()
                if (EGL14.eglMakeCurrent(display, scratch, scratch, context)) {
                    GLES30.glDeleteTextures(1, intArrayOf(textureId), 0)
                }
                inputs.remove(input)
                if (activeInput === input) activeInput = null
                finishClose()
            }
        } catch (error: Throwable) {
            request.willNotProvideSurface()
            fail(error)
            throw ProcessingException().apply { initCause(error) }
        }
    }

    override fun onOutputSurface(surfaceOutput: SurfaceOutput) {
        if (closing) {
            surfaceOutput.close()
            return
        }
        var window = EGL14.EGL_NO_SURFACE
        try {
            failure?.let { throw it }
            initialize()
            val surface = surfaceOutput.getSurface(executor) { removeOutput(surfaceOutput) }
            window = EGL14.eglCreateWindowSurface(
                display, config, surface,
                intArrayOf(EGL_GL_COLORSPACE_KHR, EGL_GL_COLORSPACE_BT2020_HLG_EXT, EGL14.EGL_NONE), 0,
            )
            check(window != EGL14.EGL_NO_SURFACE) { eglFailure("Create HLG output surface") }
            val size = surfaceOutput.size
            val scale = minOf(1f, MAX_OVERLAY_EDGE.toFloat() / maxOf(size.width, size.height))
            val bitmap = Bitmap.createBitmap(
                (size.width * scale).toInt().coerceAtLeast(1),
                (size.height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888,
            )
            try {
                makeCurrent(scratch)
                outputs[surfaceOutput] = Output(window, bitmap, createTexture(GLES30.GL_TEXTURE_2D))
            } catch (error: Throwable) {
                bitmap.recycle()
                throw error
            }
        } catch (error: Throwable) {
            if (window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, window)
            surfaceOutput.close()
            fail(error)
            throw ProcessingException().apply { initCause(error) }
        }
    }

    private fun render(input: Input) {
        if (closing || failure != null || activeInput !== input || input.isYuv == null) return
        try {
            makeCurrent(scratch)
            input.texture.updateTexImage()
            input.texture.getTransformMatrix(cameraMatrix)
            val timestamp = input.texture.timestamp
            val now = SystemClock.elapsedRealtimeNanos()
            val frameProgram = if (input.isYuv == true) program else rgbProgram
            for ((surfaceOutput, output) in outputs) {
                makeCurrent(output.window)
                val size = surfaceOutput.size
                GLES30.glViewport(0, 0, size.width, size.height)
                // CameraX supplies the crop, rotation and mirror mapping for this output.
                // Draw text after that mapping so glyphs stay upright and readable.
                surfaceOutput.updateTransformMatrix(outputMatrix, cameraMatrix)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, output.textureId)
                if (now - output.lastDrawNanos >= OVERLAY_INTERVAL_NANOS || !output.textureAllocated) {
                    output.canvas.save()
                    output.canvas.scale(
                        output.bitmap.width.toFloat() / size.width,
                        output.bitmap.height.toFloat() / size.height,
                    )
                    try {
                        drawWatermark(output.canvas, Rect(0, 0, size.width, size.height), input.isMirroring)
                    } finally {
                        output.canvas.restore()
                    }
                    if (output.textureAllocated) {
                        GLUtils.texSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, output.bitmap)
                    } else {
                        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, output.bitmap, 0)
                        output.textureAllocated = true
                    }
                    output.lastDrawNanos = now
                }
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, input.textureId)
                GLES30.glUseProgram(frameProgram)
                GLES30.glUniform1i(GLES30.glGetUniformLocation(frameProgram, "cameraTexture"), 0)
                GLES30.glUniform1i(GLES30.glGetUniformLocation(frameProgram, "overlayTexture"), 1)
                GLES30.glUniformMatrix4fv(
                    GLES30.glGetUniformLocation(frameProgram, "textureMatrix"), 1, false, outputMatrix, 0,
                )
                vertices.position(0)
                GLES30.glEnableVertexAttribArray(0)
                GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, vertices)
                GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
                check(GLES30.glGetError() == GLES30.GL_NO_ERROR) { "HLG watermark draw failed" }
                check(EGLExt.eglPresentationTimeANDROID(display, output.window, timestamp)) {
                    eglFailure("Set HDR frame timestamp")
                }
                check(EGL14.eglSwapBuffers(display, output.window)) { eglFailure("Submit HDR frame") }
            }
        } catch (error: Throwable) {
            fail(error)
        }
    }

    private fun initialize() {
        if (program != 0) return
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(display != EGL14.EGL_NO_DISPLAY) { eglFailure("Get EGL display") }
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { eglFailure("Initialize EGL") }
        val extensions = EGL14.eglQueryString(display, EGL14.EGL_EXTENSIONS).orEmpty().split(' ')
        if ("EGL_KHR_gl_colorspace" !in extensions ||
            "EGL_EXT_gl_colorspace_bt2020_hlg" !in extensions
        ) {
            throw HdrPipelineFailure(HdrRecordingResult.GPU_COLORSPACE_MISSING, "No BT.2020 HLG EGL output")
        }
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        // As in CameraX, leave EGL_RECORDABLE_ANDROID unspecified for HDR. Some drivers
        // omit the flag on 10-bit configs that still work with the encoder input surface.
        val choseConfig = EGL14.eglChooseConfig(display, intArrayOf(
            EGL14.EGL_RED_SIZE, 10, EGL14.EGL_GREEN_SIZE, 10, EGL14.EGL_BLUE_SIZE, 10,
            EGL14.EGL_ALPHA_SIZE, 2, EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE,
        ), 0, configs, 0, 1, count, 0)
        if (!choseConfig || count[0] == 0) {
            throw HdrPipelineFailure(HdrRecordingResult.GPU_10BIT_MISSING, "No 10-bit EGL config")
        }
        config = checkNotNull(configs[0])
        for (channel in intArrayOf(EGL14.EGL_RED_SIZE, EGL14.EGL_GREEN_SIZE, EGL14.EGL_BLUE_SIZE)) {
            val bits = IntArray(1)
            if (!EGL14.eglGetConfigAttrib(display, config, channel, bits, 0) || bits[0] < 10) {
                throw HdrPipelineFailure(HdrRecordingResult.GPU_10BIT_MISSING, "EGL output has fewer than 10 bits")
            }
        }
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        check(context != EGL14.EGL_NO_CONTEXT) { eglFailure("Create GLES 3 context") }
        scratch = EGL14.eglCreatePbufferSurface(display, config,
            intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        check(scratch != EGL14.EGL_NO_SURFACE) { eglFailure("Create EGL scratch surface") }
        makeCurrent(scratch)
        val glExtensions = GLES30.glGetString(GLES30.GL_EXTENSIONS).orEmpty().split(' ')
        if ("GL_EXT_YUV_target" !in glExtensions) {
            throw HdrPipelineFailure(HdrRecordingResult.GPU_YUV_MISSING, "No GL_EXT_YUV_target")
        }
        check("GL_OES_EGL_image_external_essl3" in glExtensions) {
            "This GPU cannot sample an HLG RGB intermediate with GLES 3"
        }
        program = createProgram(fragmentShader(true))
        rgbProgram = createProgram(fragmentShader(false))
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDisable(GLES30.GL_DITHER)
    }

    private fun createTexture(target: Int): Int {
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        GLES30.glBindTexture(target, ids[0])
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        check(GLES30.glGetError() == GLES30.GL_NO_ERROR) { "Create HDR texture failed" }
        return ids[0]
    }

    private fun createProgram(fragmentShader: String): Int {
        val shaders = mutableListOf<Int>()
        var result = 0
        try {
            for ((type, source) in listOf(
                GLES30.GL_VERTEX_SHADER to VERTEX_SHADER,
                GLES30.GL_FRAGMENT_SHADER to fragmentShader,
            )) {
                val shader = GLES30.glCreateShader(type)
                shaders.add(shader)
                GLES30.glShaderSource(shader, source)
                GLES30.glCompileShader(shader)
                val status = IntArray(1)
                GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
                check(status[0] != 0) { "HDR shader compile failed: ${GLES30.glGetShaderInfoLog(shader)}" }
            }
            result = GLES30.glCreateProgram()
            shaders.forEach { GLES30.glAttachShader(result, it) }
            GLES30.glLinkProgram(result)
            val status = IntArray(1)
            GLES30.glGetProgramiv(result, GLES30.GL_LINK_STATUS, status, 0)
            check(status[0] != 0) { "HDR shader link failed: ${GLES30.glGetProgramInfoLog(result)}" }
            return result
        } catch (error: Throwable) {
            if (result != 0) GLES30.glDeleteProgram(result)
            throw error
        } finally {
            shaders.forEach(GLES30::glDeleteShader)
        }
    }

    private fun makeCurrent(surface: EGLSurface) {
        check(EGL14.eglMakeCurrent(display, surface, surface, context)) { eglFailure("Make HDR EGL current") }
    }

    private fun removeOutput(surfaceOutput: SurfaceOutput) {
        outputs.remove(surfaceOutput)?.let {
            if (EGL14.eglMakeCurrent(display, scratch, scratch, context)) {
                GLES30.glDeleteTextures(1, intArrayOf(it.textureId), 0)
            }
            EGL14.eglDestroySurface(display, it.window)
            it.canvas.setBitmap(null)
            it.bitmap.recycle()
        }
        surfaceOutput.close()
    }

    private fun fail(error: Throwable) {
        if (failure != null) return
        failure = error
        onError(error)
        inputs.forEach { it.request.invalidate() }
    }

    fun close(onClosed: () -> Unit) {
        executor.execute {
            closing = true
            this.onClosed = onClosed
            outputs.keys.toList().forEach(::removeOutput)
            inputs.forEach { it.request.invalidate() }
            finishClose()
        }
    }

    private fun finishClose() {
        if (!closing || inputs.isNotEmpty()) return
        if (display != EGL14.EGL_NO_DISPLAY) {
            if (context != EGL14.EGL_NO_CONTEXT && scratch != EGL14.EGL_NO_SURFACE) {
                if (EGL14.eglMakeCurrent(display, scratch, scratch, context)) {
                    if (program != 0) GLES30.glDeleteProgram(program)
                    if (rgbProgram != 0) GLES30.glDeleteProgram(rgbProgram)
                }
            }
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (scratch != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, scratch)
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
            EGL14.eglReleaseThread()
            EGL14.eglTerminate(display)
            display = EGL14.EGL_NO_DISPLAY
        }
        onClosed?.invoke()
        onClosed = null
    }

    private fun eglFailure(operation: String) = "$operation failed: EGL 0x${EGL14.eglGetError().toString(16)}"

    companion object {
        private const val EGL_OPENGL_ES3_BIT_KHR = 0x0040
        private const val EGL_GL_COLORSPACE_KHR = 0x309D
        private const val EGL_GL_COLORSPACE_BT2020_HLG_EXT = 0x3540
        private const val MAX_OVERLAY_EDGE = 1920
        private const val OVERLAY_INTERVAL_NANOS = 100_000_000L

        private val VERTEX_SHADER = """
            #version 300 es
            layout(location = 0) in vec2 position;
            uniform mat4 textureMatrix;
            out vec2 cameraUV;
            out vec2 overlayUV;
            void main() {
                gl_Position = vec4(position, 0.0, 1.0);
                vec2 uv = position * 0.5 + 0.5;
                cameraUV = (textureMatrix * vec4(uv, 0.0, 1.0)).xy;
                overlayUV = vec2(uv.x, 1.0 - uv.y);
            }
        """.trimIndent()

        private fun fragmentShader(isYuv: Boolean): String = """
            #version 300 es
            #extension ${if (isYuv) "GL_EXT_YUV_target" else "GL_OES_EGL_image_external_essl3"} : require
            precision highp float;
            uniform highp ${if (isYuv) "__samplerExternal2DY2YEXT" else "samplerExternalOES"} cameraTexture;
            uniform highp sampler2D overlayTexture;
            in vec2 cameraUV;
            in vec2 overlayUV;
            out vec4 color;
            float hlgDecode(float e) {
                return e <= 0.5 ? e * e / 3.0 : (exp((e - 0.55991073) / 0.17883277) + 0.28466892) / 12.0;
            }
            float hlgEncode(float l) {
                return l <= 1.0 / 12.0 ? sqrt(3.0 * l) : 0.17883277 * log(12.0 * l - 0.28466892) + 0.55991073;
            }
            vec3 srgbDecode(vec3 e) {
                return mix(e / 12.92, pow((e + 0.055) / 1.055, vec3(2.4)), step(vec3(0.04045), e));
            }
            void main() {
                ${if (isYuv) YUV_SAMPLE else "vec3 rgb = clamp(texture(cameraTexture, cameraUV).rgb, 0.0, 1.0);"}
                vec4 mark = texture(overlayTexture, overlayUV);
                if (mark.a == 0.0) {
                    color = vec4(rgb, 1.0);
                    return;
                }
                vec3 scene = vec3(hlgDecode(rgb.r), hlgDecode(rgb.g), hlgDecode(rgb.b));
                vec3 ink = srgbDecode(clamp(mark.rgb / mark.a, 0.0, 1.0));
                // Linear sRGB to BT.2020; diffuse white maps to HLG code value 0.75.
                ink = mat3(0.627404, 0.069097, 0.016391,
                    0.329283, 0.919540, 0.088013,
                    0.043313, 0.011362, 0.895595) * ink * 0.26496256;
                vec3 blended = mix(scene, ink, mark.a);
                color = vec4(hlgEncode(blended.r), hlgEncode(blended.g), hlgEncode(blended.b), 1.0);
            }
        """.trimIndent().trimStart()

        private val YUV_SAMPLE = """
                // Raw 10-bit limited-range BT.2020 YUV avoids an implicit 8-bit RGB import.
                vec3 yuv = texture(cameraTexture, cameraUV).xyz;
                float y = (yuv.x * 1023.0 - 64.0) / 876.0;
                vec2 c = (yuv.yz * 1023.0 - 512.0) / 896.0;
                vec3 rgb = clamp(vec3(y + 1.4746 * c.y,
                    y - 0.164553 * c.x - 0.571353 * c.y, y + 1.8814 * c.x), 0.0, 1.0);
        """.trimIndent()
    }
}

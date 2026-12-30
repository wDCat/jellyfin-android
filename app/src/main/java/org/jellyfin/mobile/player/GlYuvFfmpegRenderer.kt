package org.jellyfin.mobile.player

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.os.SystemClock
import android.view.Surface
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.VideoDecoderOutputBuffer
import androidx.media3.exoplayer.ForwardingRenderer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.video.VideoDecoderOutputBufferRenderer
import timber.log.Timber
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Renders decoded YUV output buffers from [FfmpegVideoRenderer] via EGL14 + GLES 2.0 RGBA_8888,
 * bypassing NextLib's ANativeWindow_lock(HAL_PIXEL_FORMAT_YV12) path which produces all-zero
 * green frames on x86_64 emulators.
 */
@UnstableApi
internal class GlYuvFfmpegRenderer(
    renderer: Renderer,
    private val firstFrame: (Surface, Long) -> Unit,
) : ForwardingRenderer(renderer) {
    private var targetSurface: Surface? = null
    private var notifiedFirstFrame = false

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var eglConfig: EGLConfig? = null

    private var program = 0
    private val textures = IntArray(PLANE_COUNT)
    private var positionHandle = -1
    private var texCoordHandle = -1
    private var yTexHandle = -1
    private var uTexHandle = -1
    private var vTexHandle = -1
    private var is10BitHandle = -1
    private var cropXHandle = -1

    private val cachedTexWidths = IntArray(PLANE_COUNT)
    private val cachedTexHeights = IntArray(PLANE_COUNT)
    private var cachedTexFormat = -1
    private val surfaceSize = IntArray(2)

    private val vertexBuffer: FloatBuffer = createFloatBuffer(VERTICES)
    private val texCoordBuffer: FloatBuffer = createFloatBuffer(TEX_COORDS)

    private val outputBufferRenderer = VideoDecoderOutputBufferRenderer { outputBuffer ->
        renderBuffer(outputBuffer)
    }

    override fun handleMessage(messageType: Int, message: Any?) {
        when (messageType) {
            Renderer.MSG_SET_VIDEO_OUTPUT -> {
                if (message is Surface) {
                    if (targetSurface !== message) {
                        releaseEglSurface()
                        targetSurface = message
                        notifiedFirstFrame = false
                    }
                    super.handleMessage(Renderer.MSG_SET_VIDEO_OUTPUT, outputBufferRenderer)
                } else {
                    releaseEglSurface()
                    targetSurface = null
                    notifiedFirstFrame = false
                    super.handleMessage(messageType, message)
                }
            }
            else -> super.handleMessage(messageType, message)
        }
    }

    override fun disable() {
        releaseEglSurface()
        super.disable()
    }

    override fun release() {
        releaseEgl()
        super.release()
    }

    private fun renderBuffer(outputBuffer: VideoDecoderOutputBuffer) {
        try {
            val surface = targetSurface?.takeIf { it.isValid } ?: return
            val width = outputBuffer.width
            val height = outputBuffer.height
            val yuvPlanes = outputBuffer.yuvPlanes
            val yuvStrides = outputBuffer.yuvStrides
            if (width <= 0 || height <= 0 || !hasValidPlanes(yuvPlanes, yuvStrides)) return
            if (!ensureEgl(surface)) return

            val planes = checkNotNull(yuvPlanes)
            val strides = checkNotNull(yuvStrides)
            val is10Bit = strides[0] >= width * 2
            val chromaWidth = (width + 1) / 2
            val chromaHeight = (height + 1) / 2
            val planeHeights = intArrayOf(height, chromaHeight, chromaHeight)
            val bytesPerTexel = if (is10Bit) 2 else 1
            val texFormat = if (is10Bit) GLES20.GL_LUMINANCE_ALPHA else GLES20.GL_LUMINANCE
            val filter = if (is10Bit) GLES20.GL_NEAREST else GLES20.GL_LINEAR
            val planeTexWidths = intArrayOf(
                strides[0] / bytesPerTexel,
                strides[1] / bytesPerTexel,
                strides[2] / bytesPerTexel,
            )
            if (planeTexWidths.any { it <= 0 }) return
            if (!uploadPlanes(planes, planeTexWidths, planeHeights, texFormat, filter, bytesPerTexel)) return

            drawFrame(width, chromaWidth, planeTexWidths, is10Bit)
            if (!EGL14.eglSwapBuffers(eglDisplay, eglSurface)) {
                Timber.w("eglSwapBuffers failed: 0x%x", EGL14.eglGetError())
                return
            }
            if (!notifiedFirstFrame) {
                notifiedFirstFrame = true
                firstFrame(surface, SystemClock.elapsedRealtime())
            }
        } finally {
            outputBuffer.release()
        }
    }

    private fun hasValidPlanes(yuvPlanes: Array<ByteBuffer>?, yuvStrides: IntArray?): Boolean =
        yuvPlanes != null && yuvStrides != null && yuvPlanes.size >= PLANE_COUNT && yuvStrides.size >= PLANE_COUNT

    private fun uploadPlanes(
        planes: Array<ByteBuffer>,
        planeTexWidths: IntArray,
        planeHeights: IntArray,
        texFormat: Int,
        filter: Int,
        bytesPerTexel: Int,
    ): Boolean {
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        val reallocate = texFormat != cachedTexFormat
        for (i in 0 until PLANE_COUNT) {
            val plane = planes[i]
            plane.position(0)
            val needed = planeTexWidths[i] * planeHeights[i] * bytesPerTexel
            if (plane.remaining() < needed) return false
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + i)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[i])
            val texW = planeTexWidths[i]
            val texH = planeHeights[i]
            if (reallocate || cachedTexWidths[i] != texW || cachedTexHeights[i] != texH) {
                GLES20.glTexImage2D(
                    GLES20.GL_TEXTURE_2D,
                    0,
                    texFormat,
                    texW,
                    texH,
                    0,
                    texFormat,
                    GLES20.GL_UNSIGNED_BYTE,
                    plane,
                )
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, filter)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, filter)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                cachedTexWidths[i] = texW
                cachedTexHeights[i] = texH
            } else {
                GLES20.glTexSubImage2D(
                    GLES20.GL_TEXTURE_2D,
                    0,
                    0,
                    0,
                    texW,
                    texH,
                    texFormat,
                    GLES20.GL_UNSIGNED_BYTE,
                    plane,
                )
            }
        }
        cachedTexFormat = texFormat
        return true
    }

    private fun drawFrame(width: Int, chromaWidth: Int, planeTexWidths: IntArray, is10Bit: Boolean) {
        EGL14.eglQuerySurface(eglDisplay, eglSurface, EGL14.EGL_WIDTH, surfaceSize, 0)
        EGL14.eglQuerySurface(eglDisplay, eglSurface, EGL14.EGL_HEIGHT, surfaceSize, 1)
        val surfW = surfaceSize[0].coerceAtLeast(1)
        val surfH = surfaceSize[1].coerceAtLeast(1)
        GLES20.glViewport(0, 0, surfW, surfH)

        val cropY = cropScale(width, planeTexWidths[0])
        val cropU = cropScale(chromaWidth, planeTexWidths[1])
        val cropV = cropScale(chromaWidth, planeTexWidths[2])

        GLES20.glUseProgram(program)
        GLES20.glUniform1i(yTexHandle, 0)
        GLES20.glUniform1i(uTexHandle, 1)
        GLES20.glUniform1i(vTexHandle, 2)
        GLES20.glUniform1f(is10BitHandle, if (is10Bit) 1f else 0f)
        GLES20.glUniform3f(cropXHandle, cropY, cropU, cropV)

        vertexBuffer.position(0)
        GLES20.glVertexAttribPointer(positionHandle, COORDS_PER_VERTEX, GLES20.GL_FLOAT, false, 0, vertexBuffer)
        GLES20.glEnableVertexAttribArray(positionHandle)

        texCoordBuffer.position(0)
        GLES20.glVertexAttribPointer(texCoordHandle, COORDS_PER_VERTEX, GLES20.GL_FLOAT, false, 0, texCoordBuffer)
        GLES20.glEnableVertexAttribArray(texCoordHandle)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, VERTEX_COUNT)
    }

    private fun cropScale(visibleWidth: Int, texWidth: Int): Float =
        if (texWidth > visibleWidth) (visibleWidth - HALF_TEXEL) / texWidth else 1f

    private fun ensureEgl(surface: Surface): Boolean {
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (eglDisplay == EGL14.EGL_NO_DISPLAY) return false
            val version = IntArray(2)
            if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
                eglDisplay = EGL14.EGL_NO_DISPLAY
                return false
            }
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            if (!EGL14.eglChooseConfig(eglDisplay, EGL_CONFIG_ATTRIBS, 0, configs, 0, 1, numConfigs, 0) ||
                numConfigs[0] <= 0
            ) {
                releaseEgl()
                return false
            }
            eglConfig = configs[0]
            eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, EGL_CONTEXT_ATTRIBS, 0)
            if (eglContext == EGL14.EGL_NO_CONTEXT) {
                releaseEgl()
                return false
            }
        }
        var createdSurface = false
        if (eglSurface == EGL14.EGL_NO_SURFACE) {
            eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, SURFACE_ATTRIBS, 0)
            if (eglSurface == EGL14.EGL_NO_SURFACE) return false
            createdSurface = true
        }
        val needsMakeCurrent = createdSurface ||
            EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW) != eglSurface ||
            EGL14.eglGetCurrentContext() != eglContext
        if (needsMakeCurrent) {
            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                Timber.w("eglMakeCurrent failed: 0x%x", EGL14.eglGetError())
                releaseEglSurface()
                return false
            }
            if (createdSurface) {
                EGL14.eglSwapInterval(eglDisplay, 0)
            }
        }
        if (program == 0 && !initGl()) {
            releaseEgl()
            return false
        }
        return true
    }

    private fun initGl(): Boolean {
        val vertexShader = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fragmentShader = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        if (vertexShader == 0 || fragmentShader == 0) {
            if (vertexShader != 0) GLES20.glDeleteShader(vertexShader)
            if (fragmentShader != 0) GLES20.glDeleteShader(fragmentShader)
            return false
        }
        program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vertexShader)
        GLES20.glAttachShader(program, fragmentShader)
        GLES20.glLinkProgram(program)
        GLES20.glDeleteShader(vertexShader)
        GLES20.glDeleteShader(fragmentShader)

        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linkStatus, 0)
        if (linkStatus[0] == 0) {
            Timber.e("Failed to link GL YUV program: %s", GLES20.glGetProgramInfoLog(program))
            GLES20.glDeleteProgram(program)
            program = 0
            return false
        }

        positionHandle = GLES20.glGetAttribLocation(program, "aPosition")
        texCoordHandle = GLES20.glGetAttribLocation(program, "aTexCoord")
        yTexHandle = GLES20.glGetUniformLocation(program, "uTexY")
        uTexHandle = GLES20.glGetUniformLocation(program, "uTexU")
        vTexHandle = GLES20.glGetUniformLocation(program, "uTexV")
        is10BitHandle = GLES20.glGetUniformLocation(program, "uIs10Bit")
        cropXHandle = GLES20.glGetUniformLocation(program, "uCropX")

        GLES20.glGenTextures(PLANE_COUNT, textures, 0)
        return true
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        if (shader == 0) return 0
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            Timber.e("Failed to compile shader (%d): %s", type, GLES20.glGetShaderInfoLog(shader))
            GLES20.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    private fun releaseEglSurface() {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY && eglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(eglDisplay, eglSurface)
        }
        eglSurface = EGL14.EGL_NO_SURFACE
    }

    private fun releaseEgl() {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY && eglContext != EGL14.EGL_NO_CONTEXT) {
            if (eglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
            }
            if (textures.any { it != 0 }) {
                GLES20.glDeleteTextures(PLANE_COUNT, textures, 0)
                textures.fill(0)
            }
            if (program != 0) {
                GLES20.glDeleteProgram(program)
                program = 0
            }
        }
        cachedTexWidths.fill(0)
        cachedTexHeights.fill(0)
        cachedTexFormat = -1
        releaseEglSurface()
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext)
                eglContext = EGL14.EGL_NO_CONTEXT
            }
            EGL14.eglTerminate(eglDisplay)
            eglDisplay = EGL14.EGL_NO_DISPLAY
        }
        eglConfig = null
    }

    private companion object {
        const val PLANE_COUNT = 3
        const val COORDS_PER_VERTEX = 2
        const val VERTEX_COUNT = 4
        const val BYTES_PER_FLOAT = 4
        const val HALF_TEXEL = 0.5f
        const val RGBA_BITS = 8

        val EGL_CONFIG_ATTRIBS = intArrayOf(
            EGL14.EGL_RED_SIZE, RGBA_BITS,
            EGL14.EGL_GREEN_SIZE, RGBA_BITS,
            EGL14.EGL_BLUE_SIZE, RGBA_BITS,
            EGL14.EGL_ALPHA_SIZE, RGBA_BITS,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_NONE,
        )

        val EGL_CONTEXT_ATTRIBS = intArrayOf(
            EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
            EGL14.EGL_NONE,
        )

        val SURFACE_ATTRIBS = intArrayOf(EGL14.EGL_NONE)

        val VERTICES = floatArrayOf(
            -1f, -1f,
            1f, -1f,
            -1f, 1f,
            1f, 1f,
        )

        val TEX_COORDS = floatArrayOf(
            0f, 1f,
            1f, 1f,
            0f, 0f,
            1f, 0f,
        )

        const val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = aTexCoord;
            }
        """

        const val FRAGMENT_SHADER = """
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            precision highp float;
            #else
            precision mediump float;
            #endif
            varying vec2 vTexCoord;
            uniform sampler2D uTexY;
            uniform sampler2D uTexU;
            uniform sampler2D uTexV;
            uniform float uIs10Bit;
            uniform vec3 uCropX;
            float sample10(sampler2D tex, vec2 uv) {
                vec4 p = texture2D(tex, uv);
                return p.r * (255.0 / 1023.0) + p.a * (65280.0 / 1023.0);
            }
            void main() {
                vec2 uvY = vec2(vTexCoord.x * uCropX.x, vTexCoord.y);
                vec2 uvU = vec2(vTexCoord.x * uCropX.y, vTexCoord.y);
                vec2 uvV = vec2(vTexCoord.x * uCropX.z, vTexCoord.y);
                float yv;
                float cb;
                float cr;
                if (uIs10Bit > 0.5) {
                    yv = (sample10(uTexY, uvY) - 64.0 / 1023.0) * (1023.0 / 876.0);
                    cb = (sample10(uTexU, uvU) - 512.0 / 1023.0) * (1023.0 / 896.0);
                    cr = (sample10(uTexV, uvV) - 512.0 / 1023.0) * (1023.0 / 896.0);
                } else {
                    yv = (texture2D(uTexY, uvY).r - 16.0 / 255.0) * (255.0 / 219.0);
                    cb = (texture2D(uTexU, uvU).r - 128.0 / 255.0) * (255.0 / 224.0);
                    cr = (texture2D(uTexV, uvV).r - 128.0 / 255.0) * (255.0 / 224.0);
                }
                float r = yv + 1.5748 * cr;
                float g = yv - 0.187324 * cb - 0.468124 * cr;
                float b = yv + 1.8556 * cb;
                gl_FragColor = vec4(clamp(vec3(r, g, b), 0.0, 1.0), 1.0);
            }
        """

        fun createFloatBuffer(data: FloatArray): FloatBuffer =
            ByteBuffer.allocateDirect(data.size * BYTES_PER_FLOAT)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .apply {
                    put(data)
                    position(0)
                }
    }
}

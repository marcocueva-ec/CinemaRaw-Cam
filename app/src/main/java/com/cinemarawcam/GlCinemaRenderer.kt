package com.cinemarawcam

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
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

class GlCinemaRenderer(
    private val stateProvider: () -> CameraState,
    private val displayRotationProvider: () -> Int,
    private val onHistogramReady: (IntArray) -> Unit,
    private val onViewportChanged: (Rect) -> Unit
) {
    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142
    }

    private val glThread = HandlerThread("CinemaRawGL").apply { start() }
    private val glHandler = Handler(glThread.looper)

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var previewEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var program = 0
    private var oesTexId = 0
    private var surfaceTexture: SurfaceTexture? = null
    private var cameraInputSurface: Surface? = null

    private var previewWidth = 1280
    private var previewHeight = 720
    private var sensorWidth = 1920
    private var sensorHeight = 1080
    private var sensorOrientation = 90
    private var encoderWidth = 1920
    private var encoderHeight = 1080
    private var lastNotifiedViewport = Rect()

    private val stMatrix = FloatArray(16)
    private val rotMatrix = FloatArray(16)
    private val finalTexMatrix = FloatArray(16)
    private val eglDimTmp = IntArray(1)
    private val isReleased = AtomicBoolean(false)
    private var frameCounter = 0
    private var onFrameEncodedCallback: (() -> Unit)? = null

    private val histSampleW = 32
    private val histSampleH = 18
    private val histBuffer: ByteBuffer = ByteBuffer.allocateDirect(histSampleW * histSampleH * 4)

    private val vertexData: FloatBuffer = ByteBuffer.allocateDirect(8 * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
            position(0)
        }

    private val texCoordData: FloatBuffer = ByteBuffer.allocateDirect(8 * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))
            position(0)
        }

    private var uTexMatrixLoc = -1
    private var uLogProfileLoc = -1
    private var uIsPreviewLoc = -1
    private var uMonitorAssistLoc = -1
    private var uFalseColorLoc = -1
    private var uZebrasLoc = -1
    private var uPeakingLoc = -1
    private var uTexelSizeLoc = -1

    fun initPreview(previewSurface: Surface, width: Int, height: Int, onReady: () -> Unit) {
        glHandler.post {
            if (isReleased.get()) return@post
            setupEglIfNeeded()
            recreatePreviewEglSurface(previewSurface, width, height)

            if (program == 0) {
                program = buildProgram(CinemaLogShader.VERTEX_SHADER, CinemaLogShader.FRAGMENT_SHADER)
                uTexMatrixLoc = GLES30.glGetUniformLocation(program, "uTexMatrix")
                uLogProfileLoc = GLES30.glGetUniformLocation(program, "uLogProfile")
                uIsPreviewLoc = GLES30.glGetUniformLocation(program, "uIsPreview")
                uMonitorAssistLoc = GLES30.glGetUniformLocation(program, "uMonitorAssist")
                uFalseColorLoc = GLES30.glGetUniformLocation(program, "uFalseColor")
                uZebrasLoc = GLES30.glGetUniformLocation(program, "uZebras")
                uPeakingLoc = GLES30.glGetUniformLocation(program, "uPeaking")
                uTexelSizeLoc = GLES30.glGetUniformLocation(program, "uTexelSize")

                val textures = IntArray(1)
                GLES30.glGenTextures(1, textures, 0)
                oesTexId = textures[0]
                GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
                GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
                GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
                GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
                GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

                surfaceTexture = SurfaceTexture(oesTexId).apply {
                    setDefaultBufferSize(sensorWidth, sensorHeight)
                    setOnFrameAvailableListener({ renderFrame() }, glHandler)
                }
            }

            notifyViewportIfChanged(computeViewportRect(currentDesiredAngle()))
            onReady()
        }
    }

    fun updatePreviewSurface(previewSurface: Surface, width: Int, height: Int) {
        glHandler.post {
            if (isReleased.get() || eglDisplay == EGL14.EGL_NO_DISPLAY) return@post
            val orientationChanged = (width > height) != (previewWidth > previewHeight)
            if (previewEglSurface == EGL14.EGL_NO_SURFACE || orientationChanged) {
                recreatePreviewEglSurface(previewSurface, width, height)
            } else {
                previewWidth = width.coerceAtLeast(1)
                previewHeight = height.coerceAtLeast(1)
            }
            notifyViewportIfChanged(computeViewportRect(currentDesiredAngle()))
        }
    }

    fun configureCameraSurface(width: Int, height: Int, sensorOrient: Int, onSurfaceReady: (Surface) -> Unit) {
        glHandler.post {
            if (isReleased.get()) return@post
            sensorWidth = width.coerceAtLeast(1)
            sensorHeight = height.coerceAtLeast(1)
            sensorOrientation = sensorOrient
            val st = surfaceTexture ?: return@post
            st.setDefaultBufferSize(sensorWidth, sensorHeight)
            try { cameraInputSurface?.release() } catch (_: Exception) {}
            val freshSurface = Surface(st)
            cameraInputSurface = freshSurface
            notifyViewportIfChanged(computeViewportRect(currentDesiredAngle()))
            onSurfaceReady(freshSurface)
        }
    }

    private fun recreatePreviewEglSurface(previewSurface: Surface, fallbackW: Int, fallbackH: Int) {
        destroyPreviewSurface()
        val surfaceAttrs = intArrayOf(EGL14.EGL_NONE)
        previewEglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, previewSurface, surfaceAttrs, 0)
        EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)
        val realW = queryEglSurfaceDim(previewEglSurface, EGL14.EGL_WIDTH)
        val realH = queryEglSurfaceDim(previewEglSurface, EGL14.EGL_HEIGHT)
        previewWidth = (if (realW > 0) realW else fallbackW).coerceAtLeast(1)
        previewHeight = (if (realH > 0) realH else fallbackH).coerceAtLeast(1)
    }

    private fun queryEglSurfaceDim(surface: EGLSurface, attr: Int): Int {
        if (eglDisplay == EGL14.EGL_NO_DISPLAY || surface == EGL14.EGL_NO_SURFACE) return 0
        EGL14.eglQuerySurface(eglDisplay, surface, attr, eglDimTmp, 0)
        return eglDimTmp[0]
    }

    fun attachEncoderSurface(surface: Surface, width: Int, height: Int, onFrameSent: () -> Unit) {
        glHandler.post {
            detachEncoderSurfaceInternal()
            encoderWidth = width
            encoderHeight = height
            onFrameEncodedCallback = onFrameSent
            if (eglDisplay != EGL14.EGL_NO_DISPLAY && eglConfig != null) {
                val attrs = intArrayOf(EGL14.EGL_NONE)
                encoderEglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, attrs, 0)
            }
        }
    }

    fun detachEncoderSurface() {
        glHandler.post {
            detachEncoderSurfaceInternal()
        }
    }

    private fun detachEncoderSurfaceInternal() {
        onFrameEncodedCallback = null
        if (encoderEglSurface != EGL14.EGL_NO_SURFACE && eglDisplay != EGL14.EGL_NO_DISPLAY) {
            if (previewEglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)
            }
            EGL14.eglDestroySurface(eglDisplay, encoderEglSurface)
            encoderEglSurface = EGL14.EGL_NO_SURFACE
        }
    }

    private fun currentDesiredAngle(): Int {
        val displayDeg = displayRotationProvider()
        return ((sensorOrientation - displayDeg) % 360 + 360) % 360
    }

    private fun detectStRotationDeg(m: FloatArray): Int {
        val det = m[0] * m[5] - m[4] * m[1]
        return if (det < 0f) {
            when {
                m[0] > 0.5f && m[5] < -0.5f -> 0
                m[1] < -0.5f && m[4] < -0.5f -> 90
                m[0] < -0.5f && m[5] > 0.5f -> 180
                m[1] > 0.5f && m[4] > 0.5f -> 270
                else -> 0
            }
        } else {
            when {
                m[0] > 0.5f && m[5] > 0.5f -> 0
                m[1] > 0.5f && m[4] < -0.5f -> 90
                m[0] < -0.5f && m[5] < -0.5f -> 180
                m[1] < -0.5f && m[4] > 0.5f -> 270
                else -> 0
            }
        }
    }

    private fun buildFinalTexMatrix(desiredAngle: Int): FloatArray {
        val stAngle = detectStRotationDeg(stMatrix)
        val deltaDeg = ((desiredAngle - stAngle) % 360 + 360) % 360
        if (deltaDeg == 0) {
            System.arraycopy(stMatrix, 0, finalTexMatrix, 0, 16)
            return finalTexMatrix
        }
        Matrix.setIdentityM(rotMatrix, 0)
        Matrix.translateM(rotMatrix, 0, 0.5f, 0.5f, 0f)
        Matrix.rotateM(rotMatrix, 0, deltaDeg.toFloat(), 0f, 0f, 1f)
        Matrix.translateM(rotMatrix, 0, -0.5f, -0.5f, 0f)
        Matrix.multiplyMM(finalTexMatrix, 0, stMatrix, 0, rotMatrix, 0)
        return finalTexMatrix
    }

    private fun computeViewportRect(desiredAngle: Int): Rect {
        val swapDims = (desiredAngle == 90 || desiredAngle == 270)
        val effW = if (swapDims) sensorHeight else sensorWidth
        val effH = if (swapDims) sensorWidth else sensorHeight
        val sensorAspect = effW.toFloat() / effH.toFloat()

        var drawH = previewHeight
        var drawW = (drawH * sensorAspect).roundToInt()
        if (drawW > previewWidth) {
            drawW = previewWidth
            drawH = (drawW / sensorAspect).roundToInt()
        }
        val left = (previewWidth - drawW) / 2
        val top = (previewHeight - drawH) / 2
        return Rect(left, top, left + drawW, top + drawH)
    }

    private fun notifyViewportIfChanged(vp: Rect) {
        if (vp != lastNotifiedViewport) {
            lastNotifiedViewport = Rect(vp)
            onViewportChanged(vp)
        }
    }

    private fun renderFrame() {
        if (isReleased.get() || previewEglSurface == EGL14.EGL_NO_SURFACE) return
        val st = surfaceTexture ?: return

        EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)

        val realW = queryEglSurfaceDim(previewEglSurface, EGL14.EGL_WIDTH)
        val realH = queryEglSurfaceDim(previewEglSurface, EGL14.EGL_HEIGHT)
        if (realW > 0 && realH > 0 && (realW != previewWidth || realH != previewHeight)) {
            previewWidth = realW
            previewHeight = realH
        }

        st.updateTexImage()
        st.getTransformMatrix(stMatrix)
        val timestampNs = st.timestamp
        val state = stateProvider()

        val displayDeg = displayRotationProvider()
        val desiredAngle = ((sensorOrientation - displayDeg) % 360 + 360) % 360
        val previewTexMat = buildFinalTexMatrix(desiredAngle)
        val vp = computeViewportRect(desiredAngle)
        notifyViewportIfChanged(vp)

        // PASS 1: Preview Surface (exact 1:1 orientation & aspect ratio, black pillarboxes)
        GLES30.glViewport(0, 0, previewWidth, previewHeight)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        val glBottom = previewHeight - vp.bottom
        GLES30.glViewport(vp.left, glBottom, vp.width(), vp.height())
        drawQuad(state, isPreview = 1, vp.width(), vp.height(), previewTexMat)

        frameCounter++
        if (frameCounter % 4 == 0 && vp.width() >= histSampleW && vp.height() >= histSampleH) {
            sampleHistogram(vp.left, glBottom, vp.width(), vp.height())
        }

        EGL14.eglSwapBuffers(eglDisplay, previewEglSurface)

        // PASS 2: Video Encoder Surface (pure Log / Rec.709, upright landscape, zero overlays)
        if (encoderEglSurface != EGL14.EGL_NO_SURFACE) {
            val encDisplayDeg = if (displayDeg == 270) 270 else 90
            val encDesiredAngle = ((sensorOrientation - encDisplayDeg) % 360 + 360) % 360
            val encTexMat = buildFinalTexMatrix(encDesiredAngle)

            EGL14.eglMakeCurrent(eglDisplay, encoderEglSurface, encoderEglSurface, eglContext)
            GLES30.glViewport(0, 0, encoderWidth, encoderHeight)
            drawQuad(state, isPreview = 0, encoderWidth, encoderHeight, encTexMat)
            EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderEglSurface, timestampNs)
            EGL14.eglSwapBuffers(eglDisplay, encoderEglSurface)
            onFrameEncodedCallback?.invoke()
            EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)
        }
    }

    private fun drawQuad(state: CameraState, isPreview: Int, w: Int, h: Int, texMatrix: FloatArray) {
        GLES30.glUseProgram(program)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)

        GLES30.glUniformMatrix4fv(uTexMatrixLoc, 1, false, texMatrix, 0)
        GLES30.glUniform1i(uLogProfileLoc, state.colorProfile.shaderIndex)
        GLES30.glUniform1i(uIsPreviewLoc, isPreview)
        GLES30.glUniform1i(uMonitorAssistLoc, state.monitorAssist.shaderIndex)
        GLES30.glUniform1i(uFalseColorLoc, if (state.falseColor) 1 else 0)
        GLES30.glUniform1i(uZebrasLoc, state.zebraMode)
        GLES30.glUniform1i(uPeakingLoc, if (state.focusPeaking) 1 else 0)
        GLES30.glUniform2f(uTexelSizeLoc, 1f / w.coerceAtLeast(1), 1f / h.coerceAtLeast(1))

        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, vertexData)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 0, texCoordData)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(0)
        GLES30.glDisableVertexAttribArray(1)
    }

    private fun sampleHistogram(vpLeft: Int, vpBottom: Int, vpW: Int, vpH: Int) {
        val sampleX = vpLeft + (vpW - histSampleW) / 2
        val sampleY = vpBottom + (vpH - histSampleH) / 2
        histBuffer.position(0)
        GLES30.glReadPixels(sampleX, sampleY, histSampleW, histSampleH, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, histBuffer)
        val bins = IntArray(64)
        val total = histSampleW * histSampleH
        for (i in 0 until total) {
            val base = i * 4
            val r = histBuffer.get(base).toInt() and 0xFF
            val g = histBuffer.get(base + 1).toInt() and 0xFF
            val b = histBuffer.get(base + 2).toInt() and 0xFF
            val luma = (0.2126f * r + 0.7152f * g + 0.0722f * b) / 255f
            val idx = (luma * 63f).toInt().coerceIn(0, 63)
            bins[idx]++
        }
        onHistogramReady(bins)
    }

    private fun setupEglIfNeeded() {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) return
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        EGL14.eglInitialize(eglDisplay, version, 0, version, 1)

        val attribList = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0)
        eglConfig = configs[0]

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
    }

    private fun buildProgram(vsSrc: String, fsSrc: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vsSrc)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fsSrc)
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        return shader
    }

    private fun destroyPreviewSurface() {
        if (previewEglSurface != EGL14.EGL_NO_SURFACE && eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(eglDisplay, previewEglSurface)
            previewEglSurface = EGL14.EGL_NO_SURFACE
        }
    }

    fun release() {
        if (!isReleased.compareAndSet(false, true)) return
        glHandler.post {
            detachEncoderSurfaceInternal()
            destroyPreviewSurface()
            cameraInputSurface?.release()
            surfaceTexture?.release()
            if (program != 0) GLES30.glDeleteProgram(program)
            if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) EGL14.eglTerminate(eglDisplay)
            glThread.quitSafely()
        }
    }
}
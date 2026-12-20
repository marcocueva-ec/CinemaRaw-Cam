package com.cinemarawcam

import android.graphics.Bitmap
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
import android.os.Process
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

class GlCinemaRenderer(
    private val stateProvider: () -> CameraState,
    private val displayRotationProvider: () -> Int,
    private val histogramVisibleProvider: () -> Boolean,
    private val onHistogramReady: (IntArray) -> Unit,
    private val onViewportChanged: (Rect) -> Unit
) {
    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142
    }

    private val glThread = HandlerThread("CinemaRawGL", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
    private val glHandler = Handler(glThread.looper)

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var previewEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var program = 0
    private var oesTexId = 0
    private var histFbo = 0
    private var histTex = 0
    private var surfaceTexture: SurfaceTexture? = null
    private var cameraInputSurface: Surface? = null

    private var previewWidth = 1280
    private var previewHeight = 720
    private var sensorWidth = 1920
    private var sensorHeight = 1080
    private var sensorOrientation = 90
    private var encoderWidth = 1920
    private var encoderHeight = 1080
    @Volatile private var lockedEncoderDisplayDeg: Int? = null
    private var lastNotifiedViewport = Rect()

    private var encoderBaseTimestampNs = -1L
    private var lastEncoderTimestampNs = -1L

    private val stMatrix = FloatArray(16)
    private val rotMatrix = FloatArray(16)
    private val finalTexMatrix = FloatArray(16)
    private val eglDimTmp = IntArray(1)
    private val isReleased = AtomicBoolean(false)
    private var frameCounter = 0
    private var onFrameEncodedCallback: ((Long) -> Unit)? = null
    @Volatile private var pendingStillCallback: ((Bitmap?) -> Unit)? = null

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
    private var uLut709Loc = -1
    private var uFalseColorLoc = -1
    private var uZebrasLoc = -1
    private var uPeakingLoc = -1
    private var uWbABLoc = -1
    private var uWbGMLoc = -1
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
                uLut709Loc = GLES30.glGetUniformLocation(program, "uLut709")
                uFalseColorLoc = GLES30.glGetUniformLocation(program, "uFalseColor")
                uZebrasLoc = GLES30.glGetUniformLocation(program, "uZebras")
                uPeakingLoc = GLES30.glGetUniformLocation(program, "uPeaking")
                uWbABLoc = GLES30.glGetUniformLocation(program, "uWbAB")
                uWbGMLoc = GLES30.glGetUniformLocation(program, "uWbGM")
                uTexelSizeLoc = GLES30.glGetUniformLocation(program, "uTexelSize")

                val textures = IntArray(1)
                GLES30.glGenTextures(1, textures, 0)
                oesTexId = textures[0]
                GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
                GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
                GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
                GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
                GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

                setupHistogramFbo()

                surfaceTexture = SurfaceTexture(oesTexId).apply {
                    setDefaultBufferSize(sensorWidth, sensorHeight)
                    setOnFrameAvailableListener({ renderFrame() }, glHandler)
                }
            }

            notifyViewportIfChanged(computeViewportRect(currentDesiredAngle()))
            onReady()
        }
    }

    fun captureStill(onCaptured: (Bitmap?) -> Unit) {
        if (isReleased.get()) {
            onCaptured(null)
            return
        }
        pendingStillCallback = onCaptured
    }

    private fun setupHistogramFbo() {
        val texArr = IntArray(1)
        GLES30.glGenTextures(1, texArr, 0)
        histTex = texArr[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, histTex)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA,
            histSampleW, histSampleH, 0,
            GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null
        )
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)

        val fboArr = IntArray(1)
        GLES30.glGenFramebuffers(1, fboArr, 0)
        histFbo = fboArr[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, histFbo)
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
            GLES30.GL_TEXTURE_2D, histTex, 0
        )
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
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
        EGL14.eglSwapInterval(eglDisplay, 0)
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

    fun attachEncoderSurface(surface: Surface, width: Int, height: Int, lockedDisplayDeg: Int = 90, onFrameSent: (Long) -> Unit) {
        glHandler.post {
            detachEncoderSurfaceInternal()
            encoderWidth = width
            encoderHeight = height
            lockedEncoderDisplayDeg = lockedDisplayDeg
            encoderBaseTimestampNs = -1L
            lastEncoderTimestampNs = -1L
            onFrameEncodedCallback = onFrameSent
            if (eglDisplay != EGL14.EGL_NO_DISPLAY && eglConfig != null) {
                val attrs = intArrayOf(EGL14.EGL_NONE)
                encoderEglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, attrs, 0)
                if (encoderEglSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglMakeCurrent(eglDisplay, encoderEglSurface, encoderEglSurface, eglContext)
                    EGL14.eglSwapInterval(eglDisplay, 0)
                    if (previewEglSurface != EGL14.EGL_NO_SURFACE) {
                        EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)
                    }
                }
            }
        }
    }

    fun detachEncoderSurface() {
        if (isReleased.get()) return
        if (Thread.currentThread() == glThread) {
            detachEncoderSurfaceInternal()
            return
        }
        val latch = CountDownLatch(1)
        val posted = glHandler.post {
            detachEncoderSurfaceInternal()
            latch.countDown()
        }
        if (posted) {
            try { latch.await(500, TimeUnit.MILLISECONDS) } catch (_: Exception) {}
        }
    }

    private fun detachEncoderSurfaceInternal() {
        onFrameEncodedCallback = null
        lockedEncoderDisplayDeg = null
        encoderBaseTimestampNs = -1L
        lastEncoderTimestampNs = -1L
        if (encoderEglSurface != EGL14.EGL_NO_SURFACE && eglDisplay != EGL14.EGL_NO_DISPLAY) {
            if (previewEglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)
            } else {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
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
        st.updateTexImage()
        st.getTransformMatrix(stMatrix)
        val timestampNs = st.timestamp
        val state = stateProvider()

        val displayDeg = displayRotationProvider()
        val desiredAngle = ((sensorOrientation - displayDeg) % 360 + 360) % 360
        val previewTexMat = buildFinalTexMatrix(desiredAngle)
        val vp = computeViewportRect(desiredAngle)
        notifyViewportIfChanged(vp)

        // PASS 1: Video Encoder Surface FIRST with frame-budget measurement
        val recordingNow = encoderEglSurface != EGL14.EGL_NO_SURFACE
        var encElapsedMs = 0L
        if (recordingNow) {
            val encStartNs = System.nanoTime()
            val encDisplayDeg = lockedEncoderDisplayDeg ?: displayDeg
            val encDesiredAngle = ((sensorOrientation - encDisplayDeg) % 360 + 360) % 360
            val encTexMat = buildFinalTexMatrix(encDesiredAngle)

            if (encoderBaseTimestampNs < 0L) {
                encoderBaseTimestampNs = timestampNs
            }
            var relTsNs = (timestampNs - encoderBaseTimestampNs).coerceAtLeast(0L)
            if (lastEncoderTimestampNs >= 0L && relTsNs <= lastEncoderTimestampNs) {
                relTsNs = lastEncoderTimestampNs + 1_000_000L
            }
            lastEncoderTimestampNs = relTsNs

            EGL14.eglMakeCurrent(eglDisplay, encoderEglSurface, encoderEglSurface, eglContext)
            GLES30.glViewport(0, 0, encoderWidth, encoderHeight)
            drawQuad(state, isPreview = 0, encoderWidth, encoderHeight, encTexMat)
            EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderEglSurface, relTsNs)
            EGL14.eglSwapBuffers(eglDisplay, encoderEglSurface)
            onFrameEncodedCallback?.invoke(timestampNs)
            EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)
            encElapsedMs = (System.nanoTime() - encStartNs) / 1_000_000L
        }

        // PASS 2: Preview Surface (during 4K >=30fps REC, halve preview rate so GPU locks 30fps encoder at 0 DF)
        val isHeavy4k30 = recordingNow && maxOf(encoderWidth, encoderHeight) >= 3840 && state.fps >= 30
        val frameBudgetMs = (1000L / state.fps.coerceAtLeast(1)) - 14L
        val skipPreviewToSaveFrame = (isHeavy4k30 && (frameCounter and 1) == 1) ||
            (recordingNow && encElapsedMs > frameBudgetMs && (frameCounter and 1) == 1)
        if (!skipPreviewToSaveFrame) {
            GLES30.glViewport(0, 0, previewWidth, previewHeight)
            GLES30.glClearColor(0f, 0f, 0f, 1f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

            val glBottom = previewHeight - vp.bottom
            GLES30.glViewport(vp.left, glBottom, vp.width(), vp.height())
            drawQuad(state, isPreview = 1, vp.width(), vp.height(), previewTexMat)
            EGL14.eglSwapBuffers(eglDisplay, previewEglSurface)
        }

        // PASS 3: Optional Still PNG capture (clean frame without HUD/overlays, portrait or landscape)
        val stillCb = pendingStillCallback
        if (stillCb != null) {
            pendingStillCallback = null
            val stillAngle = ((sensorOrientation - displayDeg) % 360 + 360) % 360
            val stillTexMat = buildFinalTexMatrix(stillAngle)
            val swapStill = (stillAngle == 90 || stillAngle == 270)
            val bmp = renderStillBitmap(state, stillTexMat, swapStill)
            stillCb(bmp)
        }

        // PASS 4: Histogram FBO (PAUSED during recording)
        frameCounter++
        if (!recordingNow && histogramVisibleProvider() && frameCounter % 10 == 0) {
            sampleHistogramFbo(state, previewTexMat)
        }
    }

    private fun renderStillBitmap(state: CameraState, texMatrix: FloatArray, swapDims: Boolean = false): Bitmap? {
        val baseW = if (swapDims) sensorHeight else sensorWidth
        val baseH = if (swapDims) sensorWidth else sensorHeight
        val capW = if (baseW >= baseH) {
            baseW.coerceAtMost(1920)
        } else {
            ((baseW.toFloat() * baseH.coerceAtMost(1920).toFloat()) / baseH.coerceAtLeast(1).toFloat())
                .roundToInt().coerceAtLeast(2)
        }
        val capH = if (baseW >= baseH) {
            ((capW.toFloat() * baseH.toFloat()) / baseW.coerceAtLeast(1).toFloat())
                .roundToInt().coerceAtLeast(2)
        } else {
            baseH.coerceAtMost(1920)
        }

        val texArr = IntArray(1)
        val fboArr = IntArray(1)
        return try {
            GLES30.glGenTextures(1, texArr, 0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texArr[0])
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA,
                capW, capH, 0,
                GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null
            )
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)

            GLES30.glGenFramebuffers(1, fboArr, 0)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboArr[0])
            GLES30.glFramebufferTexture2D(
                GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
                GLES30.GL_TEXTURE_2D, texArr[0], 0
            )
            GLES30.glViewport(0, 0, capW, capH)
            drawQuad(state, isPreview = 2, capW, capH, texMatrix)

            val raw = ByteBuffer.allocateDirect(capW * capH * 4).order(ByteOrder.nativeOrder())
            GLES30.glReadPixels(0, 0, capW, capH, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, raw)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)

            val rowBytes = capW * 4
            val flipped = ByteBuffer.allocateDirect(capW * capH * 4).order(ByteOrder.nativeOrder())
            val rowBuf = ByteArray(rowBytes)
            for (y in 0 until capH) {
                raw.position((capH - 1 - y) * rowBytes)
                raw.get(rowBuf)
                flipped.put(rowBuf)
            }
            flipped.position(0)
            val bmp = Bitmap.createBitmap(capW, capH, Bitmap.Config.ARGB_8888)
            bmp.copyPixelsFromBuffer(flipped)
            bmp
        } catch (_: Exception) {
            null
        } finally {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            if (fboArr[0] != 0) GLES30.glDeleteFramebuffers(1, fboArr, 0)
            if (texArr[0] != 0) GLES30.glDeleteTextures(1, texArr, 0)
        }
    }

    private fun drawQuad(state: CameraState, isPreview: Int, w: Int, h: Int, texMatrix: FloatArray) {
        GLES30.glUseProgram(program)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)

        GLES30.glUniformMatrix4fv(uTexMatrixLoc, 1, false, texMatrix, 0)
        GLES30.glUniform1i(uLogProfileLoc, state.colorProfile.shaderIndex)
        GLES30.glUniform1i(uIsPreviewLoc, isPreview)
        GLES30.glUniform1i(uLut709Loc, if (state.lut709) 1 else 0)
        GLES30.glUniform1i(uFalseColorLoc, if (state.falseColor) 1 else 0)
        GLES30.glUniform1i(uZebrasLoc, state.zebraMode)
        GLES30.glUniform1i(uPeakingLoc, if (state.focusPeaking || state.mfPeakingAssist) 1 else 0)
        GLES30.glUniform1f(uWbABLoc, state.wbAB.toFloat())
        GLES30.glUniform1f(uWbGMLoc, state.wbGM.toFloat())
        GLES30.glUniform2f(uTexelSizeLoc, 1f / w.coerceAtLeast(1), 1f / h.coerceAtLeast(1))

        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, vertexData)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 0, texCoordData)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(0)
        GLES30.glDisableVertexAttribArray(1)
    }

    private fun sampleHistogramFbo(state: CameraState, texMatrix: FloatArray) {
        if (histFbo == 0) return
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, histFbo)
        GLES30.glViewport(0, 0, histSampleW, histSampleH)
        drawQuad(state, isPreview = 0, histSampleW, histSampleH, texMatrix)
        histBuffer.position(0)
        GLES30.glReadPixels(0, 0, histSampleW, histSampleH, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, histBuffer)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)

        val bins = IntArray(64)
        val totalPixels = histSampleW * histSampleH
        for (i in 0 until totalPixels) {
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
            if (histFbo != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(histFbo), 0)
            if (histTex != 0) GLES30.glDeleteTextures(1, intArrayOf(histTex), 0)
            cameraInputSurface?.release()
            surfaceTexture?.release()
            if (program != 0) GLES30.glDeleteProgram(program)
            if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) EGL14.eglTerminate(eglDisplay)
            glThread.quitSafely()
        }
    }
}
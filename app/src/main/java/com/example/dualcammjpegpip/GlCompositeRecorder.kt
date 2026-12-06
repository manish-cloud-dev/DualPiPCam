package com.example.dualcammjpegpip

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class GlCompositeRecorder(
    private val previewSurfaceTexture: SurfaceTexture,
    private val previewWidth: Int,
    private val previewHeight: Int
) {
    private val glThread = HandlerThread("GlCompositorThread").apply { start() }
    private val glHandler = Handler(glThread.looper)

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var previewEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var oesProgram = 0
    private var pipProgram = 0
    private var cameraTexId = 0
    private var pipTexId = 0

    var cameraSurfaceTexture: SurfaceTexture? = null
        private set
    private var cameraSurface: Surface? = null

    private val stMatrix = FloatArray(16)
    private val pendingPipBitmap = AtomicReference<Bitmap?>(null)
    private var hasPipFrame = false

    @Volatile var pipLeftNdc = 0.24f
    @Volatile var pipBottomNdc = 0.24f
    @Volatile var pipWidthNdc = 0.68f
    @Volatile var pipHeightNdc = 0.48f
    @Volatile private var pipAspect = 1.4f

    private val isRecording = AtomicBoolean(false)
    private var videoEncoder: MediaCodec? = null
    private var audioEncoder: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var mediaMuxer: MediaMuxer? = null
    private var encoderInputSurface: Surface? = null
    private var audioThread: Thread? = null

    private val muxerLock = Any()
    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private var muxerStarted = false
    private var recordStartTimeNs = 0L

    private val fullQuadBuffer: FloatBuffer = createFloatBuffer(
        floatArrayOf(-1f, -1f, 0f, 0f, 1f, -1f, 1f, 0f, -1f, 1f, 0f, 1f, 1f, 1f, 1f, 1f)
    )

    fun initialize(onCameraSurfaceReady: (Surface) -> Unit) {
        glHandler.post {
            initEgl()
            initShadersAndTextures()
            cameraSurfaceTexture = SurfaceTexture(cameraTexId).apply {
                setDefaultBufferSize(1280, 720)
                setOnFrameAvailableListener({ renderFrame(forcePipOnly = false) }, glHandler)
            }
            cameraSurface = Surface(cameraSurfaceTexture)
            onCameraSurfaceReady(cameraSurface!!)
        }
    }

    fun updatePipBitmap(bitmap: Bitmap) {
        pendingPipBitmap.set(bitmap)
        glHandler.post { renderFrame(forcePipOnly = true) }
    }

    fun setPipNormalizedBounds(leftFraction: Float, topFraction: Float, widthFraction: Float, heightFraction: Float) {
        pipWidthNdc = widthFraction * 2f
        pipHeightNdc = heightFraction * 2f
        pipLeftNdc = (leftFraction * 2f) - 1f
        pipBottomNdc = 1f - ((topFraction + heightFraction) * 2f)
        pipAspect = (widthFraction * previewWidth).coerceAtLeast(1f) /
            (heightFraction * previewHeight).coerceAtLeast(1f)
        glHandler.post { renderFrame(forcePipOnly = true) }
    }

    private fun initEgl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        EGL14.eglInitialize(eglDisplay, version, 0, version, 1)

        val attribList = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, 0x3142, 1, EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, IntArray(1), 0)
        eglConfig = configs[0]

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        previewEglSurface = EGL14.eglCreateWindowSurface(
            eglDisplay, eglConfig, previewSurfaceTexture, intArrayOf(EGL14.EGL_NONE), 0
        )
        EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)
    }

    private fun initShadersAndTextures() {
        val vs = """
            attribute vec4 aPos;
            attribute vec2 aTex;
            uniform mat4 uTexMatrix;
            varying vec2 vTex;
            varying vec2 vRawUv;
            void main() {
                gl_Position = aPos;
                vRawUv = aTex;
                vTex = (uTexMatrix * vec4(aTex, 0.0, 1.0)).xy;
            }
        """.trimIndent()

        val fsOes = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTex;
            uniform samplerExternalOES sTex;
            void main() { gl_FragColor = texture2D(sTex, vTex); }
        """.trimIndent()

        val fsPipRounded = """
            precision mediump float;
            varying vec2 vTex;
            varying vec2 vRawUv;
            uniform sampler2D sTex;
            uniform float uAspect;
            void main() {
                vec2 p = (vRawUv - 0.5) * vec2(uAspect, 1.0);
                vec2 halfBox = vec2(0.5 * uAspect, 0.5) - vec2(0.08);
                vec2 d = abs(p) - halfBox;
                float dist = length(max(d, 0.0)) + min(max(d.x, d.y), 0.0) - 0.08;
                if (dist > 0.0) discard;
                vec4 videoColor = texture2D(sTex, vTex);
                vec4 borderColor = vec4(0.22, 0.74, 0.97, 1.0);
                float borderMask = smoothstep(-0.022, -0.012, dist);
                gl_FragColor = mix(videoColor, borderColor, borderMask);
            }
        """.trimIndent()

        oesProgram = buildProgram(vs, fsOes)
        pipProgram = buildProgram(vs, fsPipRounded)

        val textures = IntArray(2)
        GLES20.glGenTextures(2, textures, 0)
        cameraTexId = textures[0]
        pipTexId = textures[1]

        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pipTexId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
    }
    private fun renderFrame(forcePipOnly: Boolean = false) {
        val camSt = cameraSurfaceTexture ?: return
        if (!forcePipOnly) {
            runCatching {
                camSt.updateTexImage()
                camSt.getTransformMatrix(stMatrix)
            }
        }

        pendingPipBitmap.getAndSet(null)?.let { bmp ->
            if (!bmp.isRecycled) {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pipTexId)
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
                hasPipFrame = true
            }
        }

        // 1. Render to Preview Surface
        EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)
        GLES20.glViewport(0, 0, previewWidth, previewHeight)
        drawScene()
        EGL14.eglSwapBuffers(eglDisplay, previewEglSurface)

        // 2. Render to Video Encoder Surface if recording
        if (isRecording.get() && encoderEglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(eglDisplay, encoderEglSurface, encoderEglSurface, eglContext)
            GLES20.glViewport(0, 0, 720, 1280)
            drawScene()
            val ptsNs = System.nanoTime() - recordStartTimeNs
            EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderEglSurface, ptsNs)
            EGL14.eglSwapBuffers(eglDisplay, encoderEglSurface)
            drainEncoder(videoEncoder, false)
        }
    }

    private fun drawScene() {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        // Full-Screen Device Camera
        drawQuad(oesProgram, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexId, fullQuadBuffer, stMatrix, null)

        // Rounded-Corner + Bordered PiP Overlay
        if (hasPipFrame) {
            val l = pipLeftNdc
            val b = pipBottomNdc
            val r = l + pipWidthNdc
            val t = b + pipHeightNdc
            val pipBuffer = createFloatBuffer(
                floatArrayOf(l, b, 0f, 1f, r, b, 1f, 1f, l, t, 0f, 0f, r, t, 1f, 0f)
            )
            val identity = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
            drawQuad(pipProgram, GLES20.GL_TEXTURE_2D, pipTexId, pipBuffer, identity, pipAspect)
        }
    }

    private fun drawQuad(
        program: Int,
        target: Int,
        texId: Int,
        buffer: FloatBuffer,
        matrix: FloatArray,
        aspect: Float?
    ) {
        GLES20.glUseProgram(program)
        val aPos = GLES20.glGetAttribLocation(program, "aPos")
        val aTex = GLES20.glGetAttribLocation(program, "aTex")
        val uMat = GLES20.glGetUniformLocation(program, "uTexMatrix")

        if (aspect != null) {
            val uAspect = GLES20.glGetUniformLocation(program, "uAspect")
            GLES20.glUniform1f(uAspect, aspect)
        }

        buffer.position(0)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, buffer)
        GLES20.glEnableVertexAttribArray(aPos)

        buffer.position(2)
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, buffer)
        GLES20.glEnableVertexAttribArray(aTex)

        GLES20.glUniformMatrix4fv(uMat, 1, false, matrix, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(target, texId)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    @SuppressLint("MissingPermission")
    fun startRecording(outputFile: File) {
        glHandler.post {
            if (isRecording.get()) return@post
            videoTrackIndex = -1
            audioTrackIndex = -1
            muxerStarted = false
            recordStartTimeNs = System.nanoTime()

            val vFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 720, 1280).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            videoEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
                configure(vFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                encoderInputSurface = createInputSurface()
                start()
            }

            val aFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 44100, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 96000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            audioEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                configure(aFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }

            mediaMuxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            encoderEglSurface = EGL14.eglCreateWindowSurface(
                eglDisplay, eglConfig, encoderInputSurface, intArrayOf(EGL14.EGL_NONE), 0
            )
            isRecording.set(true)
            startAudioLoop()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startAudioLoop() {
        val sampleRate = 44100
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        audioRecord = AudioRecord(
            MediaRecorder.AudioSource.MIC, sampleRate,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 2
        ).apply { startRecording() }

        audioThread = Thread {
            val pcmBuf = ByteArray(2048)
            while (isRecording.get()) {
                val read = audioRecord?.read(pcmBuf, 0, pcmBuf.size) ?: 0
                if (read > 0) {
                    val enc = audioEncoder ?: break
                    val inIdx = enc.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        enc.getInputBuffer(inIdx)?.apply { clear(); put(pcmBuf, 0, read) }
                        val ptsUs = (System.nanoTime() - recordStartTimeNs) / 1000L
                        enc.queueInputBuffer(inIdx, 0, read, ptsUs, 0)
                    }
                    drainEncoder(enc, true)
                }
            }
        }.apply { start() }
    }

    private fun drainEncoder(encoder: MediaCodec?, isAudio: Boolean) {
        val enc = encoder ?: return
        val info = MediaCodec.BufferInfo()
        while (true) {
            val outIdx = enc.dequeueOutputBuffer(info, 0)
            if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) break
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                synchronized(muxerLock) {
                    if (isAudio) audioTrackIndex = mediaMuxer!!.addTrack(enc.outputFormat)
                    else videoTrackIndex = mediaMuxer!!.addTrack(enc.outputFormat)
                    if (videoTrackIndex >= 0 && audioTrackIndex >= 0 && !muxerStarted) {
                        mediaMuxer!!.start()
                        muxerStarted = true
                    }
                }
            } else if (outIdx >= 0) {
                val data = enc.getOutputBuffer(outIdx)
                if (data != null && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0) {
                    synchronized(muxerLock) {
                        if (muxerStarted) {
                            data.position(info.offset)
                            data.limit(info.offset + info.size)
                            val track = if (isAudio) audioTrackIndex else videoTrackIndex
                            mediaMuxer?.writeSampleData(track, data, info)
                        }
                    }
                }
                enc.releaseOutputBuffer(outIdx, false)
            }
        }
    }

    fun stopRecording(onSaved: () -> Unit) {
        glHandler.post {
            if (!isRecording.getAndSet(false)) return@post
            audioThread?.join(500)
            audioRecord?.stop(); audioRecord?.release(); audioRecord = null

            drainEncoder(videoEncoder, false)
            drainEncoder(audioEncoder, true)

            videoEncoder?.stop(); videoEncoder?.release(); videoEncoder = null
            audioEncoder?.stop(); audioEncoder?.release(); audioEncoder = null

            if (encoderEglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, encoderEglSurface)
                encoderEglSurface = EGL14.EGL_NO_SURFACE
            }
            encoderInputSurface?.release(); encoderInputSurface = null

            synchronized(muxerLock) {
                if (muxerStarted) runCatching { mediaMuxer?.stop() }
                runCatching { mediaMuxer?.release() }
                mediaMuxer = null
                muxerStarted = false
            }
            onSaved()
        }
    }

    fun release() {
        stopRecording {}
        glHandler.post {
            cameraSurface?.release()
            cameraSurfaceTexture?.release()
            if (previewEglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, previewEglSurface)
            if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
            EGL14.eglTerminate(eglDisplay)
            glThread.quitSafely()
        }
    }

    private fun buildProgram(vsSrc: String, fsSrc: String): Int {
        val vs = GLES20.glCreateShader(GLES20.GL_VERTEX_SHADER).also {
            GLES20.glShaderSource(it, vsSrc); GLES20.glCompileShader(it)
        }
        val fs = GLES20.glCreateShader(GLES20.GL_FRAGMENT_SHADER).also {
            GLES20.glShaderSource(it, fsSrc); GLES20.glCompileShader(it)
}
return GLES20.glCreateProgram().also {
GLES20.glAttachShader(it, vs); GLES20.glAttachShader(it, fs); GLES20.glLinkProgram(it)
}
}
private fun createFloatBuffer(coords: FloatArray): FloatBuffer =
ByteBuffer.allocateDirect(coords.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
put(coords); position(0)
}
}

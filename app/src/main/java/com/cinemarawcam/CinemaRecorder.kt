package com.cinemarawcam

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Size
import android.view.Surface
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

class CinemaRecorder(
    private val context: Context,
    private val onVuLevel: (Float, Float) -> Unit,
    private val onDroppedFrames: (Int) -> Unit,
    private val onBitDepthActual: (Boolean) -> Unit
) {
    private var videoCodec: MediaCodec? = null
    private var audioCodec: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var muxer: MediaMuxer? = null
    private var pfd: ParcelFileDescriptor? = null
    private var outputUri: Uri? = null

    private val isRecording = AtomicBoolean(false)
    private val isMonitorAudioRunning = AtomicBoolean(false)
    private val muxerLock = Any()

    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private var muxerStarted = false

    @Volatile var audioMuted: Boolean = false
    @Volatile var audioGainDb: Int = 0
    @Volatile var preferredDevice: AudioDeviceInfo? = null

    private var lastFrameMs = 0L
    private var expectedFrameIntervalMs = 42L
    private var droppedCount = 0

    @Volatile private var monitorAudioRecord: AudioRecord? = null

    @SuppressLint("MissingPermission")
    fun startAudioMonitor() {
        if (!isMonitorAudioRunning.compareAndSet(false, true)) return
        thread(name = "AudioVuMonitor") {
            val sampleRate = 48000
            val channelCfg = AudioFormat.CHANNEL_IN_STEREO
            val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelCfg, AudioFormat.ENCODING_PCM_16BIT)
                .coerceAtLeast(4096)
            val rec = try {
                AudioRecord(
                    MediaRecorder.AudioSource.CAMCORDER,
                    sampleRate,
                    channelCfg,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf
                )
            } catch (_: Exception) {
                isMonitorAudioRunning.set(false)
                return@thread
            }
            preferredDevice?.let { rec.preferredDevice = it }
            monitorAudioRecord = rec
            try {
                rec.startRecording()
                val pcm = ShortArray(minBuf / 2)
                while (isMonitorAudioRunning.get()) {
                    if (isRecording.get()) {
                        Thread.sleep(50)
                        continue
                    }
                    preferredDevice?.let {
                        if (rec.preferredDevice != it) rec.preferredDevice = it
                    }
                    val read = rec.read(pcm, 0, pcm.size)
                    if (read > 0) {
                        computeAndReportVu(pcm, read, channels = 2)
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { rec.stop() } catch (_: Exception) {}
                try { rec.release() } catch (_: Exception) {}
                monitorAudioRecord = null
                isMonitorAudioRunning.set(false)
            }
        }
    }

    fun stopAudioMonitor() {
        isMonitorAudioRunning.set(false)
    }

    @SuppressLint("MissingPermission")
    fun startRecording(
        size: Size,
        state: CameraState,
        fileName: String
    ): Surface? {
        if (!isRecording.compareAndSet(false, true)) return null
        droppedCount = 0
        lastFrameMs = 0L
        expectedFrameIntervalMs = (1000L / state.fps.coerceAtLeast(1))
        videoTrackIndex = -1
        audioTrackIndex = -1
        muxerStarted = false

        // 1. Setup Video HEVC Encoder (10-bit preferred with automatic 8-bit fallback)
        var actual10Bit = state.prefer10Bit
        val vFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, size.width, size.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, state.bitrateMbps * 1_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, state.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(
                MediaFormat.KEY_PROFILE,
                if (state.prefer10Bit) MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
                else MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
            )
        }

        val vCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_HEVC)
        try {
            vCodec.configure(vFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (_: Exception) {
            actual10Bit = false
            vFormat.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain)
            vCodec.reset()
            vCodec.configure(vFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        onBitDepthActual(actual10Bit)
        val inputSurface = vCodec.createInputSurface()
        vCodec.start()
        videoCodec = vCodec

        // 2. Setup Audio AAC 48kHz 256kbps Encoder
        val sampleRate = 48000
        val channels = 2
        val aFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 256_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val aCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        aCodec.configure(aFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        aCodec.start()
        audioCodec = aCodec

        // 3. Setup MediaMuxer targeting DCIM/CinemaRawCam/YYYY-MM-DD/MXXXX_AAMMDD_PP.MP4
        muxer = createMediaMuxer(fileName)
        if (muxer == null) {
            stopRecording()
            return null
        }

        // 4. Start Video Drain Thread
        thread(name = "VideoEncoderDrain") {
            drainVideoEncoder(vCodec)
        }

        // 5. Start Audio Capture & Encode Thread
        thread(name = "AudioEncoderLoop") {
            recordAndEncodeAudio(aCodec, sampleRate, channels)
        }

        return inputSurface
    }

    fun onVideoFrameRendered() {
        if (!isRecording.get()) return
        val now = System.currentTimeMillis()
        if (lastFrameMs > 0L) {
            val delta = now - lastFrameMs
            if (delta > expectedFrameIntervalMs * 2L) {
                val lost = ((delta / expectedFrameIntervalMs) - 1).toInt().coerceAtLeast(1)
                droppedCount += lost
                onDroppedFrames(droppedCount)
            }
        }
        lastFrameMs = now
    }

    fun stopRecording(): Uri? {
        if (!isRecording.compareAndSet(true, false)) return null
        try { videoCodec?.signalEndOfInputStream() } catch (_: Exception) {}
        Thread.sleep(160)

        synchronized(muxerLock) {
            try {
                if (muxerStarted) muxer?.stop()
            } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            muxer = null
            muxerStarted = false
        }

        try { videoCodec?.stop() } catch (_: Exception) {}
        try { videoCodec?.release() } catch (_: Exception) {}
        videoCodec = null

        try { audioRecord?.stop() } catch (_: Exception) {}
        try { audioRecord?.release() } catch (_: Exception) {}
        audioRecord = null

        try { audioCodec?.stop() } catch (_: Exception) {}
        try { audioCodec?.release() } catch (_: Exception) {}
        audioCodec = null

        try { pfd?.close() } catch (_: Exception) {}
        pfd = null

        val savedUri = outputUri
        if (savedUri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val values = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                context.contentResolver.update(savedUri, values, null, null)
            } catch (_: Exception) {}
        }
        outputUri = null
        return savedUri
    }

    private fun createMediaMuxer(fileName: String): MediaMuxer? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val relPath = "${Environment.DIRECTORY_DCIM}/CinemaRawCam/${ClipNaming.todayFolder()}"
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, relPath)
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                    ?: return null
                outputUri = uri
                val fd = context.contentResolver.openFileDescriptor(uri, "rw") ?: return null
                pfd = fd
                MediaMuxer(fd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            } else {
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM),
                    "CinemaRawCam/${ClipNaming.todayFolder()}"
                ).apply { mkdirs() }
                val file = File(dir, fileName)
                outputUri = Uri.fromFile(file)
                MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun drainVideoEncoder(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (isRecording.get() || !muxerStarted) {
            val outIdx = try {
                codec.dequeueOutputBuffer(info, 10_000)
            } catch (_: Exception) {
                break
            }
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                synchronized(muxerLock) {
                    val m = muxer ?: return
                    if (videoTrackIndex == -1) {
                        videoTrackIndex = m.addTrack(codec.outputFormat)
                        tryStartMuxerLocked(m)
                    }
                }
            } else if (outIdx >= 0) {
                val encodedData = codec.getOutputBuffer(outIdx)
                if (encodedData != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    synchronized(muxerLock) {
                        if (muxerStarted && videoTrackIndex >= 0) {
                            encodedData.position(info.offset)
                            encodedData.limit(info.offset + info.size)
                            try {
                                muxer?.writeSampleData(videoTrackIndex, encodedData, info)
                            } catch (_: Exception) {}
                        }
                    }
                }
                try { codec.releaseOutputBuffer(outIdx, false) } catch (_: Exception) {}
                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
            } else if (!isRecording.get()) {
                break
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun recordAndEncodeAudio(codec: MediaCodec, sampleRate: Int, channels: Int) {
        val channelCfg = AudioFormat.CHANNEL_IN_STEREO
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelCfg, AudioFormat.ENCODING_PCM_16BIT)
            .coerceAtLeast(4096)
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.CAMCORDER,
                sampleRate,
                channelCfg,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
        } catch (_: Exception) {
            return
        }
        preferredDevice?.let { rec.preferredDevice = it }
        audioRecord = rec
        rec.startRecording()

        val pcmShorts = ShortArray(minBuf / 2)
        val info = MediaCodec.BufferInfo()
        var totalSamples = 0L

        while (isRecording.get()) {
            val readShorts = rec.read(pcmShorts, 0, pcmShorts.size)
            if (readShorts > 0) {
                val gainMult = if (audioMuted) 0.0 else 10.0.pow(audioGainDb / 20.0)
                if (audioMuted || audioGainDb != 0) {
                    for (i in 0 until readShorts) {
                        val scaled = (pcmShorts[i] * gainMult).toInt().coerceIn(-32768, 32767)
                        pcmShorts[i] = scaled.toShort()
                    }
                }
                computeAndReportVu(pcmShorts, readShorts, channels)

                val inIdx = try { codec.dequeueInputBuffer(10_000) } catch (_: Exception) { -1 }
                if (inIdx >= 0) {
                    val inBuf = codec.getInputBuffer(inIdx)
                    if (inBuf != null) {
                        inBuf.clear()
                        val bytesToWrite = (readShorts * 2).coerceAtMost(inBuf.capacity())
                        val shortsToWrite = bytesToWrite / 2
                        for (i in 0 until shortsToWrite) {
                            val s = pcmShorts[i].toInt()
                            inBuf.put((s and 0xFF).toByte())
                            inBuf.put(((s shr 8) and 0xFF).toByte())
                        }
                        val ptsUs = (totalSamples * 1_000_000L) / sampleRate
                        totalSamples += (shortsToWrite / channels)
                        codec.queueInputBuffer(inIdx, 0, bytesToWrite, ptsUs, 0)
                    }
                }
            }

            while (true) {
                val outIdx = try { codec.dequeueOutputBuffer(info, 0) } catch (_: Exception) { -1 }
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    synchronized(muxerLock) {
                        val m = muxer ?: return@synchronized
                        if (audioTrackIndex == -1) {
                            audioTrackIndex = m.addTrack(codec.outputFormat)
                            tryStartMuxerLocked(m)
                        }
                    }
                } else if (outIdx >= 0) {
                    val outBuf = codec.getOutputBuffer(outIdx)
                    if (outBuf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        synchronized(muxerLock) {
                            if (muxerStarted && audioTrackIndex >= 0) {
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                try {
                                    muxer?.writeSampleData(audioTrackIndex, outBuf, info)
                                } catch (_: Exception) {}
                            }
                        }
                    }
                    try { codec.releaseOutputBuffer(outIdx, false) } catch (_: Exception) {}
                } else {
                    break
                }
            }
        }
    }

    private fun tryStartMuxerLocked(m: MediaMuxer) {
        if (!muxerStarted && videoTrackIndex >= 0 && audioTrackIndex >= 0) {
            m.start()
            muxerStarted = true
        }
    }

    private fun computeAndReportVu(pcm: ShortArray, count: Int, channels: Int) {
        if (audioMuted) {
            onVuLevel(0f, 0f)
            return
        }
        var sumL = 0.0
        var sumR = 0.0
        var n = 0
        var i = 0
        while (i + channels - 1 < count) {
            val l = pcm[i].toDouble() / 32768.0
            val r = if (channels > 1) pcm[i + 1].toDouble() / 32768.0 else l
            sumL += l * l
            sumR += r * r
            n++
            i += channels
        }
        if (n == 0) return
        val rmsL = sqrt(sumL / n).coerceAtLeast(1e-6)
        val rmsR = sqrt(sumR / n).coerceAtLeast(1e-6)
        val dbL = (20.0 * log10(rmsL)).toFloat()
        val dbR = (20.0 * log10(rmsR)).toFloat()
        // Normalize -45dB..0dB -> 0f..1f
        val normL = ((dbL + 45f) / 45f).coerceIn(0f, 1f)
        val normR = ((dbR + 45f) / 45f).coerceIn(0f, 1f)
        onVuLevel(normL, normR)
    }
}

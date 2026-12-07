package com.cinemarawcam

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import android.provider.MediaStore
import android.util.Size
import android.view.Surface
import java.io.File
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

class CinemaRecorder(
    private val context: Context,
    private val onVuLevel: (Float, Float) -> Unit,
    private val onDroppedFrames: (Int) -> Unit,
    private val onBitDepthActual: (Boolean, String?) -> Unit
) {
    companion object {
        fun detectHardware10BitSupport(): Boolean {
            return try {
                val list = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
                for (info in list) {
                    if (!info.isEncoder) continue
                    if (!info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) }) continue
                    val isSw = info.name.startsWith("c2.android.", true) || info.name.startsWith("OMX.google.", true)
                    if (isSw) continue
                    val caps = try { info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC) } catch (_: Exception) { null }
                    val pl = caps?.profileLevels ?: continue
                    val has10 = pl.any {
                        it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 ||
                            it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 ||
                            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                                it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus)
                    }
                    if (has10) return true
                }
                false
            } catch (_: Exception) {
                false
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val finalizeExecutor = Executors.newSingleThreadExecutor()

    private var videoCodec: MediaCodec? = null
    private var audioCodec: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var muxer: MediaMuxer? = null
    private var pfd: ParcelFileDescriptor? = null
    private var outputUri: Uri? = null

    private var activeIsExternal = false
    private var activeExternalTreeUri: Uri? = null
    private var activeFileName: String = ""
    private var activeStateSnapshot: CameraState? = null
    private var activeLensSnapshot: LensInfo? = null
    private var activeVideoSize: Size = Size(3840, 2160)
    private var activeRecStartMs: Long = 0L

    private var videoDrainThread: Thread? = null
    private var audioLoopThread: Thread? = null

    private val isRecording = AtomicBoolean(false)
    private val isMonitorAudioRunning = AtomicBoolean(false)
    private val isMonitorHoldingMic = AtomicBoolean(false)
    private val muxerLock = Any()

    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private var muxerStarted = false

    private var firstVideoPtsUs = -1L
    private var lastVideoPtsUs = -1L
    private var firstAudioPtsUs = -1L
    private var lastAudioPtsUs = -1L
    private var videoSamplesWritten = 0

    @Volatile var audioMuted: Boolean = false
    @Volatile var audioGainDb: Int = 0
    @Volatile var preferredDevice: AudioDeviceInfo? = null

    private var lastFrameNs = 0L
    private var renderedFramesCount = 0
    private var expectedFrameIntervalNs = 41_666_667L
    private var droppedCount = 0
    private var lastVuReportMs = 0L

    @SuppressLint("MissingPermission")
    fun startAudioMonitor() {
        if (!isMonitorAudioRunning.compareAndSet(false, true)) return
        thread(name = "AudioVuMonitor") {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            val sampleRate = 48000
            val channelCfg = AudioFormat.CHANNEL_IN_STEREO
            val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelCfg, AudioFormat.ENCODING_PCM_16BIT)
                .coerceAtLeast(4096)
            val pcm = ShortArray(minBuf / 2)

            while (isMonitorAudioRunning.get()) {
                if (isRecording.get()) {
                    try { Thread.sleep(60) } catch (_: Exception) {}
                    continue
                }
                val rec = createAudioRecord(sampleRate, channelCfg, minBuf)
                if (rec == null) {
                    try { Thread.sleep(250) } catch (_: Exception) {}
                    continue
                }
                preferredDevice?.let { rec.preferredDevice = it }
                isMonitorHoldingMic.set(true)
                try {
                    rec.startRecording()
                    while (isMonitorAudioRunning.get() && !isRecording.get()) {
                        preferredDevice?.let {
                            if (rec.preferredDevice != it) rec.preferredDevice = it
                        }
                        val read = rec.read(pcm, 0, pcm.size)
                        if (read > 0 && !isRecording.get()) {
                            computeAndReportVu(pcm, read, channels = 2)
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    try { rec.stop() } catch (_: Exception) {}
                    try { rec.release() } catch (_: Exception) {}
                    isMonitorHoldingMic.set(false)
                }
            }
            isMonitorHoldingMic.set(false)
            isMonitorAudioRunning.set(false)
        }
    }

    fun stopAudioMonitor() {
        isMonitorAudioRunning.set(false)
    }

    private data class HevcCandidate(
        val name: String,
        val isHardware: Boolean,
        val supportsMain10: Boolean,
        val supportsHdr10: Boolean,
        val supportsHdr10Plus: Boolean,
        val maxBitrateBps: Int
    )

    private fun inspectHevcEncoders(): List<HevcCandidate> {
        val list = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
        val out = mutableListOf<HevcCandidate>()
        for (info in list) {
            if (!info.isEncoder) continue
            if (!info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) }) continue
            val isSw = info.name.startsWith("c2.android.", true) || info.name.startsWith("OMX.google.", true)
            val caps = try { info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC) } catch (_: Exception) { null }
            val pl = caps?.profileLevels ?: emptyArray()
            val hasM10 = pl.any { it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 }
            val hasHdr10 = pl.any { it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 }
            val hasHdr10P = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                pl.any { it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus }
            val maxBr = caps?.videoCapabilities?.bitrateRange?.upper ?: 200_000_000
            out.add(HevcCandidate(info.name, !isSw, hasM10, hasHdr10, hasHdr10P, maxBr))
        }
        return out
    }

    private fun configureHevcEncoder(
        size: Size,
        fps: Int,
        bitrateMbps: Int,
        want10Bit: Boolean
    ): Triple<MediaCodec, Boolean, String?> {
        val encoders = inspectHevcEncoders()
        val hwEncoders = encoders.filter { it.isHardware }
        val hw10List = hwEncoders.filter { it.supportsMain10 || it.supportsHdr10 || it.supportsHdr10Plus }
        val primaryHw = hw10List.firstOrNull() ?: hwEncoders.firstOrNull()

        fun makeFmt(
            bitrateBps: Int,
            profile: Int,
            colorStd: Int?,
            colorTransfer: Int?,
            colorRange: Int?,
            realtimeHints: Boolean
        ): MediaFormat {
            return MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, size.width, size.height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(MediaFormat.KEY_PROFILE, profile)
                if (realtimeHints) {
                    setInteger(MediaFormat.KEY_PRIORITY, 0) // Realtime priority on Qualcomm Venus
                    setInteger(MediaFormat.KEY_OPERATING_RATE, fps.coerceAtLeast(30))
                }
                if (colorStd != null) setInteger(MediaFormat.KEY_COLOR_STANDARD, colorStd)
                if (colorTransfer != null) setInteger(MediaFormat.KEY_COLOR_TRANSFER, colorTransfer)
                if (colorRange != null) setInteger(MediaFormat.KEY_COLOR_RANGE, colorRange)
            }
        }

        fun configure8BitSafe(codec: MediaCodec, safeBps: Int) {
            try {
                codec.reset()
                codec.configure(
                    makeFmt(safeBps, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain, null, null, null, realtimeHints = true),
                    null, null, MediaCodec.CONFIGURE_FLAG_ENCODE
                )
            } catch (_: Exception) {
                codec.reset()
                codec.configure(
                    makeFmt(safeBps, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain, null, null, null, realtimeHints = false),
                    null, null, MediaCodec.CONFIGURE_FLAG_ENCODE
                )
            }
        }

        if (want10Bit) {
            val candidatesToTry = if (hw10List.isNotEmpty()) hw10List else hwEncoders
            for (cand in candidatesToTry) {
                val safeBps = (bitrateMbps * 1_000_000).coerceIn(10_000_000, cand.maxBitrateBps)
                val profiles = buildList {
                    if (cand.supportsMain10 || hw10List.isEmpty()) add(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)
                    if (cand.supportsHdr10) add(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10)
                    if (cand.supportsHdr10Plus && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        add(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus)
                    }
                }
                val codec = try { MediaCodec.createByCodecName(cand.name) } catch (_: Exception) { continue }
                val attempts = mutableListOf<MediaFormat>()
                for (prof in profiles) {
                    attempts.add(makeFmt(safeBps, prof, MediaFormat.COLOR_STANDARD_BT2020, MediaFormat.COLOR_TRANSFER_HLG, MediaFormat.COLOR_RANGE_LIMITED, true))
                    attempts.add(makeFmt(safeBps, prof, MediaFormat.COLOR_STANDARD_BT2020, MediaFormat.COLOR_TRANSFER_ST2084, MediaFormat.COLOR_RANGE_LIMITED, true))
                    attempts.add(makeFmt(safeBps, prof, null, null, null, true))
                    attempts.add(makeFmt(safeBps, prof, null, null, null, false))
                }
                for (fmt in attempts) {
                    try {
                        codec.reset()
                        codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                        return Triple(codec, true, null)
                    } catch (_: Exception) {}
                }
                try { codec.release() } catch (_: Exception) {}
            }

            val fbCodec = if (primaryHw != null) {
                MediaCodec.createByCodecName(primaryHw.name)
            } else {
                MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_HEVC)
            }
            val safeBps = (bitrateMbps * 1_000_000).coerceIn(10_000_000, primaryHw?.maxBitrateBps ?: 100_000_000)
            configure8BitSafe(fbCodec, safeBps)
            return Triple(fbCodec, false, null)
        } else {
            val codec = if (primaryHw != null) {
                MediaCodec.createByCodecName(primaryHw.name)
            } else {
                MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_HEVC)
            }
            val safeBps = (bitrateMbps * 1_000_000).coerceIn(10_000_000, primaryHw?.maxBitrateBps ?: 100_000_000)
            configure8BitSafe(codec, safeBps)
            return Triple(codec, false, null)
        }
    }

    @SuppressLint("MissingPermission")
    fun startRecording(
        size: Size,
        state: CameraState,
        fileName: String,
        lens: LensInfo
    ): Surface? {
        if (!isRecording.compareAndSet(false, true)) return null

        // Wait briefly for AudioVuMonitor to release the microphone cleanly (eliminates startup stall & early DF)
        var waitedMs = 0
        while (isMonitorHoldingMic.get() && waitedMs < 180) {
            try { Thread.sleep(10) } catch (_: Exception) { break }
            waitedMs += 10
        }

        droppedCount = 0
        lastFrameNs = 0L
        renderedFramesCount = 0
        expectedFrameIntervalNs = 1_000_000_000L / state.fps.coerceAtLeast(1).toLong()
        videoTrackIndex = -1
        audioTrackIndex = -1
        muxerStarted = false
        firstVideoPtsUs = -1L
        lastVideoPtsUs = -1L
        firstAudioPtsUs = -1L
        lastAudioPtsUs = -1L
        videoSamplesWritten = 0

        activeFileName = fileName
        activeStateSnapshot = state.copy()
        activeLensSnapshot = lens
        activeVideoSize = size
        activeRecStartMs = System.currentTimeMillis()
        activeIsExternal = (state.storageMode == StorageMode.EXTERNAL && !state.externalTreeUri.isNullOrBlank())
        activeExternalTreeUri = if (activeIsExternal) Uri.parse(state.externalTreeUri) else null

        val want10Bit = state.effective10Bit()
        val safeBitrate = state.bitrateMbps.coerceAtMost(state.maxAllowedBitrateMbps())
        val (vCodec, actual10Bit, warnMsg) = try {
            configureHevcEncoder(size, state.fps, safeBitrate, want10Bit)
        } catch (_: Exception) {
            isRecording.set(false)
            return null
        }

        onBitDepthActual(actual10Bit, warnMsg)
        val inputSurface = vCodec.createInputSurface()
        vCodec.start()
        videoCodec = vCodec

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

        muxer = createMediaMuxer(fileName)
        if (muxer == null) {
            stopRecordingSync()
            return null
        }

        videoDrainThread = thread(name = "VideoEncoderDrain") {
            Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
            drainVideoEncoder(vCodec)
        }

        audioLoopThread = thread(name = "AudioEncoderLoop") {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            recordAndEncodeAudio(aCodec, sampleRate, channels)
        }

        return inputSurface
    }

    fun onVideoFrameRendered(timestampNs: Long) {
        if (!isRecording.get()) return
        renderedFramesCount++
        // Ignore initial 6-frame encoder/muxer handshake warmup so real mid-clip drops stand out clearly
        if (renderedFramesCount > 6 && lastFrameNs > 0L && timestampNs > lastFrameNs) {
            val deltaNs = timestampNs - lastFrameNs
            if (deltaNs > (expectedFrameIntervalNs * 1.85).toLong()) {
                val lost = ((deltaNs / expectedFrameIntervalNs) - 1L).toInt().coerceAtLeast(1)
                droppedCount += lost
                onDroppedFrames(droppedCount)
            }
        }
        lastFrameNs = timestampNs
    }

    fun stopRecordingAsync(
        onFinalizing: () -> Unit,
        onFinished: (Uri?, Boolean, Boolean) -> Unit
    ) {
        if (!isRecording.compareAndSet(true, false)) {
            onFinished(null, false, false)
            return
        }

        val vCodecRef = videoCodec
        val aCodecRef = audioCodec
        val aRecRef = audioRecord
        val vThreadRef = videoDrainThread
        val aThreadRef = audioLoopThread
        val muxerRef = muxer
        val pfdRef = pfd
        val uriRef = outputUri
        val wasExternal = activeIsExternal
        val treeUriRef = activeExternalTreeUri
        val fileNameRef = activeFileName
        val stateSnap = activeStateSnapshot
        val lensSnap = activeLensSnapshot
        val sizeSnap = activeVideoSize
        val durSec = (((System.currentTimeMillis() - activeRecStartMs) / 1000L).toInt()).coerceAtLeast(1)

        videoCodec = null
        audioCodec = null
        audioRecord = null
        videoDrainThread = null
        audioLoopThread = null
        muxer = null
        pfd = null
        outputUri = null

        try { vCodecRef?.signalEndOfInputStream() } catch (_: Exception) {}
        onFinalizing()

        finalizeExecutor.execute {
            try { vThreadRef?.join(1400) } catch (_: Exception) {}
            try { aThreadRef?.join(1400) } catch (_: Exception) {}

            var muxerStoppedCleanly = false
            synchronized(muxerLock) {
                try {
                    if (muxerStarted && videoSamplesWritten > 0) {
                        muxerRef?.stop()
                        muxerStoppedCleanly = true
                    }
                } catch (_: Exception) {}
                try { muxerRef?.release() } catch (_: Exception) {}
                muxerStarted = false
            }

            try { vCodecRef?.stop() } catch (_: Exception) {}
            try { vCodecRef?.release() } catch (_: Exception) {}
            try { aRecRef?.stop() } catch (_: Exception) {}
            try { aRecRef?.release() } catch (_: Exception) {}
            try { aCodecRef?.stop() } catch (_: Exception) {}
            try { aCodecRef?.release() } catch (_: Exception) {}
            try { pfdRef?.close() } catch (_: Exception) {}

            var xmlWritten = false
            var finalUri: Uri? = null

            if (uriRef != null) {
                if (muxerStoppedCleanly) {
                    finalUri = uriRef
                    if (wasExternal && treeUriRef != null && stateSnap != null && lensSnap != null) {
                        val xmlName = ClipNaming.buildSonyXmlName(fileNameRef)
                        val xmlStr = ClipNaming.buildSonySidecarXml(
                            fileNameRef, stateSnap, sizeSnap.width, sizeSnap.height, lensSnap, durSec
                        )
                        xmlWritten = ExternalStorageManager.writeSonyXmlSidecar(context, treeUriRef, xmlName, xmlStr)
                    } else if (!wasExternal && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        try {
                            val values = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                            context.contentResolver.update(uriRef, values, null, null)
                        } catch (_: Exception) {}
                    }
                } else if (!wasExternal) {
                    try { context.contentResolver.delete(uriRef, null, null) } catch (_: Exception) {}
                }
            }

            mainHandler.post { onFinished(finalUri, wasExternal, xmlWritten) }
        }
    }

    fun stopRecordingSync() {
        stopRecordingAsync({}, { _, _, _ -> })
    }

    private fun createMediaMuxer(fileName: String): MediaMuxer? {
        return try {
            if (activeIsExternal && activeExternalTreeUri != null) {
                val pair = ExternalStorageManager.createExternalClipTarget(context, activeExternalTreeUri!!, fileName)
                    ?: return null
                outputUri = pair.first
                pfd = pair.second
                MediaMuxer(pair.second.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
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
        val writeInfo = MediaCodec.BufferInfo()
        var stopRequestedAtMs = 0L
        var gotKeyFrame = false
        var skippedNonKeyFrames = 0

        while (true) {
            val recording = isRecording.get()
            if (!recording) {
                if (stopRequestedAtMs == 0L) stopRequestedAtMs = System.currentTimeMillis()
                if (System.currentTimeMillis() - stopRequestedAtMs > 1200L) break
            }

            val outIdx = try {
                codec.dequeueOutputBuffer(info, 8_000)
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
                val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                val isEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                val encodedData = try { codec.getOutputBuffer(outIdx) } catch (_: Exception) { null }

                if (encodedData != null && info.size > 0 && !isConfig) {
                    synchronized(muxerLock) {
                        if (muxerStarted && videoTrackIndex >= 0) {
                            if (!gotKeyFrame) {
                                if (isKey || skippedNonKeyFrames >= 15) {
                                    gotKeyFrame = true
                                } else {
                                    skippedNonKeyFrames++
                                }
                            }
                            if (gotKeyFrame) {
                                if (firstVideoPtsUs < 0L) {
                                    firstVideoPtsUs = info.presentationTimeUs
                                }
                                var relPtsUs = (info.presentationTimeUs - firstVideoPtsUs).coerceAtLeast(0L)
                                if (lastVideoPtsUs >= 0L && relPtsUs <= lastVideoPtsUs) {
                                    relPtsUs = lastVideoPtsUs + (expectedFrameIntervalNs / 1000L).coerceAtLeast(1000L)
                                }
                                lastVideoPtsUs = relPtsUs

                                val cleanFlags = if (isKey) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                                writeInfo.set(info.offset, info.size, relPtsUs, cleanFlags)
                                encodedData.position(info.offset)
                                encodedData.limit(info.offset + info.size)
                                try {
                                    muxer?.writeSampleData(videoTrackIndex, encodedData, writeInfo)
                                    videoSamplesWritten++
                                } catch (_: Exception) {}
                            }
                        }
                    }
                }
                try { codec.releaseOutputBuffer(outIdx, false) } catch (_: Exception) {}
                if (isEos) break
            } else if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!recording && stopRequestedAtMs > 0L && System.currentTimeMillis() - stopRequestedAtMs > 400L) {
                    break
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun recordAndEncodeAudio(codec: MediaCodec, sampleRate: Int, channels: Int) {
        val channelCfg = AudioFormat.CHANNEL_IN_STEREO
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelCfg, AudioFormat.ENCODING_PCM_16BIT)
            .coerceAtLeast(4096)

        val rec = createAudioRecord(sampleRate, channelCfg, minBuf * 2) ?: return
        preferredDevice?.let { rec.preferredDevice = it }
        audioRecord = rec
        try {
            rec.startRecording()
        } catch (_: Exception) {
            return
        }

        val pcmShorts = ShortArray(minBuf / 2)
        val info = MediaCodec.BufferInfo()
        val writeInfo = MediaCodec.BufferInfo()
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
                        inBuf.order(ByteOrder.LITTLE_ENDIAN)
                        val bytesToWrite = (readShorts * 2).coerceAtMost(inBuf.capacity())
                        val shortsToWrite = bytesToWrite / 2
                        inBuf.asShortBuffer().put(pcmShorts, 0, shortsToWrite)
                        val ptsUs = (totalSamples * 1_000_000L) / sampleRate
                        totalSamples += (shortsToWrite / channels)
                        try {
                            codec.queueInputBuffer(inIdx, 0, bytesToWrite, ptsUs, 0)
                        } catch (_: Exception) {}
                    }
                }
            }
            drainAudioOutput(codec, info, writeInfo, timeoutUs = 0)
        }

        try { rec.stop() } catch (_: Exception) {}
        val eosInIdx = try { codec.dequeueInputBuffer(50_000) } catch (_: Exception) { -1 }
        if (eosInIdx >= 0) {
            val eosPtsUs = (totalSamples * 1_000_000L) / sampleRate
            try {
                codec.queueInputBuffer(eosInIdx, 0, 0, eosPtsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            } catch (_: Exception) {}
        }
        val flushStart = System.currentTimeMillis()
        while (System.currentTimeMillis() - flushStart < 350L) {
            val gotEos = drainAudioOutput(codec, info, writeInfo, timeoutUs = 10_000)
            if (gotEos) break
        }
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(sampleRate: Int, channelCfg: Int, bufSize: Int): AudioRecord? {
        val sources = intArrayOf(MediaRecorder.AudioSource.CAMCORDER, MediaRecorder.AudioSource.MIC)
        for (src in sources) {
            try {
                val r = AudioRecord(src, sampleRate, channelCfg, AudioFormat.ENCODING_PCM_16BIT, bufSize)
                if (r.state == AudioRecord.STATE_INITIALIZED) return r
                r.release()
            } catch (_: Exception) {}
        }
        return null
    }

    private fun drainAudioOutput(
        codec: MediaCodec,
        info: MediaCodec.BufferInfo,
        writeInfo: MediaCodec.BufferInfo,
        timeoutUs: Long
    ): Boolean {
        while (true) {
            val outIdx = try { codec.dequeueOutputBuffer(info, timeoutUs) } catch (_: Exception) { return true }
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                synchronized(muxerLock) {
                    val m = muxer ?: return@synchronized
                    if (audioTrackIndex == -1) {
                        audioTrackIndex = m.addTrack(codec.outputFormat)
                        tryStartMuxerLocked(m)
                    }
                }
            } else if (outIdx >= 0) {
                val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                val isEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                val outBuf = try { codec.getOutputBuffer(outIdx) } catch (_: Exception) { null }
                if (outBuf != null && info.size > 0 && !isConfig) {
                    synchronized(muxerLock) {
                        if (muxerStarted && audioTrackIndex >= 0) {
                            if (firstAudioPtsUs < 0L) {
                                firstAudioPtsUs = info.presentationTimeUs
                            }
                            var relPtsUs = (info.presentationTimeUs - firstAudioPtsUs).coerceAtLeast(0L)
                            if (lastAudioPtsUs >= 0L && relPtsUs <= lastAudioPtsUs) {
                                relPtsUs = lastAudioPtsUs + 21_333L
                            }
                            lastAudioPtsUs = relPtsUs

                            writeInfo.set(info.offset, info.size, relPtsUs, 0)
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            try {
                                muxer?.writeSampleData(audioTrackIndex, outBuf, writeInfo)
                            } catch (_: Exception) {}
                        }
                    }
                }
                try { codec.releaseOutputBuffer(outIdx, false) } catch (_: Exception) {}
                if (isEos) return true
            } else {
                return false
            }
        }
    }

    private fun tryStartMuxerLocked(m: MediaMuxer) {
        if (!muxerStarted && videoTrackIndex >= 0 && audioTrackIndex >= 0) {
            m.start()
            muxerStarted = true
            try {
                val params = Bundle().apply {
                    putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                }
                videoCodec?.setParameters(params)
            } catch (_: Exception) {}
        }
    }

    private fun computeAndReportVu(pcm: ShortArray, count: Int, channels: Int) {
        val now = System.currentTimeMillis()
        val intervalMs = if (isRecording.get()) 100L else 55L
        if (now - lastVuReportMs < intervalMs) return
        lastVuReportMs = now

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
        val normL = ((dbL + 45f) / 45f).coerceIn(0f, 1f)
        val normR = ((dbR + 45f) / 45f).coerceIn(0f, 1f)
        onVuLevel(normL, normR)
    }
}
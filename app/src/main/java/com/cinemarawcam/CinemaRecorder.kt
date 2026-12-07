package com.cinemarawcam

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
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
import android.os.Bundle
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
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
    private var activeExternalClipDirUri: Uri? = null
    private var activeFileName: String = ""
    private var activeSize: Size = Size(1920, 1080)
    private var activeStateSnapshot: CameraState? = null
    private var activeLensSnapshot: LensInfo? = null
    private var recStartMs: Long = 0L

    private var videoDrainThread: Thread? = null
    private var audioLoopThread: Thread? = null

    private val isRecording = AtomicBoolean(false)
    private val isMonitorAudioRunning = AtomicBoolean(false)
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
    private var expectedFrameIntervalNs = 41_666_667L
    private var droppedCount = 0
    private var lastVuReportMs = 0L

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

    fun saveStillPng(bitmap: Bitmap, state: CameraState, fileName: String, onDone: (Boolean) -> Unit) {
        thread(name = "StillPngWriter") {
            var ok = false
            try {
                val treeStr = state.externalTreeUri
                if (state.storageMode == StorageMode.EXTERNAL && !treeStr.isNullOrBlank()) {
                    val treeUri = Uri.parse(treeStr)
                    val dcimDir = ensureSafDir(treeUri, listOf("DCIM"))
                    if (dcimDir != null) {
                        val fileUri = DocumentsContract.createDocument(context.contentResolver, dcimDir, "image/png", fileName)
                        if (fileUri != null) {
                            context.contentResolver.openOutputStream(fileUri)?.use { out ->
                                ok = bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                            }
                        }
                    }
                }
                if (!ok) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val relPath = "${Environment.DIRECTORY_DCIM}/CinemaRawCam/${ClipNaming.todayFolder()}"
                        val values = ContentValues().apply {
                            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                            put(MediaStore.Images.Media.RELATIVE_PATH, relPath)
                            put(MediaStore.Images.Media.IS_PENDING, 1)
                        }
                        val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                        if (uri != null) {
                            context.contentResolver.openOutputStream(uri)?.use { out ->
                                ok = bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                            }
                            val doneVals = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                            context.contentResolver.update(uri, doneVals, null, null)
                        }
                    } else {
                        val dir = File(
                            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM),
                            "CinemaRawCam/${ClipNaming.todayFolder()}"
                        ).apply { mkdirs() }
                        File(dir, fileName).outputStream().use { out ->
                            ok = bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                        }
                    }
                }
            } catch (_: Exception) {
                ok = false
            } finally {
                try { bitmap.recycle() } catch (_: Exception) {}
            }
            onDone(ok)
        }
    }

    @SuppressLint("MissingPermission")
    fun startRecording(
        size: Size,
        state: CameraState,
        lens: LensInfo,
        fileName: String
    ): Surface? {
        if (!isRecording.compareAndSet(false, true)) return null
        droppedCount = 0
        lastFrameNs = 0L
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
        activeSize = size
        activeStateSnapshot = state.copy()
        activeLensSnapshot = lens
        activeExternalClipDirUri = null
        recStartMs = System.currentTimeMillis()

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

        muxer = createMediaMuxer(fileName, state)
        if (muxer == null) {
            stopRecording()
            return null
        }

        videoDrainThread = thread(name = "VideoEncoderDrain") { drainVideoEncoder(vCodec) }
        audioLoopThread = thread(name = "AudioEncoderLoop") { recordAndEncodeAudio(aCodec, sampleRate, channels) }
        return inputSurface
    }

    fun onVideoFrameRendered(timestampNs: Long) {
        if (!isRecording.get()) return
        if (lastFrameNs > 0L && timestampNs > lastFrameNs) {
            val deltaNs = timestampNs - lastFrameNs
            if (deltaNs > (expectedFrameIntervalNs * 1.85).toLong()) {
                val lost = ((deltaNs / expectedFrameIntervalNs) - 1L).toInt().coerceAtLeast(1)
                droppedCount += lost
                onDroppedFrames(droppedCount)
            }
        }
        lastFrameNs = timestampNs
    }

    fun stopRecording(): Uri? {
        if (!isRecording.compareAndSet(true, false)) return null

        try { videoCodec?.signalEndOfInputStream() } catch (_: Exception) {}
        try { videoDrainThread?.join(1500) } catch (_: Exception) {}
        try { audioLoopThread?.join(1500) } catch (_: Exception) {}
        videoDrainThread = null
        audioLoopThread = null

        var muxerStoppedCleanly = false
        synchronized(muxerLock) {
            try {
                if (muxerStarted && videoSamplesWritten > 0) {
                    muxer?.stop()
                    muxerStoppedCleanly = true
                }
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
        outputUri = null

        val extDir = activeExternalClipDirUri
        activeExternalClipDirUri = null

        if (savedUri != null) {
            if (muxerStoppedCleanly) {
                if (extDir != null) {
                    // Write Sony-style XML sidecar next to MP4 in PRIVATE/M4ROOT/CLIP/
                    val snap = activeStateSnapshot
                    val lens = activeLensSnapshot
                    if (snap != null && lens != null) {
                        val durSec = ((System.currentTimeMillis() - recStartMs) / 1000L).toInt().coerceAtLeast(1)
                        val xmlName = ClipNaming.buildSonyXmlName(activeFileName)
                        val xmlBody = ClipNaming.buildSonySidecarXml(
                            activeFileName, snap, activeSize.width, activeSize.height, lens, durSec
                        )
                        thread(name = "SonyXmlWriter") {
                            try {
                                val xmlUri = DocumentsContract.createDocument(context.contentResolver, extDir, "text/xml", xmlName)
                                if (xmlUri != null) {
                                    context.contentResolver.openOutputStream(xmlUri)?.use { it.write(xmlBody.toByteArray(Charsets.UTF_8)) }
                                }
                            } catch (_: Exception) {}
                        }
                    }
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    try {
                        val values = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                        context.contentResolver.update(savedUri, values, null, null)
                    } catch (_: Exception) {}
                }
                return savedUri
            } else {
                try { context.contentResolver.delete(savedUri, null, null) } catch (_: Exception) {}
                return null
            }
        }
        return null
    }

    private fun ensureSafDir(treeUri: Uri, segments: List<String>): Uri? {
        return try {
            val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
            var currentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
            for (seg in segments) {
                val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                    treeUri, DocumentsContract.getDocumentId(currentDocUri)
                )
                var foundDocId: String? = null
                context.contentResolver.query(
                    childrenUri,
                    arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE),
                    null, null, null
                )?.use { c ->
                    while (c.moveToNext()) {
                        val name = c.getString(1)
                        val mime = c.getString(2)
                        if (name.equals(seg, ignoreCase = true) && mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                            foundDocId = c.getString(0)
                            break
                        }
                    }
                }
                currentDocUri = if (foundDocId != null) {
                    DocumentsContract.buildDocumentUriUsingTree(treeUri, foundDocId)
                } else {
                    DocumentsContract.createDocument(
                        context.contentResolver, currentDocUri, DocumentsContract.Document.MIME_TYPE_DIR, seg
                    ) ?: return null
                }
            }
            currentDocUri
        } catch (_: Exception) {
            null
        }
    }

    private fun createMediaMuxer(fileName: String, state: CameraState): MediaMuxer? {
        return try {
            val treeStr = state.externalTreeUri
            if (state.storageMode == StorageMode.EXTERNAL && !treeStr.isNullOrBlank()) {
                val treeUri = Uri.parse(treeStr)
                // Create standard Sony structure: DCIM/ and PRIVATE/M4ROOT/CLIP/
                ensureSafDir(treeUri, listOf("DCIM"))
                val clipDir = ensureSafDir(treeUri, listOf("PRIVATE", "M4ROOT", "CLIP"))
                if (clipDir != null) {
                    val fileUri = DocumentsContract.createDocument(context.contentResolver, clipDir, "video/mp4", fileName)
                    if (fileUri != null) {
                        val fd = context.contentResolver.openFileDescriptor(fileUri, "rw")
                        if (fd != null) {
                            outputUri = fileUri
                            activeExternalClipDirUri = clipDir
                            pfd = fd
                            return MediaMuxer(fd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                        }
                    }
                }
            }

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

            val outIdx = try { codec.dequeueOutputBuffer(info, 10_000) } catch (_: Exception) { break }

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
                                if (isKey || skippedNonKeyFrames >= 15) gotKeyFrame = true
                                else skippedNonKeyFrames++
                            }
                            if (gotKeyFrame) {
                                if (firstVideoPtsUs < 0L) firstVideoPtsUs = info.presentationTimeUs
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
                if (!recording && stopRequestedAtMs > 0L && System.currentTimeMillis() - stopRequestedAtMs > 400L) break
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
        try { rec.startRecording() } catch (_: Exception) { return }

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
                        val bytesToWrite = (readShorts * 2).coerceAtMost(inBuf.capacity())
                        val shortsToWrite = bytesToWrite / 2
                        for (i in 0 until shortsToWrite) {
                            val s = pcmShorts[i].toInt()
                            inBuf.put((s and 0xFF).toByte())
                            inBuf.put(((s shr 8) and 0xFF).toByte())
                        }
                        val ptsUs = (totalSamples * 1_000_000L) / sampleRate
                        totalSamples += (shortsToWrite / channels)
                        try { codec.queueInputBuffer(inIdx, 0, bytesToWrite, ptsUs, 0) } catch (_: Exception) {}
                    }
                }
            }
            drainAudioOutput(codec, info, writeInfo, timeoutUs = 0)
        }

        try { rec.stop() } catch (_: Exception) {}
        val eosInIdx = try { codec.dequeueInputBuffer(50_000) } catch (_: Exception) { -1 }
        if (eosInIdx >= 0) {
            val eosPtsUs = (totalSamples * 1_000_000L) / sampleRate
            try { codec.queueInputBuffer(eosInIdx, 0, 0, eosPtsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM) } catch (_: Exception) {}
        }
        val flushStart = System.currentTimeMillis()
        while (System.currentTimeMillis() - flushStart < 350L) {
            if (drainAudioOutput(codec, info, writeInfo, timeoutUs = 10_000)) break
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
                            if (firstAudioPtsUs < 0L) firstAudioPtsUs = info.presentationTimeUs
                            var relPtsUs = (info.presentationTimeUs - firstAudioPtsUs).coerceAtLeast(0L)
                            if (lastAudioPtsUs >= 0L && relPtsUs <= lastAudioPtsUs) {
                                relPtsUs = lastAudioPtsUs + 21_333L
                            }
                            lastAudioPtsUs = relPtsUs

                            writeInfo.set(info.offset, info.size, relPtsUs, 0)
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            try { muxer?.writeSampleData(audioTrackIndex, outBuf, writeInfo) } catch (_: Exception) {}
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
                val params = Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }
                videoCodec?.setParameters(params)
            } catch (_: Exception) {}
        }
    }

    private fun computeAndReportVu(pcm: ShortArray, count: Int, channels: Int) {
        val now = System.currentTimeMillis()
        if (now - lastVuReportMs < 55L) return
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
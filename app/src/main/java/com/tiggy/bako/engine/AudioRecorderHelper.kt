package com.tiggy.bako.engine

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.net.Uri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/**
 * Real-time offline microphone recorder writing 16 kHz mono PCM16 WAV files directly on device,
 * plus MediaCodec-based audio/video decoder so any imported MP3/M4A/OGG/MP4 can be transcribed locally.
 */
class AudioRecorderHelper(private val scope: CoroutineScope) {
    companion object {
        const val SAMPLE_RATE = 16_000
        private const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
        private const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
        private const val MAX_IMPORT_DURATION_SEC = 1800 // 30 minutes safety cap

        /** Decodes any Android-supported audio/video URI into a 16 kHz mono PCM16 WAV file. */
        suspend fun decodeAudioUriToMono16kWav(
            context: Context,
            uri: Uri,
            destWav: File,
            maxDurationSec: Int = MAX_IMPORT_DURATION_SEC
        ): Float = withContext(Dispatchers.IO) {
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(context, uri, null)
                var audioTrackIndex = -1
                var format: MediaFormat? = null
                for (i in 0 until extractor.trackCount) {
                    val f = extractor.getTrackFormat(i)
                    val mime = f.getString(MediaFormat.KEY_MIME).orEmpty()
                    if (mime.startsWith("audio/")) {
                        audioTrackIndex = i
                        format = f
                        break
                    }
                }
                check(audioTrackIndex >= 0 && format != null) { "所选文件不包含可解码的音轨" }
                extractor.selectTrack(audioTrackIndex)
                val mime = format.getString(MediaFormat.KEY_MIME)!!
                var srcSampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                var srcChannels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)

                val codec = MediaCodec.createDecoderByType(mime)
                val rawPcmFile = File(destWav.parentFile, "${destWav.nameWithoutExtension}.raw")
                var totalOutSamples = 0L
                val maxOutSamples = maxDurationSec.toLong() * SAMPLE_RATE.toLong()

                try {
                    codec.configure(format, null, null, 0)
                    codec.start()
                    FileOutputStream(rawPcmFile).use { pcmOut ->
                        val info = MediaCodec.BufferInfo()
                        var inputDone = false
                        var outputDone = false
                        var resampleCursor = 0.0

                        while (!outputDone && totalOutSamples < maxOutSamples) {
                            if (!inputDone) {
                                val inIdx = codec.dequeueInputBuffer(10_000)
                                if (inIdx >= 0) {
                                    val inBuf = codec.getInputBuffer(inIdx)
                                    val sampleSize = if (inBuf != null) extractor.readSampleData(inBuf, 0) else -1
                                    if (sampleSize < 0) {
                                        codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                        inputDone = true
                                    } else {
                                        codec.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                                        extractor.advance()
                                    }
                                }
                            }
                            val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                                val outFmt = codec.outputFormat
                                if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                                    srcSampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                                }
                                if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                                    srcChannels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                                }
                            } else if (outIdx >= 0) {
                                val outBuf = codec.getOutputBuffer(outIdx)
                                if (outBuf != null && info.size > 0) {
                                    outBuf.position(info.offset)
                                    outBuf.limit(info.offset + info.size)
                                    val bytes = ByteArray(info.size)
                                    outBuf.get(bytes)
                                    val shortCount = bytes.size / 2
                                    val frames = shortCount / srcChannels
                                    if (frames > 0) {
                                        val mono = FloatArray(frames)
                                        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                                        for (fIdx in 0 until frames) {
                                            var sum = 0f
                                            for (ch in 0 until srcChannels) {
                                                sum += bb.short.toFloat()
                                            }
                                            mono[fIdx] = sum / srcChannels
                                        }
                                        val ratio = srcSampleRate.toDouble() / SAMPLE_RATE.toDouble()
                                        val outChunk = ByteArrayOutputStream()
                                        while (resampleCursor < frames - 1 && totalOutSamples < maxOutSamples) {
                                            val i0 = resampleCursor.toInt()
                                            val frac = (resampleCursor - i0).toFloat()
                                            val v = mono[i0] * (1f - frac) + mono[i0 + 1] * frac
                                            val s16 = v.toInt().coerceIn(-32768, 32767)
                                            outChunk.write(s16 and 0xFF)
                                            outChunk.write((s16 ushr 8) and 0xFF)
                                            totalOutSamples++
                                            resampleCursor += ratio
                                        }
                                        resampleCursor = (resampleCursor - frames).coerceAtLeast(0.0)
                                        if (outChunk.size() > 0) pcmOut.write(outChunk.toByteArray())
                                    }
                                }
                                codec.releaseOutputBuffer(outIdx, false)
                                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                    outputDone = true
                                }
                            }
                        }
                    }
                } finally {
                    runCatching { codec.stop() }
                    runCatching { codec.release() }
                }

                check(totalOutSamples > 0L) { "音频解码结果为空" }
                val dataBytes = totalOutSamples * 2L
                destWav.parentFile?.mkdirs()
                FileOutputStream(destWav).use { out ->
                    out.write(buildWavHeader(dataBytes, SAMPLE_RATE, 1, 16))
                    rawPcmFile.inputStream().use { it.copyTo(out) }
                }
                rawPcmFile.delete()
                totalOutSamples.toFloat() / SAMPLE_RATE.toFloat()
            } finally {
                runCatching { extractor.release() }
            }
        }

        /**
         * Returns true when [file] is already a 16 kHz mono 16-bit PCM WAV file that SenseVoice / audio.cpp
         * can ingest without resampling.
         */
        fun isMono16kPcm16Wav(file: File): Boolean {
            val info = parseWavInfo(file) ?: return false
            return info.audioFormat == 1 &&
                info.channels == 1 &&
                info.sampleRate == SAMPLE_RATE &&
                info.bitsPerSample == 16 &&
                info.dataSize > 0
        }

        /**
         * Pure-Kotlin PCM16 / IEEE-Float32 WAV resampler -> 16 kHz mono 16-bit PCM WAV.
         * Returns true on success, or false when [src] is not an uncompressed PCM/float WAV
         * (e.g. MP3/M4A/OGG), allowing callers to fall back to [decodeAudioUriToMono16kWav].
         */
        fun resamplePcmWavToMono16k(src: File, dest: File, maxDurationSec: Int = MAX_IMPORT_DURATION_SEC): Boolean {
            if (maxDurationSec <= 0) return false
            val info = parseWavInfo(src) ?: return false
            val isPcm16 = info.audioFormat == 1 && info.bitsPerSample == 16
            val isFloat32 = info.audioFormat == 3 && info.bitsPerSample == 32
            if ((!isPcm16 && !isFloat32) || info.channels !in 1..8 || info.sampleRate <= 0 || info.dataSize <= 0) {
                return false
            }
            val bytesPerSample = info.bitsPerSample / 8
            val frameBytes = bytesPerSample * info.channels
            val totalFrames = (info.dataSize / frameBytes)
            if (totalFrames <= 0) return false

            val raw = ByteArray(totalFrames * frameBytes)
            RandomAccessFile(src, "r").use { raf ->
                raf.seek(info.dataOffset.toLong())
                raf.readFully(raw)
            }
            val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            val mono = FloatArray(totalFrames)
            for (f in 0 until totalFrames) {
                var sum = 0f
                for (ch in 0 until info.channels) {
                    sum += if (isPcm16) {
                        bb.short.toFloat()
                    } else {
                        val s = bb.float
                        if (s.isFinite()) s.coerceIn(-1f, 1f) * 32767f else 0f
                    }
                }
                mono[f] = sum / info.channels
            }

            val ratio = info.sampleRate.toDouble() / SAMPLE_RATE.toDouble()
            val maxOutSamples = maxDurationSec.toLong() * SAMPLE_RATE.toLong()
            val outCount = ((totalFrames.toDouble() / ratio).toLong()).coerceIn(1L, maxOutSamples).toInt()
            val outPcm = ByteArray(outCount * 2)
            for (i in 0 until outCount) {
                val pos = i * ratio
                val i0 = pos.toInt().coerceIn(0, totalFrames - 1)
                val i1 = (i0 + 1).coerceAtMost(totalFrames - 1)
                val frac = (pos - i0).toFloat()
                val v = mono[i0] * (1f - frac) + mono[i1] * frac
                val s16 = v.toInt().coerceIn(-32768, 32767)
                outPcm[i * 2] = (s16 and 0xFF).toByte()
                outPcm[i * 2 + 1] = ((s16 ushr 8) and 0xFF).toByte()
            }

            dest.parentFile?.mkdirs()
            FileOutputStream(dest).use { out ->
                out.write(buildWavHeader(outPcm.size.toLong(), SAMPLE_RATE, 1, 16))
                out.write(outPcm)
            }
            return true
        }

        /** Ensures [srcFile] is normalized to 16 kHz mono PCM16 WAV (returns [srcFile] directly if already compatible). */
        suspend fun ensureMono16kWav(context: Context, srcFile: File, destWav: File): File {
            if (isMono16kPcm16Wav(srcFile)) return srcFile
            val resampled = withContext(Dispatchers.IO) {
                runCatching { resamplePcmWavToMono16k(srcFile, destWav) }.getOrDefault(false)
            }
            if (resampled) return destWav
            decodeAudioUriToMono16kWav(context, Uri.fromFile(srcFile), destWav)
            return destWav
        }

        private data class WavChunkInfo(
            val audioFormat: Int,
            val channels: Int,
            val sampleRate: Int,
            val bitsPerSample: Int,
            val dataOffset: Int,
            val dataSize: Int
        )

        private fun parseWavInfo(file: File): WavChunkInfo? {
            if (!file.isFile || file.length() < 44L) return null
            return runCatching {
                RandomAccessFile(file, "r").use { raf ->
                    val riff = ByteArray(12)
                    raf.readFully(riff)
                    if (String(riff, 0, 4, Charsets.US_ASCII) != "RIFF" ||
                        String(riff, 8, 4, Charsets.US_ASCII) != "WAVE"
                    ) return@use null
                    var audioFormat = -1
                    var channels = 0
                    var sampleRate = 0
                    var bitsPerSample = 0
                    var dataOffset = -1
                    var dataSize = 0
                    val hdr = ByteArray(8)
                    val fileLen = raf.length()
                    while (raf.filePointer + 8 <= fileLen) {
                        raf.readFully(hdr)
                        val tag = String(hdr, 0, 4, Charsets.US_ASCII)
                        val chunkLen = ByteBuffer.wrap(hdr, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
                        if (chunkLen < 0) break
                        val payloadPos = raf.filePointer
                        if (tag == "fmt " && chunkLen >= 16 && payloadPos + 16 <= fileLen) {
                            val fmt = ByteArray(16)
                            raf.readFully(fmt)
                            val fbb = ByteBuffer.wrap(fmt).order(ByteOrder.LITTLE_ENDIAN)
                            audioFormat = fbb.short.toInt() and 0xFFFF
                            channels = fbb.short.toInt() and 0xFFFF
                            sampleRate = fbb.int
                            fbb.int // byteRate
                            fbb.short // blockAlign
                            bitsPerSample = fbb.short.toInt() and 0xFFFF
                        } else if (tag == "data") {
                            dataOffset = payloadPos.toInt()
                            dataSize = minOf(chunkLen.toLong(), fileLen - payloadPos).toInt()
                            if (audioFormat > 0) break
                        }
                        val nextPos = payloadPos + chunkLen.toLong() + (chunkLen and 1)
                        if (nextPos < payloadPos || nextPos > fileLen) break
                        raf.seek(nextPos)
                    }
                    if (audioFormat > 0 && dataOffset > 0 && dataSize > 0) {
                        WavChunkInfo(audioFormat, channels, sampleRate, bitsPerSample, dataOffset, dataSize)
                    } else null
                }
            }.getOrNull()
        }

        internal fun buildWavHeader(dataSize: Long, sampleRate: Int, channels: Int, bitsPerSample: Int): ByteArray {
            val byteRate = sampleRate * channels * bitsPerSample / 8
            val blockAlign = (channels * bitsPerSample / 8).toShort()
            val riffSize = (36L + dataSize).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val dataInt = dataSize.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            return ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray(Charsets.US_ASCII))
                putInt(riffSize)
                put("WAVE".toByteArray(Charsets.US_ASCII))
                put("fmt ".toByteArray(Charsets.US_ASCII))
                putInt(16)
                putShort(1) // PCM
                putShort(channels.toShort())
                putInt(sampleRate)
                putInt(byteRate)
                putShort(blockAlign)
                putShort(bitsPerSample.toShort())
                put("data".toByteArray(Charsets.US_ASCII))
                putInt(dataInt)
            }.array()
        }

        /** Writes 16 kHz mono float32 PCM (`[-1f..1f]`) to a standard 16-bit PCM WAV file. */
        fun writePcmFloatToMono16kWav(samples: FloatArray, outputWav: File): File {
            outputWav.parentFile?.mkdirs()
            val dataBytes = samples.size.toLong() * 2L
            FileOutputStream(outputWav).use { out ->
                out.write(buildWavHeader(dataBytes, SAMPLE_RATE, 1, 16))
                val buf = ByteArray(samples.size * 2)
                for (i in samples.indices) {
                    val v = (samples[i].coerceIn(-1f, 1f) * 32767f).toInt().coerceIn(-32768, 32767)
                    buf[i * 2] = (v and 0xFF).toByte()
                    buf[i * 2 + 1] = ((v ushr 8) and 0xFF).toByte()
                }
                out.write(buf)
                out.flush()
            }
            return outputWav
        }
    }

    private val _isRecording = MutableStateFlow(false)
    val isRecording: StateFlow<Boolean> = _isRecording.asStateFlow()

    /** Real normalized RMS microphone amplitude [0f..1f] computed from live PCM frames. */
    private val _amplitude = MutableStateFlow(0f)
    val amplitude: StateFlow<Float> = _amplitude.asStateFlow()

    private val _elapsedSec = MutableStateFlow(0)
    val elapsedSec: StateFlow<Int> = _elapsedSec.asStateFlow()

    @Volatile private var recordingActive = false
    private var recordJob: Job? = null
    private var currentOutputFile: File? = null
    @Volatile private var recordedSamples = 0L
    @Volatile private var activeSampleRate = SAMPLE_RATE

    @SuppressLint("MissingPermission")
    fun start(
        outputWav: File,
        sampleRate: Int = SAMPLE_RATE,
        chunkSamples: Int = 0,
        enableVoiceEffects: Boolean = false,
        onPcmChunk: ((ShortArray, Int) -> Unit)? = null
    ): Result<Unit> {
        if (_isRecording.value) return Result.failure(IllegalStateException("正在录音中"))
        var chosenRate = sampleRate.coerceIn(16_000, 48_000)
        var minBuf = AudioRecord.getMinBufferSize(chosenRate, CHANNEL_CONFIG, AUDIO_FORMAT)
        if (minBuf <= 0 && chosenRate != SAMPLE_RATE) {
            chosenRate = SAMPLE_RATE
            minBuf = AudioRecord.getMinBufferSize(chosenRate, CHANNEL_CONFIG, AUDIO_FORMAT)
        }
        if (minBuf <= 0) return Result.failure(IllegalStateException("无法初始化麦克风录音缓冲"))
        val bufferSize = maxOf(minBuf * 2, chosenRate) // >= 0.5s buffer
        val audioSource = if (enableVoiceEffects) {
            MediaRecorder.AudioSource.VOICE_COMMUNICATION
        } else {
            MediaRecorder.AudioSource.VOICE_RECOGNITION
        }
        val recorder = try {
            AudioRecord(
                audioSource,
                chosenRate,
                CHANNEL_CONFIG,
                AUDIO_FORMAT,
                bufferSize
            )
        } catch (se: SecurityException) {
            return Result.failure(IllegalStateException("需要麦克风权限才能离线录音", se))
        } catch (t: Throwable) {
            return Result.failure(t)
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { recorder.release() }
            return Result.failure(IllegalStateException("麦克风初始化失败"))
        }

        val aec = if (enableVoiceEffects && AcousticEchoCanceler.isAvailable()) {
            runCatching { AcousticEchoCanceler.create(recorder.audioSessionId)?.apply { enabled = true } }.getOrNull()
        } else null
        val ns = if (enableVoiceEffects && NoiseSuppressor.isAvailable()) {
            runCatching { NoiseSuppressor.create(recorder.audioSessionId)?.apply { enabled = true } }.getOrNull()
        } else null

        outputWav.parentFile?.mkdirs()
        currentOutputFile = outputWav
        activeSampleRate = chosenRate
        recordedSamples = 0L
        recordingActive = true
        _isRecording.value = true
        _amplitude.value = 0f
        _elapsedSec.value = 0

        recordJob = scope.launch(Dispatchers.IO) {
            val readSize = if (chunkSamples > 0) chunkSamples else (chosenRate / 10).coerceAtLeast(1600)
            val shortBuf = ShortArray(readSize)
            val byteBuf = ByteArray(shortBuf.size * 2)
            try {
                FileOutputStream(outputWav).use { out ->
                    out.write(buildWavHeader(0L, chosenRate, 1, 16))
                    recorder.startRecording()
                    val startedAt = System.currentTimeMillis()
                    while (isActive && recordingActive) {
                        val read = recorder.read(shortBuf, 0, shortBuf.size)
                        if (read > 0) {
                            var sumSq = 0.0
                            for (i in 0 until read) {
                                val s = shortBuf[i].toInt()
                                sumSq += s.toDouble() * s.toDouble()
                                byteBuf[i * 2] = (s and 0xFF).toByte()
                                byteBuf[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
                            }
                            out.write(byteBuf, 0, read * 2)
                            recordedSamples += read.toLong()
                            val rms = sqrt(sumSq / read.toDouble()) / 12_000.0
                            _amplitude.value = rms.toFloat().coerceIn(0f, 1f)
                            _elapsedSec.value = ((System.currentTimeMillis() - startedAt) / 1000L).toInt()
                            onPcmChunk?.invoke(shortBuf, read)
                        }
                    }
                    out.flush()
                }
            } finally {
                runCatching { aec?.release() }
                runCatching { ns?.release() }
                runCatching { recorder.stop() }
                runCatching { recorder.release() }
                patchWavHeader(outputWav, recordedSamples * 2L, chosenRate)
                _amplitude.value = 0f
            }
        }
        return Result.success(Unit)
    }

    suspend fun stop(): Pair<File, Float>? {
        if (!_isRecording.value && recordJob == null) return null
        recordingActive = false
        recordJob?.join()
        recordJob = null
        _isRecording.value = false
        val file = currentOutputFile ?: return null
        val duration = recordedSamples.toFloat() / activeSampleRate.toFloat()
        return if (file.isFile && duration >= 0.25f) file to duration else null
    }

    suspend fun cancel() {
        recordingActive = false
        recordJob?.join()
        recordJob = null
        _isRecording.value = false
        _amplitude.value = 0f
        _elapsedSec.value = 0
        currentOutputFile?.delete()
        currentOutputFile = null
    }

    private fun patchWavHeader(wavFile: File, dataBytes: Long, sampleRate: Int) {
        if (!wavFile.isFile || wavFile.length() < 44L) return
        runCatching {
            RandomAccessFile(wavFile, "rw").use { raf ->
                raf.seek(0L)
                raf.write(buildWavHeader(dataBytes, sampleRate, 1, 16))
            }
        }
    }
}

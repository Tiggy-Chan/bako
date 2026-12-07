package com.tiggy.bako.voice

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import com.tiggy.bako.data.ModelStorageConfig
import java.io.Closeable
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Clean-room Silero VAD v6.2 ONNX runtime wrapper for 16 kHz mono float32 PCM audio.
 *
 * Processes 512-sample (32 ms) frames prepended with a 64-sample context tail (`[1, 576]`),
 * maintains recurrent hidden state (`[2, 1, 128]`), and supports both scalar rank-0 and
 * rank-1 `[1]` int64 `sr` tensors across Silero ONNX exports.
 */
class SileroVadEngine private constructor(
    private val env: OrtEnvironment,
    private val session: OrtSession
) : Closeable {
    private val lock = Any()
    private val contextTail = FloatArray(CONTEXT_SAMPLES)
    private val combinedInput = FloatArray(CONTEXT_SAMPLES + CHUNK_SAMPLES)
    private val recurrentState = FloatArray(STATE_ELEMENT_COUNT)
    private var closed = false

    private val inputName: String
    private val stateInputName: String
    private val srInputName: String
    private val outputProbName: String
    private val outputStateName: String
    private var useRank1Sr: Boolean

    init {
        val inNames = session.inputNames
        inputName = inNames.firstOrNull { it.equals("input", ignoreCase = true) }
            ?: inNames.firstOrNull()
            ?: "input"
        stateInputName = inNames.firstOrNull { it.equals("state", ignoreCase = true) } ?: "state"
        srInputName = inNames.firstOrNull { it.equals("sr", ignoreCase = true) } ?: "sr"

        val outNames = session.outputNames
        outputProbName = outNames.firstOrNull { it.equals("output", ignoreCase = true) }
            ?: outNames.firstOrNull()
            ?: "output"
        outputStateName = outNames.firstOrNull { it.equals("stateN", ignoreCase = true) }
            ?: outNames.drop(1).firstOrNull()
            ?: "stateN"

        val srInfo = runCatching { session.inputInfo[srInputName]?.info as? TensorInfo }.getOrNull()
        useRank1Sr = srInfo != null && srInfo.shape.size == 1
    }

    /**
     * Evaluates speech probability in `[0f, 1f]` for a single 512-sample (32 ms) 16 kHz PCM chunk.
     * Chunks shorter than 512 samples are zero-padded; longer chunks use their first 512 samples.
     */
    fun processChunk(pcm512: FloatArray): Float = synchronized(lock) {
        check(!closed) { "SileroVadEngine has been closed" }

        System.arraycopy(contextTail, 0, combinedInput, 0, CONTEXT_SAMPLES)
        val copyLen = min(pcm512.size, CHUNK_SAMPLES)
        if (copyLen > 0) {
            System.arraycopy(pcm512, 0, combinedInput, CONTEXT_SAMPLES, copyLen)
        }
        if (copyLen < CHUNK_SAMPLES) {
            combinedInput.fill(0f, CONTEXT_SAMPLES + copyLen, CONTEXT_SAMPLES + CHUNK_SAMPLES)
        }

        val prob = try {
            runInference(useRank1Sr)
        } catch (firstErr: Exception) {
            val altRank1 = !useRank1Sr
            val retryResult = runCatching { runInference(altRank1) }
            if (retryResult.isSuccess) {
                useRank1Sr = altRank1
                retryResult.getOrThrow()
            } else {
                throw firstErr
            }
        }

        // Persist the final 64 samples of the current 512-sample chunk as next chunk's context.
        System.arraycopy(
            combinedInput,
            CONTEXT_SAMPLES + CHUNK_SAMPLES - CONTEXT_SAMPLES,
            contextTail,
            0,
            CONTEXT_SAMPLES
        )
        prob.coerceIn(0f, 1f)
    }

    private fun runInference(rank1Sr: Boolean): Float {
        val srShape = if (rank1Sr) longArrayOf(1L) else longArrayOf()
        val inputTensor = OnnxTensor.createTensor(
            env,
            FloatBuffer.wrap(combinedInput),
            longArrayOf(1L, (CONTEXT_SAMPLES + CHUNK_SAMPLES).toLong())
        )
        val stateTensor = OnnxTensor.createTensor(
            env,
            FloatBuffer.wrap(recurrentState),
            longArrayOf(2L, 1L, 128L)
        )
        val srTensor = OnnxTensor.createTensor(
            env,
            LongBuffer.wrap(longArrayOf(SAMPLE_RATE.toLong())),
            srShape
        )
        return inputTensor.use { inT ->
            stateTensor.use { stT ->
                srTensor.use { srT ->
                    val inputs = mapOf(
                        inputName to inT,
                        stateInputName to stT,
                        srInputName to srT
                    )
                    session.run(inputs).use { results ->
                        val probTensor = (results.get(outputProbName).orElse(null) ?: results[0]) as OnnxTensor
                        val nextStateTensor = (results.get(outputStateName).orElse(null)
                            ?: if (results.size() > 1) results[1] else null) as? OnnxTensor

                        val probFb = probTensor.floatBuffer
                        val prob = if (probFb != null && probFb.remaining() > 0) probFb.get(0) else 0f

                        if (nextStateTensor != null) {
                            val stFb = nextStateTensor.floatBuffer
                            if (stFb != null) {
                                val count = min(stFb.remaining(), recurrentState.size)
                                stFb.get(recurrentState, 0, count)
                            }
                        }
                        if (prob.isFinite()) prob else 0f
                    }
                }
            }
        }
    }

    /** Resets recurrent hidden state and 64-sample audio context between utterances/calls. */
    fun reset() = synchronized(lock) {
        contextTail.fill(0f)
        recurrentState.fill(0f)
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            runCatching { session.close() }
        }
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val CHUNK_SAMPLES = 512
        const val CONTEXT_SAMPLES = 64
        const val CHUNK_DURATION_MS = 32L
        private const val STATE_ELEMENT_COUNT = 2 * 1 * 128

        fun fromFile(modelFile: File): SileroVadEngine {
            require(modelFile.isFile && modelFile.length() > 0L) {
                "Silero VAD ONNX model missing: ${modelFile.absolutePath}"
            }
            val env = OrtEnvironment.getEnvironment()
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(1)
                setInterOpNumThreads(1)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            }
            return try {
                val session = env.createSession(modelFile.absolutePath, opts)
                SileroVadEngine(env, session)
            } finally {
                runCatching { opts.close() }
            }
        }

        fun fromBytes(modelBytes: ByteArray): SileroVadEngine {
            require(modelBytes.isNotEmpty()) { "Silero VAD ONNX model bytes empty" }
            val env = OrtEnvironment.getEnvironment()
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(1)
                setInterOpNumThreads(1)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            }
            return try {
                val session = env.createSession(modelBytes, opts)
                SileroVadEngine(env, session)
            } finally {
                runCatching { opts.close() }
            }
        }
    }
}

/**
 * Pure-Kotlin Whisper-Tiny log-mel spectrogram frontend for Smart-Turn v3.2.
 *
 * Zero Android or native dependencies — 100% JVM unit-testable and thread-safe.
 *
 * Pipeline:
 * 1. 8-second windowing (128,000 samples @ 16 kHz): keep tail if longer, left-pad zeros if shorter.
 * 2. Zero-mean, unit-variance waveform normalization: `(x - mean) / sqrt(var + 1e-7)`.
 * 3. Reflect padding of 200 samples on each side (`center = true`).
 * 4. Periodic Hann window (`n_fft = 400`, `hop_length = 160`) + exact mixed-radix 400-point FFT
 *    (`400 = 16 * 25`) yielding 800 frames (final 801st frame dropped) of 201-bin `|STFT|^2`.
 * 5. 80-bin Slaney-normalized triangular mel filterbank (`0..8000 Hz`).
 * 6. `log10(max(mel, 1e-10))`, clamp `>= max - 8.0`, scale `(logSpec + 4.0) / 4.0`
 *    into a `[80, 800]` row-major `FloatArray(64_000)`.
 */
object WhisperMelExtractor {
    const val SAMPLE_RATE = 16_000
    const val WINDOW_SECONDS = 8
    const val WINDOW_SAMPLES = SAMPLE_RATE * WINDOW_SECONDS // 128,000
    const val N_FFT = 400
    const val HOP_LENGTH = 160
    const val PAD_SAMPLES = N_FFT / 2 // 200
    const val N_FREQ_BINS = N_FFT / 2 + 1 // 201
    const val N_MELS = 80
    const val N_FRAMES = 800
    const val OUTPUT_SIZE = N_MELS * N_FRAMES // 64,000

    private const val NORM_EPS = 1e-7
    private const val LOG_FLOOR = 1e-10
    private const val DYNAMIC_RANGE_DB = 8.0

    // Periodic Hann window matching torch.hann_window(400, periodic=True)
    private val HANN_WINDOW = DoubleArray(N_FFT) { n ->
        0.5 * (1.0 - cos(2.0 * PI * n / N_FFT))
    }

    // 25-point real DFT tables for k2 = 0..12 (conjugate symmetry fills k2 = 13..24)
    private const val N1 = 16
    private const val N2 = 25
    private const val N2_HALF = 13 // 0..12 inclusive

    private val COS25 = DoubleArray(N2_HALF * N2) { idx ->
        val k2 = idx / N2
        val n2 = idx % N2
        cos(2.0 * PI * n2 * k2 / N2)
    }

    private val SIN25 = DoubleArray(N2_HALF * N2) { idx ->
        val k2 = idx / N2
        val n2 = idx % N2
        sin(2.0 * PI * n2 * k2 / N2)
    }

    // Cooley-Tukey twiddle factors W_400^(n1 * k2) = exp(-i * 2*pi * n1 * k2 / 400)
    private val TW400_RE = DoubleArray(N2 * N1) { idx ->
        val k2 = idx / N1
        val n1 = idx % N1
        cos(2.0 * PI * n1 * k2 / N_FFT)
    }

    private val TW400_IM = DoubleArray(N2 * N1) { idx ->
        val k2 = idx / N1
        val n1 = idx % N1
        -sin(2.0 * PI * n1 * k2 / N_FFT)
    }

    // 16-point radix-2 FFT twiddles per butterfly size (len = 2, 4, 8, 16)
    private val FFT16_RE = arrayOf(
        DoubleArray(1) { j -> cos(-2.0 * PI * j / 2.0) },
        DoubleArray(2) { j -> cos(-2.0 * PI * j / 4.0) },
        DoubleArray(4) { j -> cos(-2.0 * PI * j / 8.0) },
        DoubleArray(8) { j -> cos(-2.0 * PI * j / 16.0) }
    )

    private val FFT16_IM = arrayOf(
        DoubleArray(1) { j -> sin(-2.0 * PI * j / 2.0) },
        DoubleArray(2) { j -> sin(-2.0 * PI * j / 4.0) },
        DoubleArray(4) { j -> sin(-2.0 * PI * j / 8.0) },
        DoubleArray(8) { j -> sin(-2.0 * PI * j / 16.0) }
    )

    // Precomputed sparse Slaney-normalized 80-bin mel filterbank over 201 FFT bins (0..8000 Hz)
    private val MEL_FILTER_START = IntArray(N_MELS)
    private val MEL_FILTER_END = IntArray(N_MELS) // exclusive
    private val MEL_FILTER_WEIGHTS: Array<DoubleArray> = buildSlaneyMelFilterbank()

    // Precomputed exact mel-filterbank energies of a unit-constant (1.0) Hann-windowed 400-pt frame.
    // Because STFT power is quadratic in amplitude, any frame of constant sample value `c` has
    // exact mel energy `c * c * HANN_CONST_MEL_ENERGY[m]` with zero FFT work!
    private val HANN_CONST_MEL_ENERGY: DoubleArray = run {
        val unitPower = computeFft400PowerSpectrum(HANN_WINDOW.copyOf())
        DoubleArray(N_MELS) { m ->
            val start = MEL_FILTER_START[m]
            val end = MEL_FILTER_END[m]
            val weights = MEL_FILTER_WEIGHTS[m]
            var e = 0.0
            var wi = 0
            for (b in start until end) e += weights[wi++] * unitPower[b]
            e
        }
    }

    /**
     * Fits arbitrary-length 16 kHz mono PCM into the exact 8-second (128,000-sample) window:
     * keeps the tail if longer, or left-pads zeros if shorter so speech ends at the right edge.
     */
    fun prepareWindow(pcm16k: FloatArray): FloatArray {
        if (pcm16k.size == WINDOW_SAMPLES) return pcm16k.copyOf()
        val window = FloatArray(WINDOW_SAMPLES)
        if (pcm16k.size > WINDOW_SAMPLES) {
            System.arraycopy(pcm16k, pcm16k.size - WINDOW_SAMPLES, window, 0, WINDOW_SAMPLES)
        } else if (pcm16k.isNotEmpty()) {
            System.arraycopy(pcm16k, 0, window, WINDOW_SAMPLES - pcm16k.size, pcm16k.size)
        }
        return window
    }

    /**
     * Extracts `[80, 800]` row-major log-mel features (`FloatArray(64_000)`) for Smart-Turn v3.2.
     */
    fun extract(pcm16k: FloatArray): FloatArray {
        // 1. Right-aligned 8-second window mean/variance without allocating intermediate FloatArray(128_000).
        val rawLen = pcm16k.size
        val copyLen = min(rawLen, WINDOW_SAMPLES)
        val srcStart = rawLen - copyLen
        val zeroPrefixLen = WINDOW_SAMPLES - copyLen // leading zero-padded samples

        var sum = 0.0
        for (i in 0 until copyLen) {
            val s = pcm16k[srcStart + i].toDouble()
            if (s.isFinite()) sum += s
        }
        val mean = sum / WINDOW_SAMPLES
        var varSum = zeroPrefixLen.toDouble() * mean * mean
        for (i in 0 until copyLen) {
            val raw = pcm16k[srcStart + i].toDouble()
            val d = (if (raw.isFinite()) raw else 0.0) - mean
            varSum += d * d
        }
        val invStd = 1.0 / sqrt(varSum / WINDOW_SAMPLES + NORM_EPS)
        val constNormVal = -mean * invStd

        // Exact analytic skip for all leading frames lying purely inside the constant zero-padded prefix.
        val constEndPadded = if (zeroPrefixLen > PAD_SAMPLES) PAD_SAMPLES + zeroPrefixLen else 0
        val constFrames = if (constEndPadded >= N_FFT) {
            min(N_FRAMES, (constEndPadded - N_FFT) / HOP_LENGTH + 1)
        } else 0

        // Allocate padded buffer ONLY for the active tail starting at `constFrames * HOP_LENGTH`!
        val activeStartPadded = constFrames * HOP_LENGTH
        val totalPaddedLen = WINDOW_SAMPLES + 2 * PAD_SAMPLES
        val activePaddedLen = totalPaddedLen - activeStartPadded
        val activePadded = if (constFrames < N_FRAMES) DoubleArray(activePaddedLen) else DoubleArray(0)
        if (constFrames < N_FRAMES) {
            val nonConstStartPadded = PAD_SAMPLES + zeroPrefixLen
            val fillEnd = min(activePaddedLen, max(0, nonConstStartPadded - activeStartPadded))
            if (fillEnd > 0) java.util.Arrays.fill(activePadded, 0, fillEnd, constNormVal)
            // Left reflect pad (only needed when activeStartPadded < PAD_SAMPLES, i.e. constFrames == 0)
            val mainStart = max(PAD_SAMPLES, activeStartPadded)
            val mainEnd = PAD_SAMPLES + WINDOW_SAMPLES
            for (p in mainStart until mainEnd) {
                val wIdx = p - PAD_SAMPLES
                if (wIdx >= zeroPrefixLen) {
                    val raw = pcm16k[srcStart + (wIdx - zeroPrefixLen)].toDouble()
                    activePadded[p - activeStartPadded] = ((if (raw.isFinite()) raw else 0.0) - mean) * invStd
                }
            }
            if (activeStartPadded < PAD_SAMPLES) {
                for (i in activeStartPadded until PAD_SAMPLES) {
                    activePadded[i - activeStartPadded] = activePadded[PAD_SAMPLES + (PAD_SAMPLES - i) - activeStartPadded]
                }
            }
            // Right reflect pad
            for (i in 0 until PAD_SAMPLES) {
                val dstIdx = PAD_SAMPLES + WINDOW_SAMPLES + i - activeStartPadded
                val srcIdx = PAD_SAMPLES + WINDOW_SAMPLES - 2 - i - activeStartPadded
                activePadded[dstIdx] = activePadded[srcIdx]
            }
        }

        // Write log10 directly into FloatArray(64_000) — eliminates 512 KB DoubleArray(64_000) allocation!
        val features = FloatArray(OUTPUT_SIZE)
        var maxLog = Float.NEGATIVE_INFINITY

        if (constFrames > 0) {
            val c2 = constNormVal * constNormVal
            for (m in 0 until N_MELS) {
                val lv = log10(max(c2 * HANN_CONST_MEL_ENERGY[m], LOG_FLOOR)).toFloat()
                if (lv > maxLog) maxLog = lv
                val rowBase = m * N_FRAMES
                java.util.Arrays.fill(features, rowBase, rowBase + constFrames, lv)
            }
        }

        if (constFrames < N_FRAMES) {
            val frameBuf = DoubleArray(N_FFT)
            val stageRe = DoubleArray(N1 * N2)
            val stageIm = DoubleArray(N1 * N2)
            val fft16Re = DoubleArray(N1)
            val fft16Im = DoubleArray(N1)
            val powerBins = DoubleArray(N_FREQ_BINS)
            val tRe = DoubleArray(25)
            val tIm = DoubleArray(25)

            for (frame in constFrames until N_FRAMES) {
                val offset = frame * HOP_LENGTH - activeStartPadded
                for (n in 0 until N_FFT) {
                    frameBuf[n] = activePadded[offset + n] * HANN_WINDOW[n]
                }
                computeFft400PowerSpectrum(frameBuf, stageRe, stageIm, fft16Re, fft16Im, powerBins, tRe, tIm)

                for (m in 0 until N_MELS) {
                    val start = MEL_FILTER_START[m]
                    val end = MEL_FILTER_END[m]
                    val weights = MEL_FILTER_WEIGHTS[m]
                    var energy = 0.0
                    var wi = 0
                    for (b in start until end) energy += weights[wi++] * powerBins[b]
                    val lv = log10(max(energy, LOG_FLOOR)).toFloat()
                    features[m * N_FRAMES + frame] = lv
                    if (lv > maxLog) maxLog = lv
                }
            }
        }

        // 4. In-place dynamic range clamp & Whisper normalization: (clamp(logSpec, max - 8) + 4) * 0.25.
        val floor = (maxLog - DYNAMIC_RANGE_DB).toFloat()
        if (constFrames > 0) {
            for (m in 0 until N_MELS) {
                val rowBase = m * N_FRAMES
                val constClamped = max(features[rowBase], floor)
                java.util.Arrays.fill(features, rowBase, rowBase + constFrames, (constClamped + 4.0f) * 0.25f)
                for (f in constFrames until N_FRAMES) {
                    val v = features[rowBase + f]
                    features[rowBase + f] = ((if (v > floor) v else floor) + 4.0f) * 0.25f
                }
            }
        } else {
            for (i in 0 until OUTPUT_SIZE) {
                val v = features[i]
                features[i] = ((if (v > floor) v else floor) + 4.0f) * 0.25f
            }
        }
        return features
    }

    /**
     * Exact 400-point real-input power spectrum `|DFT(x)[0..200]|^2` via Cooley-Tukey
     * factorization `400 = 16 * 25`.
     */
    internal fun computeFft400PowerSpectrum(
        input400: DoubleArray,
        stageRe: DoubleArray = DoubleArray(N1 * N2),
        stageIm: DoubleArray = DoubleArray(N1 * N2),
        fft16Re: DoubleArray = DoubleArray(N1),
        fft16Im: DoubleArray = DoubleArray(N1),
        powerOut: DoubleArray = DoubleArray(N_FREQ_BINS),
        tRe: DoubleArray = DoubleArray(0),
        tIm: DoubleArray = DoubleArray(0)
    ): DoubleArray {
        // Stage 1: 16 independent 25-point real DFTs along n2 (stride 16) with conjugate symmetry.
        // Tight loop keeps all accumulators in CPU FP registers (zero stack spill on JVM/ART).
        for (n1 in 0 until N1) {
            var dc = 0.0
            var idx = n1
            for (n2 in 0 until N2) {
                dc += input400[idx]
                idx += N1
            }
            val outBase = n1 * N2
            stageRe[outBase] = dc
            stageIm[outBase] = 0.0

            for (k2 in 1 until N2_HALF) {
                val rowBase = k2 * N2
                var re = 0.0
                var im = 0.0
                var xIdx = n1
                for (n2 in 0 until N2) {
                    val sample = input400[xIdx]
                    re += sample * COS25[rowBase + n2]
                    im -= sample * SIN25[rowBase + n2]
                    xIdx += N1
                }
                stageRe[outBase + k2] = re
                stageIm[outBase + k2] = im
                val mirror = N2 - k2
                stageRe[outBase + mirror] = re
                stageIm[outBase + mirror] = -im
            }
        }

        // Stage 2: Multiply by W_400^(n1 * k2) and execute 25 independent 16-point radix-2 FFTs.
        // Output index k = 25 * k1 + k2; retain k in 0..200.
        for (k2 in 0 until N2) {
            val twBase = k2 * N1
            for (n1 in 0 until N1) {
                val gRe = stageRe[n1 * N2 + k2]
                val gIm = stageIm[n1 * N2 + k2]
                val wRe = TW400_RE[twBase + n1]
                val wIm = TW400_IM[twBase + n1]
                fft16Re[n1] = gRe * wRe - gIm * wIm
                fft16Im[n1] = gRe * wIm + gIm * wRe
            }

            fft16InPlace(fft16Re, fft16Im)

            val maxK1 = if (k2 == 0) 8 else 7 // 25*8 + 0 = 200; 25*7 + 24 = 199
            for (k1 in 0..maxK1) {
                val k = N2 * k1 + k2
                val re = fft16Re[k1]
                val im = fft16Im[k1]
                powerOut[k] = re * re + im * im
            }
        }
        return powerOut
    }

    private fun fft16InPlace(re: DoubleArray, im: DoubleArray) {
        // 4-bit reversal permutation for N = 16: swap (1,8), (2,4), (3,12), (5,10), (7,14), (11,13)
        swap(re, im, 1, 8)
        swap(re, im, 2, 4)
        swap(re, im, 3, 12)
        swap(re, im, 5, 10)
        swap(re, im, 7, 14)
        swap(re, im, 11, 13)

        var len = 2
        var stage = 0
        while (len <= N1) {
            val half = len ushr 1
            val wReTable = FFT16_RE[stage]
            val wImTable = FFT16_IM[stage]
            var start = 0
            while (start < N1) {
                for (j in 0 until half) {
                    val i1 = start + j
                    val i2 = i1 + half
                    val wRe = wReTable[j]
                    val wIm = wImTable[j]
                    val tRe = re[i2] * wRe - im[i2] * wIm
                    val tIm = re[i2] * wIm + im[i2] * wRe
                    val uRe = re[i1]
                    val uIm = im[i1]
                    re[i1] = uRe + tRe
                    im[i1] = uIm + tIm
                    re[i2] = uRe - tRe
                    im[i2] = uIm - tIm
                }
                start += len
            }
            len = len shl 1
            stage++
        }
    }

    private fun swap(re: DoubleArray, im: DoubleArray, a: Int, b: Int) {
        val tr = re[a]
        re[a] = re[b]
        re[b] = tr
        val ti = im[a]
        im[a] = im[b]
        im[b] = ti
    }

    /** Slaney Hz-to-mel scale: linear below 1000 Hz, logarithmic at and above 1000 Hz. */
    internal fun hzToMelSlaney(hz: Double): Double {
        val fMin = 0.0
        val fSp = 200.0 / 3.0
        val minLogHz = 1000.0
        val minLogMel = (minLogHz - fMin) / fSp // 15.0
        val logStep = ln(6.4) / 27.0
        return if (hz >= minLogHz) {
            minLogMel + ln(hz / minLogHz) / logStep
        } else {
            (hz - fMin) / fSp
        }
    }

    /** Inverse Slaney mel-to-Hz conversion. */
    internal fun melToHzSlaney(mel: Double): Double {
        val fMin = 0.0
        val fSp = 200.0 / 3.0
        val minLogHz = 1000.0
        val minLogMel = (minLogHz - fMin) / fSp // 15.0
        val logStep = ln(6.4) / 27.0
        return if (mel >= minLogMel) {
            minLogHz * exp(logStep * (mel - minLogMel))
        } else {
            fMin + fSp * mel
        }
    }

    private fun buildSlaneyMelFilterbank(): Array<DoubleArray> {
        val fMin = 0.0
        val fMax = SAMPLE_RATE / 2.0 // 8000 Hz
        val minMel = hzToMelSlaney(fMin)
        val maxMel = hzToMelSlaney(fMax)

        val filterFreqs = DoubleArray(N_MELS + 2) { m ->
            val mel = minMel + (maxMel - minMel) * m / (N_MELS + 1)
            melToHzSlaney(mel)
        }
        val fftFreqs = DoubleArray(N_FREQ_BINS) { b ->
            b.toDouble() * SAMPLE_RATE / N_FFT
        }

        return Array(N_MELS) { m ->
            val fLeft = filterFreqs[m]
            val fCenter = filterFreqs[m + 1]
            val fRight = filterFreqs[m + 2]
            val enorm = 2.0 / (fRight - fLeft) // Slaney area normalization

            val dense = DoubleArray(N_FREQ_BINS)
            var firstNonZero = -1
            var lastNonZero = -1
            for (b in 0 until N_FREQ_BINS) {
                val f = fftFreqs[b]
                val lower = (f - fLeft) / (fCenter - fLeft)
                val upper = (fRight - f) / (fRight - fCenter)
                val w = max(0.0, min(lower, upper)) * enorm
                if (w > 0.0) {
                    dense[b] = w
                    if (firstNonZero < 0) firstNonZero = b
                    lastNonZero = b
                }
            }
            if (firstNonZero < 0) {
                MEL_FILTER_START[m] = 0
                MEL_FILTER_END[m] = 0
                DoubleArray(0)
            } else {
                MEL_FILTER_START[m] = firstNonZero
                MEL_FILTER_END[m] = lastNonZero + 1
                dense.copyOfRange(firstNonZero, lastNonZero + 1)
            }
        }
    }
}

/**
 * Clean-room Smart-Turn v3.2 ONNX runtime wrapper (`smart-turn-v3.2-cpu.onnx`, BSD-2-Clause).
 *
 * Feeds `[1, 80, 800]` Whisper log-mel features into `input_features` and reads `logits` `[1, 1]`,
 * which in Smart-Turn v3.2 is **already post-sigmoid probability in `(0, 1)`** (do NOT apply
 * sigmoid a second time).
 */
class SmartTurnEngine private constructor(
    private val env: OrtEnvironment,
    private val session: OrtSession
) : Closeable {
    private val lock = Any()
    private var closed = false

    private val inputName: String = session.inputNames
        .firstOrNull { it.equals("input_features", ignoreCase = true) }
        ?: session.inputNames.firstOrNull()
        ?: "input_features"

    private val outputName: String = session.outputNames
        .firstOrNull { it.equals("logits", ignoreCase = true) }
        ?: session.outputNames.firstOrNull()
        ?: "logits"

    /** Computes semantic turn-completion probability in `[0f, 1f]` directly from 16 kHz PCM. */
    fun predictFromPcm(pcm16k: FloatArray): Float {
        val features = WhisperMelExtractor.extract(pcm16k)
        return predictFromFeatures(features)
    }

    /** Computes semantic turn-completion probability in `[0f, 1f]` from `[80, 800]` log-mel features. */
    fun predictFromFeatures(features: FloatArray): Float = synchronized(lock) {
        check(!closed) { "SmartTurnEngine has been closed" }
        require(features.size == WhisperMelExtractor.OUTPUT_SIZE) {
            "Expected ${WhisperMelExtractor.OUTPUT_SIZE} log-mel features, got ${features.size}"
        }
        val shape = longArrayOf(1L, WhisperMelExtractor.N_MELS.toLong(), WhisperMelExtractor.N_FRAMES.toLong())
        OnnxTensor.createTensor(env, FloatBuffer.wrap(features), shape).use { inputTensor ->
            session.run(mapOf(inputName to inputTensor)).use { results ->
                val outTensor = (results.get(outputName).orElse(null) ?: results[0]) as OnnxTensor
                val fb = outTensor.floatBuffer
                val rawProb = if (fb != null && fb.remaining() > 0) fb.get(0) else 0f
                // Smart-Turn v3.2 ONNX output "logits" is already post-sigmoid in (0, 1).
                if (rawProb.isFinite()) rawProb.coerceIn(0f, 1f) else 0f
            }
        }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            runCatching { session.close() }
        }
    }

    companion object {
        fun fromFile(modelFile: File, threads: Int = 2): SmartTurnEngine {
            require(modelFile.isFile && modelFile.length() > 0L) {
                "Smart-Turn ONNX model missing: ${modelFile.absolutePath}"
            }
            val env = OrtEnvironment.getEnvironment()
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(threads.coerceIn(1, 4))
                setInterOpNumThreads(1)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            }
            return try {
                val session = env.createSession(modelFile.absolutePath, opts)
                SmartTurnEngine(env, session)
            } finally {
                runCatching { opts.close() }
            }
        }

        fun fromBytes(modelBytes: ByteArray, threads: Int = 2): SmartTurnEngine {
            require(modelBytes.isNotEmpty()) { "Smart-Turn ONNX model bytes empty" }
            val env = OrtEnvironment.getEnvironment()
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(threads.coerceIn(1, 4))
                setInterOpNumThreads(1)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            }
            return try {
                val session = env.createSession(modelBytes, opts)
                SmartTurnEngine(env, session)
            } finally {
                runCatching { opts.close() }
            }
        }
    }
}

enum class VoiceTurnState {
    Idle,
    Listening,
    SpeechDetected,
    TrailingSilence,
    TurnComplete
}

enum class TurnEvent {
    SpeechStarted,
    BargeIn,
    TurnCompleted,
    Reset
}

data class VoiceTurnConfig(
    val chunkSamples: Int = SileroVadEngine.CHUNK_SAMPLES,
    val chunkDurationMs: Long = SileroVadEngine.CHUNK_DURATION_MS,
    val speechStartThreshold: Float = 0.50f,
    val speechContinueThreshold: Float = 0.35f,
    val bargeInThreshold: Float = 0.72f,
    val minSpeechStartMs: Long = 160L,
    val minBargeInMs: Long = 192L,
    val smartTurnCheckSilenceMs: Long = 400L,
    val smartTurnThreshold: Float = 0.50f,
    val maxTrailingSilenceMs: Long = 1400L,
    val fallbackSilenceMs: Long = 900L,
    val energyNoiseFloorRms: Float = 0.015f
)

data class VoiceTurnTelemetry(
    val state: VoiceTurnState = VoiceTurnState.Idle,
    val vadProb: Float = 0f,
    val turnProb: Float? = null,
    val usingNeuralVad: Boolean = false,
    val usingSmartTurn: Boolean = false,
    val speechDurationMs: Long = 0L,
    val trailingSilenceMs: Long = 0L
)

/**
 * Pure-Kotlin voice activity & semantic turn-end state machine.
 *
 * Combines Silero VAD speech probabilities (with RMS energy fallback when neural VAD is absent),
 * onset hysteresis (rejects short noise bursts < [VoiceTurnConfig.minSpeechStartMs]), sustained
 * higher-threshold barge-in detection during assistant playback, and Smart-Turn semantic
 * end-of-turn confirmation after short trailing silence.
 */
class VoiceTurnCoordinator(
    private val config: VoiceTurnConfig = VoiceTurnConfig(),
    private val neuralVadScorer: ((FloatArray) -> Float)? = null,
    private val vadStateReset: (() -> Unit)? = null,
    private val smartTurnPredictor: ((FloatArray) -> Float)? = null
) {
    private val lock = Any()
    private val preRollChunks = ArrayDeque<FloatArray>()
    private val utteranceRing = FloatArray(WhisperMelExtractor.WINDOW_SAMPLES)
    private var utteranceWritePos = 0
    private var utteranceTotalWritten = 0

    private var currentState: VoiceTurnState = VoiceTurnState.Idle
    private var assistantSpeaking: Boolean = false
    private var pendingSpeechMs: Long = 0L
    private var pendingBargeInMs: Long = 0L
    private var speechDurationMs: Long = 0L
    private var trailingSilenceMs: Long = 0L
    private var smartTurnQueriedForPause: Boolean = false
    private var lastVadProb: Float = 0f
    private var lastTurnProb: Float? = null

    val state: VoiceTurnState
        get() = synchronized(lock) { currentState }

    val telemetry: VoiceTurnTelemetry
        get() = synchronized(lock) {
            VoiceTurnTelemetry(
                state = currentState,
                vadProb = lastVadProb,
                turnProb = lastTurnProb,
                usingNeuralVad = neuralVadScorer != null,
                usingSmartTurn = smartTurnPredictor != null,
                speechDurationMs = speechDurationMs,
                trailingSilenceMs = trailingSilenceMs
            )
        }

    fun startListening(assistantSpeaking: Boolean = false) = synchronized(lock) {
        clearAudioBuffersLocked()
        this.assistantSpeaking = assistantSpeaking
        currentState = VoiceTurnState.Listening
        pendingSpeechMs = 0L
        pendingBargeInMs = 0L
        speechDurationMs = 0L
        trailingSilenceMs = 0L
        smartTurnQueriedForPause = false
        lastVadProb = 0f
        lastTurnProb = null
        vadStateReset?.invoke()
    }

    fun setAssistantSpeaking(speaking: Boolean) = synchronized(lock) {
        if (this.assistantSpeaking != speaking) {
            this.assistantSpeaking = speaking
            pendingBargeInMs = 0L
            pendingSpeechMs = 0L
            preRollChunks.clear()
        }
    }

    fun reset(): TurnEvent = synchronized(lock) {
        clearAudioBuffersLocked()
        currentState = VoiceTurnState.Idle
        assistantSpeaking = false
        pendingSpeechMs = 0L
        pendingBargeInMs = 0L
        speechDurationMs = 0L
        trailingSilenceMs = 0L
        smartTurnQueriedForPause = false
        lastVadProb = 0f
        lastTurnProb = null
        vadStateReset?.invoke()
        TurnEvent.Reset
    }

    /**
     * Feeds a single 16 kHz mono float32 PCM chunk (512 samples / 32 ms) into the turn detector.
     * Returns a [TurnEvent] whenever a state transition of external significance occurs.
     */
    fun processChunk(pcmChunk: FloatArray): TurnEvent? = synchronized(lock) {
        if (currentState == VoiceTurnState.Idle || currentState == VoiceTurnState.TurnComplete) {
            return null
        }

        val vadProb = evaluateVad(pcmChunk)
        lastVadProb = vadProb
        val dt = max(1L, config.chunkDurationMs)

        return when (currentState) {
            VoiceTurnState.Listening -> handleListeningLocked(pcmChunk, vadProb, dt)
            VoiceTurnState.SpeechDetected -> handleSpeechLocked(pcmChunk, vadProb, dt)
            VoiceTurnState.TrailingSilence -> handleTrailingSilenceLocked(pcmChunk, vadProb, dt)
            VoiceTurnState.Idle, VoiceTurnState.TurnComplete -> null
        }
    }

    /** Returns up to the trailing 8 seconds of captured utterance PCM in chronological order. */
    fun snapshotUtterancePcm(): FloatArray = synchronized(lock) {
        val len = min(utteranceTotalWritten, utteranceRing.size)
        if (len == 0) return FloatArray(0)
        val out = FloatArray(len)
        if (utteranceTotalWritten < utteranceRing.size) {
            System.arraycopy(utteranceRing, 0, out, 0, len)
        } else {
            val tailLen = utteranceRing.size - utteranceWritePos
            System.arraycopy(utteranceRing, utteranceWritePos, out, 0, tailLen)
            System.arraycopy(utteranceRing, 0, out, tailLen, utteranceWritePos)
        }
        out
    }

    private fun handleListeningLocked(chunk: FloatArray, vadProb: Float, dt: Long): TurnEvent? {
        if (assistantSpeaking) {
            if (vadProb >= config.bargeInThreshold) {
                enqueuePreRollLocked(chunk)
                pendingBargeInMs += dt
                if (pendingBargeInMs >= config.minBargeInMs) {
                    assistantSpeaking = false
                    currentState = VoiceTurnState.SpeechDetected
                    speechDurationMs = pendingBargeInMs
                    pendingBargeInMs = 0L
                    trailingSilenceMs = 0L
                    smartTurnQueriedForPause = false
                    flushPreRollToUtteranceLocked()
                    return TurnEvent.BargeIn
                }
            } else {
                pendingBargeInMs = 0L
                preRollChunks.clear()
            }
            return null
        }

        if (vadProb >= config.speechStartThreshold) {
            enqueuePreRollLocked(chunk)
            pendingSpeechMs += dt
            if (pendingSpeechMs >= config.minSpeechStartMs) {
                currentState = VoiceTurnState.SpeechDetected
                speechDurationMs = pendingSpeechMs
                pendingSpeechMs = 0L
                trailingSilenceMs = 0L
                smartTurnQueriedForPause = false
                flushPreRollToUtteranceLocked()
                return TurnEvent.SpeechStarted
            }
        } else {
            pendingSpeechMs = 0L
            preRollChunks.clear()
        }
        return null
    }

    private fun handleSpeechLocked(chunk: FloatArray, vadProb: Float, dt: Long): TurnEvent? {
        appendToUtteranceLocked(chunk)
        if (vadProb >= config.speechContinueThreshold) {
            speechDurationMs += dt
            trailingSilenceMs = 0L
            return null
        }
        currentState = VoiceTurnState.TrailingSilence
        trailingSilenceMs = dt
        smartTurnQueriedForPause = false
        return evaluateSilenceCompletionLocked()
    }

    private fun handleTrailingSilenceLocked(chunk: FloatArray, vadProb: Float, dt: Long): TurnEvent? {
        appendToUtteranceLocked(chunk)
        if (vadProb >= config.speechStartThreshold) {
            currentState = VoiceTurnState.SpeechDetected
            speechDurationMs += dt
            trailingSilenceMs = 0L
            smartTurnQueriedForPause = false
            return null
        }
        trailingSilenceMs += dt
        return evaluateSilenceCompletionLocked()
    }

    private fun evaluateSilenceCompletionLocked(): TurnEvent? {
        val predictor = smartTurnPredictor
        if (predictor != null) {
            if (!smartTurnQueriedForPause && trailingSilenceMs >= config.smartTurnCheckSilenceMs) {
                smartTurnQueriedForPause = true
                val prob = runCatching { predictor.invoke(snapshotUtterancePcm()) }
                    .getOrDefault(0f)
                    .let { if (it.isFinite()) it.coerceIn(0f, 1f) else 0f }
                lastTurnProb = prob
                if (prob >= config.smartTurnThreshold) {
                    currentState = VoiceTurnState.TurnComplete
                    return TurnEvent.TurnCompleted
                }
            }
            if (trailingSilenceMs >= config.maxTrailingSilenceMs) {
                currentState = VoiceTurnState.TurnComplete
                return TurnEvent.TurnCompleted
            }
            return null
        }

        val noSmartTurnLimit = min(config.fallbackSilenceMs, config.maxTrailingSilenceMs)
        if (trailingSilenceMs >= noSmartTurnLimit) {
            currentState = VoiceTurnState.TurnComplete
            return TurnEvent.TurnCompleted
        }
        return null
    }

    private fun evaluateVad(chunk: FloatArray): Float {
        val scorer = neuralVadScorer
        if (scorer != null) {
            return runCatching { scorer.invoke(chunk) }
                .getOrElse { computeEnergySpeechProb(chunk, config.energyNoiseFloorRms) }
                .let { if (it.isFinite()) it.coerceIn(0f, 1f) else 0f }
        }
        return computeEnergySpeechProb(chunk, config.energyNoiseFloorRms)
    }

    private fun enqueuePreRollLocked(chunk: FloatArray) {
        val maxChunks = max(2, ((max(config.minSpeechStartMs, config.minBargeInMs) / max(1L, config.chunkDurationMs)) + 2).toInt())
        if (preRollChunks.size >= maxChunks) preRollChunks.removeFirst()
        preRollChunks.addLast(chunk.copyOf())
    }

    private fun flushPreRollToUtteranceLocked() {
        while (preRollChunks.isNotEmpty()) {
            appendToUtteranceLocked(preRollChunks.removeFirst())
        }
    }

    private fun appendToUtteranceLocked(chunk: FloatArray) {
        if (chunk.isEmpty()) return
        val cap = utteranceRing.size
        var srcOffset = 0
        var remaining = chunk.size
        if (remaining >= cap) {
            srcOffset = remaining - cap
            remaining = cap
            utteranceWritePos = 0
            utteranceTotalWritten = cap
        }
        while (remaining > 0) {
            val spaceToEnd = cap - utteranceWritePos
            val toCopy = min(remaining, spaceToEnd)
            System.arraycopy(chunk, srcOffset, utteranceRing, utteranceWritePos, toCopy)
            utteranceWritePos = (utteranceWritePos + toCopy) % cap
            utteranceTotalWritten = min(cap, utteranceTotalWritten + toCopy)
            srcOffset += toCopy
            remaining -= toCopy
        }
    }

    private fun clearAudioBuffersLocked() {
        preRollChunks.clear()
        utteranceWritePos = 0
        utteranceTotalWritten = 0
    }

    companion object {
        /**
         * Lightweight RMS energy fallback probability in `[0f, 1f]` when `silero_vad.onnx`
         * is unavailable on device.
         */
        fun computeEnergySpeechProb(pcm: FloatArray, noiseFloorRms: Float = 0.015f): Float {
            if (pcm.isEmpty()) return 0f
            var sumSq = 0.0
            for (sample in pcm) {
                val s = sample.toDouble()
                if (s.isFinite()) sumSq += s * s
            }
            val rms = sqrt(sumSq / pcm.size)
            val floor = max(1e-4, noiseFloorRms.toDouble())
            // Logistic mapping centered at 1.6x noise floor so quiet room hum stays < 0.15
            // and normal conversational speech (~0.04..0.20 RMS) reliably scores > 0.75.
            val ratio = rms / floor
            val logit = (ratio - 1.6) * 2.4
            return (1.0 / (1.0 + exp(-logit))).toFloat().coerceIn(0f, 1f)
        }
    }
}

/**
 * End-to-end offline ONNX Runtime voice activity & semantic turn detector facade.
 *
 * Looks for `silero_vad.onnx` and `smart-turn-v3.2-cpu.onnx` under APK `assets/speech/` first,
 * then `<modelsRoot>/speech/`, cleanly falling back to RMS energy VAD / timeout turn completion
 * when either model file is not yet installed.
 */
class OrtVoiceTurnDetector private constructor(
    private val sileroVad: SileroVadEngine?,
    private val smartTurn: SmartTurnEngine?,
    val coordinator: VoiceTurnCoordinator
) : Closeable {
    val usingNeuralVad: Boolean get() = sileroVad != null
    val usingSmartTurn: Boolean get() = smartTurn != null
    val state: VoiceTurnState get() = coordinator.state
    val telemetry: VoiceTurnTelemetry get() = coordinator.telemetry

    fun startListening(assistantSpeaking: Boolean = false) {
        coordinator.startListening(assistantSpeaking)
    }

    fun setAssistantSpeaking(speaking: Boolean) {
        coordinator.setAssistantSpeaking(speaking)
    }

    fun processChunk(pcm512: FloatArray): TurnEvent? = coordinator.processChunk(pcm512)

    fun snapshotUtterancePcm(): FloatArray = coordinator.snapshotUtterancePcm()

    fun reset(): TurnEvent = coordinator.reset()

    override fun close() {
        runCatching { sileroVad?.close() }
        runCatching { smartTurn?.close() }
    }

    companion object {
        const val SILERO_VAD_FILENAME = "silero_vad.onnx"
        const val SMART_TURN_FILENAME = "smart-turn-v3.2-cpu.onnx"
        private const val ASSET_SPEECH_DIR = "speech"
        private const val CACHE_SUBDIR = "speech-ort"

        fun create(
            context: Context,
            modelsRoot: File? = null,
            config: VoiceTurnConfig = VoiceTurnConfig()
        ): OrtVoiceTurnDetector {
            val appCtx = context.applicationContext
            val speechDirs = buildList {
                if (modelsRoot != null) add(File(modelsRoot, ASSET_SPEECH_DIR))
                runCatching { ModelStorageConfig.get(appCtx).resolveModalityDirForRead(ASSET_SPEECH_DIR) }
                    .getOrNull()
                    ?.let { dir -> if (none { it.absolutePath == dir.absolutePath }) add(dir) }
            }

            val vadFile = resolveModelFile(appCtx, SILERO_VAD_FILENAME, speechDirs)
            val turnFile = resolveModelFile(appCtx, SMART_TURN_FILENAME, speechDirs)

            val vadEngine = vadFile?.let { file ->
                runCatching { SileroVadEngine.fromFile(file) }.getOrNull()
            }
            val turnEngine = turnFile?.let { file ->
                runCatching { SmartTurnEngine.fromFile(file) }.getOrNull()
            }

            val coordinator = VoiceTurnCoordinator(
                config = config,
                neuralVadScorer = vadEngine?.let { engine -> { chunk -> engine.processChunk(chunk) } },
                vadStateReset = vadEngine?.let { engine -> { engine.reset() } },
                smartTurnPredictor = turnEngine?.let { engine -> { pcm -> engine.predictFromPcm(pcm) } }
            )
            return OrtVoiceTurnDetector(vadEngine, turnEngine, coordinator)
        }

        private fun resolveModelFile(
            context: Context,
            fileName: String,
            externalSpeechDirs: List<File>
        ): File? {
            // 1. Check bundled APK assets/speech/<fileName> and stage into private cache if present.
            val stagedAsset = stageAssetIfPresent(context, "$ASSET_SPEECH_DIR/$fileName", fileName)
            if (stagedAsset != null) return stagedAsset

            // 2. Check <modelsRoot>/speech/<fileName> (and ModelStorageConfig read roots).
            for (dir in externalSpeechDirs) {
                val candidate = File(dir, fileName)
                if (candidate.isFile && candidate.length() > 0L) return candidate
            }
            return null
        }

        private fun stageAssetIfPresent(context: Context, assetPath: String, fileName: String): File? {
            return runCatching {
                val assetList = context.assets.list(ASSET_SPEECH_DIR).orEmpty()
                if (fileName !in assetList) return null

                val cacheDir = File(context.cacheDir, CACHE_SUBDIR).apply { mkdirs() }
                val dest = File(cacheDir, fileName)
                val expectedSize = runCatching {
                    context.assets.openFd(assetPath).use { it.length }
                }.getOrDefault(-1L)
                if (dest.isFile && dest.length() > 0L && (expectedSize <= 0L || dest.length() == expectedSize)) {
                    return dest
                }

                val tmp = File(cacheDir, "$fileName.tmp")
                context.assets.open(assetPath).use { input ->
                    tmp.outputStream().use { output -> input.copyTo(output) }
                }
                if (dest.exists()) dest.delete()
                if (tmp.renameTo(dest)) dest else tmp
            }.getOrNull()
        }
    }
}

package com.tiggy.bako.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class OrtVoiceTurnDetectorTest {

    @Test
    fun whisperMelExtractor_prepareWindow_handlesLeftPaddingAndTailTruncation() {
        val shortPcm = FloatArray(1000) { i -> (i + 1) / 1000f }
        val padded = WhisperMelExtractor.prepareWindow(shortPcm)
        assertEquals(WhisperMelExtractor.WINDOW_SAMPLES, padded.size)
        // Left-padded zeros so speech ends at right edge.
        for (i in 0 until WhisperMelExtractor.WINDOW_SAMPLES - 1000) {
            assertEquals(0f, padded[i], 0f)
        }
        assertEquals(shortPcm.first(), padded[WhisperMelExtractor.WINDOW_SAMPLES - 1000], 1e-6f)
        assertEquals(shortPcm.last(), padded.last(), 1e-6f)

        val longPcm = FloatArray(150_000) { i -> i.toFloat() }
        val truncated = WhisperMelExtractor.prepareWindow(longPcm)
        assertEquals(WhisperMelExtractor.WINDOW_SAMPLES, truncated.size)
        assertEquals(longPcm[150_000 - WhisperMelExtractor.WINDOW_SAMPLES], truncated.first(), 0f)
        assertEquals(longPcm.last(), truncated.last(), 0f)
    }

    @Test
    fun whisperMelExtractor_fft400MatchesReferenceDft() {
        val n = WhisperMelExtractor.N_FFT
        val signal = DoubleArray(n) { i ->
            0.35 +
                0.8 * cos(2.0 * PI * 10 * i / n) +
                0.5 * sin(2.0 * PI * 37 * i / n) -
                0.4 * cos(2.0 * PI * 123 * i / n)
        }
        val fastPower = WhisperMelExtractor.computeFft400PowerSpectrum(signal)
        assertEquals(WhisperMelExtractor.N_FREQ_BINS, fastPower.size)

        var maxErr = 0.0
        for (k in 0 until WhisperMelExtractor.N_FREQ_BINS) {
            var re = 0.0
            var im = 0.0
            for (t in 0 until n) {
                val angle = 2.0 * PI * t * k / n
                re += signal[t] * cos(angle)
                im -= signal[t] * sin(angle)
            }
            val refPower = re * re + im * im
            val err = abs(fastPower[k] - refPower)
            if (err > maxErr) maxErr = err
        }
        assertTrue("Expected mixed-radix 400-pt FFT to match reference DFT (maxErr=$maxErr)", maxErr < 1e-6)
    }

    @Test
    fun whisperMelExtractor_silenceVsSineWave_shapeFiniteAndEnergyContrast() {
        val silence = FloatArray(16_000) { 0f }
        val silentMel = WhisperMelExtractor.extract(silence)
        assertEquals(WhisperMelExtractor.OUTPUT_SIZE, silentMel.size)
        assertTrue(silentMel.all { it.isFinite() })
        // Pure silence produces uniform (-10 + 4) / 4 = -1.5f across all bins/frames.
        assertEquals(-1.5f, silentMel.minOrNull()!!, 1e-4f)
        assertEquals(-1.5f, silentMel.maxOrNull()!!, 1e-4f)

        // 1 second of 1 kHz sine wave -> right-aligned into final 100 frames (700..799).
        val sine1k = FloatArray(16_000) { i ->
            (0.5 * sin(2.0 * PI * 1000.0 * i / WhisperMelExtractor.SAMPLE_RATE)).toFloat()
        }
        val sineMel = WhisperMelExtractor.extract(sine1k)
        assertEquals(WhisperMelExtractor.OUTPUT_SIZE, sineMel.size)
        assertTrue(sineMel.all { it.isFinite() })

        val dynamicSpan = sineMel.maxOrNull()!! - sineMel.minOrNull()!!
        assertTrue("Expected clear dynamic range for 1 kHz tone (span=$dynamicSpan)", dynamicSpan > 1.5f)

        // Compare average energy in left-padded silent frames (0..200) vs right active frames (710..790).
        var silentRegionMean = 0.0
        var activeRegionPeak = Float.NEGATIVE_INFINITY
        for (m in 0 until WhisperMelExtractor.N_MELS) {
            for (t in 0 until 200) {
                silentRegionMean += sineMel[m * WhisperMelExtractor.N_FRAMES + t]
            }
            for (t in 710 until 790) {
                val v = sineMel[m * WhisperMelExtractor.N_FRAMES + t]
                if (v > activeRegionPeak) activeRegionPeak = v
            }
        }
        silentRegionMean /= (WhisperMelExtractor.N_MELS * 200)
        assertTrue(
            "Expected active right-aligned tone peak ($activeRegionPeak) >> left-padded silence ($silentRegionMean)",
            activeRegionPeak - silentRegionMean > 1.5
        )
    }

    @Test
    fun voiceTurnCoordinator_rejectsShortNoiseBurstsAndAppliesHysteresis() {
        var scriptedProb = 0f
        val coordinator = VoiceTurnCoordinator(
            config = VoiceTurnConfig(),
            neuralVadScorer = { scriptedProb }
        )
        val chunk = FloatArray(SileroVadEngine.CHUNK_SAMPLES)
        coordinator.startListening()
        assertEquals(VoiceTurnState.Listening, coordinator.state)

        // 3 chunks (96 ms < 160 ms minSpeechStartMs) followed by silence must be ignored.
        scriptedProb = 0.85f
        repeat(3) { assertNull(coordinator.processChunk(chunk)) }
        scriptedProb = 0.05f
        assertNull(coordinator.processChunk(chunk))
        assertEquals(VoiceTurnState.Listening, coordinator.state)

        // 5 sustained chunks (160 ms) trigger SpeechStarted.
        scriptedProb = 0.80f
        repeat(4) { assertNull(coordinator.processChunk(chunk)) }
        assertEquals(TurnEvent.SpeechStarted, coordinator.processChunk(chunk))
        assertEquals(VoiceTurnState.SpeechDetected, coordinator.state)

        // Hysteresis: prob 0.40 is below start threshold (0.50) but above continue threshold (0.35).
        scriptedProb = 0.40f
        assertNull(coordinator.processChunk(chunk))
        assertEquals(VoiceTurnState.SpeechDetected, coordinator.state)
    }

    @Test
    fun voiceTurnCoordinator_detectsSustainedBargeInDuringAssistantPlayback() {
        var scriptedProb = 0f
        val coordinator = VoiceTurnCoordinator(
            config = VoiceTurnConfig(),
            neuralVadScorer = { scriptedProb }
        )
        val chunk = FloatArray(SileroVadEngine.CHUNK_SAMPLES) { 0.1f }
        coordinator.startListening(assistantSpeaking = true)

        // Moderate prob above speechStartThreshold (0.50) but below bargeInThreshold (0.72) must not interrupt.
        scriptedProb = 0.62f
        repeat(10) { assertNull(coordinator.processChunk(chunk)) }
        assertEquals(VoiceTurnState.Listening, coordinator.state)

        // Short spike (< 192 ms = 6 chunks) must not interrupt.
        scriptedProb = 0.90f
        repeat(4) { assertNull(coordinator.processChunk(chunk)) }
        scriptedProb = 0.10f
        assertNull(coordinator.processChunk(chunk))
        assertEquals(VoiceTurnState.Listening, coordinator.state)

        // Sustained 6 chunks (192 ms) >= 0.72 emits BargeIn and transitions to SpeechDetected.
        scriptedProb = 0.88f
        repeat(5) { assertNull(coordinator.processChunk(chunk)) }
        assertEquals(TurnEvent.BargeIn, coordinator.processChunk(chunk))
        assertEquals(VoiceTurnState.SpeechDetected, coordinator.state)
        assertTrue(coordinator.snapshotUtterancePcm().size >= 6 * SileroVadEngine.CHUNK_SAMPLES)
    }

    @Test
    fun voiceTurnCoordinator_smartTurnCompletesEarlyWhenProbHigh() {
        var scriptedVad = 0.9f
        var smartTurnCalls = 0
        val coordinator = VoiceTurnCoordinator(
            config = VoiceTurnConfig(
                minSpeechStartMs = 160L,
                smartTurnCheckSilenceMs = 400L,
                smartTurnThreshold = 0.50f,
                maxTrailingSilenceMs = 1400L
            ),
            neuralVadScorer = { scriptedVad },
            smartTurnPredictor = { pcm ->
                smartTurnCalls++
                assertTrue(pcm.isNotEmpty())
                0.82f
            }
        )
        val chunk = FloatArray(SileroVadEngine.CHUNK_SAMPLES) { 0.05f }
        coordinator.startListening()

        // Start speech (5 chunks = 160 ms).
        var started = false
        repeat(5) {
            if (coordinator.processChunk(chunk) == TurnEvent.SpeechStarted) started = true
        }
        assertTrue(started)

        // Feed trailing silence: 13 chunks * 32 ms = 416 ms >= 400 ms -> Smart-Turn fires immediately.
        scriptedVad = 0.02f
        var completedAtChunk = -1
        for (i in 1..20) {
            val ev = coordinator.processChunk(chunk)
            if (ev == TurnEvent.TurnCompleted) {
                completedAtChunk = i
                break
            }
        }
        assertEquals(13, completedAtChunk)
        assertEquals(1, smartTurnCalls)
        assertEquals(VoiceTurnState.TurnComplete, coordinator.state)
        assertNotNull(coordinator.telemetry.turnProb)
        assertEquals(0.82f, coordinator.telemetry.turnProb!!, 1e-5f)
        assertTrue(coordinator.telemetry.usingNeuralVad)
        assertTrue(coordinator.telemetry.usingSmartTurn)
    }

    @Test
    fun voiceTurnCoordinator_smartTurnLowProbWaitsUntilMaxSilenceTimeout() {
        var scriptedVad = 0.9f
        var smartTurnCalls = 0
        val coordinator = VoiceTurnCoordinator(
            config = VoiceTurnConfig(
                minSpeechStartMs = 160L,
                smartTurnCheckSilenceMs = 400L,
                smartTurnThreshold = 0.50f,
                maxTrailingSilenceMs = 1400L
            ),
            neuralVadScorer = { scriptedVad },
            smartTurnPredictor = {
                smartTurnCalls++
                0.22f // Model says user isn't finished yet.
            }
        )
        val chunk = FloatArray(SileroVadEngine.CHUNK_SAMPLES) { 0.05f }
        coordinator.startListening()

        repeat(5) { coordinator.processChunk(chunk) }
        assertEquals(VoiceTurnState.SpeechDetected, coordinator.state)

        // Feed silence up to 44 chunks (44 * 32 = 1408 ms >= 1400 ms).
        scriptedVad = 0.02f
        var completedAtChunk = -1
        for (i in 1..50) {
            val ev = coordinator.processChunk(chunk)
            if (i == 13) {
                // Smart-Turn ran at 416 ms, returned 0.22 < 0.50, so turn must NOT complete yet.
                assertNull(ev)
                assertEquals(VoiceTurnState.TrailingSilence, coordinator.state)
                assertEquals(1, smartTurnCalls)
            }
            if (ev == TurnEvent.TurnCompleted) {
                completedAtChunk = i
                break
            }
        }
        assertEquals(44, completedAtChunk)
        assertEquals(1, smartTurnCalls)
        assertEquals(VoiceTurnState.TurnComplete, coordinator.state)
    }

    @Test
    fun voiceTurnCoordinator_energyFallbackWorksWithoutOnnxModels() {
        val silenceChunk = FloatArray(SileroVadEngine.CHUNK_SAMPLES) { 0f }
        val speechChunk = FloatArray(SileroVadEngine.CHUNK_SAMPLES) { i ->
            (0.18 * sin(2.0 * PI * 440.0 * i / SileroVadEngine.SAMPLE_RATE)).toFloat()
        }

        val silenceProb = VoiceTurnCoordinator.computeEnergySpeechProb(silenceChunk)
        val speechProb = VoiceTurnCoordinator.computeEnergySpeechProb(speechChunk)
        assertTrue("Silence energy prob should be low ($silenceProb)", silenceProb < 0.10f)
        assertTrue("Speech energy prob should be high ($speechProb)", speechProb > 0.85f)

        val coordinator = VoiceTurnCoordinator(
            config = VoiceTurnConfig(minSpeechStartMs = 160L, fallbackSilenceMs = 320L)
        )
        coordinator.startListening()
        assertEquals(false, coordinator.telemetry.usingNeuralVad)
        assertEquals(false, coordinator.telemetry.usingSmartTurn)

        var started = false
        repeat(5) {
            if (coordinator.processChunk(speechChunk) == TurnEvent.SpeechStarted) started = true
        }
        assertTrue(started)

        var completed = false
        repeat(12) {
            if (coordinator.processChunk(silenceChunk) == TurnEvent.TurnCompleted) completed = true
        }
        assertTrue(completed)
        assertEquals(VoiceTurnState.TurnComplete, coordinator.state)
        assertEquals(TurnEvent.Reset, coordinator.reset())
        assertEquals(VoiceTurnState.Idle, coordinator.state)
    }
}

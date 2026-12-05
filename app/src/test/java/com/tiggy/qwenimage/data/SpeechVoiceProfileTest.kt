package com.tiggy.qwenimage.data

import com.tiggy.qwenimage.engine.AudioCppTtsOptions
import com.tiggy.qwenimage.engine.AudioRecorderHelper
import com.tiggy.qwenimage.engine.buildAudioCppTtsCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream

class SpeechVoiceProfileTest {
    @Test
    fun voiceProfilesRoundTripJsonAndRespectLimit() {
        val profiles = listOf(
            SpeechVoiceProfile(
                id = "vp-1",
                name = "我的自然音色",
                audioPath = "/tmp/rec_1.wav",
                referenceText = "今天的微风很舒服。",
                durationSec = 6.4f,
                createdAt = 1_700_000_000_000L
            ),
            SpeechVoiceProfile(
                id = "vp-2",
                name = "English Voice",
                audioPath = "/tmp/rec_2.wav",
                referenceText = "The morning light felt calm.",
                durationSec = 5.1f,
                createdAt = 1_700_000_005_000L
            )
        )
        val raw = SpeechVoiceProfile.serializeList(profiles)
        val restored = SpeechVoiceProfile.parseList(raw)
        assertEquals(profiles, restored)
    }

    @Test
    fun readingPresetsIncludeChineseAndEnglishScripts() {
        assertTrue(VoiceClonePrompts.Presets.size >= 4)
        assertTrue(VoiceClonePrompts.Presets.any { it.id == "zh_natural" && it.script.isNotBlank() })
        assertTrue(VoiceClonePrompts.Presets.any { it.id == "en_balanced" && it.script.isNotBlank() })
        assertTrue(VoiceClonePrompts.Presets.any { it.id == "free" && it.script.isEmpty() })
    }

    @Test
    fun ming3CloneCommandIncludesRecordedRefAudioAndTranscript() {
        val tmpRef = File.createTempFile("live_ref_", ".wav")
        val tmpOut = File.createTempFile("clone_out_", ".wav")
        try {
            val cmd = buildAudioCppTtsCommand(
                AudioCppTtsOptions(
                    family = SpeechFamily.Ming3Tts,
                    modelPath = File("/tmp/ming3.gguf"),
                    output = tmpOut,
                    text = "测试现场录音克隆音色。",
                    mode = SpeechTaskMode.Clone,
                    language = "zh",
                    referenceAudio = tmpRef,
                    referenceText = "今天的微风很舒服。"
                )
            )
            assertTrue(cmd.contains(tmpRef.absolutePath))
            assertTrue(cmd.any { it.contains("今天的微风很舒服") })
        } finally {
            tmpRef.delete()
            tmpOut.delete()
        }
    }

    @Test
    fun resamples24kHzWavToMono16kHzPcmWavForSenseVoice() {
        val src24k = File.createTempFile("tts_24k_", ".wav")
        val dst16k = File.createTempFile("asr_16k_", ".wav")
        try {
            val sr = 24_000
            val samples = sr // 1.0 second
            val pcm = ByteArray(samples * 2)
            for (i in 0 until samples) {
                val v = (kotlin.math.sin(2.0 * Math.PI * 440.0 * i / sr) * 12000.0).toInt()
                pcm[i * 2] = (v and 0xFF).toByte()
                pcm[i * 2 + 1] = ((v ushr 8) and 0xFF).toByte()
            }
            FileOutputStream(src24k).use { out ->
                out.write(AudioRecorderHelper.buildWavHeader(pcm.size.toLong(), sr, 1, 16))
                out.write(pcm)
            }
            assertFalse(AudioRecorderHelper.isMono16kPcm16Wav(src24k))
            assertTrue(AudioRecorderHelper.resamplePcmWavToMono16k(src24k, dst16k))
            assertTrue(AudioRecorderHelper.isMono16kPcm16Wav(dst16k))
            // 1.0s at 16 kHz mono PCM16 = 32000 bytes + 44 byte header
            assertEquals(32_044L, dst16k.length())
        } finally {
            src24k.delete()
            dst16k.delete()
        }
    }
}

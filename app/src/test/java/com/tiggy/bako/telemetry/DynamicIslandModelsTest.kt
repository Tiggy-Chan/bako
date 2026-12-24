package com.tiggy.bako.telemetry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DynamicIslandModelsTest {

    @Test
    fun detectCenterCutout_matchesCenteredPunchHoleAndRejectsCornersAndInvalidBounds() {
        // Sample 1264x2780 display, density=4.0, statusBars=140px, cutout=[594..670, bottom=140]
        val pjx = DynamicIslandSelector.detectCenterCutout(
            screenWidthPx = 1264,
            statusBarHeightPx = 140,
            cutoutLeftPx = 594,
            cutoutRightPx = 670,
            cutoutBottomPx = 140,
            density = 4.0f
        )
        assertTrue(pjx.hasCenterCutout)
        assertEquals(19f, pjx.cutoutWidthDp, 0.1f)
        assertEquals(35f, pjx.statusBarHeightDp, 0.1f)

        // Corner cutout should degrade to single centered pill
        val corner = DynamicIslandSelector.detectCenterCutout(
            screenWidthPx = 1080,
            statusBarHeightPx = 96,
            cutoutLeftPx = 24,
            cutoutRightPx = 100,
            cutoutBottomPx = 96,
            density = 3.0f
        )
        assertFalse(corner.hasCenterCutout)
        assertEquals(0f, corner.cutoutWidthDp, 0.01f)

        // No cutout
        val none = DynamicIslandSelector.detectCenterCutout(
            screenWidthPx = 1080,
            statusBarHeightPx = 72,
            cutoutLeftPx = 0,
            cutoutRightPx = 0,
            cutoutBottomPx = 0,
            density = 3.0f
        )
        assertFalse(none.hasCenterCutout)

        // Landscape wide bar where cutout is left-aligned
        val landscape = DynamicIslandSelector.detectCenterCutout(
            screenWidthPx = 2780,
            statusBarHeightPx = 96,
            cutoutLeftPx = 40,
            cutoutRightPx = 180,
            cutoutBottomPx = 96,
            density = 4.0f
        )
        assertFalse(landscape.hasCenterCutout)

        // Negative or out-of-bounds split-screen rects must be rejected safely
        assertFalse(DynamicIslandSelector.detectCenterCutout(1080, 96, -10, 40, 96, 3.0f).hasCenterCutout)
        assertFalse(DynamicIslandSelector.detectCenterCutout(1080, 96, 500, 1100, 96, 3.0f).hasCenterCutout)
        assertFalse(DynamicIslandSelector.detectCenterCutout(1080, 96, 500, 560, 0, 3.0f).hasCenterCutout)
        // Slightly off-center cutout (10% off center) must not claim center island bridge
        assertFalse(DynamicIslandSelector.detectCenterCutout(1000, 120, 360, 420, 120, 3.0f).hasCenterCutout)
    }

    @Test
    fun select_enforcesStrictActivityPriority() {
        val baseSys = SystemTelemetrySnapshot(
            totalRamBytes = 24_000_000_000L,
            availRamBytes = 14_400_000_000L,
            socTempC = 45f,
            gpuBusyPercent = 12f,
            thermalLevel = ThermalLevel.Light
        )
        val idle = DynamicIslandInput(telemetry = PerformanceDockState(system = baseSys))
        val hw = DynamicIslandSelector.select(idle, nowMs = 1_000L)
        assertEquals(DynamicIslandActivityKind.Hardware, hw.primaryKind)
        assertEquals("9.6G", hw.leftText)
        assertEquals("45°", hw.rightText)
        assertEquals(null, hw.extraText)
        assertEquals(MetricSeverity.Normal, hw.severity)

        val hwGpu = DynamicIslandSelector.select(
            DynamicIslandInput(telemetry = PerformanceDockState(system = baseSys.copy(gpuBusyPercent = 42f))),
            nowMs = 1_000L
        )
        assertEquals("G42%", hwGpu.rightText)
        assertEquals("45°", hwGpu.extraText)

        val hwCpu = DynamicIslandSelector.select(
            DynamicIslandInput(telemetry = PerformanceDockState(system = baseSys.copy(cpuPercent = 18f))),
            nowMs = 1_000L
        )
        assertEquals("45°", hwCpu.rightText)
        assertEquals("C18%", hwCpu.extraText)

        val api = idle.copy(localApiRunning = true, localApiPort = 8080)
        assertEquals(DynamicIslandActivityKind.Connectivity, DynamicIslandSelector.select(api, 1_000L).primaryKind)

        val play = api.copy(playingMediaTitle = "Rain Song", playingIsMusic = true)
        assertEquals(DynamicIslandActivityKind.Playback, DynamicIslandSelector.select(play, 1_000L).primaryKind)

        val dl = play.copy(activeDownloadTitle = "Model.gguf", downloadFraction = 0.64f, downloadBytesPerSec = 12_582_912L, downloadQueueCount = 2)
        val dlState = DynamicIslandSelector.select(dl, 1_000L)
        assertEquals(DynamicIslandActivityKind.Download, dlState.primaryKind)
        assertEquals("↓64%", dlState.leftText)
        assertEquals("12.0M/s", dlState.rightText)
        assertEquals("+2", dlState.extraText)

        val infer = dl.copy(
            telemetry = PerformanceDockState(
                system = baseSys,
                workload = ActiveWorkloadTelemetry(
                    modality = "chat",
                    phase = InferencePhase.Decode,
                    decodeTokPerSec = 18.4,
                    backendLabel = "Hexagon HTP · 4×会话",
                    activeUnits = setOf(ComputeUnit.NPU)
                )
            )
        )
        val infState = DynamicIslandSelector.select(infer, 1_000L)
        assertEquals(DynamicIslandActivityKind.Inference, infState.primaryKind)
        assertEquals("DEC", infState.leftText)
        assertEquals("~18.4t/s", infState.rightText)
        assertEquals("HTP×4", infState.extraText)

        // Ensure GPU inference phases never duplicate the GPU percentage in rightText + extraText
        val gpuInf = DynamicIslandSelector.select(
            DynamicIslandInput(
                telemetry = PerformanceDockState(
                    system = baseSys.copy(gpuBusyPercent = 42f),
                    workload = ActiveWorkloadTelemetry(
                        modality = "image",
                        phase = InferencePhase.Diffusion,
                        stepCurrent = 2,
                        stepTotal = 4,
                        backendLabel = "OpenCL",
                        activeUnits = setOf(ComputeUnit.GPU)
                    )
                )
            ),
            1_000L
        )
        assertEquals("G42%", gpuInf.rightText)
        assertEquals("45°", gpuInf.extraText)

        val gpuLoad = DynamicIslandSelector.select(
            DynamicIslandInput(
                telemetry = PerformanceDockState(
                    system = baseSys.copy(gpuBusyPercent = 42f),
                    workload = ActiveWorkloadTelemetry(
                        modality = "image",
                        phase = InferencePhase.Loading,
                        backendLabel = "OpenCL",
                        activeUnits = setOf(ComputeUnit.GPU)
                    )
                )
            ),
            1_000L
        )
        assertEquals("G42%", gpuLoad.rightText)
        assertEquals("45°", gpuLoad.extraText)

        val rec = infer.copy(isRecordingVoice = true, recordingSeconds = 75, recordingAmplitude = 0.5f)
        val recState = DynamicIslandSelector.select(rec, 1_000L)
        assertEquals(DynamicIslandActivityKind.Recording, recState.primaryKind)
        assertEquals("1:15", recState.rightText)

        val approval = rec.copy(pendingApprovalTool = "shell_exec")
        val appState = DynamicIslandSelector.select(approval, 1_000L, approvalLabel = "审批", pairingLabel = "配对")
        assertEquals(DynamicIslandActivityKind.Approval, appState.primaryKind)
        assertEquals("审批", appState.leftText)
        assertEquals(MetricSeverity.Warning, appState.severity)
        assertTrue(appState.isPulsing)

        // NaN progress/metrics must never throw IllegalArgumentException
        val nanDl = DynamicIslandInput(activeDownloadTitle = "bad.gguf", downloadFraction = Float.NaN)
        assertEquals("↓0%", DynamicIslandSelector.select(nanDl, 1_000L).leftText)
    }

    @Test
    fun select_usesSocVsBatteryThermalThresholds() {
        val socWarm = SystemTelemetrySnapshot(
            totalRamBytes = 24_000_000_000L,
            availRamBytes = 14_000_000_000L,
            socTempC = 47f,
            thermalLevel = ThermalLevel.Light
        )
        assertEquals(
            MetricSeverity.Normal,
            DynamicIslandSelector.select(DynamicIslandInput(PerformanceDockState(system = socWarm)), 1_000L).severity
        )

        val batHot = SystemTelemetrySnapshot(
            totalRamBytes = 24_000_000_000L,
            availRamBytes = 14_000_000_000L,
            batteryTempC = 45f,
            thermalLevel = ThermalLevel.Moderate
        )
        assertEquals(
            MetricSeverity.Danger,
            DynamicIslandSelector.select(DynamicIslandInput(PerformanceDockState(system = batHot)), 1_000L).severity
        )
    }
}

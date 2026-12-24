package com.tiggy.bako.telemetry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PerformanceTelemetryTest {

    @Test
    fun parseActiveComputeUnits_handlesAllBackendLabels() {
        assertEquals(
            setOf(ComputeUnit.NPU),
            PerformanceMetricSelector.parseActiveComputeUnits("Hexagon HTP · Hexagon (4×会话)")
        )
        assertEquals(
            setOf(ComputeUnit.NPU, ComputeUnit.CPU),
            PerformanceMetricSelector.parseActiveComputeUnits("Hexagon HTP · Hexagon · 28/32层")
        )
        assertEquals(
            setOf(ComputeUnit.NPU, ComputeUnit.CPU),
            PerformanceMetricSelector.parseActiveComputeUnits("Hexagon HTP · output→CPU")
        )
        assertEquals(
            setOf(ComputeUnit.NPU, ComputeUnit.GPU, ComputeUnit.CPU),
            PerformanceMetricSelector.parseActiveComputeUnits("三端协同 · HTP×4 + OpenCL + CPU")
        )
        assertEquals(
            setOf(ComputeUnit.GPU),
            PerformanceMetricSelector.parseActiveComputeUnits("MNN · OpenCL")
        )
        assertEquals(
            setOf(ComputeUnit.GPU, ComputeUnit.CPU),
            PerformanceMetricSelector.parseActiveComputeUnits("Vulkan 混合 · Adreno (TM) 750")
        )
        assertEquals(
            setOf(ComputeUnit.GPU, ComputeUnit.CPU),
            PerformanceMetricSelector.parseActiveComputeUnits("OpenCL DiT / CPU VAE")
        )
        assertEquals(
            setOf(ComputeUnit.CPU),
            PerformanceMetricSelector.parseActiveComputeUnits("CPU")
        )
        assertEquals(
            emptySet<ComputeUnit>(),
            PerformanceMetricSelector.parseActiveComputeUnits("远端 · Desktop PC")
        )
        assertEquals(
            emptySet<ComputeUnit>(),
            PerformanceMetricSelector.parseActiveComputeUnits("remote-server")
        )
    }

    @Test
    fun selectCompactPills_idleHidesInactiveUnitsAndShowsRamAndCoolTemp() {
        val state = PerformanceDockState(
            system = SystemTelemetrySnapshot(
                totalRamBytes = 12_000_000_000L,
                availRamBytes = 6_000_000_000L,
                cpuPercent = 4.2f,
                gpuBusyPercent = 2.0f,
                batteryTempC = 32.0f,
                thermalLevel = ThermalLevel.Nominal,
                hasHexagonNpu = true
            ),
            workload = ActiveWorkloadTelemetry(phase = InferencePhase.Idle)
        )
        val sel = PerformanceMetricSelector.selectCompactPills(state, maxSlots = 4, nowMs = 100_000L)
        assertEquals(listOf(MetricKind.RAM, MetricKind.TEMP), sel.visible.map { it.kind })
        assertEquals("6.0/12.0G", sel.visible[0].valueText)
        assertEquals("32°C", sel.visible[1].valueText)
        assertEquals(0, sel.hiddenActiveCount)
    }

    @Test
    fun selectCompactPills_npuPrefillAndDecodePrioritizeThroughputAndNpu() {
        val prefillState = PerformanceDockState(
            system = SystemTelemetrySnapshot(
                totalRamBytes = 12_000_000_000L,
                availRamBytes = 5_000_000_000L,
                batteryTempC = 34.0f
            ),
            workload = ActiveWorkloadTelemetry(
                modality = "chat",
                phase = InferencePhase.Prefill,
                backendLabel = "Hexagon HTP · Hexagon (4×会话)",
                activeUnits = setOf(ComputeUnit.NPU),
                prefillElapsedSec = 0.8
            )
        )
        val pfSel = PerformanceMetricSelector.selectCompactPills(prefillState, maxSlots = 4, nowMs = 10_000L)
        assertEquals(MetricKind.PREFILL, pfSel.visible[0].kind)
        assertEquals("0.8s", pfSel.visible[0].valueText)
        assertEquals(MetricKind.NPU, pfSel.visible[1].kind)
        assertEquals("HTP×4", pfSel.visible[1].valueText)

        val decodeState = prefillState.copy(
            workload = prefillState.workload.copy(
                phase = InferencePhase.Decode,
                prefillTokPerSec = 520.0,
                decodeTokPerSec = 24.5
            )
        )
        val decSel = PerformanceMetricSelector.selectCompactPills(decodeState, maxSlots = 4, nowMs = 11_000L)
        assertEquals(listOf(MetricKind.DECODE, MetricKind.NPU, MetricKind.PREFILL, MetricKind.RAM), decSel.visible.map { it.kind })
        assertEquals("24.5t/s", decSel.visible[0].valueText)
        assertEquals("520t/s", decSel.visible[2].valueText)
    }

    @Test
    fun selectCompactPills_diffusionAndOverflowCount() {
        val state = PerformanceDockState(
            system = SystemTelemetrySnapshot(
                totalRamBytes = 12_000_000_000L,
                availRamBytes = 900_000_000L,
                lowMemory = true,
                cpuPercent = 64f,
                gpuBusyPercent = 91f,
                socTempC = 45.2f,
                thermalLevel = ThermalLevel.Severe
            ),
            workload = ActiveWorkloadTelemetry(
                modality = "video",
                phase = InferencePhase.Diffusion,
                backendLabel = "三端协同 · HTP×4 + OpenCL + CPU",
                activeUnits = setOf(ComputeUnit.NPU, ComputeUnit.GPU, ComputeUnit.CPU),
                stepCurrent = 2,
                stepTotal = 4,
                stepSecondsPerIt = 3.1f
            )
        )
        val sel = PerformanceMetricSelector.selectCompactPills(state, maxSlots = 4, nowMs = 20_000L)
        assertEquals(4, sel.visible.size)
        // Expected top 4 priorities: STEP_SPEED(105), RAM danger(99), TEMP danger(98), NPU(92)
        assertEquals(listOf(MetricKind.STEP_SPEED, MetricKind.RAM, MetricKind.TEMP, MetricKind.NPU), sel.visible.map { it.kind })
        assertEquals("2/4 3.1s", sel.visible[0].valueText)
        assertEquals(MetricSeverity.Danger, sel.visible[1].severity)
        assertEquals(MetricSeverity.Danger, sel.visible[2].severity)
        // Hidden active metrics: GPU(90) and CPU(78)
        assertEquals(2, sel.hiddenActiveCount)
    }

    @Test
    fun selectCompactPills_recentThroughputHoldsFor12SecondsThenHides() {
        val completedAt = 50_000L
        val state = PerformanceDockState(
            system = SystemTelemetrySnapshot(
                totalRamBytes = 12_000_000_000L,
                availRamBytes = 7_000_000_000L,
                batteryTempC = 33f
            ),
            workload = ActiveWorkloadTelemetry(
                modality = "chat",
                phase = InferencePhase.Idle,
                backendLabel = "Hexagon HTP · Hexagon",
                activeUnits = setOf(ComputeUnit.NPU),
                prefillTokPerSec = 410.0,
                decodeTokPerSec = 31.2,
                lastCompletedAtMs = completedAt
            )
        )
        val withinWindow = PerformanceMetricSelector.selectCompactPills(state, maxSlots = 4, nowMs = completedAt + 11_000L)
        assertTrue(withinWindow.visible.any { it.kind == MetricKind.DECODE })
        assertTrue(withinWindow.visible.any { it.kind == MetricKind.NPU })
        // After completion, NPU pill stays visible as summary without pretending to be active Accent
        assertEquals(MetricSeverity.Normal, withinWindow.visible.first { it.kind == MetricKind.NPU }.severity)

        val expired = PerformanceMetricSelector.selectCompactPills(state, maxSlots = 4, nowMs = completedAt + 12_001L)
        assertTrue(expired.visible.none { it.kind == MetricKind.DECODE })
        assertTrue(expired.visible.none { it.kind == MetricKind.NPU })
        assertEquals(listOf(MetricKind.RAM, MetricKind.TEMP), expired.visible.map { it.kind })

        // Remote estimates carry '~' prefix
        val remoteEst = state.copy(
            workload = state.workload.copy(isRemote = true, isEstimate = true, activeUnits = emptySet())
        )
        val estSel = PerformanceMetricSelector.selectCompactPills(remoteEst, maxSlots = 4, nowMs = completedAt + 5_000L)
        assertEquals("~31.2t/s", estSel.visible.first { it.kind == MetricKind.DECODE }.valueText)
        assertTrue(estSel.visible.none { it.kind == MetricKind.NPU })
    }

    @Test
    fun parseProcPidStatTicks_handlesSpacesAndParenthesesInComm() {
        val normal = "1234 (com.tiggy.bako) S 100 100 100 0 -1 4194304 10 0 0 0 250 150 0 0 20 0 12 0 12345"
        assertEquals(400L, AndroidHardwareSensorReader.parseProcPidStatTicks(normal))

        val tricky = "5678 (bako :engine (v2)) R 100 100 100 0 -1 4194304 10 0 0 0 1200 300 0 0 20 0 8 0 9999"
        assertEquals(1500L, AndroidHardwareSensorReader.parseProcPidStatTicks(tricky))

        assertNull(AndroidHardwareSensorReader.parseProcPidStatTicks("invalid line"))
        assertNull(AndroidHardwareSensorReader.parseProcPidStatTicks("1 (short) S 0 0"))
    }

    @Test
    fun parseGpuBusyAndDelta_handlesAllFormats() {
        assertEquals(42f, AndroidHardwareSensorReader.parseGpuBusyPercent("42 %"))
        assertEquals(73.5f, AndroidHardwareSensorReader.parseGpuBusyPercent("73.5"))
        assertEquals(40f, AndroidHardwareSensorReader.parseGpuBusyPercent("12000 30000"))
        assertNull(AndroidHardwareSensorReader.parseGpuBusyPercent("150 %"))
        assertNull(AndroidHardwareSensorReader.parseGpuBusyPercent("0 0"))

        val p1 = AndroidHardwareSensorReader.parseGpuBusyPair("1000 5000")
        val p2 = AndroidHardwareSensorReader.parseGpuBusyPair("1600 6000")
        assertNotNull(p1)
        assertNotNull(p2)
        assertEquals(60f, AndroidHardwareSensorReader.computeGpuPairDeltaPercent(p1!!, p2!!)!!, 0.01f)
        assertNull(AndroidHardwareSensorReader.computeGpuPairDeltaPercent(p2, p1))
    }

    @Test
    fun parseThermalTempCelsius_normalizesMillidegreesAndFiltersOutliers() {
        assertEquals(41.5f, AndroidHardwareSensorReader.parseThermalTempCelsius("41500")!!, 0.01f)
        assertEquals(36.2f, AndroidHardwareSensorReader.parseThermalTempCelsius("36.2")!!, 0.01f)
        assertNull(AndroidHardwareSensorReader.parseThermalTempCelsius("0"))
        assertNull(AndroidHardwareSensorReader.parseThermalTempCelsius("-40000"))
        assertNull(AndroidHardwareSensorReader.parseThermalTempCelsius("185000"))
        assertNull(AndroidHardwareSensorReader.parseThermalTempCelsius("not-a-number"))
    }

    @Test
    fun slidingTokenRateMeter_guardsFirstTokenAndTracksWindow() {
        val meter = SlidingTokenRateMeter(windowNs = 1_500_000_000L, minSpanNs = 120_000_000L)
        assertNull(meter.record(timeNs = 1_000_000_000L))
        // Span too short (<120ms)
        assertNull(meter.record(timeNs = 1_050_000_000L))
        // 5 tokens emitted after t=1.0s (at 1.05, 1.1, 1.2, 1.3, 1.4s) => 5 / 0.4s = 12.5 tok/s
        meter.record(timeNs = 1_100_000_000L)
        meter.record(timeNs = 1_200_000_000L)
        meter.record(timeNs = 1_300_000_000L)
        val rate = meter.record(timeNs = 1_400_000_000L)
        assertNotNull(rate)
        assertEquals(12.5, rate!!, 0.2)
        // currentRate() must not dilute throughput when idle time passes after the final token
        assertEquals(12.5, meter.currentRate()!!, 0.2)
    }
}

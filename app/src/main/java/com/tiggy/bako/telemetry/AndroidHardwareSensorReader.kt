package com.tiggy.bako.telemetry

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import java.io.File
import kotlin.math.abs

/**
 * Zero-root Android hardware sensor reader with one-shot sysfs path probing so SELinux-denied
 * nodes are never polled repeatedly. Pure parsing helpers are `internal` for JVM unit tests.
 */
class AndroidHardwareSensorReader(private val appContext: Context) {
    private val activityManager = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
    private val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val myUid = Process.myUid()
    private val cpuCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
    private val clockTicksPerSec: Long = runCatching {
        Os.sysconf(OsConstants._SC_CLK_TCK).takeIf { it > 0L } ?: 100L
    }.getOrDefault(100L)

    private val probeLock = Any()
    private val sampleLock = Any()
    @Volatile private var probed = false
    private var gpuBusyPath: String? = null
    private var gpuBusyIsPair: Boolean = false
    private var gpuClockPath: String? = null
    private var socTempPath: String? = null
    private var socTempLabel: String = "SoC"

    private var prevCpuTicks = 0L
    private var prevCpuTimeNs = 0L
    private var prevGpuPair: Pair<Long, Long>? = null
    private var sampleIndex = 0
    private var cachedAppPssBytes = 0L
    private var lastHeadroomAttemptMs = 0L
    private var cachedHeadroom: Float? = null

    fun sample(hasHexagonNpu: Boolean, gpuName: String): SystemTelemetrySnapshot = synchronized(sampleLock) {
        ensureProbed()
        val nowMs = SystemClock.elapsedRealtime()
        val nowNs = SystemClock.elapsedRealtimeNanos()
        sampleIndex++

        val memInfo = ActivityManager.MemoryInfo()
        val am = activityManager
        val (totalRam, availRam, lowMem) = if (am != null) {
            runCatching { am.getMemoryInfo(memInfo) }
            Triple(memInfo.totalMem.coerceAtLeast(0L), memInfo.availMem.coerceAtLeast(0L), memInfo.lowMemory)
        } else {
            Triple(0L, 0L, false)
        }

        val uidPids = readMyUidPids()
        if (sampleIndex % 5 == 1 || cachedAppPssBytes == 0L) {
            cachedAppPssBytes = readAppPssBytes(uidPids)
        }

        val cpuPct = readCpuPercent(uidPids, nowNs)
        val gpuBusy = readGpuBusyPercent()
        val gpuFreq = readGpuClockMhz()
        val batteryTemp = readBatteryTempC()
        val socTemp = readSocTempC()
        val thermalLevel = readThermalLevel()
        val headroom = readThermalHeadroom(nowMs)

        return@synchronized SystemTelemetrySnapshot(
            totalRamBytes = totalRam,
            availRamBytes = availRam,
            appPssBytes = cachedAppPssBytes,
            lowMemory = lowMem,
            cpuPercent = cpuPct,
            cpuCores = cpuCores,
            gpuBusyPercent = gpuBusy,
            gpuFreqMhz = gpuFreq,
            batteryTempC = batteryTemp,
            socTempC = socTemp,
            socTempLabel = socTempLabel,
            thermalLevel = thermalLevel,
            thermalHeadroom = headroom,
            hasHexagonNpu = hasHexagonNpu,
            gpuName = gpuName,
            sampledAtMs = nowMs
        )
    }

    private fun ensureProbed() {
        if (probed) return
        synchronized(probeLock) {
            if (probed) return
            for ((path, isPair) in GPU_BUSY_CANDIDATES) {
                val raw = readSmallFile(path) ?: continue
                if (isPair) {
                    if (parseGpuBusyPair(raw) != null) {
                        gpuBusyPath = path
                        gpuBusyIsPair = true
                        break
                    }
                } else {
                    if (parseGpuBusyPercent(raw) != null) {
                        gpuBusyPath = path
                        gpuBusyIsPair = false
                        break
                    }
                }
            }
            for (path in GPU_CLOCK_CANDIDATES) {
                val raw = readSmallFile(path) ?: continue
                if (parseGpuClockMhz(raw, path) != null) {
                    gpuClockPath = path
                    break
                }
            }
            var fallbackSkinPath: String? = null
            var fallbackOtherPath: String? = null
            for (idx in 0..119) {
                val base = "/sys/class/thermal/thermal_zone$idx"
                val type = readSmallFile("$base/type")?.lowercase().orEmpty()
                if (type.isEmpty()) continue
                if (EXCLUDED_THERMAL_KEYWORDS.any { kw -> type.contains(kw) }) continue
                val tempRaw = readSmallFile("$base/temp") ?: continue
                if (parseThermalTempCelsius(tempRaw) == null) continue
                if (SOC_THERMAL_REGEX.containsMatchIn(type)) {
                    socTempPath = "$base/temp"
                    socTempLabel = "SoC"
                    break
                }
                if (fallbackSkinPath == null && type.contains("skin")) {
                    fallbackSkinPath = "$base/temp"
                } else if (fallbackOtherPath == null) {
                    fallbackOtherPath = "$base/temp"
                }
            }
            if (socTempPath == null) {
                if (fallbackOtherPath != null) {
                    socTempPath = fallbackOtherPath
                    socTempLabel = "SoC"
                } else if (fallbackSkinPath != null) {
                    socTempPath = fallbackSkinPath
                    socTempLabel = "SKIN"
                }
            }
            probed = true
        }
    }

    private fun readMyUidPids(): IntArray {
        val pids = linkedSetOf(Process.myPid())
        runCatching {
            activityManager?.runningAppProcesses?.forEach { proc ->
                if (proc.uid == myUid && proc.pid > 0) pids += proc.pid
            }
        }
        return pids.toIntArray()
    }

    private fun readAppPssBytes(pids: IntArray): Long {
        val am = activityManager ?: return 0L
        if (pids.isEmpty()) return 0L
        return runCatching {
            val infos = am.getProcessMemoryInfo(pids)
            infos.sumOf { info -> info.totalPss.coerceAtLeast(0).toLong() * 1024L }
        }.getOrDefault(0L)
    }

    private fun readCpuPercent(pids: IntArray, nowNs: Long): Float? {
        var totalTicks = 0L
        var readAny = false
        for (pid in pids) {
            val statLine = readSmallFile("/proc/$pid/stat") ?: continue
            val ticks = parseProcPidStatTicks(statLine) ?: continue
            totalTicks += ticks
            readAny = true
        }
        if (!readAny) return null
        val oldTicks = prevCpuTicks
        val oldTimeNs = prevCpuTimeNs
        prevCpuTicks = totalTicks
        prevCpuTimeNs = nowNs
        if (oldTimeNs <= 0L || nowNs <= oldTimeNs || totalTicks < oldTicks) return null
        val elapsedSec = (nowNs - oldTimeNs) / 1_000_000_000.0
        if (elapsedSec < 0.05) return null
        val cpuSecondsUsed = (totalTicks - oldTicks).toDouble() / clockTicksPerSec.toDouble()
        val pct = (cpuSecondsUsed / (elapsedSec * cpuCores.toDouble())) * 100.0
        return pct.toFloat().coerceIn(0f, 100f)
    }

    private fun readGpuBusyPercent(): Float? {
        val path = gpuBusyPath ?: return null
        val raw = readSmallFile(path) ?: return null
        return if (gpuBusyIsPair) {
            val pair = parseGpuBusyPair(raw) ?: return null
            val prev = prevGpuPair
            prevGpuPair = pair
            if (prev == null) return null
            computeGpuPairDeltaPercent(prev, pair)
        } else {
            parseGpuBusyPercent(raw)
        }
    }

    private fun readGpuClockMhz(): Int? {
        val path = gpuClockPath ?: return null
        val raw = readSmallFile(path) ?: return null
        return parseGpuClockMhz(raw, path)
    }

    private fun readBatteryTempC(): Float? = runCatching {
        val intent = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return@runCatching null
        val rawTenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        if (rawTenths == Int.MIN_VALUE) null
        else (rawTenths / 10f).takeIf { it in 5f..120f }
    }.getOrNull()

    private fun readSocTempC(): Float? {
        val path = socTempPath ?: return null
        val raw = readSmallFile(path) ?: return null
        return parseThermalTempCelsius(raw)
    }

    private fun readThermalLevel(): ThermalLevel {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return ThermalLevel.Nominal
        val pm = powerManager ?: return ThermalLevel.Nominal
        return runCatching {
            when (pm.currentThermalStatus) {
                PowerManager.THERMAL_STATUS_NONE -> ThermalLevel.Nominal
                PowerManager.THERMAL_STATUS_LIGHT -> ThermalLevel.Light
                PowerManager.THERMAL_STATUS_MODERATE -> ThermalLevel.Moderate
                PowerManager.THERMAL_STATUS_SEVERE -> ThermalLevel.Severe
                PowerManager.THERMAL_STATUS_CRITICAL,
                PowerManager.THERMAL_STATUS_EMERGENCY,
                PowerManager.THERMAL_STATUS_SHUTDOWN -> ThermalLevel.Critical
                else -> ThermalLevel.Nominal
            }
        }.getOrDefault(ThermalLevel.Nominal)
    }

    private fun readThermalHeadroom(nowMs: Long): Float? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val pm = powerManager ?: return null
        if (lastHeadroomAttemptMs > 0L && nowMs - lastHeadroomAttemptMs < HEADROOM_INTERVAL_MS) {
            return cachedHeadroom
        }
        lastHeadroomAttemptMs = nowMs
        val value = runCatching { pm.getThermalHeadroom(10) }.getOrNull()
        cachedHeadroom = if (value != null && !value.isNaN() && value >= 0f && value <= 10f) value else null
        return cachedHeadroom
    }

    private fun readSmallFile(path: String): String? = runCatching {
        val f = File(path)
        if (!f.exists() || !f.canRead()) return@runCatching null
        f.bufferedReader().use { it.readLine()?.trim() }?.takeIf { it.isNotEmpty() }
    }.getOrNull()

    companion object {
        private const val HEADROOM_INTERVAL_MS = 12_000L
        private val GPU_BUSY_CANDIDATES = listOf(
            "/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage" to false,
            "/sys/class/kgsl/kgsl-3d0/gpubusy" to true,
            "/sys/class/misc/mali0/device/utilization" to false
        )
        private val GPU_CLOCK_CANDIDATES = listOf(
            "/sys/class/kgsl/kgsl-3d0/clock_mhz",
            "/sys/class/kgsl/kgsl-3d0/devfreq/cur_freq"
        )
        private val EXCLUDED_THERMAL_KEYWORDS = listOf("battery", "bms", "chg", "charger", "usb", "wireless")
        private val SOC_THERMAL_REGEX = Regex("""(^|[-_])(soc|cpuss|cpu\d*|gpuss|tsens|ap)([-_]|$)|\b(soc|cpuss|gpuss|tsens)\b""")

        /**
         * Extracts `utime + stime` jiffies from a Linux `/proc/<pid>/stat` line.
         * Uses `lastIndexOf(')')` so process names containing spaces or parentheses parse cleanly.
         */
        internal fun parseProcPidStatTicks(statLine: String): Long? {
            val closeIdx = statLine.lastIndexOf(')')
            if (closeIdx < 0 || closeIdx + 2 >= statLine.length) return null
            val tokens = statLine.substring(closeIdx + 2).trim().split(Regex("\\s+"))
            // After ") ", token[0] is state (field 3), so utime (field 14) is index 11 and stime (field 15) is index 12.
            if (tokens.size <= 12) return null
            val utime = tokens[11].toLongOrNull() ?: return null
            val stime = tokens[12].toLongOrNull() ?: return null
            if (utime < 0L || stime < 0L) return null
            return utime + stime
        }

        internal fun parseGpuBusyPair(raw: String): Pair<Long, Long>? {
            val parts = raw.trim().split(Regex("\\s+"))
            if (parts.size < 2) return null
            val busy = parts[0].toLongOrNull() ?: return null
            val total = parts[1].toLongOrNull() ?: return null
            if (busy < 0L || total < 0L) return null
            return busy to total
        }

        internal fun computeGpuPairDeltaPercent(prev: Pair<Long, Long>, curr: Pair<Long, Long>): Float? {
            val dBusy = curr.first - prev.first
            val dTotal = curr.second - prev.second
            if (dBusy < 0L || dTotal <= 0L) return null
            return (dBusy.toDouble() * 100.0 / dTotal.toDouble()).toFloat().coerceIn(0f, 100f)
        }

        /**
         * Parses GPU utilization strings like `"42 %"`, `"42"`, or Adreno `"12000 30000"` pair format.
         * For cumulative pair format this helper returns `busy / total * 100`; live polling uses
         * [parseGpuBusyPair] + [computeGpuPairDeltaPercent] so the first sample is skipped cleanly.
         */
        internal fun parseGpuBusyPercent(raw: String): Float? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            if (trimmed.contains(' ') && !trimmed.endsWith("%")) {
                val parts = trimmed.split(Regex("\\s+"))
                if (parts.size == 2 && parts[0].toLongOrNull() != null && parts[1].toLongOrNull() != null) {
                    val busy = parts[0].toLong()
                    val total = parts[1].toLong()
                    if (total <= 0L || busy < 0L) return null
                    return (busy.toDouble() * 100.0 / total.toDouble()).toFloat().coerceIn(0f, 100f)
                }
            }
            val cleaned = trimmed.removeSuffix("%").trim()
            val value = cleaned.toFloatOrNull() ?: return null
            return if (value in 0f..100f) value else null
        }

        internal fun parseGpuClockMhz(raw: String, path: String): Int? {
            val value = raw.trim().toLongOrNull() ?: return null
            if (value <= 0L) return null
            return if (path.endsWith("cur_freq") || value > 10_000L) {
                (value / 1_000_000L).toInt().takeIf { it in 1..5_000 }
            } else {
                value.toInt().takeIf { it in 1..5_000 }
            }
        }

        /**
         * Parses Linux thermal sysfs temperatures in either millidegrees Celsius (`41500`) or
         * degrees Celsius (`41.5`), filtering out invalid/placeholder sensor values outside `[5, 120]°C`.
         */
        internal fun parseThermalTempCelsius(raw: String): Float? {
            val v = raw.trim().toFloatOrNull() ?: return null
            val c = if (abs(v) >= 1000f) v / 1000f else v
            return if (c in 5f..120f) c else null
        }
    }
}

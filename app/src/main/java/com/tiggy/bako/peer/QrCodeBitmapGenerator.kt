package com.tiggy.bako.peer

import android.graphics.Bitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.nio.charset.StandardCharsets

/**
 * Compact, zero-dependency ISO/IEC 18004 QR Code encoder (Byte mode, Versions 1–10, ECC Level M).
 * Supports up to 213 UTF-8 bytes — ideal for offline `bako://connect?...` pairing payloads.
 */
data class QrMatrix(
    val size: Int,
    val modules: BooleanArray
) {
    fun get(x: Int, y: Int): Boolean = modules[y * size + x]

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is QrMatrix) return false
        return size == other.size && modules.contentEquals(other.modules)
    }

    override fun hashCode(): Int = 31 * size + modules.contentHashCode()
}

object QrCodeBitmapGenerator {
    // Version 1..10 tables for Error Correction Level M:
    // (totalCodewords, ecCodewordsPerBlock, numBlocksGroup1, dataCodewordsGroup1, numBlocksGroup2, dataCodewordsGroup2)
    private data class VersionSpec(
        val version: Int,
        val totalCodewords: Int,
        val ecPerBlock: Int,
        val g1Blocks: Int,
        val g1Data: Int,
        val g2Blocks: Int = 0,
        val g2Data: Int = 0
    ) {
        val totalDataCodewords: Int get() = g1Blocks * g1Data + g2Blocks * g2Data
        val dimension: Int get() = 17 + 4 * version
    }

    private val SPECS_M = listOf(
        VersionSpec(1, 26, 10, 1, 16),
        VersionSpec(2, 44, 16, 1, 28),
        VersionSpec(3, 70, 26, 1, 44),
        VersionSpec(4, 100, 18, 2, 32),
        VersionSpec(5, 134, 24, 2, 43),
        VersionSpec(6, 172, 16, 4, 27),
        VersionSpec(7, 196, 18, 4, 31),
        VersionSpec(8, 242, 22, 2, 38, 2, 39),
        VersionSpec(9, 292, 22, 3, 36, 2, 37),
        VersionSpec(10, 346, 26, 4, 43, 1, 44)
    )

    private val ALIGNMENT_CENTERS: Array<IntArray> = arrayOf(
        intArrayOf(),
        intArrayOf(6, 18),
        intArrayOf(6, 22),
        intArrayOf(6, 26),
        intArrayOf(6, 30),
        intArrayOf(6, 34),
        intArrayOf(6, 22, 38),
        intArrayOf(6, 24, 42),
        intArrayOf(6, 26, 46),
        intArrayOf(6, 28, 50)
    )

    // Precomputed 15-bit BCH format info strings for ECC Level M (00) + mask 0..7 XOR 0x5412
    private val FORMAT_INFO_M = intArrayOf(
        0x5412, 0x5125, 0x5E7C, 0x5B4B, 0x45F9, 0x40CE, 0x4F97, 0x4AA0
    )

    // Precomputed 18-bit version info for versions 7..10
    private val VERSION_INFO = mapOf(
        7 to 0x07C94,
        8 to 0x085BC,
        9 to 0x09A99,
        10 to 0x0A4D3
    )

    private val GF_EXP = IntArray(512)
    private val GF_LOG = IntArray(256)
    private val RS_GEN_CACHE: Map<Int, IntArray>

    init {
        var x = 1
        for (i in 0 until 255) {
            GF_EXP[i] = x
            GF_LOG[x] = i
            x = x shl 1
            if (x and 0x100 != 0) x = x xor 0x11D
        }
        for (i in 255 until 512) GF_EXP[i] = GF_EXP[i - 255]
        RS_GEN_CACHE = SPECS_M.map { it.ecPerBlock }.distinct().associateWith { rsGeneratorPoly(it) }
    }

    fun encode(text: String): QrMatrix {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        val spec = SPECS_M.firstOrNull { spec ->
            val charCountBits = if (spec.version <= 9) 8 else 16
            val neededBits = 4 + charCountBits + bytes.size * 8
            neededBits <= spec.totalDataCodewords * 8
        } ?: throw IllegalArgumentException("QR payload too long (${bytes.size} bytes, max 213)")

        val dataCodewords = buildDataCodewords(bytes, spec)
        val fullCodewords = interleaveWithEcc(dataCodewords, spec)
        val dim = spec.dimension
        val isFunction = BooleanArray(dim * dim)
        val baseModules = BooleanArray(dim * dim)

        placeFunctionPatterns(spec.version, dim, baseModules, isFunction)
        placeDataBits(fullCodewords, dim, baseModules, isFunction)
        if (spec.version >= 7) placeVersionInfo(spec.version, dim, baseModules)

        var bestPenalty = Int.MAX_VALUE
        val bestModules = BooleanArray(dim * dim)
        val scratch = BooleanArray(dim * dim)
        for (mask in 0..7) {
            System.arraycopy(baseModules, 0, scratch, 0, baseModules.size)
            applyMask(mask, dim, scratch, isFunction)
            placeFormatInfo(mask, dim, scratch)
            val penalty = computePenalty(dim, scratch)
            if (penalty < bestPenalty) {
                bestPenalty = penalty
                System.arraycopy(scratch, 0, bestModules, 0, scratch.size)
            }
        }
        return QrMatrix(dim, bestModules)
    }

    fun renderBitmap(
        text: String,
        targetSizePx: Int = 512,
        quietZone: Int = 4,
        darkColor: Int = 0xFF111318.toInt(),
        lightColor: Int = 0xFFFFFFFF.toInt()
    ): Bitmap? = runCatching {
        val qz = quietZone.coerceAtLeast(0)
        val matrix = encode(text)
        val totalModules = matrix.size + qz * 2
        val scale = (targetSizePx.coerceAtLeast(totalModules) / totalModules).coerceAtLeast(2)
        val outSize = totalModules * scale
        val pixels = IntArray(outSize * outSize)
        java.util.Arrays.fill(pixels, lightColor)
        val mSize = matrix.size
        val mods = matrix.modules
        for (y in 0 until mSize) {
            val rowBase = y * mSize
            val firstPixelRow = (y + qz) * scale * outSize
            for (x in 0 until mSize) {
                if (!mods[rowBase + x]) continue
                val startX = (x + qz) * scale
                java.util.Arrays.fill(pixels, firstPixelRow + startX, firstPixelRow + startX + scale, darkColor)
            }
            for (dy in 1 until scale) {
                System.arraycopy(pixels, firstPixelRow, pixels, firstPixelRow + dy * outSize, outSize)
            }
        }
        Bitmap.createBitmap(pixels, outSize, outSize, Bitmap.Config.ARGB_8888)
    }.getOrNull()

    fun renderImageBitmap(
        text: String,
        targetSizePx: Int = 512
    ): ImageBitmap? = renderBitmap(text, targetSizePx)?.asImageBitmap()

    private fun buildDataCodewords(bytes: ByteArray, spec: VersionSpec): ByteArray {
        val out = ByteArray(spec.totalDataCodewords)
        var bitPos = 0
        fun writeBits(value: Int, count: Int) {
            for (i in count - 1 downTo 0) {
                if (((value ushr i) and 1) != 0) {
                    val idx = bitPos ushr 3
                    out[idx] = (out[idx].toInt() or (1 shl (7 - (bitPos and 7)))).toByte()
                }
                bitPos++
            }
        }
        // Mode indicator: Byte = 0100
        writeBits(0b0100, 4)
        val charCountBits = if (spec.version <= 9) 8 else 16
        writeBits(bytes.size, charCountBits)
        for (b in bytes) writeBits(b.toInt() and 0xFF, 8)

        val capacityBits = spec.totalDataCodewords * 8
        bitPos += minOf(4, capacityBits - bitPos)
        var byteIdx = (bitPos + 7) ushr 3
        var padToggle = true
        while (byteIdx < out.size) {
            out[byteIdx++] = (if (padToggle) 0xEC else 0x11).toByte()
            padToggle = !padToggle
        }
        return out
    }

    private fun interleaveWithEcc(data: ByteArray, spec: VersionSpec): ByteArray {
        val dataBlocks = ArrayList<ByteArray>(spec.g1Blocks + spec.g2Blocks)
        val eccBlocks = ArrayList<ByteArray>(spec.g1Blocks + spec.g2Blocks)
        val gen = RS_GEN_CACHE[spec.ecPerBlock] ?: rsGeneratorPoly(spec.ecPerBlock)
        var offset = 0
        repeat(spec.g1Blocks) {
            val block = data.copyOfRange(offset, offset + spec.g1Data)
            offset += spec.g1Data
            dataBlocks += block
            eccBlocks += rsComputeRemainder(block, gen, spec.ecPerBlock)
        }
        repeat(spec.g2Blocks) {
            val block = data.copyOfRange(offset, offset + spec.g2Data)
            offset += spec.g2Data
            dataBlocks += block
            eccBlocks += rsComputeRemainder(block, gen, spec.ecPerBlock)
        }

        val out = ByteArray(spec.totalCodewords)
        var pos = 0
        val maxDataLen = maxOf(spec.g1Data, spec.g2Data)
        for (col in 0 until maxDataLen) {
            for (block in dataBlocks) {
                if (col < block.size) out[pos++] = block[col]
            }
        }
        for (col in 0 until spec.ecPerBlock) {
            for (ecc in eccBlocks) {
                out[pos++] = ecc[col]
            }
        }
        return out
    }

    private fun gfMul(a: Int, b: Int): Int {
        if (a == 0 || b == 0) return 0
        return GF_EXP[GF_LOG[a] + GF_LOG[b]]
    }

    private fun rsGeneratorPoly(degree: Int): IntArray {
        var poly = intArrayOf(1)
        for (i in 0 until degree) {
            val next = IntArray(poly.size + 1)
            val root = GF_EXP[i]
            for (j in poly.indices) {
                next[j] = next[j] xor poly[j]
                next[j + 1] = next[j + 1] xor gfMul(poly[j], root)
            }
            poly = next
        }
        return poly
    }

    private fun rsComputeRemainder(data: ByteArray, gen: IntArray, ecLen: Int): ByteArray {
        val rem = IntArray(ecLen)
        for (b in data) {
            val factor = (b.toInt() and 0xFF) xor rem[0]
            System.arraycopy(rem, 1, rem, 0, ecLen - 1)
            rem[ecLen - 1] = 0
            for (j in 0 until ecLen) {
                rem[j] = rem[j] xor gfMul(gen[j + 1], factor)
            }
        }
        return ByteArray(ecLen) { rem[it].toByte() }
    }

    private fun placeFunctionPatterns(
        version: Int,
        dim: Int,
        modules: BooleanArray,
        isFunc: BooleanArray
    ) {
        fun setFunc(x: Int, y: Int, dark: Boolean) {
            if (x in 0 until dim && y in 0 until dim) {
                modules[y * dim + x] = dark
                isFunc[y * dim + x] = true
            }
        }

        // Finder patterns + 1-module separators
        val finderOrigins = listOf(0 to 0, dim - 7 to 0, 0 to dim - 7)
        for ((ox, oy) in finderOrigins) {
            for (dy in -1..7) {
                for (dx in -1..7) {
                    val x = ox + dx
                    val y = oy + dy
                    if (x !in 0 until dim || y !in 0 until dim) continue
                    val dark = dx in 0..6 && dy in 0..6 && (
                        dx == 0 || dx == 6 || dy == 0 || dy == 6 || (dx in 2..4 && dy in 2..4)
                        )
                    setFunc(x, y, dark)
                }
            }
        }

        // Alignment patterns
        val centers = ALIGNMENT_CENTERS[version - 1]
        for (cy in centers) {
            for (cx in centers) {
                if (isFunc[cy * dim + cx]) continue
                for (dy in -2..2) {
                    for (dx in -2..2) {
                        val dark = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) != 1
                        setFunc(cx + dx, cy + dy, dark)
                    }
                }
            }
        }

        // Timing patterns
        for (i in 8 until dim - 8) {
            if (!isFunc[6 * dim + i]) setFunc(i, 6, i % 2 == 0)
            if (!isFunc[i * dim + 6]) setFunc(6, i, i % 2 == 0)
        }

        // Dark module
        setFunc(8, dim - 8, true)

        // Reserve format info strips
        for (i in 0..8) {
            if (i != 6) {
                isFunc[8 * dim + i] = true
                isFunc[i * dim + 8] = true
            }
        }
        for (i in 0 until 8) {
            isFunc[8 * dim + (dim - 1 - i)] = true
        }
        for (i in 0 until 7) {
            isFunc[(dim - 1 - i) * dim + 8] = true
        }

        // Reserve version info blocks for v7..10
        if (version >= 7) {
            for (i in 0 until 6) {
                for (j in 0 until 3) {
                    isFunc[i * dim + (dim - 11 + j)] = true
                    isFunc[(dim - 11 + j) * dim + i] = true
                }
            }
        }
    }

    private fun placeDataBits(
        codewords: ByteArray,
        dim: Int,
        modules: BooleanArray,
        isFunc: BooleanArray
    ) {
        var bitIdx = 0
        val totalBits = codewords.size * 8
        var upward = true
        var col = dim - 1
        while (col > 0) {
            if (col == 6) col-- // Skip vertical timing strip
            for (step in 0 until dim) {
                val row = if (upward) dim - 1 - step else step
                for (dx in 0..1) {
                    val x = col - dx
                    if (!isFunc[row * dim + x]) {
                        val dark = if (bitIdx < totalBits) {
                            val b = codewords[bitIdx ushr 3].toInt() and 0xFF
                            ((b ushr (7 - (bitIdx and 7))) and 1) != 0
                        } else {
                            false
                        }
                        modules[row * dim + x] = dark
                        bitIdx++
                    }
                }
            }
            col -= 2
            upward = !upward
        }
    }

    private fun applyMask(mask: Int, dim: Int, modules: BooleanArray, isFunc: BooleanArray) {
        for (y in 0 until dim) {
            for (x in 0 until dim) {
                if (isFunc[y * dim + x]) continue
                val invert = when (mask) {
                    0 -> (y + x) % 2 == 0
                    1 -> y % 2 == 0
                    2 -> x % 3 == 0
                    3 -> (y + x) % 3 == 0
                    4 -> ((y / 2) + (x / 3)) % 2 == 0
                    5 -> (y * x) % 2 + (y * x) % 3 == 0
                    6 -> ((y * x) % 2 + (y * x) % 3) % 2 == 0
                    7 -> ((y + x) % 2 + (y * x) % 3) % 2 == 0
                    else -> false
                }
                if (invert) modules[y * dim + x] = !modules[y * dim + x]
            }
        }
    }

    private fun placeFormatInfo(mask: Int, dim: Int, modules: BooleanArray) {
        val bits = FORMAT_INFO_M[mask]
        fun bit(i: Int): Boolean = ((bits ushr i) and 1) != 0
        // Copy 1: around top-left finder
        for (i in 0..5) modules[8 * dim + i] = bit(14 - i)
        modules[8 * dim + 7] = bit(8)
        modules[8 * dim + 8] = bit(7)
        modules[7 * dim + 8] = bit(6)
        for (i in 0..5) modules[(5 - i) * dim + 8] = bit(5 - i)

        // Copy 2: bottom-left vertical + top-right horizontal
        for (i in 0..6) modules[(dim - 1 - i) * dim + 8] = bit(14 - i)
        for (i in 0..7) modules[8 * dim + (dim - 8 + i)] = bit(7 - i)
    }

    private fun placeVersionInfo(version: Int, dim: Int, modules: BooleanArray) {
        val bits = VERSION_INFO[version] ?: return
        for (i in 0 until 18) {
            val dark = ((bits ushr i) and 1) != 0
            val a = dim - 11 + (i % 3)
            val b = i / 3
            modules[b * dim + a] = dark
            modules[a * dim + b] = dark
        }
    }

    private fun computePenalty(dim: Int, modules: BooleanArray): Int {
        var penalty = 0
        // Rule 1: adjacent modules in row/col of same color
        for (y in 0 until dim) {
            var runColor = modules[y * dim]
            var runLen = 1
            for (x in 1 until dim) {
                val c = modules[y * dim + x]
                if (c == runColor) {
                    runLen++
                } else {
                    if (runLen >= 5) penalty += 3 + (runLen - 5)
                    runColor = c
                    runLen = 1
                }
            }
            if (runLen >= 5) penalty += 3 + (runLen - 5)
        }
        for (x in 0 until dim) {
            var runColor = modules[x]
            var runLen = 1
            for (y in 1 until dim) {
                val c = modules[y * dim + x]
                if (c == runColor) {
                    runLen++
                } else {
                    if (runLen >= 5) penalty += 3 + (runLen - 5)
                    runColor = c
                    runLen = 1
                }
            }
            if (runLen >= 5) penalty += 3 + (runLen - 5)
        }
        // Rule 2: 2x2 blocks of same color
        for (y in 0 until dim - 1) {
            for (x in 0 until dim - 1) {
                val c = modules[y * dim + x]
                if (c == modules[y * dim + x + 1] &&
                    c == modules[(y + 1) * dim + x] &&
                    c == modules[(y + 1) * dim + x + 1]
                ) {
                    penalty += 3
                }
            }
        }
        // Rule 4: dark ratio balance
        var darkCount = 0
        for (m in modules) if (m) darkCount++
        val total = dim * dim
        val deviation = kotlin.math.abs(darkCount * 20 - total * 10) / total
        penalty += deviation * 10
        return penalty
    }
}

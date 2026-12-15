package com.vasant.cab

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Builds direct Paytm Business UPI payment intents and dynamic per-plan QR bitmaps
 * so drivers see the exact plan amount and their name pre-filled in UPI apps.
 */
object UpiPaymentHelper {
    const val MERCHANT_UPI_ID = "garjevithal@ybl"
    const val MERCHANT_NAME = "Garje Vasant"
    const val MERCHANT_MOBILE = "9422737984"

    fun buildTransactionNote(planLabel: String, driverName: String, driverMobile: String = ""): String {
        val cleanName = sanitizeAlnumSpace(driverName).take(22).trim()
        val cleanPlan = sanitizeAlnumSpace(planLabel).take(12).trim()
        val tailDigits = driverMobile.filter(Char::isDigit).takeLast(4)
        return buildList {
            if (cleanName.isNotEmpty()) add(cleanName)
            if (cleanPlan.isNotEmpty()) add(cleanPlan)
            if (tailDigits.length == 4) add(tailDigits)
        }.joinToString(" ").ifBlank { "RideHelper Pro" }.take(44).trim()
    }

    fun buildPaymentUriString(
        amountRs: Int,
        planLabel: String,
        driverName: String,
        driverMobile: String = ""
    ): String {
        val note = buildTransactionNote(planLabel, driverName, driverMobile)
        val params = buildList {
            add("pa=${enc(MERCHANT_UPI_ID)}")
            add("pn=${enc(MERCHANT_NAME)}")
            if (amountRs > 0) add("am=${String.format(Locale.US, "%.2f", amountRs.toDouble())}")
            add("cu=INR")
            if (note.isNotEmpty()) add("tn=${enc(note)}")
        }
        return "upi://pay?${params.joinToString("&")}"
    }

    fun buildPaymentUri(
        amountRs: Int,
        planLabel: String,
        driverName: String,
        driverMobile: String = ""
    ): Uri = Uri.parse(buildPaymentUriString(amountRs, planLabel, driverName, driverMobile))

    /** Renders a crisp square QR [Bitmap] with a quiet zone; returns null only if payload exceeds v10-M. */
    fun renderQrBitmap(payload: String, pixelSize: Int = 720): Bitmap? {
        val matrix = QrMatrixEncoder.encode(payload) ?: return null
        val modules = matrix.size
        val quiet = 4
        val totalModules = modules + quiet * 2
        val scale = (pixelSize / totalModules).coerceAtLeast(4)
        val outSize = totalModules * scale
        val pixels = IntArray(outSize * outSize) { Color.WHITE }
        for (my in 0 until modules) {
            val rowOffset = (my + quiet) * scale
            for (mx in 0 until modules) {
                if (!matrix[my][mx]) continue
                val colOffset = (mx + quiet) * scale
                for (dy in 0 until scale) {
                    val base = (rowOffset + dy) * outSize + colOffset
                    for (dx in 0 until scale) {
                        pixels[base + dx] = Color.BLACK
                    }
                }
            }
        }
        return Bitmap.createBitmap(pixels, outSize, outSize, Bitmap.Config.ARGB_8888)
    }

    private fun sanitizeAlnumSpace(raw: String): String =
        raw.replace(Regex("[^A-Za-z0-9 ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    private fun enc(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20")
}

/**
 * Pure-Kotlin ISO/IEC 18004 Byte-mode QR Code encoder (Versions 1..10, Error Correction M).
 */
object QrMatrixEncoder {
    private data class VersionSpec(
        val version: Int,
        val totalDataBytes: Int,
        val ecPerBlock: Int,
        val blocksGroup1: Int,
        val dataGroup1: Int,
        val blocksGroup2: Int,
        val dataGroup2: Int,
        val align: IntArray
    )

    // ISO/IEC 18004 EC Level M tables verified for versions 1..10 (up to 213 UTF-8 payload bytes).
    private val SPECS = listOf(
        VersionSpec(1, 16, 10, 1, 16, 0, 0, intArrayOf()),
        VersionSpec(2, 28, 16, 1, 28, 0, 0, intArrayOf(6, 18)),
        VersionSpec(3, 44, 26, 1, 44, 0, 0, intArrayOf(6, 22)),
        VersionSpec(4, 64, 18, 2, 32, 0, 0, intArrayOf(6, 26)),
        VersionSpec(5, 86, 24, 2, 43, 0, 0, intArrayOf(6, 30)),
        VersionSpec(6, 108, 16, 4, 27, 0, 0, intArrayOf(6, 34)),
        VersionSpec(7, 124, 18, 4, 31, 0, 0, intArrayOf(6, 22, 38)),
        VersionSpec(8, 154, 22, 2, 38, 2, 39, intArrayOf(6, 24, 42)),
        VersionSpec(9, 182, 22, 3, 36, 2, 37, intArrayOf(6, 26, 46)),
        VersionSpec(10, 216, 26, 4, 43, 1, 44, intArrayOf(6, 28, 50))
    )

    private val GF_EXP = IntArray(512)
    private val GF_LOG = IntArray(256)

    init {
        var x = 1
        for (i in 0 until 255) {
            GF_EXP[i] = x
            GF_LOG[x] = i
            x = x shl 1
            if (x and 0x100 != 0) x = x xor 0x11D
        }
        for (i in 255 until 512) {
            GF_EXP[i] = GF_EXP[i - 255]
        }
    }

    fun encode(text: String): Array<BooleanArray>? {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        val spec = SPECS.firstOrNull { s ->
            val lenBits = if (s.version < 10) 8 else 16
            val capacityBits = s.totalDataBytes * 8
            4 + lenBits + bytes.size * 8 <= capacityBits
        } ?: return null

        val dataCodewords = encodeDataCodewords(bytes, spec)
        val finalStream = interleaveWithEcc(dataCodewords, spec)
        val size = 17 + spec.version * 4
        val fixed = Array(size) { BooleanArray(size) }
        val base = Array(size) { BooleanArray(size) }

        placeFunctionPatterns(spec, size, base, fixed)
        placeDataBits(finalStream, size, base, fixed)

        var bestMask = 0
        var bestPenalty = Int.MAX_VALUE
        var bestGrid: Array<BooleanArray>? = null
        for (mask in 0..7) {
            val candidate = Array(size) { r -> base[r].copyOf() }
            applyMask(candidate, fixed, size, mask)
            placeFormatInfo(candidate, size, mask)
            val penalty = penaltyScore(candidate, size)
            if (penalty < bestPenalty) {
                bestPenalty = penalty
                bestMask = mask
                bestGrid = candidate
            }
        }
        return bestGrid ?: candidateFallback(base, fixed, size, bestMask)
    }

    private fun candidateFallback(
        base: Array<BooleanArray>,
        fixed: Array<BooleanArray>,
        size: Int,
        mask: Int
    ): Array<BooleanArray> {
        val grid = Array(size) { r -> base[r].copyOf() }
        applyMask(grid, fixed, size, mask)
        placeFormatInfo(grid, size, mask)
        return grid
    }

    private fun encodeDataCodewords(bytes: ByteArray, spec: VersionSpec): IntArray {
        val bits = ArrayList<Int>(spec.totalDataBytes * 8)
        fun pushBits(value: Int, count: Int) {
            for (i in count - 1 downTo 0) bits.add((value ushr i) and 1)
        }
        pushBits(0b0100, 4) // Byte mode
        pushBits(bytes.size, if (spec.version < 10) 8 else 16)
        for (b in bytes) pushBits(b.toInt() and 0xFF, 8)

        val capacity = spec.totalDataBytes * 8
        val term = minOf(4, capacity - bits.size)
        repeat(term) { bits.add(0) }
        while (bits.size % 8 != 0) bits.add(0)

        val out = IntArray(spec.totalDataBytes)
        val byteLen = bits.size / 8
        for (i in 0 until byteLen) {
            var v = 0
            for (b in 0 until 8) v = (v shl 1) or bits[i * 8 + b]
            out[i] = v
        }
        var padIdx = 0
        for (i in byteLen until spec.totalDataBytes) {
            out[i] = if (padIdx % 2 == 0) 0xEC else 0x11
            padIdx++
        }
        return out
    }

    private fun interleaveWithEcc(data: IntArray, spec: VersionSpec): IntArray {
        val totalBlocks = spec.blocksGroup1 + spec.blocksGroup2
        val dataBlocks = ArrayList<IntArray>(totalBlocks)
        val ecBlocks = ArrayList<IntArray>(totalBlocks)
        val gen = rsGeneratorPoly(spec.ecPerBlock)
        var offset = 0

        fun addBlock(len: Int) {
            val blk = data.copyOfRange(offset, offset + len)
            offset += len
            dataBlocks.add(blk)
            ecBlocks.add(rsComputeRemainder(blk, gen))
        }
        repeat(spec.blocksGroup1) { addBlock(spec.dataGroup1) }
        repeat(spec.blocksGroup2) { addBlock(spec.dataGroup2) }

        val maxDataLen = maxOf(spec.dataGroup1, spec.dataGroup2)
        val out = ArrayList<Int>(spec.totalDataBytes + totalBlocks * spec.ecPerBlock)
        for (i in 0 until maxDataLen) {
            for (b in dataBlocks) if (i < b.size) out.add(b[i])
        }
        for (i in 0 until spec.ecPerBlock) {
            for (b in ecBlocks) out.add(b[i])
        }
        return out.toIntArray()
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

    private fun rsComputeRemainder(data: IntArray, gen: IntArray): IntArray {
        val rem = IntArray(gen.size - 1)
        for (byteVal in data) {
            val factor = byteVal xor rem[0]
            System.arraycopy(rem, 1, rem, 0, rem.size - 1)
            rem[rem.size - 1] = 0
            for (j in rem.indices) {
                rem[j] = rem[j] xor gfMul(gen[j + 1], factor)
            }
        }
        return rem
    }

    private fun gfMul(a: Int, b: Int): Int {
        if (a == 0 || b == 0) return 0
        return GF_EXP[GF_LOG[a] + GF_LOG[b]]
    }

    private fun placeFunctionPatterns(
        spec: VersionSpec,
        size: Int,
        grid: Array<BooleanArray>,
        fixed: Array<BooleanArray>
    ) {
        fun setMod(r: Int, c: Int, dark: Boolean) {
            if (r in 0 until size && c in 0 until size) {
                grid[r][c] = dark
                fixed[r][c] = true
            }
        }

        fun placeFinder(top: Int, left: Int) {
            for (dr in -1..7) {
                for (dc in -1..7) {
                    val r = top + dr
                    val c = left + dc
                    if (r !in 0 until size || c !in 0 until size) continue
                    val dark = dr in 0..6 && dc in 0..6 &&
                        (dr == 0 || dr == 6 || dc == 0 || dc == 6 || (dr in 2..4 && dc in 2..4))
                    setMod(r, c, dark)
                }
            }
        }
        placeFinder(0, 0)
        placeFinder(0, size - 7)
        placeFinder(size - 7, 0)

        for (i in 8 until size - 8) {
            val dark = (i % 2 == 0)
            setMod(6, i, dark)
            setMod(i, 6, dark)
        }

        val pos = spec.align
        for (cy in pos) {
            for (cx in pos) {
                if (fixed[cy][cx]) continue
                for (dr in -2..2) {
                    for (dc in -2..2) {
                        val dark = dr == -2 || dr == 2 || dc == -2 || dc == 2 || (dr == 0 && dc == 0)
                        setMod(cy + dr, cx + dc, dark)
                    }
                }
            }
        }

        // Format info & dark module reserves
        for (i in 0..8) {
            if (!fixed[8][i]) fixed[8][i] = true
            if (!fixed[i][8]) fixed[i][8] = true
        }
        for (i in 0..7) {
            fixed[8][size - 1 - i] = true
            fixed[size - 1 - i][8] = true
        }
        setMod(size - 8, 8, true)

        if (spec.version >= 7) {
            var rem = spec.version shl 12
            for (i in 5 downTo 0) {
                if (((rem ushr (i + 12)) and 1) != 0) rem = rem xor (0x1F25 shl i)
            }
            val bits = (spec.version shl 12) or rem
            for (i in 0 until 18) {
                val dark = ((bits ushr i) and 1) != 0
                setMod(i / 3, (i % 3) + size - 11, dark)
                setMod((i % 3) + size - 11, i / 3, dark)
            }
        }
    }

    private fun placeDataBits(
        stream: IntArray,
        size: Int,
        grid: Array<BooleanArray>,
        fixed: Array<BooleanArray>
    ) {
        var bitIdx = 0
        val totalBits = stream.size * 8
        var up = true
        var col = size - 1
        while (col >= 1) {
            if (col == 6) col--
            for (step in 0 until size) {
                val row = if (up) size - 1 - step else step
                for (dc in 0..1) {
                    val c = col - dc
                    if (fixed[row][c]) continue
                    val dark = if (bitIdx < totalBits) {
                        val b = stream[bitIdx ushr 3]
                        ((b ushr (7 - (bitIdx and 7))) and 1) != 0
                    } else {
                        false
                    }
                    grid[row][c] = dark
                    bitIdx++
                }
            }
            col -= 2
            up = !up
        }
    }

    private fun applyMask(grid: Array<BooleanArray>, fixed: Array<BooleanArray>, size: Int, mask: Int) {
        for (r in 0 until size) {
            for (c in 0 until size) {
                if (fixed[r][c]) continue
                val invert = when (mask) {
                    0 -> (r + c) % 2 == 0
                    1 -> r % 2 == 0
                    2 -> c % 3 == 0
                    3 -> (r + c) % 3 == 0
                    4 -> ((r / 2) + (c / 3)) % 2 == 0
                    5 -> (r * c) % 2 + (r * c) % 3 == 0
                    6 -> ((r * c) % 2 + (r * c) % 3) % 2 == 0
                    else -> ((r + c) % 2 + (r * c) % 3) % 2 == 0
                }
                if (invert) grid[r][c] = !grid[r][c]
            }
        }
    }

    private fun placeFormatInfo(grid: Array<BooleanArray>, size: Int, mask: Int) {
        val data = mask and 0x7 // EC level M = 00
        var rem = data shl 10
        for (i in 4 downTo 0) {
            if (((rem ushr (i + 10)) and 1) != 0) rem = rem xor (0x537 shl i)
        }
        val bits = ((data shl 10) or rem) xor 0x5412

        for (i in 0 until 15) {
            val mod = ((bits ushr i) and 1) != 0
            when {
                i < 6 -> grid[i][8] = mod
                i < 8 -> grid[i + 1][8] = mod
                else -> grid[size - 15 + i][8] = mod
            }
            when {
                i < 8 -> grid[8][size - i - 1] = mod
                i < 9 -> grid[8][15 - i] = mod
                else -> grid[8][14 - i] = mod
            }
        }
        grid[size - 8][8] = true
    }

    private fun penaltyScore(grid: Array<BooleanArray>, size: Int): Int {
        var score = 0
        // Rule 1: 5+ consecutive same-color modules
        for (r in 0 until size) {
            var runH = 1
            var runV = 1
            for (c in 1 until size) {
                if (grid[r][c] == grid[r][c - 1]) {
                    runH++
                    if (runH == 5) score += 3 else if (runH > 5) score++
                } else runH = 1
                if (grid[c][r] == grid[c - 1][r]) {
                    runV++
                    if (runV == 5) score += 3 else if (runV > 5) score++
                } else runV = 1
            }
        }
        // Rule 2: 2x2 blocks
        for (r in 0 until size - 1) {
            for (c in 0 until size - 1) {
                val color = grid[r][c]
                if (color == grid[r][c + 1] && color == grid[r + 1][c] && color == grid[r + 1][c + 1]) {
                    score += 3
                }
            }
        }
        // Rule 3: finder-like 1:1:3:1:1 patterns
        fun hasFinderPat(isRow: Boolean, idx: Int, start: Int): Boolean {
            fun get(k: Int) = if (isRow) grid[idx][start + k] else grid[start + k][idx]
            val p1 = get(0) && !get(1) && get(2) && get(3) && get(4) && !get(5) && get(6) &&
                !get(7) && !get(8) && !get(9) && !get(10)
            val p2 = !get(0) && !get(1) && !get(2) && !get(3) &&
                get(4) && !get(5) && get(6) && get(7) && get(8) && !get(9) && get(10)
            return p1 || p2
        }
        for (i in 0 until size) {
            for (s in 0..size - 11) {
                if (hasFinderPat(true, i, s)) score += 40
                if (hasFinderPat(false, i, s)) score += 40
            }
        }
        // Rule 4: dark ratio
        var darkCount = 0
        for (r in 0 until size) for (c in 0 until size) if (grid[r][c]) darkCount++
        val pct = (darkCount * 100) / (size * size)
        val k = kotlin.math.abs(pct - 50) / 5
        score += k * 10
        return score
    }
}

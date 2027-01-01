package dev.jpolson.nexuscore.ui.decks

/**
 * Pure-Kotlin QR Code Model 2 encoder (Byte mode, ECC Level M, Versions 1..6).
 * Renders a scannable Boolean matrix in Compose Canvas without external zxing dependencies.
 */
internal object PureQrMatrix {

    private data class VersionSpec(
        val version: Int,
        val size: Int,
        val dataCodewords: Int,
        val ecCodewordsPerBlock: Int,
        val numBlocks: Int,
        val alignmentCenters: IntArray
    ) {
        val dataCapacityBytes: Int get() = dataCodewords - 2 // 4-bit mode + 8-bit len + 4-bit term
    }

    private val VERSION_SPECS = listOf(
        VersionSpec(1, 21, 16, 10, 1, intArrayOf()),
        VersionSpec(2, 25, 28, 16, 1, intArrayOf(6, 18)),
        VersionSpec(3, 29, 44, 26, 1, intArrayOf(6, 22)),
        VersionSpec(4, 33, 64, 18, 2, intArrayOf(6, 26)),
        VersionSpec(5, 37, 86, 24, 2, intArrayOf(6, 30)),
        VersionSpec(6, 41, 108, 16, 4, intArrayOf(6, 34))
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

    fun encode(text: String): Array<BooleanArray> {
        val rawBytes = text.encodeToByteArray()
        val spec = VERSION_SPECS.firstOrNull { rawBytes.size <= it.dataCapacityBytes }
            ?: VERSION_SPECS.last()
        val payload = if (rawBytes.size > spec.dataCapacityBytes) {
            rawBytes.copyOf(spec.dataCapacityBytes)
        } else {
            rawBytes
        }

        val dataCodewords = buildDataCodewords(payload, spec)
        val finalCodewords = interleaveWithEcc(dataCodewords, spec)
        val size = spec.size
        val modules = Array(size) { BooleanArray(size) }
        val isFunction = Array(size) { BooleanArray(size) }

        placeFinderPattern(modules, isFunction, 0, 0)
        placeFinderPattern(modules, isFunction, size - 7, 0)
        placeFinderPattern(modules, isFunction, 0, size - 7)
        placeAlignmentPatterns(modules, isFunction, spec)
        placeTimingPatterns(modules, isFunction, size)
        // Dark module
        modules[4 * spec.version + 9][8] = true
        isFunction[4 * spec.version + 9][8] = true
        reserveFormatInfo(isFunction, size)

        placeDataBits(modules, isFunction, finalCodewords, size)

        // Choose mask 0..7 with best penalty score (simplified ISO/IEC 18004 mask 0 fallback)
        var bestMask = 0
        var bestPenalty = Int.MAX_VALUE
        for (mask in 0 until 8) {
            val candidate = Array(size) { r -> modules[r].clone() }
            applyMask(candidate, isFunction, size, mask)
            placeFormatInfo(candidate, size, mask)
            val p = computePenalty(candidate, size)
            if (p < bestPenalty) {
                bestPenalty = p
                bestMask = mask
            }
        }
        applyMask(modules, isFunction, size, bestMask)
        placeFormatInfo(modules, size, bestMask)
        return modules
    }

    private fun buildDataCodewords(payload: ByteArray, spec: VersionSpec): IntArray {
        val bits = ArrayList<Int>(spec.dataCodewords * 8)
        fun appendBits(value: Int, count: Int) {
            for (i in count - 1 downTo 0) {
                bits.add((value ushr i) and 1)
            }
        }
        // Byte mode = 0100
        appendBits(0b0100, 4)
        appendBits(payload.size, 8)
        for (b in payload) {
            appendBits(b.toInt() and 0xFF, 8)
        }
        val totalBits = spec.dataCodewords * 8
        val termBits = minOf(4, totalBits - bits.size)
        appendBits(0, termBits)
        while (bits.size % 8 != 0) bits.add(0)

        val codewords = IntArray(spec.dataCodewords)
        var byteIdx = 0
        var i = 0
        while (i < bits.size && byteIdx < codewords.size) {
            var v = 0
            for (j in 0 until 8) v = (v shl 1) or bits[i + j]
            codewords[byteIdx++] = v
            i += 8
        }
        var padToggle = true
        while (byteIdx < codewords.size) {
            codewords[byteIdx++] = if (padToggle) 0xEC else 0x11
            padToggle = !padToggle
        }
        return codewords
    }

    private fun interleaveWithEcc(data: IntArray, spec: VersionSpec): IntArray {
        val blockSize = spec.dataCodewords / spec.numBlocks
        val dataBlocks = Array(spec.numBlocks) { b ->
            data.copyOfRange(b * blockSize, (b + 1) * blockSize)
        }
        val ecBlocks = Array(spec.numBlocks) { b ->
            computeReedSolomon(dataBlocks[b], spec.ecCodewordsPerBlock)
        }
        val out = IntArray(spec.dataCodewords + spec.ecCodewordsPerBlock * spec.numBlocks)
        var idx = 0
        for (col in 0 until blockSize) {
            for (b in 0 until spec.numBlocks) {
                out[idx++] = dataBlocks[b][col]
            }
        }
        for (col in 0 until spec.ecCodewordsPerBlock) {
            for (b in 0 until spec.numBlocks) {
                out[idx++] = ecBlocks[b][col]
            }
        }
        return out
    }

    private fun computeReedSolomon(data: IntArray, ecCount: Int): IntArray {
        var gen = intArrayOf(1)
        for (i in 0 until ecCount) {
            val next = IntArray(gen.size + 1)
            val root = GF_EXP[i]
            for (j in gen.indices) {
                next[j] = next[j] xor gen[j]
                next[j + 1] = next[j + 1] xor gfMul(gen[j], root)
            }
            gen = next
        }
        val result = IntArray(ecCount)
        for (b in data) {
            val factor = b xor result[0]
            System.arraycopy(result, 1, result, 0, ecCount - 1)
            result[ecCount - 1] = 0
            for (j in 0 until ecCount) {
                result[j] = result[j] xor gfMul(gen[j + 1], factor)
            }
        }
        return result
    }

    private fun gfMul(a: Int, b: Int): Int {
        if (a == 0 || b == 0) return 0
        return GF_EXP[GF_LOG[a] + GF_LOG[b]]
    }

    private fun placeFinderPattern(
        modules: Array<BooleanArray>,
        isFunc: Array<BooleanArray>,
        row: Int,
        col: Int
    ) {
        val size = modules.size
        for (dy in -1..7) {
            for (dx in -1..7) {
                val r = row + dy
                val c = col + dx
                if (r !in 0 until size || c !in 0 until size) continue
                val inOuter = dy in 0..6 && dx in 0..6
                val isBorder = dy == 0 || dy == 6 || dx == 0 || dx == 6
                val isCenter = dy in 2..4 && dx in 2..4
                modules[r][c] = inOuter && (isBorder || isCenter)
                isFunc[r][c] = true
            }
        }
    }

    private fun placeAlignmentPatterns(
        modules: Array<BooleanArray>,
        isFunc: Array<BooleanArray>,
        spec: VersionSpec
    ) {
        val centers = spec.alignmentCenters
        if (centers.isEmpty()) return
        for (cy in centers) {
            for (cx in centers) {
                if (isFunc[cy][cx]) continue
                for (dy in -2..2) {
                    for (dx in -2..2) {
                        val r = cy + dy
                        val c = cx + dx
                        val dist = maxOf(kotlin.math.abs(dy), kotlin.math.abs(dx))
                        modules[r][c] = dist != 1
                        isFunc[r][c] = true
                    }
                }
            }
        }
    }

    private fun placeTimingPatterns(
        modules: Array<BooleanArray>,
        isFunc: Array<BooleanArray>,
        size: Int
    ) {
        for (i in 8 until size - 8) {
            val dark = (i % 2) == 0
            if (!isFunc[6][i]) {
                modules[6][i] = dark
                isFunc[6][i] = true
            }
            if (!isFunc[i][6]) {
                modules[i][6] = dark
                isFunc[i][6] = true
            }
        }
    }

    private fun reserveFormatInfo(isFunc: Array<BooleanArray>, size: Int) {
        for (i in 0..8) {
            isFunc[8][i] = true
            isFunc[i][8] = true
        }
        for (i in 0..7) {
            isFunc[8][size - 1 - i] = true
            isFunc[size - 1 - i][8] = true
        }
    }

    private fun placeDataBits(
        modules: Array<BooleanArray>,
        isFunc: Array<BooleanArray>,
        codewords: IntArray,
        size: Int
    ) {
        var bitIdx = 0
        val totalBits = codewords.size * 8
        var up = true
        var right = size - 1
        while (right >= 1) {
            if (right == 6) right = 5
            for (step in 0 until size) {
                val r = if (up) size - 1 - step else step
                for (dx in 0..1) {
                    val c = right - dx
                    if (!isFunc[r][c]) {
                        val dark = if (bitIdx < totalBits) {
                            ((codewords[bitIdx ushr 3] ushr (7 - (bitIdx and 7))) and 1) != 0
                        } else {
                            false
                        }
                        modules[r][c] = dark
                        bitIdx++
                    }
                }
            }
            up = !up
            right -= 2
        }
    }

    private fun applyMask(
        modules: Array<BooleanArray>,
        isFunc: Array<BooleanArray>,
        size: Int,
        mask: Int
    ) {
        for (r in 0 until size) {
            for (c in 0 until size) {
                if (isFunc[r][c]) continue
                val invert = when (mask) {
                    0 -> (r + c) % 2 == 0
                    1 -> r % 2 == 0
                    2 -> c % 3 == 0
                    3 -> (r + c) % 3 == 0
                    4 -> ((r / 2) + (c / 3)) % 2 == 0
                    5 -> ((r * c) % 2) + ((r * c) % 3) == 0
                    6 -> (((r * c) % 2) + ((r * c) % 3)) % 2 == 0
                    7 -> (((r + c) % 2) + ((r * c) % 3)) % 2 == 0
                    else -> false
                }
                if (invert) modules[r][c] = !modules[r][c]
            }
        }
    }

    private fun placeFormatInfo(modules: Array<BooleanArray>, size: Int, mask: Int) {
        // ECC Level M = 0b00
        val data = mask and 0x7
        var rem = data shl 10
        for (i in 0 until 5) {
            if ((rem ushr (14 - i)) and 1 != 0) {
                rem = rem xor (0x537 shl (4 - i))
            }
        }
        val bits = ((data shl 10) or rem) xor 0x5412

        // Top-left around finder (MSB bit 14 -> LSB bit 0)
        for (i in 0..5) modules[8][i] = bitAt(bits, 14 - i)
        modules[8][7] = bitAt(bits, 8)
        modules[8][8] = bitAt(bits, 7)
        modules[7][8] = bitAt(bits, 6)
        for (i in 9..14) modules[14 - i][8] = bitAt(bits, 14 - i)

        // Bottom-left & top-right
        for (i in 0..6) modules[size - 1 - i][8] = bitAt(bits, 14 - i)
        for (i in 7..14) modules[8][size - 15 + i] = bitAt(bits, 14 - i)
    }

    private fun bitAt(bits: Int, index: Int): Boolean = ((bits ushr index) and 1) != 0

    private fun computePenalty(m: Array<BooleanArray>, size: Int): Int {
        var penalty = 0
        // Horizontal runs
        for (r in 0 until size) {
            var run = 1
            for (c in 1 until size) {
                if (m[r][c] == m[r][c - 1]) {
                    run++
                } else {
                    if (run >= 5) penalty += 3 + (run - 5)
                    run = 1
                }
            }
            if (run >= 5) penalty += 3 + (run - 5)
        }
        // Vertical runs
        for (c in 0 until size) {
            var run = 1
            for (r in 1 until size) {
                if (m[r][c] == m[r - 1][c]) {
                    run++
                } else {
                    if (run >= 5) penalty += 3 + (run - 5)
                    run = 1
                }
            }
            if (run >= 5) penalty += 3 + (run - 5)
        }
        // 2x2 blocks
        for (r in 0 until size - 1) {
            for (c in 0 until size - 1) {
                val v = m[r][c]
                if (m[r][c + 1] == v && m[r + 1][c] == v && m[r + 1][c + 1] == v) {
                    penalty += 3
                }
            }
        }
        return penalty
    }
}

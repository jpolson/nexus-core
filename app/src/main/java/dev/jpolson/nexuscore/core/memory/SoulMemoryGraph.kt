package dev.jpolson.nexuscore.core.memory

import android.content.Context
import dev.jpolson.nexuscore.core.storage.MemoryEdgeEntity
import dev.jpolson.nexuscore.core.storage.MemoryNodeEntity
import dev.jpolson.nexuscore.core.storage.NexusDatabase
import kotlinx.coroutines.flow.Flow
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.UUID
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-Kotlin 128-dimensional L2-normalized signed feature-hashing embedder over
 * word unigrams, word bigrams, and character 3/4-grams.
 *
 * Requires zero native libraries (avoids 16 KB ELF alignment issues) and runs in microseconds.
 */
object HashedVectorEmbedder {
    const val DIM = 128

    private val SPLIT_REGEX = Regex("[^a-z0-9_]+")
    private val STOP_WORDS = setOf(
        "the", "and", "for", "with", "that", "this", "from", "are", "was", "were",
        "have", "has", "had", "not", "but", "you", "your", "can", "will", "into"
    )

    fun embed(text: String): FloatArray {
        val vec = FloatArray(DIM)
        val clean = text.lowercase(Locale.ROOT).trim()
        if (clean.isEmpty()) return vec

        val words = clean.split(SPLIT_REGEX).filter { it.length >= 2 && it !in STOP_WORDS }
        val termCounts = HashMap<String, Float>(words.size * 3 + 16)

        for (i in words.indices) {
            val w = words[i]
            termCounts["u:$w"] = (termCounts["u:$w"] ?: 0f) + 2.0f
            if (i + 1 < words.size) {
                val bg = "b:${w}_${words[i + 1]}"
                termCounts[bg] = (termCounts[bg] ?: 0f) + 1.4f
            }
            if (w.length >= 3) {
                for (k in 0..w.length - 3) {
                    val tri = "c:${w.substring(k, k + 3)}"
                    termCounts[tri] = (termCounts[tri] ?: 0f) + 0.65f
                }
            }
            if (w.length >= 4) {
                for (k in 0..w.length - 4) {
                    val quad = "q:${w.substring(k, k + 4)}"
                    termCounts[quad] = (termCounts[quad] ?: 0f) + 0.55f
                }
            }
        }

        if (termCounts.isEmpty()) {
            termCounts["raw:$clean"] = 1f
        }

        for ((feature, rawWeight) in termCounts) {
            val h1 = fnv1a64(feature, 0xCBF29CE484222325uL)
            val h2 = fnv1a64(feature, 0x84222325CBF29CE4uL)
            val bucket = ((h1 and 0x7FFFFFFFFFFFFFFFuL).toLong() % DIM).toInt()
            val sign = if ((h2 and 1uL) == 0uL) 1f else -1f
            val sublinear = 1f + ln(rawWeight.coerceAtLeast(1f))
            vec[bucket] += sign * sublinear
        }

        // L2 normalize
        var normSq = 0f
        for (v in vec) normSq += v * v
        if (normSq > 1e-12f) {
            val invNorm = 1f / sqrt(normSq)
            for (i in vec.indices) vec[i] *= invNorm
        }
        return vec
    }

    fun toByteArray(vector: FloatArray): ByteArray {
        val buffer = ByteBuffer.allocate(vector.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (v in vector) buffer.putFloat(v)
        return buffer.array()
    }

    fun fromByteArray(blob: ByteArray): FloatArray {
        val count = blob.size / 4
        if (count == 0) return FloatArray(DIM)
        val buffer = ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(count) { buffer.float }
    }

    fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        val len = minOf(a.size, b.size)
        if (len == 0) return 0f
        var dot = 0f
        var na = 0f
        var nb = 0f
        for (i in 0 until len) {
            val av = a[i]
            val bv = b[i]
            dot += av * bv
            na += av * av
            nb += bv * bv
        }
        val denom = sqrt(na * nb)
        return if (denom > 1e-12f) (dot / denom).coerceIn(-1f, 1f) else 0f
    }

    private fun fnv1a64(s: String, seed: ULong): ULong {
        var hash = seed
        val prime = 0x100000001B3uL
        for (i in s.indices) {
            hash = hash xor s[i].code.toULong()
            hash *= prime
        }
        return hash
    }
}

data class MemorySearchHit(
    val node: MemoryNodeEntity,
    val score: Float,
    val vectorScore: Float,
    val lexicalScore: Float
)

/**
 * Room-backed Soul Memory Constellation graph with:
 * - Pre-seeded Pixel 11 / AI Core / Omalauncher Arch / User core nodes so Deck 04 looks alive on boot.
 * - Hybrid 128-dim hashed n-gram vector cosine + BM25-style FTS lexical retrieval.
 * - Zero-GC iterative 2D Barnes-Hut quadtree + spring force simulation for up to 2,000 nodes at 120 Hz.
 */
class SoulMemoryGraph(
    context: Context,
    private val db: NexusDatabase
) {
    private val appContext: Context = context.applicationContext ?: context
    private val memoryDao = db.memoryDao()

    // Flat zero-GC simulation buffers (max 2,000 nodes by default, auto-grown only on resize).
    private val maxSupportedNodes = 2048
    private var simEdgeFrom = IntArray(0)
    private var simEdgeTo = IntArray(0)
    private var simEdgeWeight = FloatArray(0)
    private var simEdgeCount = 0

    // Reusable quadtree flat pools (no heap allocations per frame).
    private var qtCapacity = 0
    private var qtMinX = FloatArray(0)
    private var qtMaxX = FloatArray(0)
    private var qtMinY = FloatArray(0)
    private var qtMaxY = FloatArray(0)
    private var qtMass = FloatArray(0)
    private var qtCx = FloatArray(0)
    private var qtCy = FloatArray(0)
    private var qtBody = IntArray(0)       // >=0 leaf body index, -1 empty, -2 internal node
    private var qtChildren = IntArray(0)   // 4 child indices per node (stride 4)
    private var qtStack = IntArray(0)      // iterative traversal stack
    private var qtNodeCount = 0
    private var forceX = FloatArray(0)
    private var forceY = FloatArray(0)

    init {
        ensureSimBuffers(maxSupportedNodes)
    }

    fun observeNodes(): Flow<List<MemoryNodeEntity>> = memoryDao.observeAllNodes()

    fun observeEdges(): Flow<List<MemoryEdgeEntity>> = memoryDao.observeAllEdges()

    suspend fun getAllNodes(): List<MemoryNodeEntity> = memoryDao.getAllNodes()

    suspend fun getAllEdges(): List<MemoryEdgeEntity> = memoryDao.getAllEdges()

    suspend fun ensureSeeded() {
        if (memoryDao.countNodes() > 0) return
        val now = System.currentTimeMillis()
        val seededNodes = SEED_NODES.mapIndexed { idx, spec ->
            val blob = HashedVectorEmbedder.toByteArray(
                HashedVectorEmbedder.embed("${spec.label} ${spec.kind} ${spec.content}")
            )
            MemoryNodeEntity(
                nodeId = spec.id,
                label = spec.label,
                kind = spec.kind,
                content = spec.content,
                embeddingBlob = blob,
                importance = spec.importance,
                accessCount = 0,
                createdAtMs = now - (SEED_NODES.size - idx) * 1000L
            )
        }
        val seededEdges = SEED_EDGES.mapIndexed { idx, edge ->
            MemoryEdgeEntity(
                edgeId = "edge_seed_$idx",
                fromNodeId = edge.from,
                toNodeId = edge.to,
                relation = edge.relation,
                weight = edge.weight
            )
        }
        memoryDao.upsertNodes(seededNodes)
        memoryDao.upsertEdges(seededEdges)
    }

    suspend fun addOrUpdateMemory(
        label: String,
        kind: String,
        content: String,
        importance: Float = 0.6f,
        nodeId: String = "mem_${UUID.randomUUID().toString().take(12)}"
    ): MemoryNodeEntity {
        val validKind = kind.uppercase(Locale.ROOT).takeIf { it in VALID_KINDS } ?: KIND_FACT
        val embedding = HashedVectorEmbedder.embed("$label $validKind $content")
        val existing = memoryDao.getNodeById(nodeId)
        val entity = MemoryNodeEntity(
            nodeId = nodeId,
            label = label.trim(),
            kind = validKind,
            content = content.trim(),
            embeddingBlob = HashedVectorEmbedder.toByteArray(embedding),
            importance = importance.coerceIn(0.05f, 1.0f),
            accessCount = existing?.accessCount ?: 0,
            createdAtMs = existing?.createdAtMs ?: System.currentTimeMillis()
        )
        memoryDao.upsertNode(entity)
        return entity
    }

    suspend fun linkMemories(
        fromNodeId: String,
        toNodeId: String,
        relation: String,
        weight: Float = 0.7f
    ): MemoryEdgeEntity {
        val edge = MemoryEdgeEntity(
            edgeId = "edge_${fromNodeId}_${toNodeId}_${relation.lowercase(Locale.ROOT).replace(' ', '_')}",
            fromNodeId = fromNodeId,
            toNodeId = toNodeId,
            relation = relation.trim(),
            weight = weight.coerceIn(0.1f, 1.0f)
        )
        memoryDao.upsertEdge(edge)
        return edge
    }

    suspend fun deleteMemory(nodeId: String) {
        memoryDao.deleteEdgesForNode(nodeId)
        memoryDao.deleteNodeById(nodeId)
    }

    suspend fun recordAccess(nodeId: String) {
        memoryDao.incrementAccessCount(nodeId)
    }

    /**
     * Hybrid retrieval combining 128-dim hashed n-gram vector cosine similarity and
     * BM25-weighted lexical FTS matching, plus importance/access priors.
     */
    suspend fun queryRelevantMemories(query: String, limit: Int = 5): List<MemoryNodeEntity> =
        queryRelevantMemoriesScored(query, limit).map { it.node }

    suspend fun queryRelevantMemoriesScored(query: String, limit: Int = 5): List<MemorySearchHit> {
        val allNodes = memoryDao.getAllNodes()
        if (allNodes.isEmpty() || limit <= 0) return emptyList()

        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) {
            return allNodes
                .sortedByDescending { it.importance + (it.accessCount * 0.02f).coerceAtMost(0.3f) }
                .take(limit)
                .map { MemorySearchHit(it, it.importance, 0f, 0f) }
        }

        val queryVec = HashedVectorEmbedder.embed(cleanQuery)
        val queryTerms = cleanQuery.lowercase(Locale.ROOT)
            .split(Regex("[^a-z0-9_]+"))
            .filter { it.length >= 2 }
            .distinct()

        // Compute document frequency across the constellation for lightweight IDF weighting.
        val dfMap = HashMap<String, Int>(queryTerms.size * 2 + 1)
        val totalDocs = allNodes.size.toFloat()
        if (queryTerms.isNotEmpty()) {
            for (node in allNodes) {
                val docText = "${node.label} ${node.kind} ${node.content}".lowercase(Locale.ROOT)
                for (term in queryTerms) {
                    if (docText.contains(term)) {
                        dfMap[term] = (dfMap[term] ?: 0) + 1
                    }
                }
            }
        }

        val hits = ArrayList<MemorySearchHit>(allNodes.size)
        for (node in allNodes) {
            val nodeVec = HashedVectorEmbedder.fromByteArray(node.embeddingBlob)
            val cosSim = HashedVectorEmbedder.cosineSimilarity(queryVec, nodeVec).coerceAtLeast(0f)

            val labelLower = node.label.lowercase(Locale.ROOT)
            val contentLower = node.content.lowercase(Locale.ROOT)
            var lexScore = 0f
            for (term in queryTerms) {
                val df = dfMap[term] ?: 0
                if (df == 0) continue
                val idf = ln(((totalDocs - df + 0.5f) / (df + 0.5f)) + 1f).coerceAtLeast(0.1f)
                val labelBoost = if (labelLower.contains(term)) 2.2f else 0f
                val exactLabel = if (labelLower == term) 1.5f else 0f
                val contentHit = if (contentLower.contains(term)) 1.0f else 0f
                val tf = labelBoost + exactLabel + contentHit
                if (tf > 0f) {
                    lexScore += idf * ((tf * 2.2f) / (tf + 1.2f))
                }
            }
            val normalizedLex = (lexScore / (queryTerms.size.coerceAtLeast(1) * 3.0f)).coerceIn(0f, 1f)
            val priorBoost = (node.importance * 0.12f) + (node.accessCount * 0.008f).coerceAtMost(0.08f)
            val blended = (cosSim * 0.52f) + (normalizedLex * 0.48f) + priorBoost
            hits.add(MemorySearchHit(node, blended, cosSim, normalizedLex))
        }

        return hits
            .sortedByDescending { it.score }
            .take(limit)
    }

    /**
     * Compact text representation suitable for Nano 4's ~250-token memory/skill injection slot.
     */
    suspend fun formatMemoriesForPrompt(
        query: String,
        limit: Int = 4,
        maxChars: Int = 600
    ): String {
        val hits = queryRelevantMemoriesScored(query, limit)
        if (hits.isEmpty() || maxChars <= 0) return ""
        val sb = StringBuilder()
        for (hit in hits) {
            val line = "- [${hit.node.kind}] ${hit.node.label}: ${hit.node.content}\n"
            if (sb.length + line.length <= maxChars) {
                sb.append(line)
            } else {
                break
            }
        }
        return sb.toString().trim()
    }

    // -------------------------------------------------------------------------
    // Zero-GC Barnes-Hut Force Layout Simulation (Deck 04 Soul @ 120 Hz)
    // -------------------------------------------------------------------------

    /**
     * Registers indexed edge arrays for zero-GC spring forces during [stepSimulation].
     */
    fun setEdgesForSimulation(
        fromIndices: IntArray,
        toIndices: IntArray,
        weights: FloatArray = FloatArray(fromIndices.size) { 0.7f }
    ) {
        val count = minOf(fromIndices.size, toIndices.size, weights.size)
        simEdgeFrom = fromIndices
        simEdgeTo = toIndices
        simEdgeWeight = weights
        simEdgeCount = count
    }

    /**
     * Places nodes on a deterministic golden-angle Fibonacci spiral in normalized space `[-1, 1]`
     * with layered pseudo-3D `zDepth` in `[-1, 1]`.
     */
    fun initializeLayout(
        nodeCount: Int,
        positionsXY: FloatArray,
        velocitiesXY: FloatArray,
        zDepth: FloatArray,
        seed: Long = 1337L
    ) {
        val count = minOf(nodeCount, positionsXY.size / 2, velocitiesXY.size / 2, zDepth.size)
        var rng = seed
        val goldenAngle = 2.39996323f
        for (i in 0 until count) {
            val frac = (i + 1f) / (count.coerceAtLeast(1) + 1f)
            val radius = 0.14f + 0.74f * sqrt(frac)
            val theta = i * goldenAngle
            positionsXY[i * 2] = cos(theta) * radius
            positionsXY[i * 2 + 1] = sin(theta) * radius
            velocitiesXY[i * 2] = 0f
            velocitiesXY[i * 2 + 1] = 0f
            rng = rng * 6364136223846793005L + 1442695040888963407L
            val zRand = ((rng ushr 40).toFloat() / (1L shl 24).toFloat()) * 2f - 1f
            zDepth[i] = (zRand * 0.85f).coerceIn(-1f, 1f)
        }
    }

    /**
     * Advances the 2D Barnes-Hut repulsive-spring force layout in-place with zero allocations.
     * Safe to invoke off the main thread for up to 2,000+ nodes.
     */
    fun stepSimulation(
        positionsXY: FloatArray,
        velocitiesXY: FloatArray,
        zDepth: FloatArray
    ) {
        val count = minOf(
            positionsXY.size / 2,
            velocitiesXY.size / 2,
            zDepth.size,
            maxSupportedNodes
        )
        if (count <= 0) return
        ensureSimBuffers(count)

        val dt = 0.016f
        val theta = 0.65f
        val thetaSq = theta * theta
        val repulsionK = 0.018f
        val gravityK = 0.85f
        val springK = 2.6f
        val restLength = 0.24f
        val softening = 0.0025f
        val damping = 0.86f
        val maxSpeed = 1.6f

        // 1. Compute bounding square of active nodes.
        var minX = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        for (i in 0 until count) {
            val px = positionsXY[i * 2]
            val py = positionsXY[i * 2 + 1]
            if (px < minX) minX = px
            if (px > maxX) maxX = px
            if (py < minY) minY = py
            if (py > maxY) maxY = py
            forceX[i] = -px * gravityK
            forceY[i] = -py * gravityK
        }
        val span = maxOf(maxX - minX, maxY - minY, 1.0f) * 0.55f + 0.1f
        val midX = (minX + maxX) * 0.5f
        val midY = (minY + maxY) * 0.5f

        // 2. Build flat Barnes-Hut quadtree iteratively (no recursion, no allocation).
        qtNodeCount = 0
        val root = allocQtNode(midX - span, midX + span, midY - span, midY + span)
        for (i in 0 until count) {
            insertBodyIntoQuadtree(root, i, positionsXY[i * 2], positionsXY[i * 2 + 1])
        }

        // 3. Evaluate Barnes-Hut repulsive forces using an explicit integer stack.
        for (i in 0 until count) {
            val px = positionsXY[i * 2]
            val py = positionsXY[i * 2 + 1]
            var fx = forceX[i]
            var fy = forceY[i]

            var sp = 0
            qtStack[sp++] = root
            while (sp > 0) {
                val nodeIdx = qtStack[--sp]
                val mass = qtMass[nodeIdx]
                if (mass <= 0f) continue
                val body = qtBody[nodeIdx]
                if (body == i) continue

                val dx = px - qtCx[nodeIdx]
                val dy = py - qtCy[nodeIdx]
                val distSq = dx * dx + dy * dy + softening

                if (body >= 0) {
                    // Leaf node containing another body.
                    val invDist = 1f / sqrt(distSq)
                    val f = repulsionK * mass / distSq
                    fx += dx * invDist * f
                    fy += dy * invDist * f
                } else {
                    // Internal node: check Barnes-Hut opening criterion (s^2 / d^2 < theta^2).
                    val width = qtMaxX[nodeIdx] - qtMinX[nodeIdx]
                    if (width * width < thetaSq * distSq) {
                        val invDist = 1f / sqrt(distSq)
                        val f = repulsionK * mass / distSq
                        fx += dx * invDist * f
                        fy += dy * invDist * f
                    } else {
                        val base = nodeIdx * 4
                        val c0 = qtChildren[base]
                        val c1 = qtChildren[base + 1]
                        val c2 = qtChildren[base + 2]
                        val c3 = qtChildren[base + 3]
                        if (sp + 4 < qtStack.size) {
                            if (c0 >= 0 && qtMass[c0] > 0f) qtStack[sp++] = c0
                            if (c1 >= 0 && qtMass[c1] > 0f) qtStack[sp++] = c1
                            if (c2 >= 0 && qtMass[c2] > 0f) qtStack[sp++] = c2
                            if (c3 >= 0 && qtMass[c3] > 0f) qtStack[sp++] = c3
                        }
                    }
                }
            }
            forceX[i] = fx
            forceY[i] = fy
        }

        // 4. Accumulate Hookean spring attraction along graph edges.
        for (e in 0 until simEdgeCount) {
            val a = simEdgeFrom[e]
            val b = simEdgeTo[e]
            if (a < 0 || a >= count || b < 0 || b >= count || a == b) continue
            val dx = positionsXY[b * 2] - positionsXY[a * 2]
            val dy = positionsXY[b * 2 + 1] - positionsXY[a * 2 + 1]
            val dist = sqrt(dx * dx + dy * dy + 1e-6f)
            val w = simEdgeWeight[e]
            val displacement = dist - restLength
            val f = springK * w * displacement
            val fx = (dx / dist) * f
            val fy = (dy / dist) * f
            forceX[a] += fx
            forceY[a] += fy
            forceX[b] -= fx
            forceY[b] -= fy
        }

        // 5. Integrate velocities/positions and softly relax pseudo-3D zDepth.
        val maxSpeedSq = maxSpeed * maxSpeed
        for (i in 0 until count) {
            val ix = i * 2
            val iy = ix + 1
            var vx = (velocitiesXY[ix] + forceX[i] * dt) * damping
            var vy = (velocitiesXY[iy] + forceY[i] * dt) * damping
            if (!vx.isFinite()) vx = 0f
            if (!vy.isFinite()) vy = 0f
            val speedSq = vx * vx + vy * vy
            if (speedSq > maxSpeedSq) {
                val scale = maxSpeed / sqrt(speedSq)
                vx *= scale
                vy *= scale
            }
            velocitiesXY[ix] = vx
            velocitiesXY[iy] = vy
            val nx = (positionsXY[ix] + vx * dt).coerceIn(-1.25f, 1.25f)
            val ny = (positionsXY[iy] + vy * dt).coerceIn(-1.25f, 1.25f)
            positionsXY[ix] = nx
            positionsXY[iy] = ny

            // Gentle spherical shell depth drift so parallax feels layered.
            val radial = sqrt(nx * nx + ny * ny).coerceIn(0f, 1.2f)
            val targetZ = (0.45f - radial * 0.55f) * (if ((i and 1) == 0) 1f else -1f)
            zDepth[i] = (zDepth[i] + (targetZ - zDepth[i]) * 0.015f).coerceIn(-1f, 1f)
        }
    }

    private fun ensureSimBuffers(nodeCount: Int) {
        val neededQt = maxOf(256, nodeCount * 8)
        if (qtCapacity < neededQt) {
            qtCapacity = neededQt
            qtMinX = FloatArray(neededQt)
            qtMaxX = FloatArray(neededQt)
            qtMinY = FloatArray(neededQt)
            qtMaxY = FloatArray(neededQt)
            qtMass = FloatArray(neededQt)
            qtCx = FloatArray(neededQt)
            qtCy = FloatArray(neededQt)
            qtBody = IntArray(neededQt)
            qtChildren = IntArray(neededQt * 4)
            qtStack = IntArray(neededQt)
        }
        if (forceX.size < nodeCount) {
            forceX = FloatArray(nodeCount)
            forceY = FloatArray(nodeCount)
        }
    }

    private fun allocQtNode(minX: Float, maxX: Float, minY: Float, maxY: Float): Int {
        val idx = qtNodeCount
        if (idx >= qtCapacity) return -1
        qtNodeCount = idx + 1
        qtMinX[idx] = minX
        qtMaxX[idx] = maxX
        qtMinY[idx] = minY
        qtMaxY[idx] = maxY
        qtMass[idx] = 0f
        qtCx[idx] = 0f
        qtCy[idx] = 0f
        qtBody[idx] = -1
        val base = idx * 4
        qtChildren[base] = -1
        qtChildren[base + 1] = -1
        qtChildren[base + 2] = -1
        qtChildren[base + 3] = -1
        return idx
    }

    private fun insertBodyIntoQuadtree(root: Int, bodyIdx: Int, bx: Float, by: Float) {
        var curr = root
        var depth = 0
        val maxDepth = 18
        while (curr >= 0 && depth < maxDepth) {
            val prevMass = qtMass[curr]
            val newMass = prevMass + 1f
            qtCx[curr] = (qtCx[curr] * prevMass + bx) / newMass
            qtCy[curr] = (qtCy[curr] * prevMass + by) / newMass
            qtMass[curr] = newMass

            val existing = qtBody[curr]
            if (existing == -1) {
                qtBody[curr] = bodyIdx
                return
            }

            // Subdivide if leaf holds another body.
            if (existing >= 0) {
                val oldBody = existing
                val trueOldX = if (prevMass > 0f) (qtCx[curr] * newMass - bx) / prevMass else bx
                val trueOldY = if (prevMass > 0f) (qtCy[curr] * newMass - by) / prevMass else by

                // Avoid infinite split on identical coordinates; keep oldBody attached with summed mass.
                if (abs(trueOldX - bx) < 1e-5f && abs(trueOldY - by) < 1e-5f) {
                    return
                }
                val oldChild = ensureChild(curr, trueOldX, trueOldY)
                if (oldChild < 0) {
                    // Pool exhausted: keep oldBody attached to current node rather than dropping it.
                    return
                }
                qtBody[curr] = -2 // mark internal
                val pm = qtMass[oldChild]
                val nm = pm + 1f
                qtCx[oldChild] = (qtCx[oldChild] * pm + trueOldX) / nm
                qtCy[oldChild] = (qtCy[oldChild] * pm + trueOldY) / nm
                qtMass[oldChild] = nm
                if (qtBody[oldChild] == -1) {
                    qtBody[oldChild] = oldBody
                }
            }

            curr = ensureChild(curr, bx, by)
            depth++
        }
    }

    private fun ensureChild(nodeIdx: Int, x: Float, y: Float): Int {
        val midX = (qtMinX[nodeIdx] + qtMaxX[nodeIdx]) * 0.5f
        val midY = (qtMinY[nodeIdx] + qtMaxY[nodeIdx]) * 0.5f
        val isEast = x >= midX
        val isSouth = y >= midY
        val quad = (if (isEast) 1 else 0) + (if (isSouth) 2 else 0)
        val slot = nodeIdx * 4 + quad
        val existing = qtChildren[slot]
        if (existing >= 0) return existing

        val cMinX = if (isEast) midX else qtMinX[nodeIdx]
        val cMaxX = if (isEast) qtMaxX[nodeIdx] else midX
        val cMinY = if (isSouth) midY else qtMinY[nodeIdx]
        val cMaxY = if (isSouth) qtMaxY[nodeIdx] else midY
        val child = allocQtNode(cMinX, cMaxX, cMinY, cMaxY)
        if (child >= 0) {
            qtChildren[slot] = child
        }
        return child
    }

    private data class SeedNode(val id: String, val label: String, val kind: String, val content: String, val importance: Float)
    private data class SeedEdge(val from: String, val to: String, val relation: String, val weight: Float)

    companion object {
        const val KIND_CONCEPT = "CONCEPT"
        const val KIND_PERSON = "PERSON"
        const val KIND_APP = "APP"
        const val KIND_SKILL = "SKILL"
        const val KIND_PREFERENCE = "PREFERENCE"
        const val KIND_FACT = "FACT"

        val VALID_KINDS = setOf(
            KIND_CONCEPT, KIND_PERSON, KIND_APP, KIND_SKILL, KIND_PREFERENCE, KIND_FACT
        )

        private val SEED_NODES = listOf(
            SeedNode("core_operator", "Operator", KIND_PERSON, "Primary device owner on Pixel 11. Values local-first privacy, terse tactical UI, and explicit approval before side effects.", 1.0f),
            SeedNode("core_pixel11", "Pixel 11", KIND_FACT, "Target hardware: locked bootloader, non-root, 120Hz LTPO OLED, 16KB page size kernel, Android 17 (API 37).", 0.98f),
            SeedNode("core_aicore", "AI Core // Nano 4", KIND_CONCEPT, "On-device Gemini Nano 4 NPU engine via ML Kit GenAI Prompt & Schema 1.0.0. ~4K token budget; prefix-cache disciplined.", 0.97f),
            SeedNode("core_omalauncher", "Omalauncher", KIND_APP, "Home launcher (dev.omalauncher) with .owl widgets, omalauncher CLI, and AGENTS.md context.", 0.95f),
            SeedNode("core_arch_proot", "Arch Linux Proot", KIND_CONCEPT, "Local ARM Arch Linux sandbox sharing loopback 127.0.0.1:8766 with NEXUS. HMAC-SHA256 authenticated.", 0.94f),
            SeedNode("core_shizuku", "Shizuku ADB", KIND_APP, "Wireless ADB privileged shell bridge via bindUserService. Enables appops fixes and secure settings.", 0.88f),
            SeedNode("core_reverse_mcp", "Reverse Phone MCP", KIND_CONCEPT, "Embedded Ktor CIO HTTP MCP server on 127.0.0.1:8765 exposing phone tools with bearer token + Origin check.", 0.86f),
            SeedNode("core_vault", "Keystore Vault", KIND_CONCEPT, "Android Keystore AES-256-GCM + HmacSHA256 secret store anchoring audit log chain and Arch daemon signing.", 0.91f),
            SeedNode("core_firewall", "Taint Firewall", KIND_CONCEPT, "P0 #5 prompt-injection defense. Untrusted tool outputs wrap in <untrusted> and force ALWAYS_CONFIRM on mutations.", 0.92f),
            SeedNode("core_cloud_gate", "Cloud Escalation", KIND_CONCEPT, "Privacy-gated escalation to Gemini Helium/Neon/Carbon or OpenAI-compat providers with PiiRedactor scrubbing.", 0.84f),
            SeedNode("core_live_duplex", "Gemini Live Duplex", KIND_CONCEPT, "Full-duplex 16kHz PCM mic / 24kHz AudioTrack voice-to-voice with AEC and 1 FPS screen/camera vision.", 0.82f),
            SeedNode("core_health", "Health Connect", KIND_APP, "On-device sleep, steps, heart rate, and recovery store accessed via background-safe read permissions.", 0.78f),
            SeedNode("core_appfunctions", "AppFunctions L2", KIND_CONCEPT, "Android 17 native cross-app MCP discovery layer; execute gated by privileged permission.", 0.76f),
            SeedNode("core_skill_triage", "pixel-ops-triage", KIND_SKILL, "Built-in skill for thermal, battery, NPU, network, and Shizuku diagnostics.", 0.80f),
            SeedNode("core_skill_arch", "omalauncher-arch-bridge", KIND_SKILL, "Built-in skill for signed Arch proot orchestration and git/package triage.", 0.80f),
            SeedNode("core_skill_screen", "screen-navigator", KIND_SKILL, "Built-in skill for indexed Accessibility UI automation with self-click prohibition.", 0.79f),
            SeedNode("core_skill_health", "health-daily-brief", KIND_SKILL, "Built-in skill synthesizing 24h sleep, steps, and heart rate metrics.", 0.74f),
            SeedNode("core_pref_privacy", "Local-First Lock", KIND_PREFERENCE, "Default routing prefers LOCAL_FIRST_SMART_ESCALATE; flip-switch engages hard LOCAL_LOCK offline mode.", 0.90f)
        )

        private val SEED_EDGES = listOf(
            SeedEdge("core_operator", "core_pixel11", "OPERATES", 0.95f),
            SeedEdge("core_operator", "core_pref_privacy", "MANDATES", 0.92f),
            SeedEdge("core_pixel11", "core_aicore", "POWERS", 0.96f),
            SeedEdge("core_pixel11", "core_omalauncher", "RUNS", 0.90f),
            SeedEdge("core_pixel11", "core_shizuku", "BRIDGES", 0.82f),
            SeedEdge("core_pixel11", "core_health", "MEASURES", 0.75f),
            SeedEdge("core_pixel11", "core_appfunctions", "EXPOSES", 0.72f),
            SeedEdge("core_omalauncher", "core_arch_proot", "HOSTS", 0.95f),
            SeedEdge("core_arch_proot", "core_reverse_mcp", "CONSUMES", 0.86f),
            SeedEdge("core_arch_proot", "core_vault", "VERIFIES_HMAC", 0.88f),
            SeedEdge("core_reverse_mcp", "core_aicore", "SERVES_NANO", 0.85f),
            SeedEdge("core_aicore", "core_pref_privacy", "ENFORCES", 0.90f),
            SeedEdge("core_aicore", "core_cloud_gate", "ESCALATES_TO", 0.80f),
            SeedEdge("core_cloud_gate", "core_firewall", "REDACTS_VIA", 0.88f),
            SeedEdge("core_cloud_gate", "core_live_duplex", "LINKS", 0.78f),
            SeedEdge("core_firewall", "core_vault", "ANCHORS_AUDIT", 0.91f),
            SeedEdge("core_firewall", "core_shizuku", "GATES", 0.89f),
            SeedEdge("core_firewall", "core_arch_proot", "GATES", 0.89f),
            SeedEdge("core_skill_triage", "core_pixel11", "DIAGNOSES", 0.84f),
            SeedEdge("core_skill_triage", "core_aicore", "PROBES", 0.80f),
            SeedEdge("core_skill_triage", "core_shizuku", "CHECKS", 0.76f),
            SeedEdge("core_skill_arch", "core_arch_proot", "AUTOMATES", 0.86f),
            SeedEdge("core_skill_screen", "core_firewall", "RESPECTS", 0.82f),
            SeedEdge("core_skill_screen", "core_pixel11", "NAVIGATES", 0.78f),
            SeedEdge("core_skill_health", "core_health", "READS", 0.85f),
            SeedEdge("core_skill_health", "core_operator", "BRIEFS", 0.74f)
        )
    }
}

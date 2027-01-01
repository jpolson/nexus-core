package dev.jpolson.nexuscore.ui.decks

import dev.jpolson.nexuscore.core.contract.ExecutionDagNode

/**
 * Pure-Kotlin Sugiyama-lite layered layout engine for Deck 02 Execution DAG.
 * Computes lane-grouped column X coordinates and topologically layered row Y positions
 * off the draw hot path.
 */
internal data class DagNodePlacement(
    val node: ExecutionDagNode,
    val laneIndex: Int,
    val layerIndex: Int,
    val centerX: Float,
    val centerY: Float,
    val width: Float,
    val height: Float
)

internal data class DagLayoutResult(
    val lanes: List<String>,
    val placements: List<DagNodePlacement>,
    val placementById: Map<String, DagNodePlacement>,
    val totalWidth: Float,
    val totalHeight: Float,
    val laneWidth: Float
)

internal object DagLayoutEngine {
    private const val LANE_WIDTH = 220f
    private const val NODE_WIDTH = 176f
    private const val NODE_HEIGHT = 70f
    private const val LAYER_SPACING = 112f
    private const val TOP_MARGIN = 68f
    private const val SIDE_MARGIN = 36f

    fun computeLayout(nodes: List<ExecutionDagNode>): DagLayoutResult {
        if (nodes.isEmpty()) {
            return DagLayoutResult(
                lanes = emptyList(),
                placements = emptyList(),
                placementById = emptyMap(),
                totalWidth = 0f,
                totalHeight = 0f,
                laneWidth = LANE_WIDTH
            )
        }

        // Preserve stable lane order with PRIMARY always first
        val laneSet = linkedSetOf<String>()
        if (nodes.any { it.lane == "PRIMARY" }) laneSet.add("PRIMARY")
        nodes.sortedBy { it.startedAtMs }.forEach { laneSet.add(it.lane) }
        val lanes = laneSet.toList()
        val laneIndexMap = lanes.withIndex().associate { (i, lane) -> lane to i }

        val nodeById = nodes.associateBy { it.nodeId }
        val layerCache = HashMap<String, Int>(nodes.size)
        val visiting = HashSet<String>()

        fun depthOf(node: ExecutionDagNode): Int {
            layerCache[node.nodeId]?.let { return it }
            if (!visiting.add(node.nodeId)) return 0
            val parentId = node.parentNodeId
            val depth = if (parentId != null && parentId != node.nodeId && nodeById.containsKey(parentId)) {
                depthOf(nodeById.getValue(parentId)) + 1
            } else {
                0
            }
            visiting.remove(node.nodeId)
            layerCache[node.nodeId] = depth
            return depth
        }

        val sorted = nodes.sortedWith(compareBy<ExecutionDagNode>({ depthOf(it) }, { it.startedAtMs }))
        // Resolve vertical collisions within the same lane
        val nextFreeLayerByLane = IntArray(lanes.size)
        val placements = ArrayList<DagNodePlacement>(sorted.size)
        val byId = HashMap<String, DagNodePlacement>(sorted.size)
        var maxLayer = 0

        for (node in sorted) {
            val laneIdx = laneIndexMap[node.lane] ?: 0
            val baseLayer = depthOf(node)
            val resolvedLayer = maxOf(baseLayer, nextFreeLayerByLane[laneIdx])
            nextFreeLayerByLane[laneIdx] = resolvedLayer + 1
            if (resolvedLayer > maxLayer) maxLayer = resolvedLayer

            val cx = SIDE_MARGIN + laneIdx * LANE_WIDTH + LANE_WIDTH * 0.5f
            val cy = TOP_MARGIN + resolvedLayer * LAYER_SPACING + NODE_HEIGHT * 0.5f
            val p = DagNodePlacement(
                node = node,
                laneIndex = laneIdx,
                layerIndex = resolvedLayer,
                centerX = cx,
                centerY = cy,
                width = NODE_WIDTH,
                height = NODE_HEIGHT
            )
            placements.add(p)
            byId[node.nodeId] = p
        }

        return DagLayoutResult(
            lanes = lanes,
            placements = placements,
            placementById = byId,
            totalWidth = SIDE_MARGIN * 2f + lanes.size * LANE_WIDTH,
            totalHeight = TOP_MARGIN + (maxLayer + 1) * LAYER_SPACING + 48f,
            laneWidth = LANE_WIDTH
        )
    }
}

package ru.souz.ui.graphlog

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import org.jetbrains.compose.resources.stringResource
import ru.souz.LocalWindowScope
import ru.souz.agent.session.GraphSession
import ru.souz.agent.session.GraphStepRecord
import ru.souz.ui.GraphColors
import ru.souz.ui.glassColors
import ru.souz.ui.LocalWindowsSurface
import ru.souz.ui.souzColors
import ru.souz.ui.common.RealLiquidGlassCard
import ru.souz.ui.common.DraggableWindowArea
import kotlin.math.roundToInt
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.JsonNode
import androidx.compose.material.icons.rounded.Check
import java.awt.Cursor
import souz.sharedui.generated.resources.Res
import souz.sharedui.generated.resources.graph_session_export
import souz.sharedui.generated.resources.graph_session_export_failed
import souz.sharedui.generated.resources.graph_session_export_notice
import souz.sharedui.generated.resources.graph_session_export_saved

private val jsonMapper = ObjectMapper()
private val horizontalResizePointerIcon = PointerIcon(Cursor.getPredefinedCursor(Cursor.E_RESIZE_CURSOR))

// Layout node for force-directed algorithm
data class LayoutNode(
    val id: String,
    var x: Float,      // 0..1 normalized
    var y: Float,      // 0..1 normalized  
    var layer: Int,
    var indexInLayer: Int
)

data class ResolvedPos(val x: Float, val y: Float, val layer: Int = 0)

data class DisplayNode(
    val id: String,
    val label: String,
    var resolvedPos: ResolvedPos,
    val steps: List<GraphStepRecord>,
    val visitCount: Int
)

data class GraphEdge(
    val fromId: String,
    val toId: String,
    val fromPos: ResolvedPos,
    val toPos: ResolvedPos,
    val stepIndex: Int,
    val isHighlighted: Boolean
)

data class GraphProcessResult(
    val nodes: Map<String, DisplayNode>,
    val edges: List<GraphEdge>
)

private data class ActiveToolsDiff(
    val before: List<String>,
    val after: List<String>,
    val added: List<String>,
    val removed: List<String>,
)

private fun extractActiveToolsDiff(data: String): ActiveToolsDiff? {
    return try {
        val root = jsonMapper.readTree(data)
        val beforeTools = parseActiveTools(root.get("in")?.get("activeTools")).orEmpty()
        val afterTools = parseActiveTools(root.get("out")?.get("activeTools")).orEmpty()

        if (beforeTools.isEmpty() && afterTools.isEmpty()) {
            return null
        }

        val beforeSet = beforeTools.toSet()
        val afterSet = afterTools.toSet()
        val added = afterTools.filterNot { it in beforeSet }
        val removed = beforeTools.filterNot { it in afterSet }

        if (added.isEmpty() && removed.isEmpty()) {
            null
        } else {
            ActiveToolsDiff(before = beforeTools, after = afterTools, added = added, removed = removed)
        }
    } catch (_: Exception) {
        null
    }
}

private fun parseActiveTools(node: JsonNode?): List<String>? {
    if (node == null || !node.isArray) return null
    return node.mapNotNull { tool ->
        tool.asText(null)?.trim()?.takeIf { it.isNotEmpty() }
    }
}

// ============= Force-Directed Layout Algorithm =============

/**
 * Calculate graph layout using force-directed algorithm with topological layering
 */
private fun calculateGraphLayout(
    nodeIds: List<String>,
    edges: List<Pair<String, String>>
): Map<String, LayoutNode> {
    if (nodeIds.isEmpty()) return emptyMap()
    
    // Build adjacency lists
    val successors = mutableMapOf<String, MutableList<String>>()
    val predecessors = mutableMapOf<String, MutableList<String>>()
    nodeIds.forEach { 
        successors[it] = mutableListOf()
        predecessors[it] = mutableListOf()
    }
    edges.forEach { (from, to) ->
        successors[from]?.add(to)
        predecessors[to]?.add(from)
    }
    
    // Step 1: Assign layers via BFS (topological layering)
    val layers = assignLayers(nodeIds, successors, predecessors)
    
    // Step 2: Create layout nodes with zigzag positioning (alternate left/right per layer)
    val layoutNodes = mutableMapOf<String, LayoutNode>()
    val layerGroups = nodeIds.groupBy { layers[it] ?: 0 }
    val maxLayer = layerGroups.keys.maxOrNull() ?: 0
    
    // Layout parameters
    val layerSpacing = if (maxLayer == 0) 0f else 0.75f / maxLayer
    val leftX = 0.25f    // Left side position
    val rightX = 0.75f   // Right side position
    val centerX = 0.50f  // Center position (for first/last nodes)
    
    layerGroups.forEach { (layer, nodesInLayer) ->
        val yPos = if (maxLayer == 0) 0.5f else 0.10f + (layer.toFloat() * layerSpacing)
        
        if (nodesInLayer.size == 1) {
            // Single node per layer: zigzag between left and right
            // First layer (entry) and last layer (exit) are centered
            val xPos = when {
                layer == 0 -> centerX           // Entry node centered
                layer == maxLayer -> centerX     // Exit node centered
                layer % 2 == 1 -> rightX         // Odd layers: right
                else -> leftX                    // Even layers: left
            }
            layoutNodes[nodesInLayer[0]] = LayoutNode(nodesInLayer[0], xPos, yPos, layer, 0)
        } else {
            // Multiple nodes in layer: spread horizontally with zigzag Y-offset
            val zigzagY = 0.03f
            nodesInLayer.forEachIndexed { index, nodeId ->
                val xPos = 0.15f + (index.toFloat() / (nodesInLayer.size - 1)) * 0.70f
                val yOffset = if (index % 2 == 0) 0f else zigzagY
                layoutNodes[nodeId] = LayoutNode(nodeId, xPos, yPos + yOffset, layer, index)
            }
        }
    }
    
    // Step 3: Barycenter ordering to minimize edge crossings
    repeat(3) {
        barycenterOrdering(layoutNodes, layerGroups.keys.sorted(), successors, predecessors)
    }
    
    // Step 4: Apply force simulation for fine-tuning
    applyForceSimulation(layoutNodes, edges, layerGroups)
    
    return layoutNodes
}

/**
 * Assign layers to nodes using BFS from entry nodes
 */
private fun assignLayers(
    nodeIds: List<String>,
    successors: Map<String, List<String>>,
    predecessors: Map<String, List<String>>
): Map<String, Int> {
    val layers = mutableMapOf<String, Int>()
    
    // Find entry nodes (nodes with no predecessors, or first node if all have predecessors)
    val entryNodes = nodeIds.filter { predecessors[it]?.isEmpty() == true }
        .ifEmpty { listOf(nodeIds.first()) }
    
    // BFS to assign layers
    val queue = ArrayDeque<String>()
    entryNodes.forEach { 
        layers[it] = 0
        queue.add(it)
    }
    
    while (queue.isNotEmpty()) {
        val current = queue.removeFirst()
        val currentLayer = layers[current] ?: 0
        
        successors[current]?.forEach { next ->
            val existingLayer = layers[next]
            if (existingLayer == null || existingLayer < currentLayer + 1) {
                layers[next] = currentLayer + 1
                if (existingLayer == null) {
                    queue.add(next)
                }
            }
        }
    }
    
    // Assign remaining nodes to layer 0 if not visited
    nodeIds.forEach { if (!layers.containsKey(it)) layers[it] = 0 }
    
    return layers
}

/**
 * Barycenter ordering - reorder nodes within layers to minimize edge crossings
 */
private fun barycenterOrdering(
    layoutNodes: MutableMap<String, LayoutNode>,
    sortedLayers: List<Int>,
    successors: Map<String, List<String>>,
    predecessors: Map<String, List<String>>
) {
    val zigzagOffset = 0.04f
    
    // Forward pass: order by barycenter of predecessors
    sortedLayers.forEach { layer ->
        orderLayerByBarycenter(layoutNodes, layer, predecessors, zigzagOffset)
    }
    
    // Backward pass: order by barycenter of successors
    sortedLayers.reversed().forEach { layer ->
        orderLayerByBarycenter(layoutNodes, layer, successors, zigzagOffset)
    }
}

private fun orderLayerByBarycenter(
    layoutNodes: MutableMap<String, LayoutNode>,
    layer: Int,
    adjacentNodes: Map<String, List<String>>,
    zigzagOffset: Float,
) {
    val nodesInLayer = layoutNodes.values.filter { it.layer == layer }
    if (nodesInLayer.size <= 1) return

    val barycenters = nodesInLayer.associateWith { node ->
        val adjacent = adjacentNodes[node.id].orEmpty()
        if (adjacent.isEmpty()) node.x
        else adjacent.mapNotNull { layoutNodes[it]?.x }.average().toFloat()
    }

    val sorted = nodesInLayer.sortedBy { barycenters[it] }
    val baseY = sorted.first().y - if (sorted.first().indexInLayer % 2 == 0) 0f else zigzagOffset
    sorted.forEachIndexed { index, node ->
        node.indexInLayer = index
        node.x = if (sorted.size == 1) 0.5f
        else 0.10f + (index.toFloat() / (sorted.size - 1)) * 0.80f
        // Maintain zigzag pattern
        node.y = baseY + if (index % 2 == 0) 0f else zigzagOffset
    }
}

/**
 * Apply force simulation for fine-tuning positions
 */
private fun applyForceSimulation(
    layoutNodes: MutableMap<String, LayoutNode>,
    edges: List<Pair<String, String>>,
    layerGroups: Map<Int, List<String>>
) {
    val iterations = 80
    val repulsionStrength = 0.05f
    val minDistance = 0.18f  // Minimum distance between nodes (increased)
    
    repeat(iterations) { iteration ->
        val damping = 1f - (iteration.toFloat() / iterations) * 0.5f
        
        // Apply repulsion forces (only within same layer to maintain layering)
        layerGroups.values.forEach { nodesInLayer ->
            if (nodesInLayer.size < 2) return@forEach
            
            for (i in nodesInLayer.indices) {
                for (j in i + 1 until nodesInLayer.size) {
                    val node1 = layoutNodes[nodesInLayer[i]] ?: continue
                    val node2 = layoutNodes[nodesInLayer[j]] ?: continue
                    
                    val dx = node2.x - node1.x
                    val distance = kotlin.math.abs(dx).coerceAtLeast(0.01f)
                    
                    if (distance < minDistance) {
                        val force = repulsionStrength * (minDistance - distance) / distance * damping
                        val moveAmount = force / 2
                        
                        node1.x = (node1.x - moveAmount * kotlin.math.sign(dx)).coerceIn(0.05f, 0.95f)
                        node2.x = (node2.x + moveAmount * kotlin.math.sign(dx)).coerceIn(0.05f, 0.95f)
                    }
                }
            }
        }
    }
}

fun processSessionData(session: GraphSession, collapsedSubgraphs: Set<String>): GraphProcessResult {
    val nodes = linkedMapOf<String, DisplayNode>()
    val edges = mutableListOf<GraphEdge>()

    fun formatLabel(rawName: String): String {
        var cleaner = rawName
            .replace("Agent::", "")
            .replace("Go to user::", "User ") 
            .replace("Node ", "")
        
        cleaner = cleaner.replace("->", " → ")
        cleaner = cleaner.substringBefore(";")
        cleaner = cleaner.replace(Regex("([a-z])([A-Z])"), "$1 $2")
        
        return cleaner.trim().replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
    }

    fun getGroupName(name: String): String? {
        if (name.contains("::")) {
            return name.substringBefore("::")
        }
        return null
    }

    fun resolveNodeName(originalName: String): String {
        val group = getGroupName(originalName)
        if (group != null && collapsedSubgraphs.contains(group)) {
            return group
        }
        return originalName
    }

    // Collect unique node IDs in order of appearance
    val nodeIds = mutableListOf<String>()
    session.steps.forEach { step ->
        val finalName = resolveNodeName(step.nodeName)
        if (!nodeIds.contains(finalName)) {
            nodeIds.add(finalName)
        }
    }
    
    // Collect edges for layout algorithm
    val layoutEdges = mutableListOf<Pair<String, String>>()
    if (session.steps.size > 1) {
        for (i in 0 until session.steps.size - 1) {
            val fromId = resolveNodeName(session.steps[i].nodeName)
            val toId = resolveNodeName(session.steps[i + 1].nodeName)
            if (fromId != toId && !layoutEdges.contains(fromId to toId)) {
                layoutEdges.add(fromId to toId)
            }
        }
    }
    
    // Calculate layout using force-directed algorithm
    val layout = calculateGraphLayout(nodeIds, layoutEdges)
    
    // Create DisplayNodes with calculated positions
    session.steps.forEach { step ->
        val rawName = step.nodeName
        val finalName = resolveNodeName(rawName)
        
        if (!nodes.containsKey(finalName)) {
            val isGroup = finalName != rawName
            val layoutNode = layout[finalName]
            
            nodes[finalName] = DisplayNode(
                id = finalName,
                label = if (isGroup) "[$finalName]" else formatLabel(finalName),
                resolvedPos = ResolvedPos(
                    x = layoutNode?.x ?: 0.5f,
                    y = layoutNode?.y ?: 0.5f,
                    layer = layoutNode?.layer ?: 0
                ),
                steps = mutableListOf(),
                visitCount = 0
            )
        }
    }

    // Populate steps for each node
    session.steps.forEach { step ->
        val finalName = resolveNodeName(step.nodeName)
        val node = nodes[finalName]!!

        val newSteps = node.steps.toMutableList()
        newSteps.add(step)
        
        nodes[finalName] = node.copy(
            steps = newSteps,
            visitCount = newSteps.size
        )
    }

    // Create edges with calculated positions
    if (session.steps.size > 1) {
        for (i in 0 until session.steps.size - 1) {
            val current = session.steps[i]
            val next = session.steps[i + 1]
            
            val fromId = resolveNodeName(current.nodeName)
            val toId = resolveNodeName(next.nodeName)
            
            if (fromId != toId) {
                val fromNode = nodes[fromId]!!
                val toNode = nodes[toId]!!
    
                edges.add(
                    GraphEdge(
                        fromId = fromNode.id,
                        toId = toNode.id,
                        fromPos = fromNode.resolvedPos,
                        toPos = toNode.resolvedPos,
                        stepIndex = i + 1,
                        isHighlighted = true
                    )
                )
            }
        }
    }

    return GraphProcessResult(nodes, edges)
}

// --- Main Screen ---

@Composable
fun GraphVisualizationScreen(
    session: GraphSession,
    onBack: () -> Unit,
) {
    val owner = LocalWindowScope.current?.window
    val exportViewModel = viewModel(key = "session-export-${session.id}") {
        val exporter = GraphSessionExporter { fileName -> chooseGraphSessionExportDestination(owner, fileName) }
        GraphSessionExportViewModel(exporter::export)
    }
    val exportState by exportViewModel.uiState.collectAsState()
    var collapsedSubgraphs by remember { mutableStateOf(setOf<String>()) }
    val graphData = remember(session, collapsedSubgraphs) { 
        processSessionData(session, collapsedSubgraphs) 
    }

    // Derive available groups from raw session steps (scanning for "Group::Node" pattern)
    val allSessionGroups = remember(session.steps) {
        session.steps.mapNotNull { step ->
            if (step.nodeName.contains("::")) {
                step.nodeName.substringBefore("::")
            } else null
        }.distinct().sorted()
    }
    
    var selectedNodeId by remember { mutableStateOf<String?>(null) }
    var selectedStep by remember { mutableStateOf<GraphStepRecord?>(null) }
    var detailsPanelFraction by remember { mutableStateOf(0.38f) }
    val minDetailsPanelFraction = 0.24f
    val maxDetailsPanelFraction = 0.60f
    
    // Focus requester for keyboard handling
    val focusRequester = remember { FocusRequester() }

    // Auto-select first node
    LaunchedEffect(graphData) {
        // Only if nothing selected
        if (selectedNodeId == null && graphData.nodes.isNotEmpty()) {
            selectedNodeId = graphData.nodes.keys.firstOrNull()
        }
    }
    
    // Update selected step when node changes
    LaunchedEffect(selectedNodeId) {
        selectedNodeId?.let { id ->
            val node = graphData.nodes[id]
            if (node != null && node.steps.isNotEmpty()) {
                 if (selectedStep?.nodeName != id) {
                    selectedStep = node.steps.last()
                 }
            }
        }
    }
    
    // Request focus for keyboard events
    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
    }
    
    // Navigation helper
    val navigateStep = remember(session, graphData) {
        { delta: Int ->
            val currentIndex = session.steps.indexOf(selectedStep)
            if (currentIndex >= 0) {
                val newIndex = (currentIndex + delta).coerceIn(0, session.steps.size - 1)
                if (newIndex != currentIndex) {
                    val newStep = session.steps[newIndex]
                    selectedStep = newStep
                    // Also update selected node if step belongs to different node
                    val resolvedNodeName = graphData.nodes.keys.find { nodeId ->
                        graphData.nodes[nodeId]?.steps?.contains(newStep) == true
                    }
                    if (resolvedNodeName != null && resolvedNodeName != selectedNodeId) {
                        selectedNodeId = resolvedNodeName
                    }
                }
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .focusRequester(focusRequester)
            .focusable()
            .onKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown) {
                    when (event.key) {
                        Key.DirectionUp, Key.DirectionLeft -> {
                            navigateStep(-1)
                            true
                        }
                        Key.DirectionDown, Key.DirectionRight -> {
                            navigateStep(1)
                            true
                        }
                        else -> false
                    }
                } else false
            },
        contentAlignment = Alignment.Center
    ) {
        // Main Background
        RealLiquidGlassCard(
            modifier = Modifier.fillMaxSize(),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // Header - Draggable area for window
                DraggableWindowArea {
                    HeaderRow(
                        session = session,
                        onBack = onBack,
                        isExporting = exportState.isExporting,
                        onExport = { exportViewModel.export(session) },
                    )
                }
                Text(
                    text = when {
                        exportState.failed -> stringResource(Res.string.graph_session_export_failed)
                        exportState.savedPath != null -> stringResource(
                            Res.string.graph_session_export_saved, exportState.savedPath.toString()
                        )
                        else -> stringResource(Res.string.graph_session_export_notice)
                    },
                    modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (exportState.failed) MaterialTheme.colorScheme.error
                        else MaterialTheme.glassColors.textPrimary,
                )

                // Main Content Split
                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .padding(horizontal = 16.dp)
                ) {
                    val containerWidthPx = constraints.maxWidth.toFloat().coerceAtLeast(1f)

                    Row(
                        modifier = Modifier.fillMaxSize()
                    ) {
                        // LEFT: Graph Canvas
                        Box(
                            modifier = Modifier
                                .weight(1f - detailsPanelFraction)
                                .fillMaxHeight()
                        ) {
                            GraphCanvas(
                                data = graphData,
                                selectedNodeId = selectedNodeId,
                                onNodeClick = { selectedNodeId = it }
                            )
                        }

                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .width(12.dp)
                                .padding(horizontal = 2.dp, vertical = 12.dp)
                                .clip(RoundedCornerShape(999.dp))
                                .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
                                .border(
                                    1.dp,
                                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f),
                                    RoundedCornerShape(999.dp)
                                )
                                .pointerHoverIcon(horizontalResizePointerIcon)
                                .pointerInput(containerWidthPx) {
                                    detectDragGestures { change, dragAmount ->
                                        change.consume()
                                        val deltaFraction = dragAmount.x / containerWidthPx
                                        detailsPanelFraction =
                                            (detailsPanelFraction - deltaFraction).coerceIn(
                                                minDetailsPanelFraction,
                                                maxDetailsPanelFraction
                                            )
                                    }
                                }
                        )

                        // RIGHT: Details Panel (resizable)
                        Box(
                            modifier = Modifier
                                .weight(detailsPanelFraction)
                                .fillMaxHeight()
                        ) {
                            SideDetailsPanel(
                                selectedNode = selectedNodeId?.let { graphData.nodes[it] },
                                selectedStep = selectedStep,
                                onStepSelect = { step ->
                                    selectedStep = if (selectedStep == step) null else step
                                },
                                availableGroups = allSessionGroups,
                                collapsedSubgraphs = collapsedSubgraphs,
                                onToggleSubgraph = { group ->
                                    collapsedSubgraphs = if (collapsedSubgraphs.contains(group)) {
                                        collapsedSubgraphs - group
                                    } else {
                                        collapsedSubgraphs + group
                                    }
                                }
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                // BOTTOM: Timeline Strip
                TimelineStrip(
                    steps = session.steps,
                    selectedStep = selectedStep,
                    onStepClick = { step ->
                        selectedStep = step
                        // Find node in graphData that contains this step (resolves to group ID if collapsed)
                        val foundId = graphData.nodes.entries.find { (_, node) ->
                            node.steps.contains(step) 
                        }?.key ?: step.nodeName
                        selectedNodeId = foundId
                    }
                )
                
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }
}

// --- Components ---

@Composable
fun HeaderRow(
    session: GraphSession,
    onBack: () -> Unit,
    isExporting: Boolean,
    onExport: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = onBack) {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                contentDescription = "Back",
                tint = MaterialTheme.glassColors.textPrimary
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "Session Visualization",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.glassColors.textPrimary
            )
            Text(
                text = "${session.id.take(8)}... • ${session.steps.size} steps",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.glassColors.textPrimary.copy(alpha = 0.6f)
            )
        }
        OutlinedButton(onClick = onExport, enabled = !isExporting) {
            Text(stringResource(Res.string.graph_session_export))
        }
    }
}

@Composable
fun GraphCanvas(
    data: GraphProcessResult,
    selectedNodeId: String?,
    onNodeClick: (String) -> Unit
) {
    val density = LocalDensity.current
    val colors = MaterialTheme.souzColors.graph
    
    // State for node positions (delta from initial)
    // We use a key to reset if data changes completely, but persist for same session
    val nodeOffsets = remember(data) { mutableStateMapOf<String, Offset>() }
    
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.canvasBackground),
    ) {
        val width = constraints.maxWidth.toFloat()
        val height = constraints.maxHeight.toFloat()
        
        // Helper to get current pos
        fun getPos(nodeId: String, initial: ResolvedPos): Offset {
             val initialX = initial.x * width
             val initialY = initial.y * height
             val offset = nodeOffsets[nodeId] ?: Offset.Zero
             return Offset(initialX + offset.x, initialY + offset.y)
        }

        Canvas(modifier = Modifier.fillMaxSize()) {
            data.edges.forEach { edge ->
                val start = getPos(edge.fromId, edge.fromPos)
                val end = getPos(edge.toId, edge.toPos)

                drawCurvedEdge(
                    start = start,
                    end = end,
                    fromPos = edge.fromPos,
                    toPos = edge.toPos,
                    highlighted = edge.isHighlighted,
                    colors = colors,
                )
            }
        }

        data.nodes.values.forEach { node ->
             val isSelected = selectedNodeId == node.id

             val sizeDp = 90.dp
             val sizePx = with(density) { sizeDp.toPx() }

             val currentPos = getPos(node.id, node.resolvedPos)

             val xPx = (currentPos.x - sizePx / 2).roundToInt()
             val yPx = (currentPos.y - sizePx / 2).roundToInt()

            Box(
                modifier = Modifier
                    .offset { IntOffset(xPx, yPx) }
                    .size(sizeDp)
                    // Draggable logic
                    .pointerInput(Unit) {
                        detectDragGestures { change, dragAmount ->
                            change.consume()
                            val current = nodeOffsets[node.id] ?: Offset.Zero
                            nodeOffsets[node.id] = current + dragAmount
                        }
                    }
            ) {
                 CircularNodeItem(
                     label = node.label,
                     count = node.visitCount,
                     isSelected = isSelected,
                     onClick = { onNodeClick(node.id) }
                 )
            }
        }
    }
}

fun calculateControlPoint(start: Offset, end: Offset, fromPos: ResolvedPos, toPos: ResolvedPos): Offset {
    val midX = (start.x + end.x) / 2
    val midY = (start.y + end.y) / 2
    
    val dx = end.x - start.x
    val dy = end.y - start.y
    
    // If nodes are on the same layer (horizontal edge)
    if (fromPos.layer == toPos.layer) {
        // Curve upward for same-layer edges to avoid overlap with nodes
        val curvature = kotlin.math.abs(dx) * 0.3f
        return Offset(midX, minOf(start.y, end.y) - curvature.coerceIn(40f, 150f))
    }
    
    // If edge goes backward (from higher layer to lower layer)
    if (fromPos.layer > toPos.layer) {
        // Curve to the side to make backward edges visible
        val sideOffset = if (start.x < end.x) -100f else 100f
        return Offset(midX + sideOffset, midY)
    }
    
    // Normal forward edges (from lower layer to higher layer)
    // Use slight curve based on horizontal distance to avoid edge overlaps
    val horizontalOffset = dx * 0.2f
    return Offset(midX + horizontalOffset, midY)
}

fun DrawScope.drawCurvedEdge(
    start: Offset,
    end: Offset,
    fromPos: ResolvedPos,
    toPos: ResolvedPos,
    highlighted: Boolean,
    colors: GraphColors,
) {
    val path = Path()
    path.moveTo(start.x, start.y)
    
    val control = calculateControlPoint(start, end, fromPos, toPos)

    path.quadraticTo(control.x, control.y, end.x, end.y)

    val color = if (highlighted) colors.highlightedEdge else colors.edge
    val alpha = if (highlighted) 0.8f else 0.45f
    val strokeWidth = if (highlighted) 2.dp.toPx() else 1.dp.toPx()

    drawPath(
        path = path,
        color = color,
        alpha = alpha,
        style = Stroke(width = strokeWidth)
    )
}


@Composable
fun CircularNodeItem(
    label: String,
    count: Int,
    isSelected: Boolean,
    onClick: () -> Unit
) {
    val colors = MaterialTheme.souzColors.graph
    
    Box(
        modifier = Modifier
            .fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        if (count > 1) {
             Box(
                modifier = Modifier
                    .matchParentSize()
                    .offset(x = 3.dp, y = 3.dp)
                    .clip(CircleShape)
                    .background(colors.itemBackground)
                    .border(0.5.dp, colors.nodeBorder, CircleShape)
            )
        }

        Box(
            modifier = Modifier
                .matchParentSize()
                .clip(CircleShape)
                .clickable(onClick = onClick)
                .background(if (isSelected) colors.selectedNodeBackground else colors.nodeBackground)
                .border(
                    if (isSelected) 2.dp else 1.dp,
                    if (isSelected) colors.selectedNodeBorder else colors.nodeBorder,
                    CircleShape
                )
                .shadow(
                    if (isSelected) 12.dp else 0.dp,
                    CircleShape,
                    spotColor = colors.selectedNodeBorder,
                ),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = if (isSelected) colors.selectedNodeContent else colors.nodeContent,
                fontWeight = FontWeight.SemiBold,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                lineHeight = 12.sp,
                modifier = Modifier.padding(horizontal = 6.dp),
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                fontSize = 11.sp
            )
        }

        if (count > 0) {
             Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .clip(CircleShape)
                    .background(colors.badgeBackground)
                    .border(1.dp, colors.badgeBorder, CircleShape)
                    .padding(horizontal = 6.dp, vertical = 2.dp)
            ) {
                Text(
                    text = "$count",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.badgeContent,
                    fontWeight = FontWeight.Bold,
                    fontSize = 10.sp
                )
            }
        }
    }
}

@Composable
fun SideDetailsPanel(
    selectedNode: DisplayNode?,
    selectedStep: GraphStepRecord?,
    onStepSelect: (GraphStepRecord) -> Unit,
    availableGroups: List<String>,
    collapsedSubgraphs: Set<String>,
    onToggleSubgraph: (String) -> Unit
) {
    val scrollState = rememberScrollState()
    val colors = MaterialTheme.souzColors.graph

    Column(
        modifier = Modifier
            .fillMaxSize()
            .clip(RoundedCornerShape(16.dp))
            .background(colors.panelBackground)
            .border(1.dp, colors.panelBorder, RoundedCornerShape(16.dp))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null
            ) { /* Consume clicks to prevent window drag on tap */ }
            .padding(16.dp)
    ) {
        val groups = remember(availableGroups, collapsedSubgraphs) {
             (availableGroups + collapsedSubgraphs).distinct().sorted()
        }

        if (groups.isNotEmpty()) {
            Text(
                text = "SUBGRAPHS",
                style = MaterialTheme.typography.labelSmall,
                color = colors.secondaryText,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(8.dp))
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(groups) { group ->
                    val isCollapsed = collapsedSubgraphs.contains(group)
                    FilterChip(
                        selected = isCollapsed,
                        onClick = { onToggleSubgraph(group) },
                        label = { Text(group) },
                        leadingIcon = {
                             if (isCollapsed) Icon(Icons.Rounded.KeyboardArrowRight, null, Modifier.size(16.dp))
                             else Icon(Icons.Rounded.KeyboardArrowDown, null, Modifier.size(16.dp))
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            containerColor = colors.itemBackground,
                            labelColor = colors.primaryText,
                            selectedContainerColor = colors.selectedItemBackground,
                            selectedLabelColor = colors.selectedNodeContent,
                        )
                    )
                }
            }
            Spacer(modifier = Modifier.height(16.dp))
            HorizontalDivider(color = colors.divider)
            Spacer(modifier = Modifier.height(16.dp))
        }

        if (selectedNode == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = "Select a node",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.secondaryText,
                )
            }
        } else {
            Text(
                text = selectedNode.label,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = colors.primaryText,
            )
            Text(
                text = "${selectedNode.visitCount} executions",
                style = MaterialTheme.typography.bodySmall,
                color = colors.secondaryText,
            )
            
            Spacer(modifier = Modifier.height(16.dp))
            HorizontalDivider(color = colors.divider)
            Spacer(modifier = Modifier.height(16.dp))

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(scrollState),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                selectedNode.steps.forEach { step ->
                    ExpandableStepItem(
                        step = step,
                        isExpanded = step == selectedStep,
                        onToggle = { onStepSelect(step) }
                    )
                }
            }
        }
    }
}

@Composable
fun ExpandableStepItem(
    step: GraphStepRecord,
    isExpanded: Boolean,
    onToggle: () -> Unit
) {
    val colors = MaterialTheme.souzColors.graph
    val clipboardManager = LocalClipboardManager.current
    var isCopied by remember { mutableStateOf(false) }
    val activeToolsDiff = remember(step.data) { extractActiveToolsDiff(step.data) }

    LaunchedEffect(isCopied) {
        if (isCopied) {
            kotlinx.coroutines.delay(2000)
            isCopied = false
        }
    }

    val copyContent = remember(step, activeToolsDiff) {
        buildString {
            appendLine("=== Step #${step.stepIndex}: ${step.nodeName} ===")
            appendLine()
            appendLine("INPUT:")
            appendLine(step.inputSummary.trim().ifEmpty { "-" })
            step.outputSummary?.let {
                appendLine()
                appendLine("OUTPUT:")
                appendLine(it.trim())
            }
            step.addedHistory?.let {
                appendLine()
                appendLine("SAVED TO HISTORY:")
                appendLine(it.trim())
            }
            activeToolsDiff?.let {
                appendLine()
                appendLine("ACTIVE TOOLS CHANGED:")
                if (it.added.isNotEmpty()) {
                    appendLine("+ ${it.added.joinToString(", ")}")
                }
                if (it.removed.isNotEmpty()) {
                    appendLine("- ${it.removed.joinToString(", ")}")
                }
            }
        }
    }
    
    val expandedBackground = if (LocalWindowsSurface.current) colors.itemBackground else colors.selectedItemBackground
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(if (isExpanded) expandedBackground else Color.Transparent)
            .border(
                1.dp,
                if (isExpanded) colors.selectedNodeBorder.copy(alpha = 0.3f) else colors.panelBorder,
                RoundedCornerShape(8.dp),
            )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onToggle)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Execution #${step.stepIndex}",
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Bold,
                color = colors.primaryText,
                modifier = Modifier.weight(1f)
            )
            
            // Copy button
            IconButton(
                onClick = { 
                    clipboardManager.setText(AnnotatedString(copyContent))
                    isCopied = true
                },
                modifier = Modifier.size(24.dp)
            ) {
                Icon(
                    imageVector = if (isCopied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                    contentDescription = if (isCopied) "Copied" else "Copy content",
                    tint = if (isCopied) colors.positiveText else colors.secondaryText,
                    modifier = Modifier.size(14.dp)
                )
            }
            
            Icon(
                imageVector = if (isExpanded) Icons.Rounded.KeyboardArrowDown else Icons.Rounded.KeyboardArrowRight,
                contentDescription = null,
                tint = colors.secondaryText,
                modifier = Modifier.size(16.dp)
            )
        }

        if (isExpanded) {
            // Details
            SelectionContainer {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val isClassifyStep = step.nodeName.lowercase().contains("classify") || 
                                         step.nodeName.lowercase().contains("классифик")
                    if (isClassifyStep) {
                        val selectedCategories = remember(step.data) {
                            try {
                                val jsonNode = jsonMapper.readTree(step.data)
                                val categoriesNode = jsonNode.get("selectedCategories")
                                if (categoriesNode != null && categoriesNode.isArray) {
                                    categoriesNode.map { it.asText() }
                                } else null
                            } catch (e: Exception) {
                                null
                            }
                        }
                        
                        if (selectedCategories != null && selectedCategories.isNotEmpty()) {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text("CATEGORIES", style = TextStyle(fontSize = 9.sp, fontWeight = FontWeight.Bold, color = colors.secondaryText))
                                Text(
                                    text = selectedCategories.joinToString(", "),
                                    style = TextStyle(
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.sp,
                                        color = colors.outputText,
                                    )
                                )
                            }
                        }
                    }
                    
                    if (activeToolsDiff != null) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                "ACTIVE TOOLS CHANGED",
                                style = TextStyle(fontSize = 9.sp, fontWeight = FontWeight.Bold, color = colors.secondaryText),
                            )
                            if (activeToolsDiff.added.isNotEmpty()) {
                                Text(
                                    text = "+ ${activeToolsDiff.added.joinToString(", ")}",
                                    style = TextStyle(
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.sp,
                                        color = colors.positiveText,
                                    )
                                )
                            }
                            if (activeToolsDiff.removed.isNotEmpty()) {
                                Text(
                                    text = "- ${activeToolsDiff.removed.joinToString(", ")}",
                                    style = TextStyle(
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.sp,
                                        color = colors.negativeText,
                                    )
                                )
                            }
                        }
                    }

                    val outputSummary = step.outputSummary
                    val addedHistory = step.addedHistory

                    if (!isClassifyStep && !outputSummary.isNullOrEmpty() && step.inputSummary != outputSummary) {
                        Text("IO DIFF", style = TextStyle(fontSize = 9.sp, fontWeight = FontWeight.Bold, color = colors.secondaryText))
                        DiffContent(original = step.inputSummary, revised = outputSummary)
                    } else if (!isClassifyStep || outputSummary.isNullOrEmpty()) {
                        // Input
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                             Text("INPUT", style = TextStyle(fontSize = 9.sp, fontWeight = FontWeight.Bold, color = colors.secondaryText))
                             Text(
                                 text = step.inputSummary.trim().ifEmpty { "-" }, 
                                 style = TextStyle(
                                     fontFamily = FontFamily.Monospace, 
                                     fontSize = 11.sp, 
                                     color = colors.inputText,
                                 )
                             )
                        }

                        if (!outputSummary.isNullOrEmpty() && !isClassifyStep) {
                             Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                 Text("OUTPUT", style = TextStyle(fontSize = 9.sp, fontWeight = FontWeight.Bold, color = colors.secondaryText))
                                 Text(
                                     text = outputSummary.trim(), 
                                     style = TextStyle(
                                         fontFamily = FontFamily.Monospace, 
                                         fontSize = 11.sp, 
                                         color = colors.outputText,
                                     )
                                 )
                             }
                        }
                    }

                    if (!addedHistory.isNullOrEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("SAVED TO HISTORY", style = TextStyle(fontSize = 9.sp, fontWeight = FontWeight.Bold, color = colors.secondaryText))
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(colors.codeBackground, RoundedCornerShape(4.dp))
                                    .border(1.dp, colors.panelBorder, RoundedCornerShape(4.dp))
                                    .padding(8.dp)
                            ) {
                                Text(
                                    text = addedHistory,
                                    style = TextStyle(
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 10.sp,
                                        color = colors.historyText,
                                    )
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun DiffContent(original: String, revised: String) {
    val colors = MaterialTheme.souzColors.graph
    val diff = remember(original, revised) {
        val generator = com.github.difflib.text.DiffRowGenerator.create()
            .showInlineDiffs(true)
            .mergeOriginalRevised(true)
            .inlineDiffByWord(true)
            .ignoreWhiteSpaces(true)
            .oldTag { _ -> "" }
            .newTag { _ -> "" } 
            .build()
        generator.generateDiffRows(
            original.lines(),
            revised.lines()
        )
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.codeBackground, RoundedCornerShape(4.dp))
            .padding(8.dp)
    ) {
        diff.forEach { row ->
             val oldLine = row.oldLine
             val newLine = row.newLine
             
             if (oldLine == newLine) {
                 Text(
                     text = "  $oldLine",
                     style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = colors.secondaryText),
                 )
             } else {
                 if (oldLine.isNotBlank()) {
                     Text(
                        text = "- $oldLine",
                        style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = colors.negativeText),
                     )
                 }
                 if (newLine.isNotBlank()) {
                     Text(
                        text = "+ $newLine",
                        style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = colors.positiveText),
                     )
                 }
             }
        }
    }
}

@Composable
fun TimelineStrip(
    steps: List<GraphStepRecord>,
    selectedStep: GraphStepRecord?,
    onStepClick: (GraphStepRecord) -> Unit
) {
    val colors = MaterialTheme.souzColors.graph
    val currentIndex = steps.indexOf(selectedStep)
    val hasPrevious = currentIndex > 0
    val hasNext = currentIndex in 0 until steps.lastIndex
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(
            onClick = {
                if (hasPrevious) onStepClick(steps[currentIndex - 1])
            },
            enabled = hasPrevious,
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                contentDescription = "Previous Step",
                tint = if (hasPrevious) {
                    MaterialTheme.glassColors.textPrimary
                } else {
                    MaterialTheme.glassColors.textPrimary.copy(alpha = 0.3f)
                },
            )
        }

        Row(
            modifier = Modifier
                .weight(1f)
                .height(24.dp)
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            steps.forEach { step ->
                val isSelected = step == selectedStep
                Box(
                    modifier = Modifier
                        .width(16.dp)
                        .fillMaxHeight()
                        .padding(horizontal = 2.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(
                            if (isSelected) colors.highlightedEdge
                            else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.2f)
                        )
                        .clickable { onStepClick(step) }
                )
            }
        }

        IconButton(
            onClick = {
                if (hasNext) onStepClick(steps[currentIndex + 1])
            },
            enabled = hasNext,
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.ArrowForward, // Need ArrowForward
                contentDescription = "Next Step",
                tint = if (hasNext) {
                    MaterialTheme.glassColors.textPrimary
                } else {
                    MaterialTheme.glassColors.textPrimary.copy(alpha = 0.3f)
                },
            )
        }
    }
}

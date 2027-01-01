package com.fastdrop.transfer.ui

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.saveable.rememberSaveable
import kotlinx.coroutines.launch
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.WifiTethering
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import kotlinx.coroutines.flow.map

internal enum class WindowMode { PHONE, MEDIUM, EXPANDED }

internal fun windowMode(widthDp: Float) = when {
    widthDp < 600f -> WindowMode.PHONE
    widthDp < 840f -> WindowMode.MEDIUM
    else -> WindowMode.EXPANDED
}

private val LocalMode = staticCompositionLocalOf { WindowMode.PHONE }
private val LocalQrLimit = compositionLocalOf { 246.dp }

@Composable
internal fun qrSide(default: Dp): Dp = minOf(if (expandedWindow) 246.dp else default, LocalQrLimit.current)

internal val LocalFold = compositionLocalOf<FoldingFeature?> { null }
internal val expandedWindow: Boolean
    @Composable get() = LocalMode.current == WindowMode.EXPANDED

@Composable
internal fun separatingFold(): FoldingFeature? {
    val activity = LocalActivity.current ?: return null
    val features = remember(activity) {
        WindowInfoTracker.getOrCreate(activity).windowLayoutInfo(activity).map { info ->
            info.displayFeatures.filterIsInstance<FoldingFeature>().firstOrNull { it.isSeparating || it.occlusionType == FoldingFeature.OcclusionType.FULL }
        }
    }
    return features.collectAsStateWithLifecycle(initialValue = null).value
}

private val labels = listOf("发送", "接收", "无网直连", "网页互传")
private val icons = listOf(Icons.AutoMirrored.Filled.Send, Icons.Default.Download,
    Icons.Default.WifiTethering, Icons.Default.Computer)

@Composable
private fun DestinationIcon(index: Int, queued: Int, active: Int, labelled: Boolean) {
    val count = when (index) { 0 -> queued; 1 -> active; else -> 0 }
    BadgedBox(badge = {
        if (count > 0) Badge { Text(if (count > 99) "99+" else count.toString()) }
    }) {
        Icon(icons[index], contentDescription = if (labelled) null else labels[index])
    }
}

@Composable
internal fun TransferShell(
    tab: Int, queued: Int, active: Int, select: (Int) -> Unit,
    topBar: @Composable () -> Unit, content: @Composable ColumnScope.() -> Unit
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val mode = windowMode(maxWidth.value)
        val rail = mode != WindowMode.PHONE
        val short = maxHeight < 400.dp
        CompositionLocalProvider(
            LocalMode provides mode,
            LocalQrLimit provides (maxHeight * 0.42f).coerceIn(160.dp, 246.dp),
        ) {
            Scaffold(topBar = topBar, bottomBar = {
                if (!rail) NavigationBar(containerColor = MaterialTheme.colorScheme.surface, tonalElevation = 0.dp) {
                    labels.forEachIndexed { i, name ->
                        NavigationBarItem(tab == i, { select(i) },
                            icon = { DestinationIcon(i, queued, active, true) },
                            label = { Text(name, maxLines = 1) })
                    }
                }
            }) { padding ->
                Row(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding()) {
                    if (rail) {
                        Surface(Modifier.fillMaxHeight()) {
                            NavigationRail(
                                modifier = Modifier.verticalScroll(rememberScrollState()),
                                windowInsets = WindowInsets(0, 0, 0, 0)
                            ) {
                                labels.forEachIndexed { i, name ->
                                    NavigationRailItem(tab == i, { select(i) },
                                        icon = { DestinationIcon(i, queued, active, !short) },
                                        label = if (short) null else ({ Text(name, maxLines = 1) }))
                                }
                            }
                        }
                        VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                    Column(Modifier.weight(1f).fillMaxHeight(), content = content)
                }
            }
        }
    }
}

// Keep the lists independent on wide displays. Narrow windows retain one continuous scroll.
@Composable
internal fun TransferPanes(
    firstFraction: Float = .48f,
    primaryCount: (Boolean) -> Int = { 1 },
    locate: (String, Boolean) -> Int? = { _, _ -> null },
    primary: LazyListScope.(Boolean) -> Unit,
    secondary: LazyListScope.() -> Unit
) {
    val fold = LocalFold.current
    val expanded = expandedWindow
    val density = LocalDensity.current
    val first = rememberLazyListState()
    val second = rememberLazyListState()
    val single = rememberLazyListState()
    val scroll = rememberSaveable(saver = PaneScroll.saver) { PaneScroll() }
    val gap = Arrangement.spacedBy(12.dp)
    var origin by remember(fold) { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
    val position = if (fold == null) Modifier else Modifier.onGloballyPositioned {
        origin = it.positionInWindow()
    }
    BoxWithConstraints(position.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val padding = if (maxWidth < 380.dp) 10.dp else 16.dp
        val bounds = fold?.bounds
        val vertical = fold?.orientation == FoldingFeature.Orientation.VERTICAL
        val before = with(density) {
            if (bounds == null) 0.dp
            else (if (vertical) bounds.left - origin.x else bounds.top - origin.y).toDp()
        }
        val hinge = with(density) {
            (if (bounds == null) 0 else if (vertical) bounds.width() else bounds.height()).toDp()
        }
        val extent = if (vertical) maxWidth else maxHeight
        val layout = paneLayout(expanded, maxWidth.value, extent.value, before.value, hinge.value,
            vertical, fold != null)
        val acrossFold = layout == PaneLayout.ACROSS
        val split = acrossFold || layout == PaneLayout.DOUBLE
        val topBottom = acrossFold && !vertical
        val expandedQueue = split && (!topBottom || before >= 360.dp)
        val count = primaryCount(expandedQueue)
        LaunchedEffect(split, expandedQueue) {
            scroll.restore(split, expandedQueue, count, locate, single, first, second)
            if (split) {
                launch { scroll.observe(first, 0) }
                launch { scroll.observe(second, 1) }
            } else scroll.observe(single, -1)
        }
        if (topBottom) {
            Column(Modifier.fillMaxSize()) {
                LazyColumn(Modifier.height(before).fillMaxWidth(), first, PaddingValues(padding),
                    verticalArrangement = gap) { primary(expandedQueue) }
                Spacer(Modifier.height(hinge))
                LazyColumn(Modifier.weight(1f).fillMaxWidth(), second, PaddingValues(padding),
                    verticalArrangement = gap, content = secondary)
            }
        } else if (split) {
            val width = if (acrossFold) maxWidth else minOf(maxWidth, 1320.dp)
            val left = if (acrossFold) before else (width * firstFraction).coerceIn(332.dp, 560.dp)
            Row(Modifier.width(width).fillMaxHeight()) {
                LazyColumn(Modifier.width(left).fillMaxHeight(), first,
                    PaddingValues(start = padding, end = 10.dp, top = padding, bottom = padding),
                    verticalArrangement = gap) { primary(expandedQueue) }
                if (acrossFold) Spacer(Modifier.width(hinge))
                LazyColumn(Modifier.weight(1f).fillMaxHeight(), second,
                    PaddingValues(start = 10.dp, end = padding, top = padding, bottom = padding),
                    verticalArrangement = gap, content = secondary)
            }
        } else {
            // If the hinge would cut through one of the columns, put the entire
            // single list on the larger side, never across an occluding strip.
            val limit = when (layout) {
                PaneLayout.BEFORE -> before
                PaneLayout.AFTER -> extent - before - hinge
                else -> extent
            }.coerceIn(0.dp, extent)
            val side = if (vertical) Modifier.width(limit).fillMaxHeight()
                else Modifier.height(limit).fillMaxWidth()
            val alignment = if (layout == PaneLayout.AFTER) Alignment.BottomEnd else Alignment.TopStart
            Box(side.align(alignment), contentAlignment = Alignment.TopCenter) {
                LazyColumn(Modifier.widthIn(max = 680.dp).fillMaxSize(), single,
                    PaddingValues(padding), verticalArrangement = gap) {
                    primary(false)
                    secondary()
                }
            }
        }
    }
}

internal enum class PaneLayout { SINGLE, DOUBLE, ACROSS, BEFORE, AFTER }

internal fun paneLayout(expanded: Boolean, width: Float, extent: Float, before: Float,
                        hinge: Float, vertical: Boolean, hasFold: Boolean): PaneLayout {
    val after = extent - before - hinge
    if (hasFold && before < extent && after < extent) {
        val minimum = if (vertical) 290f else 144f
        if (minOf(before, after) >= minimum) return PaneLayout.ACROSS
        return if (before >= after) PaneLayout.BEFORE else PaneLayout.AFTER
    }
    return if (expanded && width >= 680f) PaneLayout.DOUBLE else PaneLayout.SINGLE
}

/** Save one visible anchor per pane, never snapshots of the lists or file contents. */
private class PaneScroll {
    private var split: Boolean? = null
    private var expanded = false
    private var last = 0
    private val keys = arrayOf("", "")
    private val indices = intArrayOf(0, 0)
    private val offsets = intArrayOf(0, 0)

    suspend fun observe(state: LazyListState, pane: Int) {
        snapshotFlow {
            val index = state.firstVisibleItemIndex
            val key = state.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }?.key as? String
            Triple(index, key, state.firstVisibleItemScrollOffset)
        }.collect { (index, key, offset) ->
            if (state.layoutInfo.totalItemsCount == 0) return@collect
            val side = if (pane >= 0) pane else if (key?.startsWith("right:") == true) 1 else 0
            if (pane < 0 || state.isScrollInProgress || (keys[last].isEmpty() && index > 0)) last = side
            keys[side] = key.orEmpty()
            indices[side] = index
            offsets[side] = offset
        }
    }

    suspend fun restore(dual: Boolean, expand: Boolean, count: Int,
                        find: (String, Boolean) -> Int?, one: LazyListState,
                        left: LazyListState, right: LazyListState) {
        if (split != null && (dual != split || expand != expanded)) {
            val side = last
            val key = keys[side]
            val relative = find(key, expand) ?: if (side == 0) {
                indices[side].coerceAtMost((count - 1).coerceAtLeast(0))
            } else 0
            val target = if (!dual) one else if (side == 0) left else right
            val index = relative + if (!dual && side == 1) count else 0
            target.scrollToItem(index, if (key.startsWith("file:") && !expand && count == 2) 0 else offsets[side])
        }
        split = dual
        expanded = expand
    }

    companion object {
        val saver = androidx.compose.runtime.saveable.listSaver<PaneScroll, Any>(
            save = { listOf(it.split?.toString().orEmpty(), it.expanded, it.last,
                it.keys[0], it.keys[1], it.indices[0], it.indices[1], it.offsets[0], it.offsets[1]) },
            restore = { data -> PaneScroll().apply {
                split = (data[0] as String).toBooleanStrictOrNull()
                expanded = data[1] as Boolean
                last = data[2] as Int
                repeat(2) { i ->
                    keys[i] = data[3+i] as String
                    indices[i] = data[5+i] as Int
                    offsets[i] = data[7+i] as Int
                }
            } }
        )
    }
}

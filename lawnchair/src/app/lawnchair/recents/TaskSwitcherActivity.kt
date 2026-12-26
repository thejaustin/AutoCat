package app.lawnchair.recents

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.HapticFeedbackConstants
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyHorizontalGrid
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.lawnchair.backend.TaskEvent
import app.lawnchair.preferences.PreferenceManager
import app.lawnchair.ui.preferences.PreferenceActivity
import app.lawnchair.ui.theme.AutoCatTheme
import com.android.launcher3.R
import com.google.accompanist.drawablepainter.rememberDrawablePainter
import kotlin.math.abs
import kotlin.math.sign
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// Movement and fades use the theme's MotionScheme (MaterialTheme.motionScheme); the dismiss
// spring is AOSP's expressive_dismiss_task_trans_y_* from quickstep/res/values/config.xml
private val DismissSpring = spring<Float>(dampingRatio = 0.65f, stiffness = 850f)
private const val TAG = "TaskSwitcher"

private enum class WindowMode { Split, Popup }
private const val FLING_DISMISS_VELOCITY = 700f

private data class SwitcherVisualStyle(
    val themePreset: String,
    val cardSize: String,
    val isSlim: Boolean,
    val isHyperOs: Boolean,
    val isOxygen: Boolean,
    val isOneUi: Boolean,
    val restingCorner: Dp,
    val pressedCorner: Dp,
    val widthScale: Float,
    val startAlignedHeader: Boolean,
    val cardSpacing: Dp,
    val useSamsungCloseAllLabel: Boolean,
)

private data class SlimRowMetrics(
    val minHeight: Dp,
    val verticalPadding: Dp,
    val horizontalPadding: Dp,
    val iconSize: Dp,
    val actionButtonSize: Dp,
)

private fun resolveVisualStyle(
    themePreset: String,
    cardSize: String,
    isGrid: Boolean,
    headerStylePref: String,
): SwitcherVisualStyle {
    val widthScale = when (cardSize) {
        "compact" -> 0.84f
        "large" -> 1.12f
        else -> 1.0f
    }
    val isSlim = themePreset == "slim"
    val isHyperOs = themePreset == "hyperos"
    val isOxygen = themePreset == "oxygen"
    val isOneUi = themePreset == "oneui"
    val (restingCorner, pressedCorner) = if (isGrid && !isHyperOs && !isSlim) {
        when (themePreset) {
            "oneui" -> 14.dp to 18.dp
            "oxygen" -> 16.dp to 22.dp
            else -> 12.dp to 18.dp
        }
    } else {
        when (themePreset) {
            "oneui" -> 18.dp to 24.dp
            "oxygen" -> 22.dp to 28.dp
            "hyperos" -> 16.dp to 22.dp
            "slim" -> 16.dp to 20.dp
            else -> 28.dp to 40.dp
        }
    }
    val startAlignedHeader = when {
        isOneUi -> false
        isOxygen || isHyperOs -> true
        isGrid -> true
        else -> headerStylePref == "oneui"
    }
    val cardSpacing = when (themePreset) {
        "oxygen" -> 12.dp

        "hyperos" -> when (cardSize) {
            "compact" -> 8.dp
            "large" -> 14.dp
            else -> 12.dp
        }

        "slim" -> when (cardSize) {
            "compact" -> 6.dp
            "large" -> 10.dp
            else -> 8.dp
        }

        else -> 10.dp
    }
    return SwitcherVisualStyle(
        themePreset = themePreset,
        cardSize = cardSize,
        isSlim = isSlim,
        isHyperOs = isHyperOs,
        isOxygen = isOxygen,
        isOneUi = isOneUi,
        restingCorner = restingCorner,
        pressedCorner = pressedCorner,
        widthScale = widthScale,
        startAlignedHeader = startAlignedHeader,
        cardSpacing = cardSpacing,
        useSamsungCloseAllLabel = isOneUi,
    )
}

private fun formatRecentCountLabel(
    filteredCount: Int,
    totalCount: Int,
    isFiltering: Boolean,
): String = when {
    isFiltering -> "$filteredCount of $totalCount ${if (totalCount == 1) "app" else "apps"}"
    filteredCount == 1 -> "1 recent app"
    else -> "$filteredCount recent apps"
}

private data class TaskPowerActions(
    val capabilities: SwitcherCapabilities,
    val alwaysOnTopTaskIds: Set<Int>,
    val onToggleLock: (RecentTask) -> Unit,
    val onForceStop: (RecentTask) -> Unit,
    val onClearCache: (RecentTask) -> Unit,
    val onForceResizable: (RecentTask) -> Unit,
    val onToggleAlwaysOnTop: (RecentTask) -> Unit,
    val onOpenAsBubble: (RecentTask) -> Unit,
    val onCleanBackgroundRam: () -> Unit,
)

/**
 * AutoCat's own recents screen. It works without root by reading and controlling tasks
 * through Shizuku, so it can't replace the system's swipe-up recents, but it can be opened
 * from launcher gestures or any app that can launch an activity.
 */
class TaskSwitcherActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // The screen runs its own entry spring, so the default window slide would fight it
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        }
        val blurRadius = blurRadiusFor(PreferenceManager.getInstance(this).switcherBlur.get())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && blurRadius > 0) {
            window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
            window.attributes = window.attributes.apply { blurBehindRadius = blurRadius }
        }
        val repository = TaskSwitcherRepository(this)
        setContent {
            AutoCatTheme(darkTheme = true) {
                Box(modifier = Modifier.fillMaxSize()) {
                    // Samsung's compositor reports no window blur, so blur the app underneath ourselves
                    if (blurRadius > 0 && !(Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && windowManager.isCrossWindowBlurEnabled)) {
                        BlurredBackdrop(repository = repository, radius = blurRadius.dp / 4)
                    }
                    TaskSwitcherScreen(
                        repository = repository,
                        onDismiss = ::finish,
                    )
                }
            }
        }
    }

    companion object {
        private fun blurRadiusFor(setting: String) = when (setting) {
            "none" -> 0
            "soft" -> 48
            else -> 140
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun TaskSwitcherScreen(
    repository: TaskSwitcherRepository,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val rootView = LocalView.current
    val context = LocalContext.current
    // Mini mode only applies to the grid, where it moves the cards down to the thumb
    val switcherPrefs = remember { PreferenceManager.getInstance(rootView.context) }
    val gridLayout = remember { switcherPrefs.switcherLayout.get() == "grid" }
    val themePreset = remember { switcherPrefs.switcherThemePreset.get() }
    val cardSize = remember { switcherPrefs.switcherCardSize.get() }
    val headerStylePref = remember { switcherPrefs.switcherHeaderStyle.get() }
    val showSearch = remember { switcherPrefs.switcherShowSearch.get() }
    val showOverflowPref = remember { switcherPrefs.switcherOverflowMenu.get() }
    val visualStyle = remember(themePreset, cardSize, gridLayout, headerStylePref) {
        resolveVisualStyle(themePreset, cardSize, gridLayout, headerStylePref)
    }
    val effectiveGridLayout = gridLayout && !visualStyle.isSlim && !visualStyle.isHyperOs
    val isFullScreenLayout = effectiveGridLayout ||
        visualStyle.isSlim ||
        visualStyle.isHyperOs ||
        visualStyle.isOxygen ||
        visualStyle.isOneUi
    // A blurred backdrop needs less dimming to keep the cards readable
    val scrimAlpha = remember { if (switcherPrefs.switcherBlur.get() == "none") 0.55f else 0.32f }
    var availability by remember { mutableStateOf(repository.availability()) }
    var loading by remember { mutableStateOf(true) }
    val tasks = remember { mutableStateListOf<RecentTask>() }
    var lockedPackages by remember { mutableStateOf(repository.getLockedPackages()) }
    var capabilities by remember { mutableStateOf(SwitcherCapabilities()) }
    var alwaysOnTopTaskIds by remember { mutableStateOf(emptySet<Int>()) }
    var searchExpanded by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    val visibleTasks by remember {
        derivedStateOf {
            val query = searchQuery.trim()
            if (query.isEmpty()) {
                tasks.toList()
            } else {
                tasks.filter { task ->
                    task.label.contains(query, ignoreCase = true) ||
                        task.component.packageName.contains(query, ignoreCase = true)
                }
            }
        }
    }
    // Cards swiped or cleared here, so a reload can't bring one back while it is being removed
    val dismissedTaskIds = remember { mutableSetOf<Int>() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val entry = remember { Animatable(0f) }
    val entrySpec = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
    LaunchedEffect(Unit) { entry.animateTo(1f, entrySpec) }

    // Re-checked on resume, so granting Shizuku access in its dialog takes effect right away
    LifecycleResumeEffect(Unit) {
        availability = repository.availability()
        lockedPackages = repository.getLockedPackages()
        onPauseOrDispose { }
    }
    LaunchedEffect(availability) {
        if (availability != TaskSwitcherRepository.Availability.Ready) {
            capabilities = SwitcherCapabilities()
            loading = false
            return@LaunchedEffect
        }
        loading = true
        tasks.clear()
        launch {
            capabilities = repository.resolveCapabilities()
        }
        // The Shizuku service can still be binding on the first open; retry before showing an empty list
        var loaded = repository.loadTasks()
        repeat(LOAD_RETRIES) {
            if (loaded != null) return@repeat
            delay(LOAD_RETRY_DELAY_MS)
            loaded = repository.loadTasks()
        }
        tasks.addAll(loaded.orEmpty())
        loading = false

        // Live updates, on ShizukuPlus servers that report task changes; otherwise this does nothing
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            var reload: Job? = null
            repository.taskEvents().collect { event ->
                when (event) {
                    is TaskEvent.SnapshotChanged -> {
                        val index = tasks.indexOfFirst { it.taskId == event.taskId }
                        if (index >= 0) {
                            tasks[index] = tasks[index].copy(snapshotVersion = tasks[index].snapshotVersion + 1)
                        }
                    }

                    // Changes come in bursts, so reload once they settle
                    TaskEvent.ListChanged -> {
                        reload?.cancel()
                        reload = launch {
                            delay(EVENT_SETTLE_MS)
                            val latest = repository.loadTasks() ?: return@launch
                            val shown = tasks.associateBy { it.taskId }
                            val merged = latest.filterNot { it.taskId in dismissedTaskIds }.map { task ->
                                shown[task.taskId]?.takeIf {
                                    it.component == task.component && it.windowingMode == task.windowingMode
                                } ?: task
                            }
                            if (merged != tasks.toList()) {
                                Snapshot.withMutableSnapshot {
                                    tasks.clear()
                                    tasks.addAll(merged)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    val clearAll: () -> Unit = {
        val toRemove = tasks.filterNot { it.component.packageName in lockedPackages }
        val hasLockedRemaining = toRemove.size < tasks.size
        if (toRemove.isEmpty() && hasLockedRemaining) {
            Toast.makeText(context, "All apps are locked", Toast.LENGTH_SHORT).show()
        } else {
            val removeSet = toRemove.toSet()
            tasks.removeAll(removeSet)
            dismissedTaskIds.addAll(toRemove.map { it.taskId })
            scope.launch {
                toRemove.forEach { repository.remove(it.taskId) }
                if (hasLockedRemaining) {
                    Toast.makeText(context, "Cleared unlocked apps", Toast.LENGTH_SHORT).show()
                } else {
                    onDismiss()
                }
            }
        }
    }
    val powerActions = TaskPowerActions(
        capabilities = capabilities,
        alwaysOnTopTaskIds = alwaysOnTopTaskIds,
        onToggleLock = { task ->
            val nowLocked = repository.toggleLock(task.component.packageName)
            lockedPackages = repository.getLockedPackages()
            Toast.makeText(
                context,
                if (nowLocked) "Locked ${task.label}" else "Unlocked ${task.label}",
                Toast.LENGTH_SHORT,
            ).show()
        },
        onForceStop = { task ->
            scope.launch {
                val ok = repository.forceStop(task.component.packageName)
                if (ok) {
                    tasks.removeAll { it.taskId == task.taskId }
                    // Android keeps a stopped app's task, so a reload mustn't show it again
                    dismissedTaskIds.add(task.taskId)
                    Toast.makeText(context, "Force stopped ${task.label}", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(context, "Couldn't force stop ${task.label}", Toast.LENGTH_SHORT).show()
                }
            }
        },
        onClearCache = { task ->
            scope.launch {
                val ok = repository.clearCache(task.component.packageName)
                Toast.makeText(
                    context,
                    if (ok) "Cleared cache for ${task.label}" else "Couldn't clear cache",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        },
        onForceResizable = { task ->
            scope.launch {
                val ok = repository.forceResizable(task.component.packageName)
                Toast.makeText(
                    context,
                    if (ok) "Forced ${task.label} resizable" else "Couldn't force resizable",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        },
        onToggleAlwaysOnTop = { task ->
            scope.launch {
                val nextEnabled = task.taskId !in alwaysOnTopTaskIds
                val ok = repository.setAlwaysOnTop(task.taskId, nextEnabled)
                if (ok) {
                    alwaysOnTopTaskIds = if (nextEnabled) {
                        alwaysOnTopTaskIds + task.taskId
                    } else {
                        alwaysOnTopTaskIds - task.taskId
                    }
                    Toast.makeText(
                        context,
                        if (nextEnabled) "Always on top enabled" else "Always on top disabled",
                        Toast.LENGTH_SHORT,
                    ).show()
                } else {
                    Toast.makeText(context, "Couldn't update always on top", Toast.LENGTH_SHORT).show()
                }
            }
        },
        onOpenAsBubble = { task ->
            scope.launch {
                val ok = repository.openAsBubble(task.taskId)
                if (ok) {
                    Toast.makeText(context, "Opened ${task.label} as bubble", Toast.LENGTH_SHORT).show()
                    onDismiss()
                } else {
                    Toast.makeText(context, "Couldn't open as bubble", Toast.LENGTH_SHORT).show()
                }
            }
        },
        onCleanBackgroundRam = {
            scope.launch {
                val ok = repository.cleanBackgroundRam()
                Toast.makeText(
                    context,
                    if (ok) "Cleaned background RAM" else "Couldn't clean background RAM",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        },
    )
    val isFiltering = searchQuery.isNotBlank()
    val countLabel = formatRecentCountLabel(
        filteredCount = visibleTasks.size,
        totalCount = tasks.size,
        isFiltering = isFiltering,
    )
    val clearAllLabel = stringResource(
        if (visualStyle.useSamsungCloseAllLabel) R.string.switcher_close_all else R.string.recents_clear_all,
    )
    val showTopOverflow = !effectiveGridLayout &&
        (showOverflowPref || capabilities.cleanBackgroundRam == PowerActionMode.DirectPlus)
    val showTopBar = availability == TaskSwitcherRepository.Availability.Ready &&
        !loading &&
        tasks.isNotEmpty() &&
        (showSearch || showTopOverflow)
    val topBarInset = when {
        !showTopBar -> 12.dp
        searchExpanded -> 84.dp
        else -> 64.dp
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = scrimAlpha * entry.value.coerceIn(0f, 1f)))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss,
            )
            .safeDrawingPadding(),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier.then(if (isFullScreenLayout) Modifier.fillMaxSize() else Modifier).graphicsLayer {
                val t = entry.value
                scaleX = 0.92f + 0.08f * t
                scaleY = 0.92f + 0.08f * t
                alpha = t.coerceIn(0f, 1f)
            },
            contentAlignment = Alignment.Center,
        ) {
            when {
                availability == TaskSwitcherRepository.Availability.ShizukuNotRunning -> SetupMessage(
                    text = "Recent apps need Shizuku. Start Shizuku, then open this again.",
                )

                availability == TaskSwitcherRepository.Availability.BackendDisabled -> SetupMessage(
                    text = stringResource(R.string.recents_backend_disabled),
                )

                availability == TaskSwitcherRepository.Availability.PermissionNeeded -> SetupMessage(
                    text = "Allow AutoCat to use Shizuku to show your recent apps.",
                    actionLabel = "Allow",
                    onAction = repository::requestPermission,
                )

                loading -> CircularProgressIndicator()

                tasks.isEmpty() -> Text(
                    text = stringResource(R.string.recents_empty_message),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )

                else -> {
                    val listState = rememberLazyListState()
                    val focused by remember(listState) {
                        derivedStateOf { listState.focusedIndex() }
                    }
                    // Light tick as each card passes the centre, like AOSP's recents scroll
                    val view = LocalView.current
                    LaunchedEffect(listState) {
                        var last = -1
                        snapshotFlow { focused }.collect {
                            if (last != -1 && it != last) {
                                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            }
                            last = it
                        }
                    }
                    val closeAllPill = remember { switcherPrefs.switcherCloseAllPill.get() }
                    val showActiveAppsPill = remember { switcherPrefs.switcherActiveAppsPill.get() }
                    val open: (RecentTask, IntRect) -> Unit = { task, bounds ->
                        scope.launch {
                            if (repository.open(task.taskId, rootView, bounds)) onDismiss()
                        }
                    }
                    val remove: (RecentTask) -> Unit = { task ->
                        // By id: a new snapshot replaces the object the card was built with
                        tasks.removeAll { it.taskId == task.taskId }
                        dismissedTaskIds.add(task.taskId)
                        scope.launch { repository.remove(task.taskId) }
                    }
                    val windowMode: (RecentTask, WindowMode) -> Unit = { task, mode ->
                        scope.launch {
                            val started = when (mode) {
                                WindowMode.Split -> repository.openSplit(task.taskId)
                                WindowMode.Popup -> repository.openPopup(task.taskId)
                            }
                            if (started) onDismiss()
                        }
                    }
                    Column(
                        modifier = if (isFullScreenLayout) Modifier.fillMaxSize() else Modifier,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        when {
                            visualStyle.isSlim -> {
                                SlimTaskList(
                                    tasks = visibleTasks,
                                    countLabel = countLabel,
                                    repository = repository,
                                    visualStyle = visualStyle,
                                    lockedPackages = lockedPackages,
                                    powerActions = powerActions,
                                    onOpen = open,
                                    onRemove = remove,
                                    onWindowMode = windowMode,
                                    onClearAll = clearAll,
                                    topInset = topBarInset,
                                )
                            }

                            visualStyle.isHyperOs -> {
                                HyperOsTaskGrid(
                                    tasks = visibleTasks,
                                    countLabel = countLabel,
                                    showCountPill = showActiveAppsPill || isFiltering,
                                    repository = repository,
                                    visualStyle = visualStyle,
                                    lockedPackages = lockedPackages,
                                    powerActions = powerActions,
                                    onOpen = open,
                                    onRemove = remove,
                                    onWindowMode = windowMode,
                                    onClearAll = clearAll,
                                    topInset = topBarInset,
                                )
                            }

                            effectiveGridLayout -> {
                                TaskGrid(
                                    tasks = visibleTasks,
                                    countLabel = countLabel,
                                    clearAllLabel = clearAllLabel,
                                    repository = repository,
                                    visualStyle = visualStyle,
                                    lockedPackages = lockedPackages,
                                    powerActions = powerActions,
                                    onOpen = open,
                                    onRemove = remove,
                                    onWindowMode = windowMode,
                                    rows = switcherPrefs.switcherGridRows.get().toIntOrNull()?.coerceIn(2, 3) ?: 2,
                                    mini = switcherPrefs.switcherMiniMode.get(),
                                    showPill = showActiveAppsPill || isFiltering,
                                    showClearAll = remember { switcherPrefs.switcherGridCloseAll.get() },
                                    swapPills = remember { switcherPrefs.switcherSwapPills.get() },
                                    showOverflow = showOverflowPref || capabilities.cleanBackgroundRam == PowerActionMode.DirectPlus,
                                    onClearAll = clearAll,
                                )
                            }

                            visualStyle.isOxygen -> {
                                Column(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .padding(top = topBarInset, bottom = 16.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                ) {
                                    if (isFiltering) {
                                        RecentCountPill(
                                            label = countLabel,
                                            modifier = Modifier.padding(bottom = 8.dp),
                                        )
                                    }
                                    if (visibleTasks.isEmpty()) {
                                        Box(
                                            modifier = Modifier
                                                .weight(1f)
                                                .fillMaxWidth(),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                text = "No matching apps",
                                                style = MaterialTheme.typography.titleMedium,
                                                color = MaterialTheme.colorScheme.onSurface,
                                            )
                                        }
                                    } else {
                                        Box(
                                            modifier = Modifier
                                                .weight(1f)
                                                .fillMaxWidth(),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            TaskRow(
                                                tasks = visibleTasks,
                                                repository = repository,
                                                listState = listState,
                                                visualStyle = visualStyle,
                                                lockedPackages = lockedPackages,
                                                powerActions = powerActions,
                                                onOpen = open,
                                                onRemove = remove,
                                                onWindowMode = windowMode,
                                                onClearAll = clearAll,
                                                showClearAll = false,
                                            )
                                        }
                                        Spacer(modifier = Modifier.height(10.dp))
                                        OxygenIconScrubber(
                                            tasks = visibleTasks,
                                            focusedIndex = focused,
                                            lockedPackages = lockedPackages,
                                            cardSize = visualStyle.cardSize,
                                            onSelectIndex = { index ->
                                                if (index in visibleTasks.indices) {
                                                    scope.launch { listState.animateScrollToItem(index) }
                                                }
                                            },
                                        )
                                    }
                                    Spacer(modifier = Modifier.height(12.dp))
                                    FilledTonalButton(
                                        onClick = clearAll,
                                        shapes = ButtonDefaults.shapes(
                                            shape = CircleShape,
                                            pressedShape = RoundedCornerShape(14.dp),
                                        ),
                                        colors = ButtonDefaults.filledTonalButtonColors(
                                            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.88f),
                                            contentColor = MaterialTheme.colorScheme.onSurface,
                                        ),
                                        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
                                        modifier = Modifier.height(38.dp),
                                    ) {
                                        Text(
                                            text = clearAllLabel,
                                            style = MaterialTheme.typography.labelLarge,
                                        )
                                    }
                                }
                            }

                            visualStyle.isOneUi -> {
                                Column(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .padding(top = topBarInset, bottom = 20.dp),
                                    verticalArrangement = Arrangement.Bottom,
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                ) {
                                    if (isFiltering) {
                                        RecentCountPill(
                                            label = countLabel,
                                            modifier = Modifier.padding(bottom = 10.dp),
                                        )
                                    }
                                    if (visibleTasks.isEmpty()) {
                                        Box(
                                            modifier = Modifier
                                                .weight(1f)
                                                .fillMaxWidth(),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                text = "No matching apps",
                                                style = MaterialTheme.typography.titleMedium,
                                                color = MaterialTheme.colorScheme.onSurface,
                                            )
                                        }
                                    } else {
                                        TaskRow(
                                            tasks = visibleTasks,
                                            repository = repository,
                                            listState = listState,
                                            visualStyle = visualStyle,
                                            lockedPackages = lockedPackages,
                                            powerActions = powerActions,
                                            onOpen = open,
                                            onRemove = remove,
                                            onWindowMode = windowMode,
                                            onClearAll = clearAll,
                                            showClearAll = false,
                                        )
                                        Spacer(modifier = Modifier.height(18.dp))
                                        ActionRow(
                                            repository = repository,
                                            focusedTask = visibleTasks.getOrNull(focused),
                                            lockedPackages = lockedPackages,
                                            onToggleLock = powerActions.onToggleLock,
                                            onDone = onDismiss,
                                        )
                                    }
                                    Spacer(modifier = Modifier.height(14.dp))
                                    FilledTonalButton(
                                        onClick = clearAll,
                                        shapes = ButtonDefaults.shapes(
                                            shape = CircleShape,
                                            pressedShape = RoundedCornerShape(14.dp),
                                        ),
                                        colors = ButtonDefaults.filledTonalButtonColors(
                                            containerColor = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.92f),
                                            contentColor = MaterialTheme.colorScheme.onSurface,
                                        ),
                                        contentPadding = PaddingValues(horizontal = 24.dp, vertical = 10.dp),
                                        modifier = Modifier.width(184.dp).height(42.dp),
                                    ) {
                                        Text(
                                            text = clearAllLabel,
                                            style = MaterialTheme.typography.labelLarge,
                                        )
                                    }
                                }
                            }

                            else -> {
                                if (isFiltering) {
                                    Spacer(modifier = Modifier.height(if (searchExpanded) 52.dp else 0.dp))
                                    RecentCountPill(
                                        label = countLabel,
                                        modifier = Modifier.padding(bottom = 12.dp),
                                    )
                                }
                                if (visibleTasks.isEmpty()) {
                                    Text(
                                        text = "No matching apps",
                                        style = MaterialTheme.typography.titleMedium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                } else {
                                    TaskRow(
                                        tasks = visibleTasks,
                                        repository = repository,
                                        listState = listState,
                                        visualStyle = visualStyle,
                                        lockedPackages = lockedPackages,
                                        powerActions = powerActions,
                                        onOpen = open,
                                        onRemove = remove,
                                        onWindowMode = windowMode,
                                        onClearAll = clearAll,
                                        showClearAll = !closeAllPill,
                                    )
                                    Spacer(modifier = Modifier.height(24.dp))
                                    ActionRow(
                                        repository = repository,
                                        focusedTask = visibleTasks.getOrNull(focused),
                                        lockedPackages = lockedPackages,
                                        onToggleLock = powerActions.onToggleLock,
                                        onDone = onDismiss,
                                    )
                                }
                            }
                        }
                        if (!isFullScreenLayout && closeAllPill) {
                            Spacer(modifier = Modifier.height(16.dp))
                            FilledTonalButton(
                                onClick = clearAll,
                                shapes = ButtonDefaults.shapes(
                                    shape = CircleShape,
                                    pressedShape = RoundedCornerShape(12.dp),
                                ),
                                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                                modifier = Modifier.width(180.dp).height(40.dp),
                            ) {
                                Text(text = clearAllLabel, style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    }
                }
            }
        }
        if (showTopBar) {
            SwitcherTopBar(
                showSearch = showSearch,
                searchExpanded = searchExpanded,
                searchQuery = searchQuery,
                onSearchExpandedChange = { expanded ->
                    searchExpanded = expanded
                    if (!expanded) searchQuery = ""
                },
                onSearchQueryChange = { searchQuery = it },
                showOverflow = showTopOverflow,
                clearAllLabel = clearAllLabel,
                capabilities = capabilities,
                onClearAll = clearAll,
                onCleanBackgroundRam = powerActions.onCleanBackgroundRam,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .graphicsLayer { alpha = entry.value.coerceIn(0f, 1f) },
            )
        }
    }
}

/** The newest task's snapshot, blurred, behind the cards: a stand-in for window blur where the device has none. */
@Composable
private fun BlurredBackdrop(repository: TaskSwitcherRepository, radius: Dp) {
    val image by produceState(initialValue = null as ImageBitmap?) {
        // Skip our own task: we're already the foreground activity, so it would otherwise be
        // "newest" and the backdrop would just be a blank frame of ourselves.
        val task = repository.loadTasks()?.firstOrNull { it.component.className != TaskSwitcherActivity::class.java.name }
        value = task?.let { repository.loadThumbnail(it.taskId) }
    }
    // An opaque scrim underneath so the app behind never shows through sharp, whether the
    // snapshot hasn't loaded yet or there wasn't one to use.
    Box(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.6f)))
    Crossfade(targetState = image, animationSpec = tween(250), label = "backdrop") { bitmap ->
        if (bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().blur(radius, BlurredEdgeTreatment.Unbounded),
            )
        }
    }
}

/** Index of the item nearest the viewport centre: the task the actions apply to. */
private fun LazyListState.focusedIndex(): Int {
    val info = layoutInfo
    val center = (info.viewportStartOffset + info.viewportEndOffset) / 2
    return info.visibleItemsInfo
        .minByOrNull { abs(it.offset + it.size / 2 - center) }
        ?.index ?: 0
}

/** 1 when the keyed item sits at the viewport centre, falling to 0 one card-width away. Read in draw phase only. */
private fun LazyListState.proximityToCenter(key: Any): Float {
    val info = layoutInfo
    val item = info.visibleItemsInfo.firstOrNull { it.key == key } ?: return 0f
    val center = (info.viewportStartOffset + info.viewportEndOffset) / 2
    val distance = abs(item.offset + item.size / 2 - center)
    return (1f - distance / item.size.toFloat()).coerceIn(0f, 1f)
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SwitcherTopBar(
    showSearch: Boolean,
    searchExpanded: Boolean,
    searchQuery: String,
    onSearchExpandedChange: (Boolean) -> Unit,
    onSearchQueryChange: (String) -> Unit,
    showOverflow: Boolean,
    clearAllLabel: String,
    capabilities: SwitcherCapabilities,
    onClearAll: () -> Unit,
    onCleanBackgroundRam: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showSearch) {
            if (searchExpanded) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = onSearchQueryChange,
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    shape = RoundedCornerShape(24.dp),
                    placeholder = { Text(text = "Filter apps...") },
                    leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                    trailingIcon = {
                        IconButton(onClick = { onSearchExpandedChange(false) }) {
                            Icon(Icons.Rounded.Close, contentDescription = "Close search")
                        }
                    },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.94f),
                        unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.88f),
                        focusedTextColor = MaterialTheme.colorScheme.onSurface,
                        unfocusedTextColor = MaterialTheme.colorScheme.onSurface,
                    ),
                )
            } else {
                FilledTonalIconButton(
                    onClick = { onSearchExpandedChange(true) },
                    shapes = IconButtonDefaults.shapes(),
                    modifier = Modifier.size(40.dp),
                ) {
                    Icon(Icons.Rounded.Search, contentDescription = "Search recent apps")
                }
            }
        }
        if (showOverflow) {
            if (showSearch) {
                Spacer(modifier = Modifier.width(8.dp))
            }
            var overflowOpen by remember { mutableStateOf(false) }
            Box {
                FilledTonalIconButton(
                    onClick = { overflowOpen = true },
                    shapes = IconButtonDefaults.shapes(),
                    modifier = Modifier.size(40.dp),
                ) {
                    Icon(Icons.Rounded.MoreVert, contentDescription = null)
                }
                DropdownMenu(expanded = overflowOpen, onDismissRequest = { overflowOpen = false }) {
                    if (capabilities.cleanBackgroundRam == PowerActionMode.DirectPlus) {
                        DropdownMenuItem(
                            text = { Text("Clean Background RAM") },
                            onClick = {
                                overflowOpen = false
                                onCleanBackgroundRam()
                            },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text(clearAllLabel) },
                        onClick = {
                            overflowOpen = false
                            onClearAll()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.switcher_settings)) },
                        onClick = {
                            overflowOpen = false
                            runCatching {
                                context.startActivity(
                                    Intent(context, PreferenceActivity::class.java)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                )
                            }
                        },
                    )
                }
            }
        }
    }
}

// Indices match recentActionOrder; Clear all is handled separately
private enum class SwitcherAction { Screenshot, Share, Lens, Locked, ClearAll }

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ActionRow(
    repository: TaskSwitcherRepository,
    focusedTask: RecentTask?,
    lockedPackages: Set<String>,
    onToggleLock: (RecentTask) -> Unit,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // Same prefs as the launcher's own overview actions, so one settings page drives both
    val prefs = remember { PreferenceManager.getInstance(context) }
    val actions = remember {
        val enabled = buildSet {
            if (prefs.recentsActionScreenshot.get()) add(SwitcherAction.Screenshot)
            if (prefs.recentsActionShare.get()) add(SwitcherAction.Share)
            if (prefs.recentsActionLens.get() && repository.isLensAvailable()) add(SwitcherAction.Lens)
            if (prefs.recentsActionLocked.get()) add(SwitcherAction.Locked)
        }
        val order = prefs.recentActionOrder.get().split(",").mapNotNull { it.toIntOrNull() }
        order.mapNotNull { SwitcherAction.entries.getOrNull(it) }.filter { it in enabled }
    }
    val task = focusedTask
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        actions.forEach { action ->
            if (action == SwitcherAction.Locked) {
                val isLocked = task != null && task.component.packageName in lockedPackages
                FilledTonalButton(
                    onClick = { task?.let(onToggleLock) },
                    shapes = ButtonDefaults.shapes(),
                    enabled = task != null,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                ) {
                    Icon(
                        imageVector = if (isLocked) Icons.Rounded.LockOpen else Icons.Rounded.Lock,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = if (isLocked) "Unlock" else "Lock",
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                    )
                }
            } else {
                val label = stringResource(
                    when (action) {
                        SwitcherAction.Screenshot -> R.string.action_screenshot
                        SwitcherAction.Share -> R.string.action_share
                        SwitcherAction.Lens -> R.string.action_lens
                        else -> R.string.recents_clear_all
                    },
                )
                val failed = stringResource(R.string.task_switcher_action_failed)
                val icon = when (action) {
                    SwitcherAction.Screenshot -> R.drawable.ic_screenshot
                    SwitcherAction.Share -> R.drawable.ic_share
                    SwitcherAction.Lens -> R.drawable.ic_lens
                    else -> R.drawable.ic_clear_all_recents
                }
                FilledTonalButton(
                    onClick = {
                        val id = task?.taskId ?: return@FilledTonalButton
                        scope.launch {
                            val ok = when (action) {
                                SwitcherAction.Screenshot -> repository.saveScreenshot(id)
                                SwitcherAction.Share -> repository.shareSnapshot(id, lens = false)
                                else -> repository.shareSnapshot(id, lens = true)
                            }
                            if (ok) onDone() else Toast.makeText(context, failed, Toast.LENGTH_SHORT).show()
                        }
                    },
                    // Shape morphs on press, like the grid cards
                    shapes = ButtonDefaults.shapes(),
                    enabled = task != null,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                ) {
                    Icon(painter = painterResource(icon), contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(text = label, style = MaterialTheme.typography.labelLarge, maxLines = 1)
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun TaskRow(
    tasks: List<RecentTask>,
    repository: TaskSwitcherRepository,
    listState: LazyListState,
    visualStyle: SwitcherVisualStyle,
    lockedPackages: Set<String>,
    powerActions: TaskPowerActions,
    onOpen: (RecentTask, IntRect) -> Unit,
    onRemove: (RecentTask) -> Unit,
    onWindowMode: (RecentTask, WindowMode) -> Unit,
    onClearAll: () -> Unit,
    showClearAll: Boolean,
    modifier: Modifier = Modifier,
) {
    val config = LocalConfiguration.current
    val screenWidth = config.screenWidthDp
    val screenHeight = config.screenHeightDp
    val baseFraction = when {
        visualStyle.isOxygen -> 0.64f
        visualStyle.isOneUi -> 0.60f
        else -> 0.62f
    }
    val reservedHeightDp = when {
        visualStyle.isOxygen -> 265f
        visualStyle.isOneUi -> 240f
        else -> 215f
    }
    val maxCardHeightDp = (screenHeight - reservedHeightDp).coerceAtLeast(220f)
    val maxCardWidthForHeight = maxCardHeightDp * THUMBNAIL_ASPECT
    val standardWidth = minOf(screenWidth * baseFraction, maxCardWidthForHeight * 0.90f)
    val maxCardWidth = minOf(screenWidth * 0.82f, maxCardWidthForHeight).coerceAtLeast(100f)
    val minCardWidth = minOf(screenWidth * 0.42f, maxCardWidth)
    val cardWidth = (standardWidth * visualStyle.widthScale)
        .coerceIn(minCardWidth, maxCardWidth)
        .dp
    // Centres the first and last card, like the Pixel switcher
    val edge = ((screenWidth - cardWidth.value) / 2f).coerceAtLeast(16f).dp
    // Tasks are newest first; reversing puts the newest on the right with older ones to its left
    LazyRow(
        modifier = modifier.fillMaxWidth(),
        state = listState,
        reverseLayout = true,
        flingBehavior = rememberSnapFlingBehavior(listState),
        contentPadding = PaddingValues(horizontal = edge),
        horizontalArrangement = Arrangement.spacedBy(visualStyle.cardSpacing),
    ) {
        items(tasks, key = { it.taskId }) { task ->
            TaskCard(
                task = task,
                repository = repository,
                visualStyle = visualStyle,
                isLocked = task.component.packageName in lockedPackages,
                powerActions = powerActions,
                onOpen = { bounds -> onOpen(task, bounds) },
                onRemove = { onRemove(task) },
                onWindowMode = { mode -> onWindowMode(task, mode) },
                centerProximity = { listState.proximityToCenter(task.taskId) },
                modifier = Modifier
                    .width(cardWidth)
                    .animateItem(
                        fadeInSpec = null,
                        placementSpec = MaterialTheme.motionScheme.defaultSpatialSpec(),
                        fadeOutSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
                    ),
            )
        }
        // Like Pixel, Clear all waits past the oldest task
        if (showClearAll) {
            item(key = "clear_all") {
                Box(
                    modifier = Modifier
                        .width(cardWidth)
                        .fillMaxHeight()
                        .animateItem(),
                    contentAlignment = Alignment.Center,
                ) {
                    FilledTonalButton(onClick = onClearAll) {
                        Text(text = stringResource(R.string.recents_clear_all))
                    }
                }
            }
        }
    }
}

@Composable
private fun RecentCountPill(
    label: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = label,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSecondaryContainer,
        modifier = modifier
            .background(MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.94f), CircleShape)
            .padding(horizontal = 14.dp, vertical = 7.dp),
    )
}

/** OxygenOS / ColorOS bottom interactive app-icon scrubber synced with the carousel above. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun OxygenIconScrubber(
    tasks: List<RecentTask>,
    focusedIndex: Int,
    lockedPackages: Set<String>,
    cardSize: String,
    onSelectIndex: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val view = LocalView.current
    val scrubberState = rememberLazyListState()
    val clampedFocused = focusedIndex.coerceIn(0, (tasks.size - 1).coerceAtLeast(0))
    LaunchedEffect(clampedFocused, tasks.size) {
        if (tasks.isNotEmpty()) {
            scrubberState.animateScrollToItem(clampedFocused)
        }
    }
    val baseSlotSize = when (cardSize) {
        "compact" -> 38.dp
        "large" -> 46.dp
        else -> 42.dp
    }
    val activeSlotSize = baseSlotSize + 6.dp
    val iconSize = when (cardSize) {
        "compact" -> 24.dp
        "large" -> 30.dp
        else -> 26.dp
    }
    LazyRow(
        modifier = modifier
            .fillMaxWidth()
            .height(activeSlotSize + 8.dp),
        state = scrubberState,
        reverseLayout = true,
        contentPadding = PaddingValues(horizontal = 24.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        itemsIndexed(tasks, key = { _, task -> task.taskId }) { index, task ->
            val isActive = index == clampedFocused
            val isLocked = task.component.packageName in lockedPackages
            val slotSize by animateDpAsState(
                targetValue = if (isActive) activeSlotSize else baseSlotSize,
                animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
                label = "oxygen scrubber slot",
            )
            Box(
                modifier = Modifier
                    .size(slotSize)
                    .clip(CircleShape)
                    .background(
                        if (isActive) {
                            MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.96f)
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.72f)
                        },
                    )
                    .then(
                        if (isActive) {
                            Modifier.border(2.dp, MaterialTheme.colorScheme.primary, CircleShape)
                        } else {
                            Modifier
                        },
                    )
                    .clickable {
                        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        onSelectIndex(index)
                    },
                contentAlignment = Alignment.Center,
            ) {
                task.icon?.let { icon ->
                    Image(
                        painter = rememberDrawablePainter(icon),
                        contentDescription = task.label,
                        modifier = Modifier
                            .size(iconSize)
                            .graphicsLayer { alpha = if (isActive) 1f else 0.78f },
                    )
                }
                if (isLocked) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(2.dp)
                            .size(14.dp)
                            .background(MaterialTheme.colorScheme.primaryContainer, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Lock,
                            contentDescription = "Locked",
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(9.dp),
                        )
                    }
                }
            }
        }
    }
}

/** HyperOS / MIUI 2-column vertical recent-apps grid with centered circular Clear All FAB. */
@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun HyperOsTaskGrid(
    tasks: List<RecentTask>,
    countLabel: String,
    showCountPill: Boolean,
    repository: TaskSwitcherRepository,
    visualStyle: SwitcherVisualStyle,
    lockedPackages: Set<String>,
    powerActions: TaskPowerActions,
    onOpen: (RecentTask, IntRect) -> Unit,
    onRemove: (RecentTask) -> Unit,
    onWindowMode: (RecentTask, WindowMode) -> Unit,
    onClearAll: () -> Unit,
    topInset: Dp,
    modifier: Modifier = Modifier,
) {
    val gridSpacing = visualStyle.cardSpacing
    val horizontalPadding = when (visualStyle.cardSize) {
        "compact" -> 16.dp
        "large" -> 12.dp
        else -> 14.dp
    }
    val cardAspectRatio = when (visualStyle.cardSize) {
        "compact" -> 0.68f
        "large" -> 0.47f
        else -> 0.56f
    }
    Box(modifier = modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = topInset),
        ) {
            if (showCountPill) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = horizontalPadding, vertical = 4.dp),
                    horizontalArrangement = Arrangement.Start,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RecentCountPill(label = countLabel)
                }
            }
            if (tasks.isEmpty()) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "No matching apps",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(2),
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentPadding = PaddingValues(
                        start = horizontalPadding,
                        end = horizontalPadding,
                        top = 8.dp,
                        bottom = 96.dp,
                    ),
                    horizontalArrangement = Arrangement.spacedBy(gridSpacing),
                    verticalArrangement = Arrangement.spacedBy(gridSpacing),
                ) {
                    items(tasks, key = { it.taskId }) { task ->
                        HyperOsTaskCard(
                            task = task,
                            repository = repository,
                            visualStyle = visualStyle,
                            aspectRatio = cardAspectRatio,
                            isLocked = task.component.packageName in lockedPackages,
                            powerActions = powerActions,
                            onOpen = { bounds -> onOpen(task, bounds) },
                            onRemove = { onRemove(task) },
                            onWindowMode = { mode -> onWindowMode(task, mode) },
                            modifier = Modifier.animateItem(
                                fadeInSpec = null,
                                placementSpec = MaterialTheme.motionScheme.defaultSpatialSpec(),
                                fadeOutSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
                            ),
                        )
                    }
                }
            }
        }
        FloatingActionButton(
            onClick = onClearAll,
            shape = CircleShape,
            containerColor = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.94f),
            contentColor = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 20.dp)
                .size(56.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = stringResource(R.string.recents_clear_all),
                modifier = Modifier.size(26.dp),
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun HyperOsTaskCard(
    task: RecentTask,
    repository: TaskSwitcherRepository,
    visualStyle: SwitcherVisualStyle,
    aspectRatio: Float,
    isLocked: Boolean,
    powerActions: TaskPowerActions,
    onOpen: (IntRect) -> Unit,
    onRemove: () -> Unit,
    onWindowMode: (WindowMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    val view = LocalView.current
    val prefs = remember { PreferenceManager.getInstance(view.context) }
    val showLabel = remember { prefs.switcherShowLabel.get() }
    val longPress = remember { prefs.switcherLongPress.get() }
    val closeLabel = stringResource(R.string.accessibility_close)
    var bounds by remember { mutableStateOf(IntRect.Zero) }
    var menuOpen by remember { mutableStateOf(false) }
    val dismissThreshold = with(LocalDensity.current) { 104.dp.toPx() }
    val offsetX = remember { Animatable(0f) }
    val returnSpec = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
    var rawOffset by remember { mutableFloatStateOf(0f) }
    var dragging by remember { mutableStateOf(false) }
    var dismissing by remember { mutableStateOf(false) }
    var crossedThreshold by remember { mutableStateOf(false) }
    val dragState = rememberDraggableState { delta ->
        val next = rawOffset + delta
        rawOffset = next
        val crossed = abs(next) > dismissThreshold
        if (crossed != crossedThreshold) {
            crossedThreshold = crossed
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
    }
    val thumbnail by produceState(initialValue = null as ImageBitmap?, task.taskId, task.snapshotVersion) {
        val loaded = repository.loadThumbnail(task.taskId) ?: run {
            delay(700)
            repository.loadThumbnail(task.taskId)
        }
        // A failed refresh keeps the picture already shown
        if (loaded != null || task.snapshotVersion == 0) value = loaded
    }
    val headerIconSize = when (visualStyle.cardSize) {
        "compact" -> 18.dp
        "large" -> 22.dp
        else -> 20.dp
    }
    val pressSource = remember { MutableInteractionSource() }
    val pressed by pressSource.collectIsPressedAsState()
    val corner by animateDpAsState(
        targetValue = if (pressed) visualStyle.pressedCorner else visualStyle.restingCorner,
        animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "hyperos card corner",
    )

    Column(
        modifier = modifier
            .fillMaxWidth()
            .graphicsLayer {
                val x = if (dragging) rawOffset else offsetX.value
                translationX = x
                alpha = 1f - (abs(x) / (dismissThreshold * 2.4f)).coerceAtMost(if (dismissing) 1f else 0.8f)
            }
            .draggable(
                state = dragState,
                orientation = Orientation.Horizontal,
                enabled = !dismissing,
                onDragStarted = {
                    rawOffset = offsetX.value
                    dragging = true
                    offsetX.stop()
                },
                onDragStopped = { velocity ->
                    crossedThreshold = false
                    offsetX.snapTo(rawOffset)
                    dragging = false
                    val flingDismiss = abs(velocity) > FLING_DISMISS_VELOCITY
                    val dismiss = flingDismiss || abs(rawOffset) > dismissThreshold
                    if (dismiss && isLocked) {
                        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        Toast.makeText(view.context, "App is locked", Toast.LENGTH_SHORT).show()
                        offsetX.animateTo(0f, returnSpec, velocity)
                        rawOffset = 0f
                    } else if (dismiss) {
                        dismissing = true
                        val direction = when {
                            velocity != 0f -> sign(velocity)
                            rawOffset != 0f -> sign(rawOffset)
                            else -> 1f
                        }
                        var removed = false
                        offsetX.animateTo(direction * dismissThreshold * 5f, DismissSpring, velocity) {
                            if (!removed && abs(value) > dismissThreshold * 2f) {
                                removed = true
                                onRemove()
                            }
                        }
                        if (!removed) onRemove()
                    } else {
                        offsetX.animateTo(0f, returnSpec, velocity)
                        rawOffset = 0f
                    }
                },
            )
            .semantics {
                customActions = listOf(
                    CustomAccessibilityAction("$closeLabel ${task.label}") {
                        if (isLocked) {
                            Toast.makeText(view.context, "App is locked", Toast.LENGTH_SHORT).show()
                        } else {
                            onRemove()
                        }
                        true
                    },
                )
            },
    ) {
        Box(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { menuOpen = true }
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    task.icon?.let { icon ->
                        Image(
                            painter = rememberDrawablePainter(icon),
                            contentDescription = null,
                            modifier = Modifier.size(headerIconSize),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                    }
                    if (showLabel) {
                        Text(
                            text = task.label,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }
                    if (isLocked) {
                        Spacer(modifier = Modifier.width(4.dp))
                        Icon(
                            imageVector = Icons.Rounded.Lock,
                            contentDescription = "Locked",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(13.dp),
                        )
                    }
                    if (windowingBadgeLabel(task) != null) {
                        Spacer(modifier = Modifier.width(4.dp))
                        WindowingModeBadge(task = task)
                    }
                }
                IconButton(
                    onClick = {
                        if (isLocked) {
                            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            Toast.makeText(view.context, "App is locked", Toast.LENGTH_SHORT).show()
                        } else {
                            onRemove()
                        }
                    },
                    modifier = Modifier.size(28.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = closeLabel,
                        tint = if (isLocked) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(15.dp),
                    )
                }
            }
            TaskActionMenu(
                expanded = menuOpen,
                onDismissRequest = { menuOpen = false },
                task = task,
                repository = repository,
                isLocked = isLocked,
                powerActions = powerActions,
                onWindowMode = onWindowMode,
                onRemove = onRemove,
            )
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(aspectRatio)
                .onGloballyPositioned { coords ->
                    val rect = coords.boundsInWindow()
                    bounds = IntRect(rect.left.toInt(), rect.top.toInt(), rect.right.toInt(), rect.bottom.toInt())
                }
                .clip(RoundedCornerShape(corner))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .then(
                    if (isLocked) {
                        Modifier.border(
                            width = 1.5.dp,
                            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.72f),
                            shape = RoundedCornerShape(corner),
                        )
                    } else {
                        Modifier
                    },
                )
                .combinedClickable(
                    interactionSource = pressSource,
                    indication = null,
                    onClickLabel = "Open ${task.label}",
                    onClick = { onOpen(bounds) },
                    onLongClick = {
                        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        when (longPress) {
                            "split" -> onWindowMode(WindowMode.Split)
                            "popup" -> onWindowMode(WindowMode.Popup)
                            "appinfo" -> repository.openAppInfo(task)
                            else -> menuOpen = true
                        }
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            Crossfade(
                targetState = thumbnail,
                animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
                label = "hyperos thumbnail",
            ) { image ->
                if (image != null) {
                    Image(
                        bitmap = image,
                        contentDescription = task.label,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    val tint = remember(task.icon) {
                        runCatching {
                            val px = task.icon!!.toBitmap(1, 1).getPixel(0, 0)
                            Color(px).copy(alpha = 0.22f)
                        }.getOrDefault(Color.Transparent)
                    }
                    Box(modifier = Modifier.fillMaxSize().background(tint), contentAlignment = Alignment.Center) {
                        task.icon?.let { icon ->
                            Image(
                                painter = rememberDrawablePainter(icon),
                                contentDescription = task.label,
                                modifier = Modifier.size(44.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * One UI's Good Lock grid: two or three rows of cards that scroll sideways, newest at the right
 * like the carousel. The grid fills the screen with the cards at the bottom, so a card flung up
 * leaves through the top of the screen instead of being cut off at the edge of the grid.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun TaskGrid(
    tasks: List<RecentTask>,
    countLabel: String,
    clearAllLabel: String,
    repository: TaskSwitcherRepository,
    visualStyle: SwitcherVisualStyle,
    lockedPackages: Set<String>,
    powerActions: TaskPowerActions,
    onOpen: (RecentTask, IntRect) -> Unit,
    onRemove: (RecentTask) -> Unit,
    onWindowMode: (RecentTask, WindowMode) -> Unit,
    rows: Int,
    mini: Boolean,
    showPill: Boolean,
    showClearAll: Boolean,
    swapPills: Boolean,
    showOverflow: Boolean,
    onClearAll: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val config = LocalConfiguration.current
    // Cards are sized so every row fits in a share of the screen height: less of it in mini mode
    val budget = (
        config.screenHeightDp * if (mini) {
            0.5f
        } else if (rows >= 3) {
            0.74f
        } else {
            0.62f
        }
        ).dp
    val spacing = visualStyle.cardSpacing
    val labelHeight = 48.dp
    val footer = 64.dp
    val fittedWidth = ((budget - spacing * (rows - 1)) / rows - labelHeight) * THUMBNAIL_ASPECT
    val maxBudget = (config.screenHeightDp * 0.82f).dp
    val maxFittedWidth = ((maxBudget - spacing * (rows - 1)) / rows - labelHeight) * THUMBNAIL_ASPECT
    val baseWidth = minOf(fittedWidth, (config.screenWidthDp * 0.29f).dp)
    val cardWidth = (baseWidth * visualStyle.widthScale)
        .coerceAtMost(minOf(maxFittedWidth, (config.screenWidthDp * 0.42f).dp))
    val rowHeight = cardWidth / THUMBNAIL_ASPECT + labelHeight
    val gridHeight = rowHeight * rows + spacing * (rows - 1)
    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        if (tasks.isEmpty()) {
            Text(
                text = "No matching apps",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.align(Alignment.Center),
            )
        } else {
            LazyHorizontalGrid(
                rows = GridCells.Fixed(rows),
                reverseLayout = true,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = (maxHeight - footer - gridHeight).coerceAtLeast(0.dp),
                    bottom = footer,
                ),
                horizontalArrangement = Arrangement.spacedBy(spacing),
                verticalArrangement = Arrangement.spacedBy(spacing),
            ) {
                items(tasks, key = { it.taskId }) { task ->
                    TaskCard(
                        task = task,
                        repository = repository,
                        visualStyle = visualStyle,
                        isLocked = task.component.packageName in lockedPackages,
                        powerActions = powerActions,
                        onOpen = { bounds -> onOpen(task, bounds) },
                        onRemove = { onRemove(task) },
                        onWindowMode = { mode -> onWindowMode(task, mode) },
                        centerProximity = { 1f },
                        startAligned = !visualStyle.isOneUi,
                        iconOnly = cardWidth < ICON_ONLY_WIDTH,
                        modifier = Modifier
                            .width(cardWidth)
                            .animateItem(),
                    )
                }
            }
        }
        val countPill: @Composable (Modifier) -> Unit = { m ->
            RecentCountPill(label = countLabel, modifier = m)
        }
        val clearAllPill: @Composable (Modifier) -> Unit = { m ->
            FilledTonalButton(
                onClick = onClearAll,
                shapes = ButtonDefaults.shapes(
                    shape = CircleShape,
                    pressedShape = RoundedCornerShape(12.dp),
                ),
                modifier = m.height(40.dp),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Text(text = clearAllLabel, style = MaterialTheme.typography.labelLarge)
            }
        }
        if (showOverflow) {
            var open by remember { mutableStateOf(false) }
            val context = LocalContext.current
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 16.dp, bottom = footer + gridHeight + 12.dp),
            ) {
                FilledTonalIconButton(
                    onClick = { open = true },
                    shapes = IconButtonDefaults.shapes(),
                    modifier = Modifier.size(40.dp),
                ) {
                    Icon(Icons.Rounded.MoreVert, contentDescription = null)
                }
                DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                    if (powerActions.capabilities.cleanBackgroundRam == PowerActionMode.DirectPlus) {
                        DropdownMenuItem(
                            text = { Text("Clean Background RAM") },
                            onClick = {
                                open = false
                                powerActions.onCleanBackgroundRam()
                            },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text(clearAllLabel) },
                        onClick = {
                            open = false
                            onClearAll()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.switcher_settings)) },
                        onClick = {
                            open = false
                            runCatching {
                                context.startActivity(
                                    Intent(context, PreferenceActivity::class.java)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                )
                            }
                        },
                    )
                }
            }
        }
        val topSlot = Modifier
            .align(Alignment.BottomStart)
            .padding(start = 16.dp, bottom = footer + gridHeight + 12.dp)
        val footerSlot = Modifier
            .align(Alignment.BottomCenter)
            .padding(bottom = 16.dp)
        if (swapPills) {
            if (showClearAll) clearAllPill(topSlot.width(130.dp))
            if (showPill) countPill(footerSlot)
        } else {
            if (showPill) countPill(topSlot)
            if (showClearAll) clearAllPill(footerSlot.width(180.dp))
        }
    }
}

/** Compact one-handed vertical list layout for the "slim" theme preset. */
@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SlimTaskList(
    tasks: List<RecentTask>,
    countLabel: String,
    repository: TaskSwitcherRepository,
    visualStyle: SwitcherVisualStyle,
    lockedPackages: Set<String>,
    powerActions: TaskPowerActions,
    onOpen: (RecentTask, IntRect) -> Unit,
    onRemove: (RecentTask) -> Unit,
    onWindowMode: (RecentTask, WindowMode) -> Unit,
    onClearAll: () -> Unit,
    topInset: Dp,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(top = topInset),
    ) {
        if (tasks.isEmpty()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "No matching apps",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(visualStyle.cardSpacing),
            ) {
                items(tasks, key = { it.taskId }) { task ->
                    SlimTaskRow(
                        task = task,
                        repository = repository,
                        visualStyle = visualStyle,
                        isLocked = task.component.packageName in lockedPackages,
                        powerActions = powerActions,
                        onOpen = { bounds -> onOpen(task, bounds) },
                        onRemove = { onRemove(task) },
                        onWindowMode = { mode -> onWindowMode(task, mode) },
                        modifier = Modifier.animateItem(
                            fadeInSpec = null,
                            placementSpec = MaterialTheme.motionScheme.defaultSpatialSpec(),
                            fadeOutSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
                        ),
                    )
                }
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RecentCountPill(label = countLabel)
            FilledTonalButton(
                onClick = onClearAll,
                shapes = ButtonDefaults.shapes(
                    shape = CircleShape,
                    pressedShape = RoundedCornerShape(12.dp),
                ),
                modifier = Modifier.height(40.dp),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Text(text = stringResource(R.string.recents_clear_all), style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SlimTaskRow(
    task: RecentTask,
    repository: TaskSwitcherRepository,
    visualStyle: SwitcherVisualStyle,
    isLocked: Boolean,
    powerActions: TaskPowerActions,
    onOpen: (IntRect) -> Unit,
    onRemove: () -> Unit,
    onWindowMode: (WindowMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    val view = LocalView.current
    val prefs = remember { PreferenceManager.getInstance(view.context) }
    val longPress = remember { prefs.switcherLongPress.get() }
    var bounds by remember { mutableStateOf(IntRect.Zero) }
    var menuOpen by remember { mutableStateOf(false) }
    val dismissThreshold = with(LocalDensity.current) { 120.dp.toPx() }
    val offsetX = remember { Animatable(0f) }
    val returnSpec = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
    var rawOffset by remember { mutableFloatStateOf(0f) }
    var dragging by remember { mutableStateOf(false) }
    var dismissing by remember { mutableStateOf(false) }
    var crossedThreshold by remember { mutableStateOf(false) }
    val dragState = rememberDraggableState { delta ->
        val next = rawOffset + delta
        rawOffset = next
        val crossed = abs(next) > dismissThreshold
        if (crossed != crossedThreshold) {
            crossedThreshold = crossed
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
    }
    val pressSource = remember { MutableInteractionSource() }
    val pressed by pressSource.collectIsPressedAsState()
    val corner by animateDpAsState(
        targetValue = if (pressed) visualStyle.pressedCorner else visualStyle.restingCorner,
        animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "slim row corner",
    )
    val metrics = when (visualStyle.cardSize) {
        "compact" -> SlimRowMetrics(
            minHeight = 52.dp,
            verticalPadding = 6.dp,
            horizontalPadding = 10.dp,
            iconSize = 28.dp,
            actionButtonSize = 32.dp,
        )

        "large" -> SlimRowMetrics(
            minHeight = 76.dp,
            verticalPadding = 14.dp,
            horizontalPadding = 14.dp,
            iconSize = 44.dp,
            actionButtonSize = 42.dp,
        )

        else -> SlimRowMetrics(
            minHeight = 64.dp,
            verticalPadding = 10.dp,
            horizontalPadding = 12.dp,
            iconSize = 36.dp,
            actionButtonSize = 36.dp,
        )
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = metrics.minHeight)
            .graphicsLayer {
                val x = if (dragging) rawOffset else offsetX.value
                translationX = x
                alpha = 1f - (abs(x) / (dismissThreshold * 2.5f)).coerceAtMost(if (dismissing) 1f else 0.8f)
            }
            .draggable(
                state = dragState,
                orientation = Orientation.Horizontal,
                enabled = !dismissing,
                onDragStarted = {
                    rawOffset = offsetX.value
                    dragging = true
                    offsetX.stop()
                },
                onDragStopped = { velocity ->
                    crossedThreshold = false
                    offsetX.snapTo(rawOffset)
                    dragging = false
                    val flingDismiss = abs(velocity) > FLING_DISMISS_VELOCITY
                    val dismiss = flingDismiss || abs(rawOffset) > dismissThreshold
                    if (dismiss && isLocked) {
                        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        Toast.makeText(view.context, "App is locked", Toast.LENGTH_SHORT).show()
                        offsetX.animateTo(0f, returnSpec, velocity)
                        rawOffset = 0f
                    } else if (dismiss) {
                        dismissing = true
                        val direction = when {
                            velocity != 0f -> sign(velocity)
                            rawOffset != 0f -> sign(rawOffset)
                            else -> 1f
                        }
                        var removed = false
                        offsetX.animateTo(direction * dismissThreshold * 5f, DismissSpring, velocity) {
                            if (!removed && abs(value) > dismissThreshold * 2f) {
                                removed = true
                                onRemove()
                            }
                        }
                        if (!removed) onRemove()
                    } else {
                        offsetX.animateTo(0f, returnSpec, velocity)
                        rawOffset = 0f
                    }
                },
            )
            .onGloballyPositioned { coords ->
                val rect = coords.boundsInWindow()
                bounds = IntRect(rect.left.toInt(), rect.top.toInt(), rect.right.toInt(), rect.bottom.toInt())
            }
            .clip(RoundedCornerShape(corner))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.94f))
            .then(
                if (isLocked) {
                    Modifier.border(
                        width = 1.dp,
                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.55f),
                        shape = RoundedCornerShape(corner),
                    )
                } else {
                    Modifier
                },
            )
            .combinedClickable(
                interactionSource = pressSource,
                indication = null,
                onClickLabel = "Open ${task.label}",
                onClick = { onOpen(bounds) },
                onLongClick = {
                    view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    when (longPress) {
                        "split" -> onWindowMode(WindowMode.Split)
                        "popup" -> onWindowMode(WindowMode.Popup)
                        "appinfo" -> repository.openAppInfo(task)
                        else -> menuOpen = true
                    }
                },
            )
            .padding(horizontal = metrics.horizontalPadding, vertical = metrics.verticalPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        task.icon?.let { icon ->
            Image(
                painter = rememberDrawablePainter(icon),
                contentDescription = null,
                modifier = Modifier.size(metrics.iconSize),
            )
            Spacer(modifier = Modifier.width(12.dp))
        }
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = task.label,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            WindowingModeBadge(task = task)
        }
        Spacer(modifier = Modifier.width(4.dp))
        IconButton(
            onClick = { powerActions.onToggleLock(task) },
            modifier = Modifier
                .size(metrics.actionButtonSize)
                .clip(CircleShape)
                .background(
                    if (isLocked) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                ),
        ) {
            Icon(
                imageVector = if (isLocked) Icons.Rounded.Lock else Icons.Rounded.LockOpen,
                contentDescription = if (isLocked) "Unlock" else "Lock",
                tint = if (isLocked) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f)
                },
                modifier = Modifier.size(18.dp),
            )
        }
        Box {
            IconButton(
                onClick = { menuOpen = true },
                modifier = Modifier.size(metrics.actionButtonSize),
            ) {
                Icon(
                    imageVector = Icons.Rounded.MoreVert,
                    contentDescription = "Task options",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
            TaskActionMenu(
                expanded = menuOpen,
                onDismissRequest = { menuOpen = false },
                task = task,
                repository = repository,
                isLocked = isLocked,
                powerActions = powerActions,
                onWindowMode = onWindowMode,
                onRemove = onRemove,
            )
        }
        IconButton(
            onClick = {
                if (isLocked) {
                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    Toast.makeText(view.context, "App is locked", Toast.LENGTH_SHORT).show()
                } else {
                    onRemove()
                }
            },
            modifier = Modifier.size(metrics.actionButtonSize),
        ) {
            Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = stringResource(R.string.accessibility_close),
                tint = if (isLocked) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

private fun windowingBadgeLabel(task: RecentTask): String? = when {
    task.isSplit -> "Split"
    task.isPopup -> "Pop-up"
    task.isPip -> "PiP"
    else -> null
}

@Composable
private fun WindowingModeBadge(
    task: RecentTask,
    modifier: Modifier = Modifier,
) {
    val label = windowingBadgeLabel(task) ?: return
    Text(
        text = label,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onTertiaryContainer,
        modifier = modifier
            .background(MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.92f), CircleShape)
            .padding(horizontal = 8.dp, vertical = 2.dp),
    )
}

@Composable
private fun TaskActionMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    task: RecentTask,
    repository: TaskSwitcherRepository,
    isLocked: Boolean,
    powerActions: TaskPowerActions,
    onWindowMode: (WindowMode) -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val caps = powerActions.capabilities
    val isAlwaysOnTop = task.taskId in powerActions.alwaysOnTopTaskIds
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        modifier = modifier,
    ) {
        DropdownMenuItem(
            text = { Text(stringResource(R.string.app_info_drop_target_label)) },
            onClick = {
                onDismissRequest()
                repository.openAppInfo(task)
            },
        )
        DropdownMenuItem(
            text = { Text(stringResource(R.string.switcher_split_screen)) },
            onClick = {
                onDismissRequest()
                onWindowMode(WindowMode.Split)
            },
        )
        DropdownMenuItem(
            text = { Text(stringResource(R.string.switcher_popup_view)) },
            onClick = {
                onDismissRequest()
                onWindowMode(WindowMode.Popup)
            },
        )
        DropdownMenuItem(
            text = { Text(if (isLocked) "Unlock" else "Lock") },
            onClick = {
                onDismissRequest()
                powerActions.onToggleLock(task)
            },
        )
        if (caps.forceStop != PowerActionMode.Unavailable) {
            val label = if (caps.forceStop == PowerActionMode.ShellFallback) "Force Stop (Shell)" else "Force Stop"
            DropdownMenuItem(
                text = { Text(label) },
                onClick = {
                    onDismissRequest()
                    powerActions.onForceStop(task)
                },
            )
        }
        if (caps.clearCache != PowerActionMode.Unavailable) {
            val label = if (caps.clearCache == PowerActionMode.ShellFallback) "Clear Cache (Shell)" else "Clear Cache"
            DropdownMenuItem(
                text = { Text(label) },
                onClick = {
                    onDismissRequest()
                    powerActions.onClearCache(task)
                },
            )
        }
        if (caps.forceResizable == PowerActionMode.DirectPlus) {
            DropdownMenuItem(
                text = { Text("Force Resizable") },
                onClick = {
                    onDismissRequest()
                    powerActions.onForceResizable(task)
                },
            )
        }
        if (caps.alwaysOnTop == PowerActionMode.DirectPlus) {
            DropdownMenuItem(
                text = { Text(if (isAlwaysOnTop) "Disable Always on Top" else "Always on Top") },
                onClick = {
                    onDismissRequest()
                    powerActions.onToggleAlwaysOnTop(task)
                },
            )
        }
        if (caps.openAsBubble == PowerActionMode.DirectPlus) {
            DropdownMenuItem(
                text = { Text("Open as Bubble") },
                onClick = {
                    onDismissRequest()
                    powerActions.onOpenAsBubble(task)
                },
            )
        }
        DropdownMenuItem(
            text = { Text(stringResource(R.string.accessibility_close)) },
            onClick = {
                onDismissRequest()
                if (isLocked) {
                    Toast.makeText(context, "App is locked", Toast.LENGTH_SHORT).show()
                } else {
                    onRemove()
                }
            },
        )
    }
}

@Composable
private fun TaskCard(
    task: RecentTask,
    repository: TaskSwitcherRepository,
    visualStyle: SwitcherVisualStyle,
    isLocked: Boolean,
    powerActions: TaskPowerActions,
    onOpen: (IntRect) -> Unit,
    onRemove: () -> Unit,
    onWindowMode: (WindowMode) -> Unit,
    centerProximity: () -> Float,
    modifier: Modifier = Modifier,
    startAligned: Boolean = false,
    iconOnly: Boolean = false,
) {
    val view = LocalView.current
    val prefs = remember { PreferenceManager.getInstance(view.context) }
    val oneUiHeader = remember(startAligned, visualStyle) {
        if (visualStyle.isOneUi) false else startAligned || visualStyle.startAlignedHeader
    }
    val headerIconSize = when {
        visualStyle.isOneUi && !iconOnly -> 28.dp
        startAligned -> 24.dp
        else -> 22.dp
    }
    val showLabel = remember { prefs.switcherShowLabel.get() } && !iconOnly
    val longPress = remember { prefs.switcherLongPress.get() }
    var bounds by remember { mutableStateOf(IntRect.Zero) }
    val dismissThreshold = with(LocalDensity.current) { 160.dp.toPx() }
    val offsetY = remember { Animatable(0f) }
    val closeLabel = stringResource(R.string.accessibility_close)
    val thumbnail by produceState(initialValue = null as ImageBitmap?, task.taskId) {
        value = repository.loadThumbnail(task.taskId) ?: run {
            // A snapshot can be missing for a moment after an app is backgrounded
            delay(700)
            repository.loadThumbnail(task.taskId)
        }
    }

    val returnSpec = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
    var crossedThreshold by remember { mutableStateOf(false) }
    // Accumulated synchronously: a quick flick delivers several deltas before a launched snapTo runs
    var rawOffset by remember { mutableFloatStateOf(0f) }
    var dismissing by remember { mutableStateOf(false) }
    // While a finger is down the card follows rawOffset directly; the Animatable only runs after release,
    // so a late queued snapTo can no longer cancel the return animation and leave the card parked
    var dragging by remember { mutableStateOf(false) }
    val dragState = rememberDraggableState { delta ->
        val next = (rawOffset + delta).coerceAtMost(0f)
        rawOffset = next
        val crossed = next < -dismissThreshold
        if (crossed != crossedThreshold) {
            crossedThreshold = crossed
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
    }

    Column(
        modifier = modifier
            .graphicsLayer {
                // Neighbours recede slightly, like Pixel's carousel; read here so scrolling never recomposes
                val scale = 0.92f + 0.08f * centerProximity()
                scaleX = scale
                scaleY = scale
                val y = if (dragging) rawOffset else offsetY.value
                translationY = y
                alpha = 1f - (abs(y) / (dismissThreshold * 2)).coerceAtMost(if (dismissing) 1f else 0.8f)
            }
            .draggable(
                state = dragState,
                orientation = Orientation.Vertical,
                enabled = !dismissing,
                onDragStarted = {
                    rawOffset = offsetY.value.coerceAtMost(0f)
                    dragging = true
                    offsetY.stop()
                    Log.i(TAG, "drag start at $rawOffset")
                },
                onDragStopped = { velocity ->
                    crossedThreshold = false
                    offsetY.snapTo(rawOffset)
                    dragging = false
                    // Like AOSP's TaskViewDismissTouchController: a fling's direction beats the card's position
                    val flingUp = velocity < -FLING_DISMISS_VELOCITY
                    val flingDown = velocity > FLING_DISMISS_VELOCITY
                    val dismiss = flingUp || (!flingDown && rawOffset < -dismissThreshold)
                    Log.i(TAG, "drag stop velocity=$velocity offset=$rawOffset dismiss=$dismiss locked=$isLocked")
                    if (dismiss && isLocked) {
                        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        Toast.makeText(view.context, "App is locked", Toast.LENGTH_SHORT).show()
                        offsetY.animateTo(0f, returnSpec, velocity)
                        rawOffset = 0f
                    } else if (dismiss) {
                        // Same spring AOSP's overview uses for dismissed tasks, seeded with the flick's velocity
                        dismissing = true
                        var removed = false
                        // Remove as soon as the card has faded out; waiting for the spring to settle left it hanging
                        offsetY.animateTo(-dismissThreshold * 6, DismissSpring, velocity) {
                            if (!removed && value < -dismissThreshold * 2f) {
                                removed = true
                                onRemove()
                            }
                        }
                        if (!removed) onRemove()
                    } else {
                        offsetY.animateTo(0f, returnSpec, velocity)
                        rawOffset = 0f
                    }
                    crossedThreshold = false
                },
            )
            .semantics {
                customActions = listOf(
                    CustomAccessibilityAction("$closeLabel ${task.label}") {
                        if (isLocked) {
                            Toast.makeText(view.context, "App is locked", Toast.LENGTH_SHORT).show()
                        } else {
                            onRemove()
                        }
                        true
                    },
                )
            },
        horizontalAlignment = if (oneUiHeader) Alignment.Start else Alignment.CenterHorizontally,
    ) {
        var menuOpen by remember { mutableStateOf(false) }
        Box {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .padding(bottom = 8.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .clickable { menuOpen = true }
                    .padding(horizontal = 6.dp, vertical = 3.dp),
            ) {
                task.icon?.let { icon ->
                    Image(
                        painter = rememberDrawablePainter(icon),
                        contentDescription = null,
                        modifier = Modifier.size(headerIconSize),
                    )
                    if (showLabel || isLocked) {
                        Spacer(modifier = Modifier.width(6.dp))
                    }
                }
                if (showLabel) {
                    Text(
                        text = task.label,
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
                if (isLocked) {
                    if (showLabel) {
                        Spacer(modifier = Modifier.width(6.dp))
                    }
                    if (visualStyle.isOxygen) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .background(MaterialTheme.colorScheme.primaryContainer, CircleShape)
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Lock,
                                contentDescription = "Locked",
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.size(12.dp),
                            )
                            if (!iconOnly) {
                                Spacer(modifier = Modifier.width(3.dp))
                                Text(
                                    text = "Locked",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                            }
                        }
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.Lock,
                            contentDescription = "Locked",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }
            }
            TaskActionMenu(
                expanded = menuOpen,
                onDismissRequest = { menuOpen = false },
                task = task,
                repository = repository,
                isLocked = isLocked,
                powerActions = powerActions,
                onWindowMode = onWindowMode,
                onRemove = onRemove,
            )
        }
        val pressSource = remember { MutableInteractionSource() }
        val pressed by pressSource.collectIsPressedAsState()
        // Shape morphs on press: a small M3 Expressive touch
        val corner by animateDpAsState(
            targetValue = if (pressed) visualStyle.pressedCorner else visualStyle.restingCorner,
            animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
            label = "card corner",
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(THUMBNAIL_ASPECT)
                .onGloballyPositioned { coords ->
                    val rect = coords.boundsInWindow()
                    bounds = IntRect(rect.left.toInt(), rect.top.toInt(), rect.right.toInt(), rect.bottom.toInt())
                }
                .clip(RoundedCornerShape(corner))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .combinedClickable(
                    interactionSource = pressSource,
                    indication = null,
                    onClickLabel = "Open ${task.label}",
                    onClick = { onOpen(bounds) },
                    onLongClick = {
                        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        when (longPress) {
                            "split" -> onWindowMode(WindowMode.Split)
                            "popup" -> onWindowMode(WindowMode.Popup)
                            "appinfo" -> repository.openAppInfo(task)
                            else -> menuOpen = true
                        }
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            Crossfade(targetState = thumbnail, animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(), label = "thumbnail") { image ->
                if (image != null) {
                    Image(
                        bitmap = image,
                        contentDescription = task.label,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    // Tint the placeholder with the icon's average colour, like One UI's icon cards
                    val tint = remember(task.icon) {
                        runCatching {
                            val px = task.icon!!.toBitmap(1, 1).getPixel(0, 0)
                            Color(px).copy(alpha = 0.22f)
                        }.getOrDefault(Color.Transparent)
                    }
                    Box(modifier = Modifier.fillMaxSize().background(tint), contentAlignment = Alignment.Center) {
                        task.icon?.let { icon ->
                            Image(
                                painter = rememberDrawablePainter(icon),
                                contentDescription = task.label,
                                modifier = Modifier.size(48.dp),
                            )
                        }
                    }
                }
            }
            WindowingModeBadge(
                task = task,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(8.dp),
            )
        }
    }
}

@Composable
private fun SetupMessage(
    text: String,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: () -> Unit = {},
) {
    Column(
        modifier = modifier
            .padding(32.dp)
            .clip(RoundedCornerShape(28.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
        if (actionLabel != null) {
            Spacer(modifier = Modifier.height(16.dp))
            FilledTonalButton(onClick = onAction) {
                Text(text = actionLabel)
            }
        }
    }
}

private const val LOAD_RETRIES = 3
private const val LOAD_RETRY_DELAY_MS = 700L
private const val EVENT_SETTLE_MS = 300L

// Phones are tall; most snapshots are about this shape
// Cards narrower than this show just the app icon above them
private val ICON_ONLY_WIDTH = 96.dp
private const val THUMBNAIL_ASPECT = 9f / 19.5f

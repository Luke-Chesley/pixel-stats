package com.pixelstats.app

import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pixelstats.app.domain.FeatureControlState
import com.pixelstats.app.ui.DashboardViewModel
import com.pixelstats.app.ui.components.PixelIcons
import com.pixelstats.app.ui.screens.OverviewScreen
import com.pixelstats.app.ui.screens.PowerScreen
import com.pixelstats.app.ui.screens.SelfAndSettingsScreen
import com.pixelstats.app.ui.screens.SystemScreen
import com.pixelstats.app.ui.theme.PixelStatsTheme
import com.pixelstats.app.ui.widgetconfig.WidgetConfigActivity

internal data class TabNavEvent(val tab: Int, val seq: Long)

internal class TabNavigationTracker(
    initialTab: Int = 0,
    initialSeq: Long = 0L
) {
    var currentEvent: TabNavEvent = TabNavEvent(initialTab.coerceIn(0, 3), initialSeq)
        private set

    fun onInitialCreate(requestedTab: Int?): TabNavEvent {
        if (requestedTab != null && requestedTab in 0..3) {
            currentEvent = TabNavEvent(requestedTab, currentEvent.seq + 1L)
        }
        return currentEvent
    }

    fun onNewIntentTab(requestedTab: Int?): TabNavEvent {
        if (requestedTab != null && requestedTab in 0..3) {
            currentEvent = TabNavEvent(requestedTab, currentEvent.seq + 1L)
        }
        return currentEvent
    }

    fun shouldApply(event: TabNavEvent, handledSeq: Long): Boolean = event.seq > handledSeq
}

class MainActivity : ComponentActivity() {

    companion object {
        const val EXTRA_TARGET_TAB = "extra_target_tab"
        private const val STATE_NAV_TAB = "state_nav_tab"
        private const val STATE_NAV_SEQ = "state_nav_seq"
    }

    private val viewModel: DashboardViewModel by viewModels()
    private var navTracker = TabNavigationTracker()
    private var navEvent by mutableStateOf(TabNavEvent(0, 0L))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState != null) {
            val savedTab = savedInstanceState.getInt(STATE_NAV_TAB, 0)
            val savedSeq = savedInstanceState.getLong(STATE_NAV_SEQ, 0L)
            navTracker = TabNavigationTracker(savedTab, savedSeq)
            navEvent = navTracker.currentEvent
        } else {
            val requested = if (intent?.hasExtra(EXTRA_TARGET_TAB) == true) {
                intent.getIntExtra(EXTRA_TARGET_TAB, -1).also { intent.removeExtra(EXTRA_TARGET_TAB) }
            } else null
            navEvent = navTracker.onInitialCreate(requested)
        }
        viewModel.syncInitialTab(navEvent.tab)

        setContent {
            PixelStatsTheme {
                PixelStatsRoot(
                    viewModel = viewModel,
                    navEvent = navEvent
                )
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_NAV_TAB, navTracker.currentEvent.tab)
        outState.putLong(STATE_NAV_SEQ, navTracker.currentEvent.seq)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.hasExtra(EXTRA_TARGET_TAB)) {
            val requested = intent.getIntExtra(EXTRA_TARGET_TAB, -1)
            intent.removeExtra(EXTRA_TARGET_TAB)
            navEvent = navTracker.onNewIntentTab(requested)
        }
    }
}

private data class NavTab(val label: String, val icon: ImageVector)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PixelStatsRoot(
    viewModel: DashboardViewModel,
    navEvent: TabNavEvent
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var currentTab by rememberSaveable { mutableIntStateOf(navEvent.tab) }
    var handledSeq by rememberSaveable { mutableLongStateOf(navEvent.seq) }
    var showControlsSheet by remember { mutableStateOf(false) }

    remember(currentTab) {
        viewModel.syncInitialTab(currentTab)
        true
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> viewModel.startForegroundPolling()
                Lifecycle.Event.ON_STOP -> viewModel.stopForegroundPolling()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            viewModel.stopForegroundPolling()
        }
    }

    val snapshot by viewModel.liveSnapshot.collectAsStateWithLifecycle()
    val aggregated by viewModel.aggregated.collectAsStateWithLifecycle()
    val selectedWindow by viewModel.selectedWindow.collectAsStateWithLifecycle()
    val livePowerRing by viewModel.livePowerRing.collectAsStateWithLifecycle()
    val liveNetRing by viewModel.liveNetRing.collectAsStateWithLifecycle()
    val pollingProfile by viewModel.pollingProfile.collectAsStateWithLifecycle()
    val featureControls by viewModel.featureControls.collectAsStateWithLifecycle()
    val placedWidgets by viewModel.placedWidgets.collectAsStateWithLifecycle()

    LaunchedEffect(navEvent.seq) {
        if (navEvent.seq > handledSeq) {
            currentTab = navEvent.tab
            handledSeq = navEvent.seq
        }
    }

    LaunchedEffect(currentTab) {
        viewModel.setActiveTab(currentTab)
    }

    val tabs = remember {
        listOf(
            NavTab("Overview", PixelIcons.Dashboard),
            NavTab("Power", PixelIcons.Bolt),
            NavTab("System", PixelIcons.Memory),
            NavTab("Self", PixelIcons.Tune)
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = when (currentTab) {
                            0 -> "Pixel Stats"
                            1 -> "Power & Rails"
                            2 -> "System & Thermals"
                            else -> "Self-Monitor & Widgets"
                        },
                        fontWeight = FontWeight.SemiBold
                    )
                },
                actions = {
                    FilterChip(
                        selected = featureControls.masterEnabled,
                        onClick = { viewModel.setMasterEnabled(!featureControls.masterEnabled) },
                        label = {
                            Text(
                                text = if (featureControls.masterEnabled) "On" else "Off",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = PixelIcons.Bolt,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                            selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            selectedLeadingIconColor = MaterialTheme.colorScheme.onPrimaryContainer
                        ),
                        modifier = Modifier.padding(end = 4.dp)
                    )
                    IconButton(onClick = { showControlsSheet = true }) {
                        Icon(PixelIcons.Tune, contentDescription = "Feature controls")
                    }
                    IconButton(
                        onClick = { viewModel.forceRefreshNow() },
                        enabled = featureControls.masterEnabled
                    ) {
                        Icon(PixelIcons.Refresh, contentDescription = "Refresh now")
                    }
                }
            )
        },
        bottomBar = {
            NavigationBar {
                tabs.forEachIndexed { idx, tab ->
                    NavigationBarItem(
                        selected = currentTab == idx,
                        onClick = { currentTab = idx },
                        icon = { Icon(tab.icon, contentDescription = tab.label) },
                        label = { Text(tab.label) }
                    )
                }
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            if (!featureControls.masterEnabled) {
                MonitoringPausedBanner(
                    onTurnOn = { viewModel.setMasterEnabled(true) },
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                )
            }
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when (currentTab) {
                    0 -> OverviewScreen(
                        snapshot = snapshot,
                        aggregated = aggregated,
                        selectedWindow = selectedWindow,
                        livePowerRing = livePowerRing,
                        onSelectWindow = viewModel::selectWindow,
                        onNavigateTab = { currentTab = it },
                        onRequestShizuku = viewModel::requestShizukuPermission,
                        onTestShizuku = viewModel::testShizukuConnection
                    )
                    1 -> PowerScreen(snapshot = snapshot)
                    2 -> SystemScreen(
                        snapshot = snapshot,
                        liveNetRing = liveNetRing
                    )
                    else -> SelfAndSettingsScreen(
                        snapshot = snapshot,
                        aggregated = aggregated,
                        pollingProfile = pollingProfile,
                        featureControls = featureControls,
                        placedWidgets = placedWidgets,
                        onSelectPollingProfile = viewModel::setPollingProfile,
                        onToggleMaster = viewModel::setMasterEnabled,
                        onToggleBackgroundSync = viewModel::setBackgroundSyncEnabled,
                        onToggleHistoryLogging = viewModel::setHistoryLoggingEnabled,
                        onToggleOdpmRails = viewModel::setOdpmRailsEnabled,
                        onToggleShizuku = viewModel::setShizukuEnabled,
                        onToggleWidgetUpdates = viewModel::setWidgetUpdatesEnabled,
                        onSetAllOptionalFeatures = viewModel::setAllOptionalFeatures,
                        onRequestShizuku = viewModel::requestShizukuPermission,
                        onTestShizuku = viewModel::testShizukuConnection,
                        onEditWidget = { widgetId ->
                            val intent = Intent(context, WidgetConfigActivity::class.java).apply {
                                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
                            }
                            context.startActivity(intent)
                        }
                    )
                }
            }
        }
    }

    if (showControlsSheet) {
        QuickFeatureControlsSheet(
            controls = featureControls,
            onDismiss = { showControlsSheet = false },
            onToggleMaster = viewModel::setMasterEnabled,
            onToggleBackgroundSync = viewModel::setBackgroundSyncEnabled,
            onToggleHistoryLogging = viewModel::setHistoryLoggingEnabled,
            onToggleOdpmRails = viewModel::setOdpmRailsEnabled,
            onToggleShizuku = viewModel::setShizukuEnabled,
            onToggleWidgetUpdates = viewModel::setWidgetUpdatesEnabled,
            onSetAllOptionalFeatures = viewModel::setAllOptionalFeatures
        )
    }
}

@Composable
private fun MonitoringPausedBanner(
    onTurnOn: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.72f)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Pixel Stats is Completely Off",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
                Text(
                    text = "Background jobs cancelled, Shizuku unbound, polling & DB writes paused.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.85f)
                )
            }
            Button(onClick = onTurnOn) {
                Text("Turn On")
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun QuickFeatureControlsSheet(
    controls: FeatureControlState,
    onDismiss: () -> Unit,
    onToggleMaster: (Boolean) -> Unit,
    onToggleBackgroundSync: (Boolean) -> Unit,
    onToggleHistoryLogging: (Boolean) -> Unit,
    onToggleOdpmRails: (Boolean) -> Unit,
    onToggleShizuku: (Boolean) -> Unit,
    onToggleWidgetUpdates: (Boolean) -> Unit,
    onSetAllOptionalFeatures: (Boolean) -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "Quick Power & Feature Controls",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = "Pause individual subsystems or shut Pixel Stats down completely with zero background CPU use.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (controls.masterEnabled) {
                    Button(
                        onClick = { onToggleMaster(false) },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Turn Completely Off")
                    }
                } else {
                    Button(
                        onClick = { onToggleMaster(true) },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Turn On")
                    }
                }
                OutlinedButton(
                    onClick = { onSetAllOptionalFeatures(true) },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Enable All")
                }
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

            FeatureToggleRow(
                title = "Master App Power",
                subtitle = "Controls all polling, collectors, DB writes, Shizuku & widgets",
                checked = controls.masterEnabled,
                onCheckedChange = onToggleMaster
            )
            FeatureToggleRow(
                title = "Background Sampling",
                subtitle = "Periodic WorkManager updates while closed",
                checked = controls.backgroundSyncEnabled,
                enabled = controls.masterEnabled,
                onCheckedChange = onToggleBackgroundSync
            )
            FeatureToggleRow(
                title = "7-Day History Database",
                subtitle = "Local Room SQLite logging for graphs & rollups",
                checked = controls.historyLoggingEnabled,
                enabled = controls.masterEnabled,
                onCheckedChange = onToggleHistoryLogging
            )
            FeatureToggleRow(
                title = "ODPM Hardware Power Rails",
                subtitle = "SystemHealthManager 32-rail power meters",
                checked = controls.odpmRailsEnabled,
                enabled = controls.masterEnabled,
                onCheckedChange = onToggleOdpmRails
            )
            FeatureToggleRow(
                title = "Shizuku Deep Telemetry",
                subtitle = "Per-app drain, top processes, HAL thermals & BT battery",
                checked = controls.shizukuEnabled,
                enabled = controls.masterEnabled,
                onCheckedChange = onToggleShizuku
            )
            FeatureToggleRow(
                title = "Home-Screen Widget Updates",
                subtitle = "Keep widgets live in background & foreground",
                checked = controls.widgetUpdatesEnabled,
                enabled = controls.masterEnabled,
                onCheckedChange = onToggleWidgetUpdates
            )
            Spacer(Modifier.height(4.dp))
        }
    }
}

@Composable
private fun FeatureToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            enabled = enabled,
            onCheckedChange = onCheckedChange
        )
    }
}

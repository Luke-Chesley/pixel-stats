package com.pixelstats.app

import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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
    val shizukuEnabled by viewModel.shizukuEnabled.collectAsStateWithLifecycle()
    val placedWidgets by viewModel.placedWidgets.collectAsStateWithLifecycle()

    var currentTab by rememberSaveable { mutableIntStateOf(navEvent.tab) }
    var handledSeq by rememberSaveable { mutableLongStateOf(navEvent.seq) }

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
                    IconButton(onClick = { viewModel.forceRefreshNow() }) {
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
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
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
                    shizukuEnabled = shizukuEnabled,
                    placedWidgets = placedWidgets,
                    onSelectPollingProfile = viewModel::setPollingProfile,
                    onToggleShizuku = viewModel::setShizukuEnabled,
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

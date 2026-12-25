package com.pixelstats.app.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.pixelstats.app.domain.FeatureControlState
import com.pixelstats.app.domain.PollingProfile
import com.pixelstats.app.domain.TelemetryModule
import com.pixelstats.app.domain.TimeWindow
import com.pixelstats.app.domain.WidgetAggregation
import com.pixelstats.app.domain.WidgetChartType
import com.pixelstats.app.domain.WidgetConfig
import com.pixelstats.app.domain.WidgetSurfaceStyle
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.pixelStatsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "pixel_stats_prefs"
)

interface TelemetryPreferences {
    val pollingProfile: Flow<PollingProfile>
    val shizukuEnabled: Flow<Boolean>
    val featureControls: Flow<FeatureControlState>
        get() = shizukuEnabled.map { FeatureControlState(shizukuEnabled = it) }

    suspend fun setPollingProfile(profile: PollingProfile)
    suspend fun setShizukuEnabled(enabled: Boolean)
    suspend fun setMasterEnabled(enabled: Boolean) {}
    suspend fun setBackgroundSyncEnabled(enabled: Boolean) {}
    suspend fun setHistoryLoggingEnabled(enabled: Boolean) {}
    suspend fun setOdpmRailsEnabled(enabled: Boolean) {}
    suspend fun setWidgetUpdatesEnabled(enabled: Boolean) {}
    suspend fun setAllOptionalFeatures(enabled: Boolean) {
        setShizukuEnabled(enabled)
    }
    suspend fun getWidgetConfig(appWidgetId: Int, defaultSizeClass: String = "compact"): WidgetConfig
}

class PreferencesRepository(private val context: Context) : TelemetryPreferences {

    companion object {
        private val KEY_POLLING_PROFILE = stringPreferencesKey("polling_profile")
        private val KEY_MASTER_ENABLED = booleanPreferencesKey("master_enabled")
        private val KEY_BG_SYNC_ENABLED = booleanPreferencesKey("bg_sync_enabled")
        private val KEY_HISTORY_ENABLED = booleanPreferencesKey("history_logging_enabled")
        private val KEY_ODPM_ENABLED = booleanPreferencesKey("odpm_rails_enabled")
        private val KEY_SHIZUKU_ENABLED = booleanPreferencesKey("shizuku_enabled")
        private val KEY_WIDGET_UPDATES_ENABLED = booleanPreferencesKey("widget_updates_enabled")

        internal fun widgetKey(appWidgetId: Int, field: String) =
            stringPreferencesKey("widget_${appWidgetId}_$field")

        internal fun widgetBoolKey(appWidgetId: Int, field: String) =
            booleanPreferencesKey("widget_${appWidgetId}_$field")

        internal fun decodeFeatureControls(prefs: Preferences): FeatureControlState =
            FeatureControlState(
                masterEnabled = prefs[KEY_MASTER_ENABLED] ?: true,
                backgroundSyncEnabled = prefs[KEY_BG_SYNC_ENABLED] ?: true,
                historyLoggingEnabled = prefs[KEY_HISTORY_ENABLED] ?: true,
                odpmRailsEnabled = prefs[KEY_ODPM_ENABLED] ?: true,
                shizukuEnabled = prefs[KEY_SHIZUKU_ENABLED] ?: true,
                widgetUpdatesEnabled = prefs[KEY_WIDGET_UPDATES_ENABLED] ?: true
            )

        internal fun decodeWidgetConfigFromPreferences(
            prefs: Preferences,
            appWidgetId: Int,
            defaultSizeClass: String = "compact"
        ): WidgetConfig {
            val secondaryRaw = prefs[widgetKey(appWidgetId, "secondary")]
            val secondaryList = secondaryRaw
                ?.split(',')
                ?.filter { it.isNotBlank() }
                ?.map { TelemetryModule.fromId(it) }
                ?.takeIf { it.isNotEmpty() }
                ?: listOf(TelemetryModule.BATTERY, TelemetryModule.THERMALS, TelemetryModule.CPU)

            val windowName = prefs[widgetKey(appWidgetId, "window")]
            val window = TimeWindow.entries.firstOrNull { it.name == windowName } ?: TimeWindow.ONE_HOUR

            return WidgetConfig.sanitize(
                WidgetConfig(
                    appWidgetId = appWidgetId,
                    sizeClass = prefs[widgetKey(appWidgetId, "size")] ?: defaultSizeClass,
                    primaryModule = TelemetryModule.fromId(prefs[widgetKey(appWidgetId, "primary")]),
                    secondaryModules = secondaryList,
                    chartType = WidgetChartType.fromId(prefs[widgetKey(appWidgetId, "chart")]),
                    timeWindow = window,
                    aggregation = WidgetAggregation.fromId(prefs[widgetKey(appWidgetId, "agg")]),
                    surfaceStyle = WidgetSurfaceStyle.fromId(prefs[widgetKey(appWidgetId, "surface")]),
                    showScreenSplit = prefs[widgetBoolKey(appWidgetId, "screen_split")] ?: true
                )
            )
        }
    }

    override val pollingProfile: Flow<PollingProfile> = context.pixelStatsDataStore.data
        .map { prefs -> PollingProfile.fromId(prefs[KEY_POLLING_PROFILE]) }
        .distinctUntilChanged()

    override val featureControls: Flow<FeatureControlState> = context.pixelStatsDataStore.data
        .map { prefs -> decodeFeatureControls(prefs) }
        .distinctUntilChanged()

    override val shizukuEnabled: Flow<Boolean> = featureControls
        .map { it.shizukuEnabled }
        .distinctUntilChanged()

    override suspend fun setPollingProfile(profile: PollingProfile) {
        context.pixelStatsDataStore.edit { it[KEY_POLLING_PROFILE] = profile.id }
    }

    override suspend fun setMasterEnabled(enabled: Boolean) {
        context.pixelStatsDataStore.edit { it[KEY_MASTER_ENABLED] = enabled }
    }

    override suspend fun setBackgroundSyncEnabled(enabled: Boolean) {
        context.pixelStatsDataStore.edit { it[KEY_BG_SYNC_ENABLED] = enabled }
    }

    override suspend fun setHistoryLoggingEnabled(enabled: Boolean) {
        context.pixelStatsDataStore.edit { it[KEY_HISTORY_ENABLED] = enabled }
    }

    override suspend fun setOdpmRailsEnabled(enabled: Boolean) {
        context.pixelStatsDataStore.edit { it[KEY_ODPM_ENABLED] = enabled }
    }

    override suspend fun setShizukuEnabled(enabled: Boolean) {
        context.pixelStatsDataStore.edit { it[KEY_SHIZUKU_ENABLED] = enabled }
    }

    override suspend fun setWidgetUpdatesEnabled(enabled: Boolean) {
        context.pixelStatsDataStore.edit { it[KEY_WIDGET_UPDATES_ENABLED] = enabled }
    }

    override suspend fun setAllOptionalFeatures(enabled: Boolean) {
        context.pixelStatsDataStore.edit { prefs ->
            if (enabled) {
                prefs[KEY_MASTER_ENABLED] = true
            }
            prefs[KEY_BG_SYNC_ENABLED] = enabled
            prefs[KEY_HISTORY_ENABLED] = enabled
            prefs[KEY_ODPM_ENABLED] = enabled
            prefs[KEY_SHIZUKU_ENABLED] = enabled
            prefs[KEY_WIDGET_UPDATES_ENABLED] = enabled
        }
    }

    suspend fun saveWidgetConfig(config: WidgetConfig) {
        val id = config.appWidgetId
        context.pixelStatsDataStore.edit { prefs ->
            prefs[widgetKey(id, "size")] = config.sizeClass
            prefs[widgetKey(id, "primary")] = config.primaryModule.id
            prefs[widgetKey(id, "secondary")] = config.secondaryModules.joinToString(",") { it.id }
            prefs[widgetKey(id, "chart")] = config.chartType.id
            prefs[widgetKey(id, "window")] = config.timeWindow.name
            prefs[widgetKey(id, "agg")] = config.aggregation.id
            prefs[widgetKey(id, "surface")] = config.surfaceStyle.id
            prefs[widgetBoolKey(id, "screen_split")] = config.showScreenSplit
        }
    }

    fun observeWidgetConfig(appWidgetId: Int, defaultSizeClass: String = "compact"): Flow<WidgetConfig> =
        context.pixelStatsDataStore.data
            .map { prefs -> decodeWidgetConfigFromPreferences(prefs, appWidgetId, defaultSizeClass) }
            .distinctUntilChanged()

    override suspend fun getWidgetConfig(appWidgetId: Int, defaultSizeClass: String): WidgetConfig =
        decodeWidgetConfigFromPreferences(context.pixelStatsDataStore.data.first(), appWidgetId, defaultSizeClass)

    suspend fun removeWidgetConfigs(appWidgetIds: IntArray) {
        if (appWidgetIds.isEmpty()) return
        context.pixelStatsDataStore.edit { prefs ->
            appWidgetIds.forEach { appWidgetId ->
                listOf("size", "primary", "secondary", "chart", "window", "agg", "surface").forEach {
                    prefs.remove(widgetKey(appWidgetId, it))
                }
                prefs.remove(widgetBoolKey(appWidgetId, "screen_split"))
            }
        }
    }

    suspend fun removeWidgetConfig(appWidgetId: Int) {
        removeWidgetConfigs(intArrayOf(appWidgetId))
    }
}

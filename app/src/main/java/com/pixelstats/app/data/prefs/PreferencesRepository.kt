package com.pixelstats.app.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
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
    suspend fun setPollingProfile(profile: PollingProfile)
    suspend fun setShizukuEnabled(enabled: Boolean)
    suspend fun getWidgetConfig(appWidgetId: Int, defaultSizeClass: String = "compact"): WidgetConfig
}

class PreferencesRepository(private val context: Context) : TelemetryPreferences {

    companion object {
        private val KEY_POLLING_PROFILE = stringPreferencesKey("polling_profile")
        private val KEY_SHIZUKU_ENABLED = booleanPreferencesKey("shizuku_enabled")

        internal fun widgetKey(appWidgetId: Int, field: String) =
            stringPreferencesKey("widget_${appWidgetId}_$field")

        internal fun widgetBoolKey(appWidgetId: Int, field: String) =
            booleanPreferencesKey("widget_${appWidgetId}_$field")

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

    override val shizukuEnabled: Flow<Boolean> = context.pixelStatsDataStore.data
        .map { prefs -> prefs[KEY_SHIZUKU_ENABLED] ?: true }
        .distinctUntilChanged()

    override suspend fun setPollingProfile(profile: PollingProfile) {
        context.pixelStatsDataStore.edit { it[KEY_POLLING_PROFILE] = profile.id }
    }

    override suspend fun setShizukuEnabled(enabled: Boolean) {
        context.pixelStatsDataStore.edit { it[KEY_SHIZUKU_ENABLED] = enabled }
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

    suspend fun removeWidgetConfig(appWidgetId: Int) {
        context.pixelStatsDataStore.edit { prefs ->
            listOf("size", "primary", "secondary", "chart", "window", "agg", "surface").forEach {
                prefs.remove(widgetKey(appWidgetId, it))
            }
            prefs.remove(widgetBoolKey(appWidgetId, "screen_split"))
        }
    }
}

package com.radarapp.data.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(name = "radar_settings")

data class RadarSettings(
    val autoStartOnBoot: Boolean = true,
    val voiceEnabled: Boolean = true,
    val fixedBeepsEnabled: Boolean = true,
    val prudentModeEnabled: Boolean = true,
    val overlayEnabled: Boolean = true,
    val alertFixed: Boolean = true,
    val alertSection: Boolean = true,
    val alertRedLight: Boolean = true,
    val alertMobileZone: Boolean = true,
    val alertSeatbeltPhone: Boolean = true,
    val cityAlertDistanceM: Int = 450,
    val roadAlertDistanceM: Int = 650,
    val highwayAlertDistanceM: Int = 900,
    val overspeedMarginKmh: Int = 5,
    val ttsSpeechRate: Float = 1.05f,
    val autoUpdateEnabled: Boolean = true,
    val autoUpdateIntervalDays: Int = 7,
    val autoUpdateWifiOnly: Boolean = false
)

class SettingsRepository(private val context: Context) {

    private object Keys {
        val AUTO_START_BOOT = booleanPreferencesKey("auto_start_boot")
        val VOICE_ENABLED = booleanPreferencesKey("voice_enabled")
        val FIXED_BEEPS_ENABLED = booleanPreferencesKey("fixed_beeps_enabled")
        val PRUDENT_MODE_ENABLED = booleanPreferencesKey("prudent_mode_enabled")
        val OVERLAY_ENABLED = booleanPreferencesKey("overlay_enabled")
        val ALERT_FIXED = booleanPreferencesKey("alert_fixed")
        val ALERT_SECTION = booleanPreferencesKey("alert_section")
        val ALERT_RED_LIGHT = booleanPreferencesKey("alert_red_light")
        val ALERT_MOBILE_ZONE = booleanPreferencesKey("alert_mobile_zone")
        val ALERT_SEATBELT_PHONE = booleanPreferencesKey("alert_seatbelt_phone")
        val CITY_DIST_M = intPreferencesKey("city_dist_m")
        val ROAD_DIST_M = intPreferencesKey("road_dist_m")
        val HIGHWAY_DIST_M = intPreferencesKey("highway_dist_m")
        val OVERSPEED_MARGIN = intPreferencesKey("overspeed_margin")
        val TTS_RATE = floatPreferencesKey("tts_rate")
        val AUTO_UPDATE_ENABLED = booleanPreferencesKey("auto_update_enabled")
        val AUTO_UPDATE_INTERVAL_DAYS = intPreferencesKey("auto_update_interval_days")
        val AUTO_UPDATE_WIFI_ONLY = booleanPreferencesKey("auto_update_wifi_only")
    }

    val settingsFlow: Flow<RadarSettings> = context.settingsDataStore.data.map { prefs ->
        RadarSettings(
            autoStartOnBoot = prefs[Keys.AUTO_START_BOOT] ?: true,
            voiceEnabled = prefs[Keys.VOICE_ENABLED] ?: true,
            fixedBeepsEnabled = prefs[Keys.FIXED_BEEPS_ENABLED] ?: true,
            prudentModeEnabled = prefs[Keys.PRUDENT_MODE_ENABLED] ?: true,
            overlayEnabled = prefs[Keys.OVERLAY_ENABLED] ?: true,
            alertFixed = prefs[Keys.ALERT_FIXED] ?: true,
            alertSection = prefs[Keys.ALERT_SECTION] ?: true,
            alertRedLight = prefs[Keys.ALERT_RED_LIGHT] ?: true,
            alertMobileZone = prefs[Keys.ALERT_MOBILE_ZONE] ?: true,
            alertSeatbeltPhone = prefs[Keys.ALERT_SEATBELT_PHONE] ?: true,
            cityAlertDistanceM = prefs[Keys.CITY_DIST_M] ?: 450,
            roadAlertDistanceM = prefs[Keys.ROAD_DIST_M] ?: 650,
            highwayAlertDistanceM = prefs[Keys.HIGHWAY_DIST_M] ?: 900,
            overspeedMarginKmh = prefs[Keys.OVERSPEED_MARGIN] ?: 5,
            ttsSpeechRate = prefs[Keys.TTS_RATE] ?: 1.05f,
            autoUpdateEnabled = prefs[Keys.AUTO_UPDATE_ENABLED] ?: true,
            autoUpdateIntervalDays = prefs[Keys.AUTO_UPDATE_INTERVAL_DAYS] ?: 7,
            autoUpdateWifiOnly = prefs[Keys.AUTO_UPDATE_WIFI_ONLY] ?: false
        )
    }

    suspend fun getCurrent(): RadarSettings = settingsFlow.first()

    suspend fun update(transform: (RadarSettings) -> RadarSettings) {
        context.settingsDataStore.edit { prefs ->
            val current = RadarSettings(
                autoStartOnBoot = prefs[Keys.AUTO_START_BOOT] ?: true,
                voiceEnabled = prefs[Keys.VOICE_ENABLED] ?: true,
                fixedBeepsEnabled = prefs[Keys.FIXED_BEEPS_ENABLED] ?: true,
                prudentModeEnabled = prefs[Keys.PRUDENT_MODE_ENABLED] ?: true,
                overlayEnabled = prefs[Keys.OVERLAY_ENABLED] ?: true,
                alertFixed = prefs[Keys.ALERT_FIXED] ?: true,
                alertSection = prefs[Keys.ALERT_SECTION] ?: true,
                alertRedLight = prefs[Keys.ALERT_RED_LIGHT] ?: true,
                alertMobileZone = prefs[Keys.ALERT_MOBILE_ZONE] ?: true,
                alertSeatbeltPhone = prefs[Keys.ALERT_SEATBELT_PHONE] ?: true,
                cityAlertDistanceM = prefs[Keys.CITY_DIST_M] ?: 450,
                roadAlertDistanceM = prefs[Keys.ROAD_DIST_M] ?: 650,
                highwayAlertDistanceM = prefs[Keys.HIGHWAY_DIST_M] ?: 900,
                overspeedMarginKmh = prefs[Keys.OVERSPEED_MARGIN] ?: 5,
                ttsSpeechRate = prefs[Keys.TTS_RATE] ?: 1.05f,
                autoUpdateEnabled = prefs[Keys.AUTO_UPDATE_ENABLED] ?: true,
                autoUpdateIntervalDays = prefs[Keys.AUTO_UPDATE_INTERVAL_DAYS] ?: 7,
                autoUpdateWifiOnly = prefs[Keys.AUTO_UPDATE_WIFI_ONLY] ?: false
            )
            val updated = transform(current)
            prefs[Keys.AUTO_START_BOOT] = updated.autoStartOnBoot
            prefs[Keys.VOICE_ENABLED] = updated.voiceEnabled
            prefs[Keys.FIXED_BEEPS_ENABLED] = updated.fixedBeepsEnabled
            prefs[Keys.PRUDENT_MODE_ENABLED] = updated.prudentModeEnabled
            prefs[Keys.OVERLAY_ENABLED] = updated.overlayEnabled
            prefs[Keys.ALERT_FIXED] = updated.alertFixed
            prefs[Keys.ALERT_SECTION] = updated.alertSection
            prefs[Keys.ALERT_RED_LIGHT] = updated.alertRedLight
            prefs[Keys.ALERT_MOBILE_ZONE] = updated.alertMobileZone
            prefs[Keys.ALERT_SEATBELT_PHONE] = updated.alertSeatbeltPhone
            prefs[Keys.CITY_DIST_M] = updated.cityAlertDistanceM
            prefs[Keys.ROAD_DIST_M] = updated.roadAlertDistanceM
            prefs[Keys.HIGHWAY_DIST_M] = updated.highwayAlertDistanceM
            prefs[Keys.OVERSPEED_MARGIN] = updated.overspeedMarginKmh
            prefs[Keys.TTS_RATE] = updated.ttsSpeechRate
            prefs[Keys.AUTO_UPDATE_ENABLED] = updated.autoUpdateEnabled
            prefs[Keys.AUTO_UPDATE_INTERVAL_DAYS] = updated.autoUpdateIntervalDays
            prefs[Keys.AUTO_UPDATE_WIFI_ONLY] = updated.autoUpdateWifiOnly
        }
    }
}

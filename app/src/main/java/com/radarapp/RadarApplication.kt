package com.radarapp

import android.app.Application
import com.radarapp.audio.AlertAudioManager
import com.radarapp.data.local.RadarDatabase
import com.radarapp.data.repository.RadarRepository
import com.radarapp.data.settings.SettingsRepository
import com.radarapp.data.sync.RadarSyncScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class RadarApplication : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    lateinit var database: RadarDatabase
        private set
    lateinit var radarRepository: RadarRepository
        private set
    lateinit var settingsRepository: SettingsRepository
        private set
    lateinit var audioManager: AlertAudioManager
        private set

    override fun onCreate() {
        super.onCreate()
        database = RadarDatabase.getInstance(this)
        radarRepository = RadarRepository(this, database.radarDao())
        settingsRepository = SettingsRepository(this)
        audioManager = AlertAudioManager(this)

        appScope.launch {
            runCatching { radarRepository.ensureSeedLoaded() }
            runCatching { RadarSyncScheduler.configureAndCheckIfDue(this@RadarApplication) }
        }
    }
}

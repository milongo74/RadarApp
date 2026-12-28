package com.radarapp

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.radarapp.service.RadarRuntimeState
import com.radarapp.ui.RadarAppScreen
import com.radarapp.ui.RadarViewModel
import com.radarapp.ui.theme.RadarAppTheme

class MainActivity : ComponentActivity() {

    private val viewModel: RadarViewModel by viewModels()

    private var hasFineLocation by mutableStateOf(false)
    private var hasBackgroundLocation by mutableStateOf(true)
    private var hasNotifications by mutableStateOf(true)
    private var isIgnoringBatteryOptimizations by mutableStateOf(true)
    private var canDrawOverlays by mutableStateOf(false)
    private var pendingReplaceImports = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refreshPermissions()
        if (hasFineLocation && !RadarRuntimeState.state.value.isRunning) {
            viewModel.startService()
        }
    }

    private val backgroundLocationLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        refreshPermissions()
    }

    private val importDocumentLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.importLocalFile(uri, pendingReplaceImports)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        refreshPermissions()

        // Auto-start radar monitoring immediately when the app is launched (e.g. from car head-unit launcher)
        if (hasFineLocation && !RadarRuntimeState.state.value.isRunning) {
            viewModel.startService()
        }

        setContent {
            RadarAppTheme {
                RadarAppScreen(
                    viewModel = viewModel,
                    hasFineLocation = hasFineLocation,
                    hasBackgroundLocation = hasBackgroundLocation,
                    hasNotifications = hasNotifications,
                    isIgnoringBatteryOptimizations = isIgnoringBatteryOptimizations,
                    canDrawOverlays = canDrawOverlays,
                    onRequestPermissions = { requestForegroundPermissions() },
                    onRequestBackgroundLocation = { requestBackgroundLocationPermission() },
                    onRequestBatteryExemption = { requestBatteryOptimizationExemption() },
                    onRequestOverlayPermission = { requestOverlayPermission() },
                    onPickImportFile = { replace ->
                        pendingReplaceImports = replace
                        importDocumentLauncher.launch(
                            arrayOf("text/*", "application/octet-stream", "application/gzip", "*/*")
                        )
                    }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshPermissions()
    }

    private fun refreshPermissions() {
        hasFineLocation = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

        hasBackgroundLocation = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.ACCESS_BACKGROUND_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

        hasNotifications = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

        val pm = getSystemService(PowerManager::class.java)
        isIgnoringBatteryOptimizations = pm?.isIgnoringBatteryOptimizations(packageName) ?: true
        canDrawOverlays = Settings.canDrawOverlays(this)
    }

    private fun requestForegroundPermissions() {
        val perms = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        permissionLauncher.launch(perms.toTypedArray())
    }

    private fun requestBackgroundLocationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && hasFineLocation) {
            backgroundLocationLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        } else {
            requestForegroundPermissions()
        }
    }

    @SuppressLint("BatteryLife")
    private fun requestBatteryOptimizationExemption() {
        val directIntent = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:$packageName")
        )
        val started = runCatching {
            startActivity(directIntent)
            true
        }.getOrDefault(false)
        if (!started) {
            runCatching {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }
    }

    private fun requestOverlayPermission() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        runCatching { startActivity(intent) }
    }
}

package com.radarapp.ui.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.radarapp.data.model.RadarType
import com.radarapp.engine.ActiveSectionInfo
import com.radarapp.engine.AlertIntensity
import com.radarapp.engine.ApproachingRadar
import kotlin.math.roundToInt

/**
 * Lightweight, non-touch-blocking floating radar widget shown over Maps / Mi radio
 * ONLY when approaching a radar or inside an active section radar (tramo).
 */
class RadarOverlayManager(context: Context) {

    private val appContext = context.applicationContext
    private val windowManager = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var container: LinearLayout? = null
    private var signBadge: TextView? = null
    private var titleText: TextView? = null
    private var primaryMetricText: TextView? = null
    private var secondaryMetricText: TextView? = null
    private var isAttached = false
    private var previewHideRunnable: Runnable? = null

    fun canDrawOverlays(): Boolean = Settings.canDrawOverlays(appContext)

    fun update(
        enabled: Boolean,
        approaching: ApproachingRadar?,
        activeSection: ActiveSectionInfo?
    ) {
        if (!enabled || !canDrawOverlays() || (approaching == null && activeSection == null)) {
            hide()
            return
        }

        mainHandler.post {
            previewHideRunnable?.let { mainHandler.removeCallbacks(it) }
            previewHideRunnable = null

            val root = ensureView() ?: return@post

            if (approaching != null) {
                val borderColor = colorForIntensity(approaching.alertIntensity)
                applyContainerStyle(root, borderColor, approaching.alertIntensity == AlertIntensity.OVERSPEED)

                val limit = approaching.radar.speedLimitKmh
                if (limit > 0) {
                    showSpeedSign(limit)
                } else {
                    showTypeBadge(shortBadgeFor(approaching.radar.type), borderColor)
                }

                titleText?.text = shortTitleFor(approaching.radar.type)
                titleText?.setTextColor(borderColor)
                primaryMetricText?.text = "${approaching.distanceMeters.roundToInt()} m"
                secondaryMetricText?.text = when (approaching.alertIntensity) {
                    AlertIntensity.NONE -> "Velocidad segura"
                    AlertIntensity.CAUTION -> approaching.radar.roadName ?: "Atención"
                    AlertIntensity.OVERSPEED -> "¡EXCESO DE VELOCIDAD!"
                }
                secondaryMetricText?.setTextColor(
                    if (approaching.alertIntensity == AlertIntensity.OVERSPEED) Color.parseColor("#FCA5A5") else Color.parseColor("#D1D5DB")
                )
            } else if (activeSection != null) {
                val borderColor = colorForIntensity(activeSection.alertIntensity)
                applyContainerStyle(root, borderColor, activeSection.alertIntensity == AlertIntensity.OVERSPEED)

                if (activeSection.speedLimitKmh > 0) {
                    showSpeedSign(activeSection.speedLimitKmh)
                } else {
                    showTypeBadge("TRAMO", borderColor)
                }

                titleText?.text = "RADAR DE TRAMO"
                titleText?.setTextColor(borderColor)
                primaryMetricText?.text = "Media ${activeSection.averageSpeedKmh.roundToInt()} km/h"
                secondaryMetricText?.text = activeSection.remainingMeters?.let {
                    "Restan ${it.roundToInt()} m"
                } ?: "Recorridos ${activeSection.traveledMeters.roundToInt()} m"
                secondaryMetricText?.setTextColor(Color.parseColor("#D1D5DB"))
            }

            attachIfNeeded(root)
        }
    }

    /**
     * Shows a 5-second visual preview of the floating overlay (triggered from Settings audio test).
     */
    fun showTestPreview() {
        if (!canDrawOverlays()) return
        mainHandler.post {
            val root = ensureView() ?: return@post
            applyContainerStyle(root, Color.parseColor("#F59E0B"), false)
            showSpeedSign(120)
            titleText?.text = "RADAR FIJO (PRUEBA)"
            titleText?.setTextColor(Color.parseColor("#F59E0B"))
            primaryMetricText?.text = "500 m"
            secondaryMetricText?.text = "Aviso flotante activo"
            secondaryMetricText?.setTextColor(Color.parseColor("#D1D5DB"))
            attachIfNeeded(root)

            previewHideRunnable?.let { mainHandler.removeCallbacks(it) }
            val r = Runnable { hide() }
            previewHideRunnable = r
            mainHandler.postDelayed(r, 5000L)
        }
    }

    fun hide() {
        mainHandler.post {
            previewHideRunnable?.let { mainHandler.removeCallbacks(it) }
            previewHideRunnable = null
            if (isAttached && container != null) {
                runCatching { windowManager.removeView(container) }
                isAttached = false
            }
        }
    }

    private fun ensureView(): LinearLayout? {
        if (container != null) return container

        val root = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(16), dp(10))
        }

        val sign = TextView(appContext).apply {
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTypeface(Typeface.DEFAULT_BOLD)
            layoutParams = LinearLayout.LayoutParams(dp(56), dp(56)).apply {
                marginEnd = dp(12)
            }
        }

        val textCol = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
        }

        val title = TextView(appContext).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(Typeface.DEFAULT_BOLD)
        }

        val primary = TextView(appContext).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.WHITE)
        }

        val secondary = TextView(appContext).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#D1D5DB"))
        }

        textCol.addView(title)
        textCol.addView(primary)
        textCol.addView(secondary)
        root.addView(sign)
        root.addView(textCol)

        container = root
        signBadge = sign
        titleText = title
        primaryMetricText = primary
        secondaryMetricText = secondary
        return root
    }

    private fun attachIfNeeded(root: View) {
        if (isAttached) return
        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = dp(18)
            y = dp(48)
        }

        runCatching {
            windowManager.addView(root, params)
            isAttached = true
        }
    }

    private fun applyContainerStyle(root: View, borderColor: Int, urgentBg: Boolean) {
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(18).toFloat()
            setColor(if (urgentBg) Color.parseColor("#E63A1216") else Color.parseColor("#E60F172A"))
            setStroke(dp(3), borderColor)
        }
        root.background = bg
    }

    private fun showSpeedSign(limitKmh: Int) {
        val sign = signBadge ?: return
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.WHITE)
            setStroke(dp(6), Color.parseColor("#EF4444"))
        }
        sign.background = bg
        sign.setTextColor(Color.BLACK)
        sign.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (limitKmh >= 100) 18f else 20f)
        sign.text = limitKmh.toString()
    }

    private fun showTypeBadge(label: String, borderColor: Int) {
        val sign = signBadge ?: return
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#1E293B"))
            setStroke(dp(4), borderColor)
        }
        sign.background = bg
        sign.setTextColor(Color.WHITE)
        sign.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        sign.text = label
    }

    private fun colorForIntensity(intensity: AlertIntensity): Int = when (intensity) {
        AlertIntensity.NONE -> Color.parseColor("#10B981")
        AlertIntensity.CAUTION -> Color.parseColor("#F59E0B")
        AlertIntensity.OVERSPEED -> Color.parseColor("#EF4444")
    }

    private fun shortTitleFor(type: RadarType): String = when (type) {
        RadarType.FIXED -> "RADAR FIJO"
        RadarType.SECTION_START -> "INICIO TRAMO"
        RadarType.SECTION_END -> "FIN TRAMO"
        RadarType.RED_LIGHT -> "SEMÁFORO"
        RadarType.MOBILE_ZONE -> "ZONA MÓVIL"
        RadarType.SEATBELT_PHONE -> "CINTURÓN / MÓVIL"
    }

    private fun shortBadgeFor(type: RadarType): String = when (type) {
        RadarType.SEATBELT_PHONE -> "CINT"
        RadarType.RED_LIGHT -> "SEM"
        RadarType.MOBILE_ZONE -> "MÓV"
        else -> "RAD"
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            appContext.resources.displayMetrics
        ).roundToInt()
}

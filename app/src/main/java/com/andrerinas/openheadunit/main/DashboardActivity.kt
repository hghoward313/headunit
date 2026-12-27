package com.andrerinas.openheadunit.main

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.content.ComponentName
import android.media.MediaMetadata
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import org.json.JSONObject
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.webkit.WebView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.sqrt

/**
 * Motorcycle dashboard. Speed is GPS, lean is estimated from GPS speed and the gyroscope
 * (an accelerometer alone reads upright in a steady corner). RPM, gear, water temperature
 * and the bike voltage are simulated and say nothing about the real vehicle.
 */
class DashboardActivity : Activity(), SensorEventListener, LocationListener {

    private lateinit var web: WebView
    private val handler = Handler(Looper.getMainLooper())
    private var gpsKmh = 0f
    private var fixAt = 0L
    private var shownKmh = 0f
    private var lean = 0f
    private var gear = 0
    private var startedAt = 0L
    private var song = ""
    private var progress = 0f
    private var frame = 0

    private val ticker = object : Runnable {
        override fun run() {
            render()
            handler.postDelayed(this, FRAME_MS)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        startedAt = SystemClock.elapsedRealtime()
        web = WebView(this)
        web.setBackgroundColor(Color.BLACK)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        // The page handles its own three second holds.
        web.setOnLongClickListener { true }
        web.isHapticFeedbackEnabled = false
        web.loadUrl("file:///android_asset/dashboard/index.html")
        setContentView(web)
    }

    @Suppress("DEPRECATION")
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            hideSystemBars()
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        }
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    @SuppressLint("MissingPermission")
    override fun onResume() {
        super.onResume()
        hideSystemBars()
        val sensors = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        sensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let {
            sensors.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
        if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_FINE_LOCATION)
            == PackageManager.PERMISSION_GRANTED
        ) {
            val manager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
            try {
                manager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 500L, 0f, this, Looper.getMainLooper())
            } catch (e: Exception) {
                // No GPS provider: the speed stays at zero.
            }
        }
        handler.post(ticker)
    }

    @SuppressLint("MissingPermission")
    override fun onPause() {
        handler.removeCallbacks(ticker)
        (getSystemService(Context.SENSOR_SERVICE) as SensorManager).unregisterListener(this)
        (getSystemService(Context.LOCATION_SERVICE) as LocationManager).removeUpdates(this)
        super.onPause()
    }

    override fun onDestroy() {
        web.destroy()
        super.onDestroy()
    }

    override fun onLocationChanged(location: Location) {
        if (location.hasSpeed()) {
            gpsKmh = location.speed * 3.6f
            fixAt = SystemClock.elapsedRealtime()
        }
    }

    override fun onStatusChanged(provider: String, status: Int, extras: Bundle) {}
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}
    override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) {}

    @Suppress("DEPRECATION")
    override fun onSensorChanged(event: SensorEvent) {
        val x = event.values[0]
        val y = event.values[1]
        val z = event.values[2]
        // Which device axis points up on the mounted screen.
        val up = when (windowManager.defaultDisplay.rotation) {
            Surface.ROTATION_90 -> x
            Surface.ROTATION_270 -> -x
            Surface.ROTATION_180 -> -y
            else -> y
        }
        val rate = sqrt(x * x + y * y + z * z) * if (up >= 0) 1f else -1f
        var target = 0f
        if (shownKmh > 8f && abs(up) > 0.03f) {
            target = Math.toDegrees(atan((shownKmh / 3.6f * rate / 9.81f).toDouble())).toFloat()
        }
        lean += (target - lean) * 0.15f
    }

    @TargetApi(21)
    private fun readMusic() {
        song = ""
        progress = 0f
        val sessions = try {
            val manager = getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
            manager.getActiveSessions(ComponentName(this, DashboardMediaListener::class.java))
        } catch (e: SecurityException) {
            return // Notification access has not been granted.
        }
        val player = sessions.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: return
        val state = player.playbackState ?: return
        val data = player.metadata ?: return
        song = data.getString(MediaMetadata.METADATA_KEY_TITLE)
            ?: data.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
            ?: ""
        val duration = data.getLong(MediaMetadata.METADATA_KEY_DURATION)
        if (duration > 0) {
            val since = SystemClock.elapsedRealtime() - state.lastPositionUpdateTime
            val position = state.position + (since * state.playbackSpeed).toLong()
            progress = (position.toFloat() / duration).coerceIn(0f, 1f)
        }
    }

    private fun render() {
        val now = SystemClock.elapsedRealtime()
        if (Build.VERSION.SDK_INT >= 21 && frame++ % 5 == 0) readMusic()
        val target = if (now - fixAt > 3000 || gpsKmh < 2f) 0f else gpsKmh
        shownKmh += (target - shownKmh) * 0.3f

        // Six simulated gears, each topping out at the given speed at 10000 rpm.
        val tops = floatArrayOf(25f, 42f, 60f, 80f, 100f, 125f)
        if (shownKmh < 1f) {
            gear = 0
        } else {
            if (gear == 0) gear = 1
            while (gear < 6 && shownKmh / tops[gear - 1] > 0.85f) gear++
            while (gear > 1 && shownKmh / tops[gear - 1] < 0.45f) gear--
        }
        val rpm = if (gear == 0) 1500f else (shownKmh / tops[gear - 1] * 10000f).coerceAtLeast(1500f)

        val battery: Intent? = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) ?: 0
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val temp = (battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f

        val running = (now - startedAt) / 1000f
        val water = 30f + 55f * (running / 180f).coerceAtMost(1f)
        val volt = if (gear == 0) 13.2f else 14.1f
        val clock = android.text.format.DateFormat.getTimeFormat(this).format(Date())
            .filter { it.isDigit() || it == ':' }

        val json = String.format(
            Locale.US,
            "{clock:'%s',speed:%d,gear:%d,rpm:%.0f,lean:%.1f,temp:%.1f,batt:%d,volt:%.1f,water:%.1f,song:%s,progress:%.3f}",
            clock, shownKmh.toInt(), gear, rpm, lean, temp, level * 100 / scale.coerceAtLeast(1), volt, water, JSONObject.quote(song), progress
        )
        if (Build.VERSION.SDK_INT >= 19) {
            web.evaluateJavascript("window.update&&update($json)", null)
        }
    }

    private companion object {
        const val FRAME_MS = 100L
    }
}

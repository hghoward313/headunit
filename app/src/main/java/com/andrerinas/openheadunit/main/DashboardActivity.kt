package com.andrerinas.openheadunit.main

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.content.ComponentName
import android.media.MediaMetadata
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import kotlin.concurrent.thread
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
import android.webkit.WebViewClient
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
    private lateinit var roads: RoadLimits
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
    private var ticks = 0
    private var level = 0
    private var temp = 0f
    private var clock = ""
    private var moved = false
    private var neutralSince = 0L
    private var lastKmh = 0f
    private var lastTime = 0L
    private var brakeUntil = 0L
    private var absUntil = 0L
    private var assistUntil = 0L
    private var boostUntil = 0L
    private var accelUntil = 0L
    private var water = 30f
    private var air: Double? = null
    private var airAt = 0L
    private var nextWeatherAt = 0L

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
        roads = RoadLimits(this)
        web = WebView(this)
        web.setBackgroundColor(Color.BLACK)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        // The page handles its own three second holds.
        web.setOnLongClickListener { true }
        web.isHapticFeedbackEnabled = false
        web.isVerticalScrollBarEnabled = false
        web.isHorizontalScrollBarEnabled = false
        web.overScrollMode = View.OVER_SCROLL_NEVER
        web.webViewClient = object : WebViewClient() {
            @Deprecated("Deprecated in Java")
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean {
                if (!url.startsWith("dashboard:")) return false
                // The page has finished its closing animation.
                close()
                return true
            }
        }
        web.loadUrl("file:///android_asset/dashboard/index.html")
        setContentView(web)
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    private fun close() {
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (Build.VERSION.SDK_INT >= 19) web.evaluateJavascript("window.leave&&leave()", null) else close()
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
                // A recent position is good enough for the weather before the first GPS fix.
                val last = manager.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                    ?: manager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
                if (last != null) fetchWeather(last)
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
        roads.close()
        web.destroy()
        super.onDestroy()
    }

    /** Current air temperature at this position, from Open-Meteo.com (CC BY 4.0). A model value. */
    private fun fetchWeather(location: Location) {
        val now = SystemClock.elapsedRealtime()
        if (now < nextWeatherAt) return
        nextWeatherAt = now + WEATHER_RETRY_MS
        // Two decimals (about 1 km) is all the forecast needs.
        val address = String.format(
            Locale.US,
            "https://api.open-meteo.com/v1/forecast?latitude=%.2f&longitude=%.2f&current=temperature_2m",
            location.latitude, location.longitude
        )
        thread {
            try {
                val connection = URL(address).openConnection() as HttpURLConnection
                connection.connectTimeout = 10000
                connection.readTimeout = 10000
                try {
                    val body = connection.inputStream.bufferedReader().use { it.readText() }
                    val value = JSONObject(body).getJSONObject("current").getDouble("temperature_2m")
                    handler.post {
                        air = value
                        airAt = SystemClock.elapsedRealtime()
                        nextWeatherAt = airAt + WEATHER_PERIOD_MS
                    }
                } finally {
                    connection.disconnect()
                }
            } catch (e: Exception) {
                // No network: try again after the retry delay.
            }
        }
    }

    override fun onLocationChanged(location: Location) {
        fetchWeather(location)
        // Standing still there is no heading, so the last road stays on the sign.
        if (location.hasSpeed() && location.hasBearing() && location.speed * 3.6f > 5f) {
            roads.update(location.latitude, location.longitude, location.bearing.toDouble())
        }
        if (location.hasSpeed()) {
            gpsKmh = location.speed * 3.6f
            // Deceleration between two fixes, in m/s².
            val seconds = (location.time - lastTime) / 1000f
            if (seconds in 0.2f..2.5f && lastKmh > 15f) {
                val braking = (lastKmh - gpsKmh) / 3.6f / seconds
                if (braking >= HARD_BRAKE) brakeUntil = SystemClock.elapsedRealtime() + LAMP_HOLD_MS
                if (braking >= PANIC_BRAKE) absUntil = SystemClock.elapsedRealtime() + LAMP_HOLD_MS
            }
            // Simulated hybrid assist: hard acceleration pulls the voltage down (km/h per second).
            if (seconds in 0.2f..2.5f) {
                val gain = (gpsKmh - lastKmh) / seconds
                if (gain >= ACCEL_GAIN) accelUntil = SystemClock.elapsedRealtime() + ACCEL_HOLD_MS
                if (gain >= ASSIST_GAIN) assistUntil = SystemClock.elapsedRealtime() + LAMP_HOLD_MS
                if (gain >= BOOST_GAIN) boostUntil = SystemClock.elapsedRealtime() + LAMP_HOLD_MS
            }
            lastKmh = gpsKmh
            lastTime = location.time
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
        val rate = sqrt(x * x + y * y + z * z) * if (up >= 0) -1f else 1f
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
        val rpm = if (gear == 0) IDLE_RPM else (shownKmh / tops[gear - 1] * 10000f).coerceAtLeast(IDLE_RPM)

        if (shownKmh > 1f) moved = true
        if (gear != 0) neutralSince = 0L else if (neutralSince == 0L) neutralSince = now
        val blink = now / 400 % 2 == 0L
        val lamps = JSONObject()
            .put("il", blink && lean < -10f)
            .put("ir", blink && lean > 10f)
            // the page flashes these two
            .put("iw", now < brakeUntil)
            .put("abs", now < absUntil)
            .put("gps", fixAt == 0L || now - fixAt > 3000)
            .put("ie", !moved)
            .put("ia", !moved || now < absUntil)
            .put("ip", gear == 0 && now - neutralSince > 2000)

        // A reading older than half an hour is not shown.
        val airNow: Any = air?.takeIf { now - airAt < WEATHER_STALE_MS } ?: JSONObject.NULL
        lamps.put("air", airNow)
        val located = fixAt != 0L && now - fixAt <= 3000
        val road = if (located) roads.road else null
        lamps.put("limit", road?.limit ?: 0)
        lamps.put("est", road?.estimate ?: false)
        lamps.put("cam", located && roads.cameraAhead)

        if (ticks % 10 == 0) {
            val battery: Intent? = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val raw = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) ?: 0
            val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            level = raw * 100 / scale.coerceAtLeast(1)
            temp = (battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f
            clock = SimpleDateFormat("HH:mm", Locale.US).format(Date())
        }
        ticks++

        // Simulated coolant: warms to 85, faster while accelerating, on to 95 above 100 km/h,
        // and eases back to 85 once slower again.
        val goal = if (shownKmh > 100f) 95f else 85f
        val perSecond = when {
            water > goal -> 0.1f
            now < accelUntil -> 1f
            else -> 0.3f
        }
        val step = perSecond * FRAME_MS / 1000f
        water = if (water > goal) maxOf(goal, water - step) else minOf(goal, water + step)
        val volt = when {
            now < boostUntil -> 12.1f
            now < assistUntil -> 13.2f
            else -> 14.1f
        }
        val json = String.format(
            Locale.US,
            "{clock:'%s',speed:%d,gear:%d,rpm:%.0f,lean:%.1f,temp:%.1f,batt:%d,volt:%.1f,water:%.1f,song:%s,progress:%.3f}",
            clock, shownKmh.toInt(), gear, rpm, lean, temp, level, volt, water, JSONObject.quote(song), progress
        )
        if (Build.VERSION.SDK_INT >= 19) {
            web.evaluateJavascript("window.update&&update(Object.assign($json,$lamps))", null)
        }
    }

    private companion object {
        const val FRAME_MS = 100L
        const val IDLE_RPM = 1900f
        const val HARD_BRAKE = 4f
        const val PANIC_BRAKE = 6f
        const val LAMP_HOLD_MS = 2000L
        const val ACCEL_GAIN = 2f
        const val ACCEL_HOLD_MS = 1500L
        const val ASSIST_GAIN = 6f
        const val BOOST_GAIN = 13f
        const val WEATHER_RETRY_MS = 60_000L
        const val WEATHER_PERIOD_MS = 600_000L
        const val WEATHER_STALE_MS = 1_800_000L
    }
}

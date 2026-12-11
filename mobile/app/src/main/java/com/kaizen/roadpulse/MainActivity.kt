package com.kaizen.roadpulse

import android.Manifest
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

class MainActivity : AppCompatActivity(), SensorEventListener, LocationListener, TextToSpeech.OnInitListener {

    private lateinit var etServerUrl: EditText
    private lateinit var etDeviceId: EditText
    private lateinit var btnToggle: Button
    private lateinit var tvTelemetry: TextView
    private lateinit var tvStatus: TextView

    private lateinit var sensorManager: SensorManager
    private var linearAccel: Sensor? = null
    private var gyroscope: Sensor? = null
    private lateinit var locationManager: LocationManager
    private lateinit var tts: TextToSpeech

    private var isSensing = false
    private var ttsReady = false

    private val zBuffer = mutableListOf<Double>()
    private val gyroBuffer = mutableListOf<Double>()
    private var latestZ = 0.0
    private var latestRoll = 0.0
    private var lastUiUpdateMs = 0L

    private var currentLat = 12.3358
    private var currentLng = 76.6197
    private var currentSpeedKmh = 0.0f

    private var lastAlertTimeMs = 0L
    private val executor = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())

    private val hazardPollRunnable = object : Runnable {
        override fun run() {
            if (isSensing) {
                pollNearbyHazards()
                handler.postDelayed(this, 4000L)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        etServerUrl = findViewById(R.id.etServerUrl)
        etDeviceId = findViewById(R.id.etDeviceId)
        btnToggle = findViewById(R.id.btnToggle)
        tvTelemetry = findViewById(R.id.tvTelemetry)
        tvStatus = findViewById(R.id.tvStatus)

        sensorManager = getSystemService(SENSOR_SERVICE) as SensorManager
        linearAccel = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
        gyroscope = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        locationManager = getSystemService(LOCATION_SERVICE) as LocationManager
        tts = TextToSpeech(this, this)

        requestLocationPermissionIfNeeded()

        btnToggle.setOnClickListener {
            if (isSensing) stopSensing() else startSensing()
        }
    }

    private fun requestLocationPermissionIfNeeded() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                ),
                101
            )
        }
    }

    private fun startSensing() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestLocationPermissionIfNeeded()
            tvStatus.text = "Please allow Location permission, then tap Start Sensing."
            return
        }

        zBuffer.clear()
        gyroBuffer.clear()
        isSensing = true
        btnToggle.text = "Stop Sensing"
        tvStatus.text = "Sensing 50Hz road data..."

        linearAccel?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
        gyroscope?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }

        try {
            locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this)
            locationManager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 1000L, 0f, this)
            val lastGps = locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                ?: locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
            lastGps?.let {
                currentLat = it.latitude
                currentLng = it.longitude
            }
        } catch (_: SecurityException) {
        }

        handler.postDelayed(hazardPollRunnable, 4000L)
    }

    private fun stopSensing() {
        isSensing = false
        btnToggle.text = "Start Sensing"
        sensorManager.unregisterListener(this)
        locationManager.removeUpdates(this)
        handler.removeCallbacks(hazardPollRunnable)
        tvStatus.text = "Stopped. Ready to sense."
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (!isSensing) return

        when (event.sensor.type) {
            Sensor.TYPE_LINEAR_ACCELERATION -> {
                latestZ = event.values[2].toDouble()
                zBuffer.add(latestZ)
                gyroBuffer.add(latestRoll)

                val now = System.currentTimeMillis()
                if (now - lastUiUpdateMs >= 100L) {
                    lastUiUpdateMs = now
                    val zText = String.format(Locale.US, "%.2f", latestZ)
                    val rText = String.format(Locale.US, "%.2f", latestRoll)
                    runOnUiThread {
                        tvTelemetry.text = "50Hz Live: Z = $zText m/s² | Roll = $rText rad/s"
                    }
                }

                if (zBuffer.size >= 100) {
                    val zWindow = zBuffer.toList()
                    val gWindow = gyroBuffer.toList()
                    zBuffer.clear()
                    gyroBuffer.clear()
                    sendWindowToServer(zWindow, gWindow)
                }
            }
            Sensor.TYPE_GYROSCOPE -> {
                latestRoll = event.values[0].toDouble()
            }
        }
    }

    private fun sendWindowToServer(zWindow: List<Double>, gWindow: List<Double>) {
        val baseUrl = etServerUrl.text.toString().trim().trimEnd('/')
        val deviceId = etDeviceId.text.toString().trim().ifEmpty { "Node-1-Basavaraj" }

        executor.execute {
            try {
                val payload = JSONObject().apply {
                    put("device_id", deviceId)
                    put("lat", currentLat)
                    put("lng", currentLng)
                    put("speed_kmh", currentSpeedKmh.toDouble())
                    put("z_accel", JSONArray(zWindow))
                    put("gyro_roll", JSONArray(gWindow))
                    put("timestamp", System.currentTimeMillis() / 1000L)
                }

                val conn = (URL("$baseUrl/api/sensor-window").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    setRequestProperty("Content-Type", "application/json")
                    connectTimeout = 5000
                    readTimeout = 5000
                    doOutput = true
                }

                OutputStreamWriter(conn.outputStream).use { it.write(payload.toString()) }

                val code = conn.responseCode
                val responseText = if (code in 200..299) {
                    conn.inputStream.bufferedReader().readText()
                } else {
                    conn.errorStream?.bufferedReader()?.readText() ?: "HTTP $code"
                }
                conn.disconnect()

                runOnUiThread {
                    if (code in 200..299) {
                        val json = JSONObject(responseText)
                        val detected = json.optString("hazard_type", json.optString("type", "none"))
                        val severity = json.optDouble("severity", 0.0)
                        tvStatus.text = "[$deviceId] Sent! Detected: $detected (Severity: $severity)\nGPS: $currentLat, $currentLng"
                    } else {
                        tvStatus.text = "Server error ($code): $responseText"
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    tvStatus.text = "Upload error: ${e.message}"
                }
            }
        }
    }

    private fun pollNearbyHazards() {
        val baseUrl = etServerUrl.text.toString().trim().trimEnd('/')
        executor.execute {
            try {
                val conn = (URL("$baseUrl/api/hazards").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 5000
                    readTimeout = 5000
                }
                if (conn.responseCode in 200..299) {
                    val body = conn.inputStream.bufferedReader().readText().trim()
                    conn.disconnect()

                    val hazardsArray = if (body.startsWith("[")) {
                        JSONArray(body)
                    } else {
                        JSONObject(body).optJSONArray("hazards") ?: JSONArray()
                    }

                    for (i in 0 until hazardsArray.length()) {
                        val item = hazardsArray.getJSONObject(i)
                        val hLat = item.optDouble("lat", 0.0)
                        val hLng = item.optDouble("lng", 0.0)
                        val hType = item.optString("hazard_type", item.optString("type", "road hazard"))
                        val distMeters = haversineMeters(currentLat, currentLng, hLat, hLng)

                        if (distMeters <= 60.0 && hType != "normal" && hType != "none") {
                            val now = System.currentTimeMillis()
                            if (now - lastAlertTimeMs > 15000L) {
                                lastAlertTimeMs = now
                                speakWarning("Caution, $hType ahead")
                            }
                            break
                        }
                    }
                } else {
                    conn.disconnect()
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2).pow(2) +
                cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2).pow(2)
        return 2 * r * atan2(sqrt(a), sqrt(1 - a))
    }

    private fun speakWarning(message: String) {
        if (ttsReady) {
            runOnUiThread {
                tts.speak(message, TextToSpeech.QUEUE_FLUSH, null, "roadpulse_alert")
            }
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts.language = Locale.US
            ttsReady = true
        }
    }

    override fun onLocationChanged(location: Location) {
        currentLat = location.latitude
        currentLng = location.longitude
        currentSpeedKmh = location.speed * 3.6f
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onDestroy() {
        stopSensing()
        tts.shutdown()
        executor.shutdownNow()
        super.onDestroy()
    }
}
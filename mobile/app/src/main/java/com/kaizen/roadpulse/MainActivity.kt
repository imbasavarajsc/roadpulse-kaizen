package com.kaizen.roadpulse

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

class MainActivity : AppCompatActivity(), SensorEventListener, LocationListener {

    private lateinit var sensorManager: SensorManager
    private lateinit var locationManager: LocationManager
    private lateinit var tts: TextToSpeech
    private lateinit var etUrl: EditText
    private lateinit var btnToggle: Button
    private lateinit var tvStatus: TextView

    private var isSensing = false
    private var currentLat = 12.3365
    private var currentLng = 76.6188
    private var currentSpeedKmh = 25.0f
    private var lastGyroRoll = 0.0f
    private var lastSentTime = 0L

    private val zBuffer = ArrayList<Float>()
    private val rollBuffer = ArrayList<Float>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        etUrl = findViewById(R.id.etServerUrl)
        btnToggle = findViewById(R.id.btnToggle)
        tvStatus = findViewById(R.id.tvStatus)

        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) tts.language = Locale.US
        }

        ActivityCompat.requestPermissions(
            this,
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
            101
        )

        btnToggle.setOnClickListener {
            if (isSensing) stopSensing() else startSensing()
        }
    }

    private fun startSensing() {
        isSensing = true
        btnToggle.text = "Stop Sensing"
        zBuffer.clear()
        rollBuffer.clear()

        sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
        sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 1f, this)
        }
        tvStatus.text = "Sensing live (50Hz)... Shake phone to test!"
    }

    private fun stopSensing() {
        isSensing = false
        btnToggle.text = "Start Sensing"
        sensorManager.unregisterListener(this)
        locationManager.removeUpdates(this)
        tvStatus.text = "Stopped."
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (!isSensing) return
        if (event.sensor.type == Sensor.TYPE_GYROSCOPE) {
            lastGyroRoll = event.values[1]
            return
        }
        if (event.sensor.type == Sensor.TYPE_LINEAR_ACCELERATION) {
            val z = event.values[2]
            zBuffer.add(z)
            rollBuffer.add(lastGyroRoll)
            if (zBuffer.size > 60) {
                zBuffer.removeAt(0)
                rollBuffer.removeAt(0)
            }

            val now = System.currentTimeMillis()
            if (kotlin.math.abs(z) > 2.2f && zBuffer.size >= 20 && now - lastSentTime > 2000L) {
                lastSentTime = now
                sendWindow(ArrayList(zBuffer), ArrayList(rollBuffer))
            }
        }
    }

    private fun sendWindow(zList: List<Float>, rList: List<Float>) {
        val baseUrl = etUrl.text.toString().trim().trimEnd('/')
        Thread {
            try {
                val payload = JSONObject().apply {
                    put("device_id", "kaizen_phone_1")
                    put("lat", currentLat)
                    put("lng", currentLng)
                    put("speed_kmh", currentSpeedKmh)
                    put("z_accel", JSONArray(zList))
                    put("gyro_roll", JSONArray(rList))
                    put("timestamp", System.currentTimeMillis() / 1000)
                }
                val conn = (URL("$baseUrl/api/sensor-window").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    setRequestProperty("Content-Type", "application/json")
                    doOutput = true
                    connectTimeout = 3000
                }
                OutputStreamWriter(conn.outputStream).use { it.write(payload.toString()) }
                val response = conn.inputStream.bufferedReader().readText()
                val resJson = JSONObject(response)
                val label = resJson.optString("classified_as", "unknown")
                val sev = resJson.optDouble("severity", 0.0)

                runOnUiThread {
                    tvStatus.text = "Sent! Detected: $label (Severity: $sev)\nGPS: $currentLat, $currentLng"
                    if (label == "pothole") {
                        tts.speak("Pothole detected ahead", TextToSpeech.QUEUE_FLUSH, null, null)
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { tvStatus.text = "Upload error: ${e.message}" }
            }
        }.start()
    }

    override fun onLocationChanged(location: Location) {
        currentLat = location.latitude
        currentLng = location.longitude
        currentSpeedKmh = location.speed * 3.6f
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
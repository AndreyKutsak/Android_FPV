package boxer.fpv

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Handler
import android.os.HandlerThread
import org.json.JSONObject

/** GPS, orientation and battery of the phone, in the form the PC expects. */
class Sensors(private val context: Context, private val turn: Int, private val gpsAllowed: Boolean) {
    private val thread = HandlerThread("sensors").apply { start() }
    private val handler = Handler(thread.looper)
    private val sensors = context.getSystemService(SensorManager::class.java)
    private val locations = context.getSystemService(LocationManager::class.java)

    @Volatile private var fix: Location? = null
    @Volatile private var fixAt = 0.0
    @Volatile private var startAltitude: Double? = null
    @Volatile private var attitude: Attitude? = null
    @Volatile private var battery: JSONObject? = null

    private val onRotation = object : SensorEventListener {
        private val matrix = FloatArray(9)
        override fun onSensorChanged(event: SensorEvent) {
            SensorManager.getRotationMatrixFromVector(matrix, event.values)
            attitude = cameraAttitude(matrix, turn)
        }
        override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) {}
    }

    private val onLocation = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            fix = location
            fixAt = nowMs()
            // Height is shown from the start point; GPS height above sea level is off by tens of metres
            if (startAltitude == null && location.hasAltitude() && location.accuracy <= 20) startAltitude = location.altitude
        }
        override fun onProviderDisabled(provider: String) { fix = null }
        override fun onProviderEnabled(provider: String) {}
    }

    init {
        sensors.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)?.let {
            sensors.registerListener(onRotation, it, SensorManager.SENSOR_DELAY_GAME, handler)
        }
        if (gpsAllowed) startGps()
        readBattery()
    }

    @SuppressLint("MissingPermission")
    private fun startGps() = locations.requestLocationUpdates(LocationManager.GPS_PROVIDER, 0L, 0f, onLocation, thread.looper)

    private fun readBattery() {
        context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.let {
            battery = JSONObject()
                .put("pct", it.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) * 100 / it.getIntExtra(BatteryManager.EXTRA_SCALE, 100))
                .put("charging", it.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0)
        }
        handler.postDelayed(::readBattery, 5000)
    }

    fun close() {
        sensors.unregisterListener(onRotation)
        locations.removeUpdates(onLocation)
        thread.quit()
    }

    /** Text for the phone's screen and whether it needs attention. */
    fun gpsState(): Pair<String, Boolean> {
        val fix = fix
        return when {
            !gpsAllowed -> "немає дозволу на точне місце" to true
            fix != null -> "точність ${Math.round(fix.accuracy)} м" to false
            !locations.isProviderEnabled(LocationManager.GPS_PROVIDER) -> "вимкнений у налаштуваннях телефона" to true
            else -> "шукає супутники" to false
        }
    }

    fun addTo(report: JSONObject) {
        report.put("battery", battery)
        attitude?.let {
            report.put("attitude", JSONObject().put("heading", it.heading).put("pitch", it.pitch).put("roll", it.roll))
        }
        fix?.let {
            val height = startAltitude?.let { start -> if (it.hasAltitude()) it.altitude - start else null }
            report.put("gps", JSONObject()
                .put("lat", it.latitude).put("lon", it.longitude).put("accuracy", it.accuracy.toDouble())
                .put("kmh", if (it.hasSpeed()) it.speed * 3.6 else null)
                .put("height", height)
                .put("age", nowMs() - fixAt))
        }
    }
}

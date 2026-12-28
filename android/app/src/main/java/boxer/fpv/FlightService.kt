package boxer.fpv

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Everything that must go on in flight: camera, link to the PC, ESP32 and sensors.
 * A foreground service, so it keeps running with the screen off or another app on top.
 */
class FlightService : Service() {
    private val gate = CommandGate()
    private val reporter = Executors.newSingleThreadScheduledExecutor()
    private val commands = AtomicInteger()
    private var commandsAt = 0.0
    private var reports = 0
    private var route = Route.WIFI
    private lateinit var esp: EspUsb
    private lateinit var camera: Camera
    private lateinit var sensors: Sensors
    private lateinit var pc: PcLink
    private lateinit var power: PowerManager
    private lateinit var wakeLock: PowerManager.WakeLock
    private val wifiLocks = mutableListOf<WifiManager.WifiLock>()

    lateinit var rtc: Rtc
        private set
    lateinit var trust: PcTrust
        private set
    var turn = 0
        private set
    @Volatile private var commandRate = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (current != null || intent == null) return START_NOT_STICKY
        val gpsAllowed = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        showNotification(gpsAllowed)

        turn = intent.getIntExtra(TURN, 0)
        val quality = Quality.entries[intent.getIntExtra(QUALITY, 0)]
        route = Route.entries[intent.getIntExtra(ROUTE, 0)]
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val device = prefs.getString("device", null)
            ?: UUID.randomUUID().toString().also { prefs.edit().putString("device", it).apply() }

        stayAwake()
        if (route == Route.WIFI) useWifi() // Tailscale works on top of whatever network Android has chosen
        rtc = Rtc(applicationContext)
        trust = PcTrust(prefs)
        camera = Camera(this, rtc.egl.eglBaseContext, quality, turn, rtc.source.capturerObserver)
        sensors = Sensors(this, turn, gpsAllowed)
        esp = EspUsb(this) { pc.send(it, binary = true) }
        pc = PcLink(rtc, quality, route, hostFrom(intent.getStringExtra(ADDRESS).orEmpty()), device, trust, gate::reset, ::onCommand)
        reporter.scheduleWithFixedDelay(::report, 0, 50, TimeUnit.MILLISECONDS)
        current = this
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (current === this) {
            current = null
            reporter.shutdownNow()
            reporter.awaitTermination(1, TimeUnit.SECONDS) // it uses everything closed below
            esp.close()
            sensors.close()
            camera.close() // before rtc: its frames go there
            pc.close()
            rtc.close()
            if (route == Route.WIFI) {
                connectivity.unregisterNetworkCallback(onWifi)
                connectivity.bindProcessToNetwork(null)
            }
            wifiLocks.forEach { it.release() }
            wakeLock.release()
        }
        super.onDestroy()
    }

    private fun onCommand(packet: ByteArray) {
        val bytes = gate.open(packet, nowMs()) ?: return
        if (bytes.size > STAMP_SIZE) commands.incrementAndGet() // a bare stamp only measures the delay
        esp.write(bytes)
    }

    private fun report() {
        try {
            val now = nowMs()
            if (now - commandsAt >= 1000) {
                commandRate = commands.getAndSet(0)
                commandsAt = now
            }
            val rx = gate.received
            val report = JSONObject()
                .put("n", ++reports)
                .put("rx", JSONObject().put("last", rx.last).put("count", rx.count).put("late", rx.late)
                    .put("outages", rx.outages).put("outageMs", rx.outageMs))
                .put("usb", if (esp.isOpen) "open" else if (esp.problem != null) "error" else "none")
                .put("screen", power.isInteractive)
                .put("videoWork", pc.videoWork)
            sensors.addTo(report)
            pc.ping?.let { (sent, arrived) ->
                report.put("echo", JSONObject().put("t", sent).put("arrived", arrived).put("answered", nowMs()))
            }
            pc.send(report.toString().toByteArray(), binary = false)
        } catch (e: Exception) { // an exception would silently stop the schedule
            Log.w("FlightService", e)
        }
    }

    // ── For the screen: text and whether it needs attention ─────────────────
    fun cameraState() = camera.state to !camera.isWorking
    fun gpsState() = sensors.gpsState()
    fun pcState(): Pair<String, Boolean> {
        if (!pc.isLinked) return (if (route == Route.INTERNET && !isVpnOn()) "увімкни Tailscale на цьому телефоні" else pc.state) to true
        val quality = when (pc.grade) { "bad" -> "зв'язок поганий"; "weak" -> "зв'язок слабкий"; else -> "на зв'язку" }
        return "$quality, ${if (commandRate > 0) "$commandRate команд/с" else "команд немає"}" to (pc.grade == "bad")
    }
    private fun isVpnOn() = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
        ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
    fun espState() = when {
        !esp.isOpen -> (esp.problem ?: "не під'єднано") to true
        !esp.isTalking -> "кабель є, але плата мовчить: перевір прошивку" to true
        else -> "під'єднано" to false
    }

    // ── Staying alive ───────────────────────────────────────────────────────
    private fun showNotification(gpsAllowed: Boolean) {
        val channel = NotificationChannel("flight", "Політ", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, channel.id)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle("Boxer FPV працює")
            .setContentText("Відео і команди йдуть, навіть коли екран вимкнено")
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        if (gpsAllowed) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        if (Build.VERSION.SDK_INT >= 30) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        startForeground(1, notification, types)
    }

    private fun stayAwake() {
        power = getSystemService(PowerManager::class.java)
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "boxer:flight").apply { acquire() }
        val wifi = applicationContext.getSystemService(WifiManager::class.java)
        val modes = mutableListOf(WifiManager.WIFI_MODE_FULL_LOW_LATENCY) // works only with the screen on
        @Suppress("DEPRECATION")
        if (Build.VERSION.SDK_INT < 34) modes += WifiManager.WIFI_MODE_FULL_HIGH_PERF // with the screen off, too
        modes.mapTo(wifiLocks) { mode -> wifi.createWifiLock(mode, "boxer:$mode").apply { acquire() } }
    }

    // Wi-Fi in a field has no internet, and Android would send our traffic over mobile data
    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java) }
    private val onWifi = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { connectivity.bindProcessToNetwork(network) }
        override fun onLost(network: Network) { connectivity.bindProcessToNetwork(null) }
    }
    private fun useWifi() = connectivity.requestNetwork(
        NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), onWifi)

    companion object {
        const val PREFS = "boxer"
        const val ADDRESS = "address"
        const val QUALITY = "quality"
        const val ROUTE = "route"
        const val TURN = "turn"
        private const val STAMP_SIZE = 8

        /** The running service; used from the main thread. */
        var current: FlightService? = null
            private set
    }
}

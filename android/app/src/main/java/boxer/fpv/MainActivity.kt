package boxer.fpv

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer

/** Starts and shows the flight; the work itself is in FlightService. */
class MainActivity : Activity() {
    private val content by lazy { findViewById<LinearLayout>(R.id.content) }
    private val previewFrame by lazy { findViewById<FrameLayout>(R.id.previewFrame) }
    private val curtain by lazy { findViewById<TextView>(R.id.curtain) }
    private val address by lazy { findViewById<EditText>(R.id.address) }
    private val routes by lazy { findViewById<Spinner>(R.id.route) }
    private val quality by lazy { findViewById<Spinner>(R.id.quality) }
    private val prefs by lazy { getSharedPreferences(FlightService.PREFS, MODE_PRIVATE) }

    private var preview: SurfaceViewRenderer? = null
    private var visible = false
    private var route = Route.WIFI
    private var dark = false

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(R.layout.main)
        arrange(resources.configuration)
        routes.adapter = choices(Route.entries.map { it.label })
        quality.adapter = choices(Quality.entries.map { it.label })
        route = Route.entries.getOrElse(prefs.getInt("route", 0)) { Route.WIFI }
        routes.setSelection(route.ordinal)
        routes.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = choose(Route.entries[position])
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        showSettings()

        button(R.id.start) { askAndStart() }
        button(R.id.dark) { setDark(true) }
        button(R.id.forget) { FlightService.current?.trust?.acceptRefused() }
        button(R.id.stop) {
            AlertDialog.Builder(this)
                .setMessage("Зупинити? Відео і команди до дрона перервуться.")
                .setPositiveButton("Зупинити") { _, _ -> stop() }
                .setNegativeButton("Залишити", null)
                .show()
        }
        listenForDoubleTap()
    }

    private fun choices(labels: List<String>) = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)

    // ── Settings: each way to the PC keeps its own address and quality ──────
    private fun key(name: String) = if (route == Route.WIFI) name else "$name.internet"

    private fun saveSettings() = prefs.edit()
        .putInt("route", route.ordinal)
        .putString(key("address"), address.text.toString())
        .putInt(key("quality"), quality.selectedItemPosition)
        .apply()

    private fun showSettings() {
        val internet = route == Route.INTERNET
        address.setText(prefs.getString(key("address"), ""))
        address.error = null
        address.setHint(if (internet) R.string.address_internet else R.string.address_wifi)
        show(R.id.internetNote, internet)
        // Mobile networks rarely carry more than the lightest video without delays
        val usual = if (internet) Quality.WEAK else Quality.SMOOTH
        quality.setSelection(prefs.getInt(key("quality"), usual.ordinal).coerceIn(Quality.entries.indices))
    }

    private fun choose(next: Route) {
        if (next == route) return
        saveSettings()
        route = next
        showSettings()
    }

    private fun button(id: Int, action: () -> Unit) = findViewById<Button>(id).setOnClickListener { action() }

    override fun onConfigurationChanged(config: Configuration) {
        super.onConfigurationChanged(config)
        arrange(config)
    }

    /** Preview above the panel in portrait, beside it in landscape. */
    private fun arrange(config: Configuration) {
        val wide = config.orientation == Configuration.ORIENTATION_LANDSCAPE
        content.orientation = if (wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        val fill = ViewGroup.LayoutParams.MATCH_PARENT
        previewFrame.layoutParams = LinearLayout.LayoutParams(if (wide) 0 else fill, if (wide) fill else 0, 1f)
        findViewById<View>(R.id.panel).layoutParams =
            if (wide) LinearLayout.LayoutParams(0, fill, 1f) else LinearLayout.LayoutParams(fill, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    // ── Start and stop ──────────────────────────────────────────────────────
    private fun askAndStart() {
        if (route == Route.INTERNET && hostFrom(address.text.toString()) == null) {
            address.error = getString(R.string.address_needed)
            address.requestFocus()
            return
        }
        val wanted = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33) wanted += Manifest.permission.POST_NOTIFICATIONS
        if (wanted.all(::allowed)) start() else requestPermissions(wanted.toTypedArray(), 1)
    }

    private fun allowed(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (allowed(Manifest.permission.CAMERA)) start()
        show(R.id.notice, !allowed(Manifest.permission.CAMERA))
    }

    private fun start() {
        saveSettings()
        @Suppress("DEPRECATION")
        val turn = windowManager.defaultDisplay.rotation * 90
        startForegroundService(Intent(this, FlightService::class.java)
            .putExtra(FlightService.ADDRESS, address.text.toString())
            .putExtra(FlightService.ROUTE, route.ordinal)
            .putExtra(FlightService.QUALITY, quality.selectedItemPosition)
            .putExtra(FlightService.TURN, turn))
    }

    private fun stop() {
        setDark(false)
        hidePreview() // before the service releases the video it shows
        stopService(Intent(this, FlightService::class.java))
    }

    // ── Refreshing the screen ───────────────────────────────────────────────
    override fun onStart() { super.onStart(); visible = true; refresh() }
    override fun onStop() { visible = false; hidePreview(); super.onStop() }

    private val tick = Runnable { refresh() }

    private fun refresh() {
        content.removeCallbacks(tick)
        if (!visible) return
        val flight = FlightService.current
        val running = flight != null

        show(R.id.settings, !running)
        show(R.id.status, running)
        show(R.id.previewFrame, running)
        show(R.id.start, !running)
        show(R.id.dark, running)
        show(R.id.stop, running)
        show(R.id.forget, flight?.trust?.refused != null)
        if (flight != null) {
            line(R.id.camera, flight.cameraState())
            line(R.id.pc, flight.pcState())
            line(R.id.esp, flight.espState())
            line(R.id.gps, flight.gpsState())
        }

        // Keep the screen as mounted while flying
        requestedOrientation = when (flight?.turn) {
            null -> ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
            90 -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            180 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
            270 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
            else -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        val keepOn = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        if (running) window.addFlags(keepOn) else window.clearFlags(keepOn)
        if (flight != null && !dark) showPreview(flight.rtc) else hidePreview()

        content.postDelayed(tick, 250)
    }

    private fun show(id: Int, on: Boolean) { findViewById<View>(id).visibility = if (on) View.VISIBLE else View.GONE }

    private fun line(id: Int, value: Pair<String, Boolean>) = findViewById<TextView>(id).run {
        text = value.first
        setTextColor(getColor(if (value.second) R.color.alarm else R.color.ink))
    }

    private fun showPreview(rtc: Rtc) {
        if (preview != null) return
        preview = SurfaceViewRenderer(this).also {
            it.init(rtc.egl.eglBaseContext, null)
            it.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
            previewFrame.addView(it)
            rtc.track.addSink(it)
        }
    }

    private fun hidePreview() {
        val old = preview ?: return
        preview = null
        FlightService.current?.rtc?.track?.removeSink(old)
        old.release()
        previewFrame.removeView(old)
    }

    // ── Black screen: saves the battery while Wi-Fi stays in its fast mode,
    //    which Android 14+ allows only with the screen on ──────────────────────
    private fun setDark(on: Boolean) {
        dark = on
        curtain.visibility = if (on) View.VISIBLE else View.GONE
        curtain.setText(R.string.wake_hint)
        if (on) curtain.postDelayed({ curtain.text = "" }, 4000)
        window.attributes = window.attributes.apply {
            screenBrightness = if (on) WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_OFF else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
        if (Build.VERSION.SDK_INT >= 30) window.insetsController?.run {
            systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (on) hide(WindowInsets.Type.systemBars()) else show(WindowInsets.Type.systemBars())
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun listenForDoubleTap() {
        val taps = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onDoubleTap(e: MotionEvent): Boolean { setDark(false); return true }
        })
        curtain.setOnTouchListener { _, event -> taps.onTouchEvent(event); true }
    }
}

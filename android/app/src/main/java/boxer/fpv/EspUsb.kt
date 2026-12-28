package boxer.fpv

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import com.hoho.android.usbserial.driver.UsbSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import com.hoho.android.usbserial.util.SerialInputOutputManager
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

private const val USB_BAUD = 460800 // same value in esp32/src/main.cpp
private const val WRITE_TIMEOUT_MS = 100
private const val RETRY_MS = 200L

/** ESP32 on the OTG cable. Connects by itself and reconnects after a failure. */
class EspUsb(private val context: Context, private val onBytes: (ByteArray) -> Unit) {
    private val manager = context.getSystemService(UsbManager::class.java)
    private val next = ArrayBlockingQueue<ByteArray>(1)
    private val keeper = Executors.newSingleThreadScheduledExecutor()
    private val writer = thread(name = "esp-write", priority = Thread.MAX_PRIORITY) { writeLoop() }

    @Volatile private var port: UsbSerialPort? = null
    private var reader: SerialInputOutputManager? = null
    @Volatile private var heardAt = Double.NEGATIVE_INFINITY
    @Volatile var problem: String? = null
        private set

    val isOpen get() = port != null
    val isTalking get() = nowMs() - heardAt < 1000

    init {
        keeper.scheduleWithFixedDelay({
            try { keep() } catch (e: Exception) { problem = e.message ?: "помилка USB" }
        }, 0, RETRY_MS, TimeUnit.MILLISECONDS)
    }

    /** Never blocks. A newer command replaces one still waiting. */
    fun write(bytes: ByteArray) {
        next.poll()
        next.offer(bytes)
    }

    fun close() {
        keeper.shutdownNow()
        writer.interrupt()
        port?.let { drop(it, null) }
    }

    private fun writeLoop() {
        try {
            while (true) {
                val bytes = next.take()
                val target = port ?: continue
                try { target.write(bytes, WRITE_TIMEOUT_MS) } catch (e: Exception) { drop(target, e) }
            }
        } catch (_: InterruptedException) { /* closed */ }
    }

    // ── Connecting ──────────────────────────────────────────────────────────
    private var seen: UsbDevice? = null
    private var seenAt = 0.0
    private var asked = false

    private fun keep() {
        if (port != null) return
        val driver = UsbSerialProber.getDefaultProber().findAllDrivers(manager).firstOrNull()
        if (driver == null) {
            seen = null
            problem = null
            return
        }
        if (driver.device.deviceName != seen?.deviceName) {
            seen = driver.device
            seenAt = nowMs()
            asked = false
        }
        if (manager.hasPermission(driver.device)) return open(driver)

        problem = "дозволь додатку доступ до USB"
        // Android offers the app on its own when the cable is plugged in; ask only if that did not help
        if (!asked && nowMs() - seenAt > 1500) {
            asked = true
            val reply = Intent("boxer.fpv.USB").setPackage(context.packageName)
            manager.requestPermission(driver.device, PendingIntent.getBroadcast(context, 0, reply, PendingIntent.FLAG_MUTABLE))
        }
    }

    private fun open(driver: UsbSerialDriver) {
        val connection = manager.openDevice(driver.device)
        if (connection == null) { problem = "не вдалося відкрити USB"; return }
        val opened = driver.ports[0]
        try {
            opened.open(connection)
            opened.setParameters(USB_BAUD, UsbSerialPort.DATABITS_8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
            // Both off: together these lines reset an ESP32 DevKit
            opened.setDTR(false)
            opened.setRTS(false)
        } catch (e: Exception) {
            problem = e.message ?: "не вдалося відкрити USB"
            try { opened.close() } catch (_: Exception) { }
            connection.close()
            return
        }
        next.clear()
        synchronized(this) {
            port = opened
            problem = null
            reader = SerialInputOutputManager(opened, object : SerialInputOutputManager.Listener {
                override fun onNewData(data: ByteArray) { heardAt = nowMs(); onBytes(data) }
                override fun onRunError(e: Exception) = drop(opened, e)
            }).apply { start() }
        }
    }

    private fun drop(failed: UsbSerialPort, cause: Exception?) {
        synchronized(this) {
            if (port !== failed) return
            port = null
            heardAt = Double.NEGATIVE_INFINITY
            problem = cause?.let { it.message ?: "збій USB" }
            reader?.stop()
            reader = null
        }
        try { failed.close() } catch (_: Exception) { /* the cable is already out */ }
    }
}

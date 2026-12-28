package boxer.fpv

import android.os.SystemClock
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Steady clock in ms: it never jumps and keeps running with the screen off. */
fun nowMs() = SystemClock.elapsedRealtimeNanos() / 1e6

/**
 * What has come from the PC since the link was set up: the highest number, how many packets,
 * how many of them too late, and the silences between them. The PC makes the link quality of it.
 */
data class Received(val last: Long = 0, val count: Long = 0, val late: Long = 0, val outages: Int = 0, val outageMs: Double = 0.0)

/**
 * Lets through only fresh commands from the PC. Old ones are dropped, never queued:
 * silence makes the flight controller run its failsafe, while a burst of outdated
 * stick positions would fly the drone.
 */
class CommandGate(private val maxDelayMs: Double = 250.0) {
    private var lastSequence = 0L
    private var bestOffset = Double.POSITIVE_INFINITY
    private var lastAt = Double.NaN
    private var heardAt = Double.NaN

    @get:Synchronized var received = Received()
        private set

    @Synchronized
    fun reset() {
        received = Received()
        heardAt = Double.NaN
        lastSequence = 0
        bestOffset = Double.POSITIVE_INFINITY
        lastAt = Double.NaN
    }

    /** Packet: [sequence u32][time f64][bytes for the ESP32], little-endian. Returns the bytes or null. */
    @Synchronized
    fun open(packet: ByteArray, now: Double): ByteArray? {
        if (packet.size <= HEADER) return null
        val header = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN)
        val sequence = header.getInt(0).toLong() and 0xffffffffL
        count(sequence, now)
        if (sequence <= lastSequence) return null
        lastSequence = sequence

        // The clocks differ, so compare with the fastest delivery seen. The reference
        // creeps up slowly to follow the clocks drifting apart.
        val offset = now - header.getDouble(4)
        if (!lastAt.isNaN()) bestOffset += (now - lastAt) * 0.0005
        lastAt = now
        bestOffset = minOf(bestOffset, offset)
        if (offset - bestOffset > maxDelayMs) {
            received = received.copy(late = received.late + 1)
            return null
        }
        return packet.copyOfRange(HEADER, packet.size)
    }

    private fun count(sequence: Long, now: Double) {
        val gap = now - heardAt // NaN for the first packet: not an outage
        heardAt = now
        received = received.copy(last = maxOf(received.last, sequence), count = received.count + 1)
        if (gap > OUTAGE_MS) received = received.copy(outages = received.outages + 1, outageMs = received.outageMs + gap)
    }

    private companion object {
        const val HEADER = 12
        const val OUTAGE_MS = 300.0 // same value in lib/link-quality.js
    }
}

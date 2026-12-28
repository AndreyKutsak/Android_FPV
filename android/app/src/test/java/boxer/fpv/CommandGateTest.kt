package boxer.fpv

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class CommandGateTest {
    private val gate = CommandGate()
    private val payload = byteArrayOf(1, 2, 3)

    // The PC clock is 5000 ms behind the phone's
    private fun send(sequence: Int, sentAt: Double, delay: Double): ByteArray? {
        val packet = ByteBuffer.allocate(12 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(sequence).putDouble(sentAt).put(payload).array()
        return gate.open(packet, sentAt + 5000 + delay)
    }

    @Test fun `fresh commands pass unchanged`() = assertArrayEquals(payload, send(1, 0.0, 5.0))

    @Test fun `a small delay passes, a big one does not, then flying goes on`() {
        assertNotNull(send(1, 0.0, 5.0))
        assertNotNull(send(2, 10.0, 105.0))
        assertNull(send(3, 20.0, 405.0))
        assertNotNull(send(4, 500.0, 6.0))
    }

    @Test fun `repeated and overtaken commands are dropped`() {
        assertNotNull(send(5, 0.0, 5.0))
        assertNull(send(5, 0.0, 6.0))
        assertNull(send(4, 0.0, 7.0))
    }

    @Test fun `clocks drifting apart for an hour do not block commands`() {
        for (i in 1..3600) {
            val sent = i * 1000.0
            assertNotNull("second $i", send(i, sent, 5.0 + sent * 100e-6)) // 100 ppm = 360 ms in an hour
        }
    }

    @Test fun `a restarted server counts from one again`() {
        assertNotNull(send(1000, 0.0, 5.0))
        gate.reset()
        assertNotNull(send(1, 0.0, 5.0))
    }

    @Test fun `the PC learns what was lost, late and how long it was silent`() {
        send(1, 0.0, 5.0)
        send(2, 50.0, 5.0)
        send(5, 200.0, 5.0)  // 3 and 4 are lost
        send(4, 150.0, 60.0) // no, 4 was only overtaken
        send(6, 250.0, 455.0) // late, and 495 ms after the one before it
        assertEquals(Received(last = 6, count = 5, late = 1, outages = 1, outageMs = 495.0), gate.received)
        gate.reset()
        assertEquals(Received(), gate.received)
    }

    @Test fun `packets without content are ignored`() = assertNull(gate.open(ByteArray(12), 0.0))
}

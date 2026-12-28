package boxer.fpv

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class AttitudeTest {
    private operator fun DoubleArray.times(k: Double) = DoubleArray(3) { this[it] * k }
    private operator fun DoubleArray.plus(o: DoubleArray) = DoubleArray(3) { this[it] + o[it] }

    /** Phone → earth matrix for a camera with this heading, pitch and roll and a phone mounted with [turn]. */
    private fun matrix(heading: Double, pitch: Double, roll: Double, turn: Int): FloatArray {
        val (h, p, r) = listOf(heading, pitch, roll).map(Math::toRadians)
        val forward = doubleArrayOf(sin(h) * cos(p), cos(h) * cos(p), sin(p))
        val levelRight = doubleArrayOf(cos(h), -sin(h), 0.0)
        val levelUp = doubleArrayOf(-sin(h) * sin(p), -cos(h) * sin(p), cos(p))
        val right = levelRight * cos(r) + levelUp * -sin(r) // banked right: right side goes down
        val up = levelUp * cos(r) + levelRight * sin(r)
        val t = Math.toRadians(turn.toDouble())
        val x = up * sin(t) + right * cos(t)
        val y = up * cos(t) + right * -sin(t)
        val z = forward * -1.0
        return FloatArray(9) { doubleArrayOf(x[it / 3], y[it / 3], z[it / 3])[it % 3].toFloat() }
    }

    @Test fun `every mounting gives the same attitude`() {
        for (turn in listOf(0, 90, 180, 270)) {
            for ((heading, pitch, roll) in listOf(Triple(0.0, 0.0, 0.0), Triple(90.0, 20.0, 30.0), Triple(225.0, -45.0, -60.0), Triple(359.0, 10.0, 170.0))) {
                val a = cameraAttitude(matrix(heading, pitch, roll, turn), turn)
                assertEquals("heading, turn $turn", 0.0, (a.heading - heading + 540) % 360 - 180, 0.01)
                assertEquals("pitch, turn $turn", pitch, a.pitch, 0.01)
                assertEquals("roll, turn $turn", roll, a.roll, 0.01)
            }
        }
    }

    @Test fun `upright phone facing north`() { // screen's right edge east, top edge up, screen facing south
        val a = cameraAttitude(floatArrayOf(1f, 0f, 0f, 0f, 0f, -1f, 0f, 1f, 0f), 0)
        assertEquals(0.0, a.heading, 0.01)
        assertEquals(0.0, a.pitch, 0.01)
        assertEquals(0.0, a.roll, 0.01)
    }
}

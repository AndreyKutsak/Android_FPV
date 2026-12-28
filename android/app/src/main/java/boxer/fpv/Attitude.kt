package boxer.fpv

import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/** Where the rear camera looks, in degrees. */
class Attitude(val heading: Double, val pitch: Double, val roll: Double)

/**
 * @param r 3×3 rotation matrix from SensorManager: phone → earth (east, north, up)
 * @param turn how the phone is mounted, as display rotation in degrees (0 portrait, 90 landscape)
 */
fun cameraAttitude(r: FloatArray, turn: Int): Attitude {
    fun toEarth(x: Double, y: Double, z: Double) = DoubleArray(3) { r[it * 3] * x + r[it * 3 + 1] * y + r[it * 3 + 2] * z }
    val angle = Math.toRadians(turn.toDouble())
    val forward = toEarth(0.0, 0.0, -1.0)
    val up = toEarth(sin(angle), cos(angle), 0.0)
    val right = toEarth(cos(angle), -sin(angle), 0.0)
    return Attitude(
        heading = (Math.toDegrees(atan2(forward[0], forward[1])) + 360) % 360,
        pitch = Math.toDegrees(asin(forward[2].coerceIn(-1.0, 1.0))),
        roll = Math.toDegrees(atan2(-right[2], up[2])),
    )
}

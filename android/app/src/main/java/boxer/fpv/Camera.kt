package boxer.fpv

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.util.Range
import android.view.Surface
import org.webrtc.CapturerObserver
import org.webrtc.EglBase
import org.webrtc.SurfaceTextureHelper
import org.webrtc.TextureBufferImpl
import org.webrtc.VideoFrame
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Rear camera → WebRTC. Written instead of WebRTC's own capturer to get the highest frame
 * rate and no digital stabilisation (it holds frames back), and to keep the picture the way
 * the phone was mounted at the start: otherwise it would flip when the phone turns in flight.
 */
@SuppressLint("MissingPermission") // the service starts only after the camera is allowed
class Camera(
    context: Context,
    egl: EglBase.Context,
    private val quality: Quality,
    private val turn: Int,
    private val output: CapturerObserver,
) {
    private val manager = context.getSystemService(CameraManager::class.java)
    private val helper = SurfaceTextureHelper.create("camera", egl)
    private val handler = helper.handler // everything below runs on this thread

    private var device: CameraDevice? = null
    private var surface: Surface? = null
    private var closed = false
    private var opening = false
    private var openedAt = 0.0
    private var frameAt = 0.0
    private var frames = 0
    private var size = ""

    @Volatile var state = "запускається"
        private set
    @Volatile var isWorking = false
        private set

    init {
        output.onCapturerStarted(true)
        handler.post(::open)
        handler.postDelayed(::watch, 1000)
    }

    /** Returns once no more frames will reach `output`: after that it may be disposed. */
    fun close() {
        val done = CountDownLatch(1)
        handler.post {
            closed = true
            shut()
            output.onCapturerStopped()
            if (!opening) helper.dispose() // otherwise `opened` does it: the thread must live to close the camera
            done.countDown()
        }
        done.await(2, TimeUnit.SECONDS)
    }

    /** The system has answered to openCamera; false when the camera is no longer needed. */
    private fun opened(camera: CameraDevice): Boolean {
        opening = false
        if (!closed) return true
        camera.close()
        helper.dispose()
        return false
    }

    private fun open() {
        if (closed) return
        shut()
        openedAt = nowMs()
        try {
            val id = manager.cameraIdList.first {
                manager.getCameraCharacteristics(it)[CameraCharacteristics.LENS_FACING] == CameraMetadata.LENS_FACING_BACK
            }
            val about = manager.getCameraCharacteristics(id)
            val sizes = about[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]!!.getOutputSizes(SurfaceTexture::class.java)
            val best = sizes.minBy { abs(it.width - quality.width) + abs(it.height - quality.height) }
            size = "${best.width}×${best.height}"
            helper.setTextureSize(best.width, best.height)

            val sensor = about[CameraCharacteristics.SENSOR_ORIENTATION]!!
            val upright = Matrix().apply { // undo the sensor's own orientation, it goes into the frame's rotation
                preTranslate(0.5f, 0.5f)
                preRotate(-sensor.toFloat())
                preTranslate(-0.5f, -0.5f)
            }
            val rotation = (sensor - turn + 360) % 360
            helper.startListening { frame ->
                frames++
                frameAt = nowMs()
                val buffer = frame.buffer as TextureBufferImpl
                val turned = VideoFrame(buffer.applyTransformMatrix(upright, buffer.width, buffer.height), rotation, frame.timestampNs)
                output.onFrameCaptured(turned)
                turned.release()
            }

            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (!opened(camera)) return
                    device = camera
                    try { startSession(camera, about) } catch (e: Exception) { fail(e.message) }
                }
                override fun onDisconnected(camera: CameraDevice) {
                    if (!opened(camera)) return
                    camera.close()
                    fail("зайнята іншим додатком")
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    if (!opened(camera)) return
                    camera.close()
                    fail("помилка $error")
                }
            }, handler)
            opening = true // the answer comes later on this same thread
        } catch (e: Exception) {
            fail(e.message)
        }
    }

    private fun startSession(camera: CameraDevice, about: CameraCharacteristics) {
        val target = Surface(helper.surfaceTexture).also { surface = it }
        val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
            addTarget(target)
            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                pickFps(about[CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES]!!.toList(), quality.fps))
            set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
            val focus = about[CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES]
            if (focus?.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO) == true) {
                set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            }
        }.build()
        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                if (device !== camera) return
                try { session.setRepeatingRequest(request, null, handler) } catch (e: Exception) { fail(e.message) }
            }
            override fun onConfigureFailed(session: CameraCaptureSession) = fail("режим не підтримується")
        }
        val config = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, listOf(OutputConfiguration(target)), { handler.post(it) }, callback)
        config.sessionParameters = request
        camera.createCaptureSession(config)
    }

    private fun shut() {
        helper.stopListening()
        device?.close()
        device = null
        surface?.release()
        surface = null
        isWorking = false
    }

    private fun fail(reason: String?) {
        shut()
        state = reason ?: "не запустилася"
    }

    /** Once a second: counts the frame rate and restarts the camera when frames have stopped. */
    private fun watch() {
        if (closed) return
        val now = nowMs()
        if (frames > 0) {
            state = "$size, $frames кадрів/с"
            isWorking = true
        }
        frames = 0
        if (!opening && now - maxOf(frameAt, openedAt) > 2000) open()
        handler.postDelayed(::watch, 1000)
    }
}

/** The fastest range up to the wanted rate; of equals, the one that slows down least in the dark. */
fun pickFps(ranges: List<Range<Int>>, wanted: Int): Range<Int> =
    ranges.filter { it.upper <= wanted }.ifEmpty { ranges }
        .maxWith(compareBy({ it.upper }, { it.lower }))

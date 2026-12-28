package boxer.fpv

import android.content.Context
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpCapabilities

enum class Quality(val label: String, val width: Int, val height: Int, val fps: Int, val bitrate: Int) {
    SMOOTH("720p, 60 кадрів: найменша затримка", 1280, 720, 60, 6_000_000),
    WEAK("480p, 30 кадрів: для слабкого зв'язку", 640, 480, 30, 1_200_000),
    SHARP("1080p, 30 кадрів: чіткіше, але повільніше", 1920, 1080, 30, 8_000_000),
}

/** WebRTC engine with one video track that the camera feeds. */
class Rtc(context: Context) {
    val egl: EglBase = EglBase.create()
    private val factory: PeerConnectionFactory

    init {
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions())
        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, false))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .createPeerConnectionFactory()
    }

    val source = factory.createVideoSource(false)!!
    val track = factory.createVideoTrack("camera", source)!!

    fun connect(observer: PeerConnection.Observer): PeerConnection {
        val config = PeerConnection.RTCConfiguration(emptyList()).apply {
            tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.DISABLED
            // Find a new route when the phone changes network
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }
        return factory.createPeerConnection(config, observer)!!
    }

    /** H.264 first: phones encode it in hardware. */
    fun codecs(): List<RtpCapabilities.CodecCapability> =
        factory.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO).codecs
            .sortedBy { !it.mimeType.equals("video/H264", ignoreCase = true) }

    fun close() {
        track.dispose()
        source.dispose()
        factory.dispose()
        egl.release()
    }
}

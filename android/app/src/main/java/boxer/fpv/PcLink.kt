package boxer.fpv

import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import org.webrtc.AddIceObserver
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.Priority
import org.webrtc.RtpParameters
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext

/**
 * Two direct WebRTC links: commands and telemetry with the PC's server, video with its page.
 * The WebSocket only introduces the sides to each other. Messages: see server.js.
 */
class PcLink(
    private val rtc: Rtc,
    private val quality: Quality,
    private val route: Route,
    private val address: String?,
    private val device: String,
    private val trust: PcTrust,
    private val onNewControl: () -> Unit,
    private val onCommand: (ByteArray) -> Unit,
) {
    private val page = java.util.UUID.randomUUID().toString()
    private val work = Executors.newSingleThreadScheduledExecutor() // owns everything except `channel`
    private val client = OkHttpClient.Builder()
        .sslSocketFactory(SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }.socketFactory, trust)
        .hostnameVerifier { _, _ -> true } // the certificate itself is checked, the address may change
        .connectTimeout(if (route == Route.WIFI) 3 else 10, TimeUnit.SECONDS)
        .pingInterval(if (route == Route.WIFI) 3 else 5, TimeUnit.SECONDS)
        .build()

    private var socket: WebSocket? = null
    private var control: Peer? = null
    private var video: Peer? = null
    private var closed = false

    private val channelLock = Any()
    private var channel: DataChannel? = null

    /** Last ping from the PC and when it came: goes back with the next report to compare the clocks. */
    @Volatile var ping: Pair<Double, Double>? = null
        private set
    /** The PC's opinion of the link: "good", "weak", "bad" or "collecting". */
    @Volatile var grade: String? = null
        private set
    /** Time a frame spends on the phone being encoded and waiting to be sent, ms. */
    @Volatile var videoWork: Double? = null
        private set
    @Volatile var state = "шукаю комп'ютер"
        private set
    @Volatile var isLinked = false
        private set

    init {
        work.execute(::connect)
        work.scheduleWithFixedDelay({ quietly { measureVideo() } }, 1, 1, TimeUnit.SECONDS)
    }

    fun close() {
        work.execute {
            closed = true
            socket?.close(1000, null)
            closeControl()
            video?.pc?.dispose()
            client.dispatcher.executorService.shutdown()
        }
        work.shutdown()
        work.awaitTermination(3, TimeUnit.SECONDS)
    }

    fun send(bytes: ByteArray, binary: Boolean) = synchronized(channelLock) {
        val target = channel ?: return
        try {
            if (target.state() == DataChannel.State.OPEN && target.bufferedAmount() < 8192) {
                target.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), binary))
            }
        } catch (_: IllegalStateException) { /* has just closed */ }
    }

    private fun quietly(action: () -> Unit) {
        try { action() } catch (e: Exception) { Log.w("PcLink", e) }
    }

    /** From WebRTC and socket threads to ours. */
    private fun later(action: () -> Unit) {
        try { work.execute { if (!closed) quietly(action) } } catch (_: RejectedExecutionException) { /* closed */ }
    }

    // ── WebSocket ───────────────────────────────────────────────────────────
    private fun connect() {
        if (closed) return
        val request = try {
            val host = address ?: findPc()
            if (host == null) {
                state = "не видно в цій мережі, перевір Wi-Fi і сервер на ПК"
                return retry()
            }
            Request.Builder().url("wss://$host:$PORT").build()
        } catch (e: IllegalArgumentException) {
            state = "неправильна адреса"
            return retry()
        } catch (e: java.io.IOException) { // no network at all
            state = "немає мережі"
            return retry()
        }
        state = "з'єднуюся з ${request.url.host}"
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(JSONObject().put("type", "hello").put("role", "phone").put("device", device).put("page", page).toString())
                later { state = "на зв'язку" }
            }
            override fun onMessage(webSocket: WebSocket, text: String) = later { if (webSocket === socket) onSignal(JSONObject(text)) }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null); lost(webSocket, code) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = lost(webSocket, 0)
        })
    }

    private fun lost(old: WebSocket, code: Int) = later {
        if (old !== socket) return@later
        socket = null
        state = when {
            code == 4002 -> "зайнятий іншим телефоном"
            trust.refused != null -> "це інший комп'ютер, не той, що раніше"
            route == Route.INTERNET -> "не відповідає, перевір адресу і Tailscale на ПК"
            else -> "не відповідає"
        }
        retry()
    }

    private fun retry() { work.schedule(::connect, 1, TimeUnit.SECONDS) }

    // ── Setting up the links ────────────────────────────────────────────────
    private fun onSignal(message: JSONObject) {
        if (message.optString("type") != "signal") return
        val session = message.getLong("session")
        val sdp = message.optJSONObject("sdp")
        val isVideo = message.getString("link") == "video"
        when {
            isVideo && message.optBoolean("want") -> offerVideo(session)
            !isVideo && sdp != null -> answerControl(session, sdp)
            else -> {
                val peer = (if (isVideo) video else control)?.takeIf { it.session == session } ?: return
                if (sdp != null) peer.pc.setRemoteDescription(Done {}, description(sdp))
                else message.optJSONObject("candidate")?.let(peer::addCandidate)
            }
        }
    }

    private fun answerControl(session: Long, offer: JSONObject) {
        closeControl()
        onNewControl()
        val peer = Peer("control", session)
        control = peer
        peer.pc.setRemoteDescription(Done { peer.pc.setLocalDescription(Done(peer::sendDescription)) }, description(offer))
    }

    private fun closeControl() {
        synchronized(channelLock) {
            channel?.unregisterObserver()
            channel?.dispose()
            channel = null
        }
        isLinked = false
        ping = null
        grade = null
        control?.pc?.dispose()
        control = null
    }

    /** The PC page asks for video and asks again whenever it stalls. */
    private fun offerVideo(session: Long) {
        video?.pc?.dispose()
        videoWork = null
        before = null
        val peer = Peer("video", session)
        video = peer
        val encoding = RtpParameters.Encoding(null, true, 1.0).apply {
            maxBitrateBps = quality.bitrate
            maxFramerate = quality.fps
            networkPriority = Priority.HIGH
        }
        val transceiver = peer.pc.addTransceiver(rtc.track, RtpTransceiver.RtpTransceiverInit(
            RtpTransceiver.RtpTransceiverDirection.SEND_ONLY, listOf("drone"), listOf(encoding)))
        quietly { transceiver.setCodecPreferences(rtc.codecs()) }
        // On a weak link lose sharpness rather than smoothness
        transceiver.sender.parameters?.let {
            it.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
            transceiver.sender.setParameters(it)
        }
        peer.pc.setLocalDescription(Done(peer::sendDescription))
    }

    private fun description(json: JSONObject) =
        SessionDescription(SessionDescription.Type.fromCanonicalForm(json.getString("type")), json.getString("sdp"))

    private inner class Peer(private val link: String, val session: Long) : PeerConnection.Observer {
        val pc: PeerConnection = rtc.connect(this)
        private var described = false
        private val early = mutableListOf<JSONObject>()

        fun sendDescription() = later {
            val local = pc.localDescription ?: return@later
            signal("sdp", JSONObject().put("type", local.type.canonicalForm()).put("sdp", local.description))
            described = true
            early.forEach { signal("candidate", it) } // the PC can use them only after the description
            early.clear()
        }

        fun addCandidate(json: JSONObject) {
            val text = json.optString("candidate")
            if (text.isBlank()) return // "no more candidates"
            pc.addIceCandidate(IceCandidate(json.optString("sdpMid"), json.optInt("sdpMLineIndex"), text), object : AddIceObserver {
                override fun onAddSuccess() {}
                override fun onAddFailure(error: String) { Log.w("PcLink", "$link candidate: $error") }
            })
        }

        private fun signal(key: String, value: JSONObject) {
            socket?.send(JSONObject().put("type", "signal").put("link", link).put("session", session).put(key, value).toString())
        }

        override fun onIceCandidate(candidate: IceCandidate) = later {
            val json = JSONObject().put("candidate", candidate.sdp).put("sdpMid", candidate.sdpMid).put("sdpMLineIndex", candidate.sdpMLineIndex)
            if (described) signal("candidate", json) else early += json
        }

        override fun onDataChannel(opened: DataChannel) {
            opened.registerObserver(object : DataChannel.Observer {
                override fun onMessage(buffer: DataChannel.Buffer) {
                    val bytes = ByteArray(buffer.data.remaining()).also { buffer.data.get(it) }
                    if (buffer.binary) onCommand(bytes)
                    else quietly {
                        val message = JSONObject(String(bytes))
                        ping = message.getDouble("t") to nowMs()
                        grade = if (message.isNull("grade")) null else message.getString("grade")
                    }
                }
                override fun onStateChange() {}
                override fun onBufferedAmountChange(previous: Long) {}
            })
            later {
                if (control !== this) return@later
                synchronized(channelLock) { channel = opened }
                isLinked = true
            }
        }

        override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) = later {
            if (control === this) isLinked = newState == PeerConnection.PeerConnectionState.CONNECTED
        }

        override fun onSignalingChange(newState: PeerConnection.SignalingState) {}
        override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState) {}
        override fun onIceConnectionReceivingChange(receiving: Boolean) {}
        override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState) {}
        override fun onIceCandidatesRemoved(candidates: Array<IceCandidate>) {}
        override fun onAddStream(stream: MediaStream) {}
        override fun onRemoveStream(stream: MediaStream) {}
        override fun onRenegotiationNeeded() {}
    }

    /** Runs [next] once a description has been applied. */
    private inner class Done(private val next: () -> Unit) : SdpObserver {
        override fun onSetSuccess() = later(next)
        override fun onSetFailure(error: String) { Log.w("PcLink", "Description refused: $error") }
        override fun onCreateSuccess(description: SessionDescription) {}
        override fun onCreateFailure(error: String) {}
    }

    // ── Video timing ────────────────────────────────────────────────────────
    private var before: Map<String, Any>? = null

    private fun measureVideo() {
        val peer = video ?: return
        peer.pc.getStats { report ->
            val now = report.statsMap.values.firstOrNull { it.type == "outbound-rtp" }?.members ?: return@getStats
            later {
                if (video !== peer) return@later
                val old = before
                fun grown(key: String) = ((now[key] as? Number)?.toDouble() ?: 0.0) - ((old?.get(key) as? Number)?.toDouble() ?: 0.0)
                fun perItem(time: String, count: String) = grown(count).let { if (it > 0) grown(time) * 1000 / it else 0.0 }
                videoWork = perItem("totalEncodeTime", "framesEncoded") + perItem("totalPacketSendDelay", "packetsSent")
                before = now
            }
        }
    }
}

package boxer.fpv

import android.content.SharedPreferences
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.X509TrustManager

const val PORT = 3443 // HTTPS and discovery port in server.js

/** How the phone reaches the PC. */
enum class Route(val label: String) {
    WIFI("Wi-Fi: та сама мережа, що й комп'ютер"),
    INTERNET("Інтернет: через Tailscale"),
}

/** Accepts what people paste: "192.168.0.5", "https://192.168.0.5:3443/". Blank means "find it". */
fun hostFrom(input: String): String? =
    input.trim().substringAfter("://").substringBefore('/').substringBefore(':').ifBlank { null }

/** Asks the whole network where the PC is. Blocks for up to a second. */
fun findPc(): String? = DatagramSocket().use { socket ->
    socket.broadcast = true
    socket.soTimeout = 1000
    val question = "boxer-fpv?".toByteArray()
    socket.send(DatagramPacket(question, question.size, InetAddress.getByName("255.255.255.255"), PORT))
    val answer = DatagramPacket(ByteArray(64), 64)
    try {
        socket.receive(answer)
        if (String(answer.data, 0, answer.length) == "boxer-fpv!") answer.address.hostAddress else null
    } catch (_: SocketTimeoutException) {
        null
    }
}

/**
 * The PC has a self-signed certificate. The first one seen is remembered, and from then on
 * only that PC may command the drone, whoever else answers on the network.
 */
class PcTrust(private val prefs: SharedPreferences) : X509TrustManager {
    /** Certificate of an unknown PC that has just been refused. */
    @Volatile var refused: String? = null
        private set

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        val found = MessageDigest.getInstance("SHA-256").digest(chain[0].encoded).joinToString("") { "%02x".format(it) }
        val known = prefs.getString(KEY, null)
        if (known != null && known != found) {
            refused = found
            throw CertificateException("Unknown PC")
        }
        if (known == null) prefs.edit().putString(KEY, found).apply()
        refused = null
    }

    fun acceptRefused() {
        refused?.let { prefs.edit().putString(KEY, it).apply() }
        refused = null
    }

    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = throw CertificateException()
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

    private companion object { const val KEY = "pcCertificate" }
}

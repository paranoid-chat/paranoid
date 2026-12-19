package app.paranoid.core

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URI
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

class RelayRef(val url: String, val fp: ByteArray)

open class RelayException(msg: String, val status: Int = 0) : Exception(msg)
class QuotaFullException : RelayException(tr("la boîte du destinataire est pleine : réessayer plus tard", "the recipient's box is full: try again later"), 507)
class RelayFullException : RelayException(tr("le relais est plein : réessayer plus tard, ou prévenir son administrateur", "the relay is full: try again later, or contact its administrator"), 507)
class PinningException(msg: String) : CertificateException(msg)

class Record(val seq: Long, val ts: Long, val blob: ByteArray)

interface Relay {
    fun check()
    fun createBox(readPub: ByteArray): Pair<ByteArray, ByteArray>
    fun deposit(writeId: ByteArray, blob: ByteArray): Long
    fun fetch(boxId: ByteArray, readSeed: ByteArray, after: Long, limit: Int = 50): Pair<List<Record>, Boolean>
    fun ack(boxId: ByteArray, readSeed: ByteArray, upto: Long)
    fun deleteBox(boxId: ByteArray, readSeed: ByteArray)
}

class RelayClient(private val ref: RelayRef, private val timeoutMs: Int = 20_000) : Relay {

    private class Response(val code: Int, val body: ByteArray, val more: Boolean, val retryAfter: String?, val full: Boolean)

    private class PinningTrustManager(private val fp: ByteArray) : X509TrustManager {
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            val leaf = chain?.firstOrNull() ?: throw PinningException(tr("aucun certificat présenté par le relais", "no certificate presented by the relay"))
            val got = sha256(leaf.encoded)
            if (!constantTimeEquals(got, fp)) {
                throw PinningException(tr("empreinte du relais inattendue : ${formatFingerprint(got)}", "unexpected relay fingerprint: ${formatFingerprint(got)}"))
            }
        }

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
            throw CertificateException("non utilisé")

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private class PinnedHostnameVerifier(private val fp: ByteArray) : HostnameVerifier {
        override fun verify(hostname: String?, session: SSLSession?): Boolean {
            val leaf = runCatching { session?.peerCertificates?.firstOrNull() }.getOrNull() ?: return false
            return constantTimeEquals(sha256(leaf.encoded), fp)
        }
    }

    private val hostnameVerifier = PinnedHostnameVerifier(ref.fp.copyOf())

    private val socketFactory: SSLSocketFactory by lazy {
        SSLContext.getInstance("TLSv1.3").apply {
            init(null, arrayOf(PinningTrustManager(ref.fp.copyOf())), SecureRandom())
        }.socketFactory
    }

    private val base = ref.url.trimEnd('/')

    private fun request(method: String, pathQuery: String, body: ByteArray?, signer: ByteArray?): Response {
        val conn = URI(base + pathQuery).toURL().openConnection() as HttpsURLConnection
        try {
            conn.sslSocketFactory = socketFactory
            conn.hostnameVerifier = hostnameVerifier
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.useCaches = false
            conn.requestMethod = method
            if (signer != null) {
                val ts = (System.currentTimeMillis() / 1000).toString()
                val nonce = b64(randomBytes(16))
                val msg = "$method\n$pathQuery\n$ts\n$nonce\n${hex(sha256(body ?: ByteArray(0)))}"
                conn.setRequestProperty("X-Timestamp", ts)
                conn.setRequestProperty("X-Nonce", nonce)
                conn.setRequestProperty("X-Signature", b64(Ed25519.sign(signer, msg.toByteArray())))
            }
            if (body != null) {
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(body.size)
                conn.setRequestProperty("Content-Type", "application/octet-stream")
                conn.outputStream.use { it.write(body) }
            }
            val code = conn.responseCode
            val stream = if (code >= 400) conn.errorStream else conn.inputStream
            val data = stream?.use { readLimited(it, 1 shl 20) } ?: ByteArray(0)
            return Response(code, data, conn.getHeaderField("X-More") == "1", conn.getHeaderField("Retry-After"), conn.getHeaderField("X-Relay-Full") == "1")
        } finally {
            conn.disconnect()
        }
    }

    private fun fail(r: Response): Nothing {
        if (r.full) throw RelayFullException()
        if (r.code == 429) throw RelayException(tr("relais : trop de requêtes, nouvel essai possible dans ${r.retryAfter} s", "relay: too many requests, retry in ${r.retryAfter} s"), 429)
        throw RelayException(tr("relais : ${r.code} (${r.body.toString(Charsets.UTF_8).trim()})", "relay: ${r.code} (${r.body.toString(Charsets.UTF_8).trim()})"), r.code)
    }

    override fun check() {
        val r = request("GET", "/v1/box/${b64(ByteArray(16))}/msgs", null, null)
        if (r.code != 404) fail(r)
    }

    override fun createBox(readPub: ByteArray): Pair<ByteArray, ByteArray> {
        val r = request("POST", "/v1/box", readPub, null)
        if (r.code != 201 || r.body.size != 32) fail(r)
        return r.body.copyOfRange(0, 16) to r.body.copyOfRange(16, 32)
    }

    override fun deposit(writeId: ByteArray, blob: ByteArray): Long {
        val r = request("PUT", "/v1/box/${b64(writeId)}/msg", blob, null)
        if (r.code == 507 && !r.full) throw QuotaFullException()
        if (r.code != 201 || r.body.size != 8) fail(r)
        var seq = 0L
        for (b in r.body) seq = (seq shl 8) or (b.toLong() and 0xff)
        return seq
    }

    override fun fetch(boxId: ByteArray, readSeed: ByteArray, after: Long, limit: Int): Pair<List<Record>, Boolean> {
        val r = request("GET", "/v1/box/${b64(boxId)}/msgs?after=$after&limit=$limit", null, readSeed)
        val size = 16 + BLOB_SIZE
        if (r.code != 200 || r.body.size % size != 0) fail(r)
        val out = ArrayList<Record>()
        var o = 0
        while (o < r.body.size) {
            var seq = 0L
            var ts = 0L
            for (i in 0 until 8) seq = (seq shl 8) or (r.body[o + i].toLong() and 0xff)
            for (i in 8 until 16) ts = (ts shl 8) or (r.body[o + i].toLong() and 0xff)
            out.add(Record(seq, ts, r.body.copyOfRange(o + 16, o + size)))
            o += size
        }
        return out to r.more
    }

    override fun ack(boxId: ByteArray, readSeed: ByteArray, upto: Long) {
        val r = request("DELETE", "/v1/box/${b64(boxId)}/msgs?upto=$upto", null, readSeed)
        if (r.code != 204) fail(r)
    }

    override fun deleteBox(boxId: ByteArray, readSeed: ByteArray) {
        val r = request("DELETE", "/v1/box/${b64(boxId)}", null, readSeed)
        if (r.code != 204 && r.code != 404) fail(r)
    }
}

internal fun readLimited(input: InputStream, max: Int): ByteArray {
    val out = ByteArrayOutputStream()
    val buf = ByteArray(8192)
    while (true) {
        val n = input.read(buf)
        if (n < 0) break
        out.write(buf, 0, n)
        if (out.size() > max) throw RelayException(tr("réponse trop grande", "response too large"))
    }
    return out.toByteArray()
}

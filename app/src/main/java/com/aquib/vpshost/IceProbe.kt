package com.aquib.vpshost

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** One row of the STUN/TURN reachability report. */
class IceCheck(val label: String, val kind: Kind, val detail: String)

/**
 * Checks whether STUN and TURN servers answer from this phone (the host's own network).
 *  - stun:  one Binding request over UDP; a reply carries our public address.
 *  - turn:  Allocate over UDP. The 401 challenge proves the server answers; with username and
 *           credential, the challenge is answered and an allocation is made, then released (Refresh, lifetime 0).
 *  - turns / TCP transport: only a TCP connect is attempted (not a full TURN test).
 */
object IceProbe {
    private val COOKIE = byteArrayOf(0x21, 0x12, 0xA4.toByte(), 0x42)
    private val REQ_TRANSPORT_UDP = byteArrayOf(17, 0, 0, 0)
    private val rng = SecureRandom()

    private const val BINDING = 0x0001
    private const val BINDING_OK = 0x0101
    private const val ALLOCATE = 0x0003
    private const val ALLOCATE_OK = 0x0103
    private const val ALLOCATE_ERR = 0x0113
    private const val REFRESH = 0x0004
    private const val ATTR_USERNAME = 0x0006
    private const val ATTR_MI = 0x0008
    private const val ATTR_ERROR = 0x0009
    private const val ATTR_LIFETIME = 0x000D
    private const val ATTR_REALM = 0x0014
    private const val ATTR_NONCE = 0x0015
    private const val ATTR_XOR_RELAYED = 0x0016
    private const val ATTR_REQ_TRANSPORT = 0x0019
    private const val ATTR_XOR_MAPPED = 0x0020
    private const val TIMEOUT_MS = 4000L

    /** [turn] entries are (urls, username, credential). Runs every probe on the IO dispatcher. */
    suspend fun checkAll(stun: List<String>, turn: List<Triple<String, String, String>>): List<IceCheck> =
        withContext(Dispatchers.IO) {
            stun.map { checkStun(it) } + turn.map { (url, user, cred) -> checkTurn(url, user, cred) }
        }

    private fun checkStun(url: String): IceCheck {
        val label = "STUN  $url"
        val ep = endpoint(url, "stun") ?: return IceCheck(label, Kind.FAIL, "Not a valid stun: URL")
        if (ep.scheme == "stuns") return tcpOnly(label, ep, "TLS not verified")
        return try {
            DatagramSocket().use { sock ->
                val addr = InetSocketAddress(InetAddress.getByName(ep.host), ep.port)
                val txid = txid()
                val r = exchange(sock, addr, message(BINDING, txid, emptyList()), txid)
                    ?: return IceCheck(label, Kind.FAIL, noReply())
                if (r.type != BINDING_OK) return IceCheck(label, Kind.FAIL, "Unexpected reply type 0x${r.type.toString(16)}")
                val mapped = attr(r, ATTR_XOR_MAPPED)?.let { xorAddress(it, txid) } ?: "(not reported)"
                IceCheck(label, Kind.OK, "Reachable. Your public address as seen by this server: $mapped")
            }
        } catch (e: Exception) {
            IceCheck(label, Kind.FAIL, describe(e))
        }
    }

    private fun checkTurn(url: String, user: String, cred: String): IceCheck {
        val label = "TURN  $url"
        val ep = endpoint(url, "turn") ?: return IceCheck(label, Kind.FAIL, "Not a valid turn: URL")
        if (ep.scheme == "turns" || ep.transport != "udp") return tcpOnly(label, ep, "TURN credentials not tested over TCP/TLS")
        return try {
            DatagramSocket().use { sock ->
                val addr = InetSocketAddress(InetAddress.getByName(ep.host), ep.port)

                // 1) Unauthenticated Allocate: a live TURN server answers with 401 + realm + nonce.
                val t1 = txid()
                val r1 = exchange(sock, addr, message(ALLOCATE, t1, listOf(ATTR_REQ_TRANSPORT to REQ_TRANSPORT_UDP)), t1)
                    ?: return IceCheck(label, Kind.FAIL, noReply())
                if (r1.type == ALLOCATE_OK) return IceCheck(label, Kind.WARN, "Answered without authentication (server accepts anonymous allocations)")
                val realm = attr(r1, ATTR_REALM)?.decodeToString()
                val nonce = attr(r1, ATTR_NONCE)?.decodeToString()
                val code = errorCode(r1)
                if (code != 401 || realm == null || nonce == null) {
                    return IceCheck(label, Kind.FAIL, "Replied with error ${code ?: "?"} ${reason(r1)}".trim())
                }
                if (user.isBlank() || cred.isBlank()) {
                    return IceCheck(label, Kind.WARN, "Reachable (auth challenge, realm $realm). Add a username and credential to test an allocation.")
                }

                // 2) Authenticated Allocate with long-term credentials (key = MD5(user:realm:pass)).
                val key = MessageDigest.getInstance("MD5").digest("$user:$realm:$cred".toByteArray())
                val t2 = txid()
                val authAttrs = listOf(
                    ATTR_REQ_TRANSPORT to REQ_TRANSPORT_UDP,
                    ATTR_USERNAME to user.toByteArray(),
                    ATTR_REALM to realm.toByteArray(),
                    ATTR_NONCE to nonce.toByteArray(),
                )
                val r2 = exchange(sock, addr, message(ALLOCATE, t2, authAttrs, key), t2)
                    ?: return IceCheck(label, Kind.FAIL, "Challenge answered, but no reply to the authenticated Allocate")
                if (r2.type != ALLOCATE_OK) {
                    val c2 = errorCode(r2)
                    return IceCheck(label, Kind.FAIL, "Allocation rejected: error ${c2 ?: "?"} ${reason(r2)}".trim())
                }
                val relay = attr(r2, ATTR_XOR_RELAYED)?.let { xorAddress(it, t2) } ?: "(not reported)"

                // 3) Release the allocation so the server does not keep it until it expires.
                val t3 = txid()
                exchange(sock, addr, message(REFRESH, t3, authAttrs + (ATTR_LIFETIME to ByteArray(4)), key), t3)

                IceCheck(label, Kind.OK, "Allocation OK. Relay address: $relay")
            }
        } catch (e: Exception) {
            IceCheck(label, Kind.FAIL, describe(e))
        }
    }

    /** TCP-only check for TLS or TCP transports: confirms the port accepts connections. */
    private fun tcpOnly(label: String, ep: Endpoint, note: String): IceCheck = try {
        Socket().use { s ->
            s.connect(InetSocketAddress(ep.host, ep.port), TIMEOUT_MS.toInt())
            IceCheck(label, Kind.WARN, "TCP port open. $note")
        }
    } catch (e: Exception) {
        IceCheck(label, Kind.FAIL, "TCP connect failed: ${describe(e)}")
    }

    // ── STUN/TURN wire format (RFC 5389 / 5766) ────────────────────────────────

    private class Resp(val type: Int, val attrs: List<Pair<Int, ByteArray>>)

    /** Send [req], retransmitting once a second, until a reply with the same transaction id arrives or 4 s pass. */
    private fun exchange(sock: DatagramSocket, addr: InetSocketAddress, req: ByteArray, txid: ByteArray): Resp? {
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        var nextSend = 0L
        while (true) {
            val now = System.currentTimeMillis()
            if (now >= deadline) return null
            if (now >= nextSend) {
                sock.send(DatagramPacket(req, req.size, addr))
                nextSend = now + 1000
            }
            sock.soTimeout = (minOf(nextSend, deadline) - now).coerceAtLeast(1L).toInt()
            val pkt = DatagramPacket(ByteArray(1500), 1500)
            try {
                sock.receive(pkt)
            } catch (_: SocketTimeoutException) {
                continue
            }
            val data = pkt.data.copyOf(pkt.length)
            if (data.size >= 20 && data.copyOfRange(8, 20).contentEquals(txid)) return parse(data)
        }
    }

    private fun message(type: Int, txid: ByteArray, attrs: List<Pair<Int, ByteArray>>, key: ByteArray? = null): ByteArray {
        val body = encodeAttrs(attrs)
        val miLen = if (key != null) 24 else 0 // MESSAGE-INTEGRITY is 4 header bytes + 20 HMAC bytes
        val pre = putU16(type) + putU16(body.size + miLen) + COOKIE + txid + body
        if (key == null) return pre
        val mac = Mac.getInstance("HmacSHA1").apply { init(SecretKeySpec(key, "HmacSHA1")) }
        return pre + putU16(ATTR_MI) + putU16(20) + mac.doFinal(pre)
    }

    private fun encodeAttrs(attrs: List<Pair<Int, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        for ((type, value) in attrs) {
            out.write(putU16(type))
            out.write(putU16(value.size))
            out.write(value)
            repeat((4 - value.size % 4) % 4) { out.write(0) }
        }
        return out.toByteArray()
    }

    private fun parse(d: ByteArray): Resp? {
        if (d.size < 20) return null
        val type = readU16(d, 0)
        val end = minOf(20 + readU16(d, 2), d.size)
        val attrs = mutableListOf<Pair<Int, ByteArray>>()
        var i = 20
        while (i + 4 <= end) {
            val len = readU16(d, i + 2)
            if (i + 4 + len > end) break
            attrs += readU16(d, i) to d.copyOfRange(i + 4, i + 4 + len)
            i += 4 + len + (4 - len % 4) % 4
        }
        return Resp(type, attrs)
    }

    private fun attr(r: Resp, type: Int): ByteArray? = r.attrs.firstOrNull { it.first == type }?.second

    private fun errorCode(r: Resp): Int? = attr(r, ATTR_ERROR)?.let { (it[2].toInt() and 0x07) * 100 + (it[3].toInt() and 0xFF) }

    private fun reason(r: Resp): String = attr(r, ATTR_ERROR)?.let { if (it.size > 4) it.copyOfRange(4, it.size).decodeToString() else "" }.orEmpty()

    /** XOR-MAPPED-ADDRESS / XOR-RELAYED-ADDRESS. IPv4 only; IPv6 is reported as such. */
    private fun xorAddress(v: ByteArray, txid: ByteArray): String {
        if (v.size < 8 || (v[1].toInt() and 0xFF) != 0x01) return "IPv6 address"
        val port = readU16(v, 2) xor 0x2112
        val ip = (0 until 4).joinToString(".") { ((v[4 + it].toInt() xor COOKIE[it].toInt()) and 0xFF).toString() }
        return "$ip:$port"
    }

    private fun txid(): ByteArray = ByteArray(12).also { rng.nextBytes(it) }

    private fun putU16(v: Int): ByteArray = byteArrayOf((v shr 8).toByte(), v.toByte())

    private fun readU16(d: ByteArray, off: Int): Int = ((d[off].toInt() and 0xFF) shl 8) or (d[off + 1].toInt() and 0xFF)

    // ── URL parsing ────────────────────────────────────────────────────────────

    private class Endpoint(val scheme: String, val host: String, val port: Int, val transport: String)

    /** Parses stun:/stuns:/turn:/turns: URLs, e.g. turn:host:3478?transport=udp. */
    private fun endpoint(url: String, expected: String): Endpoint? {
        val scheme = url.trim().substringBefore(':').lowercase()
        if (scheme != expected && scheme != expected + "s") return null
        val rest = url.trim().substringAfter(':')
        val hostPort = rest.substringBefore('?')
        val transport = rest.substringAfter('?', "").split('&')
            .firstOrNull { it.startsWith("transport=") }?.substringAfter('=')?.lowercase() ?: "udp"
        val defaultPort = if (scheme.endsWith("s")) 5349 else 3478
        val host: String
        val port: Int
        if (hostPort.startsWith("[")) {
            host = hostPort.substringAfter('[').substringBefore(']')
            port = hostPort.substringAfter("]:", "").toIntOrNull() ?: defaultPort
        } else {
            val colon = hostPort.lastIndexOf(':')
            host = if (colon >= 0) hostPort.substring(0, colon) else hostPort
            val portText = if (colon >= 0) hostPort.substring(colon + 1) else ""
            port = if (portText.isEmpty()) defaultPort else (portText.toIntOrNull() ?: return null)
        }
        if (host.isBlank()) return null
        return Endpoint(scheme, host, port, transport)
    }

    private fun noReply() = "No reply within 4 s (UDP blocked, wrong port, or server down)"

    private fun describe(e: Exception): String = "${e.javaClass.simpleName}: ${e.message ?: "no detail"}"
}

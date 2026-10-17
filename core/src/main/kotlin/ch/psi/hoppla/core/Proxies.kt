package ch.psi.hoppla.core

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/** Opens host:port inside PSI. Host names are resolved inside PSI, never on the phone. */
typealias Opener = (host: String, port: Int) -> Stream

abstract class ProxyServer(private val port: Int, private val name: String, protected val log: (String) -> Unit) {
    private var server: ServerSocket? = null

    fun start() {
        // only this device; explicitly IPv4, Android's getLoopbackAddress() is ::1 (clients use 127.0.0.1)
        val s = ServerSocket()
        s.reuseAddress = true  // reconnect right after a disconnect, even with old connections in TIME_WAIT
        s.bind(java.net.InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), port), 50)
        server = s
        thread(isDaemon = true, name = name) {
            while (!s.isClosed) {
                val client = runCatching { s.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    try {
                        handle(client)
                    } catch (e: Exception) {
                        runCatching { client.close() }
                    }
                }
            }
        }
    }

    fun stop() {
        runCatching { server?.close() }
    }

    protected abstract fun handle(client: Socket)

    /** Copies both directions until one side closes. */
    protected fun relay(client: Socket, remote: Stream, firstBytes: ByteArray = ByteArray(0)) {
        if (firstBytes.isNotEmpty()) {
            remote.output.write(firstBytes)
            remote.output.flush()
        }
        // client finished sending (half-close): pass the EOF on, but keep receiving the reply
        val up = thread(isDaemon = true) { copy(client.getInputStream(), remote.output); runCatching { remote.output.close() } }
        copy(remote.input, client.getOutputStream())
        runCatching { client.close() }
        remote.close()
        up.join(1000)
    }

    private fun copy(input: InputStream, output: OutputStream) {
        val buf = ByteArray(16 * 1024)
        try {
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                output.write(buf, 0, n)
                output.flush()
            }
        } catch (_: Exception) {
        }
    }
}

/** HTTP proxy (CONNECT for https, absolute URLs for http); used by the in-app browser. */
class HttpProxyServer(port: Int, private val open: Opener, log: (String) -> Unit) :
    ProxyServer(port, "http-proxy", log) {

    override fun handle(client: Socket) {
        val input = client.getInputStream()
        val head = readHead(input) ?: return client.close()
        val lines = head.split("\r\n")
        val (method, target, version) = lines[0].split(" ").let { if (it.size >= 3) Triple(it[0], it[1], it[2]) else return client.close() }
        if (method.equals("CONNECT", ignoreCase = true)) {
            val (host, port) = hostPort(target, 443)
            val remote = try { open(host, port) } catch (e: Exception) { return fail(client, e) }
            client.getOutputStream().write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray())
            relay(client, remote)
            return
        }
        // plain http: "GET http://host[:port]/path HTTP/1.1" -> "GET /path HTTP/1.1" to host
        val url = target.removePrefix("http://")
        val slash = url.indexOf('/').let { if (it < 0) url.length else it }
        val (host, port) = hostPort(url.substring(0, slash), 80)
        val path = url.substring(slash).ifEmpty { "/" }
        val headers = lines.drop(1).filter { it.isNotEmpty() && !it.startsWith("Proxy-", ignoreCase = true) &&
                !it.startsWith("Connection:", ignoreCase = true) }
        val request = (listOf("$method $path $version") + headers + listOf("Connection: close", "", ""))
            .joinToString("\r\n").toByteArray()
        val remote = try { open(host, port) } catch (e: Exception) { return fail(client, e) }
        relay(client, remote, request)
    }

    private fun fail(client: Socket, e: Exception) {
        log("proxy: ${e.message}")
        runCatching {
            client.getOutputStream().write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            client.close()
        }
    }

    private fun readHead(input: InputStream): String? {
        val out = ByteArrayOutputStream()
        var last4 = 0
        while (out.size() < 64 * 1024) {
            val b = input.read()
            if (b < 0) return null
            out.write(b)
            last4 = (last4 shl 8) or b
            if (last4 == 0x0D0A0D0A) return out.toString(Charsets.ISO_8859_1.name()).trimEnd()
        }
        return null
    }

    private fun hostPort(s: String, default: Int): Pair<String, Int> {
        if (s.startsWith("[")) {  // [ipv6]:port
            val end = s.indexOf(']')
            return s.substring(1, end) to (s.substring(end + 1).removePrefix(":").toIntOrNull() ?: default)
        }
        val i = s.lastIndexOf(':')
        return if (i > 0) s.substring(0, i) to (s.substring(i + 1).toIntOrNull() ?: default) else s to default
    }
}

/** SOCKS5 proxy (no authentication, remote name resolution) for other apps. */
class Socks5Server(port: Int, private val open: Opener, log: (String) -> Unit) : ProxyServer(port, "socks5", log) {

    override fun handle(client: Socket) {
        val i = client.getInputStream()
        val o = client.getOutputStream()
        if (i.read() != 5) return client.close()
        repeat(i.read()) { i.read() }  // offered auth methods
        o.write(byteArrayOf(5, 0))
        if (i.read() != 5 || i.read() != 1) return client.close()  // only CONNECT
        i.read()
        val host = when (i.read()) {
            1 -> ByteArray(4).also { readFully(i, it) }.joinToString(".") { (it.toInt() and 0xff).toString() }
            3 -> ByteArray(i.read()).also { readFully(i, it) }.toString(Charsets.US_ASCII)
            4 -> ByteArray(16).also { readFully(i, it) }.let { InetAddress.getByAddress(it).hostAddress }
            else -> return client.close()
        }
        val port = (i.read() shl 8) or i.read()
        val remote = try {
            open(host, port)
        } catch (e: Exception) {
            log("socks: ${e.message}")
            o.write(byteArrayOf(5, 5, 0, 1, 0, 0, 0, 0, 0, 0))
            return client.close()
        }
        o.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
        relay(client, remote)
    }

    private fun readFully(i: InputStream, b: ByteArray) {
        var off = 0
        while (off < b.size) {
            val n = i.read(b, off, b.size - off)
            if (n < 0) throw java.io.EOFException()
            off += n
        }
    }
}

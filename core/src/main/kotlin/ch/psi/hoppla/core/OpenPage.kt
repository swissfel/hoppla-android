package ch.psi.hoppla.core

import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import kotlin.concurrent.thread

/**
 * A page on this device that sends the browser on to an address, so that the address is opened from
 * inside the browser (as if pasted or clicked) instead of being handed over by another app.
 *
 * Why: an address with a login token (Jupyter's `.../lab?token=...`) handed to Chrome or Firefox by
 * another app (Hoppla, or Android's own "Open with" on selected text) arrives without a working token,
 * while the same address pasted into the browser works. So Hoppla hands over only the address of this
 * page, which has no token in it, and the page itself moves on to the real address.
 *
 * Safety: listens on 127.0.0.1 only; each page has a random, unguessable path, is served once, and is
 * gone after [ttlMs]. The token is only in the page's content, never in an address given to another app.
 */
class OpenPage(private val ttlMs: Long = 120_000L, private val clock: () -> Long = System::currentTimeMillis) {
    private class Entry(val url: String, val until: Long)

    private val pages = HashMap<String, Entry>()
    private val random = SecureRandom()
    private var server: ServerSocket? = null

    /** The port it listens on (0 until the first [offer]). */
    val port: Int get() = server?.localPort ?: 0

    /**
     * An address to hand to the browser instead of [url]. [url] must be http(s); the page is on the
     * same host name as [url] when that is a local one, so the two are the same site for the browser.
     */
    @Synchronized
    fun offer(url: String): String {
        require(url.startsWith("http://") || url.startsWith("https://")) { "not a web address: $url" }
        val s = server ?: start()
        val now = clock()
        pages.entries.removeAll { it.value.until < now }
        val id = ByteArray(16).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        pages[id] = Entry(url, now + ttlMs)
        val host = runCatching { java.net.URI(url).host }.getOrNull()?.lowercase()
        val name = if (host == "localhost" || host == "127.0.0.1") host else "127.0.0.1"
        return "http://$name:${s.localPort}/open/$id"
    }

    @Synchronized
    private fun take(id: String): String? {
        val e = pages.remove(id) ?: return null
        return e.url.takeIf { e.until >= clock() }
    }

    @Synchronized
    fun stop() {
        runCatching { server?.close() }
        server = null
        pages.clear()
    }

    private fun start(): ServerSocket {
        val s = ServerSocket()
        s.bind(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), 0), 20)
        server = s
        thread(isDaemon = true, name = "open-page") {
            while (!s.isClosed) {
                val c = runCatching { s.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { runCatching { c.use(::handle) } }
            }
        }
        return s
    }

    private fun handle(c: Socket) {
        c.soTimeout = 10_000
        val first = readHead(c.getInputStream())?.lineSequence()?.firstOrNull().orEmpty().split(" ")
        val path = if (first.size >= 2 && first[0] == "GET") first[1] else ""
        val url = if (path.startsWith("/open/")) take(path.removePrefix("/open/").substringBefore('?')) else null
        val (status, body) = if (url != null) "200 OK" to page(url)
                             else "404 Not Found" to "This page was used already or has expired. Open it again in Hoppla.\n"
        val bytes = body.toByteArray(Charsets.UTF_8)
        val type = if (url != null) "text/html; charset=utf-8" else "text/plain; charset=utf-8"
        val head = "HTTP/1.1 $status\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\n" +
                   "Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nConnection: close\r\n\r\n"
        c.getOutputStream().apply { write(head.toByteArray(Charsets.ISO_8859_1)); write(bytes); flush() }
    }

    private fun readHead(input: InputStream): String? {
        val out = java.io.ByteArrayOutputStream()
        var last4 = 0
        while (out.size() < 16 * 1024) {
            val b = input.read()
            if (b < 0) return null
            out.write(b)
            last4 = (last4 shl 8) or b
            if (last4 == 0x0D0A0D0A) return out.toString(Charsets.ISO_8859_1.name())
        }
        return null
    }

    companion object {
        /** The page: moves on by itself (script, else meta refresh), with a link for a browser that does neither. */
        fun page(url: String): String {
            val html = htmlEscape(url)
            return """<!doctype html>
<html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width">
<meta name="referrer" content="no-referrer">
<meta http-equiv="refresh" content="1;url=$html">
<title>Opening…</title></head>
<body style="font-family:sans-serif;padding:16px">
<p>Opening <a id="go" href="$html">the page</a>…</p>
<script>location.replace(document.getElementById("go").href)</script>
</body></html>
"""
        }

        fun htmlEscape(s: String) = s.replace("&", "&amp;").replace("\"", "&quot;").replace("'", "&#39;")
            .replace("<", "&lt;").replace(">", "&gt;")
    }
}

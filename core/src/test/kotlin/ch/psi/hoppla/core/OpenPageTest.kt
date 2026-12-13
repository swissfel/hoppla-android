package ch.psi.hoppla.core

import java.net.Socket
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OpenPageTest {
    private var now = 1_000L
    private val pages = OpenPage(ttlMs = 60_000L, clock = { now })

    @AfterTest
    fun stop() = pages.stop()

    /** Status line and body of a GET for the path of [address]. */
    private fun get(address: String): Pair<String, String> {
        val path = "/" + address.substringAfter("://").substringAfter('/')
        Socket("127.0.0.1", pages.port).use { s ->
            s.getOutputStream().write("GET $path HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
            val text = s.getInputStream().readBytes().toString(Charsets.UTF_8)
            return text.substringBefore("\r\n") to text.substringAfter("\r\n\r\n")
        }
    }

    @Test
    fun handsOverAnAddressWithoutTheToken() {
        val address = pages.offer("http://localhost:8888/lab?token=abc123")
        assertTrue(address.startsWith("http://localhost:${pages.port}/open/"))
        assertFalse("abc123" in address)
        assertFalse("?" in address)
    }

    @Test
    fun pageMovesOnToTheAddressWithItsToken() {
        val (status, body) = get(pages.offer("http://localhost:8888/lab?token=abc123&x=1"))
        assertEquals("HTTP/1.1 200 OK", status)
        assertTrue("href=\"http://localhost:8888/lab?token=abc123&amp;x=1\"" in body)
        assertTrue("location.replace" in body)
        assertTrue("http-equiv=\"refresh\"" in body)
    }

    @Test
    fun servedOnlyOnce() {
        val address = pages.offer("http://127.0.0.1:8888/lab?token=abc")
        assertTrue(address.startsWith("http://127.0.0.1:"))
        assertEquals("HTTP/1.1 200 OK", get(address).first)
        assertEquals("HTTP/1.1 404 Not Found", get(address).first)
    }

    @Test
    fun expires() {
        val address = pages.offer("http://localhost:8888/?token=abc")
        now += 60_001L
        assertEquals("HTTP/1.1 404 Not Found", get(address).first)
    }

    @Test
    fun unknownPathsGetNothing() {
        pages.offer("http://localhost:8888/?token=abc")
        val (status, body) = get("http://localhost/open/0000")
        assertEquals("HTTP/1.1 404 Not Found", status)
        assertFalse("abc" in body)
    }

    @Test
    fun otherHostsUseTheLoopbackAddress() {
        assertTrue(pages.offer("http://web2.psi.ch:8097/?token=t").startsWith("http://127.0.0.1:"))
    }

    @Test
    fun quotesCannotBreakOutOfThePage() {
        val body = OpenPage.page("http://localhost:1/\"><script>alert(1)</script>")
        assertFalse("<script>alert" in body)
    }

    @Test
    fun onlyWebAddresses() {
        assertFailsWith<IllegalArgumentException> { pages.offer("javascript:alert(1)") }
        assertFailsWith<IllegalArgumentException> { pages.offer("file:///etc/passwd") }
    }
}

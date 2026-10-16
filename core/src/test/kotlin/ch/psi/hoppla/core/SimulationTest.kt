package ch.psi.hoppla.core

import org.junit.Assume.assumeTrue
import org.junit.FixMethodOrder
import org.junit.runners.MethodSorters
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URL
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * End-to-end against the desktop project's tools/fake_hopx.py (hopx + "Ra" imitation):
 *   python tools/fake_hopx.py &      (in ../hoppla, needs paramiko)
 *   ./gradlew :core:test -Dhoppla.fakeHop=127.0.0.1:2022
 * Skipped when the fake hopx is not running.
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class SimulationTest {
    private val fake = System.getProperty("hoppla.fakeHop").orEmpty()

    private fun reachable(): Boolean {
        if (fake.isEmpty()) return false
        val (h, p) = fake.split(":")
        return runCatching { Socket().use { it.connect(InetSocketAddress(h, p.toInt()), 1000) } }.isSuccess
    }

    private class Answers(val password: String) : Prompter {
        val asked = mutableListOf<String>()
        override fun ask(title: String, prompt: String, secret: Boolean): String {
            asked += "$title: ${prompt.lines().first()}"
            return if (prompt.contains("assword")) password else "123456"
        }
        override fun confirm(title: String, question: String) = true
    }

    private fun tunnel(password: String, dir: File, hops: List<String> = listOf("ra.psi.ch")): Pair<Tunnel, Answers> {
        val (h, p) = fake.split(":")
        val a = Answers(password)
        val cfg = TunnelConfig(user = "tester", gateway = h, gatewayPort = p.toInt(), hops = hops,
                               httpProxyPort = 18080, socksPort = 11080)
        return Tunnel(cfg, a, dir) { println("  log: $it") } to a
    }

    @Test
    fun a_connectsAndBrowsesThroughCluster() {
        assumeTrue("fake hopx not running", reachable())
        Thread.sleep(6000)  // the fake hopx limits login frequency, like the real one
        val dir = Files.createTempDirectory("hoppla-android").toFile()
        val (t, answers) = tunnel("secret", dir)
        t.connect()
        try {
            assertEquals(State.CONNECTED, t.state)
            Thread.sleep(5000)  // the connection monitor must not drop a healthy connection
            assertEquals(State.CONNECTED, t.state)
            println("prompts: ${answers.asked}")
            assertTrue(answers.asked.any { "Password" in it } && answers.asked.any { "Verification" in it })
            // what the in-app browser does: plain http and https (CONNECT) through the HTTP proxy
            val http = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 18080))
            val page = URL("http://intranet.psi.ch/test").openConnection(http).getInputStream().readBytes().decodeToString()
            println("via HTTP proxy: $page")
            assertTrue("inside PSI" in page)
            // what other apps do: SOCKS5 with remote name resolution
            val socks = Socket(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", 11080)))
            socks.connect(InetSocketAddress.createUnresolved("wiki.psi.ch", 80), 5000)
            socks.getOutputStream().write("GET /x HTTP/1.0\r\nHost: wiki.psi.ch\r\n\r\n".toByteArray())
            val viaSocks = socks.getInputStream().readBytes().decodeToString()
            println("via SOCKS: ${viaSocks.lines().last()}")
            assertTrue("inside PSI" in viaSocks)
        } finally {
            t.disconnect()
        }
        assertEquals(State.DISCONNECTED, t.state)
    }

    @Test
    fun c_doubleHop() {
        assumeTrue("fake hopx not running", reachable())
        Thread.sleep(6000)
        val dir = Files.createTempDirectory("hoppla-android").toFile()
        val (t, answers) = tunnel("secret", dir, Tunnel.parseHops("beamline-gw -> beamline-console"))
        t.connect()
        try {
            println("prompts: ${answers.asked}")
            assertTrue(answers.asked.any { "beamline-gw" in it } && answers.asked.any { "beamline-console" in it })
            val http = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 18080))
            val page = URL("http://intranet.psi.ch/double").openConnection(http).getInputStream().readBytes().decodeToString()
            println("via HTTP proxy on beamline-console: $page")
            assertTrue("inside PSI" in page)
            Thread.sleep(3000)
            assertEquals(State.CONNECTED, t.state)
        } finally {
            t.disconnect()
        }
    }

    @Test
    fun b_wrongPasswordCostsOneAttemptAndStartsPause() {
        assumeTrue("fake hopx not running", reachable())
        Thread.sleep(6000)  // the fake hopx limits login frequency too
        val dir = Files.createTempDirectory("hoppla-android").toFile()
        val (t, answers) = tunnel("wrong", dir)
        try {
            t.connect()
            fail("login should fail")
        } catch (e: TunnelException) {
            println("message: ${e.message}")
            assertEquals(Tunnel.LOGIN_FAILED, e.message)
        }
        assertEquals(1, answers.asked.count { "Password" in it })
        assertTrue(t.rateLimit.waitSeconds() > 100)
        try {
            t.connect()
            fail("cooldown should block")
        } catch (e: TunnelException) {
            assertTrue("Please wait" in e.message!!)
        }
    }
}

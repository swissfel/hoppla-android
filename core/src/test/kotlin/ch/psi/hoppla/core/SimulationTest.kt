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
import kotlin.concurrent.thread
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

    private class Answers(val password: String, val passwords: List<String> = emptyList(), val remember: Boolean = false) : Prompter {
        val asked = mutableListOf<String>()
        val secretFlags = mutableListOf<Boolean>()
        private var n = 0
        override fun ask(title: String, prompt: String, secret: Boolean, offerRemember: Boolean): Answer {
            asked += "$title: ${prompt.lines().first()}"
            if (!prompt.contains("assword")) return Answer("123456")
            secretFlags += secret
            return Answer(passwords.getOrElse(n++) { password }, remember)
        }
        override fun confirm(title: String, question: String) = true
    }

    private class MemoryStore : PasswordStore {
        val map = mutableMapOf<String, String>()
        override fun get(key: String) = map[key]
        override fun put(key: String, value: String) { map[key] = value }
        override fun remove(key: String) { map.remove(key) }
    }

    private fun tunnel(password: String, dir: File, hops: List<String> = listOf("ra.psi.ch"),
                       a: Answers = Answers(password), store: PasswordStore = NoPasswordStore,
                       forwards: List<Forward> = emptyList(), command: String = "",
                       logged: MutableList<String> = mutableListOf()): Pair<Tunnel, Answers> {
        val (h, p) = fake.split(":")
        val cfg = TunnelConfig(user = "tester", gateway = h, gatewayPort = p.toInt(), hops = hops,
                               httpProxyPort = 18080, socksPort = 11080, forwards = forwards, command = command)
        return Tunnel(cfg, a, dir, { println("  log: $it"); synchronized(logged) { logged += it } }, store) to a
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
    fun f_portForwardReachesAServiceOnTheLastHost() {
        assumeTrue("fake hopx not running", reachable())
        // a service listening only on the last host's own loopback (here: this machine's)
        val service = java.net.ServerSocket(0, 5, java.net.InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            repeat(2) {
                val c = runCatching { service.accept() }.getOrNull() ?: return@thread
                val line = c.getInputStream().bufferedReader().readLine()
                c.getOutputStream().write("service got: $line\n".toByteArray())
                c.close()
            }
        }
        Thread.sleep(6000)
        val dir = Files.createTempDirectory("hoppla-android").toFile()
        val forwards = Tunnel.parseForwards("18097 -> localhost:${service.localPort}")
        val (t, _) = tunnel("secret", dir, Tunnel.parseHops("beamline-gw -> beamline-console"), forwards = forwards)
        t.connect()
        try {
            repeat(2) { i ->  // the forward stays usable, one connection after the other
                Socket("127.0.0.1", 18097).use { s ->
                    s.getOutputStream().write("hello $i\n".toByteArray())
                    val reply = s.getInputStream().bufferedReader().readLine()
                    println("through the forward: $reply")
                    assertEquals("service got: hello $i", reply)
                }
            }
        } finally {
            t.disconnect()
            service.close()
        }
        // after disconnecting the local port is free again
        java.net.ServerSocket(18097, 1, java.net.InetAddress.getByName("127.0.0.1")).close()
    }

    @Test
    fun g_commandOnConnectServesUntilDisconnect() {
        assumeTrue("fake hopx not running", reachable())
        Thread.sleep(6000)
        val port = java.net.ServerSocket(0).use { it.localPort }  // free on "the last host" (this machine)
        val dir = Files.createTempDirectory("hoppla-android").toFile()
        val logged = mutableListOf<String>()
        val (t, _) = tunnel("secret", dir, Tunnel.parseHops("beamline-gw -> beamline-console"),
                            forwards = Tunnel.parseForwards("18098 -> localhost:$port"),
                            command = "fake-serve $port", logged = logged)
        t.connect()
        try {
            // the command's output arrives in the log, and what it serves is reachable through the forward
            val deadline = System.currentTimeMillis() + 5000
            while (synchronized(logged) { logged.none { "fake service listening" in it } } &&
                   System.currentTimeMillis() < deadline) Thread.sleep(100)
            assertTrue(synchronized(logged) { logged.any { it == "| fake service listening on $port" } }, "output in the log")
            Socket("127.0.0.1", 18098).use { s ->
                assertEquals("fake service", s.getInputStream().bufferedReader().readLine())
            }
        } finally {
            t.disconnect()
        }
        // disconnecting ended the command: nothing listens on the last host any more
        Thread.sleep(1000)
        val stillThere = runCatching { Socket("127.0.0.1", port).close() }.isSuccess
        assertTrue(!stillThere, "the command still runs after disconnecting")
    }

    @Test
    fun d_typoThenCorrectPassword() {
        assumeTrue("fake hopx not running", reachable())
        Thread.sleep(6000)
        val dir = Files.createTempDirectory("hoppla-android").toFile()
        val a = Answers("secret", passwords = listOf("secre", "secret"))  // a typo first
        val (t, _) = tunnel("secret", dir, a = a)
        t.connect()
        try {
            println("prompts: ${a.asked}")
            assertEquals(State.CONNECTED, t.state)
            assertTrue(a.secretFlags.all { it }, "every password prompt must be hidden")
        } finally {
            t.disconnect()
        }
    }

    @Test
    fun e_rememberedPasswordIsUsedAndRemovedWhenWrong() {
        assumeTrue("fake hopx not running", reachable())
        val store = MemoryStore()
        Thread.sleep(6000)
        val first = Answers("secret", remember = true)
        val (t1, _) = tunnel("secret", Files.createTempDirectory("h").toFile(), a = first, store = store)
        t1.connect(); t1.disconnect()
        assertEquals(setOf("tester@PSI gateway (127.0.0.1)", "tester@ra.psi.ch"), store.map.keys)

        Thread.sleep(6000)
        val second = Answers("secret")
        val (t2, _) = tunnel("secret", Files.createTempDirectory("h").toFile(), a = second, store = store)
        t2.connect(); t2.disconnect()
        println("prompts with saved passwords: ${second.asked}")
        assertTrue(second.asked.none { "Password" in it }, "saved passwords: no password dialogs")

        store.map["tester@ra.psi.ch"] = "outdated"
        Thread.sleep(6000)
        val third = Answers("secret")
        val (t3, _) = tunnel("secret", Files.createTempDirectory("h").toFile(), a = third, store = store)
        t3.connect(); t3.disconnect()
        println("prompts after the Ra password changed: ${third.asked}")
        assertEquals(1, third.asked.count { "ra.psi.ch" in it })  // asked once, after the saved one failed
        assertEquals(null, store.map["tester@ra.psi.ch"])  // not ticked "remember" this time: forgotten
    }

    @Test
    fun z_threeWrongPasswordsEndTheAttemptAndStartThePause() {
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
        println("prompts: ${answers.asked}")
        assertEquals(Tunnel.MAX_TRIES, answers.secretFlags.size)  // three password dialogs, then stop
        assertTrue(answers.asked.any { "attempt 3 of 3" in it })
        assertTrue(t.rateLimit.waitSeconds() > 60)
        try {
            t.connect()
            fail("cooldown should block")
        } catch (e: TunnelException) {
            assertTrue("Please wait" in e.message!!)
        }
    }
}

class ForwardsTest {
    @Test
    fun forwardsAreParsed() {
        assertEquals(listOf(Forward(8888, "localhost", 8888), Forward(5901, "somehost", 5900)),
                     Tunnel.parseForwards("8888 -> localhost:8888, 5901 → somehost:5900"))
        assertEquals(listOf(Forward(8888, "localhost", 8888), Forward(9000, "localhost", 9001)),
                     Tunnel.parseForwards(" 8888 ;\n9000=:9001 "))
        assertEquals(emptyList(), Tunnel.parseForwards("  "))
        assertEquals("8888 → localhost:8888", Tunnel.describeForwards(Tunnel.parseForwards("8888")))
    }

    @Test
    fun badForwardsAreRefusedWithTheEntry() {
        for (bad in listOf("abc", "8888 -> somehost", "70000 -> localhost:1", "8888 -> localhost:0", "1 -> 2 -> 3")) {
            val e = runCatching { Tunnel.parseForwards(bad) }.exceptionOrNull()
            assertTrue(e is IllegalArgumentException && bad.split(" ")[0] in e.message!!, "$bad: $e")
        }
    }
}

class PromptTest {
    @Test
    fun passwordPromptsAreRecognizedByText() {
        for (p in listOf("Password:", "(lemke_h@hopx.psi.ch) Password: ", "Passwort:", "Enter passphrase"))
            assertTrue(Tunnel.isPasswordPrompt(p), p)
        for (p in listOf("Verification code:", "Enter MFA code", "OTP:"))
            assertTrue(!Tunnel.isPasswordPrompt(p), p)
    }
}

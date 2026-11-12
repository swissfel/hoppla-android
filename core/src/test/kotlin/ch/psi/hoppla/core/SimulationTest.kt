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
 * Skipped when the fake hopx is not running. Its "Ra" is expected one port above (2023), where the
 * direct-route tests log in without the gateway.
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
                       logged: MutableList<String> = mutableListOf(),
                       route: Route = Route.GATEWAY, gatewayPort: Int? = null): Pair<Tunnel, Answers> {
        val (h, p) = fake.split(":")
        // GATEWAY by default: with AUTO, a test machine inside PSI would reach the real ra.psi.ch
        val cfg = TunnelConfig(user = "tester", gateway = h, gatewayPort = gatewayPort ?: p.toInt(), hops = hops,
                               httpProxyPort = 18080, socksPort = 11080, forwards = forwards, command = command,
                               route = route)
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
        val links = mutableListOf<String>()
        t.onLink = { synchronized(links) { links += it } }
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
            // the link it printed, pointed at the phone's end of the forward
            // the fake service prints its plain address first, the one with the token a moment later
            while (synchronized(links) { links.none { "token=" in it } } && System.currentTimeMillis() < deadline) Thread.sleep(100)
            assertEquals("http://localhost:18098/?token=fake", synchronized(links) { links.last() })
        } finally {
            t.disconnect()
        }
        // disconnecting ended the command: nothing listens on the last host any more
        Thread.sleep(1000)
        val stillThere = runCatching { Socket("127.0.0.1", port).close() }.isSuccess
        assertTrue(!stillThere, "the command still runs after disconnecting")
    }

    @Test
    fun j_aPortTheCommandPrintsIsForwardedByItself() {
        assumeTrue("fake hopx not running", reachable())
        Thread.sleep(6000)
        val port = java.net.ServerSocket(0).use { it.localPort }  // chosen by "the service", not configured
        val dir = Files.createTempDirectory("hoppla-android").toFile()
        val logged = mutableListOf<String>()
        val (t, _) = tunnel("secret", dir, Tunnel.parseHops("beamline-gw -> beamline-console"),
                            forwards = emptyList(), command = "fake-serve $port", logged = logged)
        val links = mutableListOf<String>()
        t.onLink = { synchronized(links) { links += it } }
        t.connect()
        try {
            val deadline = System.currentTimeMillis() + 8000
            while (synchronized(links) { links.none { "token=" in it } } && System.currentTimeMillis() < deadline) Thread.sleep(100)
            val link = synchronized(links) { links.last() }
            println("link: $link")
            assertTrue("token=fake" in link, "the link with the token")
            // the port it names is reachable on this device and leads to the service
            val local = java.net.URI(link).port
            Socket("127.0.0.1", local).use { s ->
                assertEquals("fake service", s.getInputStream().bufferedReader().readLine())
            }
        } finally {
            t.disconnect()
        }
    }

    @Test
    fun k_theAddressTheCommandOpensInABrowserIsTaken() {
        assumeTrue("fake hopx not running", reachable())
        Thread.sleep(6000)
        val port = java.net.ServerSocket(0).use { it.localPort }
        val dir = Files.createTempDirectory("hoppla-android").toFile()
        // the command does not print its address: it opens it itself, like Jupyter and eco do
        val (t, _) = tunnel("secret", dir, Tunnel.parseHops("beamline-gw -> beamline-console"),
                            command = "fake-browser $port")
        val links = mutableListOf<String>()
        t.onLink = { synchronized(links) { links += it } }
        t.connect()
        try {
            val deadline = System.currentTimeMillis() + 10000
            while (synchronized(links) { links.none { "/lab?token=" in it } } &&
                   System.currentTimeMillis() < deadline) Thread.sleep(100)
            val link = synchronized(links) { links.last() }
            println("link: $link")
            assertTrue("/lab?token=fake" in link, "the address from the page the command opened: $link")
            Socket("127.0.0.1", java.net.URI(link).port).use { s ->
                assertEquals("fake service", s.getInputStream().bufferedReader().readLine())
            }
        } finally {
            t.disconnect()
        }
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

    private val fakeRa get() = fake.split(":").let { (h, p) -> "$h:${p.toInt() + 1}" }

    @Test
    fun h_autoGoesDirectlyWhenTheFirstHostAnswers() {
        assumeTrue("fake hopx not running", reachable())
        val dir = Files.createTempDirectory("hoppla-android").toFile()
        val logged = mutableListOf<String>()
        // the gateway is unreachable, as it is from some internal networks; Ra answers directly
        val (t, answers) = tunnel("secret", dir, listOf(fakeRa), logged = logged, route = Route.AUTO,
                                  gatewayPort = closedPort())
        t.connect()
        try {
            assertEquals(State.CONNECTED, t.state)
            assertTrue(synchronized(logged) { logged.any { "answers directly" in it } })
            assertTrue(synchronized(logged) { logged.any { it.startsWith("Connected directly through") } })
            assertTrue(answers.asked.none { "Verification" in it }, "no MFA without the gateway")
            Thread.sleep(3000)  // the connection monitor must not miss the gateway it never had
            assertEquals(State.CONNECTED, t.state)
            val http = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 18080))
            val page = URL("http://intranet.psi.ch/test").openConnection(http).getInputStream().readBytes().decodeToString()
            assertTrue("inside PSI" in page)
        } finally {
            t.disconnect()
        }
        assertEquals(0, t.rateLimit.waitSeconds(), "a direct login does not count against the gateway")
    }

    @Test
    fun i_autoUsesTheGatewayWhenTheFirstHostDoesNotAnswer() {
        assumeTrue("fake hopx not running", reachable())
        Thread.sleep(6000)
        val dir = Files.createTempDirectory("hoppla-android").toFile()
        val logged = mutableListOf<String>()
        // "beamline-gw" only exists behind the (fake) gateway
        val (t, _) = tunnel("secret", dir, Tunnel.parseHops("beamline-gw -> beamline-console"),
                            logged = logged, route = Route.AUTO)
        t.connect()
        try {
            assertEquals(State.CONNECTED, t.state)
            assertTrue(synchronized(logged) { logged.any { "does not answer directly" in it } })
            assertTrue(synchronized(logged) { logged.none { "Connected directly" in it } })
        } finally {
            t.disconnect()
        }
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

private fun closedPort() = java.net.ServerSocket(0).use { it.localPort }

/** The direct route without any SSH server: what is not an SSH server does not count. */
class RouteTest {
    private val quiet = object : Prompter {
        override fun ask(title: String, prompt: String, secret: Boolean, offerRemember: Boolean): Answer? = null
        override fun confirm(title: String, question: String) = false
    }

    private fun cfg(first: String, route: Route, gatewayPort: Int = closedPort()) =
        TunnelConfig(user = "tester", gateway = "127.0.0.1", gatewayPort = gatewayPort, hops = listOf(first),
                     httpProxyPort = 18081, socksPort = 11081, route = route, directProbeMs = 500)

    private fun failure(cfg: TunnelConfig, logged: MutableList<String>): String {
        val t = Tunnel(cfg, quiet, Files.createTempDirectory("hoppla-android").toFile(),
                       { synchronized(logged) { logged += it } })
        val e = runCatching { t.connect() }.exceptionOrNull()
        assertTrue(e is TunnelException, "$e")
        return e.message!!
    }

    @Test
    fun aWebServerIsNoSshServer() {
        // e.g. a captive portal that accepts every connection: not "inside the network"
        java.net.ServerSocket(0).use { server ->
            thread(isDaemon = true) {
                runCatching { server.accept().use { it.getOutputStream().write("HTTP/1.1 200 OK\r\n\r\n".toByteArray()) } }
            }
            val logged = mutableListOf<String>()
            val msg = failure(cfg("127.0.0.1:${server.localPort}", Route.AUTO), logged)
            assertTrue(logged.any { "does not answer directly" in it }, "$logged")
            assertEquals("The gateway refused the connection.", msg)
        }
    }

    @Test
    fun aSilentPortIsGivenUpQuickly() {
        java.net.ServerSocket(0).use { server ->  // accepts (backlog) but never says anything
            val logged = mutableListOf<String>()
            val start = System.currentTimeMillis()
            failure(cfg("127.0.0.1:${server.localPort}", Route.AUTO), logged)
            assertTrue(System.currentTimeMillis() - start < 3000, "probe took too long")
            assertTrue(logged.any { "does not answer directly" in it }, "$logged")
        }
    }

    @Test
    fun directNeverTouchesTheGateway() {
        java.net.ServerSocket(0).use { gateway ->  // would notice a connection
            gateway.soTimeout = 300
            val logged = mutableListOf<String>()
            val msg = failure(cfg("nohost.invalid", Route.DIRECT, gatewayPort = gateway.localPort), logged)
            assertEquals("Cannot find nohost.invalid. Are you online?", msg)
            assertTrue(runCatching { gateway.accept() }.isFailure, "the gateway was contacted")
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

class LinkTest {
    private val fw = Tunnel.parseForwards("18097 -> localhost:8097, 8888")
    private val URL_WITH_TOKEN = "http://localhost:8888/lab?token=abc"

    @Test
    fun linksToForwardedPortsArePointedAtThePhonePort() {
        assertEquals("http://localhost:18097/?token=ab-C_9",
                     Tunnel.forwardedLink("| eco web: open http://localhost:8097/?token=ab-C_9.", fw))
        assertEquals("http://localhost:8888/lab", Tunnel.forwardedLink("see (http://127.0.0.1:8888/lab)", fw))
        assertEquals("http://localhost:8888", Tunnel.forwardedLink("http://localhost:9999/ http://localhost:8888", fw))
    }

    @Test
    fun otherLinksAreIgnored() {
        for (line in listOf("http://localhost:9999/", "https://www.psi.ch/", "http://otherhost:8097/", "port 8097"))
            assertEquals(null, Tunnel.forwardedLink(line, fw), line)
        assertEquals(null, Tunnel.forwardedLink("http://localhost:8097/", Tunnel.parseForwards("8097 -> otherhost:8097")))

        // the link with the token wins, whatever the order
        val plain = "http://localhost:18097/"
        val token = "http://localhost:18097/?token=abc"
        assertEquals(token, Tunnel.preferredLink(plain, token))
        assertEquals(token, Tunnel.preferredLink(token, plain))
        assertEquals(token, Tunnel.preferredLink(token, "http://localhost:18097/lab"))
        assertEquals("http://localhost:18097/lab?x=1", Tunnel.preferredLink("http://localhost:18097/lab", "http://localhost:18097/lab?x=1"))
        assertEquals("http://localhost:18888/?token=z", Tunnel.preferredLink(token, "http://localhost:18888/?token=z"))  // another server
        // a link with a token is never given up for one without: that is also what keeps a link a piece
        // of output cut off in the middle ("http://localhost:18" so far) from replacing the good one
        assertEquals(token, Tunnel.preferredLink(token, "http://localhost:18888/"))
        assertEquals(plain, Tunnel.preferredLink(null, plain))
    }

    @Test
    fun coloursAndOtherTerminalEscapesAreTakenOutFirst() {
        assertEquals("http://localhost:18097/?token=ab-C_9", Tunnel.forwardedLink(
            Tunnel.plain("open \u001B[1;34mhttp://localhost:8097/?token=ab-C_9\u001B[0m"), fw))
        assertEquals("open the page", Tunnel.plain("\u001B]0;a window title\u0007open\u0008 the\tpage\u001B[2K"))
    }

    @Test
    fun theHostsOwnNameAndAddressesCountAsItself() {
        val names = setOf("web2", "web2.psi.ch", "129.129.1.2")
        assertEquals("http://localhost:18097/?token=x",
                     Tunnel.forwardedLink("eco web on http://web2.psi.ch:8097/?token=x", fw, names))
        assertEquals("http://localhost:18097/?token=x",
                     Tunnel.forwardedLink("http://web2:8097/?token=x", fw, names))
        assertEquals("http://localhost:18097/", Tunnel.forwardedLink("http://0.0.0.0:8097/", fw, names))
        assertEquals(null, Tunnel.forwardedLink("http://other.psi.ch:8097/?token=x", fw, names))
        assertTrue(Tunnel.isLocal("129.129.1.2", names))
        assertTrue(!Tunnel.isLocal("129.129.9.9", names))
    }

    @Test
    fun whatTheTerminalSendsBecomesLinesAgain() {
        // CR LF and a lone CR (a line being rewritten) end a line; what follows waits for its end
        assertEquals(listOf("one", "two") to "three",
                     Tunnel.splitOutput("one\r\ntwo\rthree").let { (l, r) -> l.filter { it.isNotBlank() } to r })
        // what arrived before the line end is one line, token and all (lines the terminal itself broke
        // are put together again by LinkScanner, see LinkScannerTest)
        val long = "x".repeat(Tunnel.COMMAND_COLUMNS - 20) + "open http://localhost:8888/lab?to"
        val (lines, rest) = Tunnel.splitOutput(long + "ken=abc\r\n")
        assertEquals("", rest)
        assertEquals(1, lines.size)
        assertEquals("http://localhost:8888/lab?token=abc", Tunnel.links(lines[0]).single().onHost())
        // what has arrived of a line so far is given back, escapes and all, to be finished later
        assertEquals(listOf<String>() to "open \u001B[1mhttp://localhost:8888/", Tunnel.splitOutput("open \u001B[1mhttp://localhost:8888/"))
    }

    @Test
    fun theBrowserStandInPrintsWhatAProgramWantedToOpen() {
        assumeTrue("no /bin/sh here", File("/bin/sh").exists())
        val dir = Files.createTempDirectory("hoppla-standin").toFile()
        try {
            for (opener in listOf("xdg-open", "sensible-browser",
                                  "python3 -c 'import webbrowser; webbrowser.open(\"%s\")'")) {
                val call = if ("%s" in opener) opener.replace("%s", URL_WITH_TOKEN)
                           else "$opener '$URL_WITH_TOKEN'"
                val script = Tunnel.standInLines(dir.absolutePath) + call
                val p = ProcessBuilder("/bin/sh", "-c", script).redirectErrorStream(true).start()
                val said = p.inputStream.bufferedReader().readText().trim()
                p.waitFor()
                println("$opener -> $said")
                assertEquals(URL_WITH_TOKEN, Tunnel.wantedByCommand(said), "what $opener printed: $said")
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun theAddressTheCommandWantedToOpenBeatsThePrintedOnes() {
        assertEquals("http://localhost:8888/lab?token=x",
                     Tunnel.wantedByCommand("hoppla-open: http://localhost:8888/lab?token=x"))
        assertEquals("file:///tmp/jpserver-8888-open.html",
                     Tunnel.wantedByCommand("| hoppla-open: file:///tmp/jpserver-8888-open.html"))
        assertEquals(null, Tunnel.wantedByCommand("serving at http://localhost:8888/"))
        assertEquals("http://localhost:18888/lab?token=x", Tunnel.preferredLink(
            "http://localhost:18888/?token=x", "http://localhost:18888/lab?token=x", wanted = true))
    }
}

class PromptTest {
    @Test
    fun passwordPromptsAreRecognizedByText() {
        for (p in listOf("Password:", "(someone@hopx.psi.ch) Password: ", "Passwort:", "Enter passphrase"))
            assertTrue(Tunnel.isPasswordPrompt(p), p)
        for (p in listOf("Verification code:", "Enter MFA code", "OTP:"))
            assertTrue(!Tunnel.isPasswordPrompt(p), p)
    }
}

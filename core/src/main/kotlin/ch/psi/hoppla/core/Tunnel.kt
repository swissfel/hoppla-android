package ch.psi.hoppla.core

import com.jcraft.jsch.ChannelDirectTCPIP
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ChannelShell
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import com.jcraft.jsch.UIKeyboardInteractive
import com.jcraft.jsch.UserInfo
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.concurrent.thread

/**
 * Same design as the desktop Hoppla:
 *  1. an interactive "setup connection" to hopx (shell with a pty, password + MFA) that stays open;
 *     hopx only lets tunnels through while it is open, and allows one per user
 *  2. SSH logins hop by hop through that connection: a cluster (Ra), or a chain such as
 *     beamline-gw -> beamline-console (each name is resolved on the host before it)
 *  3. proxies / forwards that open channels on the last host's connection
 *  4. optionally a command on the last host (e.g. starting the service a forward leads to),
 *     with a terminal, so that it ends when the connection does
 * hopx blocks addresses after failed or frequent logins, so: one attempt per connect,
 * never an automatic reconnect, and a pause between attempts (RateLimit).
 *
 * Inside the PSI network the gateway is not needed: with [Route.AUTO] the first hop is tried directly
 * first (an SSH greeting within [TunnelConfig.directProbeMs]), and 1. is skipped when it answers.
 * The check never contacts the gateway, so it costs no login there.
 */
data class Forward(val localPort: Int, val host: String, val port: Int)

/** A link in a command's output, as seen from the host that printed it (see [Tunnel.links]). */
data class Link(
    val scheme: String, val host: String, val port: Int, val rest: String, val explicitPort: Boolean,
) {
    /** The same page as it is opened on this device, through the forward that ends at [localPort]. */
    fun on(localPort: Int) = "$scheme://localhost:$localPort$rest"
    fun origin() = "$scheme://$host" + if (explicitPort) ":$port" else ""
    /** The address as it stands on the host that printed it. */
    fun onHost() = origin() + rest
}

enum class Route {
    AUTO,  // directly if the first hop answers, otherwise through the gateway
    GATEWAY,  // always through the gateway
    DIRECT,  // never through the gateway (inside the PSI network)
}

data class TunnelConfig(
    val user: String,
    val gateway: String = "hopx.psi.ch",
    val gatewayPort: Int = 22,
    /** Hosts to hop through after the gateway ("host" or "host:port"); proxies run on the last one. */
    val hops: List<String> = listOf("ra.psi.ch"),
    val httpProxyPort: Int = 8080,
    val socksPort: Int = 1080,
    val forwards: List<Forward> = emptyList(),
    /** Run on the last host once connected (with a terminal), stopped on disconnect; "" = none. */
    val command: String = "",
    val route: Route = Route.AUTO,
    /** [Route.AUTO]: how long the first hop has to answer directly. */
    val directProbeMs: Int = 2000,
)

/** How the tunnel asks the person in front of the screen. Return null to cancel. */
interface Prompter {
    /** [offerRemember]: show a "remember password" option; the answer says whether it was ticked. */
    fun ask(title: String, prompt: String, secret: Boolean, offerRemember: Boolean = false): Answer?
    fun confirm(title: String, question: String): Boolean
}

data class Answer(val text: String, val remember: Boolean = false)

/** Where remembered passwords live (Android: encrypted with the Android Keystore). */
interface PasswordStore {
    fun get(key: String): String?
    fun put(key: String, value: String)
    fun remove(key: String)
}

object NoPasswordStore : PasswordStore {
    override fun get(key: String): String? = null
    override fun put(key: String, value: String) {}
    override fun remove(key: String) {}
}

enum class State { DISCONNECTED, CONNECTING, CONNECTED }

class TunnelException(message: String) : Exception(message)

/** A connection to host:port inside PSI, opened through the cluster. */
class Stream(val input: InputStream, val output: OutputStream, private val onClose: () -> Unit) {
    fun close() = runCatching { onClose() }.let { }
}

class Tunnel(
    private val cfg: TunnelConfig,
    private val prompter: Prompter,
    private val dataDir: File,
    private val log: (String) -> Unit = {},
    private val passwords: PasswordStore = NoPasswordStore,
) {
    @Volatile var state = State.DISCONNECTED
        private set
    var onState: (State, String) -> Unit = { _, _ -> }
    /** A link to a forwarded port appeared in the command's output (already pointing at the phone port). */
    var onLink: (String) -> Unit = {}
    /** Ports of the command's links forwarded by themselves: "host:port" there -> port on the phone. */
    private val autoForwards = java.util.concurrent.ConcurrentHashMap<String, Int>()
    @Volatile private var lastLink: String? = null
    /** What the last host calls itself, so its own name in a link ("http://web2:8097/") is recognised. */
    private val hostNames = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /** Addresses the command printed that are not this host: said once each, not with every line. */
    private val elsewhere = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /** The browser stand-in put on the host in front of the command (see [browserStandIn]). */
    @Volatile private var standInDir: String? = null

    init {
        if (System.getProperty("hoppla.debug") == "1" || DEBUG) {
            JSch.setLogger(object : com.jcraft.jsch.Logger {
                override fun isEnabled(level: Int) = level >= com.jcraft.jsch.Logger.INFO
                override fun log(level: Int, message: String) = log("jsch: $message")
            })
        }
    }

    private val jsch = JSch().apply {
        dataDir.mkdirs()
        val kh = File(dataDir, "known_hosts").apply { if (!exists()) createNewFile() }
        setKnownHosts(kh.absolutePath)
    }
    private var gateway: Session? = null
    private var cluster: Session? = null  // the last hop
    private val hopSessions = mutableListOf<Session>()
    private val route get() = cfg.hops.joinToString(" \u2192 ") { hostPort(it).first }
    private var shell: ChannelShell? = null
    private var command: ChannelExec? = null
    private val servers = mutableListOf<ProxyServer>()
    @Volatile private var stopping = false
    @Volatile private var direct = false  // this connection skipped the gateway

    val rateLimit = RateLimit(File(dataDir, "ratelimit.properties"))

    /** Blocks until connected (or throws TunnelException). Call from a background thread. */
    fun connect() {
        check(state == State.DISCONNECTED) { "already connected" }
        if (cfg.hops.isEmpty()) throw TunnelException("No host to hop through.")
        stopping = false
        lastLink = null
        autoForwards.clear()
        hostNames.clear()
        elsewhere.clear()
        val (firstHost, firstPort) = hostPort(cfg.hops.first())
        direct = when (cfg.route) {
            Route.DIRECT -> true
            Route.GATEWAY -> false
            Route.AUTO -> {
                setState(State.CONNECTING, "Checking whether $firstHost answers directly...")
                answersDirectly(firstHost, firstPort).also {
                    log(if (it) "$firstHost answers directly (inside the network): not using ${cfg.gateway}."
                        else "$firstHost does not answer directly: going through ${cfg.gateway}.")
                }
            }
        }
        if (!direct) {
            rateLimit.waitSeconds().let { if (it > 0) throw TunnelException(RateLimit.message(it)) }
            setState(State.CONNECTING, "Connecting to ${cfg.gateway}...")
            rateLimit.attempt()
        }
        var peer = "the gateway"  // who the network errors below are about
        try {
            var prev: Session? = null
            if (!direct) {
                val gw = login(cfg.gateway, cfg.gatewayPort, null, "PSI gateway (${cfg.gateway})",
                               "keyboard-interactive")
                gateway = gw
                rateLimit.success()
                openSetupConnection(gw)
                Thread.sleep(1500)  // let hopx open the way in before we use it
                prev = gw
            }
            for (hop in cfg.hops) {
                val (host, port) = hostPort(hop)
                setState(State.CONNECTING, "Logging in to $host...")
                peer = host
                prev = if (prev == null) {
                    login(host, port, host, host, HOP_METHODS)
                } else {
                    val local = prev.setPortForwardingL("127.0.0.1", 0, host, port)
                    login("127.0.0.1", local, host, host, HOP_METHODS)
                }
                hopSessions += prev
            }
            val cl = prev!!
            cluster = cl
            for (f in cfg.forwards) {
                try {
                    cl.setPortForwardingL("127.0.0.1", f.localPort, f.host, f.port)
                } catch (e: JSchException) {
                    throw TunnelException("Port ${f.localPort} on this device is already in use by another app; " +
                                          "choose another one for the forward to ${f.host}:${f.port}.")
                }
            }
            servers += HttpProxyServer(cfg.httpProxyPort, ::open, log).also { it.start() }
            servers += Socks5Server(cfg.socksPort, ::open, log).also { it.start() }
            if (cfg.forwards.isNotEmpty()) log("Port forwards: ${describeForwards(cfg.forwards)} (on ${hostPort(cfg.hops.last()).first}).")
            if (cfg.command.isNotBlank()) {
                learnHostNames(cl)
                runCommand(cl, cfg.command.trim())
            }
            setState(State.CONNECTED, if (direct) "Connected directly through $route." else "Connected through $route.")
            watch()
        } catch (e: Exception) {
            log("error: $e")
            val msg = explain(e, peer)
            if (msg == LOGIN_FAILED && !direct && gateway == null) rateLimit.failure()
            disconnect(quiet = true)
            setState(State.DISCONNECTED, msg)
            throw TunnelException(msg)
        }
    }

    /**
     * Ends everything at once for the user; the SSH connections are closed in the background, because
     * closing a connection whose network is gone (e.g. after switching from Wi-Fi to mobile data) can
     * block for minutes.
     */
    fun disconnect(quiet: Boolean = false) {
        stopping = true
        val cmd = command
        val cl = cluster
        val standIn = standInDir
        standInDir = null
        val hops = hopSessions.toList().asReversed()
        val sh = shell
        val gw = gateway
        command = null
        hopSessions.clear()
        cluster = null; shell = null; gateway = null
        servers.forEach { it.stop() }  // local, quick: frees the proxy ports right away
        servers.clear()
        (hops + listOfNotNull(gw)).forEach { releaseLocalPorts(it) }  // the forwards' ports too, for a quick reconnect
        if (!quiet) setState(State.DISCONNECTED, "Disconnected.")
        thread(isDaemon = true, name = "hoppla-close") {
            cmd?.let { ch ->  // first: it may be serving what the forwards lead to
                runCatching { ch.sendSignal("HUP") }
                runCatching { ch.disconnect() }  // closes its terminal: the command gets SIGHUP from it too
            }
            if (cl != null && standIn != null) runCatching { ask(cl, "rm -rf '$standIn'", 3000) }
            hops.forEach { runCatching { it.disconnect() } }
            runCatching { sh?.disconnect() }
            runCatching { gw?.disconnect() }
        }
    }

    /** Opens host:port inside PSI through the cluster connection. */
    fun open(host: String, port: Int): Stream {
        val s = cluster ?: throw TunnelException("not connected")
        val ch = s.openChannel("direct-tcpip") as ChannelDirectTCPIP
        ch.setHost(host)
        ch.setPort(port)
        val input = ch.inputStream
        val output = ch.outputStream
        ch.connect(15000)
        return Stream(input, output) { ch.disconnect() }
    }

    // ------------------------------------------------------------------ internals

    /**
     * Whether host:port answers with an SSH greeting within [TunnelConfig.directProbeMs] (name lookup
     * included): only then is it reachable without the gateway. A captive portal or firewall that
     * accepts any connection does not count.
     */
    private fun answersDirectly(host: String, port: Int): Boolean {
        var ok = false
        val probe = thread(isDaemon = true, name = "hoppla-probe") {
            ok = runCatching {
                Socket().use { s ->
                    s.connect(InetSocketAddress(host, port), cfg.directProbeMs)
                    s.soTimeout = cfg.directProbeMs
                    val greeting = ByteArray(1024)
                    var n = 0
                    val input = s.getInputStream()
                    // servers may send other lines before "SSH-2.0-..."
                    while (n < greeting.size) {
                        val r = input.read(greeting, n, greeting.size - n)
                        if (r < 0) break
                        n += r
                        val text = String(greeting, 0, n, Charsets.ISO_8859_1)
                        if (text.lines().any { it.startsWith("SSH-") }) return@use true
                    }
                    false
                }
            }.getOrDefault(false)
        }
        probe.join(cfg.directProbeMs * 2L)
        return ok
    }

    private fun setState(s: State, message: String) {
        state = s
        log(message)
        onState(s, message)
    }

    private fun login(host: String, port: Int, alias: String?, label: String, methods: String): Session {
        val s = jsch.getSession(cfg.user, host, port)
        if (alias != null) s.hostKeyAlias = alias
        s.setConfig("PreferredAuthentications", methods)
        s.setConfig("StrictHostKeyChecking", "ask")  // new hosts: accepted below; changed keys: refused
        s.setConfig("MaxAuthTries", MAX_TRIES.toString())  // a few tries for typos, then stop (lockout)
        s.serverAliveInterval = 30_000
        s.serverAliveCountMax = 3
        val asker = Asker(label, "${cfg.user}@$label")
        s.userInfo = asker
        s.connect(30_000)
        asker.loggedIn()
        return s
    }

    /**
     * The command of [TunnelConfig.command] on the last host: with a terminal (when the channel closes,
     * the terminal hangs up and the command gets SIGHUP, as when an ssh window is closed), its output
     * in the log. It ending does not end the tunnel.
     */
    private fun runCommand(host: Session, text: String) {
        val ch = host.openChannel("exec") as ChannelExec
        ch.setCommand(browserStandIn() + text)
        ch.setPty(true)
        ch.setPtyType("dumb")
        // wide, so programs that wrap their output at the terminal width do not cut links (and their tokens)
        ch.setPtySize(COMMAND_COLUMNS, 40, 0, 0)
        val out = ch.inputStream
        val err = ch.extInputStream  // if the host gives the command no terminal, its errors arrive here
        ch.connect(15_000)
        command = ch
        log("Command on ${hostPort(cfg.hops.last()).first}: $text")
        readOutput("hoppla-command", out, ch)
        readOutput("hoppla-command-errors", err, null)
    }

    /**
     * One of the command's output streams, as it arrives: [LinkScanner] turns the pieces into the lines
     * as they stand on the screen (escapes out, broken lines put together) and into the addresses in
     * them; what to do with each of those is [act].
     */
    private fun readOutput(name: String, stream: InputStream, ch: ChannelExec?) =
        thread(isDaemon = true, name = name) {
            val reader = stream.reader(Charsets.UTF_8)
            val buf = CharArray(4096)
            val scanner = LinkScanner(hostNames)
            while (true) {
                val n = runCatching { reader.read(buf) }.getOrNull() ?: -1
                if (n < 0) break
                val (lines, found) = scanner.feed(String(buf, 0, n))
                for (line in lines) if (line.isNotBlank()) log("| ${line.trimEnd()}")
                found.forEach(::act)
            }
            // a last line without a line end (a server that prints its address and then waits for work)
            val (last, found) = scanner.end()
            if (last.isNotBlank()) log("| ${last.trimEnd()}")
            found.forEach(::act)
            if (ch != null && !stopping) {
                val code = ch.exitStatus
                log("The command ended" + if (code >= 0) " (exit status $code)." else ".")
            }
        }

    /** What one address in the command's output leads to here. */
    private fun act(f: Found) {
        val host = hostPort(cfg.hops.last()).first
        when (f) {
            is Found.Wanted -> {
                log("The command wanted to open ${f.link.onHost()} in a browser.")
                if (!offer(f.link, wanted = true)) {
                    log("Hoppla cannot open that address on this device: no port of $host leads there.")
                }
            }
            is Found.Redirect -> linkInRedirectFile(f.path)
            is Found.Printed -> offer(f.link, wanted = false)
            is Found.Elsewhere -> if (elsewhere.add(f.url)) {
                if (f.wanted) log("The command wanted to open ${f.url} in a browser, " +
                                  "but that address does not lead to $host, so Hoppla cannot open it here.")
                else log("The command printed ${f.url}: that is not $host itself, " +
                         "so Hoppla cannot open it on this device.")
            }
        }
    }

    /**
     * Jupyter does not open its address itself but a small HTML page on the host that forwards to it
     * (file:///.../jpserver-1234-open.html): the address with the token is inside that page, so read it
     * through the connection.
     */
    private fun linkInRedirectFile(url: String) {
        val cl = cluster ?: return
        val path = url.removePrefix("file://").substringBefore('#').substringBefore('?')
        if (path.isEmpty() || !path.startsWith("/") || "'" in path) return
        log("The command wanted to open the page $path; looking for the address in it.")
        val text = runCatching { ask(cl, "cat '$path'", 5000) }.getOrNull().orEmpty()
        val l = links(text, hostNames).firstOrNull()
        if (l == null) log("No address of ${hostPort(cfg.hops.last()).first} in that page.") else offer(l, wanted = true)
    }

    /**
     * Makes [l] reachable on this device and remembers it as the link to open. [wanted]: the command
     * asked a browser for exactly this address, so it beats anything only printed. False when no port
     * on the phone could be made to lead there.
     */
    private fun offer(l: Link, wanted: Boolean): Boolean {
        val local = localPortFor(l) ?: return false
        val url = l.on(local)
        synchronized(this) {
            // servers often print their address first without, then with the token: keep the better one
            val best = preferredLink(lastLink, url, wanted)
            if (best != lastLink) {
                lastLink = best
                onLink(best)
            }
        }
        return true
    }

    /**
     * The port on this device that leads to [l]: a configured forward, or one made now for a port of the
     * host that is not forwarded yet (e.g. Jupyter took 8889 because 8888 was busy), on the same port
     * number here if it is free.
     */
    private fun localPortFor(l: Link): Int? {
        cfg.forwards.firstOrNull { it.port == l.port && isLocal(it.host, hostNames) }?.let { return it.localPort }
        if (l.port < 1024) return null  // not a self-started web service
        val host = cluster ?: return null
        val name = l.host.lowercase().removeSurrounding("[", "]")
        // a service that says 0.0.0.0, [::1] or the host's own name listens on the host the command runs
        // on, so all of them go to localhost there: one forward per port, whichever name a link used
        val target = if (isLocal(name, hostNames)) "localhost" else name
        val key = "$target:${l.port}"
        return autoForwards[key] ?: try {
            val wantedPort = if (portFree(l.port)) l.port else 0
            host.setPortForwardingL("127.0.0.1", wantedPort, target, l.port).also {
                autoForwards[key] = it
                val where = if (target == "localhost") hostPort(cfg.hops.last()).first else target
                log("Port ${l.port} of $where is now reachable on this device as port $it.")
            }
        } catch (e: Exception) {
            log("Could not forward port ${l.port}: ${e.message}")
            null
        }
    }

    /**
     * What the last host calls itself (web2, web2.psi.ch, its addresses), so that a link it prints with
     * its own name instead of localhost is recognised as leading to it.
     */
    private fun learnHostNames(cl: Session) {
        addHostName(hostPort(cfg.hops.last()).first.lowercase())
        val answer = runCatching { ask(cl, "hostname; hostname -f; hostname -I", 8000) }.getOrNull().orEmpty()
        answer.split(Regex("""\s+""")).forEach { addHostName(it.trim().lowercase()) }
        log("Links of the command to localhost" +
            hostNames.sorted().joinToString("") { ", $it" } + " lead to this host.")
    }

    private fun addHostName(name: String) {
        if (name.isEmpty() || name.length > 80 || !name.all { it.isLetterOrDigit() || it in "-._:" }) return
        hostNames += name
        val short = name.substringBefore('.')
        if (short.any { it.isLetter() }) hostNames += short  // "web2" as well as "web2.psi.ch", but not "129"
    }

    /**
     * A browser stand-in on the host, put in front of the command: programs that open their page
     * themselves (Jupyter, eco) find it instead of a real browser and print the address they wanted to
     * open, which is the one with the token. Everything that follows BROWSER (Python's webbrowser, so
     * Jupyter and eco) or calls xdg-open is covered. In a shell that is not sh-like these lines fail
     * quietly, one by one, and the command runs as it did before.
     */
    private fun browserStandIn(): String {
        val dir = "/tmp/hoppla-" + cfg.user.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(32) +
                  "-" + java.util.UUID.randomUUID().toString().take(8)
        standInDir = dir
        return standInLines(dir)
    }

    /** Runs a short command on [s] and gives what it says (empty if it says nothing within [ms]). */
    private fun ask(s: Session, cmd: String, ms: Long = 5000): String {
        val ch = s.openChannel("exec") as ChannelExec
        ch.setCommand(cmd)
        val input = ch.inputStream
        ch.connect(10_000)
        val text = StringBuilder()
        val buf = ByteArray(4096)
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end && text.length < 200_000) {
            if (input.available() > 0) {
                val n = input.read(buf)
                if (n < 0) break
                text.append(String(buf, 0, n, Charsets.UTF_8))
            } else if (ch.isClosed) break
            else Thread.sleep(50)
        }
        runCatching { ch.disconnect() }
        return text.toString()
    }

    /** Stop the local listeners of a session's port forwards (local only, never blocks on the network). */
    private fun releaseLocalPorts(s: Session) {
        runCatching {
            for (f in s.portForwardingL) {  // "localPort:host:hostPort"
                f.substringBefore(":").toIntOrNull()?.let { runCatching { s.delPortForwardingL("127.0.0.1", it) } }
            }
        }
    }

    private fun portFree(port: Int) = runCatching {
        java.net.ServerSocket(port, 1, java.net.InetAddress.getByName("127.0.0.1")).close()
    }.isSuccess

    /** hopx needs an interactive session with its own terminal before it forwards anything. */
    private fun openSetupConnection(gw: Session) {
        val sh = gw.openChannel("shell") as ChannelShell
        sh.setPty(true)
        sh.setPtyType("xterm")
        val fromRemote = sh.inputStream
        val toRemote = sh.outputStream
        sh.connect(15_000)
        shell = sh
        thread(isDaemon = true, name = "hopx-session") {
            val buf = ByteArray(4096)
            var recent = ""
            while (true) {
                val n = runCatching { fromRemote.read(buf) }.getOrDefault(-1)
                if (n < 0) break
                val text = String(buf, 0, n, Charsets.UTF_8)
                log(text.trimEnd())
                recent = (recent + text).takeLast(600)
                if (YES_NO.containsMatchIn(recent)) {
                    val question = recent.replace("\r", "").lines().filter { it.isNotBlank() }.takeLast(3)
                    recent = ""
                    val yes = prompter.confirm("PSI gateway", question.joinToString("\n"))
                    runCatching { toRemote.write(if (yes) "y\n".toByteArray() else "n\n".toByteArray()); toRemote.flush() }
                }
            }
        }
    }

    /** Reports when the gateway session or a hop ends (network loss, 12 h limit, other login). */
    private fun watch() = thread(isDaemon = true, name = "hopx-watch") {
        while (!stopping) {
            Thread.sleep(2000)
            val gw = direct || gateway?.isConnected == true
            val sh = direct || shell?.isClosed == false
            val cl = cluster != null && hopSessions.all { it.isConnected }
            if (!(gw && sh && cl) && !stopping) {
                log("connection check: gateway=$gw setup-session=$sh cluster=$cl")
                disconnect(quiet = true)
                setState(State.DISCONNECTED, if (direct) "The connection ended." else
                        "The connection ended. Only one hopx session per user is allowed, " +
                        "and sessions end after 12 hours.")
                break
            }
        }
    }

    private inner class Asker(private val label: String, private val key: String) : UserInfo, UIKeyboardInteractive {
        private var password: String? = null
        private var asks = 0  // password prompts so far in this login
        private var codeAsks = 0  // MFA code prompts so far
        private var usedSaved = false
        private var typed: Answer? = null

        /** First prompt: the remembered password, if any; then ask, saying which try it is. */
        private fun askPassword(prompt: String): String? {
            asks++
            if (asks == 1) {
                passwords.get(key)?.let {
                    usedSaved = true
                    log("Using the saved password for $label.")
                    return it
                }
            }
            if (usedSaved && asks == 2) {
                passwords.remove(key)  // changed password: forget the old one
                log("The saved password for $label did not work and was removed.")
            }
            val again = if (asks > 1) "Login failed, please try again (attempt $asks of $MAX_TRIES).\n\n" else ""
            val answer = prompter.ask(label, again + prompt, secret = true, offerRemember = true) ?: return null
            typed = answer
            return answer.text
        }

        fun loggedIn() {
            val t = typed ?: return
            if (t.remember) {
                passwords.put(key, t.text)
                log("Password for $label saved on this device.")
            }
        }

        override fun promptKeyboardInteractive(
            destination: String?, name: String?, instruction: String?,
            prompt: Array<String>, echo: BooleanArray,
        ): Array<String>? {
            val answers = prompt.indices.map { i ->
                val p = prompt[i].trim()
                // some servers do not mark the password as secret: decide by the text as well
                if (!echo[i] || isPasswordPrompt(p)) {
                    askPassword(p) ?: return null
                } else {
                    codeAsks++
                    val again = if (codeAsks > 1) "Login failed, please try again.\n\n" else ""
                    prompter.ask(label, again + p + "\n\n(the MFA code from Microsoft Authenticator)", secret = false)
                        ?.text ?: return null
                }
            }
            return answers.toTypedArray()
        }

        override fun promptPassword(message: String?): Boolean {
            // the cluster is reached through a local forward: show its real name, not 127.0.0.1:port
            val text = (message ?: "Password").replace(Regex("""@127\.0\.0\.1(:\d+)?"""), "@$label")
            password = askPassword(text)
            return password != null
        }

        override fun getPassword(): String? = password
        override fun promptPassphrase(message: String?) = false
        override fun getPassphrase(): String? = null

        override fun promptYesNo(message: String): Boolean = when {
            "IDENTIFICATION HAS CHANGED" in message -> false  // possible attack: refuse
            "authenticity of host" in message -> true  // first contact: remember the key
            else -> prompter.confirm(label, message)
        }

        override fun showMessage(message: String?) {
            if (!message.isNullOrBlank()) log(message)
        }
    }

    companion object {
        @JvmStatic var DEBUG = false
        const val MAX_TRIES = 3
        private const val HOP_METHODS = "publickey,keyboard-interactive,password"

        fun isPasswordPrompt(p: String) =
            listOf("password", "passwort", "kennwort", "mot de passe", "passphrase").any { it in p.lowercase() }

        /** "host" or "host:port" -> (host, port) */
        fun hostPort(s: String, default: Int = 22): Pair<String, Int> {
            val t = s.trim()
            val i = t.lastIndexOf(':')
            return if (i > 0 && t.substring(i + 1).toIntOrNull() != null) t.substring(0, i) to t.substring(i + 1).toInt()
                   else t to default
        }

        /** "beamline-gw, beamline-console" or "beamline-gw -> beamline-console" -> list of hops */
        fun parseHops(s: String): List<String> =
            s.split(",", "->", "\u2192", " ").map { it.trim() }.filter { it.isNotEmpty() }

        /**
         * "8888 -> localhost:8888, 5901 -> somehost:5900" -> forwards (separated by commas, semicolons or
         * new lines; "->", "→" or "=" between the two sides). A bare port ("8888") means localhost:8888.
         * The target is resolved on the last host, so "localhost" is that host itself.
         */
        fun parseForwards(s: String): List<Forward> =
            s.split(",", ";", "\n").map { it.trim() }.filter { it.isNotEmpty() }.map { entry ->
                val parts = entry.split("->", "→", "=").map { it.trim() }
                val local = parts[0].toIntOrNull()
                require(parts.size <= 2 && local != null && local in 1..65535) {
                    "Not a port forward: \"$entry\" (e.g. 8888 -> localhost:8888)"
                }
                val target = parts.getOrNull(1)?.let { if (it.startsWith(":")) "localhost$it" else it }
                val (host, port) = if (target == null) "localhost" to local else hostPort(target, default = -1)
                require(host.isNotEmpty() && port in 1..65535) { "Missing or wrong target port in \"$entry\"" }
                Forward(local, host, port)
            }

        const val COMMAND_COLUMNS = 500

        /** What the browser stand-in on the host prints instead of opening a page (see browserStandIn). */
        const val WANTED = "hoppla-open:"
        private val WANTED_LINE = Regex("""\Qhoppla-open:\E\s*(\S+)""")

        /**
         * The lines that put the browser stand-in into [dir], one after the other, each on its own so
         * that a shell that cannot do one of them (csh, fish) simply goes on to the next.
         */
        fun standInLines(dir: String): String = listOf(
            "mkdir -p $dir",
            // the "@" becomes "!" in tr: a literal one would start history expansion in a csh-like shell
            "printf '#@/bin/sh\\necho \"$WANTED \$*\"\\n' | tr @ '\\041' > $dir/xdg-open",
            "chmod +x $dir/xdg-open",
            "ln -sf xdg-open $dir/sensible-browser",
            "ln -sf xdg-open $dir/x-www-browser",
            "ln -sf xdg-open $dir/www-browser",
            "export BROWSER=$dir/xdg-open",
            "export PATH=$dir:\$PATH",
        ).joinToString("") { "$it 2>/dev/null; " }

        /** The address the command asked a browser to open, if [line] is the stand-in's answer. */
        fun wantedByCommand(line: String): String? =
            WANTED_LINE.find(line)?.groupValues?.get(1)?.trimEnd('.', ',', ';', ')', '>', '"', '\'')

        /** localhost under all its names; a server that listens on every address of the host says 0.0.0.0. */
        val LOCAL_NAMES = setOf("localhost", "127.0.0.1", "0.0.0.0", "::", "::1")

        /**
         * Whether [host] in a link means the host that printed it. [names]: what that host calls itself
         * (name, full name and addresses, see learnHostNames), so that "http://web2:8097/" counts too.
         */
        fun isLocal(host: String, names: Set<String> = emptySet()): Boolean {
            val h = host.lowercase().removeSurrounding("[", "]")
            return h in LOCAL_NAMES || h.startsWith("127.") || h in names || h.substringBefore('.') in names
        }

        private val URL = Regex("""(https?)://(\[[0-9A-Fa-f:]+]|[A-Za-z0-9._-]+)(?::(\d+))?(/[^\s"'<>]*)?""")

        /**
         * The links in [text], by default only those leading to the host that printed them, e.g.
         * "http://localhost:8889/lab?token=x" or "http://web2.psi.ch:8097/?token=x".
         */
        fun links(text: String, names: Set<String> = emptySet(), onlyLocal: Boolean = true): List<Link> =
            URL.findAll(text).map { m ->
                val (scheme, host, portText, rest) = m.destructured
                // "see http://web2:8097/x." and "(http://web2:8097)": the punctuation is not the address
                Link(scheme, host.trimEnd('.', '-'), portText.toIntOrNull() ?: if (scheme == "https") 443 else 80,
                     rest.trimEnd('.', ',', ';', ':', ')', ']', '>', '"', '\''), portText.isNotEmpty())
            }.filter { !onlyLocal || isLocal(it.host, names) }.toList()

        /**
         * The finished lines in [text], as they stand on the screen, and what is left over at the end
         * (the beginning of a line whose end has not arrived yet). A terminal ends a line with CR LF,
         * and a CR of its own rewrites the line, so both end a line here. A line the terminal broke at
         * its width is put together again by [LinkScanner], which sees the lines of the whole stream.
         */
        fun splitOutput(text: String): Pair<List<String>, String> {
            // a CR at the very end may be the first half of a CR LF whose LF is in the next piece
            if (text.endsWith("\r")) return splitOutput(text.dropLast(1)).let { (l, r) -> l to r + "\r" }
            val pieces = text.replace("\r\n", "\n").split('\n', '\r')
            return pieces.dropLast(1).map { plain(it) } to pieces.last()
        }

        /**
         * A line as it stands on the screen: colours, cursor moves and other control characters removed.
         * [finished]: false for a line whose end has not arrived yet - an escape sequence that is still
         * on its way is then cut off instead of being taken apart (its last characters would otherwise
         * end up in the link, e.g. a token followed by the "0" of a closing "\u001B[0m").
         */
        fun plain(line: String, finished: Boolean = true): String =
            ESCAPES.replace((if (finished) line else UNFINISHED.replace(line, "")).replace('\t', ' '), "")

        /** An escape sequence at the end of a line that has not arrived in full (see [plain]). */
        private val UNFINISHED = Regex("\u001B(\\[[0-9;?]*[ -/]*|][^\u0007\u001B]*|)$")

        private val ESCAPES = Regex(
            "\u001B\\[[0-9;?]*[ -/]*[@-~]" +                   // colours, cursor moves (CSI)
            "|\u001B][^\u0007\u001B]*(?:\u0007|\u001B\\\\)?" +  // window titles and the like (OSC)
            "|\u001B[@-_]" +                                    // other two-character escapes
            "|[\u0000-\u0008\u000B-\u001F\u007F]")              // single control characters

        /**
         * Which of two links from the command's output to use. A link with a token beats one without,
         * and never the other way round - that is also what keeps a link that a piece of output cut off
         * from replacing the good one. Otherwise a link to another server is newer news and replaces the
         * old one, and for the same server (scheme, host and port) a longer link that starts with the
         * other wins (".../lab?token=x" over ".../lab"). [wanted] beats everything: an address the
         * command itself asked a browser for (the notebook it opens, not just the server).
         */
        fun preferredLink(old: String?, new: String, wanted: Boolean = false): String {
            if (old == null || wanted) return new
            fun origin(u: String) = u.substringBefore("://") + "://" + u.substringAfter("://").substringBefore("/").substringBefore("?")
            val oldToken = "token=" in old
            val newToken = "token=" in new
            return when {
                newToken && !oldToken -> new
                oldToken && !newToken -> old
                origin(old) != origin(new) -> new  // another server: newer news
                new.length > old.length && new.startsWith(old.trimEnd('/')) -> new
                else -> old
            }
        }

        /**
         * The first link in [line] that one of [forwards] leads to, as it is opened on this device:
         * "http://localhost:8097/?token=x" with "18097 -> localhost:8097" gives
         * "http://localhost:18097/?token=x". Links to ports that are not forwarded give null.
         */
        fun forwardedLink(line: String, forwards: List<Forward>, names: Set<String> = emptySet()): String? {
            for (l in links(line, names)) {
                val f = forwards.firstOrNull { it.port == l.port && isLocal(it.host, names) } ?: continue
                return l.on(f.localPort)
            }
            return null
        }

        fun describeForwards(forwards: List<Forward>) =
            forwards.joinToString(", ") { "${it.localPort} → ${it.host}:${it.port}" }

        const val LOGIN_FAILED ="Login failed: wrong user name, password or MFA code."
        private val YES_NO = Regex("""\((y|yes)\s*/\s*(n|no)\)|\[(y|yes)\s*/\s*(n|no)]""", RegexOption.IGNORE_CASE)

        /** A message for the person; [peer]: who the network errors are about ("the gateway" or a host name). */
        fun explain(e: Throwable, peer: String = "the gateway"): String {
            val m = (e.message ?: e.toString())
            val Peer = if (peer.startsWith("the ")) peer.replaceFirstChar { it.uppercase() } else peer
            return when {
                e is TunnelException -> m
                "Auth cancel" in m -> "Login cancelled."
                "Auth fail" in m || "Too many authentication" in m -> LOGIN_FAILED
                "HostKey has been changed" in m || "reject HostKey" in m ->
                    "The server's identity changed. Contact PSI IT before connecting again."
                "UnknownHost" in m || "UnknownHostException" in e.javaClass.name -> "Cannot find $peer. Are you online?"
                "timeout" in m.lowercase() -> "No answer from $peer. Check your connection."
                "Connection refused" in m -> "$Peer refused the connection."
                "channel is not opened" in m || "open failed" in m ->
                    if (peer == "the gateway") "The gateway refused the connection to the cluster. Do you have access to it?"
                    else "The connection to $peer was refused on the way. Do you have access to it?"
                "connection is closed by foreign host" in m -> "$Peer closed the connection."
                "Connection reset" in m && peer != "the gateway" -> "$Peer closed the connection at once."
                "Connection reset" in m -> "The gateway closed the connection at once. It blocks addresses after " +
                        "too many or failed logins; wait a while before trying again."
                else -> m
            }
        }
    }
}

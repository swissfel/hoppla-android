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
    /** Ports the command's links pointed at that were forwarded by themselves: port on the host -> on the phone. */
    private val autoForwards = java.util.concurrent.ConcurrentHashMap<Int, Int>()
    @Volatile private var lastLink: String? = null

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
            if (cfg.command.isNotBlank()) runCommand(cl, cfg.command.trim())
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
        ch.setCommand(text)
        ch.setPty(true)
        ch.setPtyType("dumb")
        // wide, so programs that wrap their output at the terminal width do not cut links (and their tokens)
        ch.setPtySize(COMMAND_COLUMNS, 40, 0, 0)
        val out = ch.inputStream
        ch.connect(15_000)
        command = ch
        log("Command on ${hostPort(cfg.hops.last()).first}: $text")
        thread(isDaemon = true, name = "hoppla-command") {
            val lines = out.bufferedReader(Charsets.UTF_8)
            while (true) {
                val line = runCatching { lines.readLine() }.getOrNull() ?: break
                if (line.isNotBlank()) log("| ${line.trimEnd()}")
                (forwardedLink(line, cfg.forwards) ?: autoForwardedLink(line))?.let { found ->
                    // servers often print their address first without, then with the token: keep the better one
                    val best = preferredLink(lastLink, found)
                    if (best != lastLink) {
                        lastLink = best
                        onLink(best)
                    }
                }
            }
            if (!stopping) {
                val code = ch.exitStatus
                log("The command ended" + if (code >= 0) " (exit status $code)." else ".")
            }
        }
    }

    /**
     * A link from the command to a port on its host that is not forwarded (e.g. Jupyter took 8889 because
     * 8888 was busy): forward that port now, on the same port number on the phone if it is free, and give
     * the link as it opens on the phone.
     */
    private fun autoForwardedLink(line: String): String? {
        val host = cluster ?: return null
        for ((scheme, port, rest) in localLinks(line)) {
            if (port < 1024) continue  // not a self-started web service
            val local = autoForwards[port] ?: try {
                val wanted = if (portFree(port)) port else 0
                host.setPortForwardingL("127.0.0.1", wanted, "localhost", port).also {
                    autoForwards[port] = it
                    log("Port $port of ${hostPort(cfg.hops.last()).first} is now reachable on this device as port $it.")
                }
            } catch (e: Exception) {
                log("Could not forward port $port: ${e.message}")
                continue
            }
            return "$scheme://localhost:$local$rest"
        }
        return null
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

        private val LOCAL_URL = Regex("""(https?)://(localhost|127\.0\.0\.1)(?::(\d+))?(/[^\s"'<>]*)?""")

        /**
         * The first http(s)://localhost link in [line] that one of [forwards] leads to, as it is opened on
         * this device: "http://localhost:8097/?token=x" with "18097 -> localhost:8097" gives
         * "http://localhost:18097/?token=x". Links to ports that are not forwarded give null.
         */
        const val COMMAND_COLUMNS = 500

        /** The localhost links in [line]: (scheme, port, path-and-query), e.g. ("http", 8889, "/lab?token=x"). */
        fun localLinks(line: String): List<Triple<String, Int, String>> = LOCAL_URL.findAll(line).map { m ->
            val (scheme, _, portText, rest) = m.destructured
            Triple(scheme, portText.toIntOrNull() ?: if (scheme == "https") 443 else 80, rest.trimEnd('.', ',', ';', ')', ']'))
        }.toList()

        /**
         * Which of two links from the command's output to use. For the same server (scheme, host and port)
         * a link with a token beats one without, and a longer link that starts with the other beats it
         * (e.g. ".../lab?token=x" over ".../lab"); a link without a token never replaces one with a token.
         * A link to another server is newer news and replaces the old one.
         */
        fun preferredLink(old: String?, new: String): String {
            if (old == null) return new
            fun origin(u: String) = u.substringBefore("://") + "://" + u.substringAfter("://").substringBefore("/").substringBefore("?")
            if (origin(old) != origin(new)) return new
            val oldToken = "token=" in old
            val newToken = "token=" in new
            return when {
                newToken && !oldToken -> new
                oldToken && !newToken -> old
                new.length > old.length && new.startsWith(old.trimEnd('/')) -> new
                else -> old
            }
        }

        fun forwardedLink(line: String, forwards: List<Forward>): String? {
            for (m in LOCAL_URL.findAll(line)) {
                val (scheme, _, portText, rest) = m.destructured
                val port = portText.toIntOrNull() ?: if (scheme == "https") 443 else 80
                val f = forwards.firstOrNull { it.port == port && it.host in setOf("localhost", "127.0.0.1") } ?: continue
                return "$scheme://localhost:${f.localPort}" + rest.trimEnd('.', ',', ';', ')', ']')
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

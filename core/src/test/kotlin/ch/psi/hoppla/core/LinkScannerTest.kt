package ch.psi.hoppla.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The output of the servers Hoppla starts on a host (JupyterLab, "eco web"), as they really print it,
 * fed to [LinkScanner] the way it arrives: whole, and in pieces of any size that cut lines and links
 * in two. What must come out is the address with the token.
 */
class LinkScannerTest {

    /** The host the command runs on, under the names it uses for itself (see Tunnel.learnHostNames). */
    private val names = setOf("ra-l-003", "ra-l-003.psi.ch", "sf-bernina-cons-01", "129.129.1.2")

    /** The address to open after the whole output has arrived in one piece. */
    private fun whole(text: String): String? {
        val s = LinkScanner(names)
        val (_, found) = s.feed(text)
        return LinkScanner.bestOf(found + s.end().second)
    }

    /** The same, but arriving in pieces of [size] characters: a link may be cut in two anywhere. */
    private fun inPieces(text: String, size: Int): String? {
        val s = LinkScanner(names)
        val found = mutableListOf<Found>()
        for (piece in text.chunked(size)) found += s.feed(piece).second
        found += s.end().second
        return LinkScanner.bestOf(found)
    }

    /** In pieces of random size, as a network delivers them. */
    private fun inRandomPieces(text: String, seed: Long): String? {
        val r = java.util.Random(seed)
        val s = LinkScanner(names)
        val found = mutableListOf<Found>()
        var i = 0
        while (i < text.length) {
            val n = 1 + r.nextInt(40)
            found += s.feed(text.substring(i, minOf(i + n, text.length))).second
            i += n
        }
        found += s.end().second
        return LinkScanner.bestOf(found)
    }

    /** However the output is cut up, the same address comes out. */
    private fun check(expected: String?, output: String, what: String) {
        assertEquals(expected, whole(output), "$what, in one piece")
        for (size in listOf(1, 2, 7, 13, 64, 200)) {
            assertEquals(expected, inPieces(output, size), "$what, in pieces of $size")
        }
        for (seed in 1L..20L) assertEquals(expected, inRandomPieces(output, seed), "$what, in random pieces")
        // the same output without the last line end: a server that prints its address and waits for work
        assertEquals(expected, whole(output.trimEnd('\n')), "$what, without a line end at the end")
    }

    private val ECO_WEB = """
        eco web (read-only) on this host, port 8097:
          http://localhost:8097/?token=3f9ce1
        from another machine, forward the port first:
          ssh -L 8097:localhost:8097 sf-bernina-cons-01
    """.trimIndent() + "\n"

    private val JUPYTER = """
        [I 2026-11-11 10:00:00.123 ServerApp] Jupyter Server 2.14.2 is running at:
        [I 2026-11-11 10:00:00.123 ServerApp] http://ra-l-003.psi.ch:8888/lab?token=abc123
        [I 2026-11-11 10:00:00.123 ServerApp]     http://127.0.0.1:8888/lab?token=abc123
        [C 2026-11-11 10:00:00.130 ServerApp]

            To access the server, open this file in a browser:
                file:///home/user/.local/share/jupyter/runtime/jpserver-12345-open.html
            Or copy and paste one of these URLs:
                http://ra-l-003.psi.ch:8888/lab?token=abc123
                http://127.0.0.1:8888/lab?token=abc123
    """.trimIndent() + "\n"

    @Test
    fun ecoWebPrintsItsAddressWithTheToken() {
        check("http://localhost:8097/?token=3f9ce1", ECO_WEB, "eco web")
        // the "ssh -L 8097:localhost:8097 host" hint has no scheme and must not be taken for the address
        check(null, "from another machine, forward the port first:\n  ssh -L 8097:localhost:8097 sf-bernina-cons-01\n",
              "only the ssh -L hint")
    }

    @Test
    fun anotherPortIsFollowed() {
        check("http://localhost:9001/?token=3f9ce1",
              ECO_WEB.replace("8097", "9001"), "eco web --port 9001")
        check("http://localhost:8097/?token=ab",
              "eco web already running: http://localhost:8097/?token=ab\n", "eco web already running")
    }

    @Test
    fun jupyterNamesTheHostItselfFirst() {
        val best = whole(JUPYTER)
        assertTrue(best != null && best.endsWith(":8888/lab?token=abc123"), "JupyterLab: $best")
        check(best, JUPYTER, "JupyterLab")
        // the file:// page it also offers is no address to open by itself
        assertEquals(null, whole("    file:///home/user/.local/share/jupyter/runtime/jpserver-1-open.html\n"))
    }

    @Test
    fun theAddressesServersUseForTheHostAreAllTheHost() {
        for (host in listOf("localhost", "127.0.0.1", "0.0.0.0", "[::1]", "[::]",
                            "ra-l-003", "ra-l-003.psi.ch", "129.129.1.2")) {
            check("http://$host:8890/lab?token=x",
                  "[I ServerApp] http://$host:8890/lab?token=x\n", "a server on $host")
        }
        // a port on another machine cannot be opened from here, whatever it says
        check(null, "proxy at http://other.psi.ch:8890/lab?token=x\n", "another host")
    }

    @Test
    fun coloursAndPunctuationAroundTheAddressAreNotPartOfIt() {
        check("http://localhost:8888/lab?token=x",
              "open \u001B[1;34mhttp://localhost:8888/lab?token=x\u001B[0m now\n", "a coloured address")
        check("http://localhost:8888/lab?token=x",
              "See http://localhost:8888/lab?token=x.\n", "an address at the end of a sentence")
        check("http://localhost:8888/lab?token=x",
              "See (http://localhost:8888/lab?token=x), then\n", "an address in brackets")
        check("http://localhost:8888/lab?token=x",
              "\"http://localhost:8888/lab?token=x\"\n", "an address in quotes")
    }

    @Test
    fun theAddressWithTheTokenWinsWhateverTheOrder() {
        check("http://localhost:8888/lab?token=x",
              "http://localhost:8888/lab\nlater: http://localhost:8888/lab?token=x\n", "token after")
        check("http://localhost:8888/lab?token=x",
              "http://localhost:8888/lab?token=x\nalso at http://localhost:8888/lab\n", "token first")
        // a server that asks for a password instead of a token has no token in its address
        check("http://localhost:8888/lab", "http://localhost:8888/lab\n", "no token at all")
    }

    @Test
    fun aLineTheTerminalBrokeAtItsWidthIsPutTogetherAgain() {
        val url = "http://localhost:8888/lab?token=" + "a".repeat(48)
        val wide = "x".repeat(Tunnel.COMMAND_COLUMNS - 20) + "open " + url
        check(url, wide.chunked(Tunnel.COMMAND_COLUMNS).joinToString("\r\n") + "\r\n", "a wrapped line")
    }

    @Test
    fun whatTheCommandHandsToABrowserBeatsWhatItPrints() {
        // the browser stand-in on the host prints what a program wanted to open: that has the token
        check("http://localhost:8888/lab/tree/scan.ipynb?token=x",
              "http://localhost:8888/lab\n" + Tunnel.WANTED + " http://localhost:8888/lab/tree/scan.ipynb?token=x\n",
              "an address the command opened itself")
        // Jupyter hands a page on the host to the browser; its address is read through the connection
        val (_, found) = LinkScanner(names).feed(Tunnel.WANTED + " file:///run/user/1/jpserver-7-open.html\n")
        assertEquals(listOf(Found.Redirect("file:///run/user/1/jpserver-7-open.html")), found)
    }

    @Test
    fun outputWithoutAnAddressGivesNothing() {
        for (line in listOf("starting up...\n", "port 8097\n", "localhost:8097\n",
                            "https://www.psi.ch/\n", "ftp://ra-l-003:8097/x\n")) {
            check(null, line, "no address in \"${line.trim()}\"")
        }
    }
}

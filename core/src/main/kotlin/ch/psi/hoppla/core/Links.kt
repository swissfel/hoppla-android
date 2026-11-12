package ch.psi.hoppla.core

/**
 * What the output of the command on connect asks Hoppla to do with an address (see [LinkScanner]).
 * Which of them wins, and what has to happen for it to be reachable from the phone, is the caller's
 * business (Tunnel.act): here is only what the output says.
 */
sealed interface Found {
    /**
     * An address the command asked a browser for (through the stand-in, see Tunnel.browserStandIn):
     * that is the one with the token, so it beats anything the command merely printed.
     */
    data class Wanted(val link: Link) : Found

    /**
     * A page on the host that only forwards to the real address (Jupyter writes
     * `.../jpserver-1234-open.html` and opens that): read it on the host and feed it back in.
     */
    data class Redirect(val path: String) : Found

    /** An address of the host itself that the command printed. */
    data class Printed(val link: Link) : Found

    /** An address that does not lead to the host, so nothing here can open it. */
    data class Elsewhere(val url: String, val wanted: Boolean = false) : Found
}

/**
 * The output of the command on connect, as it arrives: pieces of any size from stdout and stderr, with
 * the colours, cursor moves and line breaks of a terminal in them, turned into the lines as they stand
 * on the screen and the addresses in them.
 *
 * It does the things that made links go missing: both streams, pieces that cut a link in two, escape
 * codes glued to a link, a line the terminal broke at its width, a line rewritten with CR, a last line
 * without a line end (a server that prints its address and then waits for work), addresses that use the
 * host's own name or 0.0.0.0 instead of localhost, and addresses a program does not print at all but
 * hands to a browser.
 *
 * Pure and without state of its own beyond the unfinished line, so the whole chain can be tested
 * without a connection. [names]: what the host calls itself (see Tunnel.learnHostNames).
 */
class LinkScanner(private val names: Set<String> = emptySet()) {

    private var rest = ""  // what has arrived since the last finished line
    private var cut = ""   // the beginning of a line the terminal broke at its width

    /**
     * A piece of the output as it arrived: the finished lines in it (for the log) and what was found,
     * in them and in the line that is still unfinished - a server often prints its address and then
     * waits, with no line end after it.
     */
    fun feed(text: String): Pair<List<String>, List<Found>> {
        val (pieces, left) = Tunnel.splitOutput(rest + text)
        rest = left
        val lines = mutableListOf<String>()
        for (piece in pieces) {
            // a line the terminal broke at its width would cut a link (and its token) in two
            if (piece.length >= Tunnel.COMMAND_COLUMNS && cut.length < 20 * Tunnel.COMMAND_COLUMNS) {
                cut += piece
                continue
            }
            lines += cut + piece
            cut = ""
        }
        val found = mutableListOf<Found>()
        for (line in lines) found += inLine(line, whole = true)
        val partial = cut + Tunnel.plain(rest, finished = false)
        if (partial.isNotBlank()) found += inLine(partial, whole = false)
        return lines to found
    }

    /** The end of the output: what never got a line end counts as a line of its own now. */
    fun end(): Pair<String, List<Found>> {
        val last = cut + Tunnel.plain(rest)
        rest = ""
        cut = ""
        return last to if (last.isBlank()) emptyList() else inLine(last, whole = true)
    }

    /**
     * What one line says. [whole]: false for the part of a line that has arrived so far, where only
     * addresses are looked for - everything that needs the whole line waits for its end.
     */
    private fun inLine(line: String, whole: Boolean): List<Found> {
        if (whole) {
            val wanted = Tunnel.wantedByCommand(line)
            if (wanted != null) {
                if (wanted.startsWith("file:")) return listOf(Found.Redirect(wanted))
                val l = Tunnel.links(wanted, names).firstOrNull()
                return listOf(if (l != null) Found.Wanted(l) else Found.Elsewhere(wanted, wanted = true))
            }
        }
        val found = mutableListOf<Found>()
        for (l in Tunnel.links(line, names, onlyLocal = false)) {
            // in a line that is not finished, a port may be cut off ("...:18888" so far reads ":188"),
            // and no service a command starts listens below 1024 anyway (Tunnel.localPortFor)
            if (!whole && l.port < 1024) continue
            if (Tunnel.isLocal(l.host, names)) found += Found.Printed(l)
            // a port of its own makes it a service someone started, worth saying that it is out of reach
            else if (whole && l.explicitPort) found += Found.Elsewhere(l.onHost())
        }
        return found
    }

    companion object {
        /**
         * The address to open after feeding output to a scanner: the best of the [Found] items, as it
         * is on the host. Hoppla itself prefers them after forwarding, on the ports of this device
         * (Tunnel.offer), with the same rule - [Tunnel.preferredLink].
         */
        fun bestOf(found: List<Found>): String? {
            var best: String? = null
            for (f in found) when (f) {
                is Found.Wanted -> best = Tunnel.preferredLink(best, f.link.onHost(), wanted = true)
                is Found.Printed -> best = Tunnel.preferredLink(best, f.link.onHost())
                else -> {}
            }
            return best
        }
    }
}

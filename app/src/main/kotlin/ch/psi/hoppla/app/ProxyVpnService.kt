package ch.psi.hoppla.app

import android.content.Context
import android.content.Intent
import android.net.ProxyInfo
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.app.PendingIntent
import ch.psi.hoppla.core.State
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/**
 * "Use in all browsers": a VPN that routes no traffic itself, but tells Android to use a proxy
 * configuration (PAC) while it is up. Chrome, Edge, Samsung Internet and other apps that follow the
 * system proxy then send only PSI addresses to Hoppla's HTTP proxy, i.e. through the tunnel;
 * everything else goes directly as before. Needs Android 10 (setHttpProxy for VPNs).
 */
class ProxyVpnService : VpnService() {
    private var tun: ParcelFileDescriptor? = null
    private var pac: ServerSocket? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            shutDown()
            return START_NOT_STICKY
        }
        if (tun == null && Build.VERSION.SDK_INT >= 29) {
            try {
                val pacUrl = startPacServer()
                tun = Builder()
                    .setSession("Hoppla: PSI addresses through the tunnel")
                    .addAddress("10.215.0.2", 32)
                    .addRoute("10.215.0.1", 32)  // nothing real is routed into this VPN
                    .addDisallowedApplication(packageName)  // Hoppla's own connections stay outside
                    .setHttpProxy(ProxyInfo.buildPacProxy(Uri.parse(pacUrl)))
                    .setMetered(false)
                    // tapping Hoppla's VPN entry in Android's settings / quick settings opens the app
                    .setConfigureIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
                                                                  PendingIntent.FLAG_IMMUTABLE))
                    .establish()
                running = this
                watchdog()
                Hub.log("All browsers: PSI addresses go through the tunnel (proxy rules: $pacUrl).")
            } catch (e: Exception) {
                Hub.log("Could not switch on 'Use in all browsers': $e")
                shutDown()
            }
        }
        return START_NOT_STICKY
    }

    private fun startPacServer(): String {
        val text = pacScript(Hub.HTTP_PROXY_PORT).toByteArray()
        val s = ServerSocket(0, 20, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
        pac = s
        thread(isDaemon = true, name = "pac") {
            while (!s.isClosed) {
                val c = runCatching { s.accept() }.getOrNull() ?: break
                runCatching {
                    c.soTimeout = 5000
                    val buf = ByteArray(4096)
                    c.getInputStream().read(buf)  // the request itself does not matter
                    c.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Type: application/x-ns-proxy-autoconfig\r\n" +
                        "Content-Length: ${text.size}\r\nConnection: close\r\n\r\n").toByteArray() + text)
                }
                runCatching { c.close() }
            }
        }
        return "http://127.0.0.1:${s.localPort}/hoppla.pac"
    }

    /** Safety net: the VPN part never outlives the connection (whatever ended it). */
    private fun watchdog() = thread(isDaemon = true, name = "vpn-watchdog") {
        var since = 0L
        while (tun != null) {
            Thread.sleep(2000)
            if (Hub.state == State.CONNECTED) {
                since = 0L
            } else {
                if (since == 0L) since = System.currentTimeMillis()
                if (System.currentTimeMillis() - since > 6000) {
                    Hub.log("'Use in all browsers' switched off: not connected.")
                    shutDown()
                }
            }
        }
    }

    fun shutDown() {
        runCatching { tun?.close() }
        runCatching { pac?.close() }
        tun = null
        pac = null
        if (running === this) running = null
        stopSelf()
    }

    override fun onRevoke() {  // the user switched the VPN off in Android's settings
        Hub.log("'Use in all browsers' was switched off in Android's settings.")
        shutDown()
    }

    override fun onDestroy() {
        shutDown()
        super.onDestroy()
    }

    companion object {
        private const val ACTION_STOP = "stop"
        @Volatile private var running: ProxyVpnService? = null

        fun supported() = Build.VERSION.SDK_INT >= 29

        fun start(c: Context) {
            if (supported() && prepare(c) == null) c.startService(Intent(c, ProxyVpnService::class.java))
        }

        fun stop(c: Context) {
            val r = running
            if (r != null) r.shutDown()  // directly: starting a service can be refused in the background
            else runCatching { c.startService(Intent(c, ProxyVpnService::class.java).setAction(ACTION_STOP)) }
        }

        /** Only PSI addresses go to the tunnel; plain names (e.g. "jupytera") are resolved inside PSI. */
        fun pacScript(port: Int) = """
            function FindProxyForURL(url, host) {
              host = host.toLowerCase();
              if (host == "localhost" || shExpMatch(host, "127.*")) return "DIRECT";  // this phone (forwards)
              if (isPlainHostName(host) || host == "psi.ch" || dnsDomainIs(host, ".psi.ch") ||
                  shExpMatch(host, "129.129.*"))
                return "PROXY 127.0.0.1:$port";
              return "DIRECT";
            }
        """.trimIndent()
    }
}

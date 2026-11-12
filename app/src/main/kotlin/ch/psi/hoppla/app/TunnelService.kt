package ch.psi.hoppla.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import ch.psi.hoppla.core.Route
import ch.psi.hoppla.core.State
import ch.psi.hoppla.core.Tunnel
import ch.psi.hoppla.core.TunnelConfig
import ch.psi.hoppla.core.TunnelException
import kotlin.concurrent.thread

/** Keeps the tunnel alive while other apps / the PSI browser use it (foreground service). */
class TunnelService : Service() {

    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val settled = Runnable { offerLink() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> disconnect()
            else -> connect()
        }
        return START_NOT_STICKY  // never reconnect by ourselves: the gateway limits logins
    }

    private fun connect() {
        if (Hub.tunnel != null) return
        goForeground("Connecting...")
        val prefs = Settings(this)
        val (gwHost, gwPort) = prefs.gateway.split(":").let { it[0] to (it.getOrNull(1)?.toIntOrNull() ?: 22) }
        val forwards = try {
            Tunnel.parseForwards(prefs.forwards)
        } catch (e: IllegalArgumentException) {  // the screen checks this too; a launcher may not
            Hub.update(State.DISCONNECTED, e.message ?: "Wrong port forward.")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        val cfg = TunnelConfig(user = prefs.user, gateway = gwHost, gatewayPort = gwPort, hops = Tunnel.parseHops(prefs.cluster),
                               httpProxyPort = Hub.HTTP_PROXY_PORT, socksPort = Hub.SOCKS_PORT, forwards = forwards,
                               command = prefs.command, route = prefs.routeValue)
        Tunnel.DEBUG = false  // true: detailed SSH log (JSch) for troubleshooting
        val t = Tunnel(cfg, Hub.prompter, filesDir, Hub::log, SecretStore(this))
        Hub.setLink(null)
        Hub.linkOpened = null  // a new connection opens its link again, even if it is the same one
        t.onLink = {
            Hub.setLink(it)
            // a server often prints a better link (with its token) right after the first one
            main.removeCallbacks(settled)
            main.postDelayed(settled, Hub.LINK_SETTLE_MS + 300)
        }
        t.onState = { s, msg ->
            Hub.update(s, msg)
            if (s == State.CONNECTED) {
                goForeground(msg.removeSuffix("."))
                if (prefs.allBrowsers) ProxyVpnService.start(this)  // Chrome & co. use the tunnel for PSI
            }
            if (s == State.DISCONNECTED) {
                Hub.setLink(null)
                main.removeCallbacks(settled)
                getSystemService(NotificationManager::class.java).cancel(LINK_ID)
                ProxyVpnService.stop(this)
                Hub.tunnel = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        Hub.tunnel = t
        thread(name = "hoppla-connect") {
            try {
                t.connect()
            } catch (e: TunnelException) {
                // state and message already reported through onState
            } catch (e: Exception) {
                Hub.log(e.toString())
                Hub.tunnel = null
                Hub.update(State.DISCONNECTED, Tunnel.explain(e))
                ProxyVpnService.stop(this)  // never leave the VPN part (key symbol) or the notification behind
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun disconnect() {
        ProxyVpnService.stop(this)  // also if the tunnel is already gone but the VPN part is still up
        val t = Hub.tunnel
        if (t == null) {
            Hub.update(State.DISCONNECTED, "Disconnected.")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        thread { runCatching { t.disconnect() } }
    }

    /**
     * The command's link has not changed for a moment, so it is the one to open. While a Hoppla screen
     * is in front it opens the link itself (MainActivity.render); when it is not, Android does not let a
     * service start a browser, so the page is offered in a notification instead - without it, a link
     * that appears while the phone is elsewhere (the command may take a minute to start) is missed.
     */
    private fun offerLink() {
        val url = Hub.link ?: return
        if (!Settings(this).openLinks || Hub.linkOpened == url || !Hub.linkSettled() || Hub.isVisible) return
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(LINK_CHANNEL, "Pages of the command",
                                                        NotificationManager.IMPORTANCE_HIGH))
        val open = PendingIntent.getActivity(
            this, 2,
            Intent(this, MainActivity::class.java).setAction(MainActivity.ACTION_LAUNCH)
                .putExtra("target", "external").putExtra("url", url)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = Notification.Builder(this, LINK_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("Open " + url.substringAfter("://").substringBefore("?").removeSuffix("/"))
            .setContentText("The command on the host opened this page.")
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify(LINK_ID, n) }
    }

    private fun goForeground(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Connection", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
                                             PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, TunnelService::class.java).setAction(ACTION_DISCONNECT),
                                            PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle("Hoppla")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Disconnect", stop).build())
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
    }

    companion object {
        private const val CHANNEL = "connection"
        private const val LINK_CHANNEL = "links"
        private const val NOTIFICATION_ID = 1
        const val LINK_ID = 2  // "open the page the command started" (offerLink)
        const val ACTION_CONNECT = "connect"
        const val ACTION_DISCONNECT = "disconnect"

        fun start(c: Context, action: String) {
            val i = Intent(c, TunnelService::class.java).setAction(action)
            if (action == ACTION_CONNECT) c.startForegroundService(i) else c.startService(i)
        }
    }
}

class Settings(c: Context) {
    private val p = c.getSharedPreferences("hoppla", Context.MODE_PRIVATE)
    var user: String
        get() = p.getString("user", "") ?: ""
        set(v) = p.edit().putString("user", v.trim()).apply()
    var gateway: String  // host or host:port
        get() = p.getString("gateway", "hopx.psi.ch") ?: "hopx.psi.ch"
        set(v) = p.edit().putString("gateway", v.trim().ifEmpty { "hopx.psi.ch" }).apply()
    var cluster: String
        get() = p.getString("cluster", "ra.psi.ch") ?: "ra.psi.ch"
        set(v) = p.edit().putString("cluster", v.trim().ifEmpty { "ra.psi.ch" }).apply()
    var allBrowsers: Boolean  // "Use in all browsers" (system proxy through a VPN, Android 10+)
        get() = p.getBoolean("allBrowsers", false)
        set(v) = p.edit().putBoolean("allBrowsers", v).apply()
    var forwards: String  // extra port forwards, e.g. "8888 -> localhost:8888" (see Tunnel.parseForwards)
        get() = p.getString("forwards", "") ?: ""
        set(v) = p.edit().putString("forwards", v.trim()).apply()
    var route: String  // "auto", "gateway" or "direct" (Tunnel's Route)
        get() = p.getString("route", "auto") ?: "auto"
        set(v) = p.edit().putString("route", v).apply()
    val routeValue: Route
        get() = when (route) { "gateway" -> Route.GATEWAY; "direct" -> Route.DIRECT; else -> Route.AUTO }
    var command: String  // run on the last host once connected, stopped on disconnect (Tunnel.runCommand)
        get() = p.getString("command", "") ?: ""
        set(v) = p.edit().putString("command", v.trim()).apply()
    var openLinks: Boolean  // open a link from the command's output by itself (MainActivity.render)
        get() = p.getBoolean("openLinks", true)
        set(v) = p.edit().putBoolean("openLinks", v).apply()
    var startPage: String
        get() = p.getString("startPage", "https://www.psi.ch/") ?: "https://www.psi.ch/"
        set(v) = p.edit().putString("startPage", v.trim()).apply()
}

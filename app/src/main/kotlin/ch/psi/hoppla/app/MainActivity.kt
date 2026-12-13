package ch.psi.hoppla.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Icon
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import ch.psi.hoppla.core.State
import ch.psi.hoppla.core.Tunnel

class MainActivity : Activity() {
    private lateinit var settings: Settings
    private lateinit var user: EditText
    private lateinit var cluster: EditText
    private lateinit var gateway: EditText
    private lateinit var route: RadioGroup
    private lateinit var forwards: EditText
    private lateinit var command: EditText
    private lateinit var startPage: EditText
    private lateinit var status: TextView
    private lateinit var connect: Button
    private lateinit var browse: Button
    private lateinit var openLink: Button
    private lateinit var openLinks: CheckBox
    private lateinit var allBrowsers: CheckBox
    private lateinit var log: TextView
    private lateinit var forget: Button
    private val refresh: () -> Unit = { render() }
    private val ticker = android.os.Handler(android.os.Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() { render(); ticker.postDelayed(this, 1000) }
    }

    /** What a home-screen launcher asked for; done as soon as the connection is up. */
    private var pending: Intent? = null
    private var pendingStartedLogin = false
    private var pendingConnectedAt = 0L  // when the connection for it came up

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this)
        val pad = Hub.dp(this, 16)
        fun label(t: String) = TextView(this).apply { text = t; setPadding(0, pad / 2, 0, 0) }
        fun field(value: String, hint: String) = EditText(this).apply {
            setText(value); this.hint = hint; isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        fun note(t: String) = TextView(this).apply { text = t; setTextColor(Color.GRAY); setPadding(0, pad / 4, 0, 0) }

        user = field(settings.user, "your PSI user name")
        cluster = field(settings.cluster, "ra.psi.ch")
        gateway = field(settings.gateway, "hopx.psi.ch")
        route = RadioGroup(this).apply {
            orientation = RadioGroup.HORIZONTAL
            for ((i, r) in ROUTES.withIndex()) addView(RadioButton(context).apply {
                id = View.generateViewId(); text = ROUTE_LABELS[i]; isChecked = r == settings.route
                tag = r
            })
        }
        forwards = field(settings.forwards, "e.g. 8888 -> localhost:8888")
        command = field(settings.command, "e.g. ./start-service.sh").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        startPage = field(settings.startPage, "https://...").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or
                        InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        status = TextView(this).apply { textSize = 18f; setTypeface(typeface, Typeface.BOLD); setPadding(0, pad, 0, pad / 2) }
        connect = Button(this).apply { setOnClickListener { onConnect() } }
        browse = Button(this).apply {
            text = "Open PSI browser"
            setOnClickListener { saveFields(); openPsiBrowser(settings.startPage) }
        }
        openLink = Button(this).apply { setOnClickListener { Hub.link?.let { openExternal(it) } } }
        openLinks = CheckBox(this).apply {
            text = "Open links from the command by themselves"
            isChecked = settings.openLinks
            setOnClickListener { settings.openLinks = isChecked }
        }
        allBrowsers = CheckBox(this).apply {
            text = "Use in all browsers (Chrome, Edge, ...)"
            isChecked = settings.allBrowsers && ProxyVpnService.supported()
            isEnabled = ProxyVpnService.supported()
            setOnClickListener { onAllBrowsers(isChecked) }
        }
        log = TextView(this).apply { typeface = Typeface.MONOSPACE; textSize = 11f; setTextIsSelectable(true) }
        forget = Button(this).apply {
            setOnClickListener {
                SecretStore(this@MainActivity).clear()
                Hub.log("Saved passwords removed from this phone.")
                render()
            }
        }

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(TextView(context).apply { text = "Hop into PSI"; textSize = 22f })
            addView(note("Hoppla " + runCatching { packageManager.getPackageInfo(packageName, 0).versionName }
                .getOrNull().orEmpty()))
            addView(label("PSI user name")); addView(user)
            addView(label("Cluster you have access to")); addView(cluster)
            addView(note("Usually ra.psi.ch. Ask your PSI contact if you use another cluster."))
            addView(label("Gateway")); addView(gateway)
            addView(route)
            addView(note("Automatic: if the first host above answers directly (e.g. on the PSI network), the " +
                         "gateway is skipped. Gateway / Direct: always or never through the gateway."))
            addView(label("Port forwards (optional)")); addView(forwards)
            addView(note("Ports on this phone that lead to host:port as seen from the last host above " +
                         "(\"localhost\" is that host). Open them as http://localhost:PORT in any browser. " +
                         "Several: separate with commas."))
            addView(label("Command on connect (optional)")); addView(command)
            addView(note("Runs on the last host above once connected, e.g. to start the service a port " +
                         "forward leads to. Its output appears in the log; it is stopped when you disconnect. " +
                         "A link to one of its ports - printed (http://localhost:PORT/...) or opened by the " +
                         "program itself, as Jupyter and eco do - gets an Open button, with its token."))
            addView(openLinks)
            addView(status)
            addView(connect)
            addView(openLink)
            addView(label("Start page of the PSI browser")); addView(startPage)
            addView(browse)
            addView(allBrowsers)
            addView(note(if (ProxyVpnService.supported())
                "While connected, Chrome and other browsers open PSI addresses through the tunnel; " +
                "everything else goes directly."
                else "Needs Android 10 or newer."))
            addView(label("Home screen"))
            addView(Button(context).apply { text = "Add launcher: connect"; setOnClickListener { pinConnect() } })
            addView(Button(context).apply { text = "Add launcher: PSI browser"; setOnClickListener { pinBrowser() } })
            addView(Button(context).apply { text = "Add launcher for a page ..."; setOnClickListener { pinPage() } })
            addView(Button(context).apply { text = "Rename launchers ..."; setOnClickListener { renameLaunchers() } })
            addView(TextView(context).apply {
                setPadding(0, pad, 0, 0)
                text = "While connected, other apps can use the HTTP proxy 127.0.0.1:${Hub.HTTP_PROXY_PORT} " +
                       "or the SOCKS5 proxy 127.0.0.1:${Hub.SOCKS_PORT}.\n\n" +
                       "Unofficial prototype, use at your own risk. You need a PSI account with MFA and access " +
                       "to the cluster. Wrong or frequent logins make the gateway block your address for a while."
                setTextColor(Color.GRAY)
            })
            addView(forget)
            addView(label("Log"))
            addView(log)
        }
        setContentView(ScrollView(this).apply { addView(col) })
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 1)
        updateQuickActions()
        handleLauncher(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleLauncher(intent)
    }

    override fun onResume() {
        super.onResume()
        Hub.setVisible(this)
        Hub.listen(refresh)
        ticker.post(tick)  // also counts down the pause between logins
    }

    override fun onPause() {
        Hub.unlisten(refresh)
        ticker.removeCallbacks(tick)
        Hub.setVisible(null)
        saveFields()
        super.onPause()
    }

    private fun saveFields() {
        settings.user = user.text.toString()
        settings.cluster = cluster.text.toString()
        settings.gateway = gateway.text.toString()
        route.findViewById<RadioButton>(route.checkedRadioButtonId)?.let { settings.route = it.tag as String }
        settings.forwards = forwards.text.toString()
        settings.command = command.text.toString()
        settings.startPage = startPage.text.toString()
    }

    private fun startLogin(): Boolean {
        saveFields()
        if (settings.user.isEmpty()) {
            user.error = "Enter your PSI user name"
            return false
        }
        runCatching { Tunnel.parseForwards(settings.forwards) }.onFailure {
            forwards.error = it.message
            return false
        }
        TunnelService.start(this, TunnelService.ACTION_CONNECT)
        return true
    }

    private fun onConnect() {
        if (Hub.state == State.DISCONNECTED) startLogin()
        else TunnelService.start(this, TunnelService.ACTION_DISCONNECT)
    }

    /** A forwarded port in the phone's own browser (localhost needs no proxy). */
    private fun openExternal(url: String) {
        Hub.log("Opening $url")
        // it is open now: the notification that offered it (TunnelService.offerLink) is done
        runCatching { getSystemService(android.app.NotificationManager::class.java).cancel(TunnelService.LINK_ID) }
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(Hub.forBrowser(url)))) }
            .onFailure { Toast.makeText(this, "No browser found for $url", Toast.LENGTH_LONG).show() }
    }

    private fun openPsiBrowser(url: String) {
        startActivity(Intent(this, BrowserActivity::class.java).putExtra("url", BrowserActivity.normalize(url)))
    }

    // ---------------------------------------------------------------- all browsers

    private fun onAllBrowsers(on: Boolean) {
        if (!on) {
            settings.allBrowsers = false
            ProxyVpnService.stop(this)
            return
        }
        allBrowsers.isChecked = false  // only after the explanation and Android's permission
        AlertDialog.Builder(this)
            .setTitle("Use in all browsers?")
            .setMessage("While Hoppla is connected, Chrome, Edge and other apps that follow Android's proxy " +
                "setting open PSI addresses (*.psi.ch, short host names, 129.129.*) through the tunnel. " +
                "Everything else goes directly, as before.\n\n" +
                "Pros\n • PSI pages in your usual browser, with its bookmarks and passwords.\n\n" +
                "Cons\n • Android shows Hoppla as a VPN (key symbol) while connected, and asks once for " +
                "permission with its standard text for all VPN apps (\"...allows it to monitor network " +
                "traffic\"). Hoppla does not route or read your other traffic.\n" +
                " • Only one VPN app can be active; another VPN app is switched off meanwhile.\n" +
                " • Apps that ignore the proxy setting (and Firefox) are not covered.\n\n" +
                "Turn it on?")
            .setPositiveButton("Yes") { _, _ ->
                val ask = VpnService.prepare(this)
                if (ask != null) startActivityForResult(ask, REQ_VPN) else enableAllBrowsers()
            }
            .setNegativeButton("No", null)
            .show()
    }

    @Deprecated("simple and sufficient here")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_VPN) {
            if (resultCode == RESULT_OK) enableAllBrowsers()
            else Toast.makeText(this, "Android did not allow it, so it stays off.", Toast.LENGTH_LONG).show()
        }
    }

    private fun enableAllBrowsers() {
        settings.allBrowsers = true
        allBrowsers.isChecked = true
        if (Hub.state == State.CONNECTED) ProxyVpnService.start(this)
    }

    // ---------------------------------------------------------------- launchers

    private fun launcherIntent(target: String, url: String = "") =
        Intent(this, MainActivity::class.java).setAction(ACTION_LAUNCH)
            .putExtra("target", target).putExtra("url", url)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)

    private fun pin(id: String, label: String, intent: Intent) {
        val sm = getSystemService(ShortcutManager::class.java)
        if (sm == null || !sm.isRequestPinShortcutSupported) {
            Toast.makeText(this, "Your home screen does not support adding launchers.", Toast.LENGTH_LONG).show()
            return
        }
        val info = ShortcutInfo.Builder(this, id)
            .setShortLabel(label.take(25))
            .setLongLabel(label)
            .setIcon(Icon.createWithResource(this, R.mipmap.ic_launcher))
            .setIntent(intent)
            .build()
        sm.requestPinShortcut(info, null)  // Android shows its own "Add to home screen" confirmation
    }

    /** Each launcher its own id: a second one must not rename the first. */
    private fun newId(kind: String) = "$kind-${System.currentTimeMillis()}"

    /** Ask for the launcher's name first (home screens usually cannot rename launchers themselves). */
    private fun askName(title: String, suggestion: String, then: (String) -> Unit) {
        val name = EditText(this).apply {
            setText(suggestion); setSelectAllOnFocus(true); isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
        val box = LinearLayout(this).apply {
            setPadding(Hub.dp(context, 20), Hub.dp(context, 8), Hub.dp(context, 20), 0)
            addView(name, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage("Name on the home screen:")
            .setView(box)
            .setPositiveButton("OK") { _, _ -> then(name.text.toString().trim().ifEmpty { suggestion }) }
            .setNegativeButton("Cancel", null)
            .show()
        name.requestFocus()
    }

    private fun pinConnect() = askName("Launcher: connect", "Hoppla connect") {
        pin(newId("connect"), it, launcherIntent("connect"))
    }

    private fun pinBrowser() {
        saveFields()
        askName("Launcher: PSI browser", "PSI browser") {
            pin(newId("browser"), it, launcherIntent("browser", settings.startPage))
        }
    }

    /** Pinned launchers keep their name on most home screens; the app that made them can change it. */
    private fun renameLaunchers() {
        val sm = getSystemService(ShortcutManager::class.java) ?: return
        val pinned = sm.pinnedShortcuts.filter { it.isEnabled }.sortedBy { it.shortLabel.toString() }
        if (pinned.isEmpty()) {
            Toast.makeText(this, "There are no Hoppla launchers on the home screen.", Toast.LENGTH_LONG).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Rename which launcher?")
            .setItems(pinned.map { it.longLabel ?: it.shortLabel }.map { it.toString() }.toTypedArray()) { _, i ->
                val s = pinned[i]
                askName("Rename launcher", s.longLabel?.toString() ?: s.shortLabel.toString()) { label ->
                    sm.updateShortcuts(listOf(ShortcutInfo.Builder(this, s.id)
                        .setShortLabel(label.take(25)).setLongLabel(label).build()))
                    Toast.makeText(this, "Renamed to \"$label\".", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun pinPage() {
        val pad = Hub.dp(this, 20)
        val name = EditText(this).apply { hint = "name, e.g. Jupyter"; isSingleLine = true }
        val url = EditText(this).apply {
            hint = "address, e.g. https://jupytera.psi.ch"; isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or
                        InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        val inPsi = RadioButton(this).apply { text = "in the PSI browser"; id = View.generateViewId(); isChecked = true }
        val inOwn = RadioButton(this).apply {
            text = "in your browser (needs 'Use in all browsers')"; id = View.generateViewId()
            isEnabled = ProxyVpnService.supported()
        }
        val where = RadioGroup(this).apply { addView(inPsi); addView(inOwn) }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(name); addView(url); addView(where)
        }
        AlertDialog.Builder(this)
            .setTitle("Launcher for a page")
            .setView(box)
            .setPositiveButton("Add") { _, _ ->
                val address = url.text.toString().trim()
                if (address.isEmpty()) return@setPositiveButton
                val label = name.text.toString().trim().ifEmpty { Uri.parse(BrowserActivity.normalize(address)).host ?: address }
                val external = inOwn.isChecked
                val local = Uri.parse(BrowserActivity.normalize(address)).host in setOf("localhost", "127.0.0.1")
                if (external && !settings.allBrowsers && !local) {  // a port forward needs no proxy
                    Toast.makeText(this, "Also switch on 'Use in all browsers', otherwise your browser " +
                                         "cannot reach PSI pages.", Toast.LENGTH_LONG).show()
                }
                pin(newId("page"), label,
                    launcherIntent(if (external) "external" else "browser", BrowserActivity.normalize(address)))
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Long-press on the Hoppla icon. */
    private fun updateQuickActions() {
        val sm = getSystemService(ShortcutManager::class.java) ?: return
        fun quick(id: String, label: String, intent: Intent) = ShortcutInfo.Builder(this, id)
            .setShortLabel(label).setIcon(Icon.createWithResource(this, R.mipmap.ic_launcher)).setIntent(intent).build()
        runCatching {
            sm.dynamicShortcuts = listOf(quick("q-connect", "Connect", launcherIntent("connect")),
                                         quick("q-browser", "PSI browser", launcherIntent("browser", settings.startPage)))
        }
    }

    private fun handleLauncher(intent: Intent?) {
        if (intent?.action != ACTION_LAUNCH) return
        setIntent(Intent(this, MainActivity::class.java))  // do it once, not again after rotating the screen
        pending = intent
        pendingStartedLogin = false
        pendingConnectedAt = 0L
        when (Hub.state) {
            State.CONNECTED -> runPending()
            State.CONNECTING -> {}  // runs when connected
            State.DISCONNECTED -> pendingStartedLogin = startLogin()
        }
    }

    private fun runPending() {
        val p = pending ?: return
        val url = p.getStringExtra("url").orEmpty()
        val local = Uri.parse(url).host in setOf("localhost", "127.0.0.1")
        if (p.getStringExtra("target") == "external" && local && settings.command.isNotBlank()) {
            // probably served by the command: wait until it prints its link, i.e. it is up (at most 2 min)
            val now = System.currentTimeMillis()
            if (pendingConnectedAt == 0L) pendingConnectedAt = now
            val link = Hub.link
            if (!Hub.linkSettled() && now - pendingConnectedAt < LINK_WAIT_MS) return
            Hub.linkOpened = link  // this page instead of the link
            pending = null
            openExternal(url)
            return
        }
        pending = null
        when (p.getStringExtra("target")) {
            "browser" -> openPsiBrowser(url.ifEmpty { settings.startPage })
            "external" -> ticker.postDelayed({  // give Android a moment to apply the proxy rules
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(Hub.forBrowser(url)))) }
                    .onFailure { Toast.makeText(this, "No browser found for $url", Toast.LENGTH_LONG).show() }
            }, 1500)
            else -> Toast.makeText(this, "Connected.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun render() {
        val s = Hub.state
        if (pending != null) {
            if (s == State.CONNECTED) runPending()
            else if (s == State.DISCONNECTED && pendingStartedLogin && Hub.message.isNotEmpty() &&
                     !Hub.message.startsWith("Connecting")) {
                pending = null  // the login failed or was cancelled: the message says why
            }
        }
        val ports = runCatching { Tunnel.parseForwards(settings.forwards) }.getOrDefault(emptyList())
        status.text = when (s) {
            State.CONNECTED -> "● Connected" + (if (Hub.message.startsWith("Connected directly")) " directly"
                                                 else " via " + settings.gateway) + if (ports.isNotEmpty()) "\nPorts: " + Tunnel.describeForwards(ports) else ""
            State.CONNECTING -> "◔ Logging in..."
            State.DISCONNECTED -> "○ Disconnected"
        } + if (Hub.message.isNotEmpty() && s != State.CONNECTED) "\n" + Hub.message else ""
        status.setTextColor(when (s) {
            State.CONNECTED -> Color.rgb(0, 140, 0)
            State.CONNECTING -> Color.rgb(220, 130, 0)
            State.DISCONNECTED -> Color.DKGRAY
        })
        val wait = if (s == State.DISCONNECTED) ch.psi.hoppla.core.RateLimit(java.io.File(filesDir, "ratelimit.properties")).waitSeconds() else 0
        connect.text = when {
            s != State.DISCONNECTED -> "Disconnect"
            wait > 0 -> "Connect (wait ${wait / 60}:${"%02d".format(wait % 60)})"
            else -> "Connect"
        }
        connect.isEnabled = wait == 0 || settings.route != "gateway"  // the pause is for the gateway only
        val saved = SecretStore(this).count()
        forget.text = "Forget saved passwords ($saved)"
        forget.visibility = if (saved > 0) View.VISIBLE else View.GONE
        browse.visibility = if (s == State.CONNECTED) View.VISIBLE else View.GONE
        val link = Hub.link.takeIf { s == State.CONNECTED }
        openLink.visibility = if (link != null) View.VISIBLE else View.GONE
        if (link != null) {
            openLink.text = "Open " + link.substringAfter("://").substringBefore("?").removeSuffix("/")
            if (settings.openLinks && Hub.linkOpened != link && Hub.linkSettled()) {
                Hub.linkOpened = link  // once per link, also if the screen is opened again
                openExternal(link)
            }
        }
        user.isEnabled = s == State.DISCONNECTED
        cluster.isEnabled = s == State.DISCONNECTED
        gateway.isEnabled = s == State.DISCONNECTED
        for (i in 0 until route.childCount) route.getChildAt(i).isEnabled = s == State.DISCONNECTED
        forwards.isEnabled = s == State.DISCONNECTED
        command.isEnabled = s == State.DISCONNECTED
        val text = Hub.logText()
        if (log.text.toString() != text) log.text = text  // unchanged: keep a selection
    }

    companion object {
        const val ACTION_LAUNCH = "ch.psi.hoppla.LAUNCH"
        private const val LINK_WAIT_MS = 120_000L
        private val ROUTES = listOf("auto", "gateway", "direct")  // Settings.route
        private val ROUTE_LABELS = listOf("Automatic", "Gateway", "Direct")
        private const val REQ_VPN = 7
    }
}

package ch.psi.hoppla.app

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import ch.psi.hoppla.core.State

class MainActivity : Activity() {
    private lateinit var settings: Settings
    private lateinit var user: EditText
    private lateinit var cluster: EditText
    private lateinit var gateway: EditText
    private lateinit var startPage: EditText
    private lateinit var status: TextView
    private lateinit var connect: Button
    private lateinit var browse: Button
    private lateinit var log: TextView
    private val refresh: () -> Unit = { render() }
    private lateinit var forget: Button
    private val ticker = android.os.Handler(android.os.Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() { render(); ticker.postDelayed(this, 1000) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this)
        val pad = Hub.dp(this, 16)
        fun label(t: String) = TextView(this).apply { text = t; setPadding(0, pad / 2, 0, 0) }
        fun field(value: String, hint: String) = EditText(this).apply {
            setText(value); this.hint = hint; isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }

        user = field(settings.user, "your PSI user name")
        cluster = field(settings.cluster, "ra.psi.ch")
        gateway = field(settings.gateway, "hopx.psi.ch")
        startPage = field(settings.startPage, "https://...").apply { inputType = InputType.TYPE_TEXT_VARIATION_URI }
        status = TextView(this).apply { textSize = 18f; setTypeface(typeface, Typeface.BOLD); setPadding(0, pad, 0, pad / 2) }
        connect = Button(this).apply { setOnClickListener { onConnect() } }
        browse = Button(this).apply {
            text = "Open PSI browser"
            setOnClickListener {
                saveFields()
                startActivity(Intent(this@MainActivity, BrowserActivity::class.java).putExtra("url", settings.startPage))
            }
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
            addView(label("PSI user name")); addView(user)
            addView(label("Hosts to hop through (e.g. ra.psi.ch, or: beamline-gw, beamline-console)")); addView(cluster)
            addView(label("Gateway")); addView(gateway)
            addView(status)
            addView(connect)
            addView(label("Start page of the PSI browser")); addView(startPage)
            addView(browse)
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
        settings.startPage = startPage.text.toString()
    }

    private fun onConnect() {
        saveFields()
        if (Hub.state == State.DISCONNECTED) {
            if (settings.user.isEmpty()) {
                user.error = "Enter your PSI user name"
                return
            }
            TunnelService.start(this, TunnelService.ACTION_CONNECT)
        } else {
            TunnelService.start(this, TunnelService.ACTION_DISCONNECT)
        }
    }

    private fun render() {
        val s = Hub.state
        status.text = when (s) {
            State.CONNECTED -> "● Connected"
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
        connect.isEnabled = wait == 0
        val saved = SecretStore(this).count()
        forget.text = "Forget saved passwords ($saved)"
        forget.visibility = if (saved > 0) View.VISIBLE else View.GONE
        browse.visibility = if (s == State.CONNECTED) View.VISIBLE else View.GONE
        user.isEnabled = s == State.DISCONNECTED
        cluster.isEnabled = s == State.DISCONNECTED
        gateway.isEnabled = s == State.DISCONNECTED
        log.text = Hub.logText()
    }
}

package ch.psi.hoppla.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.CheckBox
import ch.psi.hoppla.core.Answer
import ch.psi.hoppla.core.Prompter
import ch.psi.hoppla.core.State
import ch.psi.hoppla.core.Tunnel
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Shared state between the service (which owns the tunnel) and the screens. */
object Hub {
    @Volatile var tunnel: Tunnel? = null
    @Volatile var state: State = State.DISCONNECTED
    @Volatile var message: String = ""
    /** The last link to a forwarded port that the command on connect printed (Tunnel.onLink). */
    @Volatile var link: String? = null
        private set
    @Volatile var linkOpened: String? = null  // opened by itself already
    private val logLines = ArrayDeque<String>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val main = Handler(Looper.getMainLooper())
    private var visible: WeakReference<Activity>? = null

    /** Hands links with a token to browsers through a page of Hoppla (see OpenPage for why). */
    val openPage = ch.psi.hoppla.core.OpenPage()

    /**
     * The address to give another app (a browser) for [url]: an address with a query (a login token)
     * goes through [openPage], because browsers lose the token of an address another app hands them.
     */
    fun forBrowser(url: String): String =
        if ('?' in url && (url.startsWith("http://") || url.startsWith("https://")))
            runCatching { openPage.offer(url) }.getOrDefault(url)
        else url

    const val HTTP_PROXY_PORT = 8080
    const val SOCKS_PORT = 1080

    fun log(line: String) {
        if (line.isBlank()) return
        android.util.Log.i("Hoppla", line)
        synchronized(logLines) {
            line.lines().filter { it.isNotBlank() }.forEach { logLines.addLast(it) }
            while (logLines.size > 200) logLines.removeFirst()
        }
        changed()
    }

    /** When [link] last changed: a server may print a better link (with its token) right after the first. */
    @Volatile var linkSince: Long = 0L
        private set

    fun setLink(url: String?) {
        link = url
        linkSince = System.currentTimeMillis()
        changed()
    }

    /** The link has not changed for a moment, so it is the one to open. */
    fun linkSettled(): Boolean = link != null && System.currentTimeMillis() - linkSince >= LINK_SETTLE_MS

    const val LINK_SETTLE_MS = 2000L

    fun logText(): String = synchronized(logLines) { logLines.joinToString("\n") }

    fun update(s: State, msg: String) {
        state = s
        message = msg
        changed()
    }

    fun listen(l: () -> Unit) = listeners.add(l)
    fun unlisten(l: () -> Unit) = listeners.remove(l)
    private fun changed() = main.post { listeners.forEach { it() } }

    fun setVisible(a: Activity?) {
        visible = a?.let { WeakReference(it) }
    }

    /** Whether a Hoppla screen is in front: then it opens a link itself (MainActivity.render). */
    val isVisible: Boolean get() = visible?.get()?.isFinishing == false

    /** Asks in a dialog on whatever Hoppla screen is visible; blocks the calling (tunnel) thread. */
    val prompter = object : Prompter {
        override fun ask(title: String, prompt: String, secret: Boolean, offerRemember: Boolean): Answer? =
            onScreen { a, done ->
                val input = EditText(a).apply {
                    // single line FIRST: setting it afterwards replaces the hiding of a password with plain text
                    isSingleLine = true
                    // secret: hidden while typing, no suggestions, not kept by the keyboard
                    inputType = if (secret) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                                else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                    if (secret) transformationMethod = android.text.method.PasswordTransformationMethod.getInstance()
                }
                val remember = CheckBox(a).apply { text = "Remember password on this phone"; isChecked = true }
                val box = LinearLayout(a).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(a, 20), dp(a, 8), dp(a, 20), 0)
                    addView(TextView(a).apply { text = prompt })
                    addView(input)
                    if (secret && offerRemember) addView(remember)
                }
                val dialog = AlertDialog.Builder(a)
                    .setTitle(title)
                    .setView(box)
                    .setCancelable(false)
                    .setPositiveButton("OK") { _, _ ->
                        done(Answer(input.text.toString(), secret && offerRemember && remember.isChecked))
                    }
                    .setNegativeButton("Cancel") { _, _ -> done(null) }
                    .create()
                // the cursor goes into this field, with the keyboard open (not into a field behind the dialog)
                dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
                a.currentFocus?.clearFocus()
                dialog.show()
                input.requestFocus()
            }

        override fun confirm(title: String, question: String): Boolean = onScreen<String> { a, done ->
            AlertDialog.Builder(a)
                .setTitle(title)
                .setMessage(question)
                .setCancelable(false)
                .setPositiveButton("Yes") { _, _ -> done("yes") }
                .setNegativeButton("No") { _, _ -> done(null) }
                .show()
        } == "yes"
    }

    private fun <T> onScreen(show: (Activity, (T?) -> Unit) -> Unit): T? {
        val latch = CountDownLatch(1)
        var result: T? = null
        main.post {
            val a = visible?.get()
            if (a == null || a.isFinishing) {
                log("Open Hoppla to log in.")
                latch.countDown()
            } else {
                show(a) { r -> result = r; latch.countDown() }
            }
        }
        latch.await(5, TimeUnit.MINUTES)
        return result
    }

    fun dp(c: Context, v: Int) = (v * c.resources.displayMetrics.density).toInt()
}

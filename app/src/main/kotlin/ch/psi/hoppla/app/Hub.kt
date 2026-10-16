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
    private val logLines = ArrayDeque<String>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val main = Handler(Looper.getMainLooper())
    private var visible: WeakReference<Activity>? = null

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

    /** Asks in a dialog on whatever Hoppla screen is visible; blocks the calling (tunnel) thread. */
    val prompter = object : Prompter {
        override fun ask(title: String, prompt: String, secret: Boolean): String? = onScreen { a, done ->
            val input = EditText(a).apply {
                inputType = if (secret) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                            else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                isSingleLine = true
            }
            val box = LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(a, 20), dp(a, 8), dp(a, 20), 0)
                addView(TextView(a).apply { text = prompt })
                addView(input)
            }
            AlertDialog.Builder(a)
                .setTitle(title)
                .setView(box)
                .setCancelable(false)
                .setPositiveButton("OK") { _, _ -> done(input.text.toString()) }
                .setNegativeButton("Cancel") { _, _ -> done(null) }
                .show()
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

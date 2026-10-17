package ch.psi.hoppla.core

import java.io.File
import java.util.Properties

/**
 * Pause between gateway logins, growing after failed connects (hopx blocks addresses otherwise).
 * Each connect already allows MAX_TRIES password attempts, so a failed connect means repeated mistakes.
 */
class RateLimit(private val file: File) {
    private val props = Properties().apply { if (file.exists()) file.inputStream().use { load(it) } }

    private var lastAttempt: Long
        get() = props.getProperty("lastAttempt", "0").toLong()
        set(v) { props.setProperty("lastAttempt", v.toString()); save() }

    var failures: Int
        get() = props.getProperty("failures", "0").toInt()
        private set(v) { props.setProperty("failures", v.toString()); save() }

    fun waitSeconds(now: Long = System.currentTimeMillis()): Int {
        val pause = minOf(MAX_PAUSE, MIN_INTERVAL + FAILURE_PAUSE * failures)
        return maxOf(0L, (lastAttempt + pause * 1000L - now + 999) / 1000).toInt()
    }

    fun attempt() { lastAttempt = System.currentTimeMillis() }
    fun success() { failures = 0 }
    fun failure() { failures += 1 }

    private fun save() {
        file.parentFile?.mkdirs()
        file.outputStream().use { props.store(it, "hoppla") }
    }

    companion object {
        const val MIN_INTERVAL = 30
        const val FAILURE_PAUSE = 60
        const val MAX_PAUSE = 600

        fun message(seconds: Int) =
            "Please wait $seconds seconds before connecting again. The gateway blocks addresses that log in too often."
    }
}

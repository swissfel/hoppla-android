package ch.psi.hoppla.app

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.graphics.Bitmap
import android.net.http.SslError
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Toast
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import java.util.concurrent.Executor

/** A small browser whose traffic goes through the tunnel (names are resolved inside PSI). */
class BrowserActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var address: EditText
    private lateinit var progress: ProgressBar
    private val main = Handler(Looper.getMainLooper())
    private val onMain = Executor { main.post(it) }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        address = EditText(this).apply {
            // a web address, not a sentence: no autocorrect, no spaces after dots, "Go" on the keyboard
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or
                        InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_GO or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            setSelectAllOnFocus(true)
            hint = "address, e.g. jupytera.psi.ch"
            setOnEditorActionListener { _, action, event ->
                if (action == EditorInfo.IME_ACTION_GO || event?.keyCode == KeyEvent.KEYCODE_ENTER) {
                    go(text.toString()); true
                } else false
            }
        }
        fun small(label: String, onClick: () -> Unit) = Button(this).apply {
            text = label
            minWidth = 0; minimumWidth = 0
            setPadding(Hub.dp(context, 10), 0, Hub.dp(context, 10), 0)
            setOnClickListener { onClick() }
        }
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; visibility = View.GONE
        }
        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            webViewClient = Client()
            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView, p: Int) {
                    val bar = this@BrowserActivity.progress
                    bar.progress = p
                    bar.visibility = if (p in 1..99) View.VISIBLE else View.GONE
                }

                override fun onReceivedTitle(view: WebView, t: String?) {
                    this@BrowserActivity.title = t?.takeIf { it.isNotBlank() } ?: "PSI browser"
                }
            }
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(small("←") { if (web.canGoBack()) web.goBack() })
            addView(small("→") { if (web.canGoForward()) web.goForward() })
            addView(address, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(small("↻") {  // reload; after an error page: try the address again
                if (web.url == null || web.url == "about:blank") go(address.text.toString()) else web.reload()
            })
            addView(small("Go") { go(address.text.toString()) })
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(bar)
            addView(progress, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, Hub.dp(context, 4)))
            addView(web, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        })

        val start = intent.getStringExtra("url") ?: Settings(this).startPage
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            Toast.makeText(this, "Please update Android System WebView (proxy support missing).", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        val proxy = ProxyConfig.Builder().addProxyRule("127.0.0.1:${Hub.HTTP_PROXY_PORT}").build()
        ProxyController.getInstance().setProxyOverride(proxy, onMain) { go(start) }
    }

    /** Like a browser's address bar: adds https:// when no scheme is given. */
    private fun go(text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        web.loadUrl(normalize(t))
        web.requestFocus()
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(address.windowToken, 0)
    }

    private inner class Client : WebViewClient() {
        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            // our own error pages are "about:blank": keep showing the address that failed
            if (!address.hasFocus() && url != "about:blank") address.setText(url)
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (!request.isForMainFrame) return
            val tunnelFailed = "TUNNEL_CONNECTION_FAILED" in (error.description?.toString() ?: "")
            val why = when {
                tunnelFailed || error.errorCode in setOf(ERROR_HOST_LOOKUP, ERROR_CONNECT, ERROR_PROXY_AUTHENTICATION) ->
                    "The page could not be reached through the tunnel. The host name may not exist inside PSI, " +
                    "the service may be off, or your account may have no access to it."
                error.errorCode == ERROR_TIMEOUT -> "The page did not answer in time."
                else -> error.description?.toString() ?: "The page could not be loaded."
            }
            view.loadDataWithBaseURL(null, page("Page not available", "${request.url}", why), "text/html", "utf-8",
                                     request.url.toString())
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest,
                                         response: android.webkit.WebResourceResponse) {
            if (request.isForMainFrame && response.statusCode == 502) {
                view.loadDataWithBaseURL(null, page("Page not available", "${request.url}",
                    "The tunnel could not open a connection to this host. The name may not exist inside PSI, " +
                    "or the service may be off."), "text/html", "utf-8", request.url.toString())
            }
        }

        /** Internal servers often have certificates for another name: ask, like a normal browser. */
        @SuppressLint("WebViewClientOnReceivedSslError")
        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            val why = when (error.primaryError) {
                SslError.SSL_IDMISMATCH -> "The certificate is for a different name than ${hostOf(error.url)}."
                SslError.SSL_UNTRUSTED -> "The certificate is not from a trusted authority (e.g. an internal one)."
                SslError.SSL_EXPIRED -> "The certificate has expired."
                else -> "The certificate is not valid."
            }
            AlertDialog.Builder(this@BrowserActivity)
                .setTitle("Certificate problem")
                .setMessage("$why\n\nOnly continue if you trust this PSI-internal page.")
                .setPositiveButton("Continue") { _, _ -> handler.proceed() }
                .setNegativeButton("Cancel") { _, _ -> handler.cancel() }
                .setOnCancelListener { handler.cancel() }
                .show()
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && web.canGoBack()) {
            web.goBack()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            ProxyController.getInstance().clearProxyOverride(onMain) {}
        }
        if (::web.isInitialized) web.destroy()
        super.onDestroy()
    }

    companion object {
        fun normalize(t: String): String = t.trim().let { if ("://" in it) it else "https://$it" }

        private fun hostOf(url: String) = android.net.Uri.parse(url).host ?: url

        private fun page(title: String, url: String, text: String): String {
            fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            return "<html><head><meta name='viewport' content='width=device-width'></head>" +
                   "<body style='font-family:sans-serif;padding:16px'><h3>${esc(title)}</h3>" +
                   "<p style='color:#666;word-break:break-all'>${esc(url)}</p><p>${esc(text)}</p></body></html>"
        }
    }
}

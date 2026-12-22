package com.bob.rootterm

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONObject
import java.io.OutputStreamWriter

/**
 * Thin native layer. All UI lives in assets/index.html (JavaScript).
 * JS can call:  Native.deviceInfo(), Native.checkRoot(), Native.shellStart(),
 *               Native.shellWrite(cmd), Native.shellStop()
 * Native calls back: window.onRootResult(rooted, selinux), window.onShellOutput(text)
 */
class MainActivity : Activity() {

    private lateinit var web: WebView
    private var shell: Process? = null
    private var writer: OutputStreamWriter? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.parseColor("#0D1117")
        window.navigationBarColor = Color.parseColor("#161B22")
        web = WebView(this)
        web.setBackgroundColor(Color.parseColor("#0D1117"))
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.addJavascriptInterface(Bridge(), "Native")
        setContentView(web)
        web.loadUrl("file:///android_asset/index.html")
    }

    private fun js(code: String) = runOnUiThread { web.evaluateJavascript(code, null) }

    inner class Bridge {
        @JavascriptInterface
        fun deviceInfo(): String = JSONObject().apply {
            put("Manufacturer", Build.MANUFACTURER)
            put("Model", Build.MODEL)
            put("Device", Build.DEVICE)
            put("Product", Build.PRODUCT)
            put("Android", "${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            put("Security patch", Build.VERSION.SECURITY_PATCH)
            put("Build ID", Build.DISPLAY)
            put("ABI", Build.SUPPORTED_ABIS.joinToString())
            put("Kernel", System.getProperty("os.version") ?: "?")
            put("Fingerprint", Build.FINGERPRINT)
        }.toString()

        @JavascriptInterface
        fun checkRoot() {
            Thread {
                val id = runOnce("su -c id")
                val rooted = id?.contains("uid=0") == true
                val se = runOnce("getenforce")?.trim() ?: "?"
                js("window.onRootResult($rooted, ${JSONObject.quote(se)})")
            }.start()
        }

        @JavascriptInterface
        fun shellStart() {
            if (shell?.isAlive == true) return
            try {
                val p = ProcessBuilder("su").redirectErrorStream(true).start()
                shell = p
                writer = OutputStreamWriter(p.outputStream)
                out("[root shell started]\n")
                Thread {
                    try {
                        val r = p.inputStream.bufferedReader()
                        val buf = CharArray(2048)
                        while (true) {
                            val n = r.read(buf)
                            if (n < 0) break
                            out(String(buf, 0, n))
                        }
                    } catch (_: Exception) {}
                    out("\n[shell closed]\n")
                }.start()
            } catch (e: Exception) {
                out("[could not start su: ${e.message}]\n")
            }
        }

        @JavascriptInterface
        fun shellWrite(cmd: String) {
            Thread {
                try { writer?.apply { write(cmd + "\n"); flush() } }
                catch (e: Exception) { out("[write failed: ${e.message}]\n") }
            }.start()
        }

        @JavascriptInterface
        fun shellStop() { shell?.destroy(); shell = null; writer = null }
    }

    private fun out(s: String) = js("window.onShellOutput(${JSONObject.quote(s)})")

    private fun runOnce(cmd: String): String? = try {
        val p = ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start()
        val t = p.inputStream.bufferedReader().readText()
        p.waitFor(); t
    } catch (e: Exception) { null }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }

    override fun onDestroy() {
        shell?.destroy()
        super.onDestroy()
    }
}

package com.bob.easyroot

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.Toast
import org.json.JSONObject
import java.io.OutputStreamWriter

/**
 * Thin native layer. All UI lives in assets/index.html (JavaScript).
 * JS can call:  Native.deviceInfo(), Native.checkRoot(), Native.shellStart(),
 *               Native.shellWrite(cmd), Native.shellStop()
 * Native calls back: window.onRootResult(rooted, selinux), window.onShellOutput(text)
 *
 * Mod / SukiSU additions:
 *   Native.sukiStatus(), Native.openSuki(), Native.openStore(),
 *   Native.mods(), Native.checkMod(id), Native.installMod(id), Native.runMod(id)
 * Callbacks: window.onModStatus, onModProgress, onModInstallDone, onModOutput, onModRunDone, onResumeApp
 */
class MainActivity : Activity() {

    private lateinit var web: WebView
    private var shell: Process? = null
    private var writer: OutputStreamWriter? = null
    private val modManager by lazy { ModManager(this) { code -> js(code) } }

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

        /**
         * Unprivileged check: looks for an su binary on disk with `which`/`ls`
         * in common locations. This never calls `su -c ...` itself, so it
         * never triggers a SukiSU Nova / Magisk permission prompt. It tells
         * you a root binary EXISTS, not that this app has been granted
         * access to it — the Terminal tab is what actually finds that out,
         * the first time it tries to start a real `su` shell.
         */
        @JavascriptInterface
        fun checkRoot() {
            Thread {
                val found = runOnce("which su 2>/dev/null") ?: ""
                val commonPaths = listOf(
                    "/system/bin/su", "/system/xbin/su",
                    "/sbin/su", "/data/adb/ksud", "/data/adb/su"
                )
                val pathHit = commonPaths.any { runOnce("ls $it 2>/dev/null")?.trim()?.isNotEmpty() == true }
                val rooted = found.trim().isNotEmpty() || pathHit
                val se = runOnce("getenforce")?.trim() ?: "?"
                js("window.onRootResult($rooted, ${JSONObject.quote(se)})")
            }.start()
        }


        // ---------------- SukiSU Nova gate ----------------

        @JavascriptInterface
        fun sukiStatus(): String {
            val s = modManager.findSuki()
            return JSONObject().apply {
                put("installed", s != null)
                put("package", s?.first ?: JSONObject.NULL)
                put("label", s?.second ?: JSONObject.NULL)
            }.toString()
        }

        @JavascriptInterface
        fun openSuki(): Boolean = launchApp(modManager.findSuki()?.first)

        /** Opens the Tiramisu store (matches "tiramisu", "uncapped" or "tir.am.isu"). */
        @JavascriptInterface
        fun openStore(): Boolean = launchApp(modManager.findStore()?.first)

        // ---------------- Mods ----------------

        @JavascriptInterface
        fun mods(): String = org.json.JSONArray().apply {
            Mods.all.forEach { m ->
                put(JSONObject().apply {
                    put("id", m.id)
                    put("game", m.game)
                    put("name", m.name)
                    put("dirName", m.dirName)
                    put("hasUrl", m.zipUrl != null)
                })
            }
        }.toString()

        @JavascriptInterface
        fun checkMod(id: String) { Mods.byId(id)?.let { modManager.check(it) } }

        @JavascriptInterface
        fun installMod(id: String) { Mods.byId(id)?.let { modManager.install(it) } }

        @JavascriptInterface
        fun runMod(id: String) { Mods.byId(id)?.let { modManager.run(it) } }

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

        /**
         * Opens Android's own Developer Options / Wireless debugging screen
         * (not a Meta/Horizon settings panel). Falls back to the general
         * Developer Options page on older API levels that lack the direct
         * wireless-debugging screen.
         */
        @JavascriptInterface
        fun openWirelessDebuggingSettings() {
            runOnUiThread {
                // There is no public Settings.ACTION_WIRELESS_DEBUGGING_SETTINGS
                // constant in the SDK (hence the earlier build failure); this is
                // the raw action string some OEM Settings apps respond to. We
                // still guard it with a try/fallback since it isn't guaranteed.
                try {
                    startActivity(Intent("android.settings.WIRELESS_DEBUGGING_SETTINGS"))
                    return@runOnUiThread
                } catch (_: ActivityNotFoundException) {
                    // fall through to the general developer-options screen
                } catch (_: Exception) { }
                try {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
                } catch (_: Exception) {
                    Toast.makeText(
                        this@MainActivity,
                        "Couldn't open Developer Options — open it manually from Settings.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

        /**
         * This does NOT perform the ADB pairing handshake itself — that's a
         * TLS/mDNS exchange Android's own Wireless debugging screen handles.
         * This just remembers the code you typed so you don't lose track of
         * it while you switch over to Settings and pair it there by hand.
         */
        @JavascriptInterface
        fun adbPair(code: String) {
            getSharedPreferences("easyroot", MODE_PRIVATE)
                .edit().putString("last_pairing_code", code).apply()
        }
    }

    private fun launchApp(pkg: String?): Boolean {
        val intent = pkg?.let { modManager.launchIntentFor(it) } ?: return false
        runOnUiThread {
            try { startActivity(intent) } catch (_: Exception) { }
        }
        return true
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

    override fun onResume() {
        super.onResume()
        // Lets the page re-check for SukiSU Nova after the user comes back from Tiramisu.
        if (::web.isInitialized) js("window.onResumeApp && window.onResumeApp()")
    }

    override fun onDestroy() {
        shell?.destroy()
        super.onDestroy()
    }
}

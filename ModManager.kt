package com.bob.easyroot

import android.content.Context
import android.content.Intent
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream

/**
 * Package lookups, mod presence checks (as root, because the Download folder is not
 * readable by a scoped-storage app), download + safe extraction, and the root run command.
 * All results go back to the WebView through [emit] as JavaScript snippets.
 */
class ModManager(private val ctx: Context, private val emit: (String) -> Unit) {

    private val busy = AtomicBoolean(false)

    /** Folder (absolute path) where each mod was last found or installed. */
    private val resolvedDir = ConcurrentHashMap<String, String>()

    // ---------------------------------------------------------------- packages

    private fun norm(s: String) = s.lowercase().replace(" ", "").replace("-", "").replace("_", "")

    /** SukiSU Nova: package com.sukisu.nova, or "sukisu nova" in the package name or app label. */
    private fun matchesSuki(pkg: String, label: String): Boolean {
        val p = pkg.lowercase()
        val l = norm(label)
        return p == "com.sukisu.nova" || p.contains("sukisu.nova") || p.contains("sukisunova") ||
            l.contains("sukisunova")
    }

    /** Tiramisu store: "tiramisu", "uncapped" or "tir.am.isu" in package name or label. */
    private fun matchesStore(pkg: String, label: String): Boolean {
        val p = pkg.lowercase()
        val l = label.lowercase()
        return listOf("tiramisu", "uncapped", "tir.am.isu").any { p.contains(it) || l.contains(it) }
    }

    private fun findApp(pred: (String, String) -> Boolean): Pair<String, String>? {
        val pm = ctx.packageManager
        for (app in pm.getInstalledApplications(0)) {
            val label = app.loadLabel(pm).toString()
            if (pred(app.packageName, label)) return app.packageName to label
        }
        return null
    }

    fun findSuki() = findApp(::matchesSuki)
    fun findStore() = findApp(::matchesStore)

    fun launchIntentFor(pkg: String): Intent? = ctx.packageManager.getLaunchIntentForPackage(pkg)

    // ---------------------------------------------------------------- root helpers

    private data class SuResult(val exit: Int, val output: String)

    private fun q(s: String) = JSONObject.quote(s)

    private fun runSu(cmd: String, timeoutSec: Long, onLine: ((String) -> Unit)? = null): SuResult {
        val p = try {
            ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
        } catch (e: IOException) {
            return SuResult(-1, "Could not start su: ${e.message}")
        }
        val timedOut = AtomicBoolean(false)
        val watchdog = Thread {
            try {
                if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) {
                    timedOut.set(true)
                    p.destroyForcibly()
                }
            } catch (_: InterruptedException) {
            }
        }
        watchdog.isDaemon = true
        watchdog.start()

        val sb = StringBuilder()
        try {
            p.inputStream.bufferedReader().use { r ->
                while (true) {
                    val line = r.readLine() ?: break
                    sb.append(line).append('\n')
                    onLine?.invoke(line)
                }
            }
        } catch (_: IOException) {
        }
        val exit = try { p.waitFor() } catch (_: InterruptedException) { -1 }
        watchdog.interrupt()
        if (timedOut.get()) {
            val msg = "[timed out after ${timeoutSec}s; no root grant, or the command hung]"
            sb.append(msg).append('\n')
            onLine?.invoke(msg)
        }
        return SuResult(exit, sb.toString())
    }

    // ---------------------------------------------------------------- check

    /** Shell snippet: prints __EASYROOT_PRESENT__:<dir> for the first folder holding ALL required files. */
    private fun presentScript(mod: ModDef): String {
        val files = mod.requiredFiles.joinToString(" ")
        return mod.dirNames.joinToString("; ") { d ->
            "ok=1; for f in $files; do [ -f \"${mod.dirPath(d)}/\$f\" ] || ok=0; done; " +
                "if [ \$ok = 1 ]; then echo \"__EASYROOT_PRESENT__:$d\"; exit 0; fi"
        } + "; echo __EASYROOT_MISSING__"
    }

    /** Reports window.onModStatus(id, "present" | "missing" | "error", detail). */
    fun check(mod: ModDef) {
        Thread {
            val r = runSu(presentScript(mod), 60)
            val found = r.output.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.startsWith("__EASYROOT_PRESENT__:") }
                ?.substringAfter(':')
                ?.takeIf { it in mod.dirNames }   // never trust the output beyond the known names
            val state = when {
                found != null -> "present"
                r.output.contains("__EASYROOT_MISSING__") -> "missing"
                else -> "error"
            }
            if (found != null) resolvedDir[mod.id] = mod.dirPath(found)
            val detail = when (state) {
                "present" -> found!!
                "error" -> r.output.trim().ifEmpty { "su returned exit code ${r.exit}. Is EasyRoot allowed in SukiSU Nova?" }
                else -> ""
            }
            emit("window.onModStatus(${q(mod.id)}, ${q(state)}, ${q(detail)})")
        }.start()
    }

    // ---------------------------------------------------------------- install

    private fun progress(mod: ModDef, phase: String, pct: Int, msg: String) =
        emit("window.onModProgress(${q(mod.id)}, ${q(phase)}, $pct, ${q(msg)})")

    fun install(mod: ModDef) {
        if (!busy.compareAndSet(false, true)) {
            emit("window.onModInstallDone(${q(mod.id)}, false, ${q("Another operation is still running.")})")
            return
        }
        Thread {
            var ok = false
            var message: String
            try {
                doInstall(mod)
                ok = true
                message = "Installed to ${mod.dir}"
            } catch (e: Exception) {
                message = e.message ?: e.javaClass.simpleName
            } finally {
                busy.set(false)
            }
            emit("window.onModInstallDone(${q(mod.id)}, $ok, ${q(message)})")
        }.start()
    }

    private fun doInstall(mod: ModDef) {
        val work = File(ctx.cacheDir, "mods/${mod.id}")
        work.deleteRecursively()
        val stage = File(work, "stage")
        val last = File(work, "last")
        if (!stage.mkdirs() || !last.mkdirs()) throw IOException("Could not create the working folder.")
        try {
            val zip = File(work, "mod.zip")

            // 1) a zip already sitting in Download (looked inside to confirm it is the right mod)
            progress(mod, "inspect", -1, "Looking for a zip in Download…")
            val localName = findLocalZip(mod, zip)
            if (localName != null) {
                progress(mod, "extract", -1, "Found $localName in Download. Extracting…")
            } else {
                // 2) otherwise download it
                val url = mod.zipUrl ?: throw IOException(
                    "No zip for ${mod.name} found in Download, and no download link is configured. " +
                        "Put the zip (name containing \"${mod.zipNameHints.first()}\") in Download and retry."
                )
                if (!url.startsWith("https://")) throw IOException("Only https:// download links are allowed.")
                progress(mod, "download", 0, "Downloading ${mod.name}…")
                download(url, zip, mod)

                mod.zipSha256?.let { expected ->
                    progress(mod, "verify", -1, "Verifying download…")
                    val actual = sha256(zip)
                    if (!actual.equals(expected, ignoreCase = true)) {
                        throw IOException("SHA-256 mismatch. Expected $expected but got $actual.")
                    }
                }
            }

            progress(mod, "extract", -1, "Extracting…")
            unzipSafe(zip, stage)

            val kids = stage.listFiles()?.filter { it.name != "__MACOSX" } ?: emptyList()
            val root = if (kids.size == 1 && kids[0].isDirectory) kids[0] else stage

            val missing = mod.requiredFiles.filterNot { File(root, it).isFile }
            if (missing.isNotEmpty()) throw IOException("Archive is missing: ${missing.joinToString(", ")}")

            // run-android.sh is copied last so a half-finished copy never looks "installed".
            val script = File(root, "run-android.sh")
            val lastScript = File(last, "run-android.sh")
            if (!script.renameTo(lastScript)) {
                script.copyTo(lastScript, overwrite = true)
                script.delete()
            }

            progress(mod, "copy", -1, "Copying to Download…")
            val r = runSu(
                "mkdir -p \"${mod.dir}\" && cp -r \"${root.absolutePath}/.\" \"${mod.dir}/\" && " +
                    "cp \"${lastScript.absolutePath}\" \"${mod.dir}/run-android.sh\" && " +
                    "[ -f \"${mod.dir}/run-android.sh\" ] && echo __EASYROOT_OK__",
                120
            )
            if (!r.output.contains("__EASYROOT_OK__")) {
                throw IOException("Copy to Download failed: ${r.output.trim().ifEmpty { "exit ${r.exit}" }}")
            }
            resolvedDir[mod.id] = mod.dir
        } finally {
            work.deleteRecursively()
        }
    }

    /** File names we are willing to put inside a root shell command. */
    private val safeName = Regex("^[A-Za-z0-9._ ()+\\-]+$")

    /**
     * Lists Download as root, picks .zip files whose name contains one of the mod's hints (newest first),
     * copies each to [dest] through root `cat`, and returns the file name of the first one whose
     * contents contain every required file.
     */
    private fun findLocalZip(mod: ModDef, dest: File): String? {
        val ls = runSu("ls -1t \"${Mods.DOWNLOAD_ROOT}\"", 30)
        if (ls.exit != 0) return null
        val names = ls.output.lines()
            .map { it.trim() }
            .filter { it.endsWith(".zip", ignoreCase = true) && safeName.matches(it) }
            .filter { n -> val l = n.lowercase(); mod.zipNameHints.any { l.contains(it) } }
        for (name in names.take(5)) {
            progress(mod, "inspect", -1, "Inspecting $name…")
            if (!rootCopy("${Mods.DOWNLOAD_ROOT}/$name", dest, 300L * 1024 * 1024)) continue
            if (zipHasRequired(dest, mod)) return name
            dest.delete()
        }
        return null
    }

    /** Copies a file by streaming `su -c cat` into [dest]; avoids ownership and SELinux problems. */
    private fun rootCopy(src: String, dest: File, maxBytes: Long): Boolean {
        val p = try {
            ProcessBuilder("su", "-c", "cat \"$src\"").start()
        } catch (e: IOException) {
            return false
        }
        val errDrain = Thread { try { p.errorStream.readBytes() } catch (_: IOException) { } }
        errDrain.isDaemon = true
        errDrain.start()
        var total = 0L
        try {
            p.inputStream.use { ins ->
                FileOutputStream(dest).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > maxBytes) throw IOException("file too large")
                        out.write(buf, 0, n)
                    }
                }
            }
        } catch (e: IOException) {
            p.destroyForcibly()
            dest.delete()
            return false
        }
        val ok = p.waitFor() == 0 && total > 0
        if (!ok) dest.delete()
        return ok
    }

    /** Looks inside the zip: every required file must be present, at the root or under one top folder. */
    private fun zipHasRequired(zip: File, mod: ModDef): Boolean = try {
        ZipFile(zip).use { zf ->
            val names = zf.entries().asSequence()
                .filter { !it.isDirectory }
                .map { it.name.replace('\\', '/') }
                .filter { !it.startsWith("__MACOSX/") }
                .toList()
            val tops = names.map { it.substringBefore('/', "") }.toSet()
            val prefix = if (tops.size == 1 && tops.first().isNotEmpty()) tops.first() + "/" else ""
            mod.requiredFiles.all { names.contains(prefix + it) }
        }
    } catch (e: Exception) {
        false
    }

    private fun download(url: String, dest: File, mod: ModDef) {
        val maxBytes = 300L * 1024 * 1024
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        conn.instanceFollowRedirects = true
        try {
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) throw IOException("Download failed: HTTP $code")
            val total = conn.contentLengthLong
            if (total > maxBytes) throw IOException("Download is larger than the ${maxBytes / 1024 / 1024} MB limit.")
            var done = 0L
            var lastPct = -1
            conn.inputStream.use { input ->
                FileOutputStream(dest).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        done += n
                        if (done > maxBytes) throw IOException("Download exceeded the size limit.")
                        out.write(buf, 0, n)
                        if (total > 0) {
                            val pct = (done * 100 / total).toInt()
                            if (pct != lastPct) {
                                lastPct = pct
                                progress(mod, "download", pct, "Downloading ${mod.name}… $pct%")
                            }
                        }
                    }
                }
            }
            if (done == 0L) throw IOException("Download was empty.")
        } finally {
            conn.disconnect()
        }
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(f).use { ins ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** Zip extraction with path-traversal, entry-count and total-size limits. */
    private fun unzipSafe(zip: File, outDir: File) {
        val outCanon = outDir.canonicalPath
        val maxEntries = 5000
        val maxTotal = 400L * 1024 * 1024
        var entries = 0
        var total = 0L
        ZipInputStream(BufferedInputStream(FileInputStream(zip))).use { zin ->
            while (true) {
                val e = zin.nextEntry ?: break
                if (++entries > maxEntries) throw IOException("Archive has too many entries.")
                val target = File(outDir, e.name)
                val canon = target.canonicalPath
                if (canon != outCanon && !canon.startsWith(outCanon + File.separator)) {
                    throw IOException("Blocked unsafe path in archive: ${e.name}")
                }
                if (e.isDirectory) {
                    target.mkdirs()
                    continue
                }
                target.parentFile?.mkdirs()
                FileOutputStream(target).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = zin.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > maxTotal) throw IOException("Archive expands beyond the size limit.")
                        out.write(buf, 0, n)
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- run

    /** Streams window.onModOutput(id, text) and ends with window.onModRunDone(id, exitCode). */
    fun run(mod: ModDef) {
        if (!busy.compareAndSet(false, true)) {
            emit("window.onModOutput(${q(mod.id)}, ${q("Another operation is still running.\n")})")
            emit("window.onModRunDone(${q(mod.id)}, -1)")
            return
        }
        Thread {
            var exit = -1
            try {
                val cmd = mod.commandFor(resolvedDir[mod.id] ?: mod.dir)
                emit("window.onModOutput(${q(mod.id)}, ${q("$ su -c '$cmd'\n")})")
                val r = runSu(cmd, mod.runTimeoutSec) { line ->
                    emit("window.onModOutput(${q(mod.id)}, ${q(line + "\n")})")
                }
                exit = r.exit
            } finally {
                busy.set(false)
            }
            emit("window.onModRunDone(${q(mod.id)}, $exit)")
        }.start()
    }
}

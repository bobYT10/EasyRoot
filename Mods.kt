package com.bob.easyroot

/**
 * Mod catalog. Everything here is data; ModManager does the work.
 *
 * Provenance:
 *  - dirNames[0] / command: given by the project owner, run as `su -c 'sh "<dir>/run-android.sh"'`.
 *  - "striped": primary folder is `StripedClient-Android-v1.1.1` (Striped README + the agent's hardcoded
 *    /sdcard/Download/StripedClient-Android-v1.1.1/Soundboard path); `Striped-Client-Android-v1.1.1` is accepted too.
 *  - requiredFiles for "ii": from the ii package README. For "striped": from the files its launcher
 *    (android/run-on-device.sh) requires: injector and agent.
 *  - zipNameHints: lowercase fragments used to pick candidate .zip files in Download by file name.
 *  - zipUrl / zipSha256: PLANNED values. They are valid only once GitHub release tag `mods-1` exists on
 *    bobYT10/EasyRoot with exactly these two asset names. The hashes are those of the zips built in chat.
 *    Until then the download step fails with HTTP 404 (local zips in Download still work).
 *  - runTimeoutSec: my own choice, not measured. Striped's launcher waits for a READY log line,
 *    so it gets longer.
 */
data class ModDef(
    val id: String,
    val game: String,
    val name: String,
    val dirNames: List<String>,
    val zipNameHints: List<String>,
    val zipUrl: String?,
    val zipSha256: String?,
    val requiredFiles: List<String>,
    val runTimeoutSec: Long
) {
    /** Folder the app installs into (first entry). */
    val dirName: String get() = dirNames.first()
    val dir: String get() = dirPath(dirName)

    fun dirPath(name: String): String = "${Mods.DOWNLOAD_ROOT}/$name"

    /** The exact string passed as the argument of `su -c`. */
    fun commandFor(dirPath: String): String = "sh \"$dirPath/run-android.sh\""
}

object Mods {
    const val DOWNLOAD_ROOT = "/storage/emulated/0/Download"

    val all: List<ModDef> = listOf(
        ModDef(
            id = "ii",
            game = "Gorilla Tag",
            name = "ii's Stupid Menu (better)",
            dirNames = listOf("ii-menu-quest-tag-android"),
            zipNameHints = listOf("ii-menu", "ii_menu", "ii menu"),
            zipUrl = "https://github.com/bobYT10/EasyRoot/releases/download/mods-1/ii-menu-quest-tag-android.zip",
            zipSha256 = "536d97e3713441045f3a65c0b1fb25a2c38d5796d36364f0bbd5b04c0434369d",
            requiredFiles = listOf(
                "run-android.sh",
                "android/run-on-device.sh",
                "android/agent.js",
                "android/vendor/frida-inject"
            ),
            runTimeoutSec = 120
        ),
        ModDef(
            id = "striped",
            game = "Gorilla Tag",
            name = "Striped Client",
            // Primary = the folder name the package itself uses (its soundboard path is hardcoded to it).
            // The hyphenated spelling you originally gave is still accepted and run if that folder exists.
            dirNames = listOf("StripedClient-Android-v1.1.1", "Striped-Client-Android-v1.1.1"),
            zipNameHints = listOf("striped"),
            zipUrl = "https://github.com/bobYT10/EasyRoot/releases/download/mods-1/StripedClient-Android-v1.1.1.zip",
            zipSha256 = "8c21475a330a31e1da34318cbe7f1e43f795a4c0544654037d480319af5a0230",
            requiredFiles = listOf(
                "run-android.sh",
                "android/run-on-device.sh",
                "android/agent.js",
                "android/vendor/frida-inject"
            ),
            runTimeoutSec = 180
        )
    )

    fun byId(id: String): ModDef? = all.firstOrNull { it.id == id }
}

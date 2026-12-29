# EasyRoot

Quest/Android app that checks for SukiSU Nova, walks you through granting root, and launches Gorilla Tag mods
(ii's Stupid Menu, Striped Client, EasyMenu) from a "Mod" tab.

## Build
GitHub Actions builds a debug APK on every push (Actions tab, artifact `EasyRoot`).
Local: `gradle assembleDebug` (Gradle 8.7, JDK 17, Android SDK 34).

## Mods
Catalog is in `app/src/main/java/com/bob/easyroot/Mods.kt`. Each mod lives in `Download/<folder>` on the device.
If the folder is missing, the app looks for a matching `.zip` in Download, then downloads from the release link in `Mods.kt`.
Zips are expected in the repo root (main branch), downloaded via `https://github.com/bobYT10/EasyRoot/raw/main/<file>`:
`ii-menu-quest-tag-android.zip`, `StripedClient-Android-v1.1.1.zip`, `EasyMenu-Android-v1.6.0.zip`.

Mods can get accounts banned. Use at your own risk, preferably in dedicated modding lobbies.

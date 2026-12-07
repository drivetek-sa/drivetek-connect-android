# Drivetek Connect

A rebranded build of the [Pangolin Android client](https://github.com/fosrl/android)
(AGPL-3.0, © Fossorial, Inc.) for Drivetek's self-hosted Pangolin at
`pangolin.aloqaili.xyz`. The `drivetek` branch carries the rebrand on top of
upstream; `main` follows upstream.

## What differs from upstream

- Application ID `sa.drivetek.connect`, so it installs beside the official app.
  The Kotlin namespace stays `net.pangolin.Pangolin` to keep merges small.
- Name "Drivetek Connect", Drivetek "D" launcher and tile icons, the
  "DRIVETEK." wordmark, and the teal `#00B8A9` / navy `#0A1F44` colours from
  drivetek.sa.
- Version code `upstream × 100 + n` (0.11.0 / 34 → `3401`), name
  `<upstream>-dtc.<n>`.
- Release signing from `~/.config/drivetek-connect/keystore.properties`
  (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`), or another path
  given as `-PdrivetekKeystoreProperties=…`. Without it the release APK is
  unsigned, as upstream. The key is not in this repository.

The device-auth app name sent to the server ("Pangolin Android"), the
`pangolin://` sign-in scheme and on-device storage paths are unchanged, so the
server treats it as the stock client.

## Build

Needs the Android SDK with NDK `29.0.14206865` and JDK 21; the Go toolchain for
the tunnel library is downloaded and hash-checked by the build.

```sh
echo "sdk.dir=$HOME/Android/Sdk" > local.properties
./gradlew assembleRelease   # app/build/outputs/apk/release/app-release.apk
```

## Taking a new upstream release

```sh
git fetch upstream
git checkout main && git merge --ff-only upstream/main && git push origin main
git checkout drivetek && git rebase main
# bump versionCode/versionName, build, tag v<upstream>-dtc.<n>, release the APK
```

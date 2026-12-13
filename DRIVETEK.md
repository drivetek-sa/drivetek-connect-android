# Drivetek Connect

A rebranded build of the [Pangolin Android client](https://github.com/fosrl/android)
(AGPL-3.0, © Fossorial, Inc.) for Drivetek's self-hosted Pangolin at
`p.aloqaili.xyz`. The `drivetek` branch carries the rebrand on top of
upstream; `main` follows upstream.

## What differs from upstream

- Application ID `sa.drivetek.connect`, so it installs beside the official app.
  The Kotlin namespace stays `net.pangolin.Pangolin` to keep merges small.
- Name "Drivetek Connect", Drivetek "D" launcher and tile icons, the
  "DRIVETEK." wordmark, and the teal `#00B8A9` / navy `#0A1F44` colours from
  drivetek.sa.
- Version: the Drivetek number all the apps share and release together
  (`1.0`, `1.1`…), shown with the upstream release this branch is rebased on
  ("1.0 - 0.12.0"). Both are at the top of `app/build.gradle.kts`; the server
  sees only the upstream version, as from the stock client. Version code
  `major × 10000 + minor × 100` (1.0 → `10000`; extra test builds add 1, 2…).
  Until 13 Dec 2026 versions were `<upstream>-dtc.<n>` (code
  `upstream × 100 + n`, last `0.12.0-dtc.2` / 3502).
- Release signing from `~/.config/drivetek-connect/keystore.properties`
  (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`), or another path
  given as `-PdrivetekKeystoreProperties=…`. Without it the release APK is
  unsigned, as upstream. The key is not in this repository.
- The built-in server is Drivetek's, `https://p.aloqaili.xyz`
  (`util/DrivetekServer.kt`), in place of Pangolin Cloud. Sign-in offers
  "Drivetek" or "Self-hosted" with a URL; Pangolin Cloud is gone from the
  choices but can still be typed as a URL. `DrivetekServer.isDefault` also
  accepts the server's earlier name, `pangolin.aloqaili.xyz`, whose API still
  answers.

The device-auth app name sent to the server ("Pangolin Android"), the
`pangolin://` sign-in scheme and on-device storage paths are unchanged, so the
server treats it as the stock client.

## Drop

A Taildrop stand-in, as in the desktop and Apple apps (code in
`app/src/main/java/net/pangolin/Pangolin/drop/`). Files wait on a small inbox
server until the receiving device collects them: dufs with one folder per
device, published as an org's **private resource named `drop`**. The app looks
for that resource in the current org with the launcher API and uses its
address; orgs without one have no Drop. The protocol is pgdrop's, so all the
apps and the `pgdrop` command interoperate.

- **Send:** the drawer's Drop screen → a device → the system file picker
  (several files at once), or "Drop" in any app's share sheet → a device. The
  files are opened before the share screen closes, since a share's read grant
  ends with it. `file:` URIs and the app's own content are refused, so another
  app can't use the share target to upload this app's private files. Uploads go to a hidden `.name.<random>.part` moved into place
  when complete; a clash becomes `name (2).ext`; `.env` arrives as `env`. A
  notification says when they're sent or why not.
- **Receive:** while signed in, connected and Drop is on, the app checks this
  device's inbox every 3 s with the app open and every 30 s in the background
  (where it also asks the Pangolin API about a missing drop resource only every
  30 minutes, and refreshes the device list only when it's empty).
  A file is collected once the server's upload list shows it complete (or
  after 30 s unchanged, by the server's clock), checked against the server's
  SHA-256, saved and only then deleted from the server. Android 10 and later
  save to Downloads through MediaStore (pending until complete, no storage
  permission; MediaStore picks a free name). Android 9 and older save to the
  app's own `Android/data/sa.drivetek.connect/files/Download`. One notification
  per batch (tap opens the file); the last 20 arrivals are listed on the Drop
  screen.
- **Settings → General:** Drop on by default (`dropEnabled`); Inbox Name
  (`dropInbox`) defaults to the device name (lowercase, `[a-z0-9._-]`; the
  model name when the device name has no such characters). The app
  creates its inbox if it is missing.
- Strict Private DNS bypasses the tunnel's DNS, so the drop server's name may
  not resolve; the Drop screen says so.

Tests: `./gradlew :app:testDebugUnitTest --tests 'net.pangolin.Pangolin.drop.*'`
(a fake dufs on MockWebServer). `DropLiveTest` also runs a round trip against a
real server when `DROP_TEST_URL` and `DROP_TEST_INBOX` are set; use the
computer's own inbox.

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
# set upstreamVersion in app/build.gradle.kts; drivetekVersion moves with the
# next release of all the apps; build, tag dtc-android-<version>, release the APK
```

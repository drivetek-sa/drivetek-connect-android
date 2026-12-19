# Drivetek Connect

Drivetek's Android client for its self-hosted server at `connect.aloqaili.xyz`, a
fork of [fosrl/android](https://github.com/fosrl/android) (AGPL-3.0,
© Fossorial, Inc.); the About screen shows the AGPL notices (no "Based on Pangolin" line, owner, 18 Dec 2026). The
`drivetek` branch carries Drivetek's changes on top of upstream; `main`
follows upstream.

## What differs from upstream

- Application ID `sa.drivetek.connect`, so it installs beside the official app.
  Since 1.5 no upstream name is left: the Gradle namespace and Kotlin packages
  are `sa.drivetek.connect` (the tunnel module `sa.drivetek.connect.PacketTunnel`),
  classes `DrivetekConnect…`, resources `drivetek_…`, the Go library
  `libdrivetek-connect-go`, as `../NAMING.md` in the umbrella repository sets
  out. Upstream rebases conflict more for it.
- Name "Drivetek Connect", Drivetek "D" launcher and tile icons, the
  "DRIVETEK." wordmark, and the teal `#00B8A9` / navy `#0A1F44` colors from
  drivetek.sa. Upstream's documentation, terms and privacy links are gone;
  Documentation opens this file, and About shows the AGPL notices linking
  `LICENSE`, and this fork's source.
- Version: the Drivetek number all the apps share and release together
  (`1.0`, `1.1`…), shown with the upstream release this branch is rebased on
  ("1.0 - 0.12.0"). Both are at the top of `app/build.gradle.kts`; the server
  is sent only the upstream version, which its version checks know. Version code
  `major × 10000 + minor × 100` (1.0 → `10000`; extra test builds add 1, 2…).
  Until 13 Dec 2026 versions were `<upstream>-dtc.<n>` (code
  `upstream × 100 + n`, last `0.12.0-dtc.2` / 3502).
- Release signing from `~/.config/drivetek-connect/keystore.properties`
  (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`), or another path
  given as `-PdrivetekKeystoreProperties=…`. Without it the release APK is
  unsigned, as upstream. The key is not in this repository.
- The built-in server is Drivetek's, `https://connect.aloqaili.xyz`
  (`util/DrivetekServer.kt`), in place of upstream's hosted service. Sign-in
  offers "Drivetek" or "Self-hosted" with a URL. The server's earlier names,
  `p.aloqaili.xyz` and `pangolin.aloqaili.xyz`, still count as Drivetek
  (`DrivetekServer.isDefault`): its API still answers on them.
- What the server sees: the agent "Drivetek Connect Android", the
  device-login application name "Drivetek Connect Android Client" and the user
  agent `drivetek-connect-android-<upstream version>`. The server only stores
  and shows these; its dashboard's Agent filter knows only upstream's names.
  Wire names the stock server defines (API paths, JSON fields, the
  `p_session_token` cookie) are unchanged.
- The app registers `drivetek-connect://` and also handles `pangolin://`,
  because the stock server's device-login success page opens that to return
  to the app. Nothing of ours links to it.
- Copy SSH Command copies `drivetek-connect ssh …`, the command of the
  Drivetek Connect CLI.
- Signing in stops as soon as the server says the code is gone. When the code
  disappears after the app saw it waiting, a dialog says another device used it,
  and that changing the password signs out every other
  session (`util/DeviceAuthPoll.kt`, `SignInCodeActivity.stopSignIn`). Upstream
  reads the code's state from the wrong field, so it never notices and keeps
  polling until its own 5 minutes run out.
- A network drop or a busy server doesn't end signing in. Upstream stopped
  polling for good on any failed poll, so a moment without signal while the
  user approved in the browser left the app waiting forever. It now retries
  network errors, unreadable answers (a captive portal) and HTTP 408, 429 and
  5xx, waiting 1, 2, 4, then 5 s between tries, until the code expires; any
  other HTTP error is the server's answer and stops with a dialog
  (`isTransientPollError`, `pollRetryDelayMs` in `util/DeviceAuthPoll.kt`).

## Upgrading from 1.4 and earlier

1.5 renamed everything stored on the phone. `util/NameMigration.kt` moves it
at the first start, before anything reads it, and logs each move to logcat and
the app log:

| 1.4 and earlier | 1.5 |
|---|---|
| `files/Pangolin/accounts.json` | `files/drivetek-connect/accounts.json` |
| `files/Pangolin/pangolin.json` | `files/drivetek-connect/drivetek-connect.json` |
| `files/pangolin.log`, `.1`–`.3` | `files/drivetek-connect.log`, `.1`–`.3` |
| `files/pangolin.sock` | `files/drivetek-connect.sock` (old one deleted) |
| encrypted prefs `pangolin_secrets` | `drivetek_connect_secrets`, re-encrypted entry by entry |
| notification channel `pangolin_vpn` | `drivetek_connect_vpn` (old one deleted) |

Each step acts only while the old name exists and deletes it once the data is
safe under the new one; a failed step runs again at the next start, and where
both names exist the new one wins. The Keystore master key is androidx's
default alias and stays. General settings live in the package-named default
preferences and need no move. Accounts, sessions and settings carry over.

What a 1.4 user notices: a quick-settings tile added under 1.4 disappears (its
service class was renamed) and has to be added again; the VPN notification's
channel settings start over; a share-sheet "Drop" target pinned under 1.4 may
need pinning again; launchers that keep the old activity name may drop the
home-screen icon. Always-On VPN, VPN permission and the battery-optimization
exemption belong to the package and stay. The app has no boot receiver,
widgets or app shortcuts.

## Drop

A Taildrop stand-in, as in the desktop and Apple apps (code in
`app/src/main/java/sa/drivetek/connect/drop/`). Files wait on a small inbox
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
  (where it also asks the server's API about a missing drop resource only every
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

Tests: `./gradlew :app:testDebugUnitTest --tests 'sa.drivetek.connect.drop.*'`
(a fake dufs on MockWebServer). `DropLiveTest` also runs a round trip against a
real server when `DROP_TEST_URL` and `DROP_TEST_INBOX` are set; use the
computer's own inbox.

## Share VPN via Tethering

Settings → General has a **Share VPN via Tethering** switch (`tetheringShareEnabled`,
default off). While the VPN is fully connected, devices on this phone's Wi-Fi hotspot or
USB tethering use the active tunnel with its existing peers, private-resource routes,
exit node and DNS. No root and no configuration on the tethered devices are needed; it
does need **Shizuku** (server 13 or newer) running on the phone, and **Android 13 or
newer**. Code is in `app/src/main/java/sa/drivetek/connect/tethering/`.

- **How it works.** Android never sends tethered (forwarded) traffic through an app's
  VpnService, so the app asks Android for a *test network* TUN and tells tethering to
  prefer test networks as its upstream (`TestNetworkManager.createTunInterface` /
  `setupTestNetwork`, `TetheringManager.setPreferTestNetworks`, all called from a
  Shizuku user service that runs as the shell user). Android keeps doing DHCP, NAT and
  forwarding for hotspot and USB; that traffic now enters the test-network TUN instead of
  mobile data or Wi-Fi. The app attaches a duplicate of that TUN descriptor to the
  existing tunnel (`GoBackend.addTetherDevice`), and the Go backend feeds it into the same
  WireGuard device as the VPN TUN. The seam is a small patch to `github.com/fosrl/olm`
  carried in `tunnel/tools/libdrivetek-connect-go/olm-patch/`: `MiddleDevice` reads the
  tether TUN alongside the VPN TUN, source-NATs tracked IPv4 TCP/UDP/ICMP flows onto the
  client's tunnel IP (sites only accept the tunnel IP as source) and sends replies back
  to the test TUN. DNS works because tethered queries go to the VPN's DNS address, which
  reaches the tunnel DNS proxy through the same NAT. The shell helper fails closed: if
  Android picks any upstream other than the test TUN it stops that tethering; if the VPN
  disconnects the test TUN stays open but unread, so clients are blocked instead of
  leaking.
- **Limitations.** IPv4 only: the test network advertises only a documentation IPv4
  address, so Android does not delegate an IPv6 prefix to clients (no IPv6 leak; no
  IPv6 to tethered devices). Per-app exclusions and `exitNodeTakesPrecedence` aliases
  behave as for any tunnel traffic, but excluded apps on the phone do not affect tethered
  clients (they have no app identity on the phone). Turning the switch off stops the
  hotspot/USB tethering that was using the route (Android's `stopTethering`). The
  test-network preference is global per device; do not run another tool that uses it at
  the same time. If the helper process dies while a hotspot is active, Android can fall
  back to the physical upstream for a moment before the app restarts the helper and the
  test network; if that happens, turn hotspot/USB tethering off to be safe. One UI may
  restart the hotspot when protection begins (Android re-evaluates its upstream on
  start). Requires the Shizuku permission for this app. Wi-Fi + hotspot concurrency
  (using Wi-Fi as a client while hosting a hotspot) is device-dependent as usual.
- **Tests.** `app/src/test/.../tethering/TetheringSharePolicyTest.kt` (when the TUN is
  attached). The Go NAT/routing logic is tested in
  `olm-patch/device/tethering_test.go` (run with `go test` against a staged olm module;
  see the Makefile).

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

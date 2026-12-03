# TVS Dash

An **unofficial, community** Android app that puts richer information on a TVS
Apache RTR SmartXonnect instrument cluster over Bluetooth LE — turn‑by‑turn
directions from your usual maps app, caller name, messages and now‑playing —
and reads the bike's live telemetry back for ride logging and analytics.

> **Not affiliated with, endorsed by, or connected to TVS Motor Company.**
> "TVS", "Apache", "SmartXonnect" and related marks belong to their owners.
> This is a hobby interoperability project. Use entirely at your own risk
> (see [Disclaimer](#disclaimer)).

## What it does

- **Navigation on the dash** — reads the turn, distance and road from the maps
  app's own navigation notification and draws it on the cluster.
- **Calls** — shows the caller's name; the handlebar button answers (short
  press) or ends (long press) a call.
- **Messages & music** — a messaging app notification and the current track
  share the cluster's single text line, with navigation given priority.
- **Live telemetry** — speed, RPM, gear and odometer streamed from the bike
  into an in‑app live dashboard.
- **Fuel readout** — economy (km/L), burn rate (L/h), fuel used this ride and
  range, decoded from the cluster's own ECU frames (mileage scaling is
  provisional until confirmed on a ride).
- **Ride analytics** — GPX ride logs with speed, RPM and gear; rev‑range and
  slow‑traffic analysis; open‑map ride and traffic views; and a cinematic 3D
  ride replay.
- **In‑app updates** — checks GitHub Releases on launch and offers a one‑tap
  install of the newest build, with the changelog (see below).

## How it works

The cluster accepts short, plain‑text frames over a BLE characteristic
(a turn icon + distance + a line or two of text) and streams telemetry back on
another. The app translates a maps app's guidance and your phone's
notifications into those frames, and decodes the telemetry stream. No TVS
account, server or special hardware is involved.

Everything stays on the phone and the bike. Nothing is uploaded.

## Build

Standard Android/Gradle project (JDK 17, Android SDK 34):

```bash
./gradlew :app:assembleDebug
```

A smaller, side‑loadable arm64 build:

```bash
./gradlew :app:packageDebug -PphoneOnly
```

Provide your own `local.properties` (`sdk.dir=…`). An optional
`MAPS_API_KEY=…` line enables a Google map on the analytics screen; without it
the app falls back to open maps.

## Releases & in‑app auto‑update

Pushing to `main` runs [`.github/workflows/release.yml`](.github/workflows/release.yml),
which builds a **signed release APK**, names it `tvs-dash-<versionCode>.apk`,
and publishes a GitHub Release whose body is the commit changelog. The installed
app checks `releases/latest` on launch and, when a release's `versionCode` is
newer than the one installed, shows the changelog and offers a one‑tap download
and install via the system package installer.

> Fully silent install isn't possible on a non‑rooted phone: the flow is
> **check → changelog → one‑tap install** (the installer still asks, and the
> user must allow "install unknown apps" for the app once). `versionCode` is
> days‑since‑epoch, so updates are offered at most once a day.

**One‑time CI setup — four repository secrets** (Settings → Secrets and
variables → Actions). The release build is signed with your own keystore; the
keystore file itself is **never committed**, only its base64 as a secret:

```bash
# 1. Make a keystore once (keep the file safe — reusing it keeps the app's identity stable):
keytool -genkey -v -keystore release.jks -keyalg RSA -keysize 2048 -validity 10000 -alias tvsdash

# 2. Base64 it for the secret:
base64 -w0 release.jks        # macOS: base64 -i release.jks | tr -d '\n'
```

| Secret | Value |
|---|---|
| `KEYSTORE_BASE64` | output of the `base64` command above |
| `KEYSTORE_PASSWORD` | the keystore (store) password |
| `KEY_ALIAS` | the key alias (e.g. `tvsdash`) |
| `KEY_PASSWORD` | the key password |

Until these are set the workflow fails fast with a clear message (an unsigned
APK can't be installed). For local release builds, put the same four values in
`local.properties` as `RELEASE_STORE_FILE`, `RELEASE_STORE_PASSWORD`,
`RELEASE_KEY_ALIAS`, `RELEASE_KEY_PASSWORD`.

## Status

Early and experimental. The on‑dash call, navigation and music behaviour and
the handlebar‑button timing have had limited road testing — expect rough
edges. Issues and pull requests welcome.

## Disclaimer

This software talks to a vehicle instrument cluster. It is provided "as is",
with no warranty of any kind. You are solely responsible for using it safely
and legally. **Do not interact with the app while riding.** The authors accept
no liability for any damage, loss, injury, voided warranty or other
consequence arising from its use. It is an independent interoperability effort
and is not affiliated with TVS Motor Company in any way.

## Licence

[MIT](LICENSE).

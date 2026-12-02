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
- **Ride analytics** — GPX ride logs with speed, RPM and gear; rev‑range and
  slow‑traffic analysis; open‑map ride and traffic views; and a cinematic 3D
  ride replay.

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

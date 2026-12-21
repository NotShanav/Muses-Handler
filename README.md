# Muses Handler

Tiny Android companion for Muses (desktop). It reports what your phone is playing (title, artist, exact
position) to Muses on your laptop over the same Wi-Fi, so Muses can continue it at the same second.

No dependencies, no Compose, no background polling: it only reacts to media-session changes.

## Use
1. Install the APK (GitHub Actions > Build APK > artifact).
2. In Muses on the laptop: Settings > Experimental > Cross-device sync (experimental) > turn on.
3. In this app: turn on Notification access, allow battery "always", type the 6 digit code, Pair.
4. Play something on the phone. On the laptop click tray icon > "Continue from phone"
   (or Settings > Experimental > Cross-device sync > Continue from phone now).

## Protocol (v1, JSON over HTTP, all under /handoff/v1 on port 47631)
- UDP broadcast `MUSES_HANDOFF_DISCOVER_V1` to port 47632 -> `{app, name, port}`
- `GET hello`, `GET time` (no token), `POST pair {code, deviceId, deviceName}` -> `{token}`
- `POST state` (Bearer token): `{v:1, deviceId, title, artist, album, durationMs, playing, positionKnown,
  positionMs, positionAtElapsedMs, speed, sourceApp, sentAtElapsedMs, offsetMs, seq}`
  All timestamps are the phone's `SystemClock.elapsedRealtime()`; `offsetMs` = computer wall clock minus that clock.
- `GET commands` long-poll (<= 25 s) -> `{commands: ["pause"]}`

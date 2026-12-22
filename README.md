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

## Staying alive
Android and phone makers can silently stop a notification listener after hours and never restart it
(the setting still says "allowed"). Muses Handler fights this three ways: it asks Android to rebind itself
the moment it is stopped, a tiny watchdog job Android starts every ~15 minutes (and after a restart)
brings it back if it is down, and opening the app heals it too. The main screen shows whether the service
is really running, with a Restart service button. On Realme / Oppo / OnePlus also set, for this app:
Battery > Allow background activity, Auto-launch on, and lock it in the recent apps list.

## What leaves the phone (and what never does)
- Sent, only to your paired computer, only over your local network, always encrypted: song title, artist,
  length, playing/paused, position, speed.
- Never sent: notifications, album, app names, accounts, contacts, location, anything from other apps.
- Never read: notifications. The notification access permission is only how Android lets an app see
  media sessions; the two notification callbacks in `HandlerService` are empty.
- By default only well-known music apps are looked at (`Allowed.kt`); the switch on the main screen widens it.
- Only runs on Wi-Fi, and only ever contacts a private-network IP address (10.x, 172.16-31.x, 192.168.x).

See `SECURITY.md` for the threat model.

## Protocol (v2)
HTTP under `/handoff/v2` on port 47631; UDP discovery on 47632 (`MUSES_HANDOFF_DISCOVER_V2`).
- `GET hello`, `GET pairkey`, `POST pair {deviceId, deviceName, pub, tag}` -> `{tag, name}`
- `POST s/state | s/time | s/commands` (header `X-Muses-Device: <id>`): the body is
  `base64(iv || AES-256-GCM(json))` under a key made from the device secret, with AAD
  `req|<route>|<deviceId>`; the reply is sealed the same way with AAD `res|<route>|<deviceId>` and
  carries `echo` = the request's `ts`.
- state payload: `{v:2, title, artist, durationMs, playing, positionKnown, positionMs, positionAtElapsedMs,
  speed, sentAtElapsedMs, seq, offsetMs, ts}`; timestamps are the phone's `SystemClock.elapsedRealtime()`
  except `ts` (wall clock, replay window), and `offsetMs` = computer wall clock minus the phone's clock.
- commands: long-poll (<= 25 s) -> `{commands: ["pause"], echo}`

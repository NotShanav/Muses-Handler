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

## If it cannot find the laptop
"Find laptop and pair" tries, in order: the address it was last paired at, a broadcast on the Wi-Fi, then a quick
scan of the phone's own subnet for something listening on the Muses port (it only sends a plain "who are you"
and no secret). It forces this traffic onto the Wi-Fi even if mobile data or a VPN is on, or the Wi-Fi has no
internet. When nothing is found it says why in plain words. The usual causes:
1. Muses on the laptop is still the old version (the screen says "OLD Muses" if so).
2. Windows Firewall: in Muses > Settings > Experimental > Cross-device sync press **Allow through Windows Firewall**
   (or **Allow on all networks** if Windows labels your home Wi-Fi "Public"). That section also shows whether
   anything from a phone has reached the laptop at all, which tells a blocked firewall from a phone that is not trying.
3. Different network: guest Wi-Fi, a router with "client isolation", or the laptop on a different Wi-Fi band/VLAN.
You can always type the laptop's address (shown by Muses under Cross-device sync) into the address box.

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

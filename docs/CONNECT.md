# Laya Connect

Laya Connect moves playback between Laya on an Android phone and Laya desktop on the same
network. You can start a song on the phone, pick the PC in the player's device list, and the
PC carries on from the same track, position and queue while the phone pauses. It works the
other way round too. While the other device is playing, this one can work it like a remote:
play, pause, next, previous and seek.

It does not use BitChord Connect's protocol and cannot talk to it.

Connect is **off by default** on both sides (Settings → Laya Connect).

## Pieces

| Layer | Where | What |
|---|---|---|
| Wire models, messages, version | `shared/src/commonMain/.../connect/ConnectProtocol.kt` | `@Serializable` types, one JSON codec |
| Handoff state machine | `shared/src/commonMain/.../connect/ConnectHandoff.kt` | pure, clock-injected, unit-tested |
| Pairing maths (SAS code, commitment, MACs, key schedule) | `shared/src/commonMain/.../connect/ConnectPairing.kt` | okio SHA-256/HMAC, unit-tested |
| Queue → wire (local files left out, durations kept) | `shared/src/commonMain/.../connect/ConnectTracks.kt` | unit-tested |
| ECDH, AES-GCM, sockets, sessions, the node | `shared/src/jvmSharedMain/.../connect/` | Android and desktop are both JVM, so one copy of this runs on both |
| Discovery | `app/.../connect/AndroidConnectDiscovery.kt` (NsdManager), `desktopApp/.../DesktopConnectDiscovery.kt` (JmDNS) | thin |
| Player bridge | `app/.../connect/AndroidConnectPlayer.kt` (a `MediaController` on `PlaybackService`), `DesktopConnectPlayer` in `desktopApp/.../DesktopConnect.kt` (built by one hook in `DesktopApp.kt`) | thin |
| Picker UI | `PlayerHost.connectOutput` / `openConnectPicker()` give the output drawer (`AudioOutputSheet`, both UI modules) a "Laya Connect" row; the picker and the pairing prompt are platform code (`AndroidConnectUi.kt`, `DesktopConnectUi.kt`), and the desktop's audio-output dialog lists the devices too | small |

The platform side provides three things to `ConnectNode`: a `ConnectDiscovery`, a
`ConnectStore` (a key-value string store) and a `ConnectPlayer`. Everything else is shared.

## Discovery

Each device advertises itself with mDNS/DNS-SD:

- service type `_laya-connect._tcp.`
- instance name: the device name (for example `Pixel 9` or `Laya on DESKTOP-1234`)
- TXT records: `id` (random device id, a UUID kept in settings), `v` (protocol major), `p`
  (`android` or `desktop`)
- port: the TCP port the node listens on. The node tries 47820 first and takes any free port
  if that one is busy. The advertised port is the one actually in use.

The desktop uses **JmDNS** (`org.jmdns:jmdns`, Apache License 2.0, which can be combined with
Laya's GPL-3.0). It binds to the first LAN IPv4 interface that is up. Android uses the
platform's `NsdManager`, and resolves the services it finds one at a time, as older releases
require.

A device ignores its own advertisement (same `id`) and adverts whose `v` it does not speak.

## Transport

The transport is plain TCP with length-prefixed frames: a 4-byte big-endian length, then that
many bytes, at most 1 MiB. Before authentication a frame holds UTF-8 JSON. After
authentication it holds `AES-256-GCM(JSON)`, using a 12-byte nonce made of a 4-byte direction
tag and an 8-byte frame counter. Each direction has its own key. A frame that fails to decrypt
closes the connection.

I chose framed TCP over WebSocket or HTTP because Android has no server library in the app, and
adding Ktor-server or NanoHTTPD to both apps would be the biggest part of the feature. A socket
and a length prefix take about a hundred lines in `jvmSharedMain`, they run on both platforms,
and they are easy to test end to end over loopback.

Every JSON message is an object with a `"t"` type field (kotlinx.serialization's class
discriminator). Unknown fields are ignored, so a minor revision can add fields. `PROTOCOL_VERSION`
is a major number, and a peer with a different major is refused in the handshake with
`Bye(reason = "version")`.

### Listening only on the LAN

The server socket accepts a connection only if the remote address is loopback, link-local,
site-local (10/8, 172.16/12, 192.168/16), CGNAT (100.64/10) or an IPv6 unique-local address.
Anything else is closed before a byte is read. A home router does not forward the port anyway.
This check is a second guard and does not replace pairing.

## Handshake and pairing

```
C → S  Hello(v, id, name, platform, nonce)
S → C  Welcome(v, id, name, platform, nonce, known)      known = S holds a key for C
```

**Paired before** (both sides hold the 32-byte pair key `K` for each other):

```
C → S  Auth(mac = HMAC(K, "auth-c" | nC | nS | idC | idS))
S → C  AuthOk(mac = HMAC(K, "auth-s" | nC | nS | idC | idS))
```

The session keys are `HMAC(K, "c2s" | nC | nS)` and `HMAC(K, "s2c" | nC | nS)`, and the session
is encrypted from the next frame on. A wrong MAC closes the connection. If either side has
forgotten the other, the pair is treated as new and pairing runs again.

**First time**: ECDH P-256 with a commitment, then a 6-digit comparison code (the "numeric
comparison" scheme Bluetooth uses):

```
C → S  PairStart(pubC)
S → C  PairCommit(pubS, commit = SHA256("commit" | pubS | pubC | nS2))
C → S  PairNonce(nC2)
S → C  PairReveal(nS2)                     C checks the commitment
       both:  code = SAS(pubC, pubS, nC2, nS2)   6 digits
              K    = HMAC(ECDH(pubC, pubS), "pair-key" | transcript)
S shows: "<C> wants to connect. Code 123 456. [Accept] [Decline]"
C shows: "Check that <S> shows 123 456 and accept there."
S → C  PairAccepted(mac = HMAC(K, "accept" | transcript))   after the person taps Accept
C → S  PairDone(mac = HMAC(K, "done" | transcript))
```

Both sides then store `{id, name, platform, K}` and go on as an authenticated session.

Why it is built this way:

- **The code is shown on one device and confirmed on the other.** The device being connected
  to (S) asks a person to accept, and that acceptance is the only thing that lets a new device
  in. A peer that merely knows the protocol can compute the code itself, so asking someone to
  *type* the code on the connecting device would prove nothing. What matters is that a person
  at S agrees.
- **The commitment stops a man in the middle from choosing the code.** S is bound to `nS2`
  before it sees `nC2`, so an attacker relaying between the two devices cannot grind keys until
  both sides show the same code. Both screens show the code, so a mismatch is visible. An
  attacker's chance of getting matching codes by luck is one in a million per attempt.
- A pairing that nobody answers ends after 60 seconds, and S keeps at most one pairing prompt
  open at a time. A second request while one is open is refused with `Bye("busy")`.
- Keys are stored in the app's private settings: `SharedPreferences` on Android and Laya's
  settings file on the desktop. Forgetting a device in the picker deletes its key on this side.
  The other side then re-pairs on its next connection, and the person on S has to accept again.

## Session messages

| Message | Direction | Meaning |
|---|---|---|
| `State(playback?)` | both | What this device plays now. Sent on connect, on track or play-state changes (coalesced over 300 ms) and every 5 s while playing. |
| `Handoff(id, playback)` | sender → receiver | Take over this playback. |
| `HandoffRequest(id)` | puller → player | Send me what you are playing (the "This device" row in the picker). |
| `HandoffResult(id, ok, reason?)` | receiver → sender | It plays here now, or why not. |
| `Control(action, positionMs?)` | remote → player | `PLAY`, `PAUSE`, `NEXT`, `PREVIOUS`, `SEEK`. |
| `Ping` / `Pong` | both | Every 15 s. A connection with no frames for 45 s is closed. |

Paired devices reconnect by themselves when they see each other. The device with the smaller id
dials at once and the other waits 8 s before it dials too. If both dialled at the same moment,
the two connections would cross, one of them would be dropped (both sides keep the one opened by
the smaller id), and anything already sent on the dropped one would be lost.
| `Bye(reason)` | both | Orderly close. |

`ConnectPlayback` is the track, the queue around it (at most 200 entries, ending up to 150
after the current one), the queue index, whether it is playing and the position. Tracks are
Listen Together's `PartyTrack`, the same type the party server uses. It holds the YouTube
Music video id, title, artist, artwork, duration and the AutoPlay flag. Streams are never sent.
The receiver resolves each id through its own source chain, the same way a party member does,
and that includes any Tidal/Qobuz lossless match. Each device's matcher works from the video id
and duration, and the duration is in `PartyTrack` for exactly that reason. A device's own files
(local or downloaded) cannot be played elsewhere, so they are left out of the queue. If the
current track is one of them, the handoff is refused with `local_track`.

A receiver extrapolates the position: `positionMs + (now - receivedAt)` while playing. Clocks
are never compared, and a LAN delivers the frame within a few milliseconds.

## Handoff state machine (`ConnectHandoff`)

```
             push(peer)                        HandoffResult ok   → pause here, notify "Playing on X"
  Idle ───────────────────────► Pushing(id) ─┤ HandoffResult fail → notify reason
   │ ▲                                        └ 20 s / disconnect → notify timeout
   │ └─────────────────────────────────────────────────────────────┘
   │ pull(peer)                                Handoff(id) arrives → apply here → HandoffResult
   └──────────────────────────► Pulling(id) ─┤ HandoffResult fail  → notify reason
                                              └ 20 s / disconnect   → notify timeout
  Incoming Handoff (unsolicited)  → apply here → HandoffResult (refused "busy" if mid-handoff)
  Incoming HandoffRequest         → (nothing playing? refuse) else send Handoff, go Pushing
```

The sender keeps playing until the receiver reports that it is playing, then pauses. The gap is
the time the receiver takes to load a stream, usually under two seconds, and the two devices
overlap for no longer than one LAN round trip. Each handoff carries a random id, and results
for any other id are ignored.

## Settings and UI

- **Settings → Laya Connect** (both apps). Off by default. The description says that devices
  on the same Wi-Fi network can find this one, and that pairing needs approval on this device.
  On Windows it also says that the firewall asks for permission the first time Connect is
  turned on, and that Connect needs "Private networks" allowed.
- **Player → audio output → Laya Connect.** It lists "This device", then every Laya found
  nearby, each with what it plays now. Tapping a device hands playback to it, and pairs first
  if needed. Tapping "This device" pulls playback from whichever paired device is playing. A
  connected device with a track shows play/pause, previous, next and a seek bar, which act on
  that device. "Forget" next to a paired device deletes its key on this side.
- The desktop also lists the devices in its audio-output dialog (the output button in the player
  bar), and has the switch in Settings → Listen together.
- Strings: English and Korean. The desktop keeps the English at the call site and the Korean in
  `desktop-ko.xml`, as the fork does for its other desktop-only strings. Android has the English
  in `values/strings.xml`, translations in every language the app offers (Android's
  `LocaleStringsTest` requires them; those other than Korean are first drafts), and the Korean in
  a new `values-ko/strings.xml` that holds only these strings.
- Android 17 asks before an app reaches the local network (`ACCESS_LOCAL_NETWORK`). Laya asks for
  it when Connect is switched on, on releases that have it.

## Limits and known gaps

- Android keeps the node alive while the Laya process is alive. The system can freeze or kill a
  backgrounded app that is not playing, and then the phone stops being reachable until Laya is
  opened again. While Laya is playing, its foreground media service keeps the process alive.
- Both devices must be on the same subnet, with multicast allowed. Guest Wi-Fi and "AP
  isolation" block both discovery and connections.
- One device is driven at a time. A handoff never merges queues, and the receiver's queue is
  replaced. A Listen Together party takes precedence: a desktop or phone in a party refuses
  incoming handoffs with `in_party` and does not send its own.
- On Android the player bridge keeps a `MediaController` bound to the media service while Connect
  is on.
- There is no protocol compatibility with BitChord Connect.

## Testing

- `./gradlew :shared:jvmTest --tests 'com.music.laya.connect.*'` covers the protocol round trip,
  the SAS and the commitment, the handoff state machine, and two in-process `ConnectNode`s
  pairing, re-authenticating and handing off over loopback sockets.
- On hardware: turn Connect on on both devices (on Windows, allow the firewall prompt for private
  networks), open the player's output button, pick the other device, check that both show the same
  code, accept on the device that asks, then hand off in both directions and try the remote
  controls.

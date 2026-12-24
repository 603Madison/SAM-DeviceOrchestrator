# How it fits together

SuperAwesomeMagicalOrchestrator has three kinds of parts:

- **The server** (this repository's `server/`): who people are (Authentik, or passwords), which
  devices each has, the list of the family's apps, sign-in tickets, and a relay that passes
  sealed messages between a person's devices.
- **An agent on each device**: the Linux agent (`linux/`, a user service with a D-Bus name) and
  the Android app (`android/`). It holds the device's sign-in and key, keeps a line open to the
  server, mirrors notifications, and answers the apps on the device.
- **The apps and their servers**: each asks the agent on its device for a ticket and hands it to
  its own server, which checks it against the orchestrator's published keys.

What needs the server and what doesn't:

| | Where it happens |
|---|---|
| Signing an app in | The app asks the agent (local); the agent asks the server for a ticket; the app's server checks it. One round trip each. |
| Notifications, clipboard, links, ring, "carry on here" | Sealed on the sending device, relayed by the server, opened on the receiving device. The server never sees the words. |
| Watching and dismissing notifications, opening links, setting the clipboard | On the device, by the agent. |
| Which devices exist, which are connected, battery | The server (not sealed: names, kinds, battery level). |

## Signing in a device

Like the family's apps: the agent opens a browser at
`<server>/connect-app?challenge=<PKCE S256 challenge>&name=<device name>&redirect=<where>`.
Before opening it, the agent shows a **pairing code**, and the page shows the same one, so the
person can see the page is for the sign-in they started: six digits from the challenge
(`n = 0`; for each character, `n = (n * 64 + its index in A–Z a–z 0–9 - _) mod 1000000`; shown
as `123 456`; the challenge `E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM` gives `249 228`).
The person signs in (Authentik or a password) and agrees; the page sends the browser to
`<redirect>?code=<one-time code>`. `redirect` may only be `samorchestrator://signed-in` (Android)
or `http://127.0.0.1:<port>/…` / `http://localhost:<port>/…` (the Linux agent listens there for a
moment). The agent swaps the code for its token:

    POST /api/auth/app/token   {"code": "...", "verifier": "...", "deviceName": "..."}
    -> {"user": {...}, "token": "..."}

The break-glass admin can sign a device in but gets no tickets, and an account with a temporary
password an admin set must choose its own before a device can register.

Then it registers (and again whenever its name or key changes):

    POST /api/devices   Authorization: Bearer <token>
    {"name": "Maddie's laptop", "kind": "LINUX" | "ANDROID" | "OTHER", "model": "ThinkPad X1",
     "publicKey": "<base64>", "capabilities": ["notifications", "clipboard", "links", "ring", "activity", "media"]}

## The API (devices)

All with `Authorization: Bearer <token>`; JSON; errors are `{"error": "words for the person"}`.

| | |
|---|---|
| `GET /api/devices/me` | This device. 401: signed out. 403: signed in but not registered (register again). |
| `GET /api/devices` | The person's devices: `id, name, kind, model, publicKey, capabilities, online, lastSeenAt, battery {level, charging}, current`. |
| `PATCH /api/devices/{id}` `{"name"}` | Rename. |
| `DELETE /api/devices/{id}` | Remove: signs that device out. |
| `POST /api/devices/me/status` `{"battery": {"level": 81, "charging": true}}` | For a device without a line open. |
| `GET /api/apps` | The family's servers: `[{"id": "music", "name": "SuperAwesomeMagicalMusic", "url": "https://music.example.com"}]`. |
| `POST /api/tickets` `{"app": "music"}` | `{"app", "url", "ticket", "expiresAt"}`. 404 when the admin hasn't listed that app. |
| `POST /api/messages` | Send (below). |
| `POST /api/files?to=…`, `GET /api/files/limits`, `GET /api/files/{id}`, `DELETE /api/files/{id}` | Sending a file ("Files"). |
| `GET /api/messages`, `POST /api/messages/ack` `{"ids": []}` | What's waiting, for a device that can't keep a line open. |
| `GET /api/stream` (WebSocket) | The live line (below). |

### The live line

A WebSocket at `/api/stream` with the same `Authorization` header. JSON text frames, each with a
`type`:

- server → device `{"type":"message","message":{"id","from","fromName","sentAt","sealed":{…}}}`:
  something for this device. What was waiting comes first, on connecting. Answer
  `{"type":"ack","ids":["…"]}` once it's dealt with; until then the server keeps it and sends it
  again on the next connection (so handle a repeat: notifications by `key`, the rest by `id`).
- server → device `{"type":"devices","devices":[…]}`: the list changed.
- device → server `{"type":"status","battery":{"level":81,"charging":true}}`.
- either way `{"type":"ping"}`.

The server closes the line when the device is removed. Reconnect with a growing pause (1 s to
5 min). A line refused for not being signed in is closed with code 1008 straight after opening
(a WebSocket can't answer 401): ask `GET /api/devices/me`, and a 401 there means signed out:
forget the token and say so.

### Sending

    POST /api/messages
    {"to": {"<device id>": {"epk": "...", "nonce": "...", "ct": "..."}, ...},
     "ttlSeconds": 86400, "collapseKey": "clipboard"}
    -> {"delivered": ["<ids connected now>"], "queued": ["<ids it's waiting for>"], "unknown": []}

`unknown`: devices it was for that are gone; the rest got theirs (404 only when none are left). Look at
the list of devices again. One sealed copy for each receiving device. `collapseKey`: a newer one replaces an undelivered
older one from the same sender (use `"clipboard"`, `"ring"`, `"activity:<app>"`; notifications:
none).
`ttlSeconds`: notifications 86400, dismissals 86400, clipboard 600, links 604800, ring 300,
activity 900, media 60.

## Sealing

Each device has a P-256 key pair; its public key is the 65-byte uncompressed point
(`04 || X || Y`), base64 (standard alphabet, padded). To seal `plain` for a device:

1. Make a one-time P-256 key pair; `epk` is its public point, same encoding.
2. `shared` = ECDH(one-time private, device public): the 32-byte X coordinate.
3. `key` = HKDF-SHA256(ikm = `shared`, salt = `epk point (65 bytes) || device public point (65 bytes)`,
   info = `"samo/v1/seal"`), 32 bytes.
4. `ct` = AES-256-GCM(key, nonce = 12 random bytes, associated data = the device's id as UTF-8),
   ciphertext then the 16-byte tag. `nonce` and `ct` base64.

Test vector (every client's tests open it):

    device id    device-1
    private key  fPVfWTT+lmpkhYZJbYmgJjnb2Yk2z5N40jybPxGus/g=          (the 32-byte number)
    public key   BLjLkiLeA9LQO1HSvascpiMSjqDzL48RyznPjsAfHRkwvfHZWmiCDUIt1/tIu0HcMP5IJjCNMrVxG2v6lxnHJic=
    epk          BCb8iyUOM3J9h1vLpRI9Fb3lmP+DrST3xeOkuCKM5hRqMMj7XwcscLCPmJQH1FOH5SM9QZNPDYbkJI6ZTey43pQ=
    nonce        od4tYckzNodlv4sX
    ct           wy4elJA1eGU8oFGPEuH4GkjWfSz0kD/j2Eq6oP97idy//cg4UoNeWX//frfkREIWSOpTXNp+tYXjJqaMcXGOB+hiqw==
    plain        {"type":"clipboard","text":"hello from the aurora"}

Reject a public key that isn't a point on the curve. Sealing keeps content out of the server's
database and logs; it doesn't prove who sent it (the server says which device did).

## What's inside (payloads)

JSON, with a `type`. Skip types you don't know.

| type | fields | meaning |
|---|---|---|
| `notification` | `key, app, appId, title, text, at, icon?` (icon: PNG, base64, 64 px at most, 8 KB at most) | Show this notification here too. `key` is `<the sending device's id>:<its own stable id for the notification>`, so keys never collide between devices. Show it marked with the sending device's name. |
| `dismiss` | `key` | It was dismissed there: remove it here. Send this too when the person dismisses a mirrored one here, to every other device (the origin then removes the real one). |
| `clipboard` | `text` | Put it on the clipboard. |
| `link` | `url, title` | Open it (http/https open in the browser; other schemes only if an installed app of the family handles them). |
| `ring` | `on` | Make a noise until found, or stop. |
| `activity` | `app, title?, detail, url, at` | What the person is doing in an app there. Null title: stopped. Keep the latest for each device and app; forget after 15 minutes. |
| `media` | `action`: `play, pause, toggle, next, previous` | Control what's playing here. |
| `notificationAction` | `key, action?, reply?` | The person pressed the button `action` (an id from the notification's `actions`), or wrote `reply`, on a mirrored copy: do that to the real one. Sent only to the device the notification came from. |
| `file` | `id, key, name, size, mime` | A file is waiting on the server: fetch it, open it, keep it in Downloads (see "Files"). |
| `call` | `id, state, name, number, at` (`state`: `ringing, active, ended`) | A phone call on the sending phone. Show it while it rings, with Answer, Decline and Silence; take it away when it's `active` or `ended`. |
| `callAction` | `id, action`: `answer, decline, silence` | Do that to the call `id` on this phone. |
| `text` | `to, body` | Send this text message (SMS) from this phone's number. |
| `lock` | | Lock this device's screen. |
| `app` | `app, kind, data, at` | A message from one of the family's apps to the same app here (see "Apps talking to themselves"). `data` is the app's own (a string, 40 KB at most). |

A `notification` can also have `actions`: up to three `{"id", "title"}`, `canReply` (true: it
takes a written reply, as a chat's does), and `quiet` (true: the app asked that updates to it make no
sound, as a progress bar does; without it an update is news, as a chat's next message is). Offer them
where the receiving device can.

A device says what it can do with what it's sent in its `capabilities`, and is sent nothing else:
`notifications` (and `dismiss`), `clipboard`, `links`, `ring`, `activity`, `media`, `actions`
(`notificationAction`), `files`, `calls` (it shows other devices' calls), `callControl`
(`callAction`), `texts` (it can send SMS), `lock`, `apps`.

`callAction`, `text`, `lock` and `notificationAction` do something on the person's behalf, so each
is a choice on the device it happens on. `texts` is off until the person turns it on (texts can cost
money); the rest say so in Settings and can be turned off.

Never mirror a notification that was itself mirrored (no loops), nor the agent's own; nor one another
mirroring app shows (KDE Connect, GSConnect: `kdeconnect`, `gsconnect`, `org.kde.kdeconnect_tp`), which
would send it round for ever.

Some things are never mirrored whatever the settings: password managers' and authenticators'
notifications (each client has the list). One-time codes are mirrored only if the person turned that
on (`codes`, off at first). A notification has one when its title or text has both a word for it
(any case, whole words: `code`, `codes`, `otp`, `passcode`, `pin`, `2fa`, `verification`, `verify`,
`one-time`, `one time`, `security code`, `login code`, `sign-in code`) and, standing alone, 4 to 8 digits, which may
be split once in the middle by a space or a dash (`123 456`) or follow a letter and a dash (`G-123456`). Both clients test the
same examples: yes: "Your code is 482913", "G-482913 is your Google verification code", "123 456 is your
one-time passcode", "Use 4821 to verify your account"; no: "Meet at 1730", "Your order 48291377 has
shipped", "Error code: disk full", "The door code changed", "Call me on 555 0100 1234".

Things sent to several devices, and a thing and its dismissal, go out one after another in the order they
happened (one outgoing queue): a dismissal that overtakes its notification leaves it standing.

Time to live (seconds): `notificationAction` 600, `file` as long as the file (its `expiresAt`), `call`
60 (collapse key `call:<id>`), `callAction` 30, `text` 600, `lock` 300, `app` 604800 or what the app
asks.

A device tells the person when a device they haven't seen before joins (the list of devices has one
it didn't have last time it looked): "New device signed in: <name>". If it wasn't them, that's how
they find out.

## Files

A file goes through the server sealed, in two parts: the bytes, encrypted with a key made for that
file, and a `file` message (sealed for each device, like everything else) with the key in it.

1. Make a random 32-byte file key. Cut the file into 256 KiB (262144-byte) pieces; the last may be
   shorter, and is only empty when the file is.
2. Encrypt each piece with AES-256-GCM: nonce = the piece's number (from 0) as 11 bytes, big-endian,
   then one byte, 1 for the last piece and 0 for the rest; no associated data. Write each piece's
   ciphertext and its 16-byte tag one after the other. (So pieces can't be reordered, dropped or cut
   off without it showing.) The size sent is `size + 16 * pieces`.
3. `POST /api/files?to=<device id>,<device id>` with those bytes as the body
   (`application/octet-stream`, and a `Content-Length`): `{"id", "size", "expiresAt"}`. 413: more than this
   server takes (`GET /api/files/limits`: `{"maxBytes", "keepSeconds"}`, `maxBytes` of the encrypted bytes).
4. Send each of those devices `{"type":"file","id","key":"<base64>","name","size","mime"}`.
5. The receiver: `GET /api/files/{id}`, decrypts as it goes into a temporary file, checks it ended
   with a last piece and is `size` long, and only then gives it its name in Downloads (never
   overwriting, and only the last part of `name`, without anything a path could be made of). Then
   `DELETE /api/files/{id}`: once every receiver has it, the server forgets it. (The sender can
   delete it for everyone.)

The server knows a file's size, who sent it to which of their devices, and nothing else: not its name
or kind.

Test vector: key = bytes 0 to 31, plain = 262145 bytes of `0x61` ("a"): two pieces, 262177
bytes encrypted, whose SHA-256 is `39a44f11220ed89eba7fa6b72e53636befb87c4f0f8c4bde3e56b8739971976a`.

## Apps talking to themselves

An app of the family can send its own messages to the same app on the person's other devices, with
nothing in between able to read them: a phone app telling the desktop about a call, a messages app
keeping its conversations in step. It says `app` (its id), `kind` (its own word) and `data` (a string).
The agent passes on what's for an app only to that app: on Android, the app the person approved for
that id; on Linux, whoever listens on the session bus.

## Sign-in tickets

`POST /api/tickets {"app": "music"}` gives a JWT: header `{"alg":"ES256","kid":…,"typ":"samo-ticket+jwt"}`,
claims `iss` (the orchestrator's public address), `aud` (the app server's address as the admin
listed it), `app`, `sub` (the orchestrator's user id), `preferred_username`, `name`, `email?`,
`oidc_iss?`, `oidc_sub?` (who they are at the identity provider), `groups`, `device_id`,
`device_name`, `jti`, `iat`, `nbf`, `exp` (two minutes). Keys: `GET /api/orchestrator/keys` (a
JWK set). `preferred_username` is the name the identity provider gives, exactly, for someone who signs in
with one (never as the orchestrator changed it to fit). 403: the identity provider hasn't been asked about this person for 30
days (someone it has removed mustn't keep getting tickets), so they sign in on the web page again;
409: the orchestrator has no public address yet. The error says so in words. `GET /api/orchestrator` says `{name, version, issuer, jwksUri, apps, matrix?}`.

### Matrix

When the admin has set up a Matrix homeserver beside the orchestrator (Admin › Matrix; `matrix` in
the discovery above is `{"url", "serverName"}`), `POST /api/tickets {"app": "matrix"}` gives a sign-in
for it: `url` is the homeserver's address, `ticket` a JWT for its `org.matrix.login.jwt` login, and
`userId` who it is there (`@maddie:example.com`). The app signs in to the homeserver itself, and keeps
what that answers:

    POST <url>/_matrix/client/v3/login
    {"type": "org.matrix.login.jwt", "token": "<ticket>", "initial_device_display_name": "Maddie's laptop"}
    -> {"user_id", "access_token", "device_id"}

That ticket's claims are only `iss`, `aud` (`matrix:<server name>`), `sub` (the person's name on the
homeserver, without the `@` and server), `iat`, `nbf`, `exp` (one minute) and `jti`: it's no use at any
other server, nor another app's ticket at this one. A person's Matrix name is made from their username
the first time and is theirs for good: it's never given to anyone else, even once their account is
gone.

### What each of the family's servers does

- A setting, the orchestrator's address (Admin page; `<PREFIX>_ORCHESTRATOR_URL`). Blank: none of
  this exists (`404`).
- `GET /api/auth/config` gains `"orchestrator": true` when it's set.
- `POST /api/auth/orchestrator {"ticket": "...", "deviceName": "..."}` → what an app sign-in
  returns (the user and an app token). The ticket is checked with `OrchestratorTickets`
  (`server/src/main/kotlin/com/orchestrator/server/kit/`, copied in): signature, issuer, audience
  (this server's public address, or the address the request came to), app, dates, used once.
- Whose account:
  1. The ticket has `oidc_sub`, and this server uses the same identity provider (same scheme,
     host and port as its own OIDC issuer; `OrchestratorTickets.sameProvider`): the account with
     that subject under this server's issuer. None yet: the same rules as the server's own
     single sign-on (its allowed group, its admin group, claiming an account an admin made
     ahead, making one if that's on), with the ticket's `groups`, name and email.
  2. Otherwise, the account with the ticket's username, if it's an ordinary one: not the
     break-glass admin, not disabled, and not one tied to an identity provider. The first time, the
     account remembers the ticket's `sub`; from then on only that `sub` opens it this way (a username
     can pass to someone else on the orchestrator, and mustn't take the account with it).
  3. Otherwise refused (401, "There's no account for you on this server yet").
  Never the break-glass admin. A disabled account stays refused. An admin-set temporary password
  still has to be changed as usual.
- Refusals are logged with the reason and counted against the address like wrong passwords.

## On the device: how apps reach the agent

### Linux (D-Bus, session bus)

Name `app.superawesomemagical.Orchestrator`, path `/app/superawesomemagical/Orchestrator`,
interface `app.superawesomemagical.Orchestrator1`. The service is D-Bus activated.

| Method | |
|---|---|
| `Status() → s` | JSON `{"signedIn", "server", "username", "displayName", "connected", "device": {"id","name"}}`. |
| `SignInTo(s app) → (s url, s ticket)` | A ticket for that app. Errors: `app.superawesomemagical.Orchestrator.Error.NotSignedIn`, `.UnknownApp`, `.Failed`. |
| `Apps() → s` | JSON, as `GET /api/apps`. |
| `Devices() → s` | JSON, as `GET /api/devices`. |
| `Send(s device, s payload)` | Seals the payload JSON for a device id (`""`: every other device). |
| `PublishActivity(s app, s title, s detail, s url)` | Empty title: stopped. |
| `Activities() → s` | JSON `[{"device","deviceName","app","title","detail","url","at"}]`: what's happening on the other devices. |
| `SignIn(s server)`, `CancelSignIn()`, `SignOut()` | |
| `Settings() → s`, `SetSetting(s key, s value)` | JSON `{"notificationsOut","notificationsIn","clipboard","links","files","calls","lock","newDevices","clipboardOut","neverMirror":[]}`; values `"true"`/`"false"`, `neverMirror` a JSON list or comma-separated app names. |
| `SendFile(s device, s path)` | Sends a file; answers once it's on its way. |
| `RenameDevice(s device, s name)`, `RemoveDevice(s device)` | |
| `Open(s url)` | Opens an address by the agent's own rule (http(s), or one of the family's schemes with an app for it). |
| `SendApp(s app, s device, s kind, s data)` | A message for the same app on a device (`""`: every other). |
| `TakeApp(s app) → s` | JSON `[{"id","device","deviceName","kind","data","at"}]`: what's waiting for that app here; they're forgotten once taken. |
| `Reload()` | Reads its files again (the command uses it after signing in by itself). |

`SignIn` answers at once, once the browser is on its way; `Status` then also has `signingIn`,
`signInUrl`, `pairingCode`, and afterwards `error` if it didn't work. Watch `Changed`.

Signals: `Changed()` (status, settings or devices), `ActivitiesChanged()`, `AppMessage(s app)` (something
is waiting for that app: `TakeApp`). `Status` has `ringing` (the ids of devices this one is ringing) and
`calls` (`[{"id","device","deviceName","name","number","at"}]`, ringing on a phone now).

The same from a shell: `sam-orchestrator status|devices|apps|sign-in <server>|sign-out|ticket <app>|send-link <device> <url>|send-clipboard [device]|ring <device>` (`--json` where it prints), and `activities`, `settings [key value]`, `ring --stop <device>`,
`sign-in --token-stdin <server>` (a machine with no browser), `send-file <device> <file>…`,
`rename <device> <name>`, `remove <device>`, `lock <device>`, `text <device> <number> <words>`,
`call answer|decline|silence`, `matrix` (a Matrix sign-in), `open <url>`. A device is named by its name, the
start of it, or its id.

Anything running as the person can call these, as it could read their browser's cookies: on a
desktop the session is the boundary (on Android each app is asked about).

### Android (a content provider)

Authority `app.superawesomemagical.orchestrator.link`; `ContentResolver.call(uri, method, arg, extras)`.
`kits/android/OrchestratorLink.kt` wraps it.

| method | arg, extras | answer (Bundle) |
|---|---|---|
| `status` | | `signedIn` (boolean), `server`, `username`, `displayName` |
| `signIn` | arg: the app id | `ok` + `url` + `ticket`; or `needsApproval` (true); or `error` |
| `publishActivity` | arg: the app id; extras `title?`, `detail`, `url` | `ok` |
| `sendMessage` | arg: the app id; extras `kind`, `data`, `device?` (an id; none: every other), `ttl?` (seconds) | `ok`; or `error` |
| `takeMessages` | arg: the app id | `messages`: an array of Bundles `id, device, deviceName, kind, data, at`; forgotten once taken |

`signIn`'s answer also has `userId` for `matrix`. When something is waiting for an app, the agent sends
the package approved for that id an explicit broadcast, `app.superawesomemagical.orchestrator.MESSAGE`
(extra `app`). The broadcast itself carries nothing and proves nothing (any app could send one): the app
answers it by calling `takeMessages`, which only the real orchestrator answers.

The first time an app asks, the person is asked once whether that app may sign in as them: the
app starts `app.superawesomemagical.orchestrator.APPROVE` (extra `app`) for a result and asks
again on `RESULT_OK`. The agent remembers the app's package and signing certificate; a different
certificate under the same package is a different app and is asked about again.

An app only listens to an answer from the package `app.superawesomemagical.orchestrator`, and
(once its releases' signing certificate is pinned in the kit) only one signed with it. Until
then nothing tells the real app from another that took its name on a phone without it, so the
kit marks a ticket `confirm`: the app shows the server's address and waits for a tap the first
time, and remembers the answer for that orchestrator app (by certificate) and server. A ticket
from anything else is never used silently: a family app syncs to whatever server it signs in to.

## What an app does

1. Not signed in, at start: ask the agent for a ticket (quietly; no agent or nobody signed in:
   show the usual sign-in). With a ticket: `POST <url>/api/auth/orchestrator`, keep the token and
   the server address as if the person had signed in by hand. Any failure: the usual sign-in,
   with no error shown.
   On Android, a ticket marked `confirm` isn't used at start: the sign-in screen offers
   "Continue as <name>" with the server's address under it, and tapping it is the confirmation.
2. The sign-in screen offers "Continue as <name>" when the agent has someone signed in.
3. Signing out of the app stays signed out (don't sign straight back in: remember the person
   chose to, until they sign in again).
4. Where it makes sense, say what the person is doing (`PublishActivity`), and open what other
   devices send (the app's own links).

# Matrix beside the orchestrator

[Matrix](https://matrix.org) is an open network for messages and calls. With a Matrix server (a
homeserver) beside the orchestrator, everyone who signs in to the orchestrator has a Matrix account
too, made the first time an app asks for it: no other password, nothing to register. It's what a messages
or phone app of the family keeps its conversations in.

The homeserver is [Tuwunel](https://github.com/matrix-construct/tuwunel): one small program with its
own database. It runs beside the orchestrator rather than inside it, so it can be updated by itself.

## Setting it up

You need an address for it (`matrix.example.com`, through your reverse proxy like the rest) and a
**server name**: what comes after the colon in people's Matrix names, `@maddie:example.com`. The name can
never change once anyone has signed in. If it's your bare domain and you turn on federation, that domain has to say where the
server is (step 4); using `matrix.example.com` for both needs nothing more.

1. Set these on the orchestrator (or fill in Admin › Matrix):

   ```
   SAMO_MATRIX_URL=https://matrix.example.com
   SAMO_MATRIX_SERVER_NAME=example.com
   ```

2. Start both. The orchestrator writes the homeserver's settings to the volume they share, and the
   homeserver reads them.

   - Compose: `podman compose --profile matrix up -d`
   - Quadlet: copy `deploy/superawesomemagicalorchestrator-matrix.container` too, and take the `#` off the
     three Matrix lines in the orchestrator's own file.

3. Point your proxy's `matrix.example.com` at `127.0.0.1:8098` (WebSockets aren't needed; large uploads and
   long waits are: allow 100 MB and 90 seconds).
4. Only for a bare-domain server name: have `https://example.com/.well-known/matrix/client` answer
   `{"m.homeserver": {"base_url": "https://matrix.example.com"}}` and `/.well-known/matrix/server`
   `{"m.server": "matrix.example.com:443"}`.

Check it from a signed-in computer: `sam-orchestrator matrix` prints who you are there and a sign-in
that works for a minute.

After changing Matrix settings, restart the homeserver so it reads them:
`podman restart superawesomemagicalorchestrator-matrix`.

Running your own homeserver somewhere else? Admin › Matrix shows the settings to add to it. Any
homeserver that takes `org.matrix.login.jwt` with an ES256 key works; Synapse calls the same things
`jwt_config`.

## What to know

- **Federation is off at first**: people here can write to each other, and nobody else. Turn it on in
  Admin › Matrix (or `SAMO_MATRIX_FEDERATION=true`) to talk to the rest of Matrix.
- **Signing in with other Matrix apps** (Element and the like): they can't use the orchestrator's sign-in.
  Give the homeserver your Authentik as well, in a second settings file, and they sign in through that, to the same
  account:

  ```toml
  [[global.identity_provider]]
  brand = "Authentik"
  client_id = "matrix"
  client_secret = "…"
  issuer_url = "https://auth.example.com/application/o/matrix/"
  trusted = true
  ```

  `trusted` lets a name from Authentik open the account of that name, so only use it with an Authentik where people can't
  change their own username.
- **Whoever runs the orchestrator can sign in to the homeserver as anyone**, as with the family's other
  apps. Messages in encrypted rooms stay unreadable to them, as they are to the homeserver.
- **A Matrix name is one person's for good.** Removing someone from the orchestrator stops new sign-ins; it
  doesn't delete their Matrix account or sign their apps out there.
- **Voice and video calls** need a relay for people behind strict networks (TURN, or LiveKit for groups).
  That isn't part of this yet; Tuwunel's own guide says how to add one.
- **Back up** the homeserver's volume with it stopped.

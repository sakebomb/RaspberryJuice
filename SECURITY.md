# Security Policy

## ⚠️ RaspberryJuice is an unauthenticated network service

RaspberryJuice opens a plain, **unauthenticated and unencrypted** TCP socket (default
`localhost:4711`). Anyone who can reach that port can place and destroy blocks, spawn and
drive entities, control the world (time/weather), and affect players. This is by design — it's
a teaching/scripting bridge — but it means:

- **Keep it on `localhost` unless you know what you're doing.** The default `hostname:
  localhost` binds to loopback only. Only set `hostname: 0.0.0.0` on a trusted, firewalled
  network, and understand that *every* client on that network gets full control.
- On a shared/survival server, treat a socket connection as equivalent to operator access to
  the game world. Several controls narrow that surface, but it's still powerful:
  - **Cuboid DoS caps** — `max-blocks` bounds a single `getBlocks`/`setBlocks`/`clone`, and
    `max-blocks-per-tick` bounds the cumulative volume all cuboid ops may touch in one tick (a
    flood of near-cap requests the single-request cap alone can't stop).
  - **Per-tick distinct-chunk budget** — `max-chunks-per-tick` (default 256) bounds how many
    distinct chunk columns one session may touch in a single tick, so a client can't issue
    thousands of `getBlock`/`setBlock`/`getHeight`/teleport calls at never-generated coordinates
    and stall the main thread (plus grow region files) in one tick. Already-touched chunks in
    the same tick are free; a cuboid spanning more columns than the cap is rejected whole.
    Request-response commands return `Fail`; fire-and-forget stay silent. This rates generation
    per session per tick — it is not a world-size cap. Later ticks can still generate more;
    reconnects start a fresh tick budget. Closed sessions do not unload generated chunks.
    Combined with `max-sessions` and `max-connections-per-minute` this bounds the *rate*, not
    the eventual world size. 0 disables the cap.
  - **Bounded socket I/O** — a per-connection line-length cap and bounded in/out queues stop one
    client from exhausting server memory with a giant line, an input flood, or unread responses.
  - **Connection admission control** — `max-sessions` caps concurrent sessions and
    `max-connections-per-minute` rate-limits new connections per IP, so a connection flood can't
    exhaust threads/fds. This also backs the auth/`setPlayer` lockouts: without it an attacker
    could reconnect after each 3-strike close to keep brute-forcing a token with no cooldown.
  - **Per-session entity spawn cap** — `max-entities-per-session` (default 1000) bounds how many
    entities one connection may create with `world.spawnEntity` over its lifetime, so a single
    open session can't flood the world in one tick. `removeEntity` does not reset the quota.
    Reconnecting starts a new quota; closed sessions do not despawn their mobs, so a reconnect
    loop can still accumulate live entities, rate-limited by `max-connections-per-minute`.
    0 disables the cap.
  - **Per-session entity ownership** — only the connection that spawned an entity may mutate it
    (move, teleport, set health/name/AI) **or remove it**; one client can't touch another's mobs,
    and `world.removeEntities(-1)` deletes only your own. Id-targeted `entity.*` mutators also
    refuse to act on players. Reads stay open unless `plots` is configured (below).
  - **Per-student plots** — `plots` (empty by default) is an opt-in classroom wall, separate
    from `max-chunks-per-tick`. A non-empty map fail-closes the socket to the axis-aligned
    plot of the player bound with `setPlayer`, in the same coordinate space as `location`.
    Every student needs a `player-tokens` entry: with `plots` on, `setPlayer` always asks for
    the token, because a plot belongs to whoever binds its name. The plugin warns at startup
    about plotted names that have no token. An unbound session, or a name with no entry, cannot read or write coordinates and does
    not latch the host player. That includes the reactive streams (`events.player.moves` /
  `block.breaks` / `block.places` / `player.deaths`): with `plots` on, an unbound socket
  receives none of them even when it is the only player online. Cross-plot reads (`getBlocks`, `spawnEntity`) return `Fail`;
    fire-and-forget writes stay silent. `world.getEntities` drops rows outside the plot and
    still sends one line of absolute coordinates. `world.setTime` / `world.setWeather` are
    rejected while the sandbox is on (`sandbox-lock-world-rules`, default true). A present
    `plots` value that is not a map turns the sandbox on with nobody plotted. Students must
    not be op, and `enable-op-commands` should be false — the plugin warns if it is still
    true. By hand, a student cannot break, place, or empty or fill a bucket inside another
    student's plot, use what is there (chests, doors, levers, buttons, pressure plates, signs),
    use a non-food item on its blocks (flint and steel, spawn eggs, item frames), or place, use
    or hit an entity in it (armor stands, item frames, paintings, boats, minecarts, mobs). Gaps, the classroom shell, and a shared overlap stay
    allowed for the students who own that overlap. What acts from outside the plot is not stopped:
    pistons, hoppers and redstone at the edge, explosions, spreading fire, fluid flow after a
    legal bucket, arrows that hit blocks, wind charges, thrown eggs, potion effects, fishing rods, items or mobs on
    a pressure plate, and spawn eggs used on open water. Over the socket, an `entity.get*` read or
    `entity.removeEntities` answers `Fail` when the id you name is outside the caller's plot, unless
    it is the caller's own player. Keep eight blocks between plot edges for water,
    and at least two for pistons. Overlapping plots are shared, and `/rj reset` of either
    plot wipes the shared cells.
  - **Classroom volume and command caps** — `sandbox-max-blocks`, `sandbox-max-blocks-per-tick`,
    and `sandbox-max-commands-per-tick` (all default 0) apply only while `plots` is on. Each is a
    tighter cap on top of `max-blocks`, `max-blocks-per-tick`, and the built-in 9000 commands per
    tick. 0 means no extra cap; a negative value is treated as 0. A reject that only the sandbox
    cap causes is logged once per session and does not repeat the per-request `max-blocks`
    warning. `getBlocks` still returns `Fail`; `setBlocks` and `clone` stay silent. The command
    cap is read when the socket connects, and the deferral line prints that number (`Over 500
    commands` when the cap is 500). With the sandbox off, these keys do nothing.
  - **Socket freeze** — `/rj freeze <player>` (`raspberryjuice.classroom.teacher`, default op;
    console is allowed) stops that online player's socket. Reads, event polls, and
    `agent.turnLeft` / `agent.turnRight` still run. Every other command keeps the reply it
    already uses and does not mutate: `spawnEntity` returns `Fail`, `removeEntity` returns
    `0` and leaves the entity, and `setHealth` and `agent.despawn` stay silent. `events.clear`
    does not drain the queue. The player can still walk and break or place blocks by hand.
    A new connection that `setPlayer`s the same player is still frozen. Where `setPlayer` needs
    a token (`player-tokens` or `plots` set), every **unbound** connection is frozen too while
    anyone is, since it may be that student reconnecting; binding with another player's token
    lifts it. With neither set, a freeze stops only connections bound to that player, so a
    script can escape by skipping `setPlayer` or naming a classmate, and `/rj freeze` says so. Restart clears the freeze, and `/rj unfreeze` also works for a
    frozen student who has logged off. Any other unknown or offline name is a one-line denial
    and changes nothing.
  - **Plot reset** — `/rj reset <player>` (same permission; console is allowed) sets that
    configured plot to air, including any overlap, and removes non-player entities in that
    cuboid. The student does not have to be online. The bound session's agent is discarded
    and `max-entities-per-session` is not refunded. A plot over 100000 blocks, or over a
    tighter positive `max-blocks` or `sandbox-max-blocks`, is refused and changes nothing.
    There is no undo. Back up the world before the first reset.
  - **Socket teacher commands** — `classroom.freeze(name,token)`, `classroom.unfreeze(name,token)`,
    and `classroom.reset(name,token)` do the same work as the matching `/rj` command and answer
    `1` only when it ran. They are off by default: with `classroom-teacher-token` empty, each
    answers `Fail` and nothing is counted. With a token set, the compare is constant-time, a
    wrong or missing token answers `Fail`, and the third one closes the connection. That count is
    separate from `setPlayer`'s, so guessing one secret does not spend the other's attempts. The
    token is the only authorization: the caller's own plot and freeze state do not matter. An
    offline name (unless it is a frozen student being unfrozen), a missing plot, or an
    over-ceiling reset answers `Fail` without a strike. The
    token travels the unencrypted socket, so prefer `/rj` and tunnel the port. Each command that
    succeeds logs one info line with the command, target, caller, and remote address, the
    socket's equivalent of the server's own `/rj` command log. Refusals log nothing per attempt.
    A token containing a comma can never match, and the plugin warns about it at startup. A
    well-formed command never logs the token, but a malformed line (for example a missing `)`)
    is logged in full, token included — the same residual as `auth-token`.
  - **`enable-op-commands`** — set `false` to disable the power commands `player.setGameMode` /
    `player.give`, so a socket client can't self-grant creative mode or items on a shared/survival
    server.
- **Reactive event streams are scoped per connection and fail closed.** The reactive streams
  (`events.player.moves` / `block.breaks` / `block.places` / `player.deaths`) report only the
  session's own player by default (`allow-global-events: false`) so a client isn't handed a
  live feed of everyone's activity. A connection declares which player it is with
  `setPlayer(<name>)` (Python: `mc.set_player("Alice")`), and events are matched to that player
  by UUID. An **unbound** connection on a multi-player server receives **no** player's events
  at all (fail closed) — it can no longer fall back to observing an arbitrary player. The lone
  single-player / single-user case still works without binding when `plots` is empty (there's
  no other player to leak). When `plots` is on, that fallback is off too: an unbound socket
  sees no player's events until it `setPlayer`s. The classic polls (`events.block.hits` /
  `events.chat.posts` / `events.projectile.hits`) report every player to every connection, as
  `mcpi` scripts expect, **except** with `plots` on: then they follow the same rule, and a
  connection gets only its own player's hits, chat and shots (unless `allow-global-events` is
  true, which sends every stream to every connection).
- **`setPlayer` binding can be authorized per player (`player-tokens`).** `auth-token` gates
  *who may connect*, not *which player a connection may bind to or observe*. By default
  `setPlayer(<name>)` accepts any online player's name with no ownership check, so on a server
  with mutually-distrusting clients any authenticated client could `setPlayer("<someone-else>")`
  and watch that player's event feed. To close this, set a `player-tokens` map in `config.yml`
  (`name: secret`). Once it is non-empty, or `plots` is on, binding is **fail closed**:
  `setPlayer(<name>,<token>)` succeeds only for a **listed** player whose token matches
  (constant-time compare); an unlisted player, a wrong token, or a missing token all get `Fail`
  and leave the binding as it was. The third failure closes the connection, even if a correct
  token was used in between. The count is per connection, so a client that keeps reconnecting
  still gets three guesses each time, about 180 a minute per address at the default
  `max-connections-per-minute: 60`. Use long random tokens. Tokens are looked up by the name
  passed to `setPlayer`, the same name that keys `plots`. Hand each user only their own player's token and a
  connection can bind to — and observe — only the player it is authorized for. Leave `player-tokens` empty (the default) for
  single-user / trusted deployments, where `setPlayer(<name>)` keeps working with no token. The
  tokens travel the same unencrypted socket as everything else, so tunnel the port (see below).

## Hardening a networked deployment

If you need clients to connect from other machines, do **both** of these — they solve
different problems:

### 1. Require an auth token (who may connect)
Set a shared secret in `config.yml`:

```yaml
auth-token: 'some-long-random-string'
```

Clients must then authenticate before any other command by sending `auth(<token>)` — the
Python client does this for you: `Minecraft.connect(host, port, token="…")`. Until
authenticated, every command is refused, and the connection is dropped after a few bad
attempts. This stops *unauthorized connections*.

> **Note on upgrades:** Bukkit only writes new config keys to a fresh `config.yml`. If you
> upgraded from an older version, `auth-token` won't be in your file yet — add the line
> manually (any missing key falls back to its default), or delete `config.yml` to regenerate.

### 2. Encrypt the transport (who may read/tamper)
The socket itself is **plaintext**, so the auth token — and everything else — is visible to
anyone who can sniff the network. RaspberryJuice deliberately does *not* build in TLS
(certificate management is a poor fit for a teaching tool). Instead, tunnel the port with a
proven tool:

- **Tailscale / WireGuard (recommended):** put the server and clients on the same tailnet and
  keep `hostname: localhost` (or bind to the tailnet address). You get WireGuard encryption
  **and** device identity for free, with no certificates to manage.
- **SSH port-forward:** `ssh -L 4711:localhost:4711 user@server` — the client connects to its
  own `localhost:4711`, encrypted end to end.
- **stunnel** or a TLS-terminating reverse proxy in front of the port.

For a classroom LAN, the auth token alone is usually enough. For anything crossing an
untrusted network, add a tunnel.

## Supported versions

Security fixes land on `master` and ship in the next release. The `2.x` line (Paper 26.2
and 26.3 / Java 25) is the supported line; older lines are not maintained.

## Reporting a vulnerability

Please **do not** open a public issue for a security vulnerability. Instead, use GitHub's
private vulnerability reporting:

1. Go to the repository's **Security** tab → **Report a vulnerability**.
2. Describe the issue, affected version, and a reproduction if possible.

We'll acknowledge the report, investigate, and coordinate a fix and disclosure. Thanks for
helping keep the project and its users safe.

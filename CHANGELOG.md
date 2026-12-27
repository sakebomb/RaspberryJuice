# Changelog

All notable changes to this project are documented here. This project roughly follows
[Semantic Versioning](https://semver.org/).

## [Unreleased]

### Fixed
- **With `plots` on, students can no longer use or hit things in a classmate's plot by hand.** That
  covers chests, doors, levers, buttons, pressure plates, signs, item frames, paintings, armor
  stands, boats, minecarts and mobs. Teachers and gaps between plots are unchanged.
  [SECURITY.md](SECURITY.md) lists what can still reach in from outside. (#123)
- **With `plots` on, `entity.getName`, `getHealth`, `getDirection`, `getRotation` and `getPitch` answer
  `Fail` for an entity outside your plot,** as `getTile` and `getPos` already did. All seven still
  work on your own player anywhere. `entity.getEntities` and `entity.removeEntities` around such an
  entity also answer `Fail`. (#123)
- **Plot protection by hand now works even when the plugin cannot open its port.** It used to stay off
  for the whole run, although the log said the sandbox was on. (#132)
- **`entity.getName` answers `Fail` for an unknown id.** It sent nothing, so the script waited until it
  timed out. (#131)

## [3.0.0] — 2026-12-27

The first release published to Hangar and PyPI.

A major version because classrooms that use `plots` must change their config before upgrading: see
the first entry under Changed. Other servers can upgrade without changes unless they use
`player-tokens` together with a plugin that renames players in the player list. The
`raspberryjuice-mcpi` client cannot send player tokens, so use the `raspberryjuice` client with plots.

### Added
- **Lesson scripts.** Four more runnable lessons in `client/examples/`: a pyramid (nested loops), a house (a function), a door toggled by hitting a gold block, and a reaction game that times a chat reply. (#17)
- **Lesson plans.** Teacher notes for the eight scripts in `client/examples/`, in teaching order, in [`docs/lessons.md`](docs/lessons.md). (#17)

### Changed
- **Breaking for classrooms: `plots` now needs `player-tokens`.** A plot belongs to whoever binds
  its name, and without a token any student could bind a classmate's. With `plots` on, `setPlayer`
  answers `Fail` unless the player has a `player-tokens` entry and the script sends it
  (`mc.set_player("Alice", token="…")`). Before upgrading, add one entry per student. The server
  log names plotted students who have none.
- **With `plots` on, block hits, chat and projectile hits reach only their own player's
  connection.** Every connection used to get everyone's. A script that watches the whole class, such
  as a chat display, now needs `allow-global-events: true`, which sends every event to every
  connection. Servers without plots are unchanged.
- **`player-tokens` is keyed by the name `setPlayer` takes,** like `plots`. It used to be the account
  name. The two differ only when another plugin changes the names in the player list.
- **Paper 26.3 is supported.** The plugin builds against 26.3, and CI smoke-tests it on live 26.2
  and 26.3 servers. The released 2.1.1 jar also passes the in-game classroom test on 26.3.

### Fixed
- **A block range at the integer limit no longer hangs the server.** One `setBlocks` or
  `getBlocks` call ending at 2147483647 looped forever, whatever the block caps were set to.
- **Closing a connection no longer freezes the server.** A client that stopped reading its replies
  held the main thread for 4 seconds when its session closed.
- **A token lockout takes effect at once.** Commands already queued behind the third wrong token
  are dropped instead of run.
- **The third wrong player token always closes the connection.** Binding with your own token used to
  reset the count, so one connection could guess forever.
- **With `player-tokens` or `plots` set, a frozen student can no longer escape by reconnecting
  without `setPlayer`.** While anyone is frozen, unbound connections are frozen too. `/rj unfreeze`
  now also works after the student has logged off. With neither set, `/rj freeze` now warns that a
  script can still get out.

## [2.1.1] — 2026-10-06

The pre-announcement release, published on GitHub only.

### Added
- **Classroom startup log.** On enable, the server log says whether the classroom sandbox is on,
  with the number of valid plots and skipped keys, so a teacher can confirm the config took
  effect without connecting a client. (#86)
- **Registry publishing.** A release tag now also publishes the plugin to Modrinth and Hangar
  as *RaspberryJuice Reloaded*, and both Python clients to PyPI (`raspberryjuice`,
  `raspberryjuice-mcpi`). Each registry is opt-in through a repo variable. See
  [`docs/publishing.md`](docs/publishing.md). (#11)

### Fixed
- **Commas and pipes in free text.** A connection that sends `protocol.escape(1)` gets exact
  text in both directions: chat, sign lines, mob names, chat events and projectile names keep
  their `,` and `|`. Both Python clients opt in automatically and fall back on an older server.
  Classic `mcpi` scripts are unchanged, except that `entity.setName` now keeps commas. (#59)

### Changed
- **`raspberryjuice` client:** the event polls that carry a name or message return typed
  records instead of raw strings: `ChatPost`, `ProjectileHit`, `PlayerAt` (moves, deaths) and
  `BlockChange` (breaks, places). `poll_block_hits()` is unchanged. (#59)

## [2.1.0] — 2026-10-05

The "programmable education platform" work — turning RaspberryJuice into a STEM teaching tool,
including classroom mode for many students on one server.

### Added
- **Classroom mode** — per-student plots, in-game build protection, opt-in classroom caps, and
  teacher freeze / reset. Off by default; see Security for the details. (#18)
- **Agent (turtle)** — a per-session, code-driven bot: `agent.spawn / forward / back / up /
  down / turnLeft / turnRight / setBlock / getPos / getRotation`. Deterministic grid movement.
- **Entity/mob control** — `entity.moveTo` (real pathfinding), `lookAt`, `getHealth / setHealth`,
  `setName`, `setAI`.
- **World & player control** — `world.setTime / getTime / setWeather / clone`,
  `player.setGameMode / give`.
- **Reactive events** — `events.player.moves`, `events.block.breaks`, `events.block.places`,
  `events.player.deaths`. Scoped to the session's own player by default (see Security).
- **`setPlayer(<name>)`** — bind a connection to a named online player (Python:
  `mc.set_player("Alice")`); scopes `player.*` commands and reactive events to that player.
- **Python client** — a typed, `pip`-installable `raspberryjuice` package in `client/`, with
  examples and a test suite.
- **Drop-in `mcpi` client** — a modern, typed `raspberryjuice-mcpi` package in `mcpi-client/`
  that keeps the classic `from mcpi.minecraft import Minecraft` API, so existing Pi scripts run
  unchanged. (#61)
- **CI** — GitHub Actions build/test on JDK 25, a live Paper 26.2 integration smoke, the
  Python client suites, an in-game classroom e2e test with two bot players (#84), and a
  tag-triggered release workflow.
- `SECURITY.md`, `CONTRIBUTING.md`, issue/PR templates.

### Security
- **Per-student plots** — `plots` (empty by default) confines a socket to the axis-aligned
  plot of the player it bound with `setPlayer`. A non-empty map is fail-closed: no matching
  plot means no coordinate read or write, and the session does not latch the host player.
  Cross-plot `getBlocks` / `spawnEntity` return `Fail`; `setBlock`, `clone`, and teleports
  stay silent. With `plots` on, an unbound socket also receives no move, break, place, or
  death events, even when it is the only player online. `max-chunks-per-tick` is unchanged
  and is not this wall. `sandbox-lock-world-rules`
  (default true) rejects `world.setTime` / `world.setWeather` while the sandbox is on.
  `/rj freeze <player>` stops that online player's socket without freezing the avatar:
  reads and polls still run, and every other command keeps its existing reply and does
  not mutate. Freeze survives reconnect and clears on restart. `/rj reset <player>`
  sets that plot to air (including a shared overlap), removes non-player entities inside
  it, and discards that student's agent without refunding the entity cap. A plot over
  100000 blocks, or a tighter positive block cap, is refused with no changes. There is
  no undo. With `classroom-teacher-token` set (empty by default), a teacher's script can
  send `classroom.freeze` / `unfreeze` / `reset(name,token)` for the same work; three
  wrong tokens close the connection on a counter separate from `setPlayer`'s. (#18)
- **In-game plot protection** — while `plots` is on, breaking, placing, or using a bucket on a
  block inside another student's plot is cancelled. Gaps between plots and a shared overlap stay
  open to the students who own them. Holders of `raspberryjuice.classroom.teacher` (default op)
  bypass it. Flint and steel, spawn eggs, pistons, explosions, and fluid flow are not stopped.
  (#18)
- **Classroom caps** — `sandbox-max-blocks`, `sandbox-max-blocks-per-tick`, and
  `sandbox-max-commands-per-tick` (default 0 = no extra cap) tighten the global cuboid and
  command limits only while `plots` is on. (#18)
- **Per-tick distinct-chunk budget** — `max-chunks-per-tick` (default 256) bounds how many
  distinct chunk columns one session may touch in a single tick via coordinate commands
  (`getBlock`/`setBlock`/`getBlocks`/`getHeight`/`spawnEntity`/teleports/…). Already-touched
  chunks in the same tick are free; a cuboid that spans more columns than the cap is rejected
  whole. Request-response commands return `Fail`; fire-and-forget stay silent. This rates
  chunk generation (a scatter of far coordinates can no longer stall the main thread in one
  tick); it is not a world-size cap — later ticks can still generate more. 0 disables. (#58)
- **Per-session entity spawn cap** — `max-entities-per-session` (default 1000) bounds how many
  entities one connection may create with `world.spawnEntity` over its lifetime. A tick drains
  thousands of commands, so without this a client could grow the world's live entity count until
  the server stalls. Over the cap the command returns `Fail` (it is request-response; staying
  silent would desync the client). `removeEntity` does not free a slot; 0 disables the cap. (#57)
- **Per-session entity ownership** — only the connection that spawned an entity may control it
  (one client can't move/kill another's mobs). Reads stay open.
- **Optional `auth-token`** — a shared-secret handshake (`auth(<token>)`) that gates the socket;
  clients pass it via `Minecraft.connect(..., token=…)`. `SECURITY.md` documents encrypted
  transport (Tailscale/SSH/stunnel).
- **Per-player `setPlayer` authorization (`player-tokens`)** — `auth-token` gates *who connects*,
  not *which player a connection may bind to*. With `player-tokens` configured, `setPlayer(<name>,
  <token>)` is fail-closed (constant-time compare); a client can bind to and observe only the
  player it holds a token for. Empty (default) keeps single-user binding by name. (#47)
- **`setPlayer` brute-force lockout** — consecutive failed authorized binds close the connection at
  the same threshold as the `auth` handshake, so a weak per-player token can't be brute-forced over
  an open socket. A successful bind resets the counter. (#51)
- **Connection admission control** — a `max-sessions` concurrent cap and a per-IP
  `max-connections-per-minute` rate limit, applied before a session's threads are created. Bounds a
  connection-flood DoS and closes the reconnect loophole that let an attacker sidestep the auth /
  setPlayer lockouts by opening a fresh connection for each new batch of guesses. (#56)
- **Reactive events are player-scoped by default** — `events.player.moves` / `block.breaks` /
  `block.places` / `player.deaths` previously broadcast every player's activity to every socket
  (a live tracking feed). Each session now sees only its own player's events. New
  `allow-global-events` config (default `false`) restores global broadcast for whole-world /
  region triggers on a trusted single-user server.
- **Per-connection event scoping now fails closed** — event scoping is keyed to a player a
  connection explicitly bound to via `setPlayer(<name>)` (by UUID), not the old fallback to the
  first-online (host) player. An unbound connection on a multi-player server now receives **no**
  player's events instead of an arbitrary one's; the lone single-player case is unchanged.

### Fixed / Hardened
- Id-targeted `entity.*` **mutators refuse to act on players** (a client could previously
  `entity.setHealth(<playerId>,0)` to kill any player). Read-only getters still resolve players.
- **Bulk entity removal is now owner-scoped** — `world.removeEntity`/`removeEntities`,
  `player.removeEntities`, and `entity.removeEntities` previously skipped the per-session
  ownership gate, so any client could delete every other session's entities world-wide via
  `world.removeEntities(-1)`. They now remove only entities the session spawned, never players. (#54)
- **Bounded socket I/O** — a line-length cap plus bounded inbound/outbound queues stop a single
  connection from exhausting server memory via a giant unterminated line, an input flood, or a pile
  of unread responses (distinct from the `max-blocks` cuboid caps). (#54)
- **Python client keeps auth/`setPlayer` tokens out of error messages** and closes the socket if
  the auth handshake fails (previously it embedded the token verbatim in exceptions and leaked the
  fd). Adds `set_player(name, token=…)`. (#55)
- Reactive event queues are **bounded** (drop-oldest) so an idle connection can't exhaust memory.
- **Per-tick cuboid budget** (`max-blocks-per-tick`, default 10M) caps the total blocks all
  `getBlocks`/`setBlocks`/`clone` ops may touch in one server tick. `max-blocks` bounds a single
  request, but a tick drains up to 9000 commands — so a flood of near-cap requests could still
  iterate/allocate tens of GB in one tick. `clone` reserves before allocating, so this also
  bounds its snapshot even when `max-blocks` is unlimited.
- `world.clone` is silent on an oversized region (like `world.setBlocks`) instead of sending a
  stray `Fail` that desynced the client.
- Python client rejects newline-containing arguments and reports dropped connections clearly.
- `plugin.getEntity` searches all loaded worlds (works with no player online, reaches other
  dimensions).

## [2.0.0] — 2026-08-18

Modernized fork of the end-of-life [zhuowei/RaspberryJuice](https://github.com/zhuowei/RaspberryJuice).

### Changed
- Runs on the latest **Paper 26.2 / Java 25** (previously pre-1.13 Bukkit). The block layer was
  ported off removed numeric-ID APIs to `Material`/`BlockData` via a legacy-ID bridge, so the
  mcpi wire protocol and existing Python scripts keep working unchanged.
- Adventure chat/sign APIs; deprecation-free.
- Security & concurrency hardening: localhost-by-default bind, `max-blocks` cuboid cap,
  copy-on-write session list, blocking output queue, malformed-input guard.
- Rebuilt test suite (JUnit 5 + Mockito + MockBukkit) and toolchain (Maven wrapper, no system
  Maven).

[Unreleased]: https://github.com/sakebomb/RaspberryJuice/compare/v3.0.0...HEAD
[3.0.0]: https://github.com/sakebomb/RaspberryJuice/compare/v2.1.1...v3.0.0
[2.1.1]: https://github.com/sakebomb/RaspberryJuice/compare/v2.1.0...v2.1.1
[2.1.0]: https://github.com/sakebomb/RaspberryJuice/compare/v2.0.0...v2.1.0
[2.0.0]: https://github.com/sakebomb/RaspberryJuice/releases/tag/v2.0.0

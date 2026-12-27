# HANDOFF — AtlasSpigot (fork of WindSpigot) performance / multithreading fork

Read this first if you are picking this work up from another agent.

## The owner's goals (verbatim intent)

- **Handle as many players as possible.** The owner does *not* care about
  "safety" (Bukkit plugin-API compatibility, conservative threading) — they
  care about it **working** and **handling players**.
- **Use far less CPU** than stock WindSpigot. Optimize aggressively.
- **Hard target: 300 players all fighting at the same time, every tick under
  15 ms, aiming for under 10 ms MSPT.** The owner has achieved this on a
  1.21.11 server (much heavier), so it is considered achievable.
- **Newer target (2026-12-26): 10,000 players online at once, 20 TPS at 10 ms MSPT, without breaking anything.** See "10k" below.
- Two production uses: **HCF** (SOTW = everyone at one spawn at once) and
  **practice PvP** (many players split across arenas/worlds).
- Hosts give 200–400% CPU (dedis ~800%). Design for a small worker pool sized
  to the cores; never a thread per region/world. Benchmark with the server
  pinned to 4 cores.
- All plugins will be custom (not written yet) except the anticheat (Grim or
  another open-source 1.8.8 AC). **Anticheat porting (old "phase 7") is out of
  scope** unless the owner asks.
- HCF and practice use the same jar with different config.

## Rules

- **Commits and PRs carry only the owner's name.** No AI co-author or "generated with" lines.
- Rebranded from WindSpigot on 2026-12-26. Keep `// WindSpigot` markers on their patches (credit); mark new changes `// AtlasSpigot`. Config is `atlas.yml` (imported from `windspigot.yml` on first start), classes are in `com.minehx.atlas`.

- **Everything stays local.** Never push, never open PRs, never publish. Local
  commits on branch `perf/multithread` (one per phase/step) are fine.
- **Each load test should take about 1 minute.**
- The owner plays as `Burnet01` on the test server (op) and joins from the LAN
  to watch.

## Phases (owner approved all of 1–6)

| # | Phase | Status |
|---|-------|--------|
| 1 | Fix bugs the bots found (knockback NaN, ghost players, dead `isPrimaryThread` check, atomic entity IDs) | done |
| 2 | Measurement: per-phase tick timings, 4 bot scenarios (queue join, mass leave, SOTW fight, practice arenas), baseline | done |
| 3 | Cheap main-thread wins: batch quit/player-list updates, async player-data IO, cap chunk sends per tick, bigger accept backlog, one shared core-sized pool, tracker inside tick | done |
| 4 | Parallel world ticking (world = region): owner thread per world, global phase for shared state, packet routing to owning world, world-change handoff, region/entity scheduler API | built, `settings.parallel-worlds`, **off by default: no measurable gain** (see log) |
| 5 | Regions inside one world | done as `settings.parallel-regions` (groups of nearby players, not a fixed grid), off by default |
| 6 | SOTW single hot spot: off-main movement/combat packet handling, cut O(n²) tracker/packet volume | partly done: respawn, spawn packets, packet volume. Movement/combat still on the main thread (profile says little to gain) |

## Repos and tools

- **Server:** this repo. Build: `mvn -q -B -DskipTests package` →
  `AtlasSpigot-Server/target/AtlasSpigot.jar`. Java 25 + Maven 3.9 installed.
- **Bots:** `../mc-bot-go` (`cmd/loadtest18`, `bot/v1_8`) on top of a
  hand-written 1.8.8 packet table in `../mc-protocol-go/legacy/v1_8_8`
  (the code generator there cannot do 1.8.8). `mc-bot-go/go.mod` has a local
  `replace` to `../mc-protocol-go`. All uncommitted, local only.
  - Installed Go is 32-bit (`windows/386`): build bots with
    `GOARCH=amd64 go build -o <out>.exe ./cmd/loadtest18`.
  - Key flags: `-bots N`, `-batch 30 -batch-every 1.5s` (proxy-queue joins),
    `-fight` (bots hit only other bots, by UUID), `-duration`, `-procs`
    (default 4), `-cpuprofile`.
- **Test server:** a scratch folder with offline mode, `connection-throttle: -1`
  (bukkit.yml), flat world,
  spark plugin (owner supplied `spark-1.10.119-bukkit (1).jar` in this repo
  root — do not commit it). Console is fed through
  `tail -f cmds.txt | java -jar AtlasSpigot.jar nogui` from bash; append
  commands with `echo "spark tps" >> cmds.txt` (PowerShell `Add-Content`
  cannot write while `tail` holds the file).

## Baseline numbers (stock WindSpigot master f827419, 16-thread PC, bots on same PC)

- 300 bots fighting: ~2,000 hits/s; rubber-banding ("moved too quickly");
  knockback NaN errors every tick.
- 1,000 bots joining 30 per 1.5 s: 999 joined; p95 join 5.2 s; 2 s lag spike.
- 1,000 bots leaving at once: one **8.1 s** tick, 550 ticks behind.
- 300 simultaneous connects: ~1/3 refused (accept backlog overflow).
- Bot CPU: 300 walking bots = 2.0 cores after buffering socket reads.

## Work log

(Newest last. Each entry: what changed, files, measured result.)

### Phase 1: bug fixes (commit 43f5d8d)
- `EntityLiving` knockback: zero-axis divide gave NaN motion when attacker and victim share X or Z (everyone at one spawn point); motion is now clamped finite.
- `PlayerList.disconnect`: each step is wrapped so one failure can't leave a ghost player in the list.
- `Entity` ids: AtomicInteger. `CraftServer.isPrimaryThread`: dead parallel-world name check removed.
- `NetworkManager.setupCompression`: looked up "decompress" as the compressor (ClassCastException on a second call).

### Phase 3 (network part): the main bottleneck (commits 43f5d8d, 34041de, and the next)
Profile of stock under 300 fighting players: about 85% of main-thread samples were in `NetworkManager.handle`. Every packet sent off the event loop cost one event-loop task, one writeAndFlush syscall and often a selector wakeup: tens of thousands per tick. After that, Netty used 2.7 of 4 cores building I/O vectors from thousands of tiny buffers.
- Off-loop play packets go into a per-connection MPSC queue (`NetworkManager.outbound`); tracker packets use the same queue (`queueBatched`). The old FalchusSpigot per-tracker-thread queues are bypassed.
- One flush per tick, after the tick (`MinecraftServer.flushOutboundPackets`), grouped as one task per event loop (`NetworkManager.drainGroup`). Outside a tick, sends flush immediately.
- `drainOutboundBatched`: writes id, data, compression frame and length prefix for every queued packet into ONE buffer, written below the prepender (encryption still applies). Packets with listeners go through the pipeline, in order. Config: `settings.batch-packet-encoding` (default true). **Turn it off if a plugin intercepts packets in the Netty pipeline (ProtocolLib, packetevents, so GrimAC):** those plugins won't see batched packets. The anticheat port (phase 7) must account for this.
- A packet instance sent to many players is encoded once per event loop per flush (identity cache in `drainGroup`). This assumes packets are not mutated after being sent, which holds in vanilla.
- Network wakeups run on `PacketFlusher` (a thread): each `execute()` on a sleeping event loop cost the main thread about 2 ms on a saturated 4-core box.
- No `channel.flush()` per connection per tick (`NetworkManager.tick`); the protocol state is cached in a field.
- Netty worker count follows spigot.yml `netty-threads` (it was all logical cores, 16 here).

### Phase 2: measurement
- `settings.debug-tick-phases: true` logs avg/max per tick phase every 200 ticks: tasks, world, entities, tracker, flush, wake, connections, players, other (`com.minehx.atlas.TickPhases`).
- Scenario scripts (scratchpad, see "Test server") pin the server to cores 0-3 and the bots to the other cores.

### Phase 3 (threads)
- `com.minehx.atlas.async.WorkerPool`: one shared pool, `settings.worker-threads` (0 = cores) threads including the caller. Work is claimed in chunks from a counter; the caller helps; workers spin 0.2 ms before parking. The entity tracker uses it (it replaced the cached thread pool and the fixed round-robin split). Phase 4 regions should use the same pool.
- Main thread priority MAX. Windows honors this. **Linux ignores Java priorities unless run with `-XX:ThreadPriorityPolicy=1` as root**; otherwise renice the server thread, or give the JVM dedicated cores.

Results, 300 bots fighting, server pinned to 4 cores, last 10 s per spark:

| build | median | p95 | max | TPS | kills |
|---|---|---|---|---|---|
| stock / phase 1 | 12.9 ms | 1386 ms | 17.1 s | 2–4 | 0 (positions too stale to hit) |
| batched queue | 39 ms | 625 ms | 1012 ms | 18 | 0 |
| + batched encoding | 18.8 ms | 32 ms | 44.6 ms | 20 | 1011 |
| + one flush per tick, wake on flusher | 5.8 ms | 12.6 ms | 21.4 ms | 20 | 1067 |
| + worker pool, main thread priority | **4.9 ms** | **10.2 ms** | **12.5 ms** | 20 | 1051 |

Last-build phase averages per tick: entities 2.7 ms, tracker 1.6 ms, wake 0.8 ms, everything else under 0.2 ms. Packets are handled between ticks (PandaSpigot's tick loop runs tasks while it waits), so they don't count in MSPT.

### Phase 3/6: crowds, async IO, mass leave (commit after d7ed004)
Scenario: 1,000 bots join 60 per 1.5 s, walk around one spawn for 30 s, then all disconnect at once. Server on 4 pinned cores.

Mass leave was a **13–23 s freeze**. The real cause was not the disconnect code: it was **outbound packet backlog filling the heap**. With 1,000 players in one spot, every client was sent far more than the bots (or the event loops) could drain. Queues grew to 2–5 million packets, the 4 GB heap filled, and ZGC allocation stalls (11.9 s in one tick) froze the main thread. The leave happened to land while the heap was full. Fixes:
- **Backpressure** (`NetworkManager.admit/isBackedUp`): a connection is "backed up" when it has >1024 queued packets or its socket is over Netty's high water mark. For a backed-up viewer:
  - sounds, particles, swing animations and world events are dropped, both when queued and when drained;
  - the tracker skips relative moves, velocity and head rotation and flags the viewer, so it gets an absolute teleport once it catches up (`EntityTrackerEntry.queueMovementToWatchers`);
  - no new entity spawns are sent to it (added once it catches up).
- **Sounds follow `max-tracked-players`** (`PlayerMap.sendPacketNearby`): a viewer doesn't get sounds from players outside its track range. In a crowd every footstep went to every player (O(n²)).
- **Track-range hysteresis** (`EntityTrackerEntry.c`/`removeFarPlayers`): a shown player stays until 1.5x the cutoff + 2 blocks, so players near the Nth-nearest distance don't despawn/respawn every update (that churn was 5,000 spawn packets per tick).
- **Tab-list removals batched** (`PlayerList.flushTabRemovals`, called at the end of `ServerConnection.c`): one PlayerInfo REMOVE per viewer per tick listing all leavers, instead of one per leaver per viewer. A player who relogs in the same tick is skipped.
- **`settings.max-disconnects-per-tick`** (default 50, 0 = no limit): the rest wait for the next ticks. Spreads quit events, saves and chunk-map removal.
- `PlayerList.playerMap`/`uuidMap`: fastutil array maps (linear scan behind a lock) replaced by `ConcurrentHashMap` with the same lowercase / `playerConnection != null` semantics.
- Wait-free Vyukov MPSC queue (`async.MpscLinkedQueue`) for `outbound`. JCTools' array queue made producers spin while another producer resized it.
- Debug: the tick-phase line now ends with `backlog N (max M) dropped D heap XM` (queued outbound packets on all connections and on the worst one, drops so far).

Earlier in this step (same commit):
- **Async player data** (`async.PlayerDataIO`, one thread): player .dat files and stats JSON are snapshotted on the main thread and written in the background. Loads check pending writes first. Shutdown waits for the queue.
- `UserCache`: the save at every login (O(n²) over the cache) is now a coalesced background save.
- Crowd O(n²) cuts: players skip player entities in touch/push scans (`Chunk.playerCounts`, `World.getEntitiesExcludingPlayers`); `World.getCubes` skips the entity scan when the world has no boats/minecarts; `EnumProtocol` packet lookup cached in a `ClassValue`; `CraftPlayer.canSee` fast path when nothing is hidden; `CompatHacks.hasProtocolSupport` cached; plugin packet/movement listener arrays volatile instead of copied.
- `PlayerChunk` viewer list is a linked hash set (`contains` was O(n) per chunk per join).
- **`settings.max-tracked-players`** (0 = off): each player sees only its N nearest players (box distance via quickselect, recomputed every 10 ticks per player in parallel on the worker pool). 100 is a good value for SOTW.
- **Use generational ZGC** (`-XX:+UseZGC`): G1 had 200–580 ms young pauses during the 1,000 join even when tuned.

Results:

| scenario | before | after |
|---|---|---|
| 1,000 leave at once | one 13–23 s tick, 300–460 ticks behind, heap full | worst tick ~100 ms (one 731 ms tick on the first leave after boot), no "Can't keep up" |
| 1,000 in one crowd | backlog grew to 5 M packets, heap 4 GB | backlog ~1 M (~1,000 per connection), heap 1–3 GB |
| 300 fighting (warm) | 4.9 / 10.2 / 12.5 ms (median / p95 / max) | **4.6 / 8.9 / 12.9 ms**, TPS 20, 0 rubber-banding |

Notes:
- The bots read slowly when 1,000 run on 12 cores, so the drop counters run high in the crowd test. Real clients drain faster.
- Quit messages are still one chat packet per leaver per player (`PlayerConnection.a`). HCF/practice plugins usually clear them; if not, a 1,000-player leave sends ~1 M chat packets (spread over the ticks by `max-disconnects-per-tick`).

### Mass leave, part 2: the remaining freeze, join/leave message toggles, login read race
- **`settings.join-messages` / `settings.leave-messages`** (default true): when false the join/quit events start with a null message; a plugin can still set one.
- The first leave after a boot still had a ~290 ms tick (731 ms once). It was GC: heap at 4,092 of 4,096 MB, main thread got 15 ms of CPU in that tick. The source: `PlayerConnection.writePacketLazily` (entity destroy, tab list) bypassed the outbound queue: one event-loop task per packet, no backpressure, and a destroy could overtake a queued spawn. It now uses `queueBatched`.
- Disconnects also have a 10 ms per-tick time budget (at least 5 per tick) on top of `max-disconnects-per-tick`.
- `UserCache.saveLater` writes at most once per 5 s (it serialized the whole cache per login).
- **"Timed out" 30 s after login** (up to 4 in 1,000 joins, older than this work): `dispatchPacket` called `setAutoRead(false)` off the event loop, racing `setProtocol`'s `setAutoRead(true)`; netty could stop reading the connection for good. Reproduced in isolation (39 of 159 connections stuck, 0 of 8,000 without the call). Removed.
- `[slow-tick]` debug line for every tick over 100 ms, with the main thread's CPU time (CPU far below wall = waiting: GC, locks, no core).

Worst tick in the leave window, 1,000 bots, messages on unless noted: first leave after boot 53 ms (48.7 and, messages off, 54 on the two builds before), warm 33 ms (82 on the build before). Steady-state backlog at 1,000 drains to 0 within the tick interval (was ~1 M packets).
Join batches of 60 still cost 100-290 ms in one tick (phase `connections`).

### Logins, tab list, chunks (commits 74d7923, f107487)
- `settings.max-login-millis-per-tick` (default 10, 0 = no limit, at least 2 logins per tick).
- The joiner gets the tab list in packets of up to 100 entries. `SO_BACKLOG` 1024.
- `RegionFileCache` evicts only the least recently used file at 256. It used to close all of them, which lost in-flight saves ("Stream Closed").
- `ChunkRegionLoader`: pending saves are written oldest first and dropped only once on disk. Shutdown after an arena run went from 45+ s to 3-25 s.
- **Memory per loaded chunk was the practice limit, not CPU.** 1,000 players in 500 arenas filled a 4 GB heap: ZGC stalls gave 6-9 s ticks and 150-290 bots failed to join. `ObjectMapList` creates its index on first add (~3 KB per chunk) and the cached chunk packet is a `SoftReference` (~12 KB per chunk). All 1,000 join now.
- `ActivationRange`: skipped in player-only worlds; with few other entities it checks those against the players instead of scanning chunks.

### Phase 4: parallel worlds (off by default)
- `world/ParallelWorlds.java`. Only worlds with just players, items and projectiles, `block-operations: false`, `disable-thunder`, `disable-ice-and-snow`; other worlds tick one by one. World changes, respawns and kicks from inside a tick wait until all worlds are done. Sync events still reach plugins one at a time.
- 1,000 players, 8 worlds: world + entities 4.3-4.4 ms one by one, 4.7-5.4 ms in parallel on 4 cores; no gain on 8 cores either (bots shared that PC, so noisy). A probe showed ~1.6 ms of CPU inside a 3-5 ms phase: workers wait for a core behind the network threads.
- Raising worker priority made it worse (tracker 2-3 to 4-5 ms). Don't.
- Known gap: cactus damage uses a static, so with this on a hit in another world could be reported as cactus.
- The tracker's flush loop walked every online player once per world; now only that world's.

### Phase 6: respawn and spawn packets
- Respawns were 23% of the main thread in the 300 fight, tracker visibility checks 22%, movement only 17%.
- Respawn, world change and disconnect no longer send an unload packet per chunk (441 at view distance 10); `PacketPlayOutRespawn` makes the client drop them. `PlayerChunkMap.removePlayer(player, false)`.
- `EntityPlayer.chunkCoordIntPairQueue` is a `LinkedHashSet` (was a linked list, searched end to end). **NMS plugins that use the field as a `List` will break.**
- Entities in newly sent chunks are shown by the tracker's workers (`EntityPlayer.newlySentChunks`, `AsyncEntityTracker.takeArrivals`), same tick, instead of the main thread.
- `EntityPlayer.chunkToLong` shifted an int by 32 (does nothing); fixed.
- Checked with `respawn.py`: join, death, teleport and quit send the right chunks, spawns and destroys in order.

Results (4 cores, 4 GB, median / p95 / max over the last 10 s):

| scenario | before phase 6 | after |
|---|---|---|
| 300 fighting, one spot | 4.1 / 12.4 / 20.8 ms | 2.9 / 12.0 / 25.0 and 3.1 / 11.8 / 26.5 ms |
| 1,000 walking, one spot (same build, old path by switch, back to back) | 14.5 / 25.7 / 33.6 ms | 12.2 / 21.7 / 36.1 ms |
| 1,000 fighting, 500 arenas | 7.5-12.3 / 22-50 / 29-98 ms | 9.3 / 25.1 / 141 ms |

- Mass leave, 1,000 at once: worst logged ticks 104 and 124 ms (33-82 ms earlier the same day; the PC was also slower by then: the crowd median with the old path went from 8.8 to 14.5 ms).
- **The owner's target (300 fighting, every tick under 15 ms) is not met**: the average is under 5 ms, but p95 is ~12 ms and the worst ticks are 20-27 ms.
- 1,000 joining one crowd: p95 5-11 s, up to 19 s for the last ones, and one run ended with 990 of 1,000 in. Not explained yet; the login budget and backpressure are the first things to check.

### Practice preset
`block-operations: false` (nacho.yml, `world-settings.default`; the server never writes this file, create it), `disable-thunder`, `disable-ice-and-snow`, `disable-mood-sounds: true` (paper.yml), `view-distance: 5`, `chunks-per-tick: 0` (spigot.yml), mob spawning off.

### Load-test scripts
Copies in `../mc-bot-go/windspigot-loadtest` (paths inside point at the original scratch folder; adjust). `run.sh <name> <arenas> <worlds> <jfr 0|1> <bot args>` boots, runs one scenario, stops and prints a summary; env `VIEW`, `PRACTICE=1`, `PAR=true`, `JFR_AT`, `SPARK_AT`. `incl.sh <file.jfr>` gives inclusive cost per method. `arena/` is the test-only arena plugin.

## 10k (2026-12-26)

- `RegionTicker` (`settings.parallel-regions`, `packet-pump-millis: 25`): client packets queue per connection; every pump, and at tick start, players are grouped by touching 32-block cells and each group's movement/hits/swings run on one worker. Anything else, and whatever reaches outside a region (`ParallelWorlds.later`: death, entity add/remove, chunk map moves, kicks, tracker visibility), runs on the main thread. Plugin events stay one at a time but may come from a worker. One crowd = one region = no gain. Timings on = off.
- `settings.tab-list: nearby` lists only players in view (all = O(online) per join/leave). Untested with a real client.
- Respawn no longer scans every tracker entry/player. `showDeathMessages` still sends every death to everyone: turn it off or handle it in a plugin.
- Unconfirmed teleports were resent on every move packet (20/s for a laggy client); now once a second.
- `[tick-phases]` now shows client packets handled, movement sent to viewers, and movement skipped for slow clients, per second.

Measured on the owner's laptop (Ryzen AI 7 350, server on logical CPUs 0-7, bots on 8-15, AC power, ZGC 8 GB, view distance 5, tab-list nearby, compression off, death messages off, arenas of 10):

| scenario | TPS | median tick | notes |
|---|---|---|---|
| 5,000 all fighting | 20 | 11 ms (10 s), 16 ms (1 min) | 0 slow ticks; one run |
| 10,000 walking | 19.3-20 | 18-20 ms (10 s) | 0 lost; two runs |
| 10,000 all fighting | 13-20 | 46 ms | all joined, 0 lost; machine at 98% CPU, server got 33% |

**The 10 ms target is not met at 10k, and this laptop cannot settle it**: bots and server share one saturated CPU. At 10k viewers got ~3 of 10 movement updates a second although nothing was skipped. Likely cause (not proven): Java's Windows selector returns 256 connections per pass (`NUM_EPOLLEVENTS`), so packets arrive in lumps. 12 netty threads instead of 4 was worse (CPU). Retest on Linux (epoll) with bots on another machine.

**Open:** one audit in about 300 found 3 of 964 players, during a 400/s join wave, in no chunk (arrows/potions would miss them until they cross a chunk border). Not reproduced in 88 later audits in that phase; cause unknown. `AuditTest` prints details if it returns.

Tools in `../mc-bot-go`: `cmd/swarm18` (10k light clients), `windspigot-loadtest/swarm-run.sh`, `windspigot-loadtest/audit/verify.sh` (8 client-side checks x 4 configs, plus a server-side consistency audit; run it after touching regions, tracker or tab list).

### Next
0. 10k on separate machines; then network threads (the largest CPU user), login cost (`connections` ~12 ms while joining), respawn/death work left on the main thread.
1. The 20-27 ms worst ticks in the 300 fight. Phases that spike: `tracker`, `connections` (joins), `world`.
2. Slow joins into a 1,000-player crowd.
3. Tracker cost in a 1,000-player crowd (~10 ms); `max-tracked-players: 100` is the setting for SOTW.

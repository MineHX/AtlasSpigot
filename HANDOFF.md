# HANDOFF — WindSpigot performance / multithreading fork

Read this first if you are picking this work up from another agent.

## The owner's goals (verbatim intent)

- **Handle as many players as possible.** The owner does *not* care about
  "safety" (Bukkit plugin-API compatibility, conservative threading) — they
  care about it **working** and **handling players**.
- **Use far less CPU** than stock WindSpigot. Optimize aggressively.
- **Hard target: 300 players all fighting at the same time, every tick under
  15 ms, aiming for under 10 ms MSPT.** The owner has achieved this on a
  1.21.11 server (much heavier), so it is considered achievable.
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

- **Everything stays local.** Never push, never open PRs, never publish. Local
  commits on branch `perf/multithread` (one per phase/step) are fine.
- **Each load test should take about 1 minute.**
- The owner plays as `Burnet01` on the test server (op) and joins from the LAN
  to watch.

## Phases (owner approved all of 1–6)

| # | Phase | Status |
|---|-------|--------|
| 1 | Fix bugs the bots found (knockback NaN, ghost players, dead `isPrimaryThread` check, atomic entity IDs) | see log below |
| 2 | Measurement: per-phase tick timings, 4 bot scenarios (queue join, mass leave, SOTW fight, practice arenas), baseline | |
| 3 | Cheap main-thread wins: batch quit/player-list updates, async player-data IO, cap chunk sends per tick, bigger accept backlog, one shared core-sized pool, tracker inside tick | |
| 4 | Parallel world ticking (world = region): owner thread per world, global phase for shared state, packet routing to owning world, world-change handoff, region/entity scheduler API | |
| 5 | Grid regions inside one world (practice arenas pasted into fixed squares) | |
| 6 | SOTW single hot spot: off-main movement/combat packet handling, cut O(n²) tracker/packet volume | |

## Repos and tools

- **Server:** this repo. Build: `mvn -q -B -DskipTests package` →
  `WindSpigot-Server/target/WindSpigot.jar`. Java 25 + Maven 3.9 installed.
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
  (bukkit.yml), `settings.statistics: false` (windspigot.yml), flat world,
  spark plugin (owner supplied `spark-1.10.119-bukkit (1).jar` in this repo
  root — do not commit it). Console is fed through
  `tail -f cmds.txt | java -jar WindSpigot.jar nogui` from bash; append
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
- `settings.debug-tick-phases: true` logs avg/max per tick phase every 200 ticks: tasks, world, entities, tracker, flush, wake, connections, players, other (`com.windpvp.windspigot.TickPhases`).
- Scenario scripts (scratchpad, see "Test server") pin the server to cores 0-3 and the bots to the other cores.

### Phase 3 (threads)
- `com.windpvp.windspigot.async.WorkerPool`: one shared pool, `settings.worker-threads` (0 = cores) threads including the caller. Work is claimed in chunks from a counter; the caller helps; workers spin 0.2 ms before parking. The entity tracker uses it (it replaced the cached thread pool and the fixed round-robin split). Phase 4 regions should use the same pool.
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

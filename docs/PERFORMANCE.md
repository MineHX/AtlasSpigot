# AtlasSpigot Performance

How AtlasSpigot behaves with thousands of players, how it was measured, and what it can't do yet.

A server has 50 ms for each tick. If ticks take longer than that, it drops below 20 TPS. **Median** is the typical tick, and **95th percentile** means 95% of ticks were at least that fast.

## High player counts

Every player here is a simulated client that logs in, moves and (in the fight tests) hits other players. The server and all the clients ran on **one laptop**, see [how we tested](#how-we-tested).

| Test | Online | TPS | Median tick | 95th percentile | Longest tick |
|---|---:|---:|---:|---:|---:|
| 5,000 players, all fighting | 5,000 | **20** | **16.4 ms** | 49.5 ms | 76.5 ms |
| 10,000 players walking, run 1 | 10,000 | **19.3** | **25.2 ms** | 60.7 ms | 142.3 ms |
| 10,000 players walking, run 2 | 10,000 | **20** | **22.7 ms** | 54.7 ms | 132.4 ms |
| 10,000 players, all fighting | 10,000 | **16.3** | **30.0 ms** | 86.7 ms | 256.1 ms |

Figures cover the last minute of each run, which includes players still joining. Nobody was kicked or lost their connection in any of them.

- **10,000 players fighting does not hold 20 TPS on this laptop.** Once everyone was in, the last 10 seconds ran at 13.4 TPS with a 46.1 ms median tick. The simulated clients took most of the processor: the server got about a third of it.
- **At 10,000 players, others move less smoothly.** Clients received about 3 movement updates per second for each nearby player, instead of about 10. We think this comes from how Java handles many connections on Windows, but we haven't proven it.
- **Joining takes longer under load.** With 5,000 fighting, half the players were in within 0.1 seconds and 95% within 1 second. With 10,000 fighting, that was 7 and 27 seconds.

## Compared to WindSpigot

The server was limited to 4 processor threads here, close to what many hosts offer.

| Test | WindSpigot | AtlasSpigot |
|---|---:|---:|
| 300 players fighting in one spot: TPS | 2 to 4 | **20** |
| Median tick | 12.9 ms | **3.1 ms** |
| 95th percentile | 1,386 ms | **11.8 ms** |
| Longest tick | 17,100 ms | **26.5 ms** |
| 1,000 players leaving at once: longest tick | 8,100 ms | **33 to 124 ms** |

"WindSpigot" is the version AtlasSpigot was forked from (`f827419`); the 300-player run also had our first bug fixes. These were measured on development builds from December 20 and 21, 2026, and haven't been repeated on 1.0.0.

## What makes the difference

- **Packets are sent in batches.** WindSpigot spent about 85% of its main thread's time handing over packets one by one in the 300-player fight. AtlasSpigot collects them and sends them once per tick.
- **Groups of players run on separate cores.** With `parallel-regions` on, players who are apart from each other are handled at the same time.
- **Slow connections can't fill the memory.** A client that can't keep up gets fewer sounds and movement updates until it catches up. Before, waiting packets could fill the memory and freeze the server.
- **Joins, respawns and leaves cost less.** The work no longer grows as much with every player online, and large waves are spread over several ticks.
- **Player data is saved in the background**, off the main thread.

## What it doesn't solve

- **One big crowd is still one group.** `parallel-regions` helps when players are spread over arenas or a map. It does nothing for everyone standing at the same spawn. For that, use `max-tracked-players`, which limits how many players each client sees.
- **Plugins count too.** These tests ran with almost no plugins. Yours will add to every number here.
- **No real Minecraft clients and no Linux load test yet.** Every load test so far used simulated clients on Windows.

## Settings for many players

The high player count tests used these settings. They are off by default because they change behavior.

`atlas.yml`:
```yaml
settings:
  parallel-regions: true
  tab-list: nearby          # the tab list only shows players in view
  max-tracked-players: 100  # each client sees at most its 100 nearest players
```

Also set for the tests:
- `view-distance: 5` in spigot.yml.
- `/gamerule showDeathMessages false`, because each death message goes to every player online.
- `network-compression-threshold=-1` in server.properties. This costs bandwidth, so only use it behind a proxy on the same network.
- `-XX:+UseZGC` as a Java flag, with 8 GB of memory.

**Using ProtocolLib, packetevents or an anticheat such as Grim?** Set `batch-packet-encoding: false` in atlas.yml. Those plugins look at packets on their way out and would miss the batched ones. The tests on this page ran with it on.

## Did anything break?

Speed is worth nothing if hits stop counting, so a second set of tests checks the game from the client's side: joining, fighting, dying, hiding players, relogging, and teleporting within and between worlds. It runs with 40 clients in four setups, with `parallel-regions` on and off and with both `tab-list` modes.

- All 8 checks pass in all four setups on the AtlasSpigot 1.0.0 code.
- Damage is unchanged: 666 to 685 hits landed in the same fight, against 682 on the build before `parallel-regions`.
- **One open question:** in a single check during a wave of 400 joins per second, 3 of 964 players were briefly missing from the server's list of who is in which chunk. Arrows and potions could have missed them. It hasn't happened again, and we don't know the cause yet.

## How we tested

- **Machine:** a laptop with an AMD Ryzen AI 7 350 (8 cores, 16 threads) and 32 GB of memory, on Windows 11 with Java 25.
- **Split:** the server was limited to half of the processor's threads and the simulated clients to the other half. They still share memory, cache and power, so a dedicated machine should do better. We haven't measured by how much.
- **Players:** groups of 10, each in its own arena. Every client keeps its own connection and answers the server like a real one.
- **Length:** about a minute per run. The 5,000-player fight shown here is a single run; an earlier build gave a 19.4 ms median over the last minute.
- **Numbers:** ticks and TPS come from [spark](https://spark.lucko.me/). High player count tests are from December 26, 2026, on the builds leading up to 1.0.0. Some packets are handled between ticks, which tick times do not include, so look at TPS as well.

To see what your own server spends its time on, set `debug-tick-phases: true` in atlas.yml. It prints the time spent in each part of the tick every 10 seconds.

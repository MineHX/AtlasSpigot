package com.windpvp.windspigot;

import com.windpvp.windspigot.config.WindSpigotConfig;

import net.minecraft.server.MinecraftServer;

/**
 * Per-phase tick timing for load tests (settings.debug-tick-phases). Every 200
 * ticks logs, for each phase of the main tick, the average and the maximum in
 * milliseconds, plus the whole tick. A tick over {@link #SLOW_NANOS} is also
 * logged by itself, with the CPU time the main thread got: far less CPU than
 * wall time means it was waiting (GC stall, lock, no free core). Main thread only.
 */
public final class TickPhases {

	public static final int TASKS = 0, WORLD_TICK = 1, ENTITIES = 2, TRACKER = 3, FLUSH = 4, CONNECTIONS = 5,
			PLAYERS = 6, OTHER = 7, WAKE = 8, PARALLEL = 9;
	private static final String[] NAMES = { "tasks", "world", "entities", "tracker", "flush", "connections",
			"players", "other", "wake", "parallel" };
	private static final int WINDOW = 200;
	private static final long SLOW_NANOS = 100_000_000L;
	private static final java.lang.management.ThreadMXBean THREADS = java.lang.management.ManagementFactory
			.getThreadMXBean();

	private static final long[] sum = new long[NAMES.length];
	private static final long[] max = new long[NAMES.length];
	private static final long[] cur = new long[NAMES.length];
	private static long tickStart, cpuStart, last, tickSum, tickMax;
	private static int ticks;
	private static long windowWall, windowCpu;

	private TickPhases() {
	}

	public static void startTick() {
		if (!WindSpigotConfig.debugTickPhases) {
			return;
		}
		cpuStart = THREADS.getCurrentThreadCpuTime();
		tickStart = last = System.nanoTime();
	}

	/** Adds the time since the previous mark to {@code phase}. */
	public static void mark(int phase) {
		if (!WindSpigotConfig.debugTickPhases || tickStart == 0
				|| com.windpvp.windspigot.world.ParallelWorlds.isActive()) {
			return;
		}
		long now = System.nanoTime();
		cur[phase] += now - last;
		last = now;
	}

	public static void endTick() {
		if (!WindSpigotConfig.debugTickPhases || tickStart == 0) {
			return;
		}
		long now = System.nanoTime();
		cur[OTHER] += now - last;
		long total = now - tickStart;
		if (total > SLOW_NANOS) {
			StringBuilder sb = new StringBuilder("[slow-tick] ").append(fmt(total)).append(" ms, main thread CPU ")
					.append(fmt(THREADS.getCurrentThreadCpuTime() - cpuStart)).append(", online ")
					.append(MinecraftServer.getServer().getPlayerList().getPlayerCount());
			for (int i = 0; i < NAMES.length; i++) {
				sb.append(" | ").append(NAMES[i]).append(' ').append(fmt(cur[i]));
			}
			sb.append(" || ").append(MinecraftServer.getServer().outboundStats());
			MinecraftServer.LOGGER.info(sb.toString());
		}
		for (int i = 0; i < cur.length; i++) {
			sum[i] += cur[i];
			if (cur[i] > max[i]) {
				max[i] = cur[i];
			}
			cur[i] = 0;
		}
		tickSum += total;
		if (total > tickMax) {
			tickMax = total;
		}
		if (++ticks == WINDOW) {
			StringBuilder sb = new StringBuilder("[tick-phases] avg/max ms over ").append(WINDOW).append(" ticks: tick ")
					.append(fmt(tickSum / WINDOW)).append('/').append(fmt(tickMax));
			for (int i = 0; i < NAMES.length; i++) {
				sb.append(" | ").append(NAMES[i]).append(' ').append(fmt(sum[i] / WINDOW)).append('/')
						.append(fmt(max[i]));
				sum[i] = 0;
				max[i] = 0;
			}
			// includes packet handling between ticks, which the tick time does not
			long cpu = THREADS.getCurrentThreadCpuTime();
			if (windowWall != 0) {
				sb.append(" || main thread ").append(100 * (cpu - windowCpu) / Math.max(1, now - windowWall)).append("% busy");
			}
			// what players notice even at 20 TPS: are their packets handled, do they see others move
			double seconds = Math.max(1L, now - windowWall) / 1e9;
			long in = PACKETS_IN.sumThenReset(), sent = MOVES_SENT.sumThenReset(), skipped = MOVES_SKIPPED.sumThenReset();
			if (windowWall != 0) {
				sb.append(" || per s: client packets ").append((long) (in / seconds)).append(", movement to viewers ")
						.append((long) (sent / seconds)).append(", skipped for slow clients ").append((long) (skipped / seconds));
			}
			windowWall = now;
			windowCpu = cpu;
			sb.append(" || ").append(MinecraftServer.getServer().outboundStats());
			MinecraftServer.LOGGER.info(sb.toString());
			ticks = 0;
			tickSum = 0;
			tickMax = 0;
		}
		tickStart = 0;
	}

	/** Client packets handled by RegionTicker. */
	public static final java.util.concurrent.atomic.LongAdder PACKETS_IN = new java.util.concurrent.atomic.LongAdder();
	/** Entity movement updates queued to viewers, and those left out because the viewer is backed up. */
	public static final java.util.concurrent.atomic.LongAdder MOVES_SENT = new java.util.concurrent.atomic.LongAdder();
	public static final java.util.concurrent.atomic.LongAdder MOVES_SKIPPED = new java.util.concurrent.atomic.LongAdder();

	private static String fmt(long nanos) {
		return String.format("%.2f", nanos / 1e6);
	}
}

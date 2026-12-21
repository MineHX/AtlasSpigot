package com.windpvp.windspigot;

import com.windpvp.windspigot.config.WindSpigotConfig;

import net.minecraft.server.MinecraftServer;

/**
 * Per-phase tick timing for load tests (settings.debug-tick-phases). Every 200
 * ticks logs, for each phase of the main tick, the average and the maximum in
 * milliseconds, plus the whole tick. Main thread only.
 */
public final class TickPhases {

	public static final int TASKS = 0, WORLD_TICK = 1, ENTITIES = 2, TRACKER = 3, FLUSH = 4, CONNECTIONS = 5,
			PLAYERS = 6, OTHER = 7, WAKE = 8;
	private static final String[] NAMES = { "tasks", "world", "entities", "tracker", "flush", "connections",
			"players", "other", "wake" };
	private static final int WINDOW = 200;

	private static final long[] sum = new long[NAMES.length];
	private static final long[] max = new long[NAMES.length];
	private static final long[] cur = new long[NAMES.length];
	private static long tickStart, last, tickSum, tickMax;
	private static int ticks;

	private TickPhases() {
	}

	public static void startTick() {
		if (!WindSpigotConfig.debugTickPhases) {
			return;
		}
		tickStart = last = System.nanoTime();
	}

	/** Adds the time since the previous mark to {@code phase}. */
	public static void mark(int phase) {
		if (!WindSpigotConfig.debugTickPhases || tickStart == 0) {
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
			sb.append(" || ").append(MinecraftServer.getServer().outboundStats());
			MinecraftServer.LOGGER.info(sb.toString());
			ticks = 0;
			tickSum = 0;
			tickMax = 0;
		}
		tickStart = 0;
	}

	private static String fmt(long nanos) {
		return String.format("%.2f", nanos / 1e6);
	}
}

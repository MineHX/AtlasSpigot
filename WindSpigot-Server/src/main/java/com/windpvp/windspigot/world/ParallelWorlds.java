package com.windpvp.windspigot.world;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;

import com.windpvp.windspigot.TickPhases;
import com.windpvp.windspigot.async.WorkerPool;
import com.windpvp.windspigot.config.WindSpigotConfig;

import net.minecraft.server.Entity;
import net.minecraft.server.EntityArrow;
import net.minecraft.server.EntityExperienceOrb;
import net.minecraft.server.EntityFishingHook;
import net.minecraft.server.EntityHuman;
import net.minecraft.server.EntityItem;
import net.minecraft.server.EntityProjectile;
import net.minecraft.server.WorldServer;

/**
 * Ticks worlds at the same time on the shared {@link WorkerPool}
 * (settings.parallel-worlds). Made for practice servers: many worlds holding only
 * players and what they drop or throw.
 *
 * A world is only ticked in parallel while it is that simple. Mobs, TNT, falling
 * blocks, ticking tile entities, pending block ticks, random block ticks and mob
 * spawning all go through state that vanilla and CraftBukkit share between worlds,
 * so a world with any of those takes its turn on the main thread, as before.
 *
 * While worlds tick in parallel:
 * - a worker counts as the primary thread (Bukkit.isPrimaryThread);
 * - synchronous events still reach plugins one at a time, since the plugin manager
 *   holds its lock while it fires them;
 * - moving an entity or player to another world, respawning and kicking wait in
 *   {@link #later} until every world is done.
 *
 * Player packets (movement, hits, respawn requests) are handled by the main thread
 * between ticks and never overlap with this.
 */
public final class ParallelWorlds {

	/** Below this many players in simple worlds, waking the workers costs more than it saves. */
	private static final int MIN_PLAYERS = 40;

	private static volatile boolean active;
	private static final ConcurrentLinkedQueue<Runnable> deferred = new ConcurrentLinkedQueue<>();
	private static final Object SCOREBOARD_LOCK = new Object();

	private ParallelWorlds() {
	}

	/** True while worlds are being ticked in parallel. */
	public static boolean isActive() {
		return active;
	}

	/** True on a worker that is ticking a world: it then stands in for the main thread. */
	public static boolean isWorldThread() {
		return active && WorkerPool.isWorker();
	}

	/** Scoreboards are shared by every world. Hold this to change scores from a world tick. */
	public static Object scoreboardLock() {
		return SCOREBOARD_LOCK;
	}

	/**
	 * If worlds are ticking in parallel, queues the task for the main thread, to run
	 * once they are all done, and returns true. Otherwise returns false and the
	 * caller carries on itself.
	 */
	public static boolean later(Runnable task) {
		if (!active) {
			return false;
		}
		deferred.add(task);
		return true;
	}

	/**
	 * Runs body(0..count-1) on the worker pool with everything that reaches outside a
	 * region put off until all are done. See {@link RegionTicker}. Main thread only.
	 */
	static void runRegions(int count, java.util.function.IntConsumer body) {
		TickPhases.mark(TickPhases.OTHER);
		active = true;
		try {
			WorkerPool.get().run(count, 1, body);
		} finally {
			active = false;
		}
		runDeferred();
		TickPhases.mark(TickPhases.PARALLEL);
	}

	private static void runDeferred() {
		Runnable task;
		while ((task = deferred.poll()) != null) {
			try {
				task.run();
			} catch (Throwable t) {
				t.printStackTrace();
			}
		}
	}

	/** Ticks every world. Returns false, having done nothing, if it should be done one by one. */
	static boolean tick(List<WorldServer> worlds) {
		if (!WindSpigotConfig.parallelWorlds || worlds.size() < 2 || WorkerPool.get().parallelism() < 2
				|| co.aikar.timings.Timings.isTimingsEnabled()) {
			return false;
		}
		final List<WorldServer> parallel = new ArrayList<>(worlds.size());
		final List<WorldServer> serial = new ArrayList<>();
		int players = 0;
		for (WorldServer world : worlds) {
			if (isSimple(world)) {
				parallel.add(world);
				players += world.players.size();
			} else {
				serial.add(world);
			}
		}
		if (parallel.size() < 2 || players < MIN_PLAYERS) {
			return false;
		}
		for (WorldServer world : serial) {
			world.ticker.run();
		}

		// biggest first, so the last one claimed is a small one
		parallel.sort((a, b) -> Integer.compare(b.players.size(), a.players.size()));
		final Throwable[] failures = new Throwable[parallel.size()];
		TickPhases.mark(TickPhases.OTHER);
		active = true;
		try {
			WorkerPool.get().run(parallel.size(), 1, i -> {
				try {
					parallel.get(i).ticker.tickWorld();
				} catch (Throwable t) {
					failures[i] = t;
				}
			});
		} finally {
			active = false;
		}
		runDeferred();
		TickPhases.mark(TickPhases.PARALLEL);
		for (Throwable t : failures) {
			if (t instanceof RuntimeException) {
				throw (RuntimeException) t;
			} else if (t instanceof Error) {
				throw (Error) t;
			}
		}
		// the tracker splits its own work over the same pool
		for (WorldServer world : parallel) {
			world.ticker.tickTracker();
		}
		return true;
	}

	private static boolean isSimple(WorldServer world) {
		if (world.nachoSpigotConfig.doBlocksOperations || !world.tileEntityList.isEmpty() || !world.k.isEmpty()
				|| world.hasPendingBlockTicks() || !world.paperSpigotConfig.disableThunder
				|| !world.paperSpigotConfig.disableIceAndSnow) {
			return false;
		}
		if ((world.allowMonsters || world.allowAnimals) && world.getGameRules().getBoolean("doMobSpawning")) {
			return false;
		}
		if (world.entityList.size() == world.players.size()) {
			return true;
		}
		List<Entity> entities = world.entityList;
		for (int i = 0, size = entities.size(); i < size; i++) {
			Entity e = entities.get(i);
			if (!(e instanceof EntityHuman || e instanceof EntityItem || e instanceof EntityArrow
					|| e instanceof EntityProjectile || e instanceof EntityExperienceOrb
					|| e instanceof EntityFishingHook)) {
				return false;
			}
		}
		return true;
	}
}

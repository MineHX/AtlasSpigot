package com.windpvp.windspigot.async.entitytracker;

import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.windpvp.windspigot.async.AsyncUtil;
import com.windpvp.windspigot.async.WorkerPool;
import com.windpvp.windspigot.config.WindSpigotConfig;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import me.rastrian.dev.utils.IndexedLinkedHashSet;
import net.minecraft.server.*;

public class AsyncEntityTracker extends EntityTracker {
	
	private static final ExecutorService trackingThreadExecutor = Executors.newCachedThreadPool(new ThreadFactoryBuilder().setNameFormat("WindSpigot Entity Tracker Thread").build());
	private final WorldServer worldServer;	
	
	public AsyncEntityTracker(WorldServer worldserver) {
		super(worldserver);
		this.worldServer = worldserver;
	}
	
	@Override
	public void updatePlayers() {
		// WindSpigot - shared worker pool, main thread helps, chunks claimed dynamically
		updateTrackRanges();
		final IndexedLinkedHashSet<EntityTrackerEntry> entries = (IndexedLinkedHashSet<EntityTrackerEntry>) c;
		WorkerPool.get().run(entries.size(), 8, index -> entries.get(index).update(0));
		for (EntityPlayer player : MinecraftServer.getServer().getPlayerList().players) {
			player.playerConnection.sendQueuedPackets();
		}
	}

	// WindSpigot start - max-tracked-players
	private static final ThreadLocal<double[]> DISTANCES = ThreadLocal.withInitial(() -> new double[256]);

	/**
	 * Every 10 ticks per player (staggered), sets EntityPlayer#playerTrackRange to
	 * the box distance of its Nth nearest player, or no limit when fewer than N
	 * players are in tracking range.
	 */
	private void updateTrackRanges() {
		final int limit = WindSpigotConfig.maxTrackedPlayers;
		final java.util.List<EntityHuman> players = this.worldServer.players;
		if (limit <= 0) {
			return;
		}
		final int tick = MinecraftServer.currentTick;
		final int range = this.worldServer.spigotConfig.playerTrackingRange;
		WorkerPool.get().run(players.size(), 16, index -> {
			EntityHuman human = players.get(index);
			if (!(human instanceof EntityPlayer) || (tick + human.getId()) % 10 != 0) {
				return;
			}
			EntityPlayer viewer = (EntityPlayer) human;
			double[] dist = DISTANCES.get();
			int[] count = { 0 };
			double[][] holder = { dist };
			this.worldServer.playerMap.forEachNearby(viewer.locX, viewer.locY, viewer.locZ, range, false, other -> {
				if (other == viewer) {
					return;
				}
				double d = Math.max(Math.abs(other.locX - viewer.locX), Math.abs(other.locZ - viewer.locZ));
				if (d > range) {
					return;
				}
				if (count[0] == holder[0].length) {
					holder[0] = java.util.Arrays.copyOf(holder[0], count[0] * 2);
				}
				holder[0][count[0]++] = d;
			});
			if (holder[0] != dist) {
				DISTANCES.set(holder[0]);
			}
			viewer.playerTrackRange = count[0] <= limit ? Double.MAX_VALUE : select(holder[0], count[0], limit - 1);
		});
	}

	/** k-th smallest (0-based) of the first n values; reorders them. */
	private static double select(double[] a, int n, int k) {
		int lo = 0, hi = n - 1;
		while (lo < hi) {
			double pivot = a[(lo + hi) >>> 1];
			int i = lo, j = hi;
			while (i <= j) {
				while (a[i] < pivot) i++;
				while (a[j] > pivot) j--;
				if (i <= j) {
					double t = a[i]; a[i] = a[j]; a[j] = t;
					i++; j--;
				}
			}
			if (k <= j) {
				hi = j;
			} else if (k >= i) {
				lo = i;
			} else {
				return a[k];
			}
		}
		return a[k];
	}
	// WindSpigot end

	public static ExecutorService getExecutor() {
		return trackingThreadExecutor;
	}
}

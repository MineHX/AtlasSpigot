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
		final IndexedLinkedHashSet<EntityTrackerEntry> entries = (IndexedLinkedHashSet<EntityTrackerEntry>) c;
		WorkerPool.get().run(entries.size(), 8, index -> entries.get(index).update(0));
		for (EntityPlayer player : MinecraftServer.getServer().getPlayerList().players) {
			player.playerConnection.sendQueuedPackets();
		}
	}

	public static ExecutorService getExecutor() {
		return trackingThreadExecutor;
	}
}

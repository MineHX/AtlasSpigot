package com.windpvp.windspigot.async;

import java.io.File;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import net.minecraft.server.NBTTagCompound;

/**
 * Player data and stats files are written on one background thread, in order,
 * instead of on the main thread: with 1000 players leaving at once, ~3000
 * synchronous file writes and renames stalled the server for 30 seconds.
 *
 * The data itself is captured on the caller's thread (an NBT snapshot or a
 * string), so the write sees a consistent state. Until a write has finished,
 * {@link #pendingPlayerData} returns the snapshot, so a player who rejoins
 * right away never loads the older file.
 */
public final class PlayerDataIO {

	private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor(r -> {
		Thread t = new Thread(r, "WindSpigot Player Data IO");
		t.setDaemon(true);
		return t;
	});

	/** target .dat file path to the latest snapshot not yet on disk */
	private static final Map<String, NBTTagCompound> PENDING = new ConcurrentHashMap<>();

	private PlayerDataIO() {
	}

	public interface Write {
		void run() throws Exception;
	}

	/** Queues writing {@code data} to {@code target} via {@code write}. */
	public static void savePlayerData(File target, NBTTagCompound data, Write write) {
		final String key = target.getAbsolutePath();
		PENDING.put(key, data);
		EXECUTOR.execute(() -> {
			try {
				write.run();
			} catch (Exception e) {
				e.printStackTrace();
			} finally {
				PENDING.remove(key, data);
			}
		});
	}

	/** The snapshot for {@code target} still waiting to be written, or null. */
	public static NBTTagCompound pendingPlayerData(File target) {
		NBTTagCompound data = PENDING.get(target.getAbsolutePath());
		return data == null ? null : (NBTTagCompound) data.clone();
	}

	/** Queues any other file write (stats) behind the player data writes. */
	public static void run(Write write) {
		EXECUTOR.execute(() -> {
			try {
				write.run();
			} catch (Exception e) {
				e.printStackTrace();
			}
		});
	}

	/** Waits for every queued write (server shutdown). */
	public static void flush() {
		try {
			EXECUTOR.submit(() -> {
			}).get(60, TimeUnit.SECONDS);
		} catch (Exception e) {
			e.printStackTrace();
		}
	}
}

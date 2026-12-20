package com.windpvp.windspigot.network;

import java.util.List;
import java.util.concurrent.locks.LockSupport;

/**
 * Hands the end-of-tick network wakeups off the main thread. The main thread
 * publishes one list of tasks (each schedules a drain on one event loop) and
 * unparks this thread, which runs them. If the previous list has not been taken
 * yet, the new tasks are run on the main thread instead, so nothing is lost.
 */
public final class PacketFlusher {

	private static volatile List<Runnable> pending;
	private static final Thread THREAD;

	static {
		THREAD = new Thread(PacketFlusher::loop, "WindSpigot Packet Flusher");
		THREAD.setDaemon(true);
		THREAD.setPriority(Thread.MAX_PRIORITY);
		THREAD.start();
	}

	private PacketFlusher() {
	}

	public static void submit(List<Runnable> tasks) {
		if (pending != null) {
			runAll(tasks);
			return;
		}
		pending = tasks;
		LockSupport.unpark(THREAD);
	}

	private static void loop() {
		while (true) {
			List<Runnable> tasks = pending;
			if (tasks == null) {
				LockSupport.park();
				continue;
			}
			pending = null;
			runAll(tasks);
		}
	}

	private static void runAll(List<Runnable> tasks) {
		for (int i = 0, size = tasks.size(); i < size; i++) {
			try {
				tasks.get(i).run();
			} catch (Throwable t) {
				t.printStackTrace();
			}
		}
	}
}

package com.windpvp.windspigot.async;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.IntConsumer;

import com.windpvp.windspigot.config.WindSpigotConfig;

/**
 * One fixed pool of worker threads, sized to the cores we are given, shared by
 * every parallel phase of the tick (entity tracking, region ticking). Never a
 * thread per world or region.
 *
 * {@link #run} splits {@code count} items into chunks that threads claim from a
 * shared counter, so a slow chunk never leaves other cores idle. The calling
 * thread works too, and returns when every item is done. Workers spin briefly
 * after a job before parking, since waking a parked thread costs far more than
 * the work of a typical chunk; consecutive jobs in one tick then need no wakeups.
 *
 * Only one thread may call {@link #run} at a time (the main thread, or a region
 * owner that is the only caller in its phase).
 */
public final class WorkerPool {

	private static volatile WorkerPool instance;

	public static WorkerPool get() {
		WorkerPool pool = instance;
		if (pool == null) {
			synchronized (WorkerPool.class) {
				pool = instance;
				if (pool == null) {
					instance = pool = new WorkerPool(Math.max(0, WindSpigotConfig.workerThreads - 1));
				}
			}
		}
		return pool;
	}

	/** True on one of the pool's own threads. */
	public static boolean isWorker() {
		return Thread.currentThread() instanceof Worker;
	}

	private static final long SPIN_NANOS = 200_000L; // 0.2ms

	private final Worker[] workers;
	private volatile Job job;

	private WorkerPool(int workerCount) {
		this.workers = new Worker[workerCount];
		for (int i = 0; i < workerCount; i++) {
			Worker w = new Worker(i + 1);
			w.setName("WindSpigot Worker #" + (i + 1));
			w.setDaemon(true);
			// default priority on purpose: raised, they took cores from the main thread and
			// the tracker got slower (2-3 ms to 4-5 ms, 1,000 players on 4 cores)
			this.workers[i] = w;
			w.start();
		}
	}

	/** Threads that can run work at once, including the caller. */
	public int parallelism() {
		return this.workers.length + 1;
	}

	/**
	 * Runs {@code body} for every index in [0, count), in parallel, and returns
	 * once all are done. {@code chunk} items are claimed at a time. The body
	 * receives the index; exceptions are printed and do not stop other items.
	 */
	public void run(int count, int chunk, IntConsumer body) {
		if (count <= 0) {
			return;
		}
		if (this.workers.length == 0 || count <= chunk) {
			for (int i = 0; i < count; i++) {
				runOne(body, i);
			}
			return;
		}
		Job j = new Job(count, Math.max(1, chunk), body);
		this.job = j;
		int helpers = Math.min(this.workers.length, (count + j.chunk - 1) / j.chunk - 1);
		for (int i = 0; i < helpers; i++) {
			Worker w = this.workers[i];
			if (w.parked) {
				LockSupport.unpark(w);
			}
		}
		j.work();
		// wait for chunks still running on workers
		int spins = 0;
		while (j.done.get() < count) {
			if (++spins < 20_000) {
				Thread.onSpinWait();
			} else {
				LockSupport.parkNanos(20_000L);
			}
		}
		this.job = null;
	}

	private static void runOne(IntConsumer body, int index) {
		try {
			body.accept(index);
		} catch (Throwable t) {
			t.printStackTrace();
		}
	}

	private static final class Job {
		final int count;
		final int chunk;
		final IntConsumer body;
		final AtomicInteger next = new AtomicInteger();
		final AtomicInteger done = new AtomicInteger();

		Job(int count, int chunk, IntConsumer body) {
			this.count = count;
			this.chunk = chunk;
			this.body = body;
		}

		void work() {
			int start;
			while ((start = this.next.getAndAdd(this.chunk)) < this.count) {
				int end = Math.min(this.count, start + this.chunk);
				for (int i = start; i < end; i++) {
					runOne(this.body, i);
				}
				this.done.addAndGet(end - start);
			}
		}
	}

	private final class Worker extends Thread {
		final int id;
		volatile boolean parked;

		Worker(int id) {
			this.id = id;
		}

		@Override
		public void run() {
			Job last = null;
			while (true) {
				Job j = WorkerPool.this.job;
				if (j != null && j != last) {
					last = j;
					j.work();
					continue;
				}
				// spin a little: the next job usually comes within the same tick
				long until = System.nanoTime() + SPIN_NANOS;
				boolean found = false;
				while (System.nanoTime() < until) {
					Job k = WorkerPool.this.job;
					if (k != null && k != last) {
						found = true;
						break;
					}
					Thread.onSpinWait();
				}
				if (found) {
					continue;
				}
				this.parked = true;
				Job k = WorkerPool.this.job;
				if (k == null || k == last) {
					LockSupport.park(this);
				}
				this.parked = false;
			}
		}
	}
}

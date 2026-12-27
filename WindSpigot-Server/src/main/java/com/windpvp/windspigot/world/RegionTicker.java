package com.windpvp.windspigot.world;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Consumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.windpvp.windspigot.async.WorkerPool;
import com.windpvp.windspigot.config.WindSpigotConfig;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongIterator;
import net.minecraft.server.CancelledPacketHandleException;
import net.minecraft.server.Entity;
import net.minecraft.server.EntityHuman;
import net.minecraft.server.EntityPlayer;
import net.minecraft.server.MathHelper;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.NetworkManager;
import net.minecraft.server.Packet;
import net.minecraft.server.PacketPlayInArmAnimation;
import net.minecraft.server.PacketPlayInEntityAction;
import net.minecraft.server.PacketPlayInFlying;
import net.minecraft.server.PacketPlayInHeldItemSlot;
import net.minecraft.server.PacketPlayInUseEntity;
import net.minecraft.server.PlayerConnection;
import net.minecraft.server.World;
import net.minecraft.server.WorldServer;

/**
 * Handles players' packets and ticks on several cores (settings.parallel-regions).
 *
 * Players are grouped by the 32-block cells of the world's player map; cells that
 * touch, diagonals included, belong to the same region. Players of different regions
 * are therefore at least 32 blocks apart: out of reach of each other's hits, pushes
 * and pickups. Each region is handled by one thread at a time, so code that only
 * looks at a player's surroundings needs no locks.
 *
 * Client packets are no longer one main thread task each. They queue on their
 * connection, and the main thread runs {@link #pump} at the start of a tick and every
 * settings.packet-pump-millis in between. In a pump:
 * 1. regions run movement, attacks, swings, sprint/sneak and hotbar packets in
 *    parallel, stopping a connection at the first packet that is anything else;
 * 2. what is left runs on the main thread, in order, as before.
 *
 * What reaches outside a region (deaths, new and removed entities, chunk map moves,
 * world changes, kicks) goes through {@link ParallelWorlds#later} and runs on the main
 * thread between 1 and 2. Events still reach plugins one at a time. A crowd at one
 * spot is a single region and gains nothing from this.
 */
public final class RegionTicker {

	private static final Logger LOGGER = LogManager.getLogger();
	/** Small regions are handed out together until a batch has this many players. */
	private static final int BATCH_PLAYERS = 16;
	/** Fewer players than this are not worth waking workers for. */
	private static final int MIN_PLAYERS = 24;

	private static final ConcurrentLinkedQueue<PlayerConnection> pending = new ConcurrentLinkedQueue<>();
	private static final ConcurrentLinkedQueue<PlayerConnection> leftovers = new ConcurrentLinkedQueue<>();
	private static final Map<World, Regions> regionsByWorld = new IdentityHashMap<>();
	private static long lastPump;

	private RegionTicker() {
	}

	public static boolean enabled() {
		return WindSpigotConfig.parallelRegions;
	}

	private static boolean canRunParallel() {
		return WorkerPool.get().parallelism() > 1 && !co.aikar.timings.Timings.isTimingsEnabled();
	}

	// ---- packets ----

	/** Network threads: queue a packet for the next pump. */
	public static void enqueue(PlayerConnection connection, Packet<?> packet) {
		connection.inbound.offer(packet);
		if (connection.inboundScheduled.compareAndSet(false, true)) {
			pending.offer(connection);
		}
	}

	/** Main thread, idle between ticks. */
	public static void pumpIfDue() {
		if (nanosUntilPump() <= 0L) {
			pump();
		}
	}

	public static long nanosUntilPump() {
		return lastPump + WindSpigotConfig.packetPumpMillis * 1_000_000L - System.nanoTime();
	}

	/** Main thread: handles every queued client packet. */
	public static void pump() {
		lastPump = System.nanoTime();
		if (pending.isEmpty()) {
			return;
		}
		List<PlayerConnection> connections = new ArrayList<>();
		PlayerConnection next;
		while ((next = pending.poll()) != null) {
			next.inboundScheduled.set(false); // before draining, so a packet that arrives now is not missed
			connections.add(next);
		}

		final boolean wasBatching = NetworkManager.batchingOutbound;
		NetworkManager.batchingOutbound = true; // one flush after the pump, not one per packet
		try {
			if (connections.size() < MIN_PLAYERS || !canRunParallel()) {
				for (PlayerConnection connection : connections) {
					drain(connection, false);
				}
				return;
			}
			List<EntityPlayer> players = new ArrayList<>(connections.size());
			for (PlayerConnection connection : connections) {
				if (isInPlayerMap(connection.player)) {
					players.add(connection.player);
				} else {
					leftovers.add(connection);
				}
			}
			forEachByRegion(players, player -> {
				if (!drain(player.playerConnection, true)) {
					leftovers.add(player.playerConnection);
				}
			});
			while ((next = leftovers.poll()) != null) {
				drain(next, false);
			}
		} finally {
			NetworkManager.batchingOutbound = wasBatching;
			NetworkManager.mainThreadQueued = true;
		}
	}

	/** Runs a connection's packets in order. In parallel, stops at one that needs the main thread and returns false. */
	private static boolean drain(PlayerConnection connection, boolean parallel) {
		int handled = 0;
		try {
		while (true) {
			Packet<?> packet = connection.heldInbound;
			if (packet == null) {
				packet = connection.inbound.poll();
				if (packet == null) {
					return true;
				}
			}
			if (parallel && !isRegional(connection.player, packet)) {
				connection.heldInbound = packet;
				return false;
			}
			connection.heldInbound = null;
			handle(connection, packet);
			handled++;
		}
		} finally {
			com.windpvp.windspigot.TickPhases.PACKETS_IN.add(handled);
		}
	}

	@SuppressWarnings({ "unchecked", "rawtypes" })
	private static void handle(PlayerConnection connection, Packet packet) {
		try {
			packet.a(connection);
		} catch (CancelledPacketHandleException ignored) {
		} catch (Throwable t) {
			if (t instanceof VirtualMachineError) {
				throw t;
			}
			LOGGER.fatal("Error handling {} from {}", packet.getClass().getSimpleName(), connection.player.getName(), t);
		}
	}

	/** True if handling the packet only touches the player's own region. */
	private static boolean isRegional(EntityPlayer player, Packet<?> packet) {
		if (packet instanceof PacketPlayInFlying) {
			PacketPlayInFlying move = (PacketPlayInFlying) packet;
			if (move.g()) {
				double dx = move.a() - player.locX, dz = move.c() - player.locZ;
				if (!(dx * dx + dz * dz < 64.0D)) { // also false for NaN
					return false;
				}
			}
			return isRegional(player);
		}
		if (packet instanceof PacketPlayInUseEntity) {
			PacketPlayInUseEntity use = (PacketPlayInUseEntity) packet;
			if (use.a() != PacketPlayInUseEntity.EnumEntityUseAction.ATTACK || !isRegional(player)) {
				return false;
			}
			Entity target = use.a(player.world);
			if (target == null) {
				return true;
			}
			return target instanceof EntityPlayer && target != player && target.vehicle == null && target.passenger == null
					&& Math.abs(target.locX - player.locX) < 12.0D && Math.abs(target.locZ - player.locZ) < 12.0D;
		}
		if (packet instanceof PacketPlayInEntityAction) {
			switch (((PacketPlayInEntityAction) packet).b()) {
			case START_SNEAKING:
			case STOP_SNEAKING:
			case START_SPRINTING:
			case STOP_SPRINTING:
				return isRegional(player);
			default:
				return false;
			}
		}
		return (packet instanceof PacketPlayInArmAnimation || packet instanceof PacketPlayInHeldItemSlot)
				&& isRegional(player);
	}

	/** True if ticking this player, or handling its movement, only touches its own region. */
	private static boolean isRegional(EntityPlayer player) {
		if (player.dead || player.vehicle != null || player.passenger != null || player.isSleeping()
				|| player.viewingCredits || player.C() != player || !player.potions.isEmpty() || player.bS()
				|| player.activeContainer != player.defaultContainer || player.playerInteractManager.isDigging()) {
			return false;
		}
		// teleported since the player map last saw it: its region is not where it is
		// Regions have an empty cell between them. Staying this close to its own cell keeps a
		// player out of the chunks another region may use, even after one more move (< 8 blocks).
		double cellX = player.playerMapX * 32.0D, cellZ = player.playerMapZ * 32.0D;
		if (!(player.locX >= cellX - 4.0D && player.locX <= cellX + 36.0D && player.locZ >= cellZ - 4.0D
				&& player.locZ <= cellZ + 36.0D)) {
			return false;
		}
		// nothing here may load or generate a chunk
		int minX = MathHelper.floor(player.locX - 13.0D) >> 4, maxX = MathHelper.floor(player.locX + 13.0D) >> 4;
		int minZ = MathHelper.floor(player.locZ - 13.0D) >> 4, maxZ = MathHelper.floor(player.locZ + 13.0D) >> 4;
		for (int x = minX; x <= maxX; x++) {
			for (int z = minZ; z <= maxZ; z++) {
				if (player.world.getChunkIfLoaded(x, z) == null) {
					return false;
				}
			}
		}
		return true;
	}

	private static boolean isInPlayerMap(EntityPlayer player) {
		return player.valid && !player.dead && player.world != null && player.world.playerMap.cells()
				.contains(me.rastrian.dev.PlayerMap.xzToKey(player.playerMapX, player.playerMapZ));
	}

	// ---- player ticks ----

	/**
	 * Main thread, start of a world's entity ticks: ticks the players that can be ticked
	 * by region. They are marked, and the ordinary loop skips them this tick.
	 */
	public static void tickPlayers(WorldServer world) {
		if (!enabled() || world.players.size() < MIN_PLAYERS || ParallelWorlds.isActive() || !canRunParallel()) {
			return;
		}
		List<EntityPlayer> players = new ArrayList<>(world.players.size());
		for (EntityHuman human : world.players) {
			if (human instanceof EntityPlayer && ((EntityPlayer) human).playerConnection != null
					&& isInPlayerMap((EntityPlayer) human)) {
				players.add((EntityPlayer) human);
			}
		}
		final int tick = MinecraftServer.currentTick;
		forEachByRegion(players, player -> {
			if (!isRegional(player)) {
				return;
			}
			player.regionTick = tick;
			try {
				world.g(player);
			} catch (Throwable t) {
				LOGGER.error("Error ticking player " + player.getName(), t);
			}
		});
	}

	// ---- regions ----

	/** Runs the body for each player, in parallel; players of one region on one thread, in list order. */
	private static void forEachByRegion(List<EntityPlayer> players, Consumer<EntityPlayer> body) {
		// number the regions over all worlds
		Map<World, Regions> current = new IdentityHashMap<>();
		int total = 0;
		int[] region = new int[players.size()];
		World lastWorld = null;
		Regions last = null;
		for (int i = 0; i < region.length; i++) {
			EntityPlayer player = players.get(i);
			if (player.world != lastWorld) {
				lastWorld = player.world;
				last = current.get(lastWorld);
				if (last == null) {
					last = regionsByWorld.get(lastWorld);
					if (last == null) {
						regionsByWorld.put(lastWorld, last = new Regions());
					}
					last.update(lastWorld.playerMap);
					last.offset = total;
					total += last.count;
					current.put(lastWorld, last);
				}
			}
			region[i] = last.offset + last.of(player);
		}

		// counting sort by region
		int[] start = new int[total + 1];
		for (int r : region) {
			start[r + 1]++;
		}
		for (int r = 0; r < total; r++) {
			start[r + 1] += start[r];
		}
		final EntityPlayer[] sorted = new EntityPlayer[region.length];
		int[] at = start.clone();
		for (int i = 0; i < region.length; i++) {
			sorted[at[region[i]]++] = players.get(i);
		}

		// whole regions into batches, big ones first so none is left running alone at the end
		List<int[]> batches = new ArrayList<>();
		int from = 0;
		for (int r = 0; r < total; r++) {
			if (start[r + 1] - from >= BATCH_PLAYERS || (r == total - 1 && start[r + 1] > from)) {
				batches.add(new int[] { from, start[r + 1] });
				from = start[r + 1];
			}
		}
		batches.sort((a, b) -> Integer.compare(b[1] - b[0], a[1] - a[0]));
		ParallelWorlds.runRegions(batches.size(), b -> {
			int[] range = batches.get(b);
			for (int i = range[0]; i < range[1]; i++) {
				body.accept(sorted[i]);
			}
		});
	}

	/** Forget a world that is being unloaded. */
	public static void forget(World world) {
		regionsByWorld.remove(world);
	}

	/** The regions of one world: connected groups of occupied player map cells. */
	private static final class Regions {
		private final Long2IntOpenHashMap regionOfCell = new Long2IntOpenHashMap();
		private int version = -1;
		private int count;
		private int offset;

		int of(EntityPlayer player) {
			return this.regionOfCell.get(me.rastrian.dev.PlayerMap.xzToKey(player.playerMapX, player.playerMapZ));
		}

		void update(me.rastrian.dev.PlayerMap map) {
			if (map.cellVersion() == this.version) {
				return; // no cell became occupied or empty since
			}
			this.version = map.cellVersion();
			this.regionOfCell.clear();
			this.regionOfCell.defaultReturnValue(-1);
			this.count = 0;
			LongArrayList open = new LongArrayList();
			for (LongIterator it = map.cells().iterator(); it.hasNext();) {
				long first = it.nextLong();
				if (this.regionOfCell.containsKey(first)) {
					continue;
				}
				int id = this.count++;
				this.regionOfCell.put(first, id);
				open.add(first);
				while (!open.isEmpty()) {
					long cell = open.removeLong(open.size() - 1);
					int x = me.rastrian.dev.PlayerMap.keyX(cell), z = me.rastrian.dev.PlayerMap.keyZ(cell);
					for (int dx = -1; dx <= 1; dx++) {
						for (int dz = -1; dz <= 1; dz++) {
							long near = me.rastrian.dev.PlayerMap.xzToKey(x + dx, z + dz);
							if (map.cells().contains(near) && !this.regionOfCell.containsKey(near)) {
								this.regionOfCell.put(near, id);
								open.add(near);
							}
						}
					}
				}
			}
		}
	}
}

package net.minecraft.server;

import java.io.IOException;
import java.net.InetAddress;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.google.common.collect.Lists;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.velocitypowered.natives.util.Natives; // Paper
import com.windpvp.windspigot.protocol.MinecraftPipeline;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelOption;
import io.netty.channel.DefaultEventLoopGroup;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.ServerChannel;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.epoll.EpollEventLoopGroup;
import io.netty.channel.epoll.EpollServerSocketChannel;
import io.netty.channel.kqueue.KQueueEventLoopGroup;
import io.netty.channel.kqueue.KQueueServerSocketChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.util.concurrent.GenericFutureListener;

public class ServerConnection {

	public enum EventGroupType {
		EPOLL, KQUEUE, NIO
	}

	private static final WriteBufferWaterMark SERVER_WRITE_MARK = new WriteBufferWaterMark(1 << 20, 1 << 21);

	private static final Logger LOGGER = LogManager.getLogger();

	private final EventGroupType eventGroupType;

	public static LazyInitVar<EventLoopGroup> a, b; // a = boss, b = worker

	public static final LazyInitVar<DefaultEventLoopGroup> c = new LazyInitVar<>(() -> new DefaultEventLoopGroup(0,
			(new ThreadFactoryBuilder()).setNameFormat("Netty Local Server IO #%d").setDaemon(true).build()));

	public final MinecraftServer server;
	public volatile boolean started;

	private final List<ChannelFuture> g = Collections.synchronizedList(Lists.newArrayList());

	public List<ChannelFuture> getListeningChannels() {
		return this.g;
	} // OBFHELPER

	private final List<NetworkManager> h = Collections.synchronizedList(Lists.newArrayList());

	public List<NetworkManager> getConnectedChannels() {
		return this.h;
	} // OBFHELPER

	// Paper start - prevent blocking on adding a new network manager while the
	// server is ticking
	public final java.util.Queue<NetworkManager> pending = new java.util.concurrent.ConcurrentLinkedQueue<>();

	private void addPending() {
		NetworkManager manager;
		while ((manager = pending.poll()) != null) {
			this.getConnectedChannels().add(manager);
		}
	}
	// Paper end

	public ServerConnection(MinecraftServer server) {
		this.server = server;
		this.started = true;
		this.eventGroupType = server.getTransport();
	}

	public void a(InetAddress ip, int port) throws IOException {
		synchronized (this.getListeningChannels()) {
			Class<? extends ServerChannel> channel = null;
			// WindSpigot - honor spigot.yml netty-threads (each extra loop is another wakeup per flush)
			final int workerThreadCount = Integer.getInteger("io.netty.eventLoopThreads", Runtime.getRuntime().availableProcessors());

			LOGGER.info("Finding best event group type using fall-through");
			if (eventGroupType == EventGroupType.EPOLL) {
				a = new LazyInitVar<>(() -> new EpollEventLoopGroup(2));
				b = new LazyInitVar<>(() -> new EpollEventLoopGroup(workerThreadCount));

				channel = EpollServerSocketChannel.class;

				LOGGER.info("Using epoll");
			} else if (eventGroupType == EventGroupType.KQUEUE) {
				a = new LazyInitVar<>(() -> new KQueueEventLoopGroup(2));
				b = new LazyInitVar<>(() -> new KQueueEventLoopGroup(workerThreadCount));

				channel = KQueueServerSocketChannel.class;

				LOGGER.info("Using kqueue");
			} else {
				a = new LazyInitVar<>(() -> new NioEventLoopGroup(2));
				b = new LazyInitVar<>(() -> new NioEventLoopGroup(workerThreadCount));

				channel = NioServerSocketChannel.class;

				LOGGER.info("Using NIO");
			}

			// Paper start - indicate Velocity natives in use
			LOGGER.info("WindSpigot: Using " + Natives.compress.getLoadedVariant() + " compression from Velocity.");
			LOGGER.info("WindSpigot: Using " + Natives.cipher.getLoadedVariant() + " cipher from Velocity.");
			// Paper end

			this.getListeningChannels()
					.add(((new ServerBootstrap().channel(channel))
							.option(ChannelOption.SO_BACKLOG, 1024) // WindSpigot - join bursts overflowed the default
							.childOption(ChannelOption.WRITE_BUFFER_WATER_MARK, SERVER_WRITE_MARK)
							.childHandler(new MinecraftPipeline(this)).group(a.get(), b.get()).localAddress(ip, port))
									.bind().syncUninterruptibly());
		}
	}

	public void stopServer() throws InterruptedException {
		this.started = false;
		LOGGER.info("Shutting down event loops");
		for (ChannelFuture channelfuture : this.getListeningChannels()) {
			try {
				channelfuture.channel().close().sync();
			} finally {
				a.get().shutdownGracefully();
				b.get().shutdownGracefully();
				c.get().shutdownGracefully();
			}
		}

	}

	// WindSpigot - main thread time per tick for handling disconnects, after the first few
	private static final long DISCONNECT_BUDGET_NANOS = 10_000_000L;
	private static final int MIN_DISCONNECTS_PER_TICK = 5;

	public void c() {
		synchronized (this.getConnectedChannels()) {
			// Spigot Start
			this.addPending(); // Paper
			// This prevents players from 'gaming' the server, and strategically relogging
			// to increase their position in the tick order
			if (org.spigotmc.SpigotConfig.playerShuffle > 0
					&& MinecraftServer.currentTick % org.spigotmc.SpigotConfig.playerShuffle == 0) {
				Collections.shuffle(this.h);
			}
			// Spigot End
			Iterator<NetworkManager> iterator = this.h.iterator();
			// WindSpigot - spread mass disconnects (proxy restart, everyone leaving at
			// once) over several ticks instead of doing them all in one
			// The count cap alone is not enough: on a busy machine 50 of them took 100-200 ms.
			long disconnectNanos = 0L;
			int disconnectsDone = 0;
			int disconnectsLeft = com.windpvp.windspigot.config.WindSpigotConfig.maxDisconnectsPerTick > 0
					? com.windpvp.windspigot.config.WindSpigotConfig.maxDisconnectsPerTick : Integer.MAX_VALUE;

			while (iterator.hasNext()) {
				final NetworkManager networkmanager = iterator.next();

				if (!networkmanager.h()) {
					if (!networkmanager.isConnected()) {
						// Spigot Start
						// Fix a race condition where a NetworkManager could be unregistered just before
						// connection.
						if (networkmanager.preparing) {
							continue;
						}
						// Spigot End
						if (disconnectsLeft <= 0 || (com.windpvp.windspigot.config.WindSpigotConfig.maxDisconnectsPerTick > 0
								&& disconnectsDone >= MIN_DISCONNECTS_PER_TICK && disconnectNanos >= DISCONNECT_BUDGET_NANOS)) {
							continue; // next tick
						}
						disconnectsLeft--;
						disconnectsDone++;
						long disconnectStart = System.nanoTime();
						iterator.remove();
						networkmanager.l();
						disconnectNanos += System.nanoTime() - disconnectStart;
					} else {
						try {
							networkmanager.tick();
						} catch (Exception exception) {
							if (networkmanager.c()) {
								CrashReport crashreport = CrashReport.a(exception, "Ticking memory connection");
								CrashReportSystemDetails crashreportsystemdetails = crashreport.a("Ticking connection");

								crashreportsystemdetails.a("Connection", networkmanager::toString);
								throw new ReportedException(crashreport);
							}

							ServerConnection.LOGGER.warn(
									"Failed to handle packet for " + networkmanager.getSocketAddress(), exception);
							final ChatComponentText chatcomponenttext = new ChatComponentText("Internal server error");

							networkmanager.a(new PacketPlayOutKickDisconnect(chatcomponenttext),
									(GenericFutureListener) future -> networkmanager.close(chatcomponenttext),
									new GenericFutureListener[0]);
							networkmanager.k();
						}
					}
				}
			}

		}
		this.server.getPlayerList().flushTabAdditions(); // WindSpigot
		this.server.getPlayerList().flushTabRemovals(); // WindSpigot
	}

	public MinecraftServer d() {
		return this.server;
	}
}

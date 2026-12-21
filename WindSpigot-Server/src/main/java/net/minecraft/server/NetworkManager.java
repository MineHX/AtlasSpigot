package net.minecraft.server;

import java.net.SocketAddress;
import java.util.Iterator;
import java.util.Queue;

import org.apache.commons.lang3.ArrayUtils;
import org.apache.commons.lang3.Validate;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.Marker;
import org.apache.logging.log4j.MarkerManager;
import org.bukkit.Bukkit;
import org.bukkit.craftbukkit.entity.CraftPlayer;

import com.google.common.collect.Queues;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.velocitypowered.natives.compression.VelocityCompressor; // Paper
import com.velocitypowered.natives.util.Natives; // Paper
import com.windpvp.windspigot.WindSpigot;
import com.windpvp.windspigot.config.WindSpigotConfig;
import com.windpvp.windspigot.exception.ExploitException;

import com.falchus.spigot.optimizations.FastNetworkManager;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.DefaultEventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.epoll.EpollEventLoopGroup;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalServerChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.handler.codec.DecoderException;
import io.netty.handler.timeout.TimeoutException;
import io.netty.util.AttributeKey;
import io.netty.util.concurrent.AbstractEventExecutor;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.GenericFutureListener;
import me.elier.minecraft.util.CryptException;

public class NetworkManager extends SimpleChannelInboundHandler<Packet> {

	private static final Logger LOGGER = LogManager.getLogger();
	public static final Marker ROOT_MARKER = MarkerManager.getMarker("NETWORK");
	public static final Marker PACKET_MARKER = MarkerManager.getMarker("NETWORK_PACKETS", NetworkManager.ROOT_MARKER);
	public static final AttributeKey<EnumProtocol> ATTRIBUTE_PROTOCOL = AttributeKey.valueOf("protocol");
	public static final AttributeKey<EnumProtocol> c = ATTRIBUTE_PROTOCOL;
	// Nacho start - gave LazyInitVars a type
	public static final LazyInitVar<NioEventLoopGroup> NETWORK_WORKER_GROUP = new LazyInitVar<>(
			() -> new NioEventLoopGroup(0,
					(new ThreadFactoryBuilder()).setNameFormat("Netty Client IO #%d").setDaemon(true).build()));
	public static final LazyInitVar<EpollEventLoopGroup> NETWORK_EPOLL_WORKER_GROUP = new LazyInitVar<>(
			() -> new EpollEventLoopGroup(0,
					(new ThreadFactoryBuilder()).setNameFormat("Netty Epoll Client IO #%d").setDaemon(true).build()));
	public static final LazyInitVar<DefaultEventLoopGroup> LOCAL_WORKER_GROUP = new LazyInitVar<>(
			() -> new DefaultEventLoopGroup(0,
					(new ThreadFactoryBuilder()).setNameFormat("Netty Local Client IO #%d").setDaemon(true).build()));
	// Nacho end

	public final FastNetworkManager fastNetworkManager; // FalchusSpigot
	private final EnumProtocolDirection h;
	private final Queue<NetworkManager.QueuedPacket> i = Queues.newConcurrentLinkedQueue();
	public Channel channel;
	// Spigot Start // PAIL
	public SocketAddress l;
	public java.util.UUID spoofedUUID;
	public com.mojang.authlib.properties.Property[] spoofedProfile;
	public boolean preparing = true;
	// Spigot End
	private PacketListener m;
	private IChatBaseComponent n;
	private boolean o;

	public boolean isEncrypted() {
		return this.o;
	} // Nacho - OBFHELPER

	private boolean p;

	public boolean isDisconnectionHandled() {
		return this.p;
	} // Nacho - OBFHELPER

	public void setDisconnectionHandled(boolean handled) {
		this.p = handled;
	} // Nacho - OBFHELPER

	public NetworkManager(EnumProtocolDirection enumprotocoldirection) {
		this.fastNetworkManager = new FastNetworkManager(this); // FalchusSpigot
		this.h = enumprotocoldirection;
	}

	@Override
	public void channelActive(ChannelHandlerContext channelhandlercontext) throws Exception {
		super.channelActive(channelhandlercontext);
		this.channel = channelhandlercontext.channel();
		this.l = this.channel.remoteAddress();
		// Spigot Start
		this.preparing = false;
		// Spigot End

		try {
			this.setProtocol(EnumProtocol.HANDSHAKING);
		} catch (Throwable throwable) {
			NetworkManager.LOGGER.fatal(throwable);
		}

	}

	public void setProtocol(EnumProtocol protocol) {
		a(protocol);
	}

	public void a(EnumProtocol protocol) {
		this.channel.attr(NetworkManager.ATTRIBUTE_PROTOCOL).set(protocol);
		this.protocolCache = protocol; // WindSpigot
		this.channel.config().setAutoRead(true);
	}

	@Override
	public void channelInactive(ChannelHandlerContext channelhandlercontext) throws Exception {
		this.close(new ChatMessage("disconnect.endOfStream"));
	}

	@Override
	public void exceptionCaught(ChannelHandlerContext channelhandlercontext, Throwable throwable) throws Exception {
		ChatMessage chatmessage;

		if (throwable instanceof DecoderException) {
			DecoderException decoderException = ((DecoderException) throwable);
			if (decoderException.getCause() instanceof ExploitException) {
				Bukkit.getLogger().warning("Server crash detected...");
				if (this.getPacketListener() != null && this.getPacketListener() instanceof PlayerConnection) {
					PlayerConnection playerConnection = (PlayerConnection) this.getPacketListener();
					CraftPlayer player = playerConnection.getPlayer();
					if (player != null) {
						Bukkit.getLogger().warning(
								player.getName() + " has tried to crash the server... " + decoderException.getCause());
					}
				}
			}
		}

		if (throwable instanceof TimeoutException) {
			chatmessage = new ChatMessage("disconnect.timeout");
		} else {
			chatmessage = new ChatMessage("disconnect.genericReason", "Internal Exception: " + throwable);
		}

		this.close(chatmessage);
//        if (MinecraftServer.getServer().isDebugging()) throwable.printStackTrace(); // Spigot
	}

	protected void a(ChannelHandlerContext ctx, Packet packet) throws Exception {
		if (this.channel.isOpen()) {
			if (this.m instanceof PlayerConnection) {
				try {
					for (com.windpvp.windspigot.protocol.PacketListener packetListener : WindSpigot.getInstance()
							.getPacketListenerArray()) {
						if (!packetListener.onReceivedPacket((PlayerConnection) this.m, packet)) {
							return;
						}
					}
				} catch (Exception e) {
					e.printStackTrace();
				}
			}
			try {
				packet.a(this.m);// packet.handle(PlayerConnection)
			} catch (CancelledPacketHandleException cancelledpackethandleexception) {
				;
			}
		}
	}

	public void a(PacketListener packetlistener) {
		Validate.notNull(packetlistener, "packetListener");
//        NetworkManager.g.debug("Set listener of {} to {}", new Object[] { this, packetlistener});
		this.m = packetlistener;
	}
	
	// sendPacket
	// WindSpigot start - outbound packet batching
	//
	// Sending a packet from a non-network thread used to cost one event-loop
	// task, one writeAndFlush (a socket write syscall) and often a selector
	// wakeup, per packet. With 300 fighting players that is tens of thousands of
	// tasks per tick and was ~85% of the main thread's time. Play packets sent
	// off the event loop now go into this queue; one task per connection writes
	// everything queued and flushes once. During a server tick the queue is only
	// flushed at fixed points (see MinecraftServer#flushOutboundPackets), outside
	// a tick it is flushed right away.
	// a Packet, or a QueuedPacket when it carries listeners (no wrapper allocation per packet)
	private final com.windpvp.windspigot.async.MpscLinkedQueue<Object> outbound = new com.windpvp.windspigot.async.MpscLinkedQueue<>(); // wait-free offer

	// Backpressure: packets queued but not yet written. When a client (or the
	// network threads) can't keep up, packets that are safe to lose are dropped
	// instead of piling up on the heap: in a 1000-player crowd that backlog
	// filled a 4 GB heap and stalled the server for 15+ seconds.
	private final java.util.concurrent.atomic.AtomicInteger outboundCount = new java.util.concurrent.atomic.AtomicInteger();
	public static final java.util.concurrent.atomic.LongAdder droppedPackets = new java.util.concurrent.atomic.LongAdder();

	/** Sounds, particles and swing animations: losing one never desyncs the client. */
	private static boolean isDroppable(Packet<?> packet) {
		return packet instanceof PacketPlayOutNamedSoundEffect || packet instanceof PacketPlayOutWorldParticles
				|| packet instanceof PacketPlayOutAnimation || packet instanceof PacketPlayOutWorldEvent;
	}

	/** False if the packet was dropped because this connection is backed up. */
	private boolean admit(Packet<?> packet) {
		if (isDroppable(packet) && this.isBackedUp()) {
			droppedPackets.increment();
			return false;
		}
		this.outboundCount.incrementAndGet();
		return true;
	}

	private Object pollOutbound() {
		Object polled = this.outbound.poll();
		if (polled != null) {
			this.outboundCount.decrementAndGet();
		}
		return polled;
	}

	/**
	 * WindSpigot - this connection has more queued than it can send: its socket
	 * buffer is over netty's high water mark, or the queue is long.
	 */
	public boolean isBackedUp() {
		Channel ch = this.channel;
		return this.outboundCount.get() > OUTBOUND_BACKED_UP || (ch != null && !ch.isWritable());
	}

	private static final int OUTBOUND_BACKED_UP = 1024;

	/** Total packets waiting in all outbound queues (debug metric). */
	public int outboundBacklog() {
		return this.outboundCount.get();
	}
	private final java.util.concurrent.atomic.AtomicBoolean flushScheduled = new java.util.concurrent.atomic.AtomicBoolean();
	private final Runnable drainOutboundTask = this::drainOutbound;

	/** True while the main thread is inside a tick: queued packets wait for a flush point. */
	public static volatile boolean batchingOutbound = false;

	/** The server thread: it never flushes per packet (see {@link #afterQueue}). */
	public static volatile Thread mainThread;
	/** Set when the main thread queued packets outside a tick; cleared by the next flush. */
	public static volatile boolean mainThreadQueued;

	/**
	 * After a packet is queued: during a tick nothing (the tick flushes); on the
	 * main thread outside a tick (handling client packets) only remember it, the
	 * server flushes when it goes idle or starts the next tick; on any other
	 * thread flush now.
	 */
	private void afterQueue() {
		if (batchingOutbound) {
			return;
		}
		if (Thread.currentThread() == mainThread) {
			mainThreadQueued = true;
			return;
		}
		this.flushOutbound();
	}

	/** Mirror of the channel's protocol attribute, read on every packet send without an attribute-map search. */
	private volatile EnumProtocol protocolCache;

	private boolean queueOutbound(Packet<?> packet, GenericFutureListener<? extends Future<? super Void>>[] listeners) {
		Channel ch = this.channel;
		if (ch == null || this.protocolCache != EnumProtocol.PLAY || ch.eventLoop().inEventLoop()
				|| EnumProtocol.getProtocolForPacket(packet) != EnumProtocol.PLAY) {
			return false;
		}
		if (!this.admit(packet)) {
			return true;
		}
		this.outbound.offer(listeners == null || listeners.length == 0 ? packet : new QueuedPacket(packet, listeners));
		this.afterQueue();
		return true;
	}

	/**
	 * Queues a play packet from any thread (the entity tracker threads use this),
	 * to be sent at the next flush point.
	 */
	public void queueBatched(Packet<?> packet) {
		Channel ch = this.channel;
		if (ch == null || !this.isConnected()) {
			return;
		}
		if (this.protocolCache != EnumProtocol.PLAY) {
			this.handle(packet);
			return;
		}
		if (!this.admit(packet)) {
			return;
		}
		this.outbound.offer(packet);
		this.afterQueue();
	}

	/**
	 * Claims this connection's pending flush for a caller that will run
	 * {@link #drainOutboundOnEventLoop()} on its event loop. False if there is
	 * nothing to send or a flush is already scheduled.
	 */
	public boolean claimFlush() {
		return this.channel != null && !this.outbound.isEmpty() && this.flushScheduled.compareAndSet(false, true);
	}

	/** Must run on this connection's event loop after a successful {@link #claimFlush()}. */
	public void drainOutboundOnEventLoop() {
		this.drainOutbound();
	}

	/** Schedules one network-thread task that writes all queued packets and flushes once. */
	public void flushOutbound() {
		if (!this.outbound.isEmpty() && this.flushScheduled.compareAndSet(false, true)) {
			Channel ch = this.channel;
			if (ch == null) {
				this.flushScheduled.set(false);
				return;
			}
			ch.eventLoop().execute(this.drainOutboundTask);
		}
	}

	private void drainOutbound() {
		this.flushScheduled.set(false);
		Channel ch = this.channel;
		if (!ch.isActive()) {
			while (this.pollOutbound() != null) {
			}
			return;
		}
		if (WindSpigotConfig.batchPacketEncoding) {
			this.drainOutboundBatched(ch);
			return;
		}
		Object polled;
		boolean wrote = false;
		while ((polled = this.pollOutbound()) != null) {
			QueuedPacket queued = polled instanceof QueuedPacket ? (QueuedPacket) polled : null;
			if (queued == null) {
				ch.write(polled, ch.voidPromise());
			} else {
				ChannelFuture future = ch.write(queued.a);
				future.addListeners(queued.b);
				future.addListener(ChannelFutureListener.FIRE_EXCEPTION_ON_FAILURE);
			}
			wrote = true;
		}
		if (wrote) {
			ch.flush();
		}
	}
	/**
	 * Encodes every queued packet (id, data, compression, length prefix) into
	 * one buffer and writes it below the prepender, so the socket gets one large
	 * buffer instead of two or three tiny ones per packet. Encryption, if any,
	 * still applies. Packets that carry listeners go through the normal
	 * pipeline, in order.
	 */
	/**
	 * Set on a network thread while it drains a group of connections (see
	 * {@link #drainGroup}): packet instance to its encoded id + data.
	 */
	private static final io.netty.util.concurrent.FastThreadLocal<java.util.IdentityHashMap<Packet<?>, io.netty.buffer.ByteBuf>> ENCODE_CACHE = new io.netty.util.concurrent.FastThreadLocal<java.util.IdentityHashMap<Packet<?>, io.netty.buffer.ByteBuf>>() {
		@Override
		protected java.util.IdentityHashMap<Packet<?>, io.netty.buffer.ByteBuf> initialValue() {
			return new java.util.IdentityHashMap<>();
		}
	};

	/** Runs on one event loop: drains each connection, sharing encoded packets between them. */
	public static void drainGroup(java.util.List<NetworkManager> group) {
		java.util.IdentityHashMap<Packet<?>, io.netty.buffer.ByteBuf> cache = ENCODE_CACHE.get();
		try {
			for (int n = 0, size = group.size(); n < size; n++) {
				NetworkManager nm = group.get(n);
				nm.sharedEncodeCacheLocal = cache;
				try {
					nm.drainOutbound();
				} catch (Throwable t) {
					LOGGER.warn("Failed to flush packets", t);
				} finally {
					nm.sharedEncodeCacheLocal = null;
				}
			}
		} finally {
			for (io.netty.buffer.ByteBuf buf : cache.values()) {
				buf.release();
			}
			cache.clear();
		}
	}

	private java.util.IdentityHashMap<Packet<?>, io.netty.buffer.ByteBuf> sharedEncodeCacheLocal;

	private void drainOutboundBatched(Channel ch) {
		java.util.IdentityHashMap<Packet<?>, io.netty.buffer.ByteBuf> sharedEncodeCache = this.sharedEncodeCacheLocal;
		io.netty.channel.ChannelPipeline pipeline = ch.pipeline();
		ChannelHandlerContext below = pipeline.context("prepender");
		ChannelHandlerContext compressCtx = pipeline.context("compress");
		PacketCompressor compressor = compressCtx == null ? null : (PacketCompressor) compressCtx.handler();
		EnumProtocol protocol = ch.attr(ATTRIBUTE_PROTOCOL).get();
		if (below == null || protocol != EnumProtocol.PLAY) {
			Object polled;
			while ((polled = this.pollOutbound()) != null) {
				QueuedPacket queued = polled instanceof QueuedPacket ? (QueuedPacket) polled : null;
				ChannelFuture future = ch.write(queued == null ? polled : queued.a);
				if (queued != null) {
					future.addListeners(queued.b);
				}
				future.addListener(ChannelFutureListener.FIRE_EXCEPTION_ON_FAILURE);
			}
			ch.flush();
			return;
		}

		final boolean congested = !ch.isWritable(); // WindSpigot - socket buffer above netty's high water mark
		io.netty.buffer.ByteBufAllocator alloc = ch.alloc();
		io.netty.buffer.ByteBuf batch = null;
		io.netty.buffer.ByteBuf body = alloc.directBuffer(256);
		PacketDataSerializer serializer = new PacketDataSerializer(body);
		boolean wrote = false;
		try {
			Object polled;
			while ((polled = this.pollOutbound()) != null) {
				if (polled instanceof QueuedPacket) {
					QueuedPacket queued = (QueuedPacket) polled;
					// keep order: send what is batched so far, then this packet normally
					if (batch != null) {
						below.write(batch, ch.voidPromise());
						batch = null;
					}
					ChannelFuture future = ch.write(queued.a);
					future.addListeners(queued.b);
					future.addListener(ChannelFutureListener.FIRE_EXCEPTION_ON_FAILURE);
					wrote = true;
					continue;
				}
				Packet<?> packet = (Packet<?>) polled;
				if (congested && isDroppable(packet)) {
					droppedPackets.increment(); // the client is not reading fast enough
					continue;
				}
				io.netty.buffer.ByteBuf src = sharedEncodeCache == null ? null : sharedEncodeCache.get(packet);
				if (src == null) {
					Integer id = protocol.a(EnumProtocolDirection.CLIENTBOUND, packet);
					if (id == null) {
						continue;
					}
					// a packet sent to several players on this network thread is encoded once
					io.netty.buffer.ByteBuf target = sharedEncodeCache == null ? body.clear() : alloc.directBuffer(64);
					try {
						PacketDataSerializer out = target == body ? serializer : new PacketDataSerializer(target);
						out.b(id);
						packet.b(out);
					} catch (Throwable t) {
						if (target != body) {
							target.release();
						}
						LOGGER.warn("Could not encode {}", packet.getClass().getSimpleName(), t);
						continue;
					}
					if (target != body) {
						sharedEncodeCache.put(packet, target);
					}
					src = target;
				}
				int len = src.readableBytes();
				if (batch == null) {
					batch = alloc.directBuffer(Math.max(4096, len + 8));
				}
				if (compressor != null && len < compressor.getThreshold()) {
					// below the threshold: [length][0 = uncompressed][id + data], no temp buffer
					PacketPrepender.writeVarInt(batch, len + 1);
					batch.writeByte(0);
					batch.writeBytes(src, src.readerIndex(), len);
				} else if (compressor != null) {
					io.netty.buffer.ByteBuf framed;
					try {
						framed = compressor.compressFrame(compressCtx, src.duplicate());
					} catch (Exception e) {
						LOGGER.warn("Could not compress {}", packet.getClass().getSimpleName(), e);
						continue;
					}
					PacketPrepender.writeVarInt(batch, framed.readableBytes());
					batch.writeBytes(framed);
					framed.release();
				} else {
					PacketPrepender.writeVarInt(batch, len);
					batch.writeBytes(src, src.readerIndex(), len);
				}
				wrote = true;
			}
			if (batch != null) {
				below.write(batch, ch.voidPromise());
				batch = null;
			}
		} finally {
			body.release();
			if (batch != null) {
				batch.release();
			}
		}
		if (wrote) {
			ch.flush();
		}
	}
	// WindSpigot end

	public void handle(Packet packet) {
		if (this.isConnected()) {
			this.sendPacketQueue();
			// FalchusSpigot start - async kb
			// based on https://github.com/Argarian-Network/NachoSpigot/tree/async-kb-hit
			if (WindSpigotConfig.asyncKnockback && (packet instanceof PacketPlayOutEntityVelocity || packet instanceof PacketPlayOutPosition)) {
				fastNetworkManager.writePacketLazily(packet, true);
				return;
			}
	        // FalchusSpigot end
			if (this.queueOutbound(packet, null)) {
				return; // WindSpigot - outbound packet batching
			}
			this.dispatchPacket(packet, null);
		} else {
			// FalchusSpigot - remove unnecessary locks for packets (the packet queue is already thread safe)
			this.i.add(new NetworkManager.QueuedPacket(packet));
		}

	}

	// sendPacket
	public void a(Packet packet, GenericFutureListener<? extends Future<? super Void>> listener,
			GenericFutureListener<? extends Future<? super Void>>... listeners) {
		if (this.isConnected()) {
			this.sendPacketQueue();
			GenericFutureListener<? extends Future<? super Void>>[] all = ArrayUtils.insert(0, listeners, listener);
			if (this.queueOutbound(packet, all)) {
				return; // WindSpigot - outbound packet batching (same queue keeps packet order)
			}
			this.dispatchPacket(packet, all);
		} else {
			// FalchusSpigot - remove unnecessary locks for packets (the packet queue is already thread safe)
			this.i.add(new NetworkManager.QueuedPacket(packet, ArrayUtils.insert(0, listeners, listener)));
		}

	}

	// Paper / Nacho start
	public EntityPlayer getPlayer() {
		if (getPacketListener() instanceof PlayerConnection) {
			return ((PlayerConnection) getPacketListener()).player;
		} else {
			return null;
		}
	}
	// Paper / Nacho end

	public void dispatchPacket(final Packet<?> packet,
			final GenericFutureListener<? extends Future<? super Void>>[] listeners) {
		final EnumProtocol enumprotocol = EnumProtocol.getProtocolForPacket(packet);
		final EnumProtocol enumprotocol1 = this.channel.attr(NetworkManager.ATTRIBUTE_PROTOCOL).get();
		// WindSpigot - no setAutoRead(false) here on a protocol change. Called off the
		// event loop it raced with setProtocol's setAutoRead(true), and netty could end
		// up never reading the connection again: "Timed out" 30 seconds after login.
		if (this.channel.eventLoop().inEventLoop()) {
			if (enumprotocol != enumprotocol1) {
				this.setProtocol(enumprotocol);
			}
			ChannelFuture channelfuture = this.channel.writeAndFlush(packet);
			if (listeners != null) {
				channelfuture.addListeners(listeners);
			}
			channelfuture.addListener(ChannelFutureListener.FIRE_EXCEPTION_ON_FAILURE);
		} else {
			this.channel.eventLoop().execute(new Runnable() {
                @Override
                public void run() {
                    if (enumprotocol != enumprotocol1) {
                        NetworkManager.this.setProtocol(enumprotocol);
                    }
                    try {
                        ChannelFuture channelfuture = NetworkManager.this.channel.writeAndFlush(packet);
                        if (listeners != null) {
                            channelfuture.addListeners(listeners);
                        }
                        channelfuture.addListener(ChannelFutureListener.FIRE_EXCEPTION_ON_FAILURE);
                    } catch (Exception e) {
                        LOGGER.error("NetworkException: " + getPlayer(), e);
                        close(new ChatMessage("disconnect.genericReason", "Internal Exception: " + e.getMessage()));
                    }
                }
            });
		}
	}

	private void a(final Packet packet,
			final GenericFutureListener<? extends Future<? super Void>>[] agenericfuturelistener) {
		this.dispatchPacket(packet, agenericfuturelistener);
	}

	private void sendPacketQueue() {
		if (this.i.isEmpty()) {
			return; // [Nacho-0019] :: Avoid lock every packet send
		}
		if (this.channel != null && this.channel.isActive()) {
			// FalchusSpigot - remove unnecessary locks for packets (the packet queue is already thread safe)
			Iterator<QueuedPacket> iterator = this.i.iterator();
			while (iterator.hasNext()) {
				QueuedPacket queued = iterator.next();
				iterator.remove();
				this.dispatchPacket(queued.a, queued.b);
			}
		}
	}

	private void m() {
		this.sendPacketQueue();
	}

	public void tick() {
		this.sendPacketQueue();
		if (this.m instanceof IUpdatePlayerListBox) {
			((IUpdatePlayerListBox) this.m).c();
		}

		// WindSpigot - no per-connection flush: off-loop sends are batched and
		// flushed by flushOutbound, on-loop sends use writeAndFlush. A flush from
		// this thread was one event-loop task and wakeup per player per tick.
	}

	public void a() {
		this.tick();
	}

	public SocketAddress getSocketAddress() {
		return this.l;
	}

	public void close(IChatBaseComponent ichatbasecomponent) {
		this.i.clear(); // FlamePaper - Minetick fix memory leaks
		this.flushOutbound(); // WindSpigot - deliver batched packets (e.g. the kick message) before closing
		// Spigot Start
		this.preparing = false;
		// Spigot End
		if (this.channel.isOpen()) {
			this.channel.close(); // We can't wait as this may be called from an event loop.
			this.n = ichatbasecomponent;
		}
	}

	public boolean c() {
		return this.channel instanceof LocalChannel || this.channel instanceof LocalServerChannel;
	}

	// Paper start
	/*
	 * public void a(SecretKey secretkey) { // Nacho - OBFHELPER
	 * this.setEncryptionKey(secretkey); } public void setEncryptionKey(SecretKey
	 * secretkey) { this.o = true; this.channel.pipeline().addBefore("splitter",
	 * "decrypt", new PacketDecrypter(MinecraftEncryption.a(2, secretkey)));
	 * this.channel.pipeline().addBefore("prepender", "encrypt", new
	 * PacketEncrypter(MinecraftEncryption.a(1, secretkey))); }
	 */

	public void setupEncryption(javax.crypto.SecretKey key) throws CryptException {
		if (!this.o) {
			try {
				com.velocitypowered.natives.encryption.VelocityCipher decryption = com.velocitypowered.natives.util.Natives.cipher
						.get().forDecryption(key);
				com.velocitypowered.natives.encryption.VelocityCipher encryption = com.velocitypowered.natives.util.Natives.cipher
						.get().forEncryption(key);

				this.o = true;
				this.channel.pipeline().addBefore("splitter", "decrypt", new PacketDecrypter(decryption));
				this.channel.pipeline().addBefore("prepender", "encrypt", new PacketEncrypter(encryption));
			} catch (java.security.GeneralSecurityException e) {
				throw new CryptException(e);
			}
		}
	}
	// Paper end

	public boolean isConnected() {
		return this.channel != null && this.channel.isOpen();
	}

	public boolean g() {
		return this.isConnected();
	}

	public boolean h() {
		return this.channel == null;
	}

	public PacketListener getPacketListener() {
		return this.m;
	}

	public IChatBaseComponent j() {
		return this.n;
	}

	public void k() {
		this.channel.config().setAutoRead(false);
	}

	public void a(int i) {
		// Nacho start - OBFHELPER
		this.setupCompression(i);
	}

	public void setupCompression(int compressionThreshold) {
		// Nacho end
		if (compressionThreshold >= 0) {
			VelocityCompressor compressor = Natives.compress.get().create(-1); // Paper
			if (this.channel.pipeline().get("decompress") instanceof PacketDecompressor) {
				((PacketDecompressor) this.channel.pipeline().get("decompress")).a(compressionThreshold);
			} else {
				this.channel.pipeline().addBefore("decoder", "decompress",
						new PacketDecompressor(compressor, compressionThreshold)); // Paper
			}

			if (this.channel.pipeline().get("compress") instanceof PacketCompressor) {
				((PacketCompressor) this.channel.pipeline().get("compress")).a(compressionThreshold); // WindSpigot - was "decompress" (ClassCastException)
			} else {
				this.channel.pipeline().addBefore("encoder", "compress",
						new PacketCompressor(compressor, compressionThreshold)); // Paper
			}
		} else {
			if (this.channel.pipeline().get("decompress") instanceof PacketDecompressor) {
				this.channel.pipeline().remove("decompress");
			}

			if (this.channel.pipeline().get("compress") instanceof PacketCompressor) {
				this.channel.pipeline().remove("compress");
			}
		}
	}

	public void handleDisconnection() {
		if (this.channel != null && !this.channel.isOpen()) {
			if (!this.isDisconnectionHandled()) {
				this.setDisconnectionHandled(true);
				if (this.j() != null) {
					this.getPacketListener().a(this.j());
				} else if (this.getPacketListener() != null) {
					this.getPacketListener().a(new ChatComponentText("Disconnected"));
				}
				this.i.clear(); // Free up packet queue.
			} else {
				NetworkManager.LOGGER.warn("handleDisconnection() called twice");
			}

		}
	}

	public void l() {
		this.handleDisconnection();
	}

	@Override
	protected void channelRead0(ChannelHandlerContext channelhandlercontext, Packet object) throws Exception { // CraftBukkit
																												// - fix
																												// decompile
																												// error
																												// this.a(channelhandlercontext,
																												// object);
																												// FlamePaper
																												// -
																												// Check
																												// if
																												// channel
																												// is
																												// opened
																												// before
																												// reading
																												// packet
		if (g()) {
			this.a(channelhandlercontext, object);
		}
	}

	static class QueuedPacket {
		private final Packet a; // packet
		private final GenericFutureListener<? extends Future<? super Void>>[] b; // listener

		@SafeVarargs
		public QueuedPacket(Packet packet, GenericFutureListener<? extends Future<? super Void>>... listeners) {
			this.a = packet;
			this.b = listeners;
		}
	}

	// Spigot Start
	public SocketAddress getRawAddress() {
		return this.channel.remoteAddress();
	}
	// Spigot End
}

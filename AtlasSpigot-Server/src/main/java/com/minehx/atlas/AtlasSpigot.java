package com.minehx.atlas;

import java.util.Set;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.bukkit.Bukkit;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.command.SimpleCommandMap;

import com.google.common.collect.Sets;
import com.minehx.atlas.async.pathsearch.SearchHandler;
import com.minehx.atlas.commands.KnockbackCommand;
import com.minehx.atlas.commands.MobAICommand;
import com.minehx.atlas.commands.PingCommand;
import com.minehx.atlas.commands.SetMaxSlotCommand;
import com.minehx.atlas.commands.SpawnMobCommand;
import com.minehx.atlas.config.AtlasConfig;
import com.minehx.atlas.protocol.MovementListener;
import com.minehx.atlas.protocol.PacketListener;

import net.minecraft.server.MinecraftServer;
import xyz.sculas.nacho.anticrash.AntiCrash;
import xyz.sculas.nacho.async.AsyncExplosions;

public class AtlasSpigot {

	public static final Logger LOGGER = LogManager.getLogger();
	private static final Logger DEBUG_LOGGER = LogManager.getLogger();
	private static AtlasSpigot INSTANCE;
	
	private final Set<PacketListener> packetListeners = Sets.newConcurrentHashSet();
	private final Set<MovementListener> movementListeners = Sets.newConcurrentHashSet();

	private AtlasSpigot() {
		initCmds();
		
		// We do not want to initialize this again after a reload
		if (AtlasConfig.asyncPathSearches && SearchHandler.getInstance() == null) {
			new SearchHandler();
		}
		
		if (AtlasConfig.asyncTnt) {
			AsyncExplosions.initExecutor(AtlasConfig.fixedPoolSize);
		}
		if (AtlasConfig.enableAntiCrash) {
			registerPacketListener(new AntiCrash());
		}
	}

	public void reload() {
		AtlasSpigot.init();
	}

	private void initCmds() {
		
		SimpleCommandMap commandMap = MinecraftServer.getServer().server.getCommandMap();
		
		if (AtlasConfig.mobAiCmd) {
			MobAICommand mobAiCommand = new MobAICommand("mobai");
			commandMap.register(mobAiCommand.getName(), "", mobAiCommand);
		}
		
		if (AtlasConfig.pingCmd) {
			PingCommand pingCommand = new PingCommand("ping");
			commandMap.register(pingCommand.getName(), "", pingCommand);
		}
		
		// NachoSpigot commands
		if (AtlasConfig.setMaxSlotCommand) {
			SetMaxSlotCommand setMaxSlotCommand = new SetMaxSlotCommand("sms"); // [Nacho-0021] Add setMaxPlayers within Bukkit.getServer() and SetMaxSlot Command
			commandMap.register(setMaxSlotCommand.getName(), "ns", setMaxSlotCommand);
		}

		if (AtlasConfig.spawnMobCommand) {
			SpawnMobCommand spawnMobCommand = new SpawnMobCommand("spawnmob");
			commandMap.register(spawnMobCommand.getName(), "ns", spawnMobCommand);
		}

		if (AtlasConfig.knockbackCommand) {
			KnockbackCommand knockbackCommand = new KnockbackCommand("kb");
			commandMap.register(knockbackCommand.getName(), "ns", knockbackCommand);
		}
	}

	/** Bump this every release. */
	public static final String VERSION = "1.0.0";

	// Plain ASCII: Windows consoles garble box-drawing characters
	private static final String[] BANNER = {
			"     _    _    _            ___        _             _",
			"    /_\\  | |_ | | __ _  ___/ __| _ __ (_) __ _  ___ | |_",
			"   / _ \\ |  _|| |/ _` |(_-<\\__ \\| '_ \\| |/ _` |/ _ \\|  _|",
			"  /_/ \\_\\ \\__||_|\\__,_|/__/|___/| .__/|_|\\__, |\\___/ \\__|",
			"                                |_|      |___/" };

	private static void printBanner() {
		ConsoleCommandSender console = Bukkit.getConsoleSender();
		console.sendMessage("");
		for (int i = 0; i < BANNER.length; i++) {
			console.sendMessage((i < 3 ? "\u00A7b" : "\u00A73") + BANNER[i]);
		}
		console.sendMessage("\u00A7b  v" + VERSION + " \u00A78| \u00A77Minecraft 1.8.8 \u00A78| \u00A77Based on WindSpigot");
		console.sendMessage("");
	}

	public static void init() {
		if (INSTANCE == null) {
			printBanner();
			INSTANCE = new AtlasSpigot();
		}
	}

	public static void debug(String msg) {
		if (AtlasConfig.debugMode)
			DEBUG_LOGGER.info(msg);
	}
	
	public void registerPacketListener(PacketListener packetListener) {
		this.packetListeners.add(packetListener);
		this.packetListenerArray = this.packetListeners.toArray(new PacketListener[0]);
	}

	public void unregisterPacketListener(PacketListener packetListener) {
		this.packetListeners.remove(packetListener);
		this.packetListenerArray = this.packetListeners.toArray(new PacketListener[0]);
	}

	// AtlasSpigot - iterated for every packet sent and received: an array, no iterator allocation
	private volatile PacketListener[] packetListenerArray = new PacketListener[0];
	private volatile MovementListener[] movementListenerArray = new MovementListener[0];

	public PacketListener[] getPacketListenerArray() {
		return this.packetListenerArray;
	}

	public MovementListener[] getMovementListenerArray() {
		return this.movementListenerArray;
	}

	public Set<PacketListener> getPacketListeners() {
		return this.packetListeners;
	}

	public void registerMovementListener(MovementListener movementListener) {
		this.movementListeners.add(movementListener);
		this.movementListenerArray = this.movementListeners.toArray(new MovementListener[0]);
	}

	public void unregisterMovementListener(MovementListener movementListener) {
		this.movementListeners.remove(movementListener);
		this.movementListenerArray = this.movementListeners.toArray(new MovementListener[0]);
	}

	public Set<MovementListener> getMovementListeners() {
		return this.movementListeners;
	}
	
	public static AtlasSpigot getInstance() {
		return INSTANCE;
	}
}

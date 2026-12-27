package net.techcable.tacospigot;

import org.bukkit.Bukkit;

public class CompatHacks {
	private CompatHacks() {
	}

	// AtlasSpigot - called for every PacketDataSerializer (every packet encoded or
	// decoded, on every network thread): a synchronized plugin lookup with a
	// lowercase copy each time. Cached, refreshed at most once a second.
	private static volatile boolean protocolSupport;
	private static volatile long protocolSupportCheckedAt;

	public static boolean hasProtocolSupport() {
		long now = System.nanoTime();
		if (now - protocolSupportCheckedAt > 1_000_000_000L) {
			protocolSupportCheckedAt = now;
			org.bukkit.plugin.PluginManager pm = Bukkit.getPluginManager();
			protocolSupport = pm != null && pm.isPluginEnabled("ProtocolSupport");
		}
		return protocolSupport;
	}
}
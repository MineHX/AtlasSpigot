package org.spigotmc;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.WorldServer;

public class TicksPerSecondCommand extends Command {

	public TicksPerSecondCommand(String name) {
		super(name);
		this.description = "Gets the current ticks per second for the server";
		this.usageMessage = "/tps";
		this.setPermission("bukkit.command.tps");
	}

	@Override
	public boolean execute(CommandSender sender, String currentAlias, String[] args) {
		if (!testPermission(sender)) {
			return true;
		}

		// PaperSpigot start - Further improve tick handling
		double[] tps = org.bukkit.Bukkit.spigot().getTPS();
		String[] tpsAvg = new String[tps.length];

		for (int i = 0; i < tps.length; i++) {
			tpsAvg[i] = format(tps[i]);
		}
		
		// WindSpigot - more detailed tps cmd
		
		int entityCount = 0;
		
		for (WorldServer world : MinecraftServer.getServer().worlds) {
			entityCount = entityCount + world.entityList.size();
		}
		
		int tileEntityCount = 0;
		
		for (WorldServer world : MinecraftServer.getServer().worlds) {
			tileEntityCount = tileEntityCount + world.tileEntityList.size();
		}
		
		sender.sendMessage(ChatColor.AQUA + "AtlasSpigot " + ChatColor.DARK_GRAY + "| " + ChatColor.GRAY + "Performance");
		sender.sendMessage(ChatColor.GRAY + "TPS from last 1m, 5m, 15m: "
				+ org.apache.commons.lang.StringUtils.join(tpsAvg, ", "));
		sender.sendMessage(ChatColor.GRAY + "Current Memory Usage: " + ChatColor.AQUA
				+ ((Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / (1024 * 1024)) + "/"
				+ (Runtime.getRuntime().totalMemory() / (1024 * 1024)) + " mb (Max: "
				+ (Runtime.getRuntime().maxMemory() / (1024 * 1024)) + " mb)");
		sender.sendMessage(ChatColor.GRAY + "Online Players: " + ChatColor.AQUA + Bukkit.getOnlinePlayers().size());
		sender.sendMessage(ChatColor.GRAY + "Entity Count: " + ChatColor.AQUA + entityCount);
		sender.sendMessage(ChatColor.GRAY + "Tile Entity Count: " + ChatColor.AQUA + tileEntityCount);
		sender.sendMessage(ChatColor.GRAY + "Mob AI: " + ChatColor.AQUA + MinecraftServer.getServer().worlds.get(0).nachoSpigotConfig.enableMobAI);
		sender.sendMessage(ChatColor.GRAY + "Milliseconds to Run Last Tick: " + ChatColor.AQUA + Math.round(MinecraftServer.getServer().getLastMspt() * 100.0) / 100.0);
		
		return true;
	}

	private static String format(double tps) // PaperSpigot - made static
	{
		return ((tps > 18.0) ? ChatColor.GREEN : (tps > 16.0) ? ChatColor.YELLOW : ChatColor.RED).toString()
				+ ((tps > 21.0) ? "*" : "") + Math.min(Math.round(tps * 100.0) / 100.0, 20.0); // Paper - only print * at 21, we commonly peak to 20.02 as the tick sleep is not accurate enough, stop the noise
	}
}

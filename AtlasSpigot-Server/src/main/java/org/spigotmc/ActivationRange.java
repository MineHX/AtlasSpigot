package org.spigotmc;

import java.util.List;

import co.aikar.timings.SpigotTimings;
import net.minecraft.server.AxisAlignedBB;
import net.minecraft.server.Chunk;
import net.minecraft.server.Entity;
import net.minecraft.server.EntityAmbient;
import net.minecraft.server.EntityAnimal;
import net.minecraft.server.EntityArrow;
import net.minecraft.server.EntityComplexPart;
import net.minecraft.server.EntityCreature;
import net.minecraft.server.EntityCreeper;
import net.minecraft.server.EntityEnderCrystal;
import net.minecraft.server.EntityEnderDragon;
import net.minecraft.server.EntityFallingBlock;
import net.minecraft.server.EntityFireball;
import net.minecraft.server.EntityFireworks;
import net.minecraft.server.EntityHuman;
import net.minecraft.server.EntityLiving;
import net.minecraft.server.EntityMonster;
import net.minecraft.server.EntityProjectile;
import net.minecraft.server.EntitySheep;
import net.minecraft.server.EntitySlime;
import net.minecraft.server.EntityTNTPrimed;
import net.minecraft.server.EntityVillager;
import net.minecraft.server.EntityWeather;
import net.minecraft.server.EntityWither;
import net.minecraft.server.MathHelper;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.World;

public class ActivationRange {


	/**
	 * Initializes an entities type on construction to specify what group this
	 * entity is in for activation ranges.
	 *
	 * @param entity
	 * @return group id
	 */
	public static byte initializeEntityActivationType(Entity entity) {
		if (entity instanceof EntityMonster || entity instanceof EntitySlime) {
			return 1; // Monster
		} else if (entity instanceof EntityCreature || entity instanceof EntityAmbient) {
			return 2; // Animal
		} else {
			return 3; // Misc
		}
	}

	/**
	 * These entities are excluded from Activation range checks.
	 *
	 * @param entity
	 * @param config
	 * @return boolean If it should always tick.
	 */
	public static boolean initializeEntityActivationState(Entity entity, SpigotWorldConfig config) {
		if ((entity.activationType == 3 && config.miscActivationRange == 0)
				|| (entity.activationType == 2 && config.animalActivationRange == 0)
				|| (entity.activationType == 1 && config.monsterActivationRange == 0) || entity instanceof EntityHuman
				|| entity instanceof EntityProjectile || entity instanceof EntityEnderDragon
				|| entity instanceof EntityComplexPart || entity instanceof EntityWither
				|| entity instanceof EntityFireball || entity instanceof EntityWeather
				|| entity instanceof EntityTNTPrimed || entity instanceof EntityFallingBlock // PaperSpigot - Always
																								// tick falling blocks
				|| entity instanceof EntityEnderCrystal || entity instanceof EntityFireworks) {
			return true;
		}

		return false;
	}

	/**
	 * Find what entities are in range of the players in the world and set active if
	 * in range.
	 *
	 * @param world
	 */
	public static void activateEntities(World world) {
		// AtlasSpigot - players are always active; with nothing else in the world
		// (practice arenas) there is nothing to look for around them
		if (world.entityList.size() <= world.players.size()) {
			return;
		}
		SpigotTimings.entityActivationCheckTimer.startTiming();
		final int miscActivationRange = world.spigotConfig.miscActivationRange;
		final int animalActivationRange = world.spigotConfig.animalActivationRange;
		final int monsterActivationRange = world.spigotConfig.monsterActivationRange;

		int maxRange = Math.max(monsterActivationRange, animalActivationRange);
		maxRange = Math.max(maxRange, miscActivationRange);
		maxRange = Math.min((world.spigotConfig.viewDistance << 4) - 8, maxRange);

		// AtlasSpigot start - a few dropped items among many players: check those against
		// the players instead of scanning every chunk around every player
		final List<Entity> entities = world.entityList;
		if (entities.size() - world.players.size() <= FEW_ENTITIES) {
			activateFew(entities, world.players, monsterActivationRange, animalActivationRange, miscActivationRange,
					maxRange);
			SpigotTimings.entityActivationCheckTimer.stopTiming();
			return;
		}
		// AtlasSpigot end

		for (Entity player : (List<Entity>) (List) world.players) {

			player.activatedTick = MinecraftServer.currentTick;
			final AxisAlignedBB maxBB = player.getBoundingBox().grow(maxRange, 256, maxRange);
			final AxisAlignedBB miscBB = player.getBoundingBox().grow(miscActivationRange, 256, miscActivationRange);
			final AxisAlignedBB animalBB = player.getBoundingBox().grow(animalActivationRange, 256, animalActivationRange);
			final AxisAlignedBB monsterBB = player.getBoundingBox().grow(monsterActivationRange, 256, monsterActivationRange);

			int i = MathHelper.floor(maxBB.a / 16.0D);
			int j = MathHelper.floor(maxBB.d / 16.0D);
			int k = MathHelper.floor(maxBB.c / 16.0D);
			int l = MathHelper.floor(maxBB.f / 16.0D);

			for (int i1 = i; i1 <= j; ++i1) {
				for (int j1 = k; j1 <= l; ++j1) {
					Chunk chunk = world.getChunkIfLoaded(i1, j1);
					if (chunk != null) {
						activateChunkEntities(chunk, miscBB, animalBB, monsterBB);
					}
				}
			}
		}
		SpigotTimings.entityActivationCheckTimer.stopTiming();
	}

	// AtlasSpigot start
	private static final int FEW_ENTITIES = 128;

	private static void activateFew(List<Entity> entities, List<EntityHuman> players, int monster, int animal, int misc,
			int maxRange) {
		final int tick = MinecraftServer.currentTick;
		for (int i = 0, size = entities.size(); i < size; i++) {
			Entity entity = entities.get(i);
			if (tick <= entity.activatedTick) {
				continue;
			}
			if (entity instanceof EntityHuman) {
				entity.activatedTick = tick;
				continue;
			}
			// the chunk scan only reaches entities in chunks within maxRange
			final int range = entity.defaultActivationState ? maxRange
					: entity.activationType == 1 ? monster : entity.activationType == 2 ? animal : misc;
			final AxisAlignedBB box = entity.getBoundingBox();
			for (int p = 0, count = players.size(); p < count; p++) {
				final AxisAlignedBB near = players.get(p).getBoundingBox();
				if (box.d > near.a - range && box.a < near.d + range && box.f > near.c - range
						&& box.c < near.f + range && box.e > near.b - 256 && box.b < near.e + 256) {
					entity.activatedTick = tick;
					break;
				}
			}
		}
	}
	// AtlasSpigot end

	/**
	 * Checks for the activation state of all entities in this chunk.
	 *
	 * @param chunk
	 */
	private static void activateChunkEntities(Chunk chunk, AxisAlignedBB miscBB, AxisAlignedBB animalBB,
			AxisAlignedBB monsterBB) {
		for (List<Entity> slice : chunk.entitySlices) {
			for (Entity entity : slice) {
				if (MinecraftServer.currentTick > entity.activatedTick) {
					if (entity.defaultActivationState) {
						entity.activatedTick = MinecraftServer.currentTick;
						continue;
					}
					switch (entity.activationType) {
					case 1:
						if (monsterBB.b(entity.getBoundingBox())) {
							entity.activatedTick = MinecraftServer.currentTick;
						}
						break;
					case 2:
						if (animalBB.b(entity.getBoundingBox())) {
							entity.activatedTick = MinecraftServer.currentTick;
						}
						break;
					case 3:
					default:
						if (miscBB.b(entity.getBoundingBox())) {
							entity.activatedTick = MinecraftServer.currentTick;
						}
					}
				}
			}
		}
	}

	/**
	 * If an entity is not in range, do some more checks to see if we should give it
	 * a shot.
	 *
	 * @param entity
	 * @return
	 */
	public static boolean checkEntityImmunities(Entity entity) {
		// quick checks.
		if (entity.inWater || entity.fireTicks > 0) {
			return true;
		}
		if (!(entity instanceof EntityArrow)) {
			if (!entity.onGround || entity.passenger != null || entity.vehicle != null) {
				return true;
			}
		} else if (!((EntityArrow) entity).inGround) {
			return true;
		}
		// special cases.
		if (entity instanceof EntityLiving) {
			EntityLiving living = (EntityLiving) entity;
            if (living.attackTicks > 0 || living.hurtTicks > 0
					|| !living.effects.isEmpty()) {
				return true;
			}
			if (entity instanceof EntityCreature && ((EntityCreature) entity).getGoalTarget() != null) {
				return true;
			}
			if (entity instanceof EntityVillager && ((EntityVillager) entity).cm() /* Getter for first boolean */ ) {
				return true;
			}
			if (entity instanceof EntityAnimal) {
				EntityAnimal animal = (EntityAnimal) entity;
				if (animal.isBaby() || animal.isInLove()) {
					return true;
				}
				if (entity instanceof EntitySheep && ((EntitySheep) entity).isSheared()) {
					return true;
				}
			}
			if (entity instanceof EntityCreeper && ((EntityCreeper) entity).cn()) { // isExplosive
				return true;
			}
		}
		return false;
	}

	/**
	 * Checks if the entity is active for this tick.
	 *
	 * @param entity
	 * @return
	 */
	public static boolean checkIfActive(Entity entity) {
		SpigotTimings.checkIfActiveTimer.startTiming();
		// Never safe to skip fireworks or entities not yet added to chunk
		if (!entity.isAddedToChunk() || entity instanceof EntityFireworks || entity.loadChunks) { // PaperSpigot
			SpigotTimings.checkIfActiveTimer.stopTiming();
			return true;
		}

		boolean isActive = entity.activatedTick >= MinecraftServer.currentTick || entity.defaultActivationState;

		// Should this entity tick?
		if (!isActive) {
			if ((MinecraftServer.currentTick - entity.activatedTick - 1) % 20 == 0) {
				// Check immunities every 20 ticks.
				if (checkEntityImmunities(entity)) {
					// Triggered some sort of immunity, give 20 full ticks before we check again.
					entity.activatedTick = MinecraftServer.currentTick + 20;
				}
				isActive = true;
			}
			// Add a little performance juice to active entities. Skip 1/4 if not immune.
		} else if (!entity.defaultActivationState && entity.ticksLived % 4 == 0 && !checkEntityImmunities(entity)) {
			isActive = false;
		}
		int x = MathHelper.floor(entity.locX);
		int z = MathHelper.floor(entity.locZ);
		// Make sure not on edge of unloaded chunk
		Chunk chunk = entity.world.getChunkIfLoaded(x >> 4, z >> 4);
		if (isActive && !(chunk != null && chunk.areNeighborsLoaded(1))) {
			isActive = false;
		}
		SpigotTimings.checkIfActiveTimer.stopTiming();
		return isActive;
	}
}

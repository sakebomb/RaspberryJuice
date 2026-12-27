package net.zhuoweizhang.raspberryjuice;

import java.util.EnumSet;
import java.util.Set;

import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.type.Chest;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Hanging;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityPlaceEvent;
import org.bukkit.event.hanging.HangingBreakByEntityEvent;
import org.bukkit.event.player.PlayerArmorStandManipulateEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.vehicle.VehicleDamageEvent;
import org.bukkit.event.vehicle.VehicleDestroyEvent;

/**
 * Keeps a student from using or hitting what stands in a classmate's plot (#123). Breaking and
 * placing blocks, and buckets, are handled in {@link RaspberryJuicePlugin}. Both share its
 * {@code denied} rule: own plot and gaps are free, and teachers may touch anything.
 */
final class PlotUseListener implements Listener {

	private static final Set<Material> HELD_WEAPONS =
		EnumSet.of(Material.BOW, Material.CROSSBOW, Material.TRIDENT, Material.SHIELD);

	private final RaspberryJuicePlugin plugin;

	PlotUseListener(RaspberryJuicePlugin plugin) {
		this.plugin = plugin;
	}

	@EventHandler(priority = EventPriority.LOWEST)
	public void protectUse(PlayerInteractEvent event) {
		Block block = event.getClickedBlock();
		Action action = event.getAction();
		if (block == null || action == Action.LEFT_CLICK_BLOCK) return; // a left click is a break
		boolean inOthersPlot = plugin.denied(event.getPlayer(), block)
			|| plugin.denied(event.getPlayer(), otherChestHalf(block));
		if (inOthersPlot && (action == Action.PHYSICAL || block.getType().isInteractable())) {
			event.setCancelled(true); // refuses both the block and the item
			return;
		}
		if (!event.hasItem() || !actsOnClickedBlock(event.getMaterial())) return;
		if (inOthersPlot || plugin.denied(event.getPlayer(), block.getRelative(event.getBlockFace()))) {
			// Only the item: a sword click on a plain block must still reach the hit events.
			event.setUseItemInHand(Event.Result.DENY);
		}
	}

	/**
	 * Blocks are left to the place check, which knows the cell they land in: a student may build in
	 * their own plot against a neighbor's wall. Food and held weapons are not used on the block.
	 */
	private static boolean actsOnClickedBlock(Material item) {
		return !item.isBlock() && !item.isEdible() && !HELD_WEAPONS.contains(item);
	}

	/**
	 * A chest placed in the gap joins one at a plot's edge, and either half opens both.
	 * @return the joined half, or null if the block is not half of a double chest
	 */
	private static Block otherChestHalf(Block block) {
		if (!(block.getBlockData() instanceof Chest chest) || chest.getType() == Chest.Type.SINGLE) return null;
		BlockFace facing = chest.getFacing();
		// Seen from above, the left half's partner is a quarter turn clockwise from its front.
		int turn = chest.getType() == Chest.Type.LEFT ? 1 : -1;
		return block.getRelative(-facing.getModZ() * turn, 0, facing.getModX() * turn);
	}

	/** Boats, minecarts, armor stands and end crystals, including a boat aimed at open water. */
	@EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
	public void protectEntityPlace(EntityPlaceEvent event) {
		if (denied(event.getPlayer(), event.getEntity())) event.setCancelled(true);
	}

	/** Also gets PlayerInteractAtEntityEvent, which shares this event's handler list. */
	@EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
	public void protectEntityUse(PlayerInteractEntityEvent event) {
		if (denied(event.getPlayer(), event.getRightClicked())) event.setCancelled(true);
	}

	/** Has its own handler list, so {@link #protectEntityUse} never sees it. */
	@EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
	public void protectArmorStand(PlayerArmorStandManipulateEvent event) {
		if (denied(event.getPlayer(), event.getRightClicked())) event.setCancelled(true);
	}

	@EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
	public void protectEntityHit(EntityDamageByEntityEvent event) {
		if (denied(event.getDamager(), event.getEntity())) event.setCancelled(true);
	}

	@EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
	public void protectHanging(HangingBreakByEntityEvent event) {
		if (denied(event.getRemover(), event.getEntity())) event.setCancelled(true);
	}

	@EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
	public void protectVehicleHit(VehicleDamageEvent event) {
		if (denied(event.getAttacker(), event.getVehicle())) event.setCancelled(true);
	}

	@EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
	public void protectVehicleDestroy(VehicleDestroyEvent event) {
		if (denied(event.getAttacker(), event.getVehicle())) event.setCancelled(true);
	}

	/** @param actor a player, or a projectile that counts as the player who shot it */
	private boolean denied(Entity actor, Entity target) {
		Player player = actingPlayer(actor);
		if (player == null || target instanceof Player) return false; // players are not part of a plot
		Block block = target.getLocation().getBlock();
		if (plugin.denied(player, block)) return true;
		// A frame on the outside of a plot's wall hangs in the gap but belongs to the wall.
		return target instanceof Hanging hanging
			&& plugin.denied(player, block.getRelative(hanging.getAttachedFace()));
	}

	private static Player actingPlayer(Entity actor) {
		if (actor instanceof Projectile projectile) {
			return projectile.getShooter() instanceof Player shooter ? shooter : null;
		}
		return actor instanceof Player player ? player : null;
	}
}

package net.zhuoweizhang.raspberryjuice;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.damage.DamageSource;
import org.bukkit.damage.DamageType;
import org.bukkit.block.data.type.Chest;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Hanging;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.Vehicle;
import org.bukkit.event.Event;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent.DamageCause;
import org.bukkit.event.entity.EntityPlaceEvent;
import org.bukkit.event.hanging.HangingBreakByEntityEvent;
import org.bukkit.event.player.PlayerArmorStandManipulateEvent;
import org.bukkit.event.player.PlayerInteractAtEntityEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.vehicle.VehicleDamageEvent;
import org.bukkit.event.vehicle.VehicleDestroyEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.permissions.PermissionAttachment;
import org.bukkit.util.Vector;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockbukkit.mockbukkit.MockBukkit;
import org.mockbukkit.mockbukkit.ServerMock;
import org.mockbukkit.mockbukkit.entity.PlayerMock;
import org.mockito.Mockito;

/**
 * Using what is already in another student's plot by hand (#123). Alice acts; x is an offset
 * from the plot origin: 1 is her own plot, 40 the gap, 50 Bob's plot.
 */
class PlotUseListenerTest {

	private static final int MINE = 1;
	private static final int GAP = 40;
	private static final int GAP_EDGE = 47;
	private static final int BOBS = 50;

	private static ServerMock server;
	private static RaspberryJuicePlugin plugin;
	private static World world;
	private static PlayerMock alice;

	@BeforeAll
	static void boot() {
		server = MockBukkit.mock();
		plugin = MockBukkit.load(RaspberryJuicePlugin.class);
		world = server.addSimpleWorld("rj-use");
		world.setSpawnLocation(100, 64, 200);
		plugin.refreshSandboxOrigin();
		alice = server.addPlayer("Alice");
	}

	@AfterAll
	static void shutdown() {
		MockBukkit.unmock();
	}

	@BeforeEach
	void plotsOn() throws Exception {
		YamlConfiguration cfg = new YamlConfiguration();
		cfg.loadFromString("""
			plots:
			  Alice: [0, 0, 0, 31, 15, 31]
			  Bob: [48, 0, 0, 79, 15, 31]
			""");
		plugin.installPlots(PlotBounds.readPlots(cfg));
	}

	@AfterEach
	void plotsOff() {
		plugin.installPlots(PlotBounds.ParsedPlots.off());
	}

	private Block block(int x, Material type) {
		Block b = world.getBlockAt(100 + x, 64, 200);
		b.setType(type);
		return b;
	}

	private <T extends Event> T call(T event) {
		Bukkit.getPluginManager().callEvent(event);
		return event;
	}

	private PlayerInteractEvent click(Action action, Block target, Material item, BlockFace face) {
		return call(new PlayerInteractEvent(
			alice, action, item == null ? null : new ItemStack(item), target, face));
	}

	private PlayerInteractEvent use(Block target, Material item) {
		return click(Action.RIGHT_CLICK_BLOCK, target, item, BlockFace.UP);
	}

	private static boolean blockRefused(PlayerInteractEvent e) {
		return e.useInteractedBlock() == Event.Result.DENY;
	}

	private static boolean itemRefused(PlayerInteractEvent e) {
		return e.useItemInHand() == Event.Result.DENY;
	}

	private <T extends Entity> T entityAt(Class<T> type, int x) {
		T e = Mockito.mock(type);
		Mockito.when(e.getLocation()).thenReturn(new Location(world, 100 + x + 0.5, 64, 200.5));
		return e;
	}

	private static DamageSource anySource() {
		return DamageSource.builder(DamageType.GENERIC).build();
	}

	private boolean hitRefused(Entity damager, Entity target) {
		return call(new EntityDamageByEntityEvent(
			damager, target, DamageCause.ENTITY_ATTACK, anySource(), 1.0)).isCancelled();
	}

	@ParameterizedTest
	@EnumSource(names = {"CHEST", "OAK_DOOR", "LEVER", "STONE_BUTTON", "OAK_SIGN"})
	void usableBlock_inANeighborsPlot_isRefused(Material type) {
		PlayerInteractEvent e = use(block(BOBS, type), null);
		assertTrue(blockRefused(e));
		assertTrue(itemRefused(e));
	}

	@Test
	void usableBlock_withABlockInHand_isStillRefused() {
		assertTrue(blockRefused(use(block(BOBS, Material.CHEST), Material.STONE)));
	}

	private Block chestHalf(int x, BlockFace facing, Chest.Type type) {
		Block b = block(x, Material.CHEST);
		Chest data = (Chest) b.getBlockData();
		data.setFacing(facing);
		data.setType(type);
		b.setBlockData(data);
		return b;
	}

	@Test
	void doubleChest_reachingFromTheGapIntoANeighborsPlot_isRefused() {
		assertTrue(blockRefused(use(chestHalf(GAP_EDGE, BlockFace.NORTH, Chest.Type.LEFT), null)));
		assertTrue(blockRefused(use(chestHalf(GAP_EDGE, BlockFace.SOUTH, Chest.Type.RIGHT), null)));
	}

	@Test
	void doubleChest_reachingAwayFromTheNeighborsPlot_works() {
		assertFalse(blockRefused(use(chestHalf(GAP_EDGE, BlockFace.NORTH, Chest.Type.RIGHT), null)));
		assertFalse(blockRefused(use(chestHalf(GAP_EDGE, BlockFace.SOUTH, Chest.Type.LEFT), null)));
	}

	@Test
	void usableBlock_inOwnPlotOrGap_works() {
		assertFalse(blockRefused(use(block(MINE, Material.CHEST), null)));
		assertFalse(blockRefused(use(block(GAP, Material.CHEST), null)));
	}

	@Test
	void usableBlock_forATeacher_works() {
		PermissionAttachment teacher = alice.addAttachment(plugin, "raspberryjuice.classroom.teacher", true);
		try {
			assertFalse(blockRefused(use(block(BOBS, Material.CHEST), null)));
		} finally {
			alice.removeAttachment(teacher);
		}
	}

	@Test
	void usableBlock_withPlotsOff_works() {
		plugin.installPlots(PlotBounds.ParsedPlots.off());
		assertFalse(blockRefused(use(block(BOBS, Material.CHEST), null)));
	}

	@Test
	void pressurePlate_inANeighborsPlot_isRefused() {
		assertTrue(blockRefused(click(
			Action.PHYSICAL, block(BOBS, Material.STONE_PRESSURE_PLATE), null, BlockFace.SELF)));
	}

	@ParameterizedTest
	@EnumSource(names = {"ITEM_FRAME", "PAINTING", "ARMOR_STAND", "MINECART", "END_CRYSTAL",
		"FLINT_AND_STEEL", "PIG_SPAWN_EGG", "BONE_MEAL"})
	void item_usedOnANeighborsBlock_isRefused(Material item) {
		assertTrue(itemRefused(use(block(BOBS, Material.STONE), item)));
	}

	@Test
	void item_reachingFromTheGapIntoANeighborsPlot_isRefused() {
		Block edge = block(GAP_EDGE, Material.STONE);
		assertTrue(itemRefused(click(Action.RIGHT_CLICK_BLOCK, edge, Material.ITEM_FRAME, BlockFace.EAST)));
		assertFalse(itemRefused(click(Action.RIGHT_CLICK_BLOCK, edge, Material.ITEM_FRAME, BlockFace.WEST)));
	}

	@Test
	void blockInHand_againstANeighborsPlainBlock_isLeftToThePlaceCheck() {
		PlayerInteractEvent e = use(block(BOBS, Material.STONE), Material.STONE);
		assertFalse(itemRefused(e));
		assertFalse(blockRefused(e));
	}

	@ParameterizedTest
	@EnumSource(names = {"BREAD", "BOW", "SHIELD"})
	void foodAndWeapons_facingANeighborsPlainBlock_stillWork(Material item) {
		assertFalse(itemRefused(use(block(BOBS, Material.STONE), item)));
	}

	@Test
	void swordHit_onANeighborsPlainBlock_isStillReportedAsAHit() {
		// onPlayerInteract skips an event whose block use is denied.
		assertFalse(blockRefused(use(block(BOBS, Material.STONE), Material.IRON_SWORD)));
	}

	@Test
	void placingAnEntity_isRefusedOnlyInANeighborsPlot() {
		assertTrue(call(new EntityPlaceEvent(entityAt(Vehicle.class, BOBS), alice,
			block(BOBS, Material.WATER), BlockFace.UP)).isCancelled());
		assertFalse(call(new EntityPlaceEvent(entityAt(Vehicle.class, MINE), alice,
			block(MINE, Material.WATER), BlockFace.UP)).isCancelled());
	}

	@Test
	void placingAnEntity_byADispenser_isLeftAlone() {
		assertFalse(call(new EntityPlaceEvent(entityAt(Vehicle.class, BOBS), null,
			block(BOBS, Material.WATER), BlockFace.UP)).isCancelled());
	}

	@Test
	void rightClickingAnEntity_isRefusedOnlyInANeighborsPlot() {
		Entity stand = entityAt(Entity.class, BOBS);
		assertTrue(call(new PlayerInteractEntityEvent(alice, stand)).isCancelled());
		assertTrue(call(new PlayerInteractAtEntityEvent(alice, stand, new Vector())).isCancelled());
		assertFalse(call(new PlayerInteractEntityEvent(alice, entityAt(Entity.class, MINE))).isCancelled());
	}

	@Test
	void takingArmorFromAStand_isRefusedOnlyInANeighborsPlot() {
		assertTrue(call(armorSwap(BOBS)).isCancelled());
		assertFalse(call(armorSwap(MINE)).isCancelled());
	}

	private PlayerArmorStandManipulateEvent armorSwap(int x) {
		return new PlayerArmorStandManipulateEvent(alice, entityAt(ArmorStand.class, x),
			new ItemStack(Material.AIR), new ItemStack(Material.IRON_HELMET), EquipmentSlot.HEAD, EquipmentSlot.HAND);
	}

	@Test
	void anotherPlayer_isNotPartOfThePlot() {
		assertFalse(call(new PlayerInteractEntityEvent(alice, entityAt(Player.class, BOBS))).isCancelled());
	}

	@Test
	void frameOnTheOutsideOfANeighborsWall_belongsToTheWall() {
		Hanging frame = entityAt(Hanging.class, GAP_EDGE);
		Mockito.when(frame.getAttachedFace()).thenReturn(BlockFace.EAST);
		assertTrue(call(new PlayerInteractEntityEvent(alice, frame)).isCancelled());
	}

	@Test
	void hittingAnEntity_isRefusedOnlyInANeighborsPlot() {
		assertTrue(hitRefused(alice, entityAt(Entity.class, BOBS)));
		assertFalse(hitRefused(alice, entityAt(Entity.class, MINE)));
	}

	@Test
	void hittingAnEntity_withAnArrow_countsAsTheShooter() {
		Projectile arrow = Mockito.mock(Projectile.class);
		Mockito.when(arrow.getShooter()).thenReturn(alice);
		assertTrue(hitRefused(arrow, entityAt(Entity.class, BOBS)));
	}

	@Test
	void hittingAnEntity_byAMob_isLeftAlone() {
		assertFalse(hitRefused(entityAt(Entity.class, BOBS), entityAt(Entity.class, BOBS)));
	}

	@Test
	void breakingAPainting_isRefusedInANeighborsPlot() {
		Hanging painting = entityAt(Hanging.class, BOBS);
		Mockito.when(painting.getAttachedFace()).thenReturn(BlockFace.NORTH);
		assertTrue(call(new HangingBreakByEntityEvent(painting, alice, anySource())).isCancelled());
	}

	@Test
	void breakingAVehicle_isRefusedInANeighborsPlot() {
		Vehicle cart = entityAt(Vehicle.class, BOBS);
		assertTrue(call(new VehicleDamageEvent(cart, anySource(), alice, 1.0)).isCancelled());
		assertTrue(call(new VehicleDestroyEvent(cart, anySource(), alice)).isCancelled());
	}
}

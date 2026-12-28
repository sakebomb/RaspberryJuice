package net.zhuoweizhang.raspberryjuice;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.BindException;
import java.net.InetAddress;
import java.net.ServerSocket;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.event.Event;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.MockBukkit;
import org.mockbukkit.mockbukkit.ServerMock;
import org.mockbukkit.mockbukkit.entity.PlayerMock;

/** Scripts cannot connect without the port, but the classroom walls must still stand (#132). */
class PortInUseTest {

	private static final int DEFAULT_PORT = 4711;

	private ServerMock server;
	private RaspberryJuicePlugin plugin;
	private ServerSocket holder;

	@BeforeEach
	void bootWithThePortTaken() throws Exception {
		try {
			holder = new ServerSocket(DEFAULT_PORT, 1, InetAddress.getByName("localhost"));
		} catch (BindException e) {
			holder = null; // something else on this machine already holds it, which serves as well
		}
		server = MockBukkit.mock();
		plugin = MockBukkit.load(RaspberryJuicePlugin.class);
	}

	@AfterEach
	void shutdown() throws Exception {
		MockBukkit.unmock(); // also runs onDisable without a socket
		if (holder != null) holder.close();
	}

	@Test
	void plotsStayProtectedByHand_whenThePortIsTaken() throws Exception {
		assertNull(plugin.serverThread, "the plugin must have failed to open its port");
		World world = server.addSimpleWorld("rj-port");
		world.setSpawnLocation(0, 64, 0);
		plugin.refreshSandboxOrigin();
		YamlConfiguration cfg = new YamlConfiguration();
		cfg.loadFromString("""
			plots:
			  Bob: [0, 0, 0, 31, 15, 31]
			""");
		plugin.installPlots(PlotBounds.readPlots(cfg));
		PlayerMock alice = server.addPlayer("Alice");
		Block bobsChest = world.getBlockAt(1, 64, 1);
		bobsChest.setType(Material.CHEST);

		BlockBreakEvent broken = new BlockBreakEvent(bobsChest, alice);
		PlayerInteractEvent opened = new PlayerInteractEvent(
			alice, Action.RIGHT_CLICK_BLOCK, null, bobsChest, BlockFace.UP);
		Bukkit.getPluginManager().callEvent(broken);
		Bukkit.getPluginManager().callEvent(opened);

		assertTrue(broken.isCancelled());
		assertTrue(opened.useInteractedBlock() == Event.Result.DENY);
	}
}

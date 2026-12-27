package net.zhuoweizhang.raspberryjuice;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketAddress;
import java.util.concurrent.atomic.AtomicInteger;

import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockbukkit.mockbukkit.MockBukkit;
import org.mockito.MockedStatic;

/**
 * A cuboid whose far edge is Integer.MAX_VALUE must end there. An int loop counter wraps past the
 * edge and never ends, and one block is small enough to pass every volume and chunk cap. The world
 * refuses to hand out more blocks than the cuboid holds, so a runaway loop fails instead of hanging.
 */
class RemoteSessionCuboidEdgeTest {

	private static final String X_EDGE = "2147483647,0,0,2147483647,0,0";
	private static final String Y_EDGE = "0,2147483647,0,0,2147483647,0";
	private static final String Z_EDGE = "0,0,2147483647,0,0,2147483647";

	private static RaspberryJuicePlugin plugin;

	@BeforeAll
	static void boot() {
		MockBukkit.mock();
		plugin = MockBukkit.load(RaspberryJuicePlugin.class);
	}

	@AfterAll
	static void shutdown() {
		MockBukkit.unmock();
	}

	@ParameterizedTest
	@ValueSource(strings = { X_EDGE, Y_EDGE, Z_EDGE })
	void oneBlockSetBlocks_atTheIntegerEdge_touchesOneBlock(String box) throws Exception {
		assertEquals(1, blocksTouchedBy("world.setBlocks(" + box + ",1)"));
	}

	@ParameterizedTest
	@ValueSource(strings = { X_EDGE, Y_EDGE, Z_EDGE })
	void oneBlockGetBlocks_atTheIntegerEdge_touchesOneBlock(String box) throws Exception {
		assertEquals(1, blocksTouchedBy("world.getBlocks(" + box + ")"));
	}

	@ParameterizedTest
	@ValueSource(strings = { X_EDGE, Y_EDGE, Z_EDGE })
	void oneBlockPlotReset_atTheIntegerEdge_touchesOneBlock(String box) throws Exception {
		YamlConfiguration config = new YamlConfiguration();
		config.loadFromString("plots:\n  Alice: [" + box + "]\n");
		PlotBounds plot = PlotBounds.readPlots(config).byName.values().iterator().next();
		AtomicInteger touched = new AtomicInteger();

		PlotReset.fill(oneBlockWorld(touched), plot, mock(RaspberryJuicePlugin.class), mock(BlockData.class));

		assertEquals(1, touched.get());
	}

	private static World oneBlockWorld(AtomicInteger touched) {
		Block block = mock(Block.class);
		World world = mock(World.class);
		when(world.getBlockAt(anyInt(), anyInt(), anyInt())).thenAnswer(call -> {
			if (touched.incrementAndGet() > 1) throw new IllegalStateException("ran past the cuboid");
			return block;
		});
		return world;
	}

	private static int blocksTouchedBy(String command) throws Exception {
		AtomicInteger touched = new AtomicInteger();
		World world = oneBlockWorld(touched);
		RemoteSession s = new RemoteSession(plugin, new FakeSocket()) {
			@Override protected void startThreads() { }
		};
		s.setOrigin(new Location(world, 0, 0, 0));
		// MockBukkit has no legacy id conversion; only the loop bounds are under test.
		try (MockedStatic<LegacyBlocks> legacy = mockStatic(LegacyBlocks.class)) {
			s.handleLine(command);
		}
		return touched.get();
	}

	private static final class FakeSocket extends Socket {
		private final InputStream in = new ByteArrayInputStream(new byte[0]);
		private final OutputStream out = new ByteArrayOutputStream();
		@Override public InputStream getInputStream() { return in; }
		@Override public OutputStream getOutputStream() { return out; }
		@Override public void setTcpNoDelay(boolean on) { }
		@Override public void setKeepAlive(boolean on) { }
		@Override public void setTrafficClass(int tc) { }
		@Override public SocketAddress getRemoteSocketAddress() { return null; }
	}
}

package net.zhuoweizhang.raspberryjuice;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

import org.bukkit.Location;
import org.bukkit.World;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.MockBukkit;
import org.mockbukkit.mockbukkit.ServerMock;

/**
 * close() runs on the server main thread, so whatever it waits for is a server freeze. These use
 * real sockets and the real I/O threads: the wait only exists when a thread is blocked in the kernel.
 */
class RemoteSessionCloseTest {

	/** Well under the seconds a stuck thread used to cost, well over a slow CI machine's jitter. */
	private static final long MAX_CLOSE_MS = 1_000;

	private RaspberryJuicePlugin plugin;
	private World world;
	private ServerSocket listener;
	private Socket client;

	@BeforeEach
	void boot() throws IOException {
		ServerMock server = MockBukkit.mock();
		plugin = MockBukkit.load(RaspberryJuicePlugin.class);
		world = server.addSimpleWorld("rj-close-test");
		listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
	}

	@AfterEach
	void shutdown() throws IOException {
		client.close();
		listener.close();
		plugin.sessions.clear();
		MockBukkit.unmock();
	}

	private RemoteSession connect() throws IOException {
		client = new Socket(listener.getInetAddress(), listener.getLocalPort());
		client.setSoTimeout(5_000);
		RemoteSession s = new RemoteSession(plugin, listener.accept());
		s.setOrigin(new Location(world, 0, 0, 0));
		return s;
	}

	@Test
	void clientThatStopsReading_doesNotStallClose() throws Exception {
		RemoteSession s = connect();
		// Fill both kernel socket buffers, so the output thread is blocked inside write().
		String chunk = "x".repeat(1 << 20);
		for (int i = 0; i < 32; i++) s.send(chunk);
		Thread.sleep(500);

		long start = System.nanoTime();
		s.close();
		long ms = (System.nanoTime() - start) / 1_000_000;

		assertTrue(ms < MAX_CLOSE_MS, "close() held the main thread for " + ms + " ms");
	}

	private void requireToken(String value) throws Exception {
		Field token = RaspberryJuicePlugin.class.getDeclaredField("authToken");
		token.setAccessible(true);
		token.set(plugin, value);
	}

	@Test
	void linesQueuedBehindALockout_doNotRun() throws Exception {
		requireToken("right");
		RemoteSession s = connect();
		for (int i = 0; i < 3; i++) s.enqueueInput("auth(wrong)");
		s.enqueueInput("auth(right)");
		s.enqueueInput("chat.post(ran after the lockout)");

		s.tick();

		Field authenticated = RemoteSession.class.getDeclaredField("authenticated");
		authenticated.setAccessible(true);
		assertFalse(authenticated.getBoolean(s), "a guess queued behind the third failure must not count");
	}

	/** Starts its I/O threads on demand, and gives them ample time to flush on a slow machine. */
	private static final class LateStartSession extends RemoteSession {
		LateStartSession(RaspberryJuicePlugin plugin, Socket socket) throws IOException {
			super(plugin, socket);
		}
		@Override protected void startThreads() { }
		void startIo() { super.startThreads(); }
		@Override long closeFlushMs() { return 5_000; }
	}

	@Test
	void repliesStillQueuedAtClose_reachTheClient() throws Exception {
		client = new Socket(listener.getInetAddress(), listener.getLocalPort());
		client.setSoTimeout(5_000);
		LateStartSession s = new LateStartSession(plugin, listener.accept());
		for (int i = 1; i <= 3; i++) s.send("reply " + i);

		// Stopped before the threads start, so only the final flush can deliver the queue.
		s.running = false;
		s.startIo();
		s.close();

		BufferedReader in = new BufferedReader(
			new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8));
		for (int i = 1; i <= 3; i++) assertEquals("reply " + i, in.readLine());
		assertNull(in.readLine(), "close() must close the connection");
	}
}

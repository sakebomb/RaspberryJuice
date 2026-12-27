package net.zhuoweizhang.raspberryjuice;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.Socket;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.inventory.ItemStack;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.Sign;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.sign.Side;
import org.bukkit.block.sign.SignSide;
import org.bukkit.entity.Arrow;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Mob;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.entity.Player;
import org.bukkit.event.entity.ProjectileHitEvent;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.util.Vector;

public class RemoteSession {

	/** IP_TOS bits requesting low-delay handling for the API socket. */
	private static final int IP_TOS_LOW_DELAY = 0x10;

	/** Default cap on commands processed per server tick before warning. */
	private static final int DEFAULT_MAX_COMMANDS_PER_TICK = 9000;

	private final LocationType locationType;

	private Location origin;

	// pure coordinate math bound to `origin`; rebuilt via updateOrigin() whenever origin changes
	private RelativeGeometry geometry;

	private Socket socket;

	private BufferedReader in;

	private BufferedWriter out;
	
	private Thread inThread;
	
	private Thread outThread;

	private ConcurrentLinkedQueue<String> inQueue = new ConcurrentLinkedQueue<String>();

	private LinkedBlockingQueue<String> outQueue = new LinkedBlockingQueue<String>(MAX_OUT_QUEUE);

	public volatile boolean running = true;

	public volatile boolean pendingRemoval = false;

	public RaspberryJuicePlugin plugin;

	protected ConcurrentLinkedQueue<PlayerInteractEvent> interactEventQueue = new ConcurrentLinkedQueue<PlayerInteractEvent>();

	protected ConcurrentLinkedQueue<AsyncChatEvent> chatPostedQueue = new ConcurrentLinkedQueue<AsyncChatEvent>();

	protected ConcurrentLinkedQueue<ProjectileHitEvent> projectileHitQueue = new ConcurrentLinkedQueue<ProjectileHitEvent>();

	// #13 reactive events, snapshotted at queue time (raw Bukkit events are transient/mutable).
	// LinkedBlockingQueue (O(1) size) so they can be bounded cheaply - see enqueueEvent.
	private static final int MAX_EVENTS_PER_QUEUE = 10000;
	protected java.util.Queue<RecordedEvent> moveQueue = new LinkedBlockingQueue<RecordedEvent>();
	protected java.util.Queue<RecordedEvent> blockPlaceQueue = new LinkedBlockingQueue<RecordedEvent>();
	protected java.util.Queue<RecordedEvent> blockBreakQueue = new LinkedBlockingQueue<RecordedEvent>();
	protected java.util.Queue<RecordedEvent> deathQueue = new LinkedBlockingQueue<RecordedEvent>();

	/** Snapshot of a player-triggered event: a location, the player name, and an optional block id (-1 = none). */
	static final class RecordedEvent {
		final Location loc;
		final String playerName;
		final int blockId;
		RecordedEvent(Location loc, String playerName, int blockId) {
			this.loc = loc;
			this.playerName = playerName;
			this.blockId = blockId;
		}
	}

	private int maxCommandsPerTick = DEFAULT_MAX_COMMANDS_PER_TICK;

	// cumulative blocks consumed by cuboid ops (getBlocks/setBlocks/clone) in the current tick;
	// reset to 0 at the top of every tick() and charged against getMaxBlocksPerTick().
	private long blocksUsedThisTick = 0;

	// distinct chunk columns touched by coordinate ops in the current tick; cleared at the top
	// of every tick() and charged against getMaxChunksPerTick(). Already-counted keys are free.
	private final java.util.Set<Long> chunksTouchedThisTick = new java.util.HashSet<Long>();

	// log the over-cap reject once: a session at the cap can still enqueue thousands of
	// coordinate commands per tick, and warning on every one is a log-flood DoS of its own (#58).
	private boolean chunkCapWarned = false;

	private volatile boolean closed = false;

	private Player attachedPlayer = null;

	// The player this connection has EXPLICITLY bound to via setPlayer(name), by UUID (stable across
	// relogs; a UUID compare is cheap enough for the per-event scoping hot path). null until bound.
	// Distinct from attachedPlayer, which latches to the host (first-online) player for command
	// execution: only an explicit bind is trusted for scoping reactive events (see isForCurrentPlayer).
	// Volatile: the chat event asks isForCurrentPlayer off the main thread.
	private volatile java.util.UUID boundPlayerId = null;

	// Plain list name from the last successful setPlayer. Null until then. A failed rebind does
	// not clear it. Plot lookup uses this string, not Player.getName(). #18
	private String boundPlayerName = null;

	// One sandbox reject warning per connection. A client can enqueue 9000 rejects a tick. #18
	private boolean plotWarned = false;

	// One sandbox-cap reject warning per connection. Distinct from the per-request max-blocks warning. #18
	private boolean capWarned = false;

	// One freeze reject warning per connection. Distinct from plotWarned. #18
	private boolean freezeWarned = false;

	// the per-session programmable agent (turtle), null until agent.spawn() is called
	private Agent agent = null;

	// ids of entities THIS session spawned (via world.spawnEntity). Only the owning session may
	// MUTATE an entity - so one client can't kill/move another client's mobs. Reads are open.
	// Also the lifetime spawn-count for max-entities-per-session (#57): ids stay in this set after
	// removeEntity so a client cannot reset the quota by deleting what it just spawned.
	// Main-thread-only access (all commands run on the tick), so a plain HashSet is fine.
	protected final java.util.Set<Integer> ownedEntities = new java.util.HashSet<Integer>();

	// log the over-cap reject once: a session at the cap can still enqueue thousands of spawn
	// commands per tick, and warning on every one is a log-flood DoS of its own (#57 review).
	private boolean entityCapWarned = false;

	// optional shared-secret auth (config auth-token): true from the start when no token is set
	private boolean authenticated = true;
	private int authFailures = 0;
	private static final int MAX_AUTH_FAILURES = 3;

	/** How long close() lets the output thread send its last lines: about one server tick, so a very
	 *  large backlog can be cut off. Tests override it so a slow machine can't fail them. */
	long closeFlushMs() {
		return 50;
	}

	// protocol.escape(1) opts this session into WireText escaping of free text (#59)
	private boolean escapeText = false;

	// failed setPlayer authorizations over the whole connection (only counted when a token is
	// required). A successful bind does not reset it: a student could otherwise bind with their own
	// token between guesses at a classmate's. Closes the connection at the threshold. #51
	private int setPlayerAuthFailures = 0;
	private static final int MAX_SETPLAYER_AUTH_FAILURES = 3;

	// wrong classroom-teacher-token attempts on classroom.* commands. A separate counter from
	// setPlayerAuthFailures so guessing one secret does not spend the other's attempts. #18
	private int classroomTeacherAuthFailures = 0;
	private static final int MAX_CLASSROOM_TEACHER_AUTH_FAILURES = 3;

	// Per-connection socket I/O safety caps: bound the memory one client can force us to hold so a
	// single connection can't OOM the server via a giant unterminated line, an input flood faster
	// than the tick loop can drain (maxCommandsPerTick/tick), or a pile of unread responses. These
	// are DoS guards distinct from max-blocks/max-blocks-per-tick (which bound cuboid *volume*).
	static final int MAX_LINE_LENGTH = 16384;  // longest accepted command line, in chars (pkg-private: tests reference it)
	static final int MAX_IN_QUEUE = 100000;    // max unprocessed inbound commands backlogged
	static final int MAX_OUT_QUEUE = 100000;   // max queued outbound responses

	// O(1) running count of inQueue (ConcurrentLinkedQueue.size() is O(n)); producer=InputThread,
	// consumer=tick(), so an AtomicInteger keeps the cap check off the linear-scan path.
	private final java.util.concurrent.atomic.AtomicInteger inQueueSize = new java.util.concurrent.atomic.AtomicInteger();

	/** One protocol command's parsing + execution. Bodies throw only unchecked exceptions, which
	 *  handleCommand's outer catch turns into a "Fail" response - same as the former handle* chain. */
	@FunctionalInterface
	interface CommandHandler {
		void handle(String[] args, World world, Server server);
	}

	// Command name -> handler, replacing the old seven-way if/else dispatch ladder (#46). Built once
	// per session from method references; lookup in handleCommand is O(1).
	private final java.util.Map<String, CommandHandler> commandRegistry = buildCommandRegistry();

	public RemoteSession(RaspberryJuicePlugin plugin, Socket socket) throws IOException {
		this.socket = socket;
		this.plugin = plugin;
		this.locationType = plugin.getLocationType();
		int sandboxCommands = plugin.getSandboxMaxCommandsPerTick();
		if (plugin.isSandboxEnabled() && sandboxCommands > 0) {
			this.maxCommandsPerTick = sandboxCommands;
		}
		String token = plugin.getAuthToken();
		this.authenticated = (token == null || token.isEmpty()); // require auth only if a token is configured
		init();
	}

	public void init() throws IOException {
		socket.setTcpNoDelay(true);
		socket.setKeepAlive(true);
		socket.setTrafficClass(IP_TOS_LOW_DELAY);
		this.in = new BufferedReader(new InputStreamReader(socket.getInputStream(), "UTF-8"));
		this.out = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), "UTF-8"));
		startThreads();
		plugin.getLogger().info("Opened connection to" + socket.getRemoteSocketAddress() + ".");
	}

	protected void startThreads() {
		inThread = new Thread(new InputThread());
		inThread.start();
		outThread = new Thread(new OutputThread());
		outThread.start();
	}


	public Location getOrigin() {
		return origin;
	}

	// the session's coordinate math, bound to the current origin (see updateOrigin)
	RelativeGeometry geometry() {
		return geometry;
	}

	public void setOrigin(Location origin) {
		updateOrigin(origin);
	}

	// the sole writer of `origin` - keeps origin and its geometry in lockstep
	private void updateOrigin(Location o) {
		this.origin = o;
		this.geometry = new RelativeGeometry(o);
	}

	public Socket getSocket() {
		return socket;
	}

	public void queuePlayerInteractEvent(PlayerInteractEvent event) {
		interactEventQueue.add(event);
	}

	public void queueChatPostedEvent(AsyncChatEvent event) {
		chatPostedQueue.add(event);
	}

	public void queuePlayerMove(Player p, Location to) {
		enqueueEvent(moveQueue, new RecordedEvent(to.clone(), PlainText.plain(p.playerListName()), -1));
	}

	public void queueBlockBreak(Player p, Block block) {
		enqueueEvent(blockBreakQueue, new RecordedEvent(block.getLocation(), PlainText.plain(p.playerListName()), LegacyBlocks.legacyId(block)));
	}

	public void queueBlockPlace(Player p, Block block) {
		enqueueEvent(blockPlaceQueue, new RecordedEvent(block.getLocation(), PlainText.plain(p.playerListName()), LegacyBlocks.legacyId(block)));
	}

	public void queuePlayerDeath(Player p) {
		enqueueEvent(deathQueue, new RecordedEvent(p.getLocation(), PlainText.plain(p.playerListName()), -1));
	}

	/** Adds an event, dropping the oldest first so an unpolled queue can't exhaust memory. */
	private void enqueueEvent(java.util.Queue<RecordedEvent> queue, RecordedEvent e) {
		while (queue.size() >= MAX_EVENTS_PER_QUEUE) queue.poll();
		queue.add(e);
	}
	
	public void queueProjectileHitEvent(ProjectileHitEvent event) {

		if (event.getEntityType() == EntityType.ARROW) {
			Arrow arrow = (Arrow) event.getEntity();
			if (arrow.getShooter() instanceof Player) {
				projectileHitQueue.add(event);
			}
		}
	}

	/** called from the server main thread */
	public void tick() {
		if (origin == null) {
			// Same origin block as RaspberryJuicePlugin.refreshSandboxOrigin(). Restart after moving spawn.
			switch (locationType) {
				case ABSOLUTE:
					updateOrigin(new Location(plugin.getServer().getWorlds().get(0), 0, 0, 0));
					break;
				case RELATIVE:
					updateOrigin(plugin.getServer().getWorlds().get(0).getSpawnLocation());
					break;
				default:
					throw new IllegalArgumentException("Unknown location type " + locationType);
			}
		}
		blocksUsedThisTick = 0; // reset the per-tick cuboid budget before draining the queue
		chunksTouchedThisTick.clear(); // reset the per-tick distinct-chunk budget (#58)
		int processedCount = 0;
		String message;
		while ((message = inQueue.poll()) != null) {
			inQueueSize.decrementAndGet();
			handleLine(message);
			if (closed) break; // a lockout closed the session; lines queued behind it must not run
			processedCount++;
			if (processedCount >= maxCommandsPerTick) {
				plugin.getLogger().warning("Over " + maxCommandsPerTick +
					" commands were queued - deferring " + inQueueSize.get() + " to next tick");
				break;
			}
		}

		if (!running && inQueue.size() <= 0) {
			pendingRemoval = true;
		}
	}

	/** Enqueues an inbound command, bounding the backlog so a client flooding faster than the tick
	 *  loop drains it (maxCommandsPerTick/tick) can't grow server memory without limit. Over the cap
	 *  the connection is stopped. Returns false (and stops the session) on overflow. Visible for testing. */
	boolean enqueueInput(String line) {
		if (inQueueSize.get() >= MAX_IN_QUEUE) {
			plugin.getLogger().warning("Input backlog over " + MAX_IN_QUEUE + " from "
				+ socket.getRemoteSocketAddress() + " - flooding faster than we can process; closing connection.");
			running = false;
			return false;
		}
		inQueue.add(line);
		inQueueSize.incrementAndGet();
		return true;
	}

	/** Reads one line, capping its length so a client can't exhaust memory with an unterminated line
	 *  (BufferedReader.readLine buffers without bound). Tolerates CRLF. Returns null on EOF or when the
	 *  cap is exceeded - either way the caller stops reading. Visible for testing. */
	String readBoundedLine(BufferedReader reader) throws IOException {
		StringBuilder sb = new StringBuilder();
		int c;
		while ((c = reader.read()) != -1) {
			if (c == '\n') return sb.toString();
			if (c == '\r') continue; // tolerate CRLF line endings
			sb.append((char) c);
			if (sb.length() > MAX_LINE_LENGTH) {
				plugin.getLogger().warning("Command line over " + MAX_LINE_LENGTH + " chars from "
					+ socket.getRemoteSocketAddress() + " - closing connection.");
				return null;
			}
		}
		return sb.length() > 0 ? sb.toString() : null; // trailing partial before EOF, else EOF
	}

	protected void handleLine(String line) {
		int openParen = line.indexOf("(");
		// reject malformed input up front so a single bad packet can't throw out of the tick loop
		if (openParen < 0 || !line.endsWith(")")) {
			plugin.getLogger().warning("Ignoring malformed command: " + line);
			send("Fail");
			return;
		}
		String methodName = line.substring(0, openParen);
		// split args on commas; only a session that opted into escaping can put one in a value
		String argText = line.substring(openParen + 1, line.length() - 1);
		String[] args = escapeText ? WireText.splitArgs(argText) : argText.split(",");
		handleCommand(methodName, args);
	}

	protected void handleCommand(String c, String[] args) {

		// optional auth handshake: auth(<token>) is always handled; until authenticated, every
		// other command is rejected (so an unauthorized connection can do nothing).
		if (c.equals("auth")) {
			tryAuth(args);
			return;
		}
		if (!authenticated) {
			send("Fail");
			return;
		}

		try {
			// get the server
			Server server = plugin.getServer();

			// get the world
			World world = origin.getWorld();
			// O(1) registry lookup replaces the former seven-way handle*() if/else ladder (#46).
			CommandHandler handler = commandRegistry.get(c);
			if (handler == null) {
				plugin.getLogger().warning(c + " is not supported.");
				send("Fail");
				return;
			}
			if (rejectFrozenBeforeHandler(c)) return;
			handler.handle(args, world, server);
		} catch (Exception e) {
			//log with the offending command and full context instead of dumping to stdout
			plugin.getLogger().log(java.util.logging.Level.WARNING, "Error handling command: " + c, e);
			send("Fail");
		}
	}

	/** Handle the auth(<token>) handshake: constant-time compare, kick after too many failures. */
	private void tryAuth(String[] args) {
		if (authenticated) {
			send("1");
			return;
		}
		String provided = args.length > 0 ? args[0] : "";
		byte[] a = provided.getBytes(java.nio.charset.StandardCharsets.UTF_8);
		byte[] b = plugin.getAuthToken().getBytes(java.nio.charset.StandardCharsets.UTF_8);
		if (java.security.MessageDigest.isEqual(a, b)) {
			authenticated = true;
			send("1");
		} else {
			authFailures++;
			send("Fail");
			if (authFailures >= MAX_AUTH_FAILURES) {
				plugin.getLogger().warning("Closing " + socket.getRemoteSocketAddress()
					+ " after " + authFailures + " failed auth attempts.");
				close();
			}
		}
	}

	// Builds the command name -> handler map (#46). Grouped by domain for readability; a
	// LinkedHashMap keeps a stable, greppable order. Each value is a method reference to a small
	// cmd* method holding what was previously one branch of a handle* if/else ladder.
	private java.util.Map<String, CommandHandler> buildCommandRegistry() {
		java.util.Map<String, CommandHandler> r = new java.util.LinkedHashMap<>();

		// world.* blocks + bulk-entity queries
		r.put("world.getBlock", this::cmdWorldGetBlock);
		r.put("world.getBlocks", this::cmdWorldGetBlocks);
		r.put("world.getBlockWithData", this::cmdWorldGetBlockWithData);
		r.put("world.setBlock", this::cmdWorldSetBlock);
		r.put("world.setBlocks", this::cmdWorldSetBlocks);
		r.put("world.getPlayerIds", this::cmdWorldGetPlayerIds);
		r.put("world.getPlayerId", this::cmdWorldGetPlayerId);
		r.put("entity.getName", this::cmdEntityGetName);
		r.put("world.getEntities", this::cmdWorldGetEntities);
		r.put("world.removeEntity", this::cmdWorldRemoveEntity);
		r.put("world.removeEntities", this::cmdWorldRemoveEntities);
		r.put("world.getHeight", this::cmdWorldGetHeight);
		r.put("world.setSign", this::cmdWorldSetSign);
		r.put("world.spawnEntity", this::cmdWorldSpawnEntity);
		r.put("world.getEntityTypes", this::cmdWorldGetEntityTypes);

		// world & player control (#15)
		r.put("world.setTime", this::cmdWorldSetTime);
		r.put("world.getTime", this::cmdWorldGetTime);
		r.put("world.setWeather", this::cmdWorldSetWeather);
		r.put("world.clone", this::cmdWorldClone);
		r.put("player.setGameMode", this::cmdPlayerSetGameMode);
		r.put("player.give", this::cmdPlayerGive);

		// chat + session identity
		r.put("chat.post", this::cmdChatPost);
		r.put("setPlayer", this::cmdSetPlayer);
		r.put("protocol.escape", this::cmdProtocolEscape);

		// teacher commands, authorized by classroom-teacher-token (#18)
		r.put("classroom.freeze", this::cmdClassroomFreeze);
		r.put("classroom.unfreeze", this::cmdClassroomUnfreeze);
		r.put("classroom.reset", this::cmdClassroomReset);

		// event polls: global, per-entity, per-player, and the #13 snapshot streams
		r.put("events.clear", this::cmdEventsClear);
		r.put("events.block.hits", this::cmdEventsBlockHits);
		r.put("events.chat.posts", this::cmdEventsChatPosts);
		r.put("events.projectile.hits", this::cmdEventsProjectileHits);
		r.put("entity.events.clear", this::cmdEntityEventsClear);
		r.put("entity.events.block.hits", this::cmdEntityEventsBlockHits);
		r.put("entity.events.chat.posts", this::cmdEntityEventsChatPosts);
		r.put("entity.events.projectile.hits", this::cmdEntityEventsProjectileHits);
		r.put("player.events.block.hits", this::cmdPlayerEventsBlockHits);
		r.put("player.events.chat.posts", this::cmdPlayerEventsChatPosts);
		r.put("player.events.projectile.hits", this::cmdPlayerEventsProjectileHits);
		r.put("player.events.clear", this::cmdPlayerEventsClear);
		r.put("events.player.moves", this::cmdEventsPlayerMoves);
		r.put("events.block.places", this::cmdEventsBlockPlaces);
		r.put("events.block.breaks", this::cmdEventsBlockBreaks);
		r.put("events.player.deaths", this::cmdEventsPlayerDeaths);

		// player.* pose + queries
		r.put("player.getTile", this::cmdPlayerGetTile);
		r.put("player.setTile", this::cmdPlayerSetTile);
		r.put("player.getAbsPos", this::cmdPlayerGetAbsPos);
		r.put("player.setAbsPos", this::cmdPlayerSetAbsPos);
		r.put("player.getPos", this::cmdPlayerGetPos);
		r.put("player.setPos", this::cmdPlayerSetPos);
		r.put("player.setDirection", this::cmdPlayerSetDirection);
		r.put("player.getDirection", this::cmdPlayerGetDirection);
		r.put("player.setRotation", this::cmdPlayerSetRotation);
		r.put("player.getRotation", this::cmdPlayerGetRotation);
		r.put("player.setPitch", this::cmdPlayerSetPitch);
		r.put("player.getPitch", this::cmdPlayerGetPitch);
		r.put("player.getEntities", this::cmdPlayerGetEntities);
		r.put("player.removeEntities", this::cmdPlayerRemoveEntities);

		// entity.* pose + queries (id-targeted; mutators are ownership-gated via controllableEntity)
		r.put("entity.getTile", this::cmdEntityGetTile);
		r.put("entity.setTile", this::cmdEntitySetTile);
		r.put("entity.getPos", this::cmdEntityGetPos);
		r.put("entity.setPos", this::cmdEntitySetPos);
		r.put("entity.setDirection", this::cmdEntitySetDirection);
		r.put("entity.getDirection", this::cmdEntityGetDirection);
		r.put("entity.setRotation", this::cmdEntitySetRotation);
		r.put("entity.getRotation", this::cmdEntityGetRotation);
		r.put("entity.setPitch", this::cmdEntitySetPitch);
		r.put("entity.getPitch", this::cmdEntityGetPitch);
		r.put("entity.getEntities", this::cmdEntityGetEntities);
		r.put("entity.removeEntities", this::cmdEntityRemoveEntities);

		// entity/mob control (#14)
		r.put("entity.moveTo", this::cmdEntityMoveTo);
		r.put("entity.lookAt", this::cmdEntityLookAt);
		r.put("entity.getHealth", this::cmdEntityGetHealth);
		r.put("entity.setHealth", this::cmdEntitySetHealth);
		r.put("entity.setName", this::cmdEntitySetName);
		r.put("entity.setAI", this::cmdEntitySetAI);

		// programmable agent / turtle
		r.put("agent.spawn", this::cmdAgentSpawn);
		r.put("agent.despawn", this::cmdAgentDespawn);
		r.put("agent.getPos", this::cmdAgentGetPos);
		r.put("agent.getRotation", this::cmdAgentGetRotation);
		r.put("agent.forward", this::cmdAgentForward);
		r.put("agent.back", this::cmdAgentBack);
		r.put("agent.up", this::cmdAgentUp);
		r.put("agent.down", this::cmdAgentDown);
		r.put("agent.turnLeft", this::cmdAgentTurnLeft);
		r.put("agent.turnRight", this::cmdAgentTurnRight);
		r.put("agent.setBlock", this::cmdAgentSetBlock);

		return java.util.Collections.unmodifiableMap(r);
	}

	// ==== command handlers: world blocks + bulk-entity queries ====

	void cmdWorldGetBlock(String[] args, World world, Server server) {
		Location loc = geometry.parseRelativeBlockLocation(args[0], args[1], args[2]);
		if (rejectSandbox(loc, "world.getBlock", true)) return;
		if (rejectChunk(loc, "world.getBlock", true)) return;
		send(LegacyBlocks.legacyId(world.getBlockAt(loc)));
	}

	void cmdWorldGetBlocks(String[] args, World world, Server server) {
		Location loc1 = geometry.parseRelativeBlockLocation(args[0], args[1], args[2]);
		Location loc2 = geometry.parseRelativeBlockLocation(args[3], args[4], args[5]);
		if (rejectSandboxCuboid(loc1, loc2, "world.getBlocks", true)) return;
		if (rejectBlockLimit(loc1, loc2, "world.getBlocks", true)) return;
		if (rejectCuboidChunks(loc1, loc2, "world.getBlocks", true)) return;
		if (rejectBlockBudget(RelativeGeometry.blockVolume(loc1, loc2), "world.getBlocks", true)) return;
		send(getBlocks(loc1, loc2));
	}

	void cmdWorldGetBlockWithData(String[] args, World world, Server server) {
		Location loc = geometry.parseRelativeBlockLocation(args[0], args[1], args[2]);
		if (rejectSandbox(loc, "world.getBlockWithData", true)) return;
		if (rejectChunk(loc, "world.getBlockWithData", true)) return;
		Block block = world.getBlockAt(loc);
		send(LegacyBlocks.legacyId(block) + "," + LegacyBlocks.legacyData(block));
	}

	void cmdWorldSetBlock(String[] args, World world, Server server) {
		Location loc = geometry.parseRelativeBlockLocation(args[0], args[1], args[2]);
		if (rejectSandbox(loc, "world.setBlock", false)) return;
		if (rejectChunk(loc, "world.setBlock", false)) return;
		updateBlock(world, loc, Integer.parseInt(args[3]), (args.length > 4? Byte.parseByte(args[4]) : (byte) 0));
	}

	void cmdWorldSetBlocks(String[] args, World world, Server server) {
		Location loc1 = geometry.parseRelativeBlockLocation(args[0], args[1], args[2]);
		Location loc2 = geometry.parseRelativeBlockLocation(args[3], args[4], args[5]);
		int blockType = Integer.parseInt(args[6]);
		byte data = args.length > 7? Byte.parseByte(args[7]) : (byte) 0;
		if (rejectSandboxCuboid(loc1, loc2, "world.setBlocks", false)) return;
		if (rejectBlockLimit(loc1, loc2, "world.setBlocks", false)) return;
		if (rejectCuboidChunks(loc1, loc2, "world.setBlocks", false)) return;
		if (rejectBlockBudget(RelativeGeometry.blockVolume(loc1, loc2), "world.setBlocks", false)) return;
		setCuboid(loc1, loc2, blockType, data);
	}

	void cmdWorldGetPlayerIds(String[] args, World world, Server server) {
		StringBuilder bdr = new StringBuilder();
		Collection<? extends Player> players = Bukkit.getOnlinePlayers();
		if (players.size() > 0) {
			for (Player p: players) {
				bdr.append(p.getEntityId());
				bdr.append("|");
			}
			bdr.deleteCharAt(bdr.length()-1);
			send(bdr.toString());
		} else {
			send("Fail");
		}
	}

	void cmdWorldGetPlayerId(String[] args, World world, Server server) {
		Player p = plugin.getNamedPlayer(args[0]);
		if (p != null) {
			send(p.getEntityId());
		} else {
			plugin.getLogger().info("Player [" + args[0] + "] not found.");
			send("Fail");
		}
	}

	void cmdEntityGetName(String[] args, World world, Server server) {
		Entity e = plugin.getEntity(Integer.parseInt(args[0]));
		if (e == null) {
			plugin.getLogger().info("Player (or Entity) [" + args[0] + "] not found in entity.getName.");
			send("Fail");
		} else if (rejectEntityRead(e, "entity.getName")) {
			return;
		} else if (e instanceof Player) {
			Player p = (Player) e;
			//sending list name because plugin.getNamedPlayer() uses list name
			send(wireText(PlainText.plain(p.playerListName())));
		} else if (e != null) {
			send(wireText(e.getName()));
		}
	}

	void cmdWorldGetEntities(String[] args, World world, Server server) {
		if (rejectUnplotted("world.getEntities", "")) return;
		int entityType = Integer.parseInt(args[0]);
		send(getEntities(world, entityType));
	}

	void cmdWorldRemoveEntity(String[] args, World world, Server server) {
		if (rejectUnplotted("world.removeEntity", "0")) return;
		int id = Integer.parseInt(args[0]);
		int result = 0;
		for (Entity e : world.getEntities()) {
			if (e.getEntityId() == id)
			{
				if (removableEntity(e) && inCurrentPlot(e)) { e.remove(); result = 1; }
				break;
			}
		}
		send(result);
	}

	void cmdWorldRemoveEntities(String[] args, World world, Server server) {
		if (rejectUnplotted("world.removeEntities", "0")) return;
		int entityType = Integer.parseInt(args[0]);
		int removedEntitiesCount = 0;
		for (Entity e : world.getEntities()) {
			if ((entityType == -1 || LegacyEntities.typeId(e.getType()) == entityType)
				&& removableEntity(e) && inCurrentPlot(e))
			{
				e.remove();
				removedEntitiesCount++;
			}
		}
		send(removedEntitiesCount);
	}

	// ==== command handlers: chat + session identity ====

	void cmdChatPost(String[] args, World world, Server server) {
		//create chat message from args as it was split by ,
		String chatMessage = "";
		int count;
		for(count=0;count<args.length;count++){
			chatMessage = chatMessage + args[count] + ",";
		}
		chatMessage = chatMessage.substring(0, chatMessage.length() - 1);
		//interpret legacy section (§) colour codes so chat.post renders as it did with broadcastMessage(String)
		server.broadcast(PlainText.legacy(chatMessage));
	}

	// protocol.escape(1|0): turn WireText escaping of free text on or off for this session (#59).
	// Replies "1" so a client can tell this server supports it; an older server replies "Fail".
	void cmdProtocolEscape(String[] args, World world, Server server) {
		if (!"1".equals(args[0]) && !"0".equals(args[0])) {
			send("Fail");
			return;
		}
		escapeText = "1".equals(args[0]);
		send("1");
	}

	// A free-text value as it goes on the wire: escaped if this session opted in, else as is.
	private String wireText(String value) {
		return escapeText ? WireText.escape(value) : value;
	}

	// setPlayer(name[,token]): bind this connection to a named online player. Drives both command
	// execution (attachedPlayer) and reactive-event scoping (boundPlayerId, matched by UUID so it
	// survives relogs). Replies "1" on success, "Fail" if that player isn't online (#44).
	//
	// When player-tokens has entries (#47) or plots are on, the bind is fail-closed: it succeeds only
	// if the target is listed AND the supplied token matches. An unlisted player or a wrong/missing
	// token gets "Fail" and leaves the binding as it was, so it cannot observe that player's event
	// feed. With neither configured, any online player binds by name.
	void cmdSetPlayer(String[] args, World world, Server server) {
		Player target = plugin.getNamedPlayer(args.length > 0 ? args[0] : null);
		if (target == null) {
			send("Fail");
			return;
		}
		if (plugin.requiresPlayerToken() && !isAuthorizedToBind(args)) {
			send("Fail");
			registerBindFailure();
			return;
		}
		attachedPlayer = target;
		boundPlayerId = target.getUniqueId();
		boundPlayerName = PlainText.plain(target.playerListName());
		send("1");
	}

	// Count a rejected authorized-bind attempt and, at the threshold, close the connection so a
	// weak per-player token can't be brute-forced over the socket. Mirrors tryAuth's lockout. #51
	private void registerBindFailure() {
		setPlayerAuthFailures++;
		if (setPlayerAuthFailures >= MAX_SETPLAYER_AUTH_FAILURES) {
			plugin.getLogger().warning("Closing " + socket.getRemoteSocketAddress()
				+ " after " + setPlayerAuthFailures + " failed setPlayer authorizations.");
			close();
		}
	}

	// Does this setPlayer request carry the right token for the target player? True only when the
	// player is listed in player-tokens AND the supplied second arg matches (constant-time compare,
	// same as the auth handshake). An unlisted player returns false -> fail closed. #47
	// Looked up by the name being bound (the list name), which is also the plot key: by account name,
	// a student with a changeable list name could open a classmate's plot with their own token.
	private boolean isAuthorizedToBind(String[] args) {
		String expected = plugin.getPlayerToken(args[0]);
		if (expected == null) return false; // player not listed -> not bindable
		String provided = args.length > 1 ? args[1] : "";
		byte[] a = provided.getBytes(java.nio.charset.StandardCharsets.UTF_8);
		byte[] b = expected.getBytes(java.nio.charset.StandardCharsets.UTF_8);
		return java.security.MessageDigest.isEqual(a, b);
	}

	// ==== command handlers: classroom teacher commands (#18) ====
	// classroom.<cmd>(name,token). The token is the only authorization: the caller's own binding,
	// plot, and freeze bit do not matter. "1" only when the matching /rj command would do the work.

	void cmdClassroomFreeze(String[] args, World world, Server server) {
		setFrozenByTeacher(args, true);
	}

	void cmdClassroomUnfreeze(String[] args, World world, Server server) {
		setFrozenByTeacher(args, false);
	}

	void cmdClassroomReset(String[] args, World world, Server server) {
		if (!isTeacherAuthorized(args)) return;
		if (!PlotReset.reset(plugin, args[0], text -> { })) {
			send("Fail");
			return;
		}
		logTeacherAction("classroom.reset", args[0]);
		send("1");
	}

	private void setFrozenByTeacher(String[] args, boolean freeze) {
		if (!isTeacherAuthorized(args)) return;
		Player target = freeze ? plugin.getNamedPlayer(args[0]) : null;
		if (freeze ? target == null : !plugin.unfreeze(args[0])) {
			send("Fail");
			return;
		}
		if (freeze) plugin.freeze(target);
		logTeacherAction(freeze ? "classroom.freeze" : "classroom.unfreeze", args[0]);
		send("1");
	}

	// The server already logs who ran /rj; this is the same record for the socket form. Only after
	// the work ran, so the target is a configured plot or a player's name, never raw input.
	private void logTeacherAction(String command, String target) {
		String caller = boundPlayerName == null ? "an unbound session" : boundPlayerName;
		plugin.getLogger().info(command + " " + target + " by " + caller
			+ " from " + socket.getRemoteSocketAddress() + ".");
	}

	// Sends "Fail" and returns false unless args[1] matches classroom-teacher-token (constant-time).
	// An unconfigured token denies without a strike: there is no secret to guess. A mismatch strikes,
	// and the third strike closes the connection. Never log the supplied token.
	private boolean isTeacherAuthorized(String[] args) {
		String expected = plugin.getClassroomTeacherToken();
		if (expected.isEmpty()) {
			send("Fail");
			return false;
		}
		String provided = args.length > 1 ? args[1] : "";
		byte[] a = provided.getBytes(java.nio.charset.StandardCharsets.UTF_8);
		byte[] b = expected.getBytes(java.nio.charset.StandardCharsets.UTF_8);
		if (java.security.MessageDigest.isEqual(a, b)) return true;
		send("Fail");
		classroomTeacherAuthFailures++;
		if (classroomTeacherAuthFailures >= MAX_CLASSROOM_TEACHER_AUTH_FAILURES) {
			plugin.getLogger().warning("Closing " + socket.getRemoteSocketAddress()
				+ " after " + classroomTeacherAuthFailures + " failed classroom teacher-token attempts.");
			close();
		}
		return false;
	}

	// ==== command handlers: event polls (global / per-entity / per-player) ====

	void cmdEventsClear(String[] args, World world, Server server) {
		interactEventQueue.clear();
		chatPostedQueue.clear();
		projectileHitQueue.clear();
		moveQueue.clear();
		blockPlaceQueue.clear();
		blockBreakQueue.clear();
		deathQueue.clear();
	}

	void cmdEventsBlockHits(String[] args, World world, Server server) {
		send(getBlockHits());
	}

	void cmdEventsChatPosts(String[] args, World world, Server server) {
		send(getChatPosts());
	}

	void cmdEventsProjectileHits(String[] args, World world, Server server) {
		send(getProjectileHits());
	}

	void cmdEntityEventsClear(String[] args, World world, Server server) {
		int entityId = Integer.parseInt(args[0]);
		clearEntityEvents(entityId);
	}

	void cmdEntityEventsBlockHits(String[] args, World world, Server server) {
		int entityId = Integer.parseInt(args[0]);
		send(getBlockHits(entityId));
	}

	void cmdEntityEventsChatPosts(String[] args, World world, Server server) {
		int entityId = Integer.parseInt(args[0]);
		send(getChatPosts(entityId));
	}

	void cmdEntityEventsProjectileHits(String[] args, World world, Server server) {
		int entityId = Integer.parseInt(args[0]);
		send(getProjectileHits(entityId));
	}

	void cmdPlayerEventsBlockHits(String[] args, World world, Server server) {
		if (rejectUnplotted("player.events.block.hits", "")) return;
		Player currentPlayer = getCurrentPlayer();
		send(getBlockHits(currentPlayer.getEntityId()));
	}

	void cmdPlayerEventsChatPosts(String[] args, World world, Server server) {
		if (rejectUnplotted("player.events.chat.posts", "")) return;
		Player currentPlayer = getCurrentPlayer();
		send(getChatPosts(currentPlayer.getEntityId()));
	}

	void cmdPlayerEventsProjectileHits(String[] args, World world, Server server) {
		if (rejectUnplotted("player.events.projectile.hits", "")) return;
		Player currentPlayer = getCurrentPlayer();
		send(getProjectileHits(currentPlayer.getEntityId()));
	}

	void cmdPlayerEventsClear(String[] args, World world, Server server) {
		if (rejectUnplotted("player.events.clear", null)) return;
		Player currentPlayer = getCurrentPlayer();
		clearEntityEvents(currentPlayer.getEntityId());
	}

	// ==== command handlers: player.* pose + queries ====

	void cmdPlayerGetTile(String[] args, World world, Server server) {
		if (rejectUnplotted("player.getTile", "Fail")) return;
		send(entityGetTile(getCurrentPlayer()));
	}

	void cmdPlayerSetTile(String[] args, World world, Server server) {
		if (rejectUnplotted("player.setTile", null)) return;
		entitySetTile(getCurrentPlayer(), args[0], args[1], args[2]);
	}

	void cmdPlayerGetAbsPos(String[] args, World world, Server server) {
		if (rejectUnplotted("player.getAbsPos", "Fail")) return;
		Player currentPlayer = getCurrentPlayer();
		//send absolute coordinates as "x,y,z" (not Location.toString())
		Location loc = currentPlayer.getLocation();
		send(loc.getX() + "," + loc.getY() + "," + loc.getZ());
	}

	void cmdPlayerSetAbsPos(String[] args, World world, Server server) {
		if (rejectUnplotted("player.setAbsPos", null)) return;
		String x = args[0], y = args[1], z = args[2];
		Player currentPlayer = getCurrentPlayer();
		//get players current location, so when they are moved we will use the same pitch and yaw (rotation)
		Location loc = currentPlayer.getLocation();
		loc.setX(Double.parseDouble(x));
		loc.setY(Double.parseDouble(y));
		loc.setZ(Double.parseDouble(z));
		if (rejectSandbox(loc, "player.setAbsPos", false)) return;
		if (rejectChunk(loc, "player.setAbsPos", false)) return;
		currentPlayer.teleport(loc);
	}

	void cmdPlayerGetPos(String[] args, World world, Server server) {
		if (rejectUnplotted("player.getPos", "Fail")) return;
		send(entityGetPos(getCurrentPlayer()));
	}

	void cmdPlayerSetPos(String[] args, World world, Server server) {
		if (rejectUnplotted("player.setPos", null)) return;
		entitySetPos(getCurrentPlayer(), args[0], args[1], args[2]);
	}

	void cmdPlayerSetDirection(String[] args, World world, Server server) {
		if (rejectUnplotted("player.setDirection", null)) return;
		entitySetDirection(getCurrentPlayer(), args[0], args[1], args[2]);
	}

	void cmdPlayerGetDirection(String[] args, World world, Server server) {
		if (rejectUnplotted("player.getDirection", "Fail")) return;
		send(entityGetDirection(getCurrentPlayer()));
	}

	void cmdPlayerSetRotation(String[] args, World world, Server server) {
		if (rejectUnplotted("player.setRotation", null)) return;
		entitySetRotation(getCurrentPlayer(), args[0]);
	}

	// player.getRotation flips a negative yaw to positive (flipYaw=true) - the sole player-vs-entity
	// asymmetry; entity.getRotation passes false.
	void cmdPlayerGetRotation(String[] args, World world, Server server) {
		if (rejectUnplotted("player.getRotation", "Fail")) return;
		send(entityGetRotation(getCurrentPlayer(), true));
	}

	void cmdPlayerSetPitch(String[] args, World world, Server server) {
		if (rejectUnplotted("player.setPitch", null)) return;
		entitySetPitch(getCurrentPlayer(), args[0]);
	}

	void cmdPlayerGetPitch(String[] args, World world, Server server) {
		if (rejectUnplotted("player.getPitch", "Fail")) return;
		send(entityGetPitch(getCurrentPlayer()));
	}

	void cmdPlayerGetEntities(String[] args, World world, Server server) {
		if (rejectUnplotted("player.getEntities", "")) return;
		Player currentPlayer = getCurrentPlayer();
		int distance = Integer.parseInt(args[0]);
		int entityTypeId = Integer.parseInt(args[1]);

		send(getEntities(world, currentPlayer.getEntityId(), distance, entityTypeId));
	}

	void cmdPlayerRemoveEntities(String[] args, World world, Server server) {
		if (rejectUnplotted("player.removeEntities", "0")) return;
		Player currentPlayer = getCurrentPlayer();
		int distance = Integer.parseInt(args[0]);
		int entityType = Integer.parseInt(args[1]);

		send(removeEntities(world, currentPlayer.getEntityId(), distance, entityType));
	}

	// ==== command handlers: entity.* pose + queries, world height/sign/spawn ====
	// "get" queries resolve any entity by id (with plots on, only inside the plot); "set" mutators go through
	// controllableEntity (ownership-gated, players excluded). setTile/setPos send "Fail" on a
	// missing/uncontrollable entity; setDirection/setRotation/setPitch stay silent (entitySkipped false).

	void cmdWorldGetHeight(String[] args, World world, Server server) {
		Location loc = geometry.parseRelativeBlockLocation(args[0], "0", args[1]);
		if (rejectSandboxColumn(loc, "world.getHeight", true)) return;
		if (rejectChunk(loc, "world.getHeight", true)) return;
		send(world.getHighestBlockYAt(loc) - origin.getBlockY());
	}

	void cmdEntityGetTile(String[] args, World world, Server server) {
		Entity entity = plugin.getEntity(Integer.parseInt(args[0]));
		if (entity == null) entitySkipped("entity.getTile", args[0], true);
		else if (!rejectEntityRead(entity, "entity.getTile")) send(entityGetTile(entity));
	}

	void cmdEntitySetTile(String[] args, World world, Server server) {
		Entity entity = controllableEntity(args[0]);
		if (entity != null) {
			if (rejectFrozen("entity.setTile", null)) return;
			entitySetTile(entity, args[1], args[2], args[3]);
		} else entitySkipped("entity.setTile", args[0], true);
	}

	void cmdEntityGetPos(String[] args, World world, Server server) {
		Entity entity = plugin.getEntity(Integer.parseInt(args[0]));
		if (entity == null) entitySkipped("entity.getPos", args[0], true);
		else if (!rejectEntityRead(entity, "entity.getPos")) send(entityGetPos(entity));
	}

	void cmdEntitySetPos(String[] args, World world, Server server) {
		Entity entity = controllableEntity(args[0]);
		if (entity != null) {
			if (rejectFrozen("entity.setPos", null)) return;
			entitySetPos(entity, args[1], args[2], args[3]);
		} else entitySkipped("entity.setPos", args[0], true);
	}

	void cmdEntitySetDirection(String[] args, World world, Server server) {
		Entity entity = controllableEntity(args[0]);
		if (entity != null) entitySetDirection(entity, args[1], args[2], args[3]);
		else entitySkipped("entity.setDirection", args[0], false);
	}

	void cmdEntityGetDirection(String[] args, World world, Server server) {
		Entity entity = plugin.getEntity(Integer.parseInt(args[0]));
		if (entity == null) entitySkipped("entity.getDirection", args[0], true);
		else if (!rejectEntityRead(entity, "entity.getDirection")) send(entityGetDirection(entity));
	}

	void cmdEntitySetRotation(String[] args, World world, Server server) {
		Entity entity = controllableEntity(args[0]);
		if (entity != null) entitySetRotation(entity, args[1]);
		else entitySkipped("entity.setRotation", args[0], false);
	}

	void cmdEntityGetRotation(String[] args, World world, Server server) {
		Entity entity = plugin.getEntity(Integer.parseInt(args[0]));
		if (entity == null) entitySkipped("entity.getRotation", args[0], true);
		else if (!rejectEntityRead(entity, "entity.getRotation")) send(entityGetRotation(entity, false));
	}

	void cmdEntitySetPitch(String[] args, World world, Server server) {
		Entity entity = controllableEntity(args[0]);
		if (entity != null) entitySetPitch(entity, args[1]);
		else entitySkipped("entity.setPitch", args[0], false);
	}

	void cmdEntityGetPitch(String[] args, World world, Server server) {
		Entity entity = plugin.getEntity(Integer.parseInt(args[0]));
		if (entity == null) entitySkipped("entity.getPitch", args[0], true);
		else if (!rejectEntityRead(entity, "entity.getPitch")) send(entityGetPitch(entity));
	}

	void cmdEntityGetEntities(String[] args, World world, Server server) {
		if (rejectUnplotted("entity.getEntities", "")) return;
		int entityId = Integer.parseInt(args[0]);
		int distance = Integer.parseInt(args[1]);
		int entityTypeId = Integer.parseInt(args[2]);
		if (rejectSearchCenter(entityId, "entity.getEntities")) return;

		send(getEntities(world, entityId, distance, entityTypeId));
	}

	void cmdEntityRemoveEntities(String[] args, World world, Server server) {
		if (rejectUnplotted("entity.removeEntities", "0")) return;
		int entityId = Integer.parseInt(args[0]);
		int distance = Integer.parseInt(args[1]);
		int entityType = Integer.parseInt(args[2]);
		if (rejectSearchCenter(entityId, "entity.removeEntities")) return;

		send(removeEntities(world, entityId, distance, entityType));
	}

	void cmdWorldSetSign(String[] args, World world, Server server) {
		Location loc = geometry.parseRelativeBlockLocation(args[0], args[1], args[2]);
		if (rejectSandbox(loc, "world.setSign", false)) return;
		if (rejectChunk(loc, "world.setSign", false)) return;
		Block thisBlock = world.getBlockAt(loc);
		//blockType should be 68 for wall sign or 63 for standing sign
		int blockType = Integer.parseInt(args[3]);
		//facing direction for wall sign : 2=north, 3=south, 4=west, 5=east
		//rotation 0 - to 15 for standing sign : 0=south, 4=west, 8=north, 12=east
		byte blockData = Byte.parseByte(args[4]);
		BlockData signData = LegacyBlocks.toBlockData(blockType, blockData);
		if (signData != null && !thisBlock.getBlockData().equals(signData)) {
			thisBlock.setBlockData(signData, true);
		}
		if ( thisBlock.getState() instanceof Sign ) {
			Sign sign = (Sign) thisBlock.getState();
			SignSide front = sign.getSide(Side.FRONT);
			for ( int i = 5; i-5 < 4 && i < args.length; i++) {
				front.line(i-5, Component.text(args[i]));
			}
			sign.update();
		}
	}

	void cmdWorldSpawnEntity(String[] args, World world, Server server) {
		if (!plugin.withinEntityCap(ownedEntities.size())) {
			if (!entityCapWarned) {
				entityCapWarned = true;
				plugin.getLogger().warning("world.spawnEntity rejected - session at max-entities-per-session ("
					+ plugin.getMaxEntitiesPerSession() + ") from " + socket.getRemoteSocketAddress() + ".");
			}
			send("Fail");
			return;
		}
		Location loc = geometry.parseRelativeBlockLocation(args[0], args[1], args[2]);
		if (rejectSandbox(loc, "world.spawnEntity", true)) return;
		if (rejectChunk(loc, "world.spawnEntity", true)) return;
		Entity entity = world.spawnEntity(loc, LegacyEntities.fromId(Integer.parseInt(args[3])));
		ownedEntities.add(entity.getEntityId()); // this session owns what it spawns
		send(entity.getEntityId());
	}

	void cmdWorldGetEntityTypes(String[] args, World world, Server server) {
		StringBuilder bdr = new StringBuilder();
		for (EntityType entityType : EntityType.values()) {
			if ( entityType.isSpawnable() && LegacyEntities.typeId(entityType) >= 0 ) {
				bdr.append(LegacyEntities.typeId(entityType));
				bdr.append(",");
				bdr.append(entityType.toString());
				bdr.append("|");
			}
		}
		send(bdr.toString());
	}

	// ==== command handlers: reactive event polls (#13) ====
	// player moves / block places / block breaks / player deaths - same drain-on-poll model as events.*

	void cmdEventsPlayerMoves(String[] args, World world, Server server) {
		send(drainEvents(moveQueue));
	}

	void cmdEventsBlockPlaces(String[] args, World world, Server server) {
		send(drainEvents(blockPlaceQueue));
	}

	void cmdEventsBlockBreaks(String[] args, World world, Server server) {
		send(drainEvents(blockBreakQueue));
	}

	void cmdEventsPlayerDeaths(String[] args, World world, Server server) {
		send(drainEvents(deathQueue));
	}

	/** Drain a snapshot-event queue to "x,y,z[,blockId],name" records joined by "|" (relative coords). */
	private String drainEvents(java.util.Queue<RecordedEvent> queue) {
		StringBuilder b = new StringBuilder();
		for (java.util.Iterator<RecordedEvent> it = queue.iterator(); it.hasNext(); ) {
			RecordedEvent e = it.next();
			b.append(geometry.blockLocationToRelative(e.loc));
			if (e.blockId >= 0) b.append(",").append(e.blockId);
			b.append(",").append(wireText(e.playerName)).append("|");
			it.remove();
		}
		if (b.length() > 0) b.deleteCharAt(b.length() - 1);
		return b.toString();
	}

	// ==== command handlers: world & player control (#15) ====

	void cmdWorldSetTime(String[] args, World world, Server server) {
		if (rejectLockedRules("world.setTime")) return;
		world.setTime(Long.parseLong(args[0]));
	}

	void cmdWorldGetTime(String[] args, World world, Server server) {
		send(world.getTime());
	}

	// world.setWeather(0=clear, 1=rain, 2=thunder)
	void cmdWorldSetWeather(String[] args, World world, Server server) {
		if (rejectLockedRules("world.setWeather")) return;
		int w = Integer.parseInt(args[0]);
		world.setStorm(w >= 1);
		world.setThundering(w >= 2);
	}

	// world.clone(x1,y1,z1,x2,y2,z2,dx,dy,dz) - copy a cuboid to a destination corner
	void cmdWorldClone(String[] args, World world, Server server) {
		Location a = geometry.parseRelativeBlockLocation(args[0], args[1], args[2]);
		Location b = geometry.parseRelativeBlockLocation(args[3], args[4], args[5]);
		Location dest = geometry.parseRelativeBlockLocation(args[6], args[7], args[8]);
		if (rejectClonePlots(a, b, dest)) return;
		if (rejectBlockLimit(a, b, "world.clone", false)) return;
		if (!reserveCloneChunks(a, b, dest)) {
			warnChunkBudgetOnce("world.clone");
		} else if (rejectBlockBudget(RelativeGeometry.blockVolume(a, b), "world.clone", false)) {
			// reserve before cloneRegion allocates its snapshot arrays, so a flood of clones -
			// or a huge clone under max-blocks=0 - can't OOM the tick. Silent: clone is fire-and-forget.
		} else {
			cloneRegion(world, a, b, dest);
		}
	}

	// player.setGameMode(0=survival,1=creative,2=adventure,3=spectator)
	void cmdPlayerSetGameMode(String[] args, World world, Server server) {
		if (rejectUnplotted("player.setGameMode", null)) return;
		if (!plugin.isOpCommandsEnabled()) return; // gated by enable-op-commands
		GameMode gm = gameMode(Integer.parseInt(args[0]));
		if (gm != null) getCurrentPlayer().setGameMode(gm);
	}

	// player.give(blockId[,count]) - give the current player blocks
	void cmdPlayerGive(String[] args, World world, Server server) {
		if (rejectUnplotted("player.give", null)) return;
		if (!plugin.isOpCommandsEnabled()) return; // gated by enable-op-commands
		BlockData bd = LegacyBlocks.toBlockData(Integer.parseInt(args[0]), (byte) 0);
		if (bd != null) {
			int count = (args.length > 1 && !args[1].isEmpty()) ? Integer.parseInt(args[1]) : 1;
			getCurrentPlayer().getInventory().addItem(new ItemStack(bd.getMaterial(), count));
		}
	}

	/** Copy the cuboid [a..b] to the destination corner. Snapshots first so overlaps are safe. */
	private void cloneRegion(World world, Location a, Location b, Location dest) {
		int minX = Math.min(a.getBlockX(), b.getBlockX());
		int maxX = Math.max(a.getBlockX(), b.getBlockX());
		int minY = Math.min(a.getBlockY(), b.getBlockY());
		int maxY = Math.max(a.getBlockY(), b.getBlockY());
		int minZ = Math.min(a.getBlockZ(), b.getBlockZ());
		int maxZ = Math.max(a.getBlockZ(), b.getBlockZ());
		int sx = maxX - minX + 1, sy = maxY - minY + 1, sz = maxZ - minZ + 1;
		int[] ids = new int[sx * sy * sz];
		byte[] datas = new byte[sx * sy * sz];
		int i = 0;
		for (int y = 0; y < sy; y++) {
			for (int x = 0; x < sx; x++) {
				for (int z = 0; z < sz; z++) {
					Block src = world.getBlockAt(minX + x, minY + y, minZ + z);
					ids[i] = LegacyBlocks.legacyId(src);
					datas[i] = LegacyBlocks.legacyData(src);
					i++;
				}
			}
		}
		int dx = dest.getBlockX(), dy = dest.getBlockY(), dz = dest.getBlockZ();
		i = 0;
		for (int y = 0; y < sy; y++) {
			for (int x = 0; x < sx; x++) {
				for (int z = 0; z < sz; z++) {
					updateBlock(world, dx + x, dy + y, dz + z, ids[i], datas[i]);
					i++;
				}
			}
		}
	}

	private GameMode gameMode(int v) {
		switch (v) {
			case 0: return GameMode.SURVIVAL;
			case 1: return GameMode.CREATIVE;
			case 2: return GameMode.ADVENTURE;
			case 3: return GameMode.SPECTATOR;
			default: return null;
		}
	}

	// ==== command handlers: entity/mob control (#14) ====
	// drive spawned entities - pathfinding movement, facing, health, name, AI toggle. "set" commands
	// are fire-and-forget (log-and-skip on a missing/unsuitable entity, never send a stray response);
	// entity.getHealth is a query and answers a value or "Fail".

	// entity.moveTo(id,x,y,z) - walk the mob to a point using real pathfinding
	void cmdEntityMoveTo(String[] args, World world, Server server) {
		Entity e = controllableEntity(args[0]);
		if (e instanceof Mob mob) {
			Location dest = geometry.parseRelativeLocation(args[1], args[2], args[3]);
			if (rejectSandbox(dest, "entity.moveTo", false)) return;
			if (rejectChunk(dest, "entity.moveTo", false)) return;
			mob.getPathfinder().moveTo(dest);
		} else {
			entitySkipped("entity.moveTo", args[0], false);
		}
	}

	// entity.lookAt(id,x,y,z) - face a point
	void cmdEntityLookAt(String[] args, World world, Server server) {
		Entity e = controllableEntity(args[0]);
		if (e != null) {
			Location loc = e.getLocation();
			Vector dir = geometry.parseRelativeLocation(args[1], args[2], args[3]).toVector().subtract(loc.toVector());
			if (dir.lengthSquared() > 0) {
				loc.setDirection(dir);
				e.teleport(loc);
			}
		} else {
			entitySkipped("entity.lookAt", args[0], false);
		}
	}

	void cmdEntityGetHealth(String[] args, World world, Server server) {
		Entity e = plugin.getEntity(Integer.parseInt(args[0]));
		if (e != null && rejectEntityRead(e, "entity.getHealth")) return;
		if (e instanceof LivingEntity le) {
			send(le.getHealth());
		} else {
			send("Fail");
		}
	}

	// entity.setHealth(id,health) - clamped to [0, max]
	void cmdEntitySetHealth(String[] args, World world, Server server) {
		Entity e = controllableEntity(args[0]);
		if (e instanceof LivingEntity le) {
			if (rejectSandbox(le.getLocation(), "entity.setHealth", false)) return;
			double requested = Double.parseDouble(args[1]);
			if (!Double.isFinite(requested)) return; // ignore NaN/Infinity
			double health = Math.max(0.0, Math.min(requested, maxHealth(le)));
			le.setHealth(health);
		} else {
			entitySkipped("entity.setHealth", args[0], false);
		}
	}

	// entity.setName(id,name) - visible name tag. The name is everything after the id, re-joined,
	// so a classic client's unescaped commas stay in the name like chat.post's do (#59).
	void cmdEntitySetName(String[] args, World world, Server server) {
		if (args.length < 2) throw new IllegalArgumentException("entity.setName needs an id and a name");
		Entity e = controllableEntity(args[0]);
		if (e != null) {
			if (rejectSandbox(e.getLocation(), "entity.setName", false)) return;
			String name = String.join(",", java.util.Arrays.copyOfRange(args, 1, args.length));
			e.customName(Component.text(name));
			e.setCustomNameVisible(true);
		} else {
			entitySkipped("entity.setName", args[0], false);
		}
	}

	// entity.setAI(id,0|1) - freeze/unfreeze the mob's AI
	void cmdEntitySetAI(String[] args, World world, Server server) {
		Entity e = controllableEntity(args[0]);
		if (e instanceof LivingEntity le) {
			if (rejectSandbox(le.getLocation(), "entity.setAI", false)) return;
			le.setAI(args[1].equals("1") || args[1].equalsIgnoreCase("true"));
		} else {
			entitySkipped("entity.setAI", args[0], false);
		}
	}

	/** Max health from the entity's attribute, falling back to its current health. */
	private double maxHealth(LivingEntity le) {
		AttributeInstance a = le.getAttribute(Attribute.MAX_HEALTH);
		return a != null ? a.getValue() : le.getHealth();
	}

	/** Resolves an entity by id for id-targeted MUTATION, refusing players so a client can't
	 *  kill/teleport/harass players by id (use the self-targeted player.* commands instead). */
	private org.bukkit.entity.Entity controllableEntity(String idArg) {
		int id = Integer.parseInt(idArg);
		// only entities this session spawned may be mutated (per-session ownership), and never players
		if (!ownedEntities.contains(id)) return null;
		org.bukkit.entity.Entity e = plugin.getEntity(id);
		return (e instanceof Player) ? null : e;
	}

	/** True if this session may REMOVE the given entity: it owns it (per-session ownership) and it
	 *  is not a player. Removal is a strictly stronger mutation than kill/move, so it must pass the
	 *  same gate as controllableEntity - otherwise a client could delete other sessions' entities
	 *  (or, but for an implicit server-fork exception, players) world-wide via a bulk remove. */
	private boolean removableEntity(Entity e) {
		return ownedEntities.contains(e.getEntityId()) && !(e instanceof Player);
	}

	// ==== command handlers: programmable agent / turtle ====
	// a per-session marker driven by relative commands. Movement/query before agent.spawn() answers
	// "Fail" (via requireAgent); agent.* is an additive namespace so existing mcpi clients are unaffected.

	// agent.spawn - at given block, else at the current player
	void cmdAgentSpawn(String[] args, World world, Server server) {
		int bx, by, bz;
		float yaw;
		Location loc;
		if (args.length >= 3 && !args[0].isEmpty()) {
			loc = geometry.parseRelativeBlockLocation(args[0], args[1], args[2]);
			yaw = 0f;
		} else {
			if (rejectUnplotted("agent.spawn", null)) return;
			loc = getCurrentPlayer().getLocation();
			yaw = loc.getYaw();
		}
		if (rejectSandbox(loc, "agent.spawn", false)) return;
		bx = loc.getBlockX(); by = loc.getBlockY(); bz = loc.getBlockZ();
		if (rejectChunk(new Location(world, bx, by, bz), "agent.spawn", false)) return;
		if (agent != null) agent.remove();
		agent = Agent.spawn(plugin, world, bx, by, bz, yaw);
	}

	void cmdAgentDespawn(String[] args, World world, Server server) {
		if (rejectUnplotted("agent.despawn", null)) return;
		if (agent != null) { agent.remove(); agent = null; }
	}

	/** Drop the agent marker for {@code /rj reset}. Does not refund the spawn quota. */
	void discardAgentForReset() {
		if (agent != null) {
			agent.remove();
			agent = null;
		}
	}

	boolean isBoundTo(String name) {
		return name != null && name.equals(boundPlayerName);
	}

	boolean hasLiveAgentForTest() {
		return agent != null && agent.isValid();
	}

	// agent.getPos - block position, in the session's relative frame
	void cmdAgentGetPos(String[] args, World world, Server server) {
		if (rejectUnplotted("agent.getPos", "Fail")) return;
		if (!requireAgent()) return;
		send(geometry.blockLocationToRelative(new Location(world, agent.x(), agent.y(), agent.z())));
	}

	// agent.getRotation - facing as a cardinal yaw (0=S,90=W,180=N,270=E)
	void cmdAgentGetRotation(String[] args, World world, Server server) {
		if (rejectUnplotted("agent.getRotation", "Fail")) return;
		if (!requireAgent()) return;
		send(agent.facing());
	}

	// relative movement (n optional, default 1)
	void cmdAgentForward(String[] args, World world, Server server) {
		if (rejectUnplotted("agent.forward", null)) return;
		if (sandboxedWithoutAgent()) return;
		if (!requireAgent()) return;
		int n = stepArg(args);
		if (rejectAgentMove(world, s -> s.forward(n), "agent.forward")) return;
		agent.forward(n);
	}

	void cmdAgentBack(String[] args, World world, Server server) {
		if (rejectUnplotted("agent.back", null)) return;
		if (sandboxedWithoutAgent()) return;
		if (!requireAgent()) return;
		int n = stepArg(args);
		if (rejectAgentMove(world, s -> s.back(n), "agent.back")) return;
		agent.back(n);
	}

	void cmdAgentUp(String[] args, World world, Server server) {
		if (rejectUnplotted("agent.up", null)) return;
		if (sandboxedWithoutAgent()) return;
		if (!requireAgent()) return;
		int n = stepArg(args);
		if (rejectAgentMove(world, s -> s.up(n), "agent.up")) return;
		agent.up(n);
	}

	void cmdAgentDown(String[] args, World world, Server server) {
		if (rejectUnplotted("agent.down", null)) return;
		if (sandboxedWithoutAgent()) return;
		if (!requireAgent()) return;
		int n = stepArg(args);
		if (rejectAgentMove(world, s -> s.down(n), "agent.down")) return;
		agent.down(n);
	}

	void cmdAgentTurnLeft(String[] args, World world, Server server) {
		if (rejectUnplotted("agent.turnLeft", null)) return;
		if (sandboxedWithoutAgent()) return;
		if (!requireAgent()) return;
		agent.turnLeft();
	}

	void cmdAgentTurnRight(String[] args, World world, Server server) {
		if (rejectUnplotted("agent.turnRight", null)) return;
		if (sandboxedWithoutAgent()) return;
		if (!requireAgent()) return;
		agent.turnRight();
	}

	// agent.setBlock - place a block at the agent's position (id 0 clears to air)
	void cmdAgentSetBlock(String[] args, World world, Server server) {
		if (rejectUnplotted("agent.setBlock", null)) return;
		if (sandboxedWithoutAgent()) return;
		if (!requireAgent()) return;
		Location at = new Location(world, agent.x(), agent.y(), agent.z());
		if (rejectSandbox(at, "agent.setBlock", false)) return;
		if (rejectChunk(at, "agent.setBlock", false)) return;
		int id = Integer.parseInt(args[0]);
		byte data = (args.length > 1 ? Byte.parseByte(args[1]) : (byte) 0);
		updateBlock(world, new Location(world, agent.x(), agent.y(), agent.z()), id, data);
	}

	/** Answers "Fail" and clears a dead/never-spawned agent; true only if a live agent exists. */
	private boolean requireAgent() {
		if (agent == null || !agent.isValid()) {
			agent = null;
			send("Fail");
			return false;
		}
		return true;
	}

	/** Parses an optional step count (default 1) from an agent movement command. */
	private int stepArg(String[] args) {
		if (args.length >= 1 && !args[0].isEmpty()) return Integer.parseInt(args[0]);
		return 1;
	}

	// true if the cuboid is larger than the effective max-blocks limit (0 = unlimited).
	// While the sandbox is on, a positive sandbox-max-blocks tightens the global cap.
	boolean exceedsBlockLimit(Location p1, Location p2) {
		int max = RaspberryJuicePlugin.effectiveCap(
			plugin.getMaxBlocks(), plugin.getSandboxMaxBlocks(), plugin.isSandboxEnabled());
		return max > 0 && RelativeGeometry.blockVolume(p1, p2) > max;
	}

	// Charge `volume` blocks against this tick's cumulative cuboid budget. Returns true and
	// records the spend if it fits; returns false (spending nothing) if it would exceed the
	// effective per-tick cap (max-blocks-per-tick, tightened by sandbox-max-blocks-per-tick
	// while the sandbox is on). Callers reserve BEFORE allocating/iterating, so this also caps
	// clone's snapshot allocation even when max-blocks is 0 (unlimited). 0 = unlimited.
	boolean reserveBlockBudget(long volume) {
		long cap = RaspberryJuicePlugin.effectiveCap(
			plugin.getMaxBlocksPerTick(), plugin.getSandboxMaxBlocksPerTick(), plugin.isSandboxEnabled());
		if (cap <= 0) return true; // per-tick budget disabled
		// blocksUsedThisTick never exceeds cap, and volume is saturated to Long.MAX_VALUE, so
		// compare via subtraction to avoid overflow in blocksUsedThisTick + volume.
		if (volume > cap - blocksUsedThisTick) return false;
		blocksUsedThisTick += volume;
		return true;
	}

	/**
	 * @param reply request-response commands send {@code Fail}. Fire-and-forget
	 *        ({@code setBlocks}, {@code clone}) must stay silent or the client desyncs.
	 * @return true if the handler must abort. A sandbox-only reject logs once and does not
	 *         use the per-request max-blocks warning.
	 */
	private boolean rejectBlockLimit(Location a, Location b, String command, boolean reply) {
		long volume = RelativeGeometry.blockVolume(a, b);
		int global = plugin.getMaxBlocks();
		int effective = RaspberryJuicePlugin.effectiveCap(
			global, plugin.getSandboxMaxBlocks(), plugin.isSandboxEnabled());
		if (effective <= 0 || volume <= effective) return false;
		if (global > 0 && volume > global) {
			plugin.getLogger().warning(blockLimitWarning(command, volume, global));
		} else {
			warnSandboxCapOnce(command);
		}
		if (reply) send("Fail");
		return true;
	}

	/**
	 * @param reply same line discipline as {@link #rejectBlockLimit}.
	 * @return true if the handler must abort. Charges the budget when the volume fits.
	 */
	private boolean rejectBlockBudget(long volume, String command, boolean reply) {
		long global = plugin.getMaxBlocksPerTick();
		boolean globalFits = fitsCap(global, volume);
		if (reserveBlockBudget(volume)) return false;
		if (globalFits) {
			warnSandboxCapOnce(command);
		} else {
			plugin.getLogger().warning(blockBudgetWarning(command, volume, global));
		}
		if (reply) send("Fail");
		return true;
	}

	private boolean fitsCap(long cap, long volume) {
		if (cap <= 0) return true;
		return volume <= cap - blocksUsedThisTick;
	}

	private static String blockLimitWarning(String command, long volume, int global) {
		if ("world.clone".equals(command)) {
			return "world.clone of " + volume + " blocks exceeds max-blocks (" + global + "); rejected.";
		}
		return command + " request of " + volume + " blocks exceeds max-blocks (" + global + "); rejected.";
	}

	private static String blockBudgetWarning(String command, long volume, long global) {
		if ("world.clone".equals(command)) {
			return "world.clone of " + volume
				+ " blocks exceeds the per-tick budget (max-blocks-per-tick=" + global + "); rejected.";
		}
		return command + " request of " + volume
			+ " blocks exceeds the per-tick budget (max-blocks-per-tick=" + global + "); rejected.";
	}

	private void warnSandboxCapOnce(String command) {
		if (capWarned) return;
		capWarned = true;
		plugin.getLogger().warning(command + " rejected - sandbox cap from "
			+ socket.getRemoteSocketAddress() + ".");
	}

	// Charge one chunk column against this tick's distinct-chunk budget. Returns true if the
	// key was already counted or it fits; returns false (adding nothing) if a new key would
	// exceed max-chunks-per-tick. 0 / negative = unlimited. Visible for testing. #58
	boolean reserveChunk(int chunkX, int chunkZ) {
		int cap = plugin.getMaxChunksPerTick();
		if (cap <= 0) return true;
		long key = RelativeGeometry.chunkKey(chunkX, chunkZ);
		if (chunksTouchedThisTick.contains(key)) return true;
		if (chunksTouchedThisTick.size() >= cap) return false;
		chunksTouchedThisTick.add(key);
		return true;
	}

	boolean reserveLocationChunk(Location loc) {
		return reserveChunk(loc.getBlockX() >> 4, loc.getBlockZ() >> 4);
	}

	// Charge every distinct chunk column in the inclusive block rectangle (Y ignored).
	// All-or-nothing: if the rectangle cannot fit, nothing is added. A cuboid whose own
	// span is larger than the cap is rejected without iterating. Visible for testing. #58
	boolean reserveCuboidChunks(Location a, Location b) {
		int minX = Math.min(a.getBlockX(), b.getBlockX());
		int maxX = Math.max(a.getBlockX(), b.getBlockX());
		int minZ = Math.min(a.getBlockZ(), b.getBlockZ());
		int maxZ = Math.max(a.getBlockZ(), b.getBlockZ());
		return reserveCuboidChunks(minX, maxX, minZ, maxZ);
	}

	boolean reserveCuboidChunks(int minX, int maxX, int minZ, int maxZ) {
		int cap = plugin.getMaxChunksPerTick();
		if (cap <= 0) return true;
		long n = RelativeGeometry.chunkCount(minX, maxX, minZ, maxZ);
		if (n > cap) return false; // cannot fit even if every already-counted key overlaps
		int cx0 = minX >> 4, cx1 = maxX >> 4;
		int cz0 = minZ >> 4, cz1 = maxZ >> 4;
		java.util.ArrayList<Long> newly = new java.util.ArrayList<Long>();
		for (int cx = cx0; cx <= cx1; cx++) {
			for (int cz = cz0; cz <= cz1; cz++) {
				long key = RelativeGeometry.chunkKey(cx, cz);
				if (!chunksTouchedThisTick.contains(key)) newly.add(key);
			}
		}
		if (chunksTouchedThisTick.size() + newly.size() > cap) return false;
		chunksTouchedThisTick.addAll(newly);
		return true;
	}

	// Source cuboid plus the dest cuboid of the same xz-span (clone). Not atomic across the
	// two rectangles: a dest reject leaves the source charged. Conservative and rare. #58
	boolean reserveCloneChunks(Location a, Location b, Location dest) {
		int minX = Math.min(a.getBlockX(), b.getBlockX());
		int maxX = Math.max(a.getBlockX(), b.getBlockX());
		int minZ = Math.min(a.getBlockZ(), b.getBlockZ());
		int maxZ = Math.max(a.getBlockZ(), b.getBlockZ());
		if (!reserveCuboidChunks(minX, maxX, minZ, maxZ)) return false;
		int dx = dest.getBlockX();
		int dz = dest.getBlockZ();
		return reserveCuboidChunks(dx, dx + (maxX - minX), dz, dz + (maxZ - minZ));
	}

	private void warnChunkBudgetOnce(String command) {
		if (chunkCapWarned) return;
		chunkCapWarned = true;
		plugin.getLogger().warning(command + " rejected - session at max-chunks-per-tick ("
			+ plugin.getMaxChunksPerTick() + ") from " + socket.getRemoteSocketAddress() + ".");
	}

	long blocksChargedForTest() {
		return blocksUsedThisTick;
	}

	int chunksChargedForTest() {
		return chunksTouchedThisTick.size();
	}

	int maxCommandsPerTickForTest() {
		return maxCommandsPerTick;
	}

	java.util.Set<String> commandNamesForTest() {
		return commandRegistry.keySet();
	}

	Player attachedForTest() {
		return attachedPlayer;
	}

	String boundNameForTest() {
		return boundPlayerName;
	}

	/** @return true if the command should abort (over budget). */
	private boolean rejectChunk(Location loc, String command, boolean reply) {
		if (reserveLocationChunk(loc)) return false;
		warnChunkBudgetOnce(command);
		if (reply) send("Fail");
		return true;
	}

	private boolean rejectCuboidChunks(Location a, Location b, String command, boolean reply) {
		if (reserveCuboidChunks(a, b)) return false;
		warnChunkBudgetOnce(command);
		if (reply) send("Fail");
		return true;
	}

	private boolean rejectAgentMove(World world, java.util.function.Consumer<AgentState> move, String command) {
		AgentState peek = new AgentState(agent.x(), agent.y(), agent.z(), agent.facing());
		move.accept(peek);
		Location dest = new Location(world, peek.getX(), peek.getY(), peek.getZ());
		if (rejectSandbox(dest, command, false)) return true;
		return rejectChunk(dest, command, false);
	}

	/** @param line null stays silent; any other value, including "", is the one line to send. */
	private boolean rejectUnplotted(String command, String line) {
		if (!plugin.isSandboxEnabled()) return false;
		if (boundPlayerName != null && plugin.plotFor(boundPlayerName) != null) return false;
		warnPlotOnce(command);
		if (line != null) send(line);
		return true;
	}

	/** @return true if the handler must abort. Does not throw (a throw becomes Fail for every command). */
	private boolean rejectSandbox(Location absolute, String command, boolean reply) {
		if (!plugin.isSandboxEnabled()) return false;
		PlotBounds plot = plugin.plotFor(boundPlayerName);
		if (plot != null && plot.contains(spaceX(absolute), spaceY(absolute), spaceZ(absolute))) return false;
		warnPlotOnce(command);
		if (reply) send("Fail");
		return true;
	}

	/** Id-targeted entity.get* reads. Your own player stays readable when it steps out of the plot. */
	private boolean rejectEntityRead(Entity entity, String command) {
		if (boundPlayerId != null && boundPlayerId.equals(entity.getUniqueId())) return false;
		return rejectSandbox(entity.getLocation(), command, true);
	}

	/** The distance to your own mobs would give away where a foreign entity is. A missing id already fails. */
	private boolean rejectSearchCenter(int entityId, String command) {
		Entity center = plugin.getEntity(entityId);
		return center != null && rejectEntityRead(center, command);
	}

	private boolean rejectSandboxCuboid(Location a, Location b, String command, boolean reply) {
		if (!plugin.isSandboxEnabled()) return false;
		PlotBounds plot = plugin.plotFor(boundPlayerName);
		if (plot != null && plot.containsCuboid(
				spaceX(a), spaceY(a), spaceZ(a), spaceX(b), spaceY(b), spaceZ(b))) {
			return false;
		}
		warnPlotOnce(command);
		if (reply) send("Fail");
		return true;
	}

	private boolean rejectSandboxColumn(Location absolute, String command, boolean reply) {
		if (!plugin.isSandboxEnabled()) return false;
		PlotBounds plot = plugin.plotFor(boundPlayerName);
		if (plot != null && plot.containsColumn(spaceX(absolute), spaceZ(absolute))) return false;
		warnPlotOnce(command);
		if (reply) send("Fail");
		return true;
	}

	/** Source and destination cuboids, before either chunk reserve. Silent. */
	private boolean rejectClonePlots(Location a, Location b, Location dest) {
		if (rejectSandboxCuboid(a, b, "world.clone", false)) return true;
		int spanX = Math.abs(a.getBlockX() - b.getBlockX());
		int spanY = Math.abs(a.getBlockY() - b.getBlockY());
		int spanZ = Math.abs(a.getBlockZ() - b.getBlockZ());
		Location far = dest.clone();
		far.add(spanX, spanY, spanZ);
		return rejectSandboxCuboid(dest, far, "world.clone", false);
	}

	private boolean rejectLockedRules(String command) {
		if (!plugin.isSandboxEnabled() || !plugin.locksWorldRules()) return false;
		warnPlotOnce(command);
		return true;
	}

	/** Fire-and-forget agent commands must not call requireAgent while sandboxed: its Fail desyncs. */
	private boolean sandboxedWithoutAgent() {
		return plugin.isSandboxEnabled() && (agent == null || !agent.isValid());
	}

	private boolean inCurrentPlot(Entity entity) {
		if (!plugin.isSandboxEnabled()) return true;
		if (entity == null) return false;
		PlotBounds plot = plugin.plotFor(boundPlayerName);
		if (plot == null) return false;
		Location loc = entity.getLocation();
		return plot.contains(spaceX(loc), spaceY(loc), spaceZ(loc));
	}

	private int spaceX(Location absolute) {
		return absolute.getBlockX() - origin.getBlockX();
	}

	private int spaceY(Location absolute) {
		return absolute.getBlockY() - origin.getBlockY();
	}

	private int spaceZ(Location absolute) {
		return absolute.getBlockZ() - origin.getBlockZ();
	}

	/** How a frozen session treats one registered command. Unlisted names fail closed. */
	enum FrozenEffect { ALLOW, SILENT, FAIL, ZERO, PROBE }

	private static final java.util.Set<String> FREEZE_ALLOW = java.util.Set.of(
		"world.getBlock", "world.getBlocks", "world.getBlockWithData", "world.getHeight",
		"world.getEntities", "world.getEntityTypes", "world.getTime", "world.getPlayerIds", "world.getPlayerId",
		"entity.getTile", "entity.getPos", "entity.getDirection", "entity.getRotation", "entity.getPitch",
		"entity.getHealth", "entity.getEntities", "entity.getName",
		"player.getTile", "player.getPos", "player.getAbsPos", "player.getDirection",
		"player.getRotation", "player.getPitch", "player.getEntities",
		"setPlayer", "chat.post", "protocol.escape",
		"events.block.hits", "events.chat.posts", "events.projectile.hits",
		"events.player.moves", "events.block.places", "events.block.breaks", "events.player.deaths",
		"entity.events.block.hits", "entity.events.chat.posts", "entity.events.projectile.hits",
		"player.events.block.hits", "player.events.chat.posts", "player.events.projectile.hits",
		"agent.getPos", "agent.getRotation", "agent.turnLeft", "agent.turnRight",
		// authorized by the teacher token, not by the caller's freeze bit
		"classroom.freeze", "classroom.unfreeze", "classroom.reset");

	private static final java.util.Set<String> FREEZE_SILENT = java.util.Set.of(
		"world.setBlock", "world.setBlocks", "world.setSign", "world.clone", "world.setTime", "world.setWeather",
		"player.setTile", "player.setPos", "player.setAbsPos", "player.setDirection", "player.setRotation", "player.setPitch",
		"player.setGameMode", "player.give",
		"entity.setDirection", "entity.setRotation", "entity.setPitch", "entity.lookAt", "entity.moveTo",
		"entity.setHealth", "entity.setName", "entity.setAI",
		"agent.spawn", "agent.despawn", "agent.forward", "agent.back", "agent.up", "agent.down", "agent.setBlock",
		"events.clear", "player.events.clear", "entity.events.clear");

	private static final java.util.Set<String> FREEZE_FAIL = java.util.Set.of("world.spawnEntity");

	private static final java.util.Set<String> FREEZE_ZERO = java.util.Set.of(
		"world.removeEntity", "world.removeEntities", "player.removeEntities", "entity.removeEntities");

	private static final java.util.Set<String> FREEZE_PROBE = java.util.Set.of("entity.setTile", "entity.setPos");

	static FrozenEffect frozenEffect(String command) {
		if (FREEZE_ALLOW.contains(command)) return FrozenEffect.ALLOW;
		if (FREEZE_PROBE.contains(command)) return FrozenEffect.PROBE;
		if (FREEZE_FAIL.contains(command)) return FrozenEffect.FAIL;
		if (FREEZE_ZERO.contains(command)) return FrozenEffect.ZERO;
		if (FREEZE_SILENT.contains(command)) return FrozenEffect.SILENT;
		return null;
	}

	// An unbound socket may belong to the frozen student, who only has to reconnect and skip
	// setPlayer, so it counts as frozen while anyone is. Only where binding takes a token: elsewhere
	// that student could name a classmate instead, and it would just stop everyone's unbound scripts.
	private boolean isSocketFrozen() {
		if (boundPlayerId != null) return plugin.isFrozen(boundPlayerId);
		return plugin.requiresPlayerToken() && plugin.isAnyoneFrozen();
	}

	/** @return true if the handler must abort. {@code line} null stays silent. */
	private boolean rejectFrozenBeforeHandler(String command) {
		if (!isSocketFrozen()) return false;
		FrozenEffect effect = frozenEffect(command);
		if (effect == null) return rejectFrozen(command, "Fail");
		return switch (effect) {
			case ALLOW, PROBE -> false;
			case SILENT -> rejectFrozen(command, null);
			case FAIL -> rejectFrozen(command, "Fail");
			case ZERO -> rejectFrozen(command, "0");
		};
	}

	private boolean rejectFrozen(String command, String line) {
		if (!isSocketFrozen()) return false;
		if (!freezeWarned) {
			freezeWarned = true;
			String who = boundPlayerName == null ? "unbound" : boundPlayerName;
			plugin.getLogger().warning(command + " rejected - socket frozen for " + who
				+ " from " + socket.getRemoteSocketAddress() + ".");
		}
		if (line != null) send(line);
		return true;
	}

	private void warnPlotOnce(String command) {
		if (plotWarned) return;
		plotWarned = true;
		String who = boundPlayerName == null ? "unbound" : boundPlayerName;
		plugin.getLogger().warning(command + " rejected - outside plot for " + who
			+ " from " + socket.getRemoteSocketAddress() + ".");
	}

	// create a cuboid of lots of blocks
	private void setCuboid(Location pos1, Location pos2, int blockType, byte data) {
		int minX, maxX, minY, maxY, minZ, maxZ;
		World world = pos1.getWorld();
		minX = pos1.getBlockX() < pos2.getBlockX() ? pos1.getBlockX() : pos2.getBlockX();
		maxX = pos1.getBlockX() >= pos2.getBlockX() ? pos1.getBlockX() : pos2.getBlockX();
		minY = pos1.getBlockY() < pos2.getBlockY() ? pos1.getBlockY() : pos2.getBlockY();
		maxY = pos1.getBlockY() >= pos2.getBlockY() ? pos1.getBlockY() : pos2.getBlockY();
		minZ = pos1.getBlockZ() < pos2.getBlockZ() ? pos1.getBlockZ() : pos2.getBlockZ();
		maxZ = pos1.getBlockZ() >= pos2.getBlockZ() ? pos1.getBlockZ() : pos2.getBlockZ();

		// long counters: an int one wraps at Integer.MAX_VALUE, so `<= max` never ends there
		for (long x = minX; x <= maxX; ++x) {
			for (long z = minZ; z <= maxZ; ++z) {
				for (long y = minY; y <= maxY; ++y) {
					updateBlock(world, (int) x, (int) y, (int) z, blockType, data);
				}
			}
		}
	}

	// get a cuboid of lots of blocks
	private String getBlocks(Location pos1, Location pos2) {
		StringBuilder blockData = new StringBuilder();

		int minX, maxX, minY, maxY, minZ, maxZ;
		World world = pos1.getWorld();
		minX = pos1.getBlockX() < pos2.getBlockX() ? pos1.getBlockX() : pos2.getBlockX();
		maxX = pos1.getBlockX() >= pos2.getBlockX() ? pos1.getBlockX() : pos2.getBlockX();
		minY = pos1.getBlockY() < pos2.getBlockY() ? pos1.getBlockY() : pos2.getBlockY();
		maxY = pos1.getBlockY() >= pos2.getBlockY() ? pos1.getBlockY() : pos2.getBlockY();
		minZ = pos1.getBlockZ() < pos2.getBlockZ() ? pos1.getBlockZ() : pos2.getBlockZ();
		maxZ = pos1.getBlockZ() >= pos2.getBlockZ() ? pos1.getBlockZ() : pos2.getBlockZ();

		// long counters, for the same reason as setCuboid
		for (long y = minY; y <= maxY; ++y) {
			 for (long x = minX; x <= maxX; ++x) {
				 for (long z = minZ; z <= maxZ; ++z) {
					blockData.append(LegacyBlocks.legacyId(world.getBlockAt((int) x, (int) y, (int) z))).append(",");
				}
			}
		}

		return blockData.substring(0, blockData.length() > 0 ? blockData.length() - 1 : 0);	// We don't want last comma
	}

	// updates a block
	private void updateBlock(World world, Location loc, int blockType, byte blockData) {
		Block thisBlock = world.getBlockAt(loc);
		updateBlock(thisBlock, blockType, blockData);
	}
	
	private void updateBlock(World world, int x, int y, int z, int blockType, byte blockData) {
		Block thisBlock = world.getBlockAt(x,y,z);
		updateBlock(thisBlock, blockType, blockData);
	}
	
	private void updateBlock(Block thisBlock, int blockType, byte blockData) {
		BlockData target = LegacyBlocks.toBlockData(blockType, blockData);
		if (target == null) return;
		// check to see if the block is different - otherwise leave it
		if (!thisBlock.getBlockData().equals(target)) {
			thisBlock.setBlockData(target, true);
		}
	}
	
	// gets the current player
	public Player getCurrentPlayer() {
		Player player = attachedPlayer;
		// if the player hasnt already been retreived for this session, go and get it.
		if (player == null) {
			player = plugin.getHostPlayer();
			attachedPlayer = player;
		}
		return player;
	}

	// True if `p` is this session's player - used to scope reactive event streams so a session only
	// sees its own player's moves/deaths/block edits (unless allow-global-events is on). Runs in hot
	// event handlers as a passive filter, so it never latches state. Fails CLOSED (#44): an unbound
	// session on a multi-player server matches nobody, so it can't observe an arbitrary real player.
	//   1. explicitly bound (setPlayer) -> match that player, independent of who else is online;
	//   2. sandbox on and unbound -> match nobody, even if this is the only player online (#18);
	//   3. sandbox off, unbound, <=1 player online -> match (single-player scripts keep today's feed);
	//   4. unbound with several players online -> false (no silent fallback to the first-online player).
	boolean isForCurrentPlayer(Player p) {
		if (p == null) return false;
		if (boundPlayerId != null) return boundPlayerId.equals(p.getUniqueId());
		if (plugin.isSandboxEnabled()) return false;
		return plugin.getServer().getOnlinePlayers().size() <= 1;
	}
	
	public Player getCurrentPlayer(String name) {
		// if a named player is returned use that
		Player player = plugin.getNamedPlayer(name);
		// otherwise if there is an attached player for this session use that
		if (player == null) {
			player = attachedPlayer;
			// otherwise go and get the host player and make that the attached player
			if (player == null) {
				player = plugin.getHostPlayer();
				attachedPlayer = player;
			}
		}
		return player;
	}

	// ---- shared entity geometry --------------------------------------------
	// The player.* and entity.* pos/tile/direction/rotation/pitch commands differ only in how
	// the target is resolved (attached player vs. lookup-by-id) and in their null policy; the
	// geometry is identical, so it lives here once. getRotation is the sole asymmetry: the
	// player variant flips a negative yaw to positive, the entity variant does not (flipYaw).

	private String entityGetPos(Entity target) {
		return geometry.locationToRelative(target.getLocation());
	}

	private void entitySetPos(Entity target, String x, String y, String z) {
		Location loc = target.getLocation();
		// keep current pitch/yaw so teleporting only moves the target
		Location dest = geometry.parseRelativeLocation(x, y, z, loc.getPitch(), loc.getYaw());
		if (rejectSandbox(dest, "setPos", false)) return;
		if (rejectChunk(dest, "setPos", false)) return;
		target.teleport(dest);
	}

	private String entityGetTile(Entity target) {
		return geometry.blockLocationToRelative(target.getLocation());
	}

	private void entitySetTile(Entity target, String x, String y, String z) {
		Location loc = target.getLocation();
		Location dest = geometry.parseRelativeBlockLocation(x, y, z, loc.getPitch(), loc.getYaw());
		if (rejectSandbox(dest, "setTile", false)) return;
		if (rejectChunk(dest, "setTile", false)) return;
		target.teleport(dest);
	}

	private String entityGetDirection(Entity target) {
		return target.getLocation().getDirection().toString();
	}

	private void entitySetDirection(Entity target, String x, String y, String z) {
		Location loc = target.getLocation();
		loc.setDirection(new Vector(Double.parseDouble(x), Double.parseDouble(y), Double.parseDouble(z)));
		target.teleport(loc);
	}

	private float entityGetRotation(Entity target, boolean flipYaw) {
		float yaw = target.getLocation().getYaw();
		// player.getRotation turns bukkit's 0..-360 into positive numbers; entity.getRotation does not
		if (flipYaw && yaw < 0) yaw = yaw * -1;
		return yaw;
	}

	private void entitySetRotation(Entity target, String yaw) {
		Location loc = target.getLocation();
		loc.setYaw(Float.parseFloat(yaw));
		target.teleport(loc);
	}

	private float entityGetPitch(Entity target) {
		return target.getLocation().getPitch();
	}

	private void entitySetPitch(Entity target, String pitch) {
		Location loc = target.getLocation();
		loc.setPitch(Float.parseFloat(pitch));
		target.teleport(loc);
	}

	/** Logs that an entity command was skipped (missing/unusable target); optionally answers "Fail". */
	private void entitySkipped(String command, String id, boolean sendFail) {
		plugin.getLogger().info(command + ": entity [" + id + "] not found or unusable");
		if (sendFail) send("Fail");
	}

	private String getEntities(World world, int entityType) {
		StringBuilder bdr = new StringBuilder();				
		for (Entity e : world.getEntities()) {
			if (((entityType == -1 && LegacyEntities.typeId(e.getType()) >= 0) || LegacyEntities.typeId(e.getType()) == entityType) && 
				e.getType().isSpawnable() && inCurrentPlot(e)) {
				bdr.append(getEntityMsg(e));
			}
		}
		return bdr.toString();
	}
	
	private String getEntities(World world, int entityId, int distance, int entityType) {
		Entity playerEntity = plugin.getEntity(entityId);
		StringBuilder bdr = new StringBuilder();
		for (Entity e : world.getEntities()) {
			if (((entityType == -1 && LegacyEntities.typeId(e.getType()) >= 0) || LegacyEntities.typeId(e.getType()) == entityType) && 
				e.getType().isSpawnable() && inCurrentPlot(e) &&
				RelativeGeometry.getDistance(playerEntity, e) <= distance) {
				bdr.append(getEntityMsg(e));
			}
		}
		return bdr.toString();
	}

	private String getEntityMsg(Entity entity) {
		StringBuilder bdr = new StringBuilder();
		bdr.append(entity.getEntityId());
		bdr.append(",");
		bdr.append(LegacyEntities.typeId(entity.getType()));
		bdr.append(",");
		bdr.append(entity.getType().toString());
		bdr.append(",");
		bdr.append(entity.getLocation().getX());
		bdr.append(",");
		bdr.append(entity.getLocation().getY());
		bdr.append(",");
		bdr.append(entity.getLocation().getZ());
		bdr.append("|");
		return bdr.toString();
	}

	private int removeEntities(World world, int entityId, int distance, int entityType) {
		int removedEntitiesCount = 0;
		Entity playerEntityId = plugin.getEntity(entityId);
		for (Entity e : world.getEntities()) {
			if ((entityType == -1 || LegacyEntities.typeId(e.getType()) == entityType)
				&& RelativeGeometry.getDistance(playerEntityId, e) <= distance
				&& removableEntity(e) && inCurrentPlot(e)) // only entities this session owns, never players
			{
				e.remove();
				removedEntitiesCount++;
			}
		}
		return removedEntitiesCount;
	}

	private String getBlockHits() {
		return getBlockHits(-1);
	}

	private String getBlockHits(int entityId) {
		StringBuilder b = new StringBuilder();
		for (Iterator<PlayerInteractEvent> iter = interactEventQueue.iterator(); iter.hasNext(); ) {
			PlayerInteractEvent event = iter.next();
			if (entityId == -1 || event.getPlayer().getEntityId() == entityId) {
				Block block = event.getClickedBlock();
				Location loc = block.getLocation();
				b.append(geometry.blockLocationToRelative(loc));
				b.append(",");
				b.append(blockFaceToNotch(event.getBlockFace()));
				b.append(",");
				b.append(event.getPlayer().getEntityId());
				b.append("|");
				iter.remove();
			}
		}
		if (b.length() > 0)
			b.deleteCharAt(b.length() - 1);

		return b.toString();
	}

	private String getChatPosts() {
		return getChatPosts(-1);
	}

	private String getChatPosts(int entityId) {
		StringBuilder b = new StringBuilder();
		for (Iterator<AsyncChatEvent> iter = chatPostedQueue.iterator(); iter.hasNext(); ) {
			AsyncChatEvent event = iter.next();
			if (entityId == -1 || event.getPlayer().getEntityId() == entityId) {
				b.append(event.getPlayer().getEntityId());
				b.append(",");
				b.append(wireText(PlainText.plain(event.message())));
				b.append("|");
				iter.remove();
			}
		}
		if (b.length() > 0)
			b.deleteCharAt(b.length() - 1);
		 return b.toString();
	}

	private String getProjectileHits() {
		return getProjectileHits(-1);
	}

	private String getProjectileHits(int entityId) {
		StringBuilder b = new StringBuilder();
		for (Iterator<ProjectileHitEvent> iter = projectileHitQueue.iterator(); iter.hasNext(); ) {
			ProjectileHitEvent event = iter.next();
			Arrow arrow = (Arrow) event.getEntity();
			LivingEntity shooter = (LivingEntity)arrow.getShooter();
			if (entityId == -1 || shooter.getEntityId() == entityId) {
				if (shooter instanceof Player) {
					Player player = (Player)shooter;
					List<Block> attachedBlocks = arrow.getAttachedBlocks();
					Block block = attachedBlocks.isEmpty()
						? arrow.getLocation().getBlock()
						: attachedBlocks.get(0);
					Location loc = block.getLocation();
					b.append(geometry.blockLocationToRelative(loc));
					b.append(",");
					b.append(1); //blockFaceToNotch(event.getBlockFace()), but don't really care
					b.append(",");
					b.append(wireText(PlainText.plain(player.playerListName())));
					b.append(",");
					Entity hitEntity = event.getHitEntity();
					if(hitEntity!=null){
						if(hitEntity instanceof Player){	
							Player hitPlayer = (Player)hitEntity;
							b.append(wireText(PlainText.plain(hitPlayer.playerListName())));
						}else{
							b.append(wireText(hitEntity.getName()));
						}
					}
				}
				b.append("|");
				arrow.remove();
				iter.remove();
			}						
		}
		if (b.length() > 0)
			b.deleteCharAt(b.length() - 1);
		return b.toString();
	
	}

	private void clearEntityEvents(int entityId) {
		for (Iterator<PlayerInteractEvent> iter = interactEventQueue.iterator(); iter.hasNext(); ) {
			PlayerInteractEvent event = iter.next();
			if (event.getPlayer().getEntityId() == entityId)
				iter.remove();
		}
		for (Iterator<AsyncChatEvent> iter = chatPostedQueue.iterator(); iter.hasNext(); ) {
			AsyncChatEvent event = iter.next();
			if (event.getPlayer().getEntityId() == entityId)
				iter.remove();
		}
		for (Iterator<ProjectileHitEvent> iter = projectileHitQueue.iterator(); iter.hasNext(); ) {
			ProjectileHitEvent event = iter.next();
			Arrow arrow = (Arrow) event.getEntity();
			LivingEntity shooter = (LivingEntity)arrow.getShooter();
			if (shooter.getEntityId() == entityId)
				iter.remove();
		}
	}
				
	public void send(Object a) {
		send(String.valueOf(a));
	}

	public void send(String a) {
		if (pendingRemoval) return;
		// bounded queue: a client that stops reading its socket can't make us buffer responses without
		// limit. If it's full the client isn't consuming - stop the session rather than grow memory.
		if (!outQueue.offer(a)) {
			plugin.getLogger().warning("Output queue full (" + MAX_OUT_QUEUE + ") for "
				+ socket.getRemoteSocketAddress() + " - client not reading responses; closing connection.");
			running = false;
			pendingRemoval = true;
		}
	}

	/** Visible for testing: drains responses queued for the socket without starting the I/O threads. */
	java.util.List<String> drainSentForTest() {
		java.util.List<String> sent = new java.util.ArrayList<String>();
		outQueue.drainTo(sent);
		return sent;
	}

	/** Test-only view of the dispatch registry (#46) - guards against a command being dropped or
	 *  misregistered when the registry is edited. */
	java.util.Set<String> registeredCommandsForTest() {
		return commandRegistry.keySet();
	}

	public void close() {
		if (closed) return;
		closed = true;
		running = false;
		pendingRemoval = true;

		// remove the agent marker so it doesn't orphan (close() runs on the main thread)
		if (agent != null) { agent.remove(); agent = null; }

		// This is the main thread, so every wait here freezes the server. Wake the output thread and
		// give it a moment to send the last replies, then close the socket. Closing is what frees a
		// thread blocked in read() or write(); joining first would wait out the full timeout on both.
		try {
			outThread.interrupt();
			outThread.join(closeFlushMs());
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
		try {
			socket.close();
		} catch (Exception e) {
			e.printStackTrace();
		}
		plugin.getLogger().info("Closed connection to" + socket.getRemoteSocketAddress() + ".");
	}

	public void kick(String reason) {
		try {
			out.write(reason);
			out.flush();
		} catch (Exception e) {
		}
		close();
	}

	/** socket listening thread */
	private class InputThread implements Runnable {
		public void run() {
			plugin.getLogger().info("Starting input thread");
			while (running) {
				try {
					String newLine = readBoundedLine(in);
					if (newLine == null) {
						running = false; // EOF or an over-length line - stop reading this connection
					} else {
						enqueueInput(newLine);
					}
				} catch (Exception e) {
					// if its running raise an error
					if (running) {
						if ("Connection reset".equals(e.getMessage())) {
							plugin.getLogger().info("Connection reset");
						} else {
							e.printStackTrace();
						}
						running = false;
					}
				} 
			}
			// Do not close `in` here: that closes the whole socket, cutting off replies the output
			// thread is still sending. The output thread and close() both close it.
		}
	}

	private class OutputThread implements Runnable {
		public void run() {
			plugin.getLogger().info("Starting output thread!");
			while (running) {
				try {
					// block until a line is available (up to 200ms) instead of busy-waiting;
					// the timeout lets the loop notice running=false on shutdown
					String line = outQueue.poll(200, TimeUnit.MILLISECONDS);
					if (line == null) continue;
					out.write(line);
					out.write('\n');
					// drain any further queued lines, then flush once
					while ((line = outQueue.poll()) != null) {
						out.write(line);
						out.write('\n');
					}
					out.flush();
				} catch (Exception e) {
					// if its running raise an error; close() clears running, then interrupts poll()
					if (running) {
						e.printStackTrace();
						running = false;
					}
				}
			}
			// send what was queued before close(), such as the "Fail" that ends an auth lockout
			try {
				String line;
				while ((line = outQueue.poll()) != null) {
					out.write(line);
					out.write('\n');
				}
				out.close();
			} catch (Exception e) {
				// close() shuts the socket on a client that is not reading, so a failure then is expected
				if (!closed) {
					plugin.getLogger().warning("Failed to close out buffer");
					e.printStackTrace();
				}
			}
		}
	}

	/** from CraftBukkit's org.bukkit.craftbukkit.block.CraftBlock.blockFactToNotch */
	public static int blockFaceToNotch(BlockFace face) {
		switch (face) {
		case DOWN:
			return 0;
		case UP:
			return 1;
		case NORTH:
			return 2;
		case SOUTH:
			return 3;
		case WEST:
			return 4;
		case EAST:
			return 5;
		default:
			return 7; // Good as anything here, but technically invalid
		}
	}

}

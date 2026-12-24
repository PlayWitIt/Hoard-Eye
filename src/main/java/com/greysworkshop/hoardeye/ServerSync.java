package com.greysworkshop.hoardeye;

import it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ingame.InventoryScreen;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.item.ItemStack;
import net.minecraft.network.packet.c2s.play.ClickSlotC2SPacket;
import net.minecraft.network.packet.c2s.play.ClientStatusC2SPacket;
import net.minecraft.network.packet.c2s.play.CloseHandledScreenC2SPacket;
import net.minecraft.screen.ScreenHandlerType;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.screen.sync.ItemStackHash;

import java.util.ArrayDeque;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

/**
 * Everything {@link BoxGrab} treats as fact comes from here: what the server has actually sent back, and a way to ask
 * it "have you done everything I've sent so far?" and to know which answer is the one to that question.
 *
 * <p><b>Threads.</b> Packets arrive on the network thread, but 1.21.11 only queues them there; they're applied on the
 * game thread at the start of the next frame, before any tick runs. Every hook that feeds this class runs there (TAIL
 * injections are only ever reached on the game thread, and the one HEAD injection checks), so the bot, which runs at
 * the start of each tick, always sees a settled picture and never races a packet. The two counters a send from
 * another thread could touch are atomic.
 *
 * <p><b>Barriers.</b> The server handles play packets one at a time, in the order they were sent, on its own thread.
 * A request for statistics is handled there too and always answered with exactly one packet, which nothing else
 * sends. So when the answer to a request sent after some clicks arrives, everything those clicks made the server send
 * (slot corrections, full copies of the screen) arrived before it, and the client's copy of the screen is the
 * server's. Just before the request a full copy of the open screen is asked for too: a click on the gap between slots
 * with an out-of-date number, which is what a person clicking the gap sends. It changes nothing, and it's only
 * answered while that screen is open on the server, so it also proves the screen is still open.
 *
 * <p><b>Block changes.</b> Since 1.19 the client shows a placed or broken block straight away and the server confirms
 * it afterwards with an acknowledgement of the action's sequence number. Until then the block the client shows is a
 * guess; from the acknowledgement on, it's whatever the server has (it puts back the real block if it refused).
 */
public final class ServerSync {
	private ServerSync() {}

	/** A count of everything heard, so "after this" is just a comparison. */
	private static long clock;
	private static int lastAck = -1;
	/** When each screen, by its number, last arrived in full. */
	private static final Int2LongOpenHashMap fullSyncAt = new Int2LongOpenHashMap();
	private static int openedSyncId = -1;
	private static ScreenHandlerType<?> openedType;
	private static long openedAt = -1;
	private static int serverClosedSyncId = -1;
	private static long serverClosedAt = -1;
	private static final AtomicInteger statsAsked = new AtomicInteger(), statsAnswered = new AtomicInteger();
	/** The round trip, smoothed, in milliseconds: network and server lag together, as measured on our own requests. */
	private static double rttMs = -1;
	private static double worstMs;

	/** Someone picked up an item: who, and what it was. */
	record Pickup(int itemEntityId, int collectorId, ItemStack stack, long at) {}

	private static final ArrayDeque<Pickup> pickups = new ArrayDeque<>();

	static {
		fullSyncAt.defaultReturnValue(-1);
	}

	// ---- Fed by the mixins, on the game thread ----

	public static void onAck(int sequence) {
		lastAck = Math.max(lastAck, sequence);
		clock++;
	}

	public static void onOpenScreen(int syncId, ScreenHandlerType<?> type) {
		openedSyncId = syncId;
		openedType = type;
		openedAt = ++clock;
	}

	public static void onInventory(int syncId) {
		fullSyncAt.put(syncId, ++clock);
	}

	public static void onServerClosedScreen(int syncId) {
		serverClosedSyncId = syncId;
		serverClosedAt = ++clock;
	}

	/** Every request for statistics, whoever sends it: each gets one answer, in order, which is how ours is told apart. */
	public static void onStatsRequested() {
		statsAsked.incrementAndGet();
	}

	public static void onStatsAnswered() {
		statsAnswered.incrementAndGet();
		clock++;
	}

	public static void onPickup(int itemEntityId, int collectorId, ItemStack stack) {
		pickups.add(new Pickup(itemEntityId, collectorId, stack, ++clock));
		while (pickups.size() > 32) pickups.poll();
	}

	static void reset() {
		clock = 0;
		lastAck = -1;
		fullSyncAt.clear();
		openedSyncId = serverClosedSyncId = -1;
		openedType = null;
		openedAt = serverClosedAt = -1;
		// Answers still on their way from the old connection will never come.
		statsAnswered.set(statsAsked.get());
		pickups.clear();
		rttMs = -1;
		worstMs = 0;
	}

	// ---- Asking ----

	/** Now, on the clock: everything after this is new. */
	static long mark() {
		return clock;
	}

	/** The sequence number the last block action used. The next one will be higher. */
	static int sequence(ClientWorld world) {
		return ((com.greysworkshop.hoardeye.mixin.ClientWorldAccessor) world).hoardeye$pendingUpdates().getSequence();
	}

	/** The server has dealt with the block action of this sequence number, and the client now shows its result. */
	static boolean acked(int sequence) {
		return sequence >= 0 && lastAck >= sequence;
	}

	/** The screen the server opened after {@code mark}, if any: its number, or -1. */
	static int openedSince(long mark) {
		return openedAt > mark ? openedSyncId : -1;
	}

	static ScreenHandlerType<?> openedType() {
		return openedType;
	}

	/** This screen arrived in full after {@code mark}. */
	static boolean fullSyncSince(int syncId, long mark) {
		return fullSyncAt.get(syncId) > mark;
	}

	/** The server shut this screen itself after {@code mark}. */
	static boolean serverClosedSince(int syncId, long mark) {
		return serverClosedAt > mark && serverClosedSyncId == syncId;
	}

	/** The latest pickup after {@code mark} of something matching. */
	static Pickup pickupSince(long mark, Predicate<ItemStack> what) {
		Pickup found = null;
		for (Pickup p : pickups) if (p.at() > mark && what.test(p.stack())) found = p;
		return found;
	}

	/** A round trip, in ticks, with room for a slow moment. At least two. */
	static int rttTicks() {
		double ms = rttMs < 0 ? fallbackMs() : Math.max(rttMs, worstMs * 0.75);
		return Math.max(2, (int) Math.ceil(ms / 50.0) + 1);
	}

	/** How long to give the server before saying it's slow, or asking again: several round trips, never under a second. */
	static int patienceTicks() {
		return Math.min(200, Math.max(20, rttTicks() * 4 + 10));
	}

	private static double fallbackMs() {
		MinecraftClient client = MinecraftClient.getInstance();
		var handler = client.getNetworkHandler();
		var entry = handler == null || client.player == null ? null : handler.getPlayerListEntry(client.player.getUuid());
		return entry == null ? 150 : Math.max(50, entry.getLatency());
	}

	private static void sample(double ms) {
		rttMs = rttMs < 0 ? ms : rttMs * 0.75 + ms * 0.25;
		// The worst recent one, fading, so one lag spike stretches the waits for a while and then stops.
		worstMs = Math.max(ms, worstMs * 0.9);
	}

	/**
	 * Asks the server to catch up: a full copy of the open screen if {@code full}, then the request whose answer means
	 * everything sent before it has been dealt with.
	 */
	static Barrier barrier(ClientPlayerEntity p, boolean full) {
		long mark = clock;
		int syncId = p.currentScreenHandler.syncId;
		if (full) {
			// Slot -1 is the gap between slots: nothing happens there. (-999, outside the window, would throw the cursor.)
			p.networkHandler.sendPacket(new ClickSlotC2SPacket(syncId, -1, (short) -1, (byte) 0, SlotActionType.PICKUP,
					new Int2ObjectOpenHashMap<>(), ItemStackHash.EMPTY));
			// A click in your own inventory with no screen open: shut it again, as the game does when you close it.
			if (syncId == 0 && !(MinecraftClient.getInstance().currentScreen instanceof InventoryScreen)) {
				p.networkHandler.sendPacket(new CloseHandledScreenC2SPacket(0));
			}
		}
		int before = statsAsked.get();
		p.networkHandler.sendPacket(new ClientStatusC2SPacket(ClientStatusC2SPacket.Mode.REQUEST_STATS));
		// The send hook counts it. Should some other mod have sent it around the hook, count it here.
		if (statsAsked.get() == before) statsAsked.incrementAndGet();
		return new Barrier(statsAsked.get(), syncId, mark, System.nanoTime(), full);
	}

	/** One request to catch up, and whether it has been answered. */
	static final class Barrier {
		private final int ticket, syncId;
		private final long mark, sentAt;
		private final boolean full;
		private boolean measured;

		private Barrier(int ticket, int syncId, long mark, long sentAt, boolean full) {
			this.ticket = ticket;
			this.syncId = syncId;
			this.mark = mark;
			this.sentAt = sentAt;
			this.full = full;
		}

		/** The server has dealt with everything sent before this, and all it sent back has arrived. */
		boolean answered() {
			boolean done = statsAnswered.get() >= ticket;
			if (done && !measured) {
				measured = true;
				sample((System.nanoTime() - sentAt) / 1e6);
			}
			return done;
		}

		/** The full copy of the screen came back: the screen was still open on the server when it got there. */
		boolean screenConfirmed() {
			return full && fullSyncSince(syncId, mark);
		}

		int syncId() {
			return syncId;
		}

		long mark() {
			return mark;
		}

		/** How long it's been waiting, in milliseconds. */
		double ageMs() {
			return (System.nanoTime() - sentAt) / 1e6;
		}
	}
}

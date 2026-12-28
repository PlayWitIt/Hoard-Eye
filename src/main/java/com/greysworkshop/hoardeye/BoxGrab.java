package com.greysworkshop.hoardeye;

import com.greysworkshop.hoardeye.mixin.InteractionManagerAccessor;
import com.greysworkshop.hoardeye.mixin.MinecraftClientInvoker;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.ShulkerBoxBlock;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ingame.InventoryScreen;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.network.ClientPlayerInteractionManager;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.BundleContentsComponent;
import net.minecraft.component.type.ContainerComponent;
import net.minecraft.enchantment.Enchantment;
import net.minecraft.enchantment.Enchantments;
import net.minecraft.entity.Entity;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.BlockItem;
import net.minecraft.item.BundleItem;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.network.packet.c2s.play.BundleItemSelectedC2SPacket;
import net.minecraft.registry.Registries;
import net.minecraft.registry.entry.RegistryEntry;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.ScreenHandlerType;
import net.minecraft.screen.ShulkerBoxScreenHandler;
import net.minecraft.screen.slot.Slot;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Formatting;
import net.minecraft.util.Hand;
import net.minecraft.util.PlayerInput;
import net.minecraft.util.collection.DefaultedList;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

/**
 * The bot behind {@link BoxPicker}. A shulker box can only be opened as a placed block, so it takes the box out of its
 * container, sets it down at your feet, opens it, does the planned moves, breaks it, picks it up and puts it back in
 * the very slot it came from.
 *
 * <p>It's a state machine in which no step starts until the server has confirmed the one before. It never goes on a
 * timer and never assumes a click worked:
 * <ol>
 * <li><b>{@link Step#RETRIEVE}</b>: the container is open and its contents have arrived; the box is swapped into a
 * hotbar slot; a {@linkplain ServerSync#barrier barrier} brings back the server's own copy of the screen, and only if
 * that copy has the box in that slot, the old slot empty and nothing on the cursor does it go on.
 * <li><b>{@link Step#PLACE}</b>: anywhere you could click it down by hand and get it back ({@link BoxPlace}); the view turns to it one tick
 * before the click so the server has seen where you're looking; then it waits for the server's acknowledgement of the
 * placement, after which the client shows the server's block, not its own guess. Only a box there counts.
 * <li><b>{@link Step#OPEN}</b>: a right-click on the confirmed box, then wait. The screen opening and its contents
 * both arrive before the click's acknowledgement, so an acknowledgement with no screen means "refused", and it tries
 * again straight away, aiming somewhere else on the box, a few times, backing off a little each time.
 * <li><b>{@link Step#TRANSFER}</b>: the moves, in batches; after each, a barrier, and the server's copy is checked
 * slot by slot against what should now be where. Short? Again from what's really there. Something on the cursor?
 * Put down before anything else.
 * <li><b>{@link Step#CLOSE}</b> and <b>{@link Step#BREAK}</b>: shut only with an empty cursor (the server drops a
 * cursor stack it can't fit when a screen shuts) and a free slot for the box to come back to; break; wait for the
 * acknowledgement, and only a block gone on the server counts.
 * <li><b>{@link Step#COLLECT}</b>: until the server puts a box with exactly the contents it was closed with into the
 * inventory. Somebody else picking it up is reported by name.
 * <li><b>{@link Step#REOPEN}</b> and <b>{@link Step#PUT_BACK}</b>: open the container it came from, check that what
 * opened is that container and has arrived, put the box in its slot, and wait for the server's copy to show it there.
 * </ol>
 *
 * <p>Fast is fine, but only as fast as the confirmations come: each step goes the moment the last one is confirmed
 * (with Instant, with no pause between moves either), so it works at any ping and on a lagging server. If something
 * keeps failing it doesn't just stop: it gets the box back, and if even that can't be done it says plainly where the
 * box is. While it runs it holds the controls, so a stray key can't throw the box in your hand away or walk you off.
 */
public final class BoxGrab {
	/** The run, in order. Each step only lets the next one start once the server has confirmed it. */
	enum Step { IDLE, RETRIEVE, UNEQUIP, PLACE, OPEN, TRANSFER, CLOSE, BREAK, COLLECT, REOPEN, PUT_BACK, ARRANGE_INV }

	/** Within a step: lining up, the action itself, and waiting on the server's answer to it. */
	private enum Stage { PREPARE, CROUCH, AIM, ACT, CONFIRM, VERIFY }

	private enum Phase { TAKE, BUNDLES, STORE, TIDY, ARRANGE }

	/** Part of what's inside a bundle sitting in slot {@code slot}: this many of this item. */
	record BundlePick(int slot, ItemStack item, int amount) {}

	/**
	 * One box's part of the plan. {@code want[i]} is how many to take from slot i, {@code deposits} what to put in, and
	 * {@code tidy} whether to sort it afterwards. With {@code loose}, it's the open container itself: nothing goes anywhere.
	 */
	record Request(int sourceSlot, boolean sourceIsInventory, int inventoryIndex, ItemStack box, List<ItemStack> contents,
			int[] want, BlockPos container, int containerSlots, boolean fromInventoryScreen, List<ItemStack> deposits, boolean tidy, boolean loose,
			List<BundlePick> bundlePicks, Map<Integer, ItemStack> pins) {}

	// ---- Tuning ----

	/** Most clicks sent in one tick, so a big pick can't trip a server's packet limit. */
	private static final int CLICK_BUDGET = 40;
	/** A fast player clicks about ten times a second, so one action is 100 ms. At the default 2x the bot does one a tick. */
	private static final double HUMAN_ACTION_TICKS = 2;
	private static final int MAX_TAKE_TRIES = 6, MAX_SPOTS = 8, MAX_OPEN_TRIES = 6, MAX_BREAK_TRIES = 8, MAX_REOPEN_TRIES = 12, MAX_FIXES = 3;
	/** How often one part of the plan picks up where it was after its screen was shut, and how often it's begun again from the chest. */
	private static final int MAX_RESUMES = 4, MAX_RESTARTS = 2;
	/** How long it holds off for danger to pass, and how long it keeps trying to walk when it can't just now, in ticks. */
	private static final int GUARD_WAIT = 100, STRAY_WAIT = 60;
	/** The longest any step waits on a server that has stopped answering before it stops and says where everything is: 30 s. */
	private static final int GIVE_UP = 600;
	private static final int OPEN_TIMEOUT = 600, BREAK_TIMEOUT = 600, REOPEN_TIMEOUT = 800;
	/** How long the drop may be out of sight after the break before it counts as gone, and how long picking it up may take. */
	private static final int DROP_UNSEEN = 100, COLLECT_TIMEOUT = 400;
	/** How far the bot will walk back to a box it was pushed away from. Further than that and it stops and says where it is. */
	private static final double WALK_LIMIT = 6;
	private static final long USE_ANSWER_MS = 10_000;

	// ---- The run ----

	private static Step step = Step.IDLE;
	private static Stage stage = Stage.PREPARE;
	/** Ticks in this step, in this stage of it, and in the whole run. */
	private static int ticks, stageTicks, totalTicks;
	private static Request request;
	private static int hotbar, savedSelected;
	private static float savedYaw, savedPitch;
	/** Where you stood when this began, within reach of the container: where to go back to. */
	private static Vec3d standAt;
	private static Item boxItem;
	private static Text boxName;
	private static BlockPos spot;
	/** The click that puts it there. */
	private static BoxPlace.Spot place;
	/** Every click crouched, once plain ones have been turned down everywhere: a block may be taking them for itself. */
	private static boolean crouchAlways;
	/** Stood still, crouching: only ever for the one click that sets the box down. */
	private static final PlayerInput CROUCH = new PlayerInput(false, false, false, false, false, true, false);
	private static final List<BlockPos> triedSpots = new ArrayList<>();
	/** Moves to undo at the end: inventory slot, swapped with the hotbar slot. Last in, first undone. */
	private static final List<int[]> swaps = new ArrayList<>();
	private static Map<Item, Integer> before = new LinkedHashMap<>();
	private static final List<String> notes = new ArrayList<>();
	/** The question to the server this step is waiting on, and the block action whose acknowledgement it waits for. */
	private static ServerSync.Barrier barrier;
	private static int seq = -1;
	/** The block action a catch-up request was sent about, because its acknowledgement was overdue. */
	private static int barrierFor = -1;
	/** Anything the server sends after this is an answer to what the step just did. */
	private static long mark;
	/** Clicks sent so far, and how many of them the last answered barrier came after: equal means nothing is unconfirmed. */
	private static int clicksSent, truthAt = -1;
	/** The tick the view last turned. The movement packet carrying it goes out later that same tick. */
	private static int aimTick = -1;
	/** What the bot presses this tick; null stands still, and doesn't crouch: that would stop a box opening. */
	private static PlayerInput drive;
	private static boolean controlling, breaking;
	/** Where the box is: on the ground as a block (server-confirmed), broken into a drop, back in the inventory. */
	private static boolean boxPlaced, boxBroken, boxSecured, returned;
	/** The box was full, the inventory too: it's being opened again only to put something in and make room. */
	private static boolean reopenForRoom;
	private static int boxOutTick, boxInHandTick, boxBackTick, brokenTick;
	/** What the box held, as the server had it when it was shut: the box that comes back has to hold exactly this. */
	private static List<ItemStack> boxContents = List.of();
	/** The inventory as the server had it just before the break, to tell the returning box from any already there. */
	private static ItemStack[] beforeBreak;
	private static int boxSyncId = -1, containerSyncId = -1, putTarget = -1;
	/** The box's own screen, kept after it shuts: the last the client saw of what's in it. */
	private static ScreenHandler boxHandler;
	/** Picking up began with clicks the server may never have seen (it shut the box first): its copy of the inventory was asked for. */
	private static boolean collectSynced;
	private static Direction breakFace = Direction.UP;
	private static int openTries, breakTries, reopenTries, putBackTries, fixes, dropUnseen, besideDrop, roomTries;
	/** When the box was confirmed open and ready: the HUD says so for a moment. */
	private static int readyTick = -100;
	private static double nextAction, pace;

	// ---- Getting over a hiccup ----

	/** The box's screen shut under us: it's being opened again to go on with this part of the moves (null: with the next). */
	private static boolean resuming, resumeLoose;
	private static Phase resumePhase;
	private static int resumes, restarts, stray;
	/** Something went wrong that's worth another go once the box is safely home, and the notes that then needn't be said. */
	private static boolean hiccup;
	private static final List<String> hiccupNotes = new ArrayList<>();
	/** Where the box wouldn't open: not there again. */
	private static final Set<BlockPos> avoid = new HashSet<>();
	/** The part whose container is being opened again before it can begin, and the last one that was done for. */
	private static Request toStart, reopenedFor;

	// ---- The moves while it's open ----

	private static Phase phase, checking;
	private static final ArrayDeque<Phase> phases = new ArrayDeque<>();
	/** How many are still to come out of each slot of the box. */
	private static int[] left = new int[0];
	private static int[] shouldRemain, storeBase, storeLeft, bundleLeft, bundleBase;
	private static int nextWant, nextStore, nextBundle, takeTries;
	private static boolean storeFirst, looseRun;
	private static ScreenHandler looseHandler;
	private static final Set<Integer> arrangeSkip = new HashSet<>();
	private static int arrangePasses;

	// ---- The whole plan ----

	private static final ArrayDeque<Request> queue = new ArrayDeque<>();
	/** Inventory slots to get right at the very end. */
	private static Map<Integer, ItemStack> finalPins = new LinkedHashMap<>();
	/** What you're wearing or holding in your offhand that has to come off first, and what each of those slots held. */
	private static final Set<Integer> gearOff = new LinkedHashSet<>();
	private static final Map<Integer, ItemStack> gearBefore = new LinkedHashMap<>();
	private static final Map<String, Integer> gotTotals = new LinkedHashMap<>(), storedTotals = new LinkedHashMap<>();
	private static int boxesBack, runNumber, runTotal;
	private static boolean stopRequested, queueFailed, anyTidy, boxSkipped;
	/** Just getting a box you've got open off the ground and into your inventory. */
	private static boolean grabbing;

	// ---- Remembering what you clicked ----

	/** The block last right-clicked, until a screen opens or it's too long ago for one to be its answer. */
	private static BlockHitResult lastUsed;
	private static long lastUsedAt;
	/** The block the screen that's open came from. Null for a screen no block opened: an entity's, or a server's menu. */
	private static BlockHitResult openedFrom;
	/** Where the next click on a block (the box, or the container) goes. */
	private static BlockHitResult target;
	/** Set when a step moves on and the next can act in this same tick, rather than a tick later. */
	private static boolean again;
	private static long stopAt;

	// ---- On screen ----

	private static BoxHud.Tone tone = BoxHud.Tone.WORKING;
	private static String detail = "";
	private static int lastAlarm;
	/** A box left out when the connection dropped: said again when you're back. */
	private static String leftOut;
	private static final StringBuilder timing = new StringBuilder();

	// ---- For the self-test ----

	/** Self-test: leave the container open at the end, so its contents can be read. */
	static boolean testKeepOpen;
	/** Self-test: pretend the server lost the clicks for this many passes over the box. */
	static int testLoseClicks;
	static int lastTakeTries;
	/** Self-test: pretend somebody just walked up. */
	static boolean testGuardTrip;
	/** The last run's result, for the self-test. */
	static boolean lastOk;
	static String lastMessage = "";
	static int lastTicks, lastBoxOutTicks, lastGroundTicks;
	/** How often the last plan went on after a shut screen, and began again; and the ticks its own pauses took. */
	static int lastResumes, lastRestarts, pausedTicks;
	private static int pausedAt;
	/** Self-test: pretend this many placements were refused. */
	static int testFailPlaces;
	/** Self-test: only these cells may be used. */
	static Predicate<BlockPos> testOnlySpots;
	/** How the container was last clicked to reopen it, for the self-test. */
	static double lastReopenDistance;
	static BlockHitResult lastReopenAim;
	static boolean lastReopenByKey;

	private BoxGrab() {}

	public static boolean running() {
		return step != Step.IDLE;
	}

	static Step step() {
		return step;
	}

	/** Self-test: in the middle of moving things in or out. */
	static boolean movingThings() {
		return step == Step.TRANSFER && stage == Stage.ACT && phase != null;
	}

	static BlockPos spot() {
		return spot;
	}

	/** While set, the game's own "attack isn't held" check mustn't cancel the break. */
	public static boolean holdingBreak() {
		return breaking;
	}

	/** While it runs, gameplay keys don't act: drop would throw the box in your hand away, swap hands would take it out of it. */
	public static boolean controlsInput() {
		return controlling && running();
	}

	/** Nor does the mouse turn you: every click is aimed, and a fussy server checks what you're looking at. */
	public static boolean locksLook() {
		return controlsInput();
	}

	/** What the bot presses this tick, for the input mixin: walking somewhere, or standing still and not crouching. */
	public static PlayerInput botInput() {
		if (!controlsInput()) return null;
		return drive != null ? drive : PlayerInput.DEFAULT;
	}

	/** Every screen the server opens, once the game has opened it. */
	public static void onOpenScreen(int syncId, ScreenHandlerType<?> type) {
		// The bot's own screens don't count: it's reopening the container this all began from.
		if (!running()) {
			openedFrom = lastUsed != null && System.currentTimeMillis() - lastUsedAt <= USE_ANSWER_MS ? lastUsed : null;
			lastUsed = null;
		}
	}

	public static void noteUse(BlockHitResult hit) {
		if (running()) return;
		lastUsed = hit;
		lastUsedAt = System.currentTimeMillis();
	}

	/** The container that's open, if it's a block we could reopen; null for an entity or a server's menu. */
	static BlockPos openContainer(MinecraftClient client) {
		ClientPlayerEntity p = client.player;
		if (openedFrom == null || p == null || client.world == null || p.currentScreenHandler == p.playerScreenHandler) return null;
		// That it answered with this screen is the proof. What the block looks like here isn't: a server may hide chests.
		BlockPos pos = openedFrom.getBlockPos();
		return client.world.getBlockState(pos).getBlock() instanceof ShulkerBoxBlock ? null : pos;
	}

	public static boolean isBox(ItemStack stack) {
		return !stack.isEmpty() && Block.getBlockFromItem(stack.getItem()) instanceof ShulkerBoxBlock;
	}

	/** How far you can click, as the server will check it, less a little. */
	static double reach(PlayerEntity p) {
		return p.getBlockInteractionRange() - 0.1;
	}

	// ---- Where the box goes ----

	/** Cells the box could go in from here, best first (worked out by {@link BoxPlace}). */
	static List<BlockPos> spots(ClientPlayerEntity p, ClientWorld world) {
		List<BlockPos> list = new ArrayList<>();
		for (BoxPlace.Spot s : BoxPlace.find(p, world, new ItemStack(Items.SHULKER_BOX), List.of(), false)) list.add(s.cell());
		return list;
	}

	/** Whether the picked items and the box itself all fit in the inventory. */
	static boolean fits(PlayerInventory inv, List<ItemStack> contents, int[] want, int boxInventoryIndex) {
		return BoxSim.fits(inv, contents, want, boxInventoryIndex);
	}

	/** How long breaking the box will take with the best tool carried, in ticks. */
	static int breakTicks(PlayerInventory inv) {
		float speed = breakSpeed(bestTool(inv) < 0 ? ItemStack.EMPTY : inv.getStack(bestTool(inv)));
		// Hardness 2, and no tool is required for the drop: the game's formula is hardness * 30 / speed ticks.
		return MathHelper.ceil(2f * 30 / speed);
	}

	private static int bestTool(PlayerInventory inv) {
		int best = -1;
		float top = 1;
		for (int i = 0; i < PlayerInventory.MAIN_SIZE; i++) {
			ItemStack s = inv.getStack(i);
			if (s.isEmpty() || (s.isDamageable() && s.getMaxDamage() - s.getDamage() <= 2)) continue;
			float speed = breakSpeed(s);
			if (speed > top) {
				top = speed;
				best = i;
			}
		}
		return best;
	}

	private static float breakSpeed(ItemStack s) {
		BlockState box = Blocks.SHULKER_BOX.getDefaultState();
		float speed = s.getMiningSpeedMultiplier(box);
		if (speed > 1) {
			for (RegistryEntry<Enchantment> e : s.getEnchantments().getEnchantments()) {
				if (e.matchesKey(Enchantments.EFFICIENCY)) {
					int level = s.getEnchantments().getLevel(e);
					speed += level * level + 1;
				}
			}
		}
		return speed;
	}

	// ---- Emergency: get this box off the ground ----

	/** The placed box whose screen is open, if you opened it yourself. */
	static BlockPos placedBoxOpen(MinecraftClient client) {
		ClientPlayerEntity p = client.player;
		if (running() || p == null || client.world == null || openedFrom == null || !(p.currentScreenHandler instanceof ShulkerBoxScreenHandler)) return null;
		BlockPos pos = openedFrom.getBlockPos();
		return client.world.getBlockState(pos).getBlock() instanceof ShulkerBoxBlock ? pos : null;
	}

	/**
	 * Whether a box could come back to you if it were broken now: it needs a slot of its own, and anything on the
	 * cursor comes back to your inventory first when the screen closes.
	 */
	static boolean roomToGrab(MinecraftClient client) {
		ClientPlayerEntity p = client.player;
		if (p == null) return false;
		ItemStack[] slots = BoxSim.copyOf(p.getInventory());
		ItemStack cursor = p.currentScreenHandler.getCursorStack();
		if (!cursor.isEmpty()) BoxSim.insert(slots, cursor.copy());
		for (ItemStack s : slots) if (s.isEmpty()) return true;
		return false;
	}

	/** Shuts the box you're looking through, breaks it and picks it up, the quickest way there is that's still checked. */
	static void grabOpenBox(MinecraftClient client) {
		BlockPos at = placedBoxOpen(client);
		if (at == null) return;
		ClientPlayerEntity p = client.player;
		if (!roomToGrab(client)) {
			p.sendMessage(Text.translatable("hoardeye.grab.grab_full_message").formatted(Formatting.RED), true);
			return;
		}
		Item item = client.world.getBlockState(at).getBlock().asItem();
		ScreenHandler h = p.currentScreenHandler;
		resetPlan();
		grabbing = true;
		runTotal = 1;
		runNumber = 1;
		List<ItemStack> inside = new ArrayList<>();
		for (int i = 0; i < 27 && i < h.slots.size(); i++) inside.add(h.slots.get(i).getStack().copy());
		Request r = new Request(-1, false, -1, new ItemStack(item), inside, new int[inside.size()], null, -1, false, List.of(), false, false, List.of(), Map.of());
		begin(client, r);
		boxName = null;
		// As fast as it goes, whatever the speed is set to: that's what this button is for.
		pace = 0;
		spot = at;
		boxPlaced = true;
		boxOutTick = 0;
		boxSyncId = h.syncId;
		boxContents = inside;
		hotbar = savedSelected;
		go(Step.CLOSE);
	}

	// ---- The whole plan ----

	/** Starts a plan of one or more parts. They run one after another; anything that goes wrong stops what's left. */
	static void startQueue(MinecraftClient client, List<Request> plan) {
		startQueue(client, plan, Map.of(), Set.of());
	}

	/**
	 * And, once the rest is done, these inventory slots (armour and offhand too) end up holding exactly these. What's in
	 * the {@code takeOff} slots comes off at the start, as some of it goes into a box.
	 */
	static void startQueue(MinecraftClient client, List<Request> plan, Map<Integer, ItemStack> inventoryPins, Set<Integer> takeOff) {
		resetPlan();
		finalPins = new LinkedHashMap<>(inventoryPins);
		gearOff.addAll(takeOff);
		for (int index : takeOff) gearBefore.put(index, client.player.getInventory().getStack(index).copy());
		queue.addAll(plan);
		runTotal = plan.size();
		if (!gearOff.isEmpty() && !plan.isEmpty() && plan.stream().allMatch(Request::loose)) {
			// No box comes out, so nothing would shut the container on the way: do that by itself, and open it again after.
			Request first = plan.get(0);
			begin(client, new Request(-1, false, -1, ItemStack.EMPTY, List.of(), new int[0], first.container(), first.containerSlots(), false,
					List.of(), false, false, List.of(), Map.of()));
			hotbar = savedSelected;
			go(Step.UNEQUIP);
			return;
		}
		startNext(client);
	}

	private static void resetPlan() {
		queue.clear();
		finalPins = new LinkedHashMap<>();
		gearOff.clear();
		gearBefore.clear();
		boxSkipped = false;
		gotTotals.clear();
		storedTotals.clear();
		notes.clear();
		boxesBack = runNumber = runTotal = 0;
		stopRequested = queueFailed = anyTidy = grabbing = false;
		lastResumes = lastRestarts = pausedTicks = restarts = 0;
		avoid.clear();
		toStart = reopenedFor = null;
		timing.setLength(0);
		BoxHud.clearFlash();
	}

	private static void startNext(MinecraftClient client) {
		Request next = queue.poll();
		ClientPlayerEntity p = client.player;
		if (next == null || p == null) {
			if (p != null && (queueFailed || stopRequested)) finalPins = dressAgain(p.getInventory());
			// A box that couldn't be set down never took what you had on for it.
			else if (p != null && boxSkipped) finalPins.putAll(dressAgain(p.getInventory()));
			if (p != null && !finalPins.isEmpty()) {
				arrangeSkip.clear();
				arrangePasses = 0;
				if (request == null) request = new Request(-1, false, -1, ItemStack.EMPTY, List.of(), new int[0], null, -1, false, List.of(), false, true, List.of(), Map.of());
				begin(client, request);
				go(Step.ARRANGE_INV);
				return;
			}
			finish(client);
			return;
		}
		ScreenHandler h = p.currentScreenHandler;
		if (next.container() != null && next != reopenedFor && !stopRequested
				&& (h == p.playerScreenHandler || next.containerSlots() >= 0 && containerSlotCount(h, p.getInventory()) != next.containerSlots())) {
			// Its container isn't open (the server shut it between two boxes, say): open it again rather than leave this one out.
			reopenedFor = next;
			begin(client, next);
			toStart = next;
			go(Step.REOPEN);
			return;
		}
		runNumber++;
		// Loose items are moved in the container itself: if that couldn't be opened again, whatever is open isn't it.
		if (next.loose() && (h == p.playerScreenHandler || containerSlotCount(h, p.getInventory()) != next.contents().size())) {
			notes.add(tr("loose_skipped"));
			startNext(client);
			return;
		}
		if (!next.loose()) next = whereItIsNow(h, p, next);
		if (!next.loose() && (next.sourceSlot() >= h.slots.size() || !ItemStack.areEqual(h.slots.get(next.sourceSlot()).getStack(), next.box()))) {
			notes.add(tr("skipped", next.box().getName()));
			startNext(client);
			return;
		}
		start(client, next);
	}

	/** Moved to another slot of the container meanwhile, and only one is exactly it: that's still the box you meant. */
	private static Request whereItIsNow(ScreenHandler h, ClientPlayerEntity p, Request r) {
		if (r.sourceIsInventory() || r.sourceSlot() < 0 || r.sourceSlot() < h.slots.size() && ItemStack.areEqual(h.slots.get(r.sourceSlot()).getStack(), r.box())) return r;
		int at = -1;
		for (Slot s : h.slots) {
			if (s.inventory == p.getInventory() || !ItemStack.areEqual(s.getStack(), r.box())) continue;
			if (at >= 0) return r;
			at = s.id;
		}
		return at < 0 ? r : new Request(at, false, r.inventoryIndex(), r.box(), r.contents(), r.want(), r.container(), r.containerSlots(),
				r.fromInventoryScreen(), r.deposits(), r.tidy(), r.loose(), r.bundlePicks(), r.pins());
	}

	/** Something failed that may well work the next time: said only if it's never put right. */
	private static void hiccup(String note) {
		hiccup = true;
		if (notes.contains(note)) return;
		notes.add(note);
		hiccupNotes.add(note);
	}

	/**
	 * What's left to do of a part that didn't go right, now the box is back in its slot; null if that's nothing, or not
	 * to be tried again. Only what the server's copy of the box shows is still missing, so nothing is ever taken twice.
	 */
	private static Request rest(ScreenHandler h) {
		if (!hiccup || stopRequested || grabbing || looseRun || restarts >= MAX_RESTARTS || request.box().isEmpty()) return null;
		if (!request.sourceIsInventory() && request.container() == null || request.sourceSlot() < 0 || request.sourceSlot() >= h.slots.size()) return null;
		ItemStack box = h.slots.get(request.sourceSlot()).getStack();
		if (!isBox(box) || !box.isOf(boxItem) || !Objects.equals(box.get(DataComponentTypes.CUSTOM_NAME), boxName)) return null;
		// Never touched: all of it again.
		if (ItemStack.areEqual(box, request.box())) return request;
		// Half done. Counting what went in, or came out of a bundle, can't be told from here; what's still to come out can.
		if (!boxSecured || !request.deposits().isEmpty() || !request.bundlePicks().isEmpty()) return null;
		DefaultedList<ItemStack> now = DefaultedList.ofSize(27, ItemStack.EMPTY);
		ContainerComponent c = box.get(DataComponentTypes.CONTAINER);
		if (c != null) c.copyTo(now);
		int[] want = new int[request.want().length];
		boolean more = false;
		for (int i = 0; i < want.length && i < 27; i++) {
			ItemStack was = request.contents().get(i), is = now.get(i);
			if (request.want()[i] <= 0 || !ItemStack.areItemsAndComponentsEqual(was, is)) continue;
			want[i] = Math.max(0, is.getCount() - Math.max(0, was.getCount() - request.want()[i]));
			more |= want[i] > 0;
		}
		if (!more) return null;
		return new Request(request.sourceSlot(), request.sourceIsInventory(), request.inventoryIndex(), box.copy(), List.copyOf(now), want, request.container(),
				request.containerSlots(), request.fromInventoryScreen(), request.deposits(), request.tidy(), request.loose(), request.bundlePicks(), request.pins());
	}

	/**
	 * The G key while it runs. Whatever's out comes back; nothing new starts. Pressed again while it's stopping, it hands
	 * you the controls straight away and says where the box is: for when you need them more than the box.
	 */
	public static void requestStop() {
		if (!running()) return;
		if (stopRequested) {
			// A key held down repeats: only a second, separate press takes over.
			if (System.currentTimeMillis() - stopAt < 400) return;
			MinecraftClient client = MinecraftClient.getInstance();
			abort(client, boxIsOut() ? tr("took_over", where()) : tr("took_over_safe"));
			return;
		}
		stopAt = System.currentTimeMillis();
		stopRequested = true;
		queue.clear();
		notes.add(tr("stopped"));
	}

	/**
	 * Cut short: your main inventory stays as it is, but you still end up dressed. Whatever you chose to wear, if it made
	 * it out of its box; otherwise what you had on before it was taken off.
	 */
	private static Map<Integer, ItemStack> dressAgain(PlayerInventory inv) {
		Map<Integer, ItemStack> pins = new LinkedHashMap<>();
		finalPins.forEach((index, stack) -> {
			if (index >= PlayerInventory.MAIN_SIZE && !stack.isEmpty() && carrying(inv, stack)) pins.put(index, stack);
		});
		gearBefore.forEach((index, stack) -> {
			if (!pins.containsKey(index) && inv.getStack(index).isEmpty() && carrying(inv, stack)) pins.put(index, stack);
		});
		return pins;
	}

	private static boolean carrying(PlayerInventory inv, ItemStack stack) {
		int n = 0;
		for (int i = 0; i < PlayerInventory.MAIN_SIZE; i++) if (ItemStack.areItemsAndComponentsEqual(inv.getStack(i), stack)) n += inv.getStack(i).getCount();
		return !stack.isEmpty() && n >= stack.getCount();
	}

	private static boolean guardTripped(ClientPlayerEntity p, ClientWorld world) {
		if (testGuardTrip) return true;
		if (!ModConfig.INSTANCE.boxPickerGuard) return false;
		if (p.hurtTime > 0) return true;
		for (var other : world.getPlayers()) if (other != p && other.squaredDistanceTo(p) <= 64) return true;
		return false;
	}

	// ---- Will it all fit? (worked out on paper by BoxSim) ----

	/**
	 * Roughly how long a plan takes, in ticks. Every step waits for one answer from the server, so it's mostly round
	 * trips: about seven a box (out, placed, open, checked, broken, reopened, back), plus the moves, the break and the
	 * server's own pickup delay.
	 */
	static double estimateTicks(ClientPlayerEntity p, List<Request> plan) {
		double pace = pace();
		int rtt = ServerSync.rttTicks();
		double total = 0;
		for (Request r : plan) {
			int actions = 0;
			for (int w : r.want()) if (w > 0) actions++;
			actions += r.deposits().size() + r.bundlePicks().size() + (r.tidy() ? 6 : 0);
			if (r.loose()) {
				total += pace * actions + rtt + 2;
				continue;
			}
			total += pace * actions + breakTicks(p.getInventory()) + 18 + rtt * 7;
		}
		return total;
	}

	/** Ticks between actions at the chosen speed; none with Instant, which still waits for every confirmation. */
	private static double pace() {
		return ModConfig.INSTANCE.boxPickerInstant ? 0 : HUMAN_ACTION_TICKS * 100.0 / Math.max(10, ModConfig.INSTANCE.boxPickerSpeed);
	}

	/** Asks the server for the truth now. Answered once its copy of the open screen is the client's. */
	static void resync(ClientPlayerEntity p) {
		ServerSync.barrier(p, true);
	}

	// ---- Starting one part ----

	/** Takes the controls and resets everything for one part of the plan. */
	private static void begin(MinecraftClient client, Request r) {
		ClientPlayerEntity p = client.player;
		request = r;
		PlayerInventory inv = p.getInventory();
		if (!controlling) {
			// Keys already held, or presses already counted, mustn't act on the box later.
			KeyBinding.unpressAll();
			if (p.isUsingItem()) client.interactionManager.stopUsingItem(p);
			controlling = true;
		}
		savedYaw = p.getYaw();
		savedPitch = p.getPitch();
		savedSelected = inv.getSelectedSlot();
		standAt = p.getEntityPos();
		target = null;
		aimTick = -1;
		boxItem = r.box().getItem();
		boxName = r.box().get(DataComponentTypes.CUSTOM_NAME);
		boxContents = r.contents();
		swaps.clear();
		triedSpots.clear();
		triedSpots.addAll(avoid);
		resuming = resumeLoose = hiccup = false;
		resumePhase = null;
		resumes = stray = 0;
		hiccupNotes.clear();
		toStart = null;
		place = null;
		crouchAlways = false;
		before = inventoryCounts(inv);
		totalTicks = 0;
		boxOutTick = boxInHandTick = boxBackTick = brokenTick = -1;
		boxPlaced = boxBroken = boxSecured = returned = reopenForRoom = false;
		breaking = false;
		drive = null;
		spot = null;
		barrier = null;
		seq = barrierFor = -1;
		boxSyncId = containerSyncId = putTarget = -1;
		boxHandler = null;
		collectSynced = false;
		openTries = breakTries = reopenTries = putBackTries = fixes = dropUnseen = besideDrop = roomTries = 0;
		readyTick = -100;
		takeTries = 0;
		pace = pace();
		nextAction = 0;
		left = r.want().clone();
		beforeBreak = null;
		tone = BoxHud.Tone.WORKING;
		detail = "";
	}

	static void start(MinecraftClient client, Request r) {
		begin(client, r);
		ClientPlayerEntity p = client.player;
		looseRun = r.loose();
		storeFirst = !BoxSim.runOrder(BoxSim.copyOf(p.getInventory()), r, true);
		if (looseRun) {
			looseHandler = p.currentScreenHandler;
			hotbar = savedSelected;
			go(Step.TRANSFER);
			beginPhases(client, p);
			return;
		}
		go(Step.RETRIEVE);
	}

	// ---- The loop ----

	public static void onDisconnect() {
		if (running() && boxIsOut() && spot != null) leftOut = tr("disconnected", spot.toShortString());
		breaking = false;
		controlling = false;
		drive = null;
		queue.clear();
		finalPins = new LinkedHashMap<>();
		stopRequested = false;
		lastUsed = openedFrom = null;
		step = Step.IDLE;
		ServerSync.reset();
	}

	/** Back in a world after the connection dropped with a box out: say where it was. */
	public static void onJoin(MinecraftClient client) {
		if (leftOut == null || client.player == null) return;
		client.player.sendMessage(Text.empty().append(Text.literal("[Hoard Eye] ").formatted(Formatting.GOLD)).append(Text.literal(leftOut).formatted(Formatting.RED)), false);
		BoxHud.cue(BoxHud.Cue.WARN);
		leftOut = null;
	}

	/** Runs at the start of each client tick: the packets of this frame are in, and the movement packet hasn't gone yet. */
	public static void tick(MinecraftClient client) {
		if (step == Step.IDLE) return;
		ClientPlayerEntity p = client.player;
		ClientWorld world = client.world;
		if (p == null || world == null || client.interactionManager == null) {
			onDisconnect();
			return;
		}
		// A paused single-player game: the server isn't ticking, so nothing would be answered.
		if (client.isPaused()) return;
		if (p.isDead()) {
			abort(client, tr("died"));
			return;
		}
		ticks++;
		stageTicks++;
		totalTicks++;
		drive = null;
		watchBox(client, p, world);
		// A confirmation that lets the next step go is acted on in the same tick: speed only ever comes from answers.
		for (int pass = 0; pass < 8 && step != Step.IDLE; pass++) {
			again = false;
			switch (step) {
				case RETRIEVE -> retrieve(client, p);
				case UNEQUIP -> unequip(client, p);
				case PLACE -> place(client, p, world);
				case OPEN -> open(client, p, world);
				case TRANSFER -> transfer(client, p);
				case CLOSE -> close(client, p);
				case BREAK -> breakBox(client, p, world);
				case COLLECT -> collect(client, p, world);
				case REOPEN -> reopen(client, p, world);
				case PUT_BACK -> putBack(client, p);
				case ARRANGE_INV -> arrangeInventory(client, p);
				default -> {}
			}
			if (!again) break;
		}
	}

	/** While the box stands placed: did something happen to it that the bot didn't do? Someone broke it, say. */
	private static void watchBox(MinecraftClient client, ClientPlayerEntity p, ClientWorld world) {
		if (!boxPlaced || boxBroken || boxSecured || spot == null || step == Step.BREAK || step == Step.COLLECT) return;
		// Our own guess, still waiting on its answer, isn't news.
		if (seq >= 0 && !ServerSync.acked(seq)) return;
		if (isOurBoxBlock(world.getBlockState(spot))) return;
		boxBroken = true;
		brokenTick = totalTicks;
		notes.add(tr("broken_by_other", spot.toShortString()));
		// What you wanted may still be in it: once it's home, on with the rest.
		hiccup = true;
		resuming = false;
		BoxHud.cue(BoxHud.Cue.WARN);
		tone = BoxHud.Tone.DANGER;
		HoardEyeClient.LOGGER.warn("Box picker: the box at {} went without us breaking it", spot.toShortString());
		// The server shuts its screen by itself, and anything on its cursor comes back to the inventory.
		lastSeenContents();
		beforeBreak = BoxSim.copyOf(p.getInventory());
		mark = ServerSync.mark();
		breaking = false;
		go(Step.COLLECT);
	}

	// ---- Step 1: out of the container ----

	private static void retrieve(MinecraftClient client, ClientPlayerEntity p) {
		ScreenHandler h = p.currentScreenHandler;
		PlayerInventory inv = p.getInventory();
		switch (stage) {
			case PREPARE -> {
				if (!ready()) return;
				// Before anything moves, the screen the box is in has to be open and filled in by the server.
				if (!request.sourceIsInventory() && h != p.playerScreenHandler && h.getRevision() == 0) {
					waitingFor(client, "waiting");
					return;
				}
				if ((!request.sourceIsInventory() && h == p.playerScreenHandler) || request.sourceSlot() >= h.slots.size()
						|| !ItemStack.areEqual(h.slots.get(request.sourceSlot()).getStack(), request.box())) {
					if (h == p.playerScreenHandler && request.container() != null && request != reopenedFor && !stopRequested) {
						// The box didn't move: the container shut in the moment before this began. Open it again and begin then.
						HoardEyeClient.LOGGER.info("Box picker: the container was shut before the box came out, opening it again");
						lastResumes++;
						reopenedFor = toStart = request;
						runNumber--;
						go(Step.REOPEN);
						return;
					}
					notes.add(tr("skipped", request.box().getName()));
					endRun(client, p, true);
					return;
				}
				containerSyncId = h.syncId;
				if (request.sourceIsInventory() && request.inventoryIndex() < 9) {
					// Already in the hotbar: nothing to move, and nothing of ours is waiting to be confirmed.
					hotbar = request.inventoryIndex();
					go(gearOff.isEmpty() ? Step.PLACE : Step.UNEQUIP);
					return;
				}
				hotbar = chooseHotbar(inv);
				if (!request.sourceIsInventory() && !inv.getStack(hotbar).isEmpty()) {
					// A full hotbar: park that item in an empty slot for now, and it goes back at the end.
					int free = firstEmptyMain(inv);
					if (free < 0) {
						notes.add(tr("no_room"));
						endRun(client, p, false);
						return;
					}
					click(client, h, slotOf(h, inv, free), hotbar, SlotActionType.SWAP);
					swaps.add(new int[]{free, hotbar});
				} else if (request.sourceIsInventory() && !inv.getStack(hotbar).isEmpty()) {
					swaps.add(new int[]{request.inventoryIndex(), hotbar});
				}
				click(client, h, request.sourceSlot(), hotbar, SlotActionType.SWAP);
				acted();
				ask(p, true);
				detail = tr("detail.checking");
				stage(Stage.VERIFY);
			}
			case VERIFY -> {
				if (!answered(client)) return;
				if (h.syncId != containerSyncId || !barrier.screenConfirmed()) {
					// The server shut the container (out of reach, say) around the clicks, so they may never have counted.
					// What's on you now is only known once it says: shut ours too and ask about the inventory.
					if (h != p.playerScreenHandler) p.closeHandledScreen();
					ask(p, true);
					stage(Stage.CONFIRM);
					return;
				}
				ItemStack held = inv.getStack(hotbar), was = h.slots.get(request.sourceSlot()).getStack();
				// The box in that very hotbar slot, nothing left behind in its slot, nothing on the cursor: gate 1.
				if (ItemStack.areEqual(held, request.box()) && h.getCursorStack().isEmpty() && (request.sourceIsInventory() || was.isEmpty())) {
					detail = "";
					go(gearOff.isEmpty() ? Step.PLACE : Step.UNEQUIP);
					return;
				}
				if (ItemStack.areEqual(held, request.box()) && !request.sourceIsInventory() && !was.isEmpty()) {
					// The hotbar slot wasn't empty on the server, and what was in it went into the chest. Swap back: all as it was.
					click(client, h, request.sourceSlot(), hotbar, SlotActionType.SWAP);
					hiccup(tr("desync_swap"));
					BoxHud.cue(BoxHud.Cue.DESYNC);
				} else {
					hiccup(tr("not_taken_out"));
				}
				// Nothing is out: undo any parking, and confirm that too.
				go(Step.PUT_BACK);
			}
			case CONFIRM -> {
				if (!answered(client)) return;
				if (barrier.screenConfirmed() && ItemStack.areEqual(inv.getStack(hotbar), request.box()) && p.currentScreenHandler.getCursorStack().isEmpty()) {
					// It did come out before the container shut: on with it, and the container gets reopened at the end.
					detail = "";
					go(gearOff.isEmpty() ? Step.PLACE : Step.UNEQUIP);
					return;
				}
				hiccup(tr("not_taken_out"));
				// It's still in the container, which shut: open that again, and have another go.
				if (request.container() != null) go(Step.REOPEN);
				else endRun(client, p, true);
			}
			default -> stage(Stage.PREPARE);
		}
	}

	// ---- Between: take off what's going into a box ----

	/**
	 * Armour and the offhand can only be reached in your own inventory, so this waits until the container is shut. What
	 * comes off goes into the main inventory, from where it's put in like anything else.
	 */
	private static void unequip(MinecraftClient client, ClientPlayerEntity p) {
		PlayerInventory inv = p.getInventory();
		if (stage == Stage.VERIFY) {
			if (!answered(client)) return;
			boolean left = false;
			for (int index : gearOff) left |= !inv.getStack(index).isEmpty();
			if (left && ++roomTries < 3) {
				stage(Stage.PREPARE);
				return;
			}
			if (left) notes.add(tr("not_unequipped"));
			roomTries = 0;
			gearOff.clear();
			detail = "";
			// With no box in hand this was only to put things loose in the container: open that again.
			go(request.box().isEmpty() ? Step.REOPEN : Step.PLACE);
			return;
		}
		if (!ready()) return;
		if (p.currentScreenHandler != p.playerScreenHandler) {
			p.closeHandledScreen();
			acted();
			return;
		}
		for (int index : gearOff) {
			int id = slotOf(p.playerScreenHandler, inv, index);
			if (id >= 0 && !inv.getStack(index).isEmpty()) quickMove(client, p.playerScreenHandler, p.playerScreenHandler.slots.get(id));
		}
		acted();
		ask(p, true);
		detail = tr("detail.checking");
		stage(Stage.VERIFY);
	}

	// ---- Step 2: set it down ----

	private static void place(MinecraftClient client, ClientPlayerEntity p, ClientWorld world) {
		PlayerInventory inv = p.getInventory();
		switch (stage) {
			case PREPARE -> {
				// The container shuts first, as yours would: nothing is on the cursor, as checked a moment ago.
				if (p.currentScreenHandler != p.playerScreenHandler || client.currentScreen != null) {
					if (!ready()) return;
					p.closeHandledScreen();
					acted();
				}
				inv.setSelectedSlot(hotbar);
				// The bot holds the controls and doesn't crouch; give the server the tick it takes to hear that.
				if (p.isSneaking() || stageTicks < 1) return;
				// The last moment to change your mind: nothing has left your hands yet.
				boolean danger = guardTripped(p, world);
				if (danger && !stopRequested && stageTicks < GUARD_WAIT) {
					// The box is safe in your hand. A knock or someone passing by is soon over: only if it isn't does this stop.
					detail = tr("detail.guard");
					tone = BoxHud.Tone.WAITING;
					return;
				}
				if (stopRequested || danger) {
					if (!stopRequested) {
						stopRequested = true;
						queue.clear();
						notes.add(tr("guard_stopped"));
					}
					go(Step.REOPEN);
					return;
				}
				if (!ItemStack.areEqual(inv.getStack(hotbar), request.box())) {
					// Not in hand after all (another mod moved it, say): it goes back unplaced.
					hiccup(tr("not_taken_out"));
					go(Step.REOPEN);
					return;
				}
				List<BoxPlace.Spot> options = BoxPlace.find(p, world, request.box(), triedSpots, crouchAlways);
				if (testOnlySpots != null) options.removeIf(o -> !testOnlySpots.test(o.cell()));
				if (options.isEmpty() || triedSpots.size() >= MAX_SPOTS) {
					// Something may only be passing through (a mob, an item, you still sliding to a stop): look again for a second.
					if (stageTicks < 20) {
						detail = tr("detail.looking");
						return;
					}
					// Refused everywhere, or nowhere left: once more round, crouching, in case the blocks here take the clicks themselves.
					if (!triedSpots.isEmpty() && !crouchAlways) {
						crouchAlways = true;
						triedSpots.clear();
						stage(Stage.PREPARE);
						return;
					}
					notes.add(tr("no_spot"));
					if (triedSpots.isEmpty()) notes.add(tr("why." + BoxPlace.why().name().toLowerCase(Locale.ROOT)));
					go(Step.REOPEN);
					return;
				}
				place = options.get(0);
				spot = place.cell();
				triedSpots.add(spot);
				if (testFailPlaces > 0) {
					testFailPlaces--;
					return;
				}
				if (triedSpots.size() > 1) {
					detail = tr("detail.try", triedSpots.size(), Math.min(MAX_SPOTS, triedSpots.size() + options.size() - 1));
					tone = BoxHud.Tone.WAITING;
				}
				if (place.sneak()) {
					drive = CROUCH;
					stage(Stage.CROUCH);
					return;
				}
				aim(p, place.click().getPos());
				stage(Stage.AIM);
			}
			case CROUCH -> {
				// Against a chest, say: crouched, a click places instead of opening it. The server has to hear of the crouch
				// first, and your eyes come down with it, so the aim is worked out afresh from there.
				drive = CROUCH;
				if (!p.isSneaking() || stageTicks < 3) {
					if (stageTicks > 20) stage(Stage.PREPARE);
					return;
				}
				BoxPlace.Spot lower = BoxPlace.again(p, world, request.box(), place);
				if (lower == null) {
					drive = null;
					stage(Stage.PREPARE);
					return;
				}
				place = lower;
				aim(p, place.click().getPos());
				stage(Stage.AIM);
			}
			case AIM -> {
				if (place.sneak()) drive = CROUCH;
				if (aimSent()) stageNow(Stage.ACT);
			}
			case ACT -> {
				if (place.sneak()) drive = CROUCH;
				if (!ready()) return;
				// Still clear, still in hand, still in reach: the world may have changed in the last tick.
				if (!BoxPlace.still(p, world, request.box(), place) || !ItemStack.areEqual(inv.getStack(hotbar), request.box())) {
					drive = null;
					stage(Stage.PREPARE);
					return;
				}
				mark = ServerSync.mark();
				int sent = ServerSync.sequence(world);
				ActionResult result = client.interactionManager.interactBlock(p, Hand.MAIN_HAND, place.click());
				// The click has gone while crouched; stand up again, as a crouch would stop the box opening.
				drive = null;
				swing(p, result);
				seq = ServerSync.sequence(world);
				if (seq == sent) {
					// Nothing went (outside the world border): another spot.
					stage(Stage.PREPARE);
					return;
				}
				if (boxOutTick < 0) boxOutTick = totalTicks;
				acted();
				// Look now at where the open will click (the client already shows its guess of the box), so the movement
				// packet carries it and the open can go the moment the placement is confirmed.
				if (isOurBoxBlock(world.getBlockState(spot))) aim(p, aimAt(p, world, spot, 0, null).getPos());
				detail = tr("detail.confirming");
				stage(Stage.CONFIRM);
			}
			case CONFIRM -> {
				if (!ServerSync.acked(seq)) {
					// A server can ignore the click outright (one not taking clicks yet, say), and then no acknowledgement ever
					// comes. After a while, ask it to catch up: once that's answered, an acknowledgement would have come with it.
					if (stageTicks > ServerSync.patienceTicks() && barrierFor != seq) {
						ask(p, true);
						barrierFor = seq;
					}
					if (barrierFor == seq && barrier.answered()) {
						truthAt = askedAt;
						// Its copy of your inventory decides. The box still in your hand: it ignored the placement, so
						// another spot. Gone from your hand: it was placed, and only the acknowledgement is late, so wait on.
						if (ItemStack.areEqual(inv.getStack(hotbar), request.box())) {
							BoxHud.cue(BoxHud.Cue.RETRY);
							stage(Stage.PREPARE);
							return;
						}
					}
					waitingFor(client, "waiting");
					return;
				}
				if (isOurBoxBlock(world.getBlockState(spot))) {
					// Gate 2: the server has the box standing there.
					boxPlaced = true;
					detail = "";
					tone = BoxHud.Tone.WORKING;
					BoxHud.cue(BoxHud.Cue.BOX_OUT);
					goNow(Step.OPEN);
					return;
				}
				// Refused here. The client took the box out of your hand when it guessed; ask what's really there.
				BoxHud.cue(BoxHud.Cue.RETRY);
				ask(p, true);
				detail = tr("detail.checking");
				stage(Stage.VERIFY);
			}
			case VERIFY -> {
				if (!answered(client)) return;
				if (ItemStack.areEqual(inv.getStack(hotbar), request.box())) {
					// Still in hand: try the next spot.
					stage(Stage.PREPARE);
					return;
				}
				int elsewhere = findUnplacedBox(inv);
				if (elsewhere >= 0) {
					// In the inventory, just not that slot: it goes back into the container from wherever it is.
					notes.add(tr("no_spot"));
					go(Step.REOPEN);
					return;
				}
				if (isOurBoxBlock(world.getBlockState(spot))) {
					// It stands there after all: the news of it only came later.
					boxPlaced = true;
					detail = "";
					goNow(Step.OPEN);
					return;
				}
				ItemEntity dropped = findDrop(world, p);
				if (dropped != null && isReturningBox(dropped.getStack())) {
					// Set down and broken again at once, by something: it's lying right there.
					boxPlaced = boxBroken = true;
					brokenTick = totalTicks;
					beforeBreak = BoxSim.copyOf(inv);
					hiccup = true;
					go(Step.COLLECT);
					return;
				}
				if (stageTicks < 20 + ServerSync.rttTicks()) return;
				// Neither in hand nor standing where it was put. Never guess which box nearby might be it: say so.
				abort(client, tr("lost_track", where()));
			}
		}
	}

	private static boolean isOurBoxBlock(BlockState state) {
		return state.getBlock() instanceof ShulkerBoxBlock && state.getBlock().asItem() == boxItem;
	}

	// ---- Step 3: open it, retrying until the server does ----

	private static void open(MinecraftClient client, ClientPlayerEntity p, ClientWorld world) {
		ScreenHandler h = p.currentScreenHandler;
		switch (stage) {
			case PREPARE -> {
				// Stopping before it's open: nothing to do in it, so straight on to getting it back.
				if (stopRequested && !reopenForRoom) {
					go(Step.CLOSE);
					return;
				}
				if (openTries >= MAX_OPEN_TRIES || ticks > OPEN_TIMEOUT) {
					hiccup(tr("not_opened"));
					avoid.add(spot);
					resuming = false;
					reopenForRoom = false;
					go(Step.CLOSE);
					return;
				}
				if (!ready()) return;
				// Set down crouching: stand up first, so the server knows, and the aim is from where your eyes will be.
				if ((p.isSneaking() || p.isInSneakingPose()) && stageTicks < 10) return;
				if (!inReach(p, spot)) {
					walkBack(client, p, world, spot);
					return;
				}
				target = aimAt(p, world, spot, openTries, null);
				if (aim(p, target.getPos())) stage(Stage.AIM);
				else stageNow(Stage.ACT);
			}
			case AIM -> {
				if (aimSent()) stageNow(Stage.ACT);
			}
			case ACT -> {
				// Crouching with something in either hand would use the item instead; the bot doesn't crouch, but check.
				if (p.isSneaking()) return;
				mark = ServerSync.mark();
				ActionResult result = client.interactionManager.interactBlock(p, Hand.MAIN_HAND, target);
				swing(p, result);
				seq = ServerSync.sequence(world);
				openTries++;
				if (openTries > 1) {
					BoxHud.cue(BoxHud.Cue.RETRY);
					tone = BoxHud.Tone.WAITING;
					detail = tr("detail.open_try", openTries, MAX_OPEN_TRIES);
				} else {
					detail = tr("detail.confirming");
				}
				acted();
				stage(Stage.CONFIRM);
			}
			case CONFIRM -> {
				int opened = ServerSync.openedSince(mark);
				if (opened >= 0 && h.syncId == opened) {
					if (!(h instanceof ShulkerBoxScreenHandler)) {
						// Something else came up instead, a server's menu say: shut it (nothing is on its cursor) and try again.
						p.closeHandledScreen();
						stage(Stage.PREPARE);
						return;
					}
					// The contents come in the same breath as the screen; until they're here it isn't ready.
					if (!ServerSync.fullSyncSince(opened, mark) && h.getRevision() == 0) return;
					boxSyncId = opened;
					boxHandler = h;
					List<ItemStack> now = new ArrayList<>();
					for (int i = 0; i < 27; i++) now.add(h.slots.get(i).getStack().copy());
					if (!reopenForRoom && !resuming && !sameStacks(now, request.contents())) {
						// The plan is checked against what's really there, slot by slot, so a changed box just means less moves.
						notes.add(tr("contents_changed"));
						HoardEyeClient.LOGGER.info("Box picker: the box held something other than the plan expected");
					}
					boxContents = now;
					// Gate 3: open on the server, contents in.
					tone = BoxHud.Tone.WORKING;
					detail = "";
					readyTick = totalTicks;
					BoxHud.cue(BoxHud.Cue.READY);
					if (reopenForRoom) {
						goNow(Step.CLOSE);
						return;
					}
					if (resuming) {
						resuming = false;
						resume(client, p);
						return;
					}
					goNow(Step.TRANSFER);
					beginPhases(client, p);
					return;
				}
				if (ServerSync.acked(seq)) {
					// The server has dealt with the click and opened nothing: a screen would have come before this.
					int backoff = Math.min(10, 2 + openTries * 2);
					nextAction = totalTicks + backoff;
					stage(Stage.PREPARE);
					return;
				}
				if (stageTicks > ServerSync.patienceTicks()) {
					// No word at all: try again. Should the first answer still come, the screen it opens is just as good.
					stage(Stage.PREPARE);
					return;
				}
				waitingFor(client, "waiting");
			}
			default -> stage(Stage.PREPARE);
		}
	}

	private static boolean sameStacks(List<ItemStack> a, List<ItemStack> b) {
		for (int i = 0; i < Math.max(a.size(), b.size()); i++) {
			ItemStack x = i < a.size() ? a.get(i) : ItemStack.EMPTY, y = i < b.size() ? b.get(i) : ItemStack.EMPTY;
			if (!ItemStack.areEqual(x, y)) return false;
		}
		return true;
	}

	// ---- Step 4: the moves, each batch checked against the server's copy ----

	private static void transfer(MinecraftClient client, ClientPlayerEntity p) {
		ScreenHandler h = p.currentScreenHandler;
		if (!workingOn(h)) {
			closedUnderUs(client, p);
			return;
		}
		if (stage == Stage.VERIFY) {
			if (!answered(client)) return;
			verifyPhase(client, p);
			return;
		}
		if (phase == null) {
			nextPhase(client, p);
			return;
		}
		switch (phase) {
			case TAKE -> take(client, p);
			case STORE -> store(client, p);
			case TIDY -> tidy(client, p);
			case ARRANGE -> arrangeBox(client, p);
			case BUNDLES -> bundles(client, p);
		}
	}

	/** The box's screen (or the container's) shut without us: whatever came out came out; on to getting the box back. */
	private static void closedUnderUs(MinecraftClient client, ClientPlayerEntity p) {
		if (!stopRequested && resumes < MAX_RESUMES && (!looseRun || request.container() != null)) {
			// Open it again and go on. What had got through by then is seen from the server's copy, and only the rest is done.
			resumes++;
			lastResumes++;
			HoardEyeClient.LOGGER.info("Box picker: the screen was shut during {}, opening it again ({})", phase, resumes);
			BoxHud.cue(BoxHud.Cue.RETRY);
			if (p.currentScreenHandler != p.playerScreenHandler) p.closeHandledScreen();
			resumePhase = phase;
			nextAction = totalTicks + 2 + resumes * 3;
			if (looseRun) {
				resumeLoose = true;
				reopenTries = 0;
				go(Step.REOPEN);
				return;
			}
			lastSeenContents();
			resuming = true;
			openTries = 0;
			go(Step.OPEN);
			return;
		}
		hiccup(tr("closed_early"));
		if (looseRun) {
			endRun(client, p, true);
			return;
		}
		lastSeenContents();
		go(Step.CLOSE);
	}

	/** Open again: on with the moves, after first asking what of them had already been done. */
	private static void resume(MinecraftClient client, ClientPlayerEntity p) {
		goNow(Step.TRANSFER);
		takeTries = 0;
		phase = resumePhase;
		if (phase == null) {
			nextPhase(client, p);
		} else if (phase == Phase.TIDY || phase == Phase.ARRANGE) {
			arrangeSkip.clear();
			arrangePasses = 0;
			stageNow(Stage.ACT);
		} else {
			askServer(p, phase);
		}
	}

	/**
	 * What the box holds, as the client last saw it in its screen, for knowing the box when it comes back. Best effort:
	 * should the server have shut it before the last clicks, they never happened there, and the box is then known by its
	 * kind and name in a slot that's newly filled instead.
	 */
	private static void lastSeenContents() {
		if (boxHandler == null) return;
		List<ItemStack> now = new ArrayList<>();
		for (int i = 0; i < 27; i++) now.add(boxHandler.slots.get(i).getStack().copy());
		boxContents = now;
	}

	private static boolean workingOn(ScreenHandler h) {
		return looseRun ? h == looseHandler : h instanceof ShulkerBoxScreenHandler && h.syncId == boxSyncId;
	}

	/** Lines up what this part of the plan does while the box is open, in the order that makes it all fit. */
	private static void beginPhases(MinecraftClient client, ClientPlayerEntity p) {
		phases.clear();
		boolean takes = false;
		for (int w : request.want()) takes |= w > 0;
		boolean stores = !request.deposits().isEmpty(), bundles = !request.bundlePicks().isEmpty();
		if (storeFirst) {
			if (stores) phases.add(Phase.STORE);
			if (takes) phases.add(Phase.TAKE);
			if (bundles) phases.add(Phase.BUNDLES);
		} else {
			if (takes) phases.add(Phase.TAKE);
			if (bundles) phases.add(Phase.BUNDLES);
			if (stores) phases.add(Phase.STORE);
		}
		if (request.tidy()) phases.add(Phase.TIDY);
		if (!request.pins().isEmpty()) phases.add(Phase.ARRANGE);
		// The tool for the break, if it's in the hotbar already: in hand now, so it's counted by the time the break starts.
		if (!looseRun) {
			int tool = bestTool(p.getInventory());
			if (tool >= 0 && tool < 9) p.getInventory().setSelectedSlot(tool);
		}
		nextPhase(client, p);
	}

	private static void nextPhase(MinecraftClient client, ClientPlayerEntity p) {
		ScreenHandler h = p.currentScreenHandler;
		phase = stopRequested ? null : phases.poll();
		stageNow(Stage.ACT);
		if (phase != null && !workingOn(h)) {
			phases.addFirst(phase);
			phase = null;
			closedUnderUs(client, p);
			return;
		}
		if (phase == null) {
			if (looseRun) endRun(client, p, true);
			else goNow(Step.CLOSE);
			return;
		}
		int size = request.contents().size();
		takeTries = 0;
		switch (phase) {
			case TAKE -> {
				// From what's really there now, which may have grown if things went in first.
				shouldRemain = new int[size];
				for (int i = 0; i < size; i++) shouldRemain[i] = h.slots.get(i).getStack().getCount() - request.want()[i];
				left = request.want().clone();
				nextWant = 0;
			}
			case STORE -> {
				storeBase = new int[request.deposits().size()];
				storeLeft = new int[storeBase.length];
				for (int d = 0; d < storeBase.length; d++) {
					storeBase[d] = countIn(h, request.deposits().get(d));
					storeLeft[d] = request.deposits().get(d).getCount();
				}
				nextStore = 0;
			}
			case ARRANGE -> {
				arrangeSkip.clear();
				arrangePasses = 0;
			}
			case BUNDLES -> {
				List<BundlePick> picks = request.bundlePicks();
				bundleLeft = new int[picks.size()];
				bundleBase = new int[picks.size()];
				for (int n = 0; n < picks.size(); n++) {
					bundleLeft[n] = picks.get(n).amount();
					bundleBase[n] = countInBundle(h.slots.get(picks.get(n).slot()).getStack(), picks.get(n).item());
				}
				nextBundle = 0;
			}
			default -> {}
		}
		detail = "";
		tone = BoxHud.Tone.WORKING;
	}

	/** Don't go on yet: first see what the server says is really in there. */
	private static void askServer(ClientPlayerEntity p, Phase phase) {
		checking = phase;
		ask(p, true);
		detail = tr("detail.checking");
		stage(Stage.VERIFY);
	}

	private static void take(MinecraftClient client, ClientPlayerEntity p) {
		ScreenHandler h = p.currentScreenHandler;
		if (!ready()) return;
		if (stopRequested) {
			nextPhase(client, p);
			return;
		}
		int budget = CLICK_BUDGET;
		boolean lose = testLoseClicks > 0;
		while (nextWant < left.length && budget > 0) {
			int i = nextWant++;
			if (left[i] <= 0) continue;
			Slot slot = h.slots.get(i);
			ItemStack here = slot.getStack();
			ItemStack expected = request.contents().get(i);
			if (here.isEmpty() || !ItemStack.areItemsAndComponentsEqual(here, expected)) continue;
			int amount = Math.min(left[i], here.getCount());
			if (lose) break;
			budget -= amount == here.getCount() ? quickMove(client, h, slot) : movePart(client, p, h, slot, amount, false);
			// One stack per action, at the chosen speed.
			acted();
			if (!ready()) return;
		}
		if (lose) {
			testLoseClicks--;
			nextWant = left.length;
		}
		if (nextWant < left.length) return;
		askServer(p, Phase.TAKE);
	}

	private static int countInBundle(ItemStack bundle, ItemStack kind) {
		BundleContentsComponent contents = bundle.get(DataComponentTypes.BUNDLE_CONTENTS);
		if (contents == null) return 0;
		int n = 0;
		for (ItemStack s : contents.iterate()) if (ItemStack.areItemsAndComponentsEqual(s, kind)) n += s.getCount();
		return n;
	}

	/**
	 * One stack out of a bundle, where it sits, as the game lets you by hand: choose it, right-click it onto the cursor,
	 * drop what you wanted and put the rest back. Stacks in a bundle shift about, so it's looked for afresh every time.
	 */
	private static void bundles(MinecraftClient client, ClientPlayerEntity p) {
		ScreenHandler h = p.currentScreenHandler;
		if (stopRequested) {
			nextPhase(client, p);
			return;
		}
		if (!ready()) return;
		List<BundlePick> picks = request.bundlePicks();
		while (nextBundle < picks.size() && bundleLeft[nextBundle] <= 0) nextBundle++;
		if (nextBundle >= picks.size()) {
			askServer(p, Phase.BUNDLES);
			return;
		}
		BundlePick pick = picks.get(nextBundle);
		Slot slot = h.slots.get(pick.slot());
		BundleContentsComponent contents = slot.getStack().get(DataComponentTypes.BUNDLE_CONTENTS);
		int index = -1;
		if (contents != null) {
			for (int i = 0; i < contents.size(); i++) {
				if (ItemStack.areItemsAndComponentsEqual(contents.get(i), pick.item())) {
					index = i;
					break;
				}
			}
		}
		if (index < 0 || !h.getCursorStack().isEmpty()) {
			bundleLeft[nextBundle] = 0;
			return;
		}
		p.networkHandler.sendPacket(new BundleItemSelectedC2SPacket(slot.id, index));
		BundleItem.setSelectedStackIndex(slot.getStack(), index);
		click(client, h, slot.id, 1, SlotActionType.PICKUP);
		ItemStack out = h.getCursorStack();
		if (out.isEmpty()) {
			bundleLeft[nextBundle] = 0;
			return;
		}
		int amount = Math.min(bundleLeft[nextBundle], out.getCount());
		ItemStack kind = out.copy();
		PlayerInventory inv = p.getInventory();
		if (amount == out.getCount()) {
			for (int guard = 0; !h.getCursorStack().isEmpty() && guard < 36; guard++) {
				Slot room = roomFor(h, inv, kind, 1, false);
				if (room == null) break;
				click(client, h, room.id, 0, SlotActionType.PICKUP);
			}
		} else {
			for (int n = 0; n < amount; n++) {
				Slot room = roomFor(h, inv, kind, 1, false);
				if (room == null) break;
				click(client, h, room.id, 1, SlotActionType.PICKUP);
			}
		}
		// Whatever wasn't wanted goes straight back in the bundle.
		if (!h.getCursorStack().isEmpty()) click(client, h, slot.id, 0, SlotActionType.PICKUP);
		bundleLeft[nextBundle] -= amount;
		acted();
	}

	/** How many of an item the box or container holds. */
	private static int countIn(ScreenHandler h, ItemStack kind) {
		int n = 0;
		for (int i = 0; i < request.contents().size(); i++) {
			ItemStack s = h.slots.get(i).getStack();
			if (ItemStack.areItemsAndComponentsEqual(s, kind)) n += s.getCount();
		}
		return n;
	}

	/** Puts things in, one stack per action. Nothing else in your inventory is touched. */
	private static void store(MinecraftClient client, ClientPlayerEntity p) {
		ScreenHandler h = p.currentScreenHandler;
		if (!ready()) return;
		if (stopRequested) {
			nextPhase(client, p);
			return;
		}
		while (nextStore < storeLeft.length && storeLeft[nextStore] <= 0) nextStore++;
		if (nextStore >= storeLeft.length) {
			askServer(p, Phase.STORE);
			return;
		}
		ItemStack kind = request.deposits().get(nextStore);
		PlayerInventory inv = p.getInventory();
		Slot source = null;
		for (Slot s : h.slots) {
			if (s.inventory == inv && s.getIndex() < PlayerInventory.MAIN_SIZE && ItemStack.areItemsAndComponentsEqual(s.getStack(), kind)) {
				source = s;
				break;
			}
		}
		if (source == null) {
			storeLeft[nextStore] = 0;
			return;
		}
		int amount = Math.min(storeLeft[nextStore], source.getStack().getCount());
		int had = source.getStack().getCount();
		if (amount == had) quickMove(client, h, source);
		else movePart(client, p, h, source, amount, true);
		storeLeft[nextStore] -= had - source.getStack().getCount();
		// The box is full: no use trying this one any more.
		if (source.getStack().getCount() == had) storeLeft[nextStore] = 0;
		acted();
	}

	/** Merges stacks, then puts everything in order, a couple of moves per action. */
	private static void tidy(MinecraftClient client, ClientPlayerEntity p) {
		ScreenHandler h = p.currentScreenHandler;
		if (stopRequested) {
			nextPhase(client, p);
			return;
		}
		if (!ready()) return;
		int moves = pace == 0 ? 27 : 2;
		while (moves-- > 0) {
			if (!tidyOneMove(client, h)) {
				askServer(p, Phase.TIDY);
				return;
			}
		}
		acted();
	}

	private static boolean tidyOneMove(MinecraftClient client, ScreenHandler h) {
		int size = request.contents().size();
		// Boxes in a container stay out of it: that's where you put them.
		for (int i = 0; i < size; i++) {
			ItemStack a = h.slots.get(i).getStack();
			if (a.isEmpty() || isBox(a) || a.getCount() >= a.getMaxCount()) continue;
			for (int j = i + 1; j < size; j++) {
				ItemStack b = h.slots.get(j).getStack();
				if (b.isEmpty() || !ItemStack.areItemsAndComponentsEqual(a, b)) continue;
				move(client, h, j, i);
				return true;
			}
		}
		List<Integer> places = new ArrayList<>();
		List<ItemStack> items = new ArrayList<>();
		for (int i = 0; i < size; i++) {
			ItemStack s = h.slots.get(i).getStack();
			if (isBox(s)) continue;
			places.add(i);
			if (!s.isEmpty()) items.add(s);
		}
		items.sort(Comparator.<ItemStack, String>comparing(s -> Registries.ITEM.getId(s.getItem()).toString())
				.thenComparing(s -> -s.getCount()).thenComparing(s -> String.valueOf(s.getComponentChanges().hashCode())));
		for (int n = 0; n < places.size(); n++) {
			int place = places.get(n);
			ItemStack here = h.slots.get(place).getStack();
			if (n >= items.size()) break;
			ItemStack wanted = items.get(n);
			if (ItemStack.areEqual(here, wanted)) continue;
			for (int m = n + 1; m < places.size(); m++) {
				int from = places.get(m);
				if (ItemStack.areEqual(h.slots.get(from).getStack(), wanted)) {
					move(client, h, from, place);
					return true;
				}
			}
		}
		return false;
	}

	/** Puts things in the slots you put them in, one move per action. */
	private static void arrangeBox(MinecraftClient client, ClientPlayerEntity p) {
		ScreenHandler h = p.currentScreenHandler;
		if (stopRequested) {
			nextPhase(client, p);
			return;
		}
		if (!ready()) return;
		List<Integer> scope = new ArrayList<>();
		for (int i = 0; i < request.contents().size(); i++) scope.add(i);
		if (arrangeOne(client, h, scope, request.pins())) {
			acted();
			return;
		}
		if (!arrangeSkip.isEmpty()) notes.add(tr("not_arranged"));
		askServer(p, Phase.ARRANGE);
	}

	/**
	 * Only once the server's copy is in does it go on, and only then can the box be broken. What it checks: the screen
	 * is still open on the server, the cursor is empty, and each slot holds what the moves should have left there.
	 */
	private static void verifyPhase(MinecraftClient client, ClientPlayerEntity p) {
		ScreenHandler h = p.currentScreenHandler;
		if (!barrier.screenConfirmed()) {
			// Answered, but the full copy of the screen never came: it isn't open on the server any more.
			closedUnderUs(client, p);
			return;
		}
		if (!h.getCursorStack().isEmpty()) {
			if (fixes++ < MAX_FIXES) {
				fixDesync(client, p, h);
				return;
			}
		}
		detail = "";
		boolean more = false;
		if (checking == Phase.BUNDLES) {
			List<BundlePick> picks = request.bundlePicks();
			for (int n = 0; n < picks.size(); n++) {
				int stillIn = countInBundle(h.slots.get(picks.get(n).slot()).getStack(), picks.get(n).item());
				bundleLeft[n] = Math.max(0, picks.get(n).amount() - (bundleBase[n] - stillIn));
				more |= bundleLeft[n] > 0 && stillIn > 0;
			}
			if (more && ++takeTries < MAX_TAKE_TRIES) {
				retrying();
				nextBundle = 0;
				stage(Stage.ACT);
				return;
			}
		} else if (checking == Phase.TAKE) {
			for (int i = 0; i < left.length; i++) {
				int want = request.want()[i];
				if (want <= 0) {
					left[i] = 0;
					continue;
				}
				ItemStack here = h.slots.get(i).getStack(), was = request.contents().get(i);
				left[i] = ItemStack.areItemsAndComponentsEqual(here, was) ? Math.max(0, here.getCount() - Math.max(0, shouldRemain[i])) : 0;
				more |= left[i] > 0;
			}
			if (more && ++takeTries < MAX_TAKE_TRIES) {
				retrying();
				nextWant = 0;
				stage(Stage.ACT);
				return;
			}
		} else if (checking == Phase.STORE) {
			boolean inventoryHasMore = false;
			for (int d = 0; d < storeLeft.length; d++) {
				ItemStack kind = request.deposits().get(d);
				int in = countIn(h, kind) - storeBase[d];
				storeLeft[d] = Math.max(0, kind.getCount() - in);
				inventoryHasMore |= storeLeft[d] > 0;
			}
			if (inventoryHasMore && ++takeTries < MAX_TAKE_TRIES) {
				retrying();
				nextStore = 0;
				stage(Stage.ACT);
				return;
			}
			for (int d = 0; d < storeLeft.length; d++) {
				ItemStack kind = request.deposits().get(d);
				int in = kind.getCount() - storeLeft[d];
				if (in > 0) storedTotals.merge(kind.getName().getString(), in, Integer::sum);
				if (storeLeft[d] > 0) notes.add(tr("not_stored", storeLeft[d], kind.getName()));
			}
		}
		nextPhase(client, p);
	}

	/** The server's copy didn't match: say so, and go again from the server's copy. */
	private static void retrying() {
		BoxHud.cue(BoxHud.Cue.DESYNC);
		tone = BoxHud.Tone.WAITING;
		detail = tr("detail.fixing");
		// A server that drops clicks may be getting them too fast: slower each time round.
		if (takeTries > 1) pace = Math.max(pace, takeTries);
		HoardEyeClient.LOGGER.info("Box picker: the server's copy fell short of the plan, going again ({})", takeTries + 1);
	}

	/** Something is on the cursor that shouldn't be: put it down first, then ask again. */
	private static void fixDesync(MinecraftClient client, ClientPlayerEntity p, ScreenHandler h) {
		retrying();
		stashCursor(client, h, p.getInventory());
		ask(p, true);
		stage(Stage.VERIFY);
	}

	/** Puts down whatever is on the cursor, in your inventory if it fits, otherwise in the box. Never leaves it there. */
	private static void stashCursor(MinecraftClient client, ScreenHandler h, PlayerInventory inv) {
		for (int guard = 0; guard < 6 && !h.getCursorStack().isEmpty(); guard++) {
			ItemStack held = h.getCursorStack();
			Slot room = roomFor(h, inv, held, 1, false);
			if (room == null) room = roomFor(h, inv, held, 1, true);
			if (room == null) break;
			click(client, h, room.id, 0, SlotActionType.PICKUP);
		}
	}

	// ---- Step 5: shut it and break it ----

	/**
	 * The last checks before the box leaves the ground: nothing on the cursor (a screen shut on a full cursor drops what
	 * doesn't fit), a free slot for the box to come back to, and the tool in hand. Anything changed is checked once more.
	 */
	private static void close(MinecraftClient client, ClientPlayerEntity p) {
		ScreenHandler h = p.currentScreenHandler;
		PlayerInventory inv = p.getInventory();
		boolean boxOpen = h instanceof ShulkerBoxScreenHandler && h.syncId == boxSyncId;
		switch (stage) {
			case PREPARE -> {
				if (!ready()) return;
				boolean changed = false;
				if (boxOpen) {
					if (!h.getCursorStack().isEmpty()) {
						stashCursor(client, h, inv);
						changed = true;
					}
					if (!hasEmptySlot(inv) && !grabbing) {
						if (!makeRoom(client, h, inv)) {
							stuckOpen(client);
							return;
						}
						changed = true;
					}
					int tool = bestTool(inv);
					if (tool >= 9) {
						int to = toolSlot(inv);
						click(client, h, slotOf(h, inv, tool), to, SlotActionType.SWAP);
						swaps.add(new int[]{tool, to});
						inv.setSelectedSlot(to);
						changed = true;
					} else if (tool >= 0) {
						inv.setSelectedSlot(tool);
					}
				}
				reopenForRoom = false;
				// Unchanged since the server's last copy: that copy is the check. Otherwise ask for a new one.
				if (changed || truthAt != clicksSent || grabbing) {
					ask(p, true);
					detail = tr("detail.checking");
					stage(Stage.VERIFY);
					return;
				}
				stageNow(Stage.ACT);
			}
			case VERIFY -> {
				if (!answered(client)) return;
				if (boxOpen && !barrier.screenConfirmed()) {
					// The server shut it meanwhile; what was on its cursor came back to the inventory. Check again from there.
					stage(Stage.PREPARE);
					return;
				}
				boolean cursorFull = !h.getCursorStack().isEmpty();
				if (cursorFull || !hasEmptySlot(inv)) {
					if (fixes++ < MAX_FIXES && (boxOpen || !cursorFull)) {
						stage(Stage.PREPARE);
						return;
					}
					if (cursorFull) abort(client, tr("cursor_stuck", where()));
					else if (grabbing || !boxOpen) abort(client, tr("full_no_break", where()));
					else stuckOpen(client);
					return;
				}
				stageNow(Stage.ACT);
			}
			case ACT -> {
				// Gate 5a: what the box holds and what you hold, both as the server has them.
				if (boxOpen) {
					List<ItemStack> now = new ArrayList<>();
					for (int i = 0; i < 27; i++) now.add(h.slots.get(i).getStack().copy());
					boxContents = now;
				}
				beforeBreak = BoxSim.copyOf(inv);
				lastTakeTries = takeTries + 1;
				// The server can't refuse a close, and it handles it before anything sent after it.
				if (h != p.playerScreenHandler || client.currentScreen != null) p.closeHandledScreen();
				detail = "";
				tone = BoxHud.Tone.WORKING;
				goNow(Step.BREAK);
			}
			default -> stage(Stage.PREPARE);
		}
	}

	/** The box is full and so is the inventory: breaking it would leave it lying there. It stays open and placed for you. */
	private static void stuckOpen(MinecraftClient client) {
		abort(client, tr("no_room_anywhere", spot.toShortString()));
	}

	/** One stack from the inventory into the box, so the box has a slot to come back to. Something that came from it, if possible. */
	private static boolean makeRoom(MinecraftClient client, ScreenHandler h, PlayerInventory inv) {
		boolean boxHasRoom = false;
		for (int i = 0; i < 27; i++) boxHasRoom |= h.slots.get(i).getStack().isEmpty();
		if (!boxHasRoom) return false;
		int tool = bestTool(inv);
		Slot pick = null;
		boolean pickCameOut = false;
		for (Slot s : h.slots) {
			if (s.inventory != inv || s.getIndex() >= PlayerInventory.MAIN_SIZE || s.getIndex() == tool) continue;
			ItemStack st = s.getStack();
			if (st.isEmpty() || isBox(st)) continue;
			boolean cameOut = request.contents().stream().anyMatch(c -> ItemStack.areItemsAndComponentsEqual(c, st));
			if (pick == null || cameOut && !pickCameOut) {
				pick = s;
				pickCameOut = cameOut;
			}
		}
		if (pick == null) return false;
		notes.add(tr("made_room", pick.getStack().getCount() + " " + pick.getStack().getName().getString()));
		quickMove(client, h, pick);
		return true;
	}

	/** Where a tool from the main inventory goes for the break: the box's own hotbar slot, empty now it's placed. */
	private static int toolSlot(PlayerInventory inv) {
		if (inv.getStack(hotbar).isEmpty()) return hotbar;
		for (int i = 0; i < 9; i++) if (inv.getStack(i).isEmpty()) return i;
		return hotbar;
	}

	private static void breakBox(MinecraftClient client, ClientPlayerEntity p, ClientWorld world) {
		ClientPlayerInteractionManager im = client.interactionManager;
		BlockState state = world.getBlockState(spot);
		switch (stage) {
			case PREPARE -> {
				if (!isOurBoxBlock(state)) {
					// Gone already, and not by a guess of ours still waiting: on to the drop.
					if (seq < 0 || ServerSync.acked(seq)) broken(p);
					return;
				}
				if (breakTries >= MAX_BREAK_TRIES || ticks > Math.max(BREAK_TIMEOUT, digTicks(p, world) * 4)) {
					abort(client, tr("not_broken", spot.toShortString()));
					return;
				}
				// No free slot to come back to (you picked something up, say): it stays standing.
				if (!hasEmptySlot(p.getInventory())) {
					if (grabbing || ++roomTries > 2) {
						abort(client, tr("full_no_break", spot.toShortString()));
						return;
					}
					// Open it again and put something in it to make room, then try again.
					reopenForRoom = true;
					openTries = 0;
					go(Step.OPEN);
					return;
				}
				if (!ready()) return;
				if (!inReach(p, spot)) {
					walkBack(client, p, world, spot);
					return;
				}
				BlockHitResult face = aimAt(p, world, spot, breakTries, null);
				breakFace = face.getSide();
				if (aim(p, face.getPos())) stage(Stage.AIM);
				else stageNow(Stage.ACT);
			}
			case AIM -> {
				if (aimSent()) stageNow(Stage.ACT);
			}
			case ACT -> {
				// Left over from the last box's break, and it would only run down while this one sat waiting.
				((InteractionManagerAccessor) im).hoardeye$setBreakCooldown(0);
				breaking = true;
				mark = ServerSync.mark();
				im.attackBlock(spot, breakFace);
				p.swingHand(Hand.MAIN_HAND);
				seq = ServerSync.sequence(world);
				breakTries++;
				if (breakTries > 1) {
					BoxHud.cue(BoxHud.Cue.RETRY);
					tone = BoxHud.Tone.WAITING;
					detail = tr("detail.try", breakTries, MAX_BREAK_TRIES);
				}
				if (!im.isBreakingBlock()) {
					// It broke at once.
					breaking = false;
					stage(Stage.CONFIRM);
					return;
				}
				// The first tick's progress goes in the same tick, as the game does when you start to dig.
				im.updateBlockBreakingProgress(spot, breakFace);
				if (!im.isBreakingBlock()) {
					seq = ServerSync.sequence(world);
					breaking = false;
					stage(Stage.CONFIRM);
					return;
				}
				stage(Stage.VERIFY);
			}
			case VERIFY -> {
				// Digging. Pushed out of reach, or the inventory filled up (it couldn't come back): stop, and see to that first.
				if (!inReach(p, spot) || !hasEmptySlot(p.getInventory())) {
					cancelBreak(client);
					stage(Stage.PREPARE);
					again = true;
					return;
				}
				if (stageTicks > digTicks(p, world) * 2 + 40) {
					cancelBreak(client);
					stage(Stage.PREPARE);
					return;
				}
				im.updateBlockBreakingProgress(spot, breakFace);
				p.swingHand(Hand.MAIN_HAND);
				if (!im.isBreakingBlock()) {
					// Finished on our side (the stop has gone with this sequence), or given up: the server says which.
					seq = ServerSync.sequence(world);
					breaking = false;
					detail = tr("detail.confirming");
					stage(Stage.CONFIRM);
				}
			}
			case CONFIRM -> {
				if (!ServerSync.acked(seq)) {
					waitingFor(client, "waiting");
					return;
				}
				if (!isOurBoxBlock(world.getBlockState(spot))) {
					// Gate 5b: the server says the block is gone.
					broken(p);
					return;
				}
				// It put the block back. Either refused, or it's finishing the break itself a moment later: give that time.
				if (stageTicks < ServerSync.rttTicks() + 6) return;
				stage(Stage.PREPARE);
			}
			default -> stage(Stage.PREPARE);
		}
	}

	/** How long the digging takes as things are: in water, off the ground or with Mining Fatigue it's many times longer. */
	private static int digTicks(ClientPlayerEntity p, ClientWorld world) {
		float perTick = world.getBlockState(spot).calcBlockBreakingDelta(p, world, spot);
		return Math.max(breakTicks(p.getInventory()), perTick <= 0 ? 0 : (int) Math.min(6000, Math.ceil(1 / perTick)));
	}

	private static void broken(ClientPlayerEntity p) {
		breaking = false;
		boxBroken = true;
		brokenTick = totalTicks;
		if (beforeBreak == null) beforeBreak = BoxSim.copyOf(p.getInventory());
		mark = ServerSync.mark();
		detail = "";
		goNow(Step.COLLECT);
	}

	private static void cancelBreak(MinecraftClient client) {
		if (breaking && client.interactionManager != null) {
			breaking = false;
			client.interactionManager.cancelBlockBreaking();
		}
		breaking = false;
	}

	private static boolean hasEmptySlot(PlayerInventory inv) {
		for (int i = 0; i < PlayerInventory.MAIN_SIZE; i++) if (inv.getStack(i).isEmpty()) return true;
		return false;
	}

	// ---- Step 6: until it's back in the inventory ----

	private static void collect(MinecraftClient client, ClientPlayerEntity p, ClientWorld world) {
		PlayerInventory inv = p.getInventory();
		if (!collectSynced && p.currentScreenHandler == p.playerScreenHandler) {
			collectSynced = true;
			// Clicks the server never saw (it shut the box before they came) were still guessed on this side: get its copy of
			// the inventory, so "is there room for the box" is answered from what's really there.
			if (truthAt != clicksSent) ask(p, true);
		}
		int came = findReturnedBox(inv);
		if (came >= 0) {
			// From here on it's known by what it really holds, should that differ from what was last seen in its screen.
			DefaultedList<ItemStack> holds = DefaultedList.ofSize(27, ItemStack.EMPTY);
			ContainerComponent inside = inv.getStack(came).get(DataComponentTypes.CONTAINER);
			if (inside != null) inside.copyTo(holds);
			boxContents = holds;
			// Gate 6: the server put it in a slot. The client never guesses a pickup, so this came from the server.
			boxSecured = true;
			boxInHandTick = totalTicks;
			tone = BoxHud.Tone.READY;
			detail = tr("detail.secured");
			BoxHud.cue(BoxHud.Cue.SECURED);
			mark = ServerSync.mark();
			goNow(!grabbing && request.container() != null ? Step.REOPEN : Step.PUT_BACK);
			return;
		}
		// Somebody else picked it up: say who, at once.
		ServerSync.Pickup taken = ServerSync.pickupSince(mark, BoxGrab::isReturningBox);
		if (taken != null && taken.collectorId() != p.getId()) {
			Entity who = world.getEntityById(taken.collectorId());
			abort(client, tr("taken_by", who == null ? "Someone" : who.getName().getString(), spot.toShortString()));
			return;
		}
		// The block came back: it didn't really break.
		if (isOurBoxBlock(world.getBlockState(spot)) && ServerSync.acked(seq)) {
			boxBroken = false;
			go(Step.BREAK);
			return;
		}
		ItemEntity drop = findDrop(world, p);
		if (ticks > COLLECT_TIMEOUT) {
			abort(client, tr(drop == null ? "box_gone" : "left_drop", spot.toShortString()));
			return;
		}
		if (drop == null) {
			// It may be in reach and picked up any moment; out of sight for long, it's gone.
			++dropUnseen;
			// It may be yours already, and only the news of it went missing: ask.
			if (dropUnseen == DROP_UNSEEN / 3 && p.currentScreenHandler == p.playerScreenHandler) ask(p, true);
			if (dropUnseen > DROP_UNSEEN) abort(client, tr("box_gone", spot.toShortString()));
			return;
		}
		dropUnseen = 0;
		if (!hasEmptySlot(inv)) {
			// It can't come back to a full inventory. Loud, and keep waiting: you can free a slot yourself.
			tone = BoxHud.Tone.DANGER;
			detail = tr("detail.full", BlockPos.ofFloored(drop.getEntityPos()).toShortString());
			if (totalTicks - lastAlarm > 40) {
				lastAlarm = totalTicks;
				BoxHud.cue(BoxHud.Cue.WARN);
			}
		}
		// In reach, so it comes by itself; if it still hasn't after a while, closer.
		if (p.getBoundingBox().expand(0.9, 0.4, 0.9).intersects(drop.getBoundingBox()) && (!hasEmptySlot(inv) || ++besideDrop < 40)) return;
		if (p.getEntityPos().distanceTo(drop.getEntityPos()) > WALK_LIMIT + 2) {
			abort(client, tr("left_drop", spot.toShortString()));
			return;
		}
		Vec3d lying = drop.getEntityPos();
		if (!walkTo(p, world, lying, n -> BoxWalk.picksUp(n, lying))) {
			if (stageTicks % 40 == 0) HoardEyeClient.LOGGER.info("Box picker: can't walk safely to the drop at {}", drop.getBlockPos().toShortString());
		} else if (hasEmptySlot(inv)) {
			detail = tr("detail.to_drop");
		}
	}

	/** The dropped box: ours by its contents if any match, otherwise the nearest of its kind. */
	private static ItemEntity findDrop(ClientWorld world, ClientPlayerEntity p) {
		List<ItemEntity> found = world.getEntitiesByClass(ItemEntity.class, new Box(spot).expand(8), e -> e.getStack().isOf(boxItem));
		ItemEntity best = null;
		for (ItemEntity e : found) {
			boolean exact = isReturningBox(e.getStack());
			if (best == null || exact && !isReturningBox(best.getStack()) || exact == isReturningBox(best.getStack()) && e.squaredDistanceTo(p) < best.squaredDistanceTo(p)) best = e;
		}
		return best;
	}

	/** This is the box: same kind, same name, and exactly the contents it was shut with. */
	private static boolean isReturningBox(ItemStack stack) {
		if (!stack.isOf(boxItem) || !Objects.equals(stack.get(DataComponentTypes.CUSTOM_NAME), boxName) && !grabbing) return false;
		DefaultedList<ItemStack> inside = DefaultedList.ofSize(27, ItemStack.EMPTY);
		ContainerComponent c = stack.get(DataComponentTypes.CONTAINER);
		if (c != null) c.copyTo(inside);
		return sameStacks(inside, boxContents);
	}

	/**
	 * The inventory slot the box came back to, or -1. First a box with exactly its contents; failing that, one of its
	 * kind and name in a slot that didn't hold it before the break: a box only arrives there when the server sends it.
	 */
	private static int findReturnedBox(PlayerInventory inv) {
		int weak = -1;
		for (int i = 0; i < PlayerInventory.MAIN_SIZE; i++) {
			ItemStack s = inv.getStack(i);
			if (!s.isOf(boxItem)) continue;
			boolean wasThere = beforeBreak != null && ItemStack.areEqual(beforeBreak[i], s);
			if (isReturningBox(s) && !wasThere) return i;
			if (!wasThere && (grabbing || Objects.equals(s.get(DataComponentTypes.CUSTOM_NAME), boxName))) weak = i;
		}
		// Only when the drop isn't to be seen any more, so it can't be a different box of the same kind picked up meanwhile.
		return weak >= 0 && totalTicks - brokenTick > 10 && findDrop(MinecraftClient.getInstance().world, MinecraftClient.getInstance().player) == null ? weak : -1;
	}

	// ---- Walking, only ever a few steps, and never off an edge or into something that hurts ----

	/** One tick's walking on the way to {@code target}: round whatever is in between if need be, straight there if that's not known. */
	private static boolean walkTo(ClientPlayerEntity p, ClientWorld world, Vec3d target, Predicate<BoxWalk.Node> goal) {
		Vec3d next = BoxWalk.next(p, world, goal);
		return next != null && walkToward(p, world, next) || walkToward(p, world, target);
	}

	private static boolean walkToward(ClientPlayerEntity p, ClientWorld world, Vec3d target) {
		Vec3d d = target.subtract(p.getEntityPos());
		if (Math.hypot(d.x, d.z) < 0.25) return false;
		float yaw = (float) (MathHelper.atan2(d.z, d.x) * 180 / Math.PI) - 90;
		p.setYaw(p.getYaw() + MathHelper.wrapDegrees(yaw - p.getYaw()));
		aimTick = totalTicks;
		if (!safeAhead(p, world, d)) return false;
		drive = new PlayerInput(true, false, false, false, p.horizontalCollision && p.isOnGround(), false, false);
		return true;
	}

	/** Pushed out of reach of the box: walk back to it, a little way only. */
	private static void walkBack(MinecraftClient client, ClientPlayerEntity p, ClientWorld world, BlockPos to) {
		Vec3d center = Vec3d.ofCenter(to);
		double eyes = p.getEyeY() - p.getY(), reach = reach(p);
		boolean far = p.getEyePos().distanceTo(center) > WALK_LIMIT + reach;
		if (!far && walkTo(p, world, Vec3d.ofBottomCenter(to), n -> n.pos().add(0, eyes, 0).distanceTo(center) < reach - 0.5)) {
			stray = 0;
		} else if (far || ++stray > STRAY_WAIT) {
			// In mid-air, or something in the way for a moment, is given time to pass.
			abort(client, tr("left_box", to.toShortString()));
			return;
		}
		detail = tr("detail.walking");
		tone = BoxHud.Tone.WAITING;
	}

	private static boolean safeAhead(ClientPlayerEntity p, ClientWorld world, Vec3d dir) {
		Vec3d flat = new Vec3d(dir.x, 0, dir.z).normalize();
		BlockPos ahead = BlockPos.ofFloored(p.getEntityPos().add(flat.multiply(0.8)));
		if (hurts(world.getBlockState(ahead)) || hurts(world.getBlockState(ahead.up()))) return false;
		if (!world.getBlockState(ahead).getCollisionShape(world, ahead).isEmpty()) return true;
		// Something to land on within a short drop.
		for (int down = 1; down <= 3; down++) {
			BlockPos below = ahead.down(down);
			BlockState s = world.getBlockState(below);
			if (hurts(s)) return false;
			if (!s.getCollisionShape(world, below).isEmpty()) return true;
		}
		return false;
	}

	static boolean hurts(BlockState s) {
		return s.getFluidState().isIn(FluidTags.LAVA) || s.isIn(BlockTags.FIRE) || s.isOf(Blocks.CACTUS) || s.isOf(Blocks.MAGMA_BLOCK)
				|| s.isOf(Blocks.SWEET_BERRY_BUSH) || s.isOf(Blocks.POWDER_SNOW) || s.isOf(Blocks.WITHER_ROSE) || s.isOf(Blocks.POINTED_DRIPSTONE);
	}

	private static boolean inReach(ClientPlayerEntity p, BlockPos pos) {
		return p.canInteractWithBlockAt(pos, -0.1);
	}

	// ---- Step 7: back into the container it came from ----

	private static void reopen(MinecraftClient client, ClientPlayerEntity p, ClientWorld world) {
		BlockPos container = request.container();
		if (container == null) {
			go(Step.PUT_BACK);
			return;
		}
		ScreenHandler h = p.currentScreenHandler;
		switch (stage) {
			case PREPARE -> {
				if (ticks > REOPEN_TIMEOUT || reopenTries >= MAX_REOPEN_TRIES) {
					notes.add(tr("not_reopened"));
					request = withoutContainer(request);
					go(Step.PUT_BACK);
					return;
				}
				// Already open again (the answer to an earlier click that came late): as good as a new one.
				if (h != p.playerScreenHandler && !(h instanceof ShulkerBoxScreenHandler) && h.syncId != containerSyncId && h.getRevision() != 0) {
					if (matchesContainer(h, p)) {
						containerSyncId = h.syncId;
						go(Step.PUT_BACK);
						return;
					}
				}
				double distance = p.getEyePos().distanceTo(Vec3d.ofCenter(container));
				Vec3d back = standAt.subtract(p.getEntityPos());
				boolean canStepBack = Math.hypot(back.x, back.z) > 0.4;
				if (distance > reach(p) + 1 && !canStepBack) {
					notes.add(tr("not_reopened"));
					request = withoutContainer(request);
					go(Step.PUT_BACK);
					return;
				}
				// Getting the box may have taken you out of reach of a chest you were already at the edge of.
				if (distance > reach(p) && canStepBack) {
					if (!walkTo(p, world, standAt, n -> Math.hypot(n.x() - standAt.x, n.z() - standAt.z) < 0.8 && Math.abs(n.y() - standAt.y) < 1)) {
						if (++stray > STRAY_WAIT) {
							notes.add(tr("not_reopened"));
							request = withoutContainer(request);
							go(Step.PUT_BACK);
							return;
						}
					} else {
						stray = 0;
					}
					detail = tr("detail.walking");
					return;
				}
				if (!ready() || p.isSneaking()) return;
				// You opened it with this in your hand, not with the box you've just picked up: a fussy server refuses that.
				p.getInventory().setSelectedSlot(handForClicking(p.getInventory()));
				target = aimAt(p, world, container, reopenTries, openedFrom);
				// A click is two ticks, as it is by hand: turn, so the server has seen where you're looking, then press.
				if (aim(p, target.getPos())) stage(Stage.AIM);
				else stageNow(Stage.ACT);
			}
			case AIM -> {
				if (aimSent()) stageNow(Stage.ACT);
			}
			case ACT -> {
				mark = ServerSync.mark();
				int sent = ServerSync.sequence(world);
				clickContainer(client, p, container);
				seq = ServerSync.sequence(world);
				acted();
				if (seq == sent) {
					// Nothing went out: the key did nothing this tick (still breaking, say). Again.
					stage(Stage.PREPARE);
					return;
				}
				if (reopenTries > 1) {
					tone = BoxHud.Tone.WAITING;
					detail = tr("detail.try", reopenTries, MAX_REOPEN_TRIES);
					BoxHud.cue(BoxHud.Cue.RETRY);
				}
				stage(Stage.CONFIRM);
			}
			case CONFIRM -> {
				int opened = ServerSync.openedSince(mark);
				if (opened >= 0 && h.syncId == opened && !(h instanceof ShulkerBoxScreenHandler)) {
					// Its contents come with it: until they're in it isn't the container yet, just a screen.
					if (!ServerSync.fullSyncSince(opened, mark) && h.getRevision() == 0) return;
					if (!matchesContainer(h, p)) {
						// Something else answered the click: a server's menu. The box doesn't go in there.
						if (reopenTries < 4) {
							p.closeHandledScreen();
							nextAction = totalTicks + 5;
							stage(Stage.PREPARE);
							return;
						}
						notes.add(tr("wrong_screen"));
						request = withoutContainer(request);
						go(Step.PUT_BACK);
						return;
					}
					containerSyncId = opened;
					tone = BoxHud.Tone.WORKING;
					detail = "";
					goNow(Step.PUT_BACK);
					return;
				}
				if (ServerSync.acked(seq)) {
					// Dealt with, and nothing opened. Somewhere else on it, after a moment.
					if (stageTicks < 2) return;
					nextAction = totalTicks + Math.min(8, 1 + reopenTries);
					stage(Stage.PREPARE);
					return;
				}
				if (stageTicks > ServerSync.patienceTicks()) {
					stage(Stage.PREPARE);
					return;
				}
				waitingFor(client, "waiting");
			}
			default -> stage(Stage.PREPARE);
		}
	}

	/** The screen that opened is the container the box came from: as many slots, and a screen at all. */
	private static boolean matchesContainer(ScreenHandler h, ClientPlayerEntity p) {
		if (h == p.playerScreenHandler || h instanceof ShulkerBoxScreenHandler) return false;
		return request.containerSlots() < 0 || containerSlotCount(h, p.getInventory()) == request.containerSlots();
	}

	private static Request withoutContainer(Request r) {
		return new Request(r.sourceSlot(), r.sourceIsInventory(), r.inventoryIndex(), r.box(), r.contents(), r.want(), null,
				r.containerSlots(), false, r.deposits(), r.tidy(), r.loose(), r.bundlePicks(), r.pins());
	}

	private static void clickContainer(MinecraftClient client, ClientPlayerEntity p, BlockPos container) {
		BlockHitResult aim = target;
		reopenTries++;
		lastReopenAim = aim;
		lastReopenDistance = p.getEyePos().distanceTo(aim.getPos());
		client.gameRenderer.updateCrosshairTarget(1f);
		boolean inSight = client.crosshairTarget instanceof BlockHitResult seen && seen.getType() == HitResult.Type.BLOCK && seen.getBlockPos().equals(container);
		lastReopenByKey = inSight;
		HoardEyeClient.LOGGER.info("Box picker: reopening {}, try {}, {}m away, holding {}, {}, looking {} {}, step tick {}", container.toShortString(), reopenTries,
				String.format(Locale.ROOT, "%.1f", lastReopenDistance), p.getMainHandStack().getItem(), inSight ? "crosshair on it" : "not in sight, clicking anyway",
				String.format(Locale.ROOT, "%.1f", p.getYaw()), String.format(Locale.ROOT, "%.1f", p.getPitch()), ticks);
		if (inSight) {
			// The key does nothing at all while the game thinks a block is still being broken.
			if (client.interactionManager.isBreakingBlock()) {
				breaking = false;
				client.interactionManager.cancelBlockBreaking();
			}
			((MinecraftClientInvoker) client).hoardeye$doItemUse();
		} else {
			// A server hiding it, say: it did open for you, so try the place you clicked.
			swing(p, client.interactionManager.interactBlock(p, Hand.MAIN_HAND, aim));
		}
	}

	/** An empty hand if there is one, as nothing can get in the way of opening; failing that anything that isn't a block. */
	private static int handForClicking(PlayerInventory inv) {
		for (int i = 0; i < 9; i++) if (inv.getStack(i).isEmpty()) return i;
		if (!(inv.getStack(savedSelected).getItem() instanceof BlockItem)) return savedSelected;
		for (int i = 0; i < 9; i++) if (!(inv.getStack(i).getItem() instanceof BlockItem)) return i;
		return savedSelected;
	}

	/**
	 * Somewhere on the block a person could really click from here: first where you clicked it yourself, then whichever
	 * parts of it are in view. An ender chest is lower and narrower than a full block, and might be above your head.
	 */
	private static BlockHitResult aimAt(ClientPlayerEntity p, ClientWorld world, BlockPos pos, int attempt, BlockHitResult yours) {
		Vec3d eye = p.getEyePos();
		BlockHitResult own = yours != null && yours.getBlockPos().equals(pos) ? yours : null;
		List<BlockHitResult> found = new ArrayList<>();
		var shape = world.getBlockState(pos).getOutlineShape(world, pos);
		double reach = reach(p);
		if (!shape.isEmpty()) {
			Box box = shape.getBoundingBox().offset(pos);
			Vec3d c = box.getCenter();
			// Well inside the edges, so a rounded angle can't land on a different face than the one meant.
			double dx = box.getLengthX() * 0.2, dy = box.getLengthY() * 0.2, dz = box.getLengthZ() * 0.2;
			Vec3d[] points = {c.add(0, dy, 0), c, c.add(0, -dy, 0), c.add(dx, 0, 0), c.add(-dx, 0, 0), c.add(0, 0, dz), c.add(0, 0, -dz)};
			for (Vec3d point : points) {
				// A little past it, so the ray reaches the block's surface.
				Vec3d end = eye.add(point.subtract(eye).multiply(1.2));
				BlockHitResult ray = world.raycast(new RaycastContext(eye, end, RaycastContext.ShapeType.OUTLINE, RaycastContext.FluidHandling.NONE, p));
				if (ray.getType() == HitResult.Type.BLOCK && ray.getBlockPos().equals(pos) && eye.distanceTo(ray.getPos()) <= reach) found.add(ray);
			}
		}
		if (own != null && eye.distanceTo(own.getPos()) <= reach) found.add(0, own);
		if (!found.isEmpty()) return found.get(attempt % found.size());
		// Nothing in view that we know of. It did open for you, so try anyway.
		if (own != null) return own;
		double top = shape.isEmpty() ? 0.95 : shape.getMax(Direction.Axis.Y);
		return new BlockHitResult(new Vec3d(pos.getX() + 0.5, pos.getY() + top, pos.getZ() + 0.5), Direction.UP, pos, false);
	}

	private static void putBack(MinecraftClient client, ClientPlayerEntity p) {
		PlayerInventory inv = p.getInventory();
		ScreenHandler h = p.currentScreenHandler;
		switch (stage) {
			case PREPARE -> {
				if (toStart != null) {
					// This was only to open the container of the next part again: begin that now.
					Request next = toStart;
					toStart = null;
					standDown(client, p);
					if (!stopRequested) queue.addFirst(next);
					startNext(client);
					return;
				}
				if (resumeLoose) {
					resumeLoose = false;
					if (request.container() != null && h.syncId == containerSyncId && matchesContainer(h, p)) {
						looseHandler = h;
						resume(client, p);
						return;
					}
					notes.add(tr("closed_early"));
					endRun(client, p, true);
					return;
				}
				if (!ready()) return;
				// Undo the shuffling first, newest first, so the hotbar is as it was.
				for (int i = swaps.size() - 1; i >= 0; i--) {
					int[] swap = swaps.get(i);
					int id = slotOf(h, inv, swap[0]);
					if (id >= 0) click(client, h, id, swap[1], SlotActionType.SWAP);
				}
				swaps.clear();
				putTarget = -1;
				int box = boxSecured ? findReturnedBox(inv) : findUnplacedBox(inv);
				// It never left its slot: the one just like it on you is another one, and yours.
				if (!boxPlaced && !request.sourceIsInventory() && request.sourceSlot() >= 0 && request.sourceSlot() < h.slots.size() && h.syncId == containerSyncId
						&& ItemStack.areEqual(h.slots.get(request.sourceSlot()).getStack(), request.box())) box = -1;
				if (box >= 0) {
					if (request.sourceIsInventory()) {
						int from = slotOf(h, inv, box), to = slotOf(h, inv, request.inventoryIndex());
						if (from >= 0 && to >= 0) {
							move(client, h, from, to);
							putTarget = to;
						}
					} else if (request.container() != null && h.syncId == containerSyncId && matchesContainer(h, p)) {
						Slot own = h.slots.get(request.sourceSlot());
						int to = own.getStack().isEmpty() ? own.id : firstEmptyContainerSlot(h, inv);
						if (to < 0) {
							notes.add(tr("chest_full"));
						} else {
							if (to != own.id) notes.add(tr("other_slot", to + 1));
							move(client, h, slotOf(h, inv, box), to);
							putTarget = to;
						}
					} else if (!grabbing) {
						notes.add(tr("box_kept"));
					}
				}
				inv.setSelectedSlot(savedSelected);
				if (boxBackTick < 0) boxBackTick = totalTicks;
				ask(p, true);
				detail = tr("detail.checking");
				stage(Stage.VERIFY);
			}
			case VERIFY -> {
				if (!answered(client)) return;
				if (!h.getCursorStack().isEmpty() && fixes++ < MAX_FIXES) {
					fixDesync(client, p, h);
					return;
				}
				ItemStack there = putTarget >= 0 && putTarget < h.slots.size() ? h.slots.get(putTarget).getStack() : ItemStack.EMPTY;
				boolean inPlace = putTarget >= 0 && there.isOf(boxItem) && (isReturningBox(there) || !boxSecured && ItemStack.areEqual(there, request.box()));
				boolean stillOnMe = (boxSecured ? findReturnedBox(inv) : findUnplacedBox(inv)) >= 0;
				if (putTarget >= 0 && !inPlace && stillOnMe && putBackTries++ < 4) {
					// The server didn't take it: the screen had shut, or opened again. From what's really there now.
					if (!barrier.screenConfirmed() && request.container() != null) go(Step.REOPEN);
					else stage(Stage.PREPARE);
					return;
				}
				if (putTarget >= 0 && !inPlace) notes.add(tr("not_confirmed"));
				returned = inPlace;
				if (request.fromInventoryScreen() && client.currentScreen == null) client.setScreen(new InventoryScreen(p));
				// Only "not ok" if a box that was out can't be accounted for; a note says what else happened.
				boolean accounted = !boxPlaced || boxSecured;
				if (inPlace && boxPlaced) boxesBack++;
				endRun(client, p, accounted && (inPlace || !boxPlaced || grabbing || stillOnMe));
			}
			default -> stage(Stage.PREPARE);
		}
	}

	/** The box itself, never placed, wherever it is in the inventory now. */
	private static int findUnplacedBox(PlayerInventory inv) {
		for (int i = 0; i < PlayerInventory.MAIN_SIZE; i++) if (ItemStack.areEqual(inv.getStack(i), request.box()) && !request.box().isEmpty()) return i;
		return -1;
	}

	private static int firstEmptyContainerSlot(ScreenHandler h, PlayerInventory inv) {
		for (Slot s : h.slots) if (s.inventory != inv && s.getStack().isEmpty() && s.canInsert(request.box())) return s.id;
		return -1;
	}

	/** The same for your inventory, last of all, wherever you've ended up. */
	private static void arrangeInventory(MinecraftClient client, ClientPlayerEntity p) {
		ScreenHandler h = p.currentScreenHandler;
		PlayerInventory inv = p.getInventory();
		if (h != p.playerScreenHandler && finalPins.entrySet().stream().anyMatch(pin -> pin.getKey() >= PlayerInventory.MAIN_SIZE && !ItemStack.areEqual(inv.getStack(pin.getKey()), pin.getValue()))) {
			// Armour can only be put on in your own inventory, so the container shuts now: it's finished with.
			if (!ready()) return;
			p.closeHandledScreen();
			acted();
			return;
		}
		Map<Integer, ItemStack> pins = new LinkedHashMap<>();
		finalPins.forEach((index, stack) -> {
			int id = slotOf(h, inv, index);
			if (id >= 0) pins.put(id, stack);
		});
		if (stage == Stage.VERIFY) {
			if (!answered(client)) return;
			if (!h.getCursorStack().isEmpty() && fixes++ < MAX_FIXES) {
				fixDesync(client, p, h);
				return;
			}
			// The server's copy: anything not where it was put goes round again from what's really there.
			boolean off = false;
			for (Map.Entry<Integer, ItemStack> pin : pins.entrySet()) {
				off |= !arrangeSkip.contains(pin.getKey()) && !ItemStack.areEqual(h.getSlot(pin.getKey()).getStack(), pin.getValue());
			}
			if (off && ++putBackTries <= 2) {
				retrying();
				stage(Stage.PREPARE);
				return;
			}
			if (!arrangeSkip.isEmpty() || off) notes.add(tr("not_arranged"));
			finalPins = new LinkedHashMap<>();
			standDown(client, p);
			finish(client);
			return;
		}
		if (!ready()) return;
		List<Integer> scope = new ArrayList<>();
		for (int i = 0; i < PlayerInventory.MAIN_SIZE; i++) scope.add(slotOf(h, inv, i));
		// What you're wearing only comes into it where you've chosen something for that slot.
		for (int index : finalPins.keySet()) if (index >= PlayerInventory.MAIN_SIZE) scope.add(slotOf(h, inv, index));
		scope.removeIf(id -> id < 0);
		if (arrangeOne(client, h, scope, pins)) {
			acted();
			return;
		}
		ask(p, true);
		stage(Stage.VERIFY);
	}

	/**
	 * One move towards every pinned slot holding exactly what it should, using only the slots in scope. False when
	 * there's nothing left that can be done. Whatever is in the way goes to where the wanted thing came from, so it
	 * never needs a free slot, and an item that isn't there just gets left out.
	 */
	private static boolean arrangeOne(MinecraftClient client, ScreenHandler h, List<Integer> scope, Map<Integer, ItemStack> pins) {
		if (++arrangePasses > 400) return false;
		for (Map.Entry<Integer, ItemStack> pin : pins.entrySet()) {
			int id = pin.getKey();
			ItemStack want = pin.getValue(), here = h.getSlot(id).getStack();
			if (arrangeSkip.contains(id) || ItemStack.areEqual(here, want)) continue;
			if (want.isEmpty()) {
				int to = arrangeRoom(h, scope, pins, here, id);
				if (to < 0) {
					arrangeSkip.add(id);
					continue;
				}
				move(client, h, id, to);
				return true;
			}
			boolean sameKind = ItemStack.areItemsAndComponentsEqual(here, want);
			if (sameKind && here.getCount() > want.getCount()) {
				int to = arrangeRoom(h, scope, pins, here, id);
				if (to < 0) {
					arrangeSkip.add(id);
					continue;
				}
				click(client, h, id, 0, SlotActionType.PICKUP);
				for (int n = 0; n < want.getCount(); n++) click(client, h, id, 1, SlotActionType.PICKUP);
				click(client, h, to, 0, SlotActionType.PICKUP);
				if (!h.getCursorStack().isEmpty()) click(client, h, id, 0, SlotActionType.PICKUP);
				return true;
			}
			int from = -1;
			for (int s : scope) {
				if (s == id) continue;
				ItemStack there = h.getSlot(s).getStack();
				if (!ItemStack.areItemsAndComponentsEqual(there, want)) continue;
				ItemStack itsPin = pins.get(s);
				if (itsPin != null && ItemStack.areItemsAndComponentsEqual(itsPin, there) && there.getCount() <= itsPin.getCount()) continue;
				from = s;
				break;
			}
			if (from < 0) {
				arrangeSkip.add(id);
				continue;
			}
			if (!here.isEmpty() && !sameKind && (worn(h.getSlot(from)) && !h.getSlot(from).canInsert(here)
					|| worn(h.getSlot(id)) && h.getSlot(from).getStack().getCount() > h.getSlot(id).getMaxItemCount(want))) {
				// The two can't simply trade places (boots don't go where a helmet was): clear the slot first.
				int to = arrangeRoom(h, scope, pins, here, id);
				if (to < 0) {
					arrangeSkip.add(id);
					continue;
				}
				move(client, h, id, to);
				return true;
			}
			if (!here.isEmpty() && !sameKind) {
				click(client, h, from, 0, SlotActionType.PICKUP);
				click(client, h, id, 0, SlotActionType.PICKUP);
				click(client, h, from, 0, SlotActionType.PICKUP);
				return true;
			}
			int need = want.getCount() - (sameKind ? here.getCount() : 0);
			click(client, h, from, 0, SlotActionType.PICKUP);
			for (int n = 0; n < need && !h.getCursorStack().isEmpty(); n++) click(client, h, id, 1, SlotActionType.PICKUP);
			if (!h.getCursorStack().isEmpty()) click(client, h, from, 0, SlotActionType.PICKUP);
			return true;
		}
		return false;
	}

	/** An armour slot or the offhand. */
	private static boolean worn(Slot slot) {
		return slot.inventory instanceof PlayerInventory && slot.getIndex() >= PlayerInventory.MAIN_SIZE;
	}

	/** Somewhere for what's left over: an empty slot that isn't meant to hold something else. */
	private static int arrangeRoom(ScreenHandler h, List<Integer> scope, Map<Integer, ItemStack> pins, ItemStack item, int not) {
		for (int s : scope) {
			if (s == not || !h.getSlot(s).getStack().isEmpty() || worn(h.getSlot(s))) continue;
			ItemStack itsPin = pins.get(s);
			if (itsPin == null || itsPin.isEmpty() || ItemStack.areItemsAndComponentsEqual(itsPin, item)) return s;
		}
		return -1;
	}

	// ---- Ending ----

	/** One part of the plan is over: count what came, hand the view back, and go on to the next part. */
	private static void endRun(MinecraftClient client, ClientPlayerEntity p, boolean ok) {
		Request rest = ok ? rest(p.currentScreenHandler) : null;
		int said = notes.size();
		tally(p.getInventory());
		if (rest != null) {
			// Not all of it worked, but the box is home and nothing is lost: the rest again, and no word about it unless that fails.
			while (notes.size() > said) notes.remove(notes.size() - 1);
			notes.removeAll(hiccupNotes);
			restarts++;
			lastRestarts++;
			// The same box comes out again: it counts once.
			if (returned && boxPlaced) boxesBack--;
			HoardEyeClient.LOGGER.info("Box picker: that didn't all work, going again from the chest ({})", restarts);
			anyTidy |= request.tidy();
			noteTime();
			standDown(client, p);
			runNumber--;
			queue.addFirst(rest);
			startNext(client);
			return;
		}
		restarts = 0;
		avoid.clear();
		lastTicks = totalTicks;
		lastBoxOutTicks = boxOutTick < 0 ? 0 : (boxBackTick >= 0 ? boxBackTick : totalTicks) - boxOutTick;
		lastGroundTicks = boxOutTick < 0 || boxInHandTick < 0 ? 0 : boxInHandTick - boxOutTick;
		anyTidy |= request.tidy();
		queueFailed |= !ok;
		boxSkipped |= !boxPlaced && !request.box().isEmpty();
		if (queueFailed) queue.clear();
		noteTime();
		standDown(client, p);
		startNext(client);
	}

	/** The view and the hotbar back as they were before this part. The controls stay taken until the whole plan is done. */
	private static void standDown(MinecraftClient client, ClientPlayerEntity p) {
		cancelBreak(client);
		drive = null;
		if (p != null) {
			p.setYaw(savedYaw);
			p.setPitch(savedPitch);
			p.getInventory().setSelectedSlot(savedSelected);
		}
		step = Step.IDLE;
	}

	/** Gives back the keys and the mouse. Presses made meanwhile are thrown away, so a Q pressed during it does nothing later. */
	private static void releaseControls(MinecraftClient client) {
		controlling = false;
		drive = null;
		KeyBinding.unpressAll();
		if (client.currentScreen == null) KeyBinding.updatePressedStates();
	}

	/** Stops right now and says why: where the box is, if it's out. */
	private static void abort(MinecraftClient client, String why) {
		ClientPlayerEntity p = client.player;
		notes.remove(tr("stopped"));
		HoardEyeClient.LOGGER.warn("Box picker: stopped in {} {}: {}", step, stage, why);
		if (p != null && request != null) tally(p.getInventory());
		lastTicks = totalTicks;
		lastBoxOutTicks = boxOutTick < 0 ? 0 : totalTicks - boxOutTick;
		lastGroundTicks = boxOutTick < 0 || boxInHandTick < 0 ? 0 : boxInHandTick - boxOutTick;
		queue.clear();
		queueFailed = true;
		noteTime();
		standDown(client, p);
		finalPins = new LinkedHashMap<>();
		releaseControls(client);
		report(client, false, why);
	}

	/** Everything's finished: one message for all of it. */
	private static void finish(MinecraftClient client) {
		List<String> parts = new ArrayList<>();
		parts.add(gotTotals.isEmpty() ? (storedTotals.isEmpty() && !anyTidy ? tr("got_nothing") : "") : tr("got", join(gotTotals)));
		if (!storedTotals.isEmpty()) parts.add(tr("stored", join(storedTotals)));
		if (boxesBack == 1) parts.add(tr("back"));
		else if (boxesBack > 1) parts.add(tr("back_many", boxesBack));
		if (grabbing) {
			parts.clear();
			parts.add(tr("grabbed"));
			grabbing = false;
		}
		parts.removeIf(String::isEmpty);
		// The job's done, so the chest shuts, as you'd shut it. If something went wrong or you stopped it, it's left open for you.
		ClientPlayerEntity p = client.player;
		if (p != null && !queueFailed && notes.isEmpty() && !stopRequested && !testKeepOpen && p.currentScreenHandler != p.playerScreenHandler
				&& p.currentScreenHandler.getCursorStack().isEmpty()) {
			p.closeHandledScreen();
		}
		releaseControls(client);
		report(client, !queueFailed, String.join(" ", parts));
	}

	private static String join(Map<String, Integer> totals) {
		List<String> list = new ArrayList<>();
		totals.forEach((name, n) -> list.add(n + " " + name));
		return String.join(", ", list);
	}

	/** What really arrived, by counting, and anything that fell short of the pick. */
	private static void tally(PlayerInventory inv) {
		Map<Item, Integer> wanted = new LinkedHashMap<>();
		int[] want = request.want();
		for (int i = 0; i < want.length; i++) {
			if (want[i] > 0) wanted.merge(request.contents().get(i).getItem(), want[i], Integer::sum);
		}
		for (BundlePick pick : request.bundlePicks()) wanted.merge(pick.item().getItem(), pick.amount(), Integer::sum);
		Map<Item, Integer> now = inventoryCounts(inv);
		List<String> got = new ArrayList<>();
		List<String> shortOf = new ArrayList<>();
		for (Map.Entry<Item, Integer> e : wanted.entrySet()) {
			int arrived = now.getOrDefault(e.getKey(), 0) - before.getOrDefault(e.getKey(), 0);
			// Some of the same item may have gone the other way, into the box.
			for (ItemStack d : request.deposits()) if (d.isOf(e.getKey())) arrived += d.getCount();
			String name = new ItemStack(e.getKey()).getName().getString();
			if (arrived > 0) {
				got.add(arrived + " " + name);
				gotTotals.merge(name, Math.min(arrived, e.getValue()), Integer::sum);
			}
			if (arrived < e.getValue()) shortOf.add((e.getValue() - Math.max(arrived, 0)) + " " + name);
		}
		// When nothing came out at all a note already says why.
		if (!shortOf.isEmpty() && !got.isEmpty()) notes.add(tr("short", String.join(", ", shortOf)));
	}

	private static void report(MinecraftClient client, boolean ok, String message) {
		boolean clean = ok && notes.isEmpty();
		lastOk = clean;
		queue.clear();
		runTotal = 0;
		lastMessage = notes.isEmpty() ? message : (message + " " + String.join(" ", notes)).trim();
		HoardEyeClient.LOGGER.info("Box picker: {} ({} ticks, box out {} ticks, on the ground {} ticks, round trip {} ticks)", lastMessage, lastTicks, lastBoxOutTicks,
				lastGroundTicks, ServerSync.rttTicks());
		HoardEyeClient.LOGGER.info("Box picker timing, in ticks: {}", timing);
		timing.setLength(0);
		if (client.player == null) return;
		BoxHud.cue(clean ? BoxHud.Cue.DONE : ok ? BoxHud.Cue.WARN : BoxHud.Cue.FAIL);
		BoxHud.flash(clean ? BoxHud.Tone.READY : ok ? BoxHud.Tone.WAITING : BoxHud.Tone.DANGER, tr(clean ? "flash.done" : ok ? "flash.note" : "flash.failed"), lastMessage);
		if (clean) client.player.sendMessage(Text.literal(lastMessage).formatted(Formatting.GREEN), true);
		else client.player.sendMessage(Text.empty().append(Text.literal("[Hoard Eye] ").formatted(Formatting.GOLD))
				.append(Text.literal(lastMessage).formatted(ok ? Formatting.YELLOW : Formatting.RED)), false);
	}

	// ---- Small things ----

	private static void go(Step next) {
		noteTime();
		step = next;
		ticks = 0;
		fixes = next == Step.BREAK || next == Step.OPEN ? fixes : 0;
		stage(Stage.PREPARE);
	}

	/** On to the next step, which may act in this same tick. */
	private static void goNow(Step next) {
		go(next);
		again = true;
	}

	private static void stage(Stage next) {
		stage = next;
		stageTicks = 0;
	}

	private static void stageNow(Stage next) {
		stage(next);
		again = true;
	}

	/** How long each step took, for the log: when a run feels slow this says where the time went. */
	private static void noteTime() {
		if (step != Step.IDLE) timing.append(step).append(' ').append(ticks).append(", ");
	}

	private static boolean ready() {
		if (totalTicks >= nextAction) return true;
		if (pausedAt != totalTicks) pausedTicks++;
		pausedAt = totalTicks;
		return false;
	}

	private static void acted() {
		nextAction = Math.max(nextAction, totalTicks) + pace;
	}

	/** Asks the server to catch up with everything sent so far, and remembers how many clicks that covers. */
	private static void ask(ClientPlayerEntity p, boolean full) {
		barrier = ServerSync.barrier(p, full);
		askedAt = clicksSent;
	}

	private static int askedAt;

	/** The current question has been answered. Until it is, the HUD counts how long the server is taking. */
	private static boolean answered(MinecraftClient client) {
		if (barrier == null) return true;
		if (barrier.answered()) {
			truthAt = askedAt;
			return true;
		}
		waitingFor(client, "waiting");
		return false;
	}

	/** Waiting on the server: after a few round trips the HUD says so, and after half a minute it gives up and says where things are. */
	private static void waitingFor(MinecraftClient client, String what) {
		int patience = ServerSync.patienceTicks();
		if (stageTicks > patience) {
			tone = boxIsOut() && stageTicks > patience * 3 ? BoxHud.Tone.DANGER : BoxHud.Tone.WAITING;
			detail = tr("detail." + what, String.format(Locale.ROOT, "%.1f", stageTicks / 20.0));
			if (stageTicks == patience + 1) BoxHud.cue(BoxHud.Cue.WARN);
		}
		if (stageTicks > GIVE_UP) abort(client, boxIsOut() ? tr("server_silent_box", where()) : tr("server_silent"));
	}

	/** The box has left its container or your hand and isn't back yet. */
	private static boolean boxIsOut() {
		return boxPlaced && !boxSecured;
	}

	private static String where() {
		return spot == null ? "?" : spot.toShortString();
	}

	private static void swing(ClientPlayerEntity p, ActionResult result) {
		if (result instanceof ActionResult.Success success && success.swingSource() == ActionResult.SwingSource.CLIENT) p.swingHand(Hand.MAIN_HAND);
	}

	/** Turns to look at a point. The movement packet later this tick takes it to the server, so a click can follow next tick. */
	private static boolean aim(ClientPlayerEntity p, Vec3d at) {
		Vec3d d = at.subtract(p.getEyePos());
		double flat = Math.sqrt(d.x * d.x + d.z * d.z);
		float yaw = (float) (MathHelper.atan2(d.z, d.x) * 180 / Math.PI) - 90;
		yaw = p.getYaw() + MathHelper.wrapDegrees(yaw - p.getYaw());
		float pitch = MathHelper.clamp((float) -(MathHelper.atan2(d.y, flat) * 180 / Math.PI), -90, 90);
		boolean moved = Math.abs(yaw - p.getYaw()) > 0.01f || Math.abs(pitch - p.getPitch()) > 0.01f;
		p.setYaw(yaw);
		p.setPitch(pitch);
		if (moved) aimTick = totalTicks;
		return moved || totalTicks <= aimTick;
	}

	/** The last turn has gone to the server: its movement packet went out in an earlier tick. */
	private static boolean aimSent() {
		return totalTicks > aimTick;
	}

	private static int chooseHotbar(PlayerInventory inv) {
		int selected = inv.getSelectedSlot();
		if (inv.getStack(selected).isEmpty()) return selected;
		for (int i = 0; i < 9; i++) if (inv.getStack(i).isEmpty()) return i;
		// Full: any slot will do, since it's put back. Not the one with a weapon or tool if that can be helped.
		for (int i = 0; i < 9; i++) if (!inv.getStack(i).isDamageable()) return i;
		return selected;
	}

	private static int firstEmptyMain(PlayerInventory inv) {
		for (int i = 9; i < PlayerInventory.MAIN_SIZE; i++) if (inv.getStack(i).isEmpty()) return i;
		return -1;
	}

	private static int containerSlotCount(ScreenHandler h, PlayerInventory inv) {
		int count = 0;
		for (Slot s : h.slots) if (s.inventory != inv) count++;
		return count;
	}

	private static int quickMove(MinecraftClient client, ScreenHandler h, Slot slot) {
		click(client, h, slot.id, 0, SlotActionType.QUICK_MOVE);
		return 1;
	}

	/** Moves part of a stack, in whichever way needs fewer clicks. Returns the clicks used. */
	private static int movePart(MinecraftClient client, ClientPlayerEntity p, ScreenHandler h, Slot source, int amount, boolean intoBox) {
		PlayerInventory inv = p.getInventory();
		ItemStack item = source.getStack().copy();
		int count = item.getCount(), used = 1;
		click(client, h, source.id, 0, SlotActionType.PICKUP);
		Slot single = roomFor(h, inv, item, amount, intoBox);
		if (amount <= count - amount && single != null) {
			for (int n = 0; n < amount; n++, used++) click(client, h, single.id, 1, SlotActionType.PICKUP);
		} else {
			for (int n = 0; n < count - amount; n++, used++) click(client, h, source.id, 1, SlotActionType.PICKUP);
			for (int guard = 0; !h.getCursorStack().isEmpty() && guard < 36; guard++) {
				Slot next = roomFor(h, inv, item, 1, intoBox);
				if (next == null) break;
				click(client, h, next.id, 0, SlotActionType.PICKUP);
				used++;
			}
		}
		// Never left on the cursor: back where it came from.
		if (!h.getCursorStack().isEmpty()) {
			click(client, h, source.id, 0, SlotActionType.PICKUP);
			used++;
		}
		return used;
	}

	private static Slot roomFor(ScreenHandler h, PlayerInventory inv, ItemStack item, int amount, boolean intoBox) {
		Slot empty = null;
		for (Slot s : h.slots) {
			if (intoBox ? s.inventory == inv : (s.inventory != inv || s.getIndex() >= PlayerInventory.MAIN_SIZE)) continue;
			if (!s.canInsert(item)) continue;
			ItemStack here = s.getStack();
			if (here.isEmpty()) {
				if (empty == null || !intoBox && s.getIndex() >= 9 && empty.getIndex() < 9) empty = s;
			} else if (ItemStack.areItemsAndComponentsEqual(here, item) && here.getCount() + amount <= here.getMaxCount()) {
				return s;
			}
		}
		return empty;
	}

	/** Moves one stack between two slots with the cursor, swapping anything in the way into the first slot. */
	private static void move(MinecraftClient client, ScreenHandler h, int from, int to) {
		if (from == to || from < 0 || to < 0) return;
		click(client, h, from, 0, SlotActionType.PICKUP);
		click(client, h, to, 0, SlotActionType.PICKUP);
		if (!h.getCursorStack().isEmpty()) click(client, h, from, 0, SlotActionType.PICKUP);
	}

	/** Every click goes through here: a click on the server's copy is only a guess until a barrier after it is answered. */
	private static void click(MinecraftClient client, ScreenHandler h, int slot, int button, SlotActionType type) {
		if (slot < 0) return;
		clicksSent++;
		client.interactionManager.clickSlot(h.syncId, slot, button, type, client.player);
	}

	static int slotOf(ScreenHandler h, PlayerInventory inv, int index) {
		for (Slot s : h.slots) if (s.inventory == inv && s.getIndex() == index) return s.id;
		return -1;
	}

	private static Map<Item, Integer> inventoryCounts(PlayerInventory inv) {
		Map<Item, Integer> counts = new LinkedHashMap<>();
		for (int i = 0; i < PlayerInventory.MAIN_SIZE; i++) {
			ItemStack s = inv.getStack(i);
			if (!s.isEmpty()) counts.merge(s.getItem(), s.getCount(), Integer::sum);
		}
		return counts;
	}

	private static String tr(String key, Object... args) {
		return Text.translatable("hoardeye.grab." + key, args).getString();
	}

	// ---- What the HUD shows ----

	static String hudTitle() {
		String key = step == Step.TRANSFER && phase != null ? "step." + phase.name().toLowerCase(Locale.ROOT) : "step." + step.name().toLowerCase(Locale.ROOT);
		String text = tr(key);
		return runTotal > 1 ? runNumber + "/" + runTotal + "  " + text : text;
	}

	/** The box was confirmed open a moment ago and nothing else needs saying: say that, so you see it happen. */
	private static boolean justReady() {
		return detail.isEmpty() && tone == BoxHud.Tone.WORKING && totalTicks - readyTick < 30 && (step == Step.TRANSFER || step == Step.CLOSE);
	}

	static String hudDetail() {
		return justReady() ? tr("detail.ready") : detail;
	}

	static BoxHud.Tone hudTone() {
		return justReady() ? BoxHud.Tone.READY : tone;
	}

	/** While the box is out: how long it has been on the ground, or lying there as a drop. */
	static String hudExposure() {
		if (!boxPlaced || boxSecured || boxOutTick < 0) return null;
		String seconds = String.format(Locale.ROOT, "%.1f", (totalTicks - boxOutTick) / 20.0);
		return tr(boxBroken ? "exposure.dropped" : "exposure.placed", seconds);
	}

	static String hudHint() {
		return stopRequested ? tr("stopping") : tr("stop_hint");
	}

	/** How far through the moves it is, or -1 when it isn't doing moves. */
	static float hudProgress() {
		if (step != Step.TRANSFER || phase == null) return -1;
		return switch (phase) {
			case TAKE -> left.length == 0 ? 0 : (float) nextWant / left.length;
			case STORE -> storeLeft == null || storeLeft.length == 0 ? 0 : (float) nextStore / storeLeft.length;
			case BUNDLES -> bundleLeft == null || bundleLeft.length == 0 ? 0 : (float) nextBundle / bundleLeft.length;
			default -> -1;
		};
	}
}

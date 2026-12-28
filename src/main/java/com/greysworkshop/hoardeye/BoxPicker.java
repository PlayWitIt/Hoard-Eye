package com.greysworkshop.hoardeye;

import com.greysworkshop.hoardeye.mixin.HandledScreenAccessor;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gl.RenderPipelines;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.input.MouseInput;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.client.gui.screen.ingame.InventoryScreen;
import net.minecraft.client.input.KeyInput;
import net.minecraft.client.network.AbstractClientPlayerEntity;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.BundleContentsComponent;
import net.minecraft.component.type.ContainerComponent;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.screen.Generic3x3ContainerScreenHandler;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.HopperScreenHandler;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.Slot;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.Identifier;
import net.minecraft.util.collection.DefaultedList;
import net.minecraft.util.math.BlockPos;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * The box manager. It's drawn over the open container, which stays open behind it, and nothing changes on the server
 * until you press Confirm: it's a plan, which {@link BoxGrab} then carries out. Every shulker box in reach is on screen at
 * once as a card, the container's loose items on one of their own, with what you wear, carry and are about to do beside them.
 */
public final class BoxPicker {
	private static final int COLS = 9, SIZE = 27, MAIN = PlayerInventory.MAIN_SIZE;
	/** Your slots, as the game numbers them: the main inventory, then feet, legs, chest, head and the offhand. */
	private static final int HEAD = 39, OFFHAND = PlayerInventory.OFF_HAND_SLOT, YOURS = OFFHAND + 1;
	private static final int CELL = 18, CARD_W = COLS * CELL + 6, CARD_HEAD = 13, GAP = 4, SEARCH_H = 17, BAR_W = 9;
	private static final int INV_CELL = 19, SIDE_PAD = 6, SIDE_W = COLS * INV_CELL + SIDE_PAD * 2, SIDE_IN = SIDE_W - SIDE_PAD * 2, SIDE_H = 338;
	private static final int BUTTON_H = 20, GUARD_RADIUS = 8;
	/** The space at the bottom of the side panel that isn't the plan. */
	private static final int FOOT_H = 106, PLAN_Y = 180;
	private static final long TYPE_WINDOW_MS = 1500;
	/** Moved this far with the button down, it's a drag rather than a click. */
	private static final int DRAG_START = 5;

	private static final int BG = 0xF4101018, EDGE = 0xFF40E0FF, TITLE = 0xFFFFC040, TEXT = 0xFFF0F0F0, MUTED = 0xFF9AA0AC;
	private static final int CELL_BG = 0xFF23232E, CELL_HOVER = 0xFF343446, PICKED_BG = 0xFF0E4A5C, STORE_BG = 0xFF4A3A0E, STORE_EDGE = 0xFFFFC040;
	private static final int WARN = 0xFFFFC040, BAD = 0xFFFF6060, GOOD = 0xFF60E080, DIM = 0xC0101018, SECTION = 0xFF1A1A24;

	/** One thing that can be managed: a shulker box, or the loose items in the open container. */
	private static final class Entry {
		boolean loose;
		int slotId, invIndex = -1;
		boolean inInventory, tidy;
		ItemStack box = ItemStack.EMPTY;
		List<ItemStack> contents = new ArrayList<>();
		int[] want;
		final int[] store = new int[YOURS];
		/** What's wanted from inside the bundles here, by the slot the bundle is in. */
		final Map<Integer, Entry> bundles = new LinkedHashMap<>();
		/** The box as you've arranged it on screen, and the cells you put something in by hand. */
		ItemStack[] slots = new ItemStack[0];
		final java.util.Set<Integer> pins = new java.util.HashSet<>();
		/** On their way here from another box, so not in your inventory yet. */
		final List<ItemStack> extra = new ArrayList<>();
		/** The numbers the grids on screen already show. */
		int[] wantShown, storeShown;
		Map<Integer, int[]> bundlesShown = new HashMap<>();
		/** Where its card is (before scrolling), and how many stacks in it the search finds. */
		int x, y, found;

		int height() {
			return CARD_HEAD + (contents.size() + COLS - 1) / COLS * CELL + 3;
		}

		int picked() {
			int n = 0;
			for (int w : want) if (w > 0) n++;
			for (Entry b : bundles.values()) n += b.picked();
			return n;
		}

		int stored() {
			int n = 0;
			for (int s : store) if (s > 0) n++;
			return n;
		}

		boolean planned() {
			return picked() > 0 || stored() > 0 || tidy || !extra.isEmpty() || !pinsNeeded().isEmpty();
		}

		/** The cells that have to end up holding something other than they do now. */
		Map<Integer, ItemStack> pinsNeeded() {
			Map<Integer, ItemStack> out = new LinkedHashMap<>();
			for (int i : pins) {
				if (i < slots.length && i < contents.size() && !ItemStack.areEqual(slots[i], contents.get(i))) out.put(i, slots[i].copy());
			}
			return out;
		}
	}

	private record Hit(String id, int x, int y, int w, int h) {
		boolean over(double px, double py) {
			return px >= x && px < x + w && py >= y && py < y + h;
		}
	}

	/** A slot under the mouse: in a box (or the container), or one of yours if {@code box} is null. */
	private record Cell(Entry box, int i) {}

	private enum Focus { NONE, SEARCH, KIT_NAME }

	/** Everything needed to step back one move. */
	private record Undo(Map<Entry, ItemStack[]> slots, Map<Entry, java.util.Set<Integer>> pins, Map<Entry, Map<Integer, int[]>> bundles, ItemStack[] inv, java.util.Set<Integer> invPins, ItemStack cursor) {}

	private static HandledScreen<?> screen, lastScreen;
	private static final List<Entry> entries = new ArrayList<>();
	private static List<Entry> remembered = new ArrayList<>();
	/** The box that Shift-click, Match and the like put things into: the one you last touched. */
	private static int current;
	private static int kitOffset, planOffset, planLines;
	/** Looking inside a bundle: the grid shows what's in it, and the slot it sits in. */
	private static Entry bundleView;
	private static int bundleSlot;
	private static BlockPos container;
	private static int containerSlots;
	private static boolean fromInventoryScreen;

	/** The boxes on the left (as much of them as shows), the panel on the right, and how far the boxes are scrolled. */
	private static int gridX, gridY, gridW, gridH, side, top, bodyH, scrollY, maxScroll, viewH;
	/** The panel is drawn at this much of the GUI scale, and the boxes at {@code zoom} times that. Scrolling is in the boxes' units. */
	private static float fit = 1, zoom = 1;
	private static final List<Hit> hits = new ArrayList<>();
	/** Your inventory as you've arranged it on screen, the slots you put something in by hand, and what you're holding. */
	private static ItemStack[] virtualInv = new ItemStack[0];
	private static final java.util.Set<Integer> invPins = new java.util.HashSet<>();
	private static ItemStack cursor = ItemStack.EMPTY;
	/** The mouse went down on a slot and picked something up: let go elsewhere, and it's dropped there. */
	private static boolean carrying, shiftPainting, shiftPaintBox;
	private static double pressX, pressY;
	/** Your real inventory when the grids were last worked out, to notice what changes behind the screen. */
	private static ItemStack[] live = new ItemStack[0];
	/** The arrangement when the screen was last closed. */
	private static ItemStack[] lastInv = new ItemStack[0], lastLive = new ItemStack[0];
	private static java.util.Set<Integer> lastInvPins = new java.util.HashSet<>();
	private static boolean rebuild;
	private static final java.util.ArrayDeque<Undo> undo = new java.util.ArrayDeque<>();
	/** The last look before anything happens. */
	private static boolean confirming;
	private static boolean painting, paintOn, draggingSpeed, draggingBar;
	private static int lastPainted = -1;

	/** The cell the amount bar and typed numbers act on: a box cell, or one of yours. */
	private static int selected = -1;
	private static boolean selectedIsInventory;
	private static String typed = "";
	private static long typedAt;
	private static int[][] typedWantBase, typedStoreBase;

	private static Focus focus = Focus.NONE;
	private static String search = "", kitName = "", note = "", foundFor = "";
	private static final Map<String, String> searchText = new HashMap<>();
	private static String armedDelete;
	private static long checkAt, noteAt;
	private static String noteSeen = "";
	private static boolean hasSpot;
	/** Self-test: somebody this close, as nobody else is in the test world. */
	static int testNearby = -1;

	private BoxPicker() {}

	public static boolean isOpen() {
		return screen != null;
	}

	public static boolean isOpenOn(Screen s) {
		return screen == s;
	}

	/** Closes, keeping the plan: open it again on the same screen and your picks are still there. */
	public static void close() {
		if (screen != null) {
			if (!cursor.isEmpty()) returnCursor();
			lastScreen = screen;
			lastInv = virtualInv;
			lastLive = live;
			lastInvPins = new java.util.HashSet<>(invPins);
			remembered = new ArrayList<>(entries);
		}
		screen = null;
		painting = draggingSpeed = draggingBar = carrying = shiftPainting = confirming = false;
		focus = Focus.NONE;
		ModConfig.save();
	}

	private static void cancel() {
		close();
		remembered = new ArrayList<>();
		lastScreen = null;
		search = "";
	}

	private static boolean loosePossible(HandledScreen<?> on, ScreenHandler h) {
		return !(on instanceof InventoryScreen) && container != null
				&& (h instanceof GenericContainerScreenHandler || h instanceof HopperScreenHandler || h instanceof Generic3x3ContainerScreenHandler);
	}

	/** Whether there's anything to manage on this screen: for showing the button that opens it. */
	public static boolean hasBoxes(HandledScreen<?> on) {
		ClientPlayerEntity p = MinecraftClient.getInstance().player;
		if (p == null) return false;
		for (Slot s : on.getScreenHandler().slots) if (usable(s, p) && BoxGrab.isBox(s.getStack())) return true;
		return false;
	}

	/** Where the mouse is now. The screen's own idea is from the last frame drawn, so on a slow frame it can be out of date. */
	private static Slot slotUnderMouse(MinecraftClient client, HandledScreen<?> on) {
		HandledScreenAccessor a = (HandledScreenAccessor) on;
		double x = client.mouse.getScaledX(client.getWindow()) - a.hoardeye$getX(), y = client.mouse.getScaledY(client.getWindow()) - a.hoardeye$getY();
		for (Slot s : on.getScreenHandler().slots) {
			if (s.isEnabled() && x >= s.x - 1 && x < s.x + 17 && y >= s.y - 1 && y < s.y + 17) return s;
		}
		return null;
	}

	private static boolean usable(Slot s, ClientPlayerEntity p) {
		// The armor, crafting and offhand slots can't be swapped back the same way.
		return s.inventory != p.getInventory() || s.getIndex() < PlayerInventory.MAIN_SIZE;
	}

	/** Opens on the box under the mouse. With {@code anyBox}, on the first box when the mouse isn't on one. */
	public static boolean tryOpen(HandledScreen<?> on, boolean anyBox) {
		MinecraftClient client = MinecraftClient.getInstance();
		ClientPlayerEntity p = client.player;
		if (!ModConfig.INSTANCE.enabled || !ModConfig.INSTANCE.boxPicker || p == null || BoxGrab.running()) return false;
		if (!p.currentScreenHandler.getCursorStack().isEmpty()) return false;
		Slot hover = slotUnderMouse(client, on);
		boolean onBox = hover != null && BoxGrab.isBox(hover.getStack()) && usable(hover, p);
		if (!onBox && (!anyBox || !hasBoxes(on))) return false;

		ScreenHandler h = on.getScreenHandler();
		fromInventoryScreen = on instanceof InventoryScreen;
		container = BoxGrab.openContainer(client);
		containerSlots = fromInventoryScreen ? -1 : countContainerSlots(on, p);
		entries.clear();
		if (loosePossible(on, h)) entries.add(looseEntry(h, p));
		for (Slot s : h.slots) {
			if (!usable(s, p) || !BoxGrab.isBox(s.getStack())) continue;
			entries.add(boxEntry(s, p));
		}
		live = liveInventory();
		undo.clear();
		cursor = ItemStack.EMPTY;
		rebuild = true;
		if (on == lastScreen) {
			if (untouched()) {
				// Nothing has changed since: everything is just where you left it.
				entries.clear();
				entries.addAll(remembered);
				virtualInv = lastInv;
				invPins.clear();
				invPins.addAll(lastInvPins);
				rebuild = false;
			} else {
				for (Entry old : remembered) {
					for (Entry e : entries) {
						if (!sameEntry(old, e)) continue;
						e.bundles.putAll(old.bundles);
						e.want = Arrays.copyOf(old.want, e.want.length);
						System.arraycopy(old.store, 0, e.store, 0, e.store.length);
						e.tidy = old.tidy;
					}
				}
			}
		} else {
			search = "";
		}
		current = 0;
		for (int i = 0; i < entries.size(); i++) {
			Entry e = entries.get(i);
			if (onBox && !e.loose && e.slotId == hover.id) current = i;
			if (!onBox && !e.loose && entries.get(current).loose) current = i;
		}
		screen = on;
		scrollY = planOffset = 0;
		foundFor = null;
		bundleView = null;
		painting = carrying = shiftPainting = confirming = false;
		selected = -1;
		typed = "";
		note = "";
		armedDelete = null;
		focus = Focus.NONE;
		checkSpot(client);
		searchText.clear();
		sync();
		// Before the first frame too: a quick click has to land on what will be there.
		findAll();
		layout(on.width, on.height);
		return true;
	}

	private static boolean sameEntry(Entry a, Entry b) {
		return a.loose ? b.loose : !b.loose && a.slotId == b.slotId && ItemStack.areEqual(a.box, b.box);
	}

	private static boolean untouched() {
		if (remembered.size() != entries.size() || !sameStacks(live, lastLive)) return false;
		for (int n = 0; n < entries.size(); n++) {
			Entry was = remembered.get(n), now = entries.get(n);
			if (!sameEntry(was, now) || !sameStacks(was.contents.toArray(ItemStack[]::new), now.contents.toArray(ItemStack[]::new))) return false;
		}
		return true;
	}

	private static boolean sameStacks(ItemStack[] a, ItemStack[] b) {
		if (a.length != b.length) return false;
		for (int i = 0; i < a.length; i++) if (!ItemStack.areEqual(a[i], b[i])) return false;
		return true;
	}

	/** Whether the box could be set down here. Looked at again every so often, less often where the looking is slow. */
	private static void checkSpot(MinecraftClient client) {
		long before = System.nanoTime();
		hasSpot = BoxPlace.any(client.player, client.world, new ItemStack(Items.SHULKER_BOX));
		long took = (System.nanoTime() - before) / 1_000_000;
		slowestCheck = Math.max(slowestCheck, took);
		checkAt = System.currentTimeMillis() + Math.max(250, took * 30);
	}

	/** Self-test: the longest that has taken, in ms. */
	static long slowestCheck;

	private static Entry looseEntry(ScreenHandler h, ClientPlayerEntity p) {
		Entry e = new Entry();
		e.loose = true;
		int n = 0;
		for (Slot s : h.slots) if (s.inventory != p.getInventory()) n++;
		e.want = new int[n];
		for (int i = 0; i < n; i++) e.contents.add(h.slots.get(i).getStack().copy());
		return e;
	}

	private static Entry boxEntry(Slot s, ClientPlayerEntity p) {
		Entry e = new Entry();
		e.slotId = s.id;
		e.inInventory = s.inventory == p.getInventory();
		e.invIndex = e.inInventory ? s.getIndex() : -1;
		e.box = s.getStack().copy();
		DefaultedList<ItemStack> list = DefaultedList.ofSize(SIZE, ItemStack.EMPTY);
		ContainerComponent component = e.box.get(DataComponentTypes.CONTAINER);
		if (component != null) component.copyTo(list);
		e.contents.addAll(list);
		e.want = new int[SIZE];
		return e;
	}

	private static int countContainerSlots(HandledScreen<?> on, ClientPlayerEntity p) {
		int count = 0;
		for (Slot s : on.getScreenHandler().slots) if (s.inventory != p.getInventory()) count++;
		return count;
	}

	private static Entry entry() {
		return bundleView != null ? bundleView : entries.get(current);
	}

	/** The box or container itself, even when looking inside a bundle in it. */
	private static Entry top() {
		return entries.get(current);
	}

	private static boolean isFullBundle(ItemStack stack) {
		BundleContentsComponent c = stack.get(DataComponentTypes.BUNDLE_CONTENTS);
		return c != null && !c.isEmpty();
	}

	private static Entry bundleEntry(Entry parent, int slot) {
		return parent.bundles.computeIfAbsent(slot, s -> {
			Entry b = new Entry();
			BundleContentsComponent c = parent.contents.get(s).get(DataComponentTypes.BUNDLE_CONTENTS);
			if (c != null) for (ItemStack item : c.iterate()) b.contents.add(item.copy());
			b.want = new int[b.contents.size()];
			return b;
		});
	}

	private static void openBundle(int slot) {
		top().want[slot] = 0;
		bundleView = bundleEntry(top(), slot);
		bundleSlot = slot;
		select(-1, false);
	}

	private static void closeBundle() {
		if (bundleView != null && bundleView.picked() == 0) top().bundles.remove(bundleSlot);
		bundleView = null;
		select(-1, false);
	}

	// ---- Layout ----

	/**
	 * The panel is as large as the window's height allows. The boxes have a size of their own: the largest at which they
	 * all fit in the rest of the window, but never too small to see easily; then they scroll instead.
	 */
	private static void layout(int screenWidth, int screenHeight) {
		int scale = Math.max(1, MinecraftClient.getInstance().getWindow().getScaleFactor());
		int realW = screenWidth * scale, realH = screenHeight * scale;
		// In real pixels, and from the window rather than the GUI scale: a small GUI scale shouldn't leave the screen empty.
		float ideal = realH / 270f, least = ideal * 0.75f, most = ideal * 1.5f;
		int k = Math.max(1, realH / (SIDE_H + GAP * 2));
		while (k > 1 && realW - (SIDE_W + GAP * 3 + BAR_W) * k < CARD_W * least) k--;
		fit = k / (float) scale;
		// A tiny window: shrink to fit it, sharp or not.
		if (realH / k < SIDE_H + GAP * 2 || realW / k < SIDE_W + CARD_W + GAP * 3 + BAR_W) {
			fit = Math.min(screenWidth / (float) (SIDE_W + CARD_W + GAP * 3 + BAR_W), screenHeight / (float) (SIDE_H + GAP * 2));
		}
		int w = (int) (screenWidth / fit), h = (int) (screenHeight / fit);
		int roomW = w - SIDE_W - GAP * 3, roomH = h - GAP * 2 - SEARCH_H;
		float real = fit * scale;
		// A full bundle opens over the boxes, eight rows of it, and has to fit there too.
		float cap = Math.min(most / real, Math.min(roomH, SIDE_H + 100 - SEARCH_H) / (float) (8 * CELL + 24));

		int cols = 1;
		zoom = 0;
		for (int c = 1; c <= Math.max(1, entries.size()); c++) {
			float z = Math.min(cap, Math.min(roomW / (float) cardsWidth(c), roomH / (float) Math.max(1, pack(c, false))));
			if (z > zoom) {
				zoom = z;
				cols = c;
			}
		}
		if (zoom < Math.min(cap, least / real)) {
			roomW -= BAR_W;
			cols = 1;
			while (cols < entries.size() && roomW / (float) cardsWidth(cols + 1) >= least / real) cols++;
			zoom = Math.min(cap, roomW / (float) cardsWidth(cols));
		}
		// Whole pixels are sharpest: worth it when it costs next to nothing.
		float pixels = zoom * real, whole = (float) Math.floor(pixels);
		if (whole >= 1 && pixels - whole <= pixels * 0.08f) zoom = whole / real;

		int all = pack(cols, true);
		bodyH = Math.min(h - GAP * 2, Math.max(SIDE_H + 100, (int) Math.ceil(all * zoom) + SEARCH_H));
		top = (h - bodyH) / 2;
		gridY = top + SEARCH_H;
		gridH = bodyH - SEARCH_H;
		viewH = (int) (gridH / zoom + 0.01f);
		maxScroll = Math.max(0, all - viewH);
		scrollY = Math.max(0, Math.min(maxScroll, scrollY));
		gridW = (int) (cardsWidth(cols) * zoom + 0.01f);
		int bar = maxScroll > 0 ? BAR_W : 0;
		gridX = Math.max(GAP, (w - gridW - bar - GAP - SIDE_W) / 2);
		side = gridX + gridW + bar + GAP;
	}

	private static int cardsWidth(int cols) {
		return cols * (CARD_W + GAP) - GAP;
	}

	/** From the panel's coordinates to the cards' own, which start at the corner of the grid. */
	private static double cardsX(double x) {
		return (x - gridX) / zoom;
	}

	private static double cardsY(double y) {
		return (y - gridY) / zoom;
	}

	/** Deals the cards out, each to the shortest column, those the search finds something in first if asked. Returns the height. */
	private static int pack(int cols, boolean foundFirst) {
		int[] heights = new int[cols];
		for (int pass = 0; pass < 2; pass++) {
			for (Entry e : entries) {
				if ((!foundFirst || search.isEmpty() || e.found > 0) != (pass == 0)) continue;
				int to = 0;
				for (int c = 1; c < cols; c++) if (heights[c] < heights[to]) to = c;
				e.x = to * (CARD_W + GAP);
				e.y = heights[to];
				heights[to] += e.height() + GAP;
			}
		}
		return Math.max(0, Arrays.stream(heights).max().orElse(0) - GAP);
	}

	private static void reveal(Entry e) {
		if (e.y < scrollY) scrollY = e.y;
		else if (e.y + e.height() > scrollY + viewH) scrollY = Math.min(maxScroll, e.y + e.height() - viewH);
	}

	private static int cardX(Entry e) {
		return e.x;
	}

	private static int cardY(Entry e) {
		return e.y - scrollY;
	}

	private static int cellX(Entry e, int i) {
		return cardX(e) + 3 + i % COLS * CELL;
	}

	private static int cellY(Entry e, int i) {
		return cardY(e) + CARD_HEAD + i / COLS * CELL;
	}

	private static int bundleRows() {
		return (bundleView.contents.size() + COLS - 1) / COLS;
	}

	private static int bundleX() {
		return ((int) (gridW / zoom) - CARD_W) / 2;
	}

	private static int bundleY() {
		return Math.max(0, (viewH - bundleRows() * CELL - 20) / 2);
	}

	private static int bundleCellX(int i) {
		return bundleX() + 3 + i % COLS * CELL;
	}

	private static int bundleCellY(int i) {
		return bundleY() + 17 + i / COLS * CELL;
	}

	private static int bundleCellAt(double x, double y) {
		if (bundleView == null || !overGrid(x, y)) return -1;
		x = cardsX(x);
		y = cardsY(y);
		for (int i = 0; i < bundleView.contents.size(); i++) if (within(x, y, bundleCellX(i), bundleCellY(i), CELL)) return i;
		return -1;
	}

	private static boolean within(double x, double y, int cx, int cy, int size) {
		return x >= cx && x < cx + size && y >= cy && y < cy + size;
	}

	private static boolean overGrid(double x, double y) {
		return x >= gridX && x < gridX + gridW && y >= gridY && y < gridY + gridH;
	}

	private static Entry cardAt(double x, double y) {
		if (bundleView != null || !overGrid(x, y)) return null;
		x = cardsX(x);
		y = cardsY(y);
		for (Entry e : entries) if (x >= cardX(e) && x < cardX(e) + CARD_W && y >= cardY(e) && y < cardY(e) + e.height()) return e;
		return null;
	}

	private static Cell cellAt(double x, double y) {
		for (int i = 0; i < YOURS; i++) if (within(x, y, invX(i), invY(i), INV_CELL)) return new Cell(null, i);
		Entry e = cardAt(x, y);
		if (e == null) return null;
		int col = (int) Math.floor((cardsX(x) - cardX(e) - 3) / CELL), row = (int) Math.floor((cardsY(y) - cardY(e) - CARD_HEAD) / CELL), i = row * COLS + col;
		return col >= 0 && col < COLS && row >= 0 && i < e.contents.size() ? new Cell(e, i) : null;
	}

	private static int invX(int i) {
		if (i == OFFHAND) return side + SIDE_PAD + 4 * INV_CELL + 4;
		return side + SIDE_PAD + (i >= MAIN ? HEAD - i : i % 9) * INV_CELL;
	}

	private static int invY(int i) {
		return top + (i >= MAIN ? 5 : i < 9 ? 87 : 27 + (i / 9 - 1) * INV_CELL);
	}

	private static Hit hitAt(double x, double y) {
		for (int i = hits.size() - 1; i >= 0; i--) if (hits.get(i).over(x, y)) return hits.get(i);
		return null;
	}

	// ---- The plan ----

	private static PlayerInventory inventory() {
		return MinecraftClient.getInstance().player.getInventory();
	}

	private static boolean same(ItemStack a, ItemStack b) {
		return !a.isEmpty() && !b.isEmpty() && ItemStack.areItemsAndComponentsEqual(a, b);
	}

	/** What makes two stacks the same thing: the item and everything on it, so two swords with different enchantments aren't. */
	private static String kind(ItemStack stack) {
		return id(stack.getItem()) + "|" + stack.getComponentChanges().hashCode();
	}

	private static String id(Item item) {
		return Registries.ITEM.getId(item).toString();
	}

	private static ItemStack[] liveInventory() {
		ItemStack[] now = new ItemStack[YOURS];
		for (int i = 0; i < YOURS; i++) now[i] = inventory().getStack(i).copy();
		return now;
	}

	// ---- What you wear ----

	/** The game's own slot for a piece of armour or the offhand, which knows what may go in it and come out. */
	private static Slot gearSlot(int i) {
		ScreenHandler own = MinecraftClient.getInstance().player.playerScreenHandler;
		return own.getSlot(BoxGrab.slotOf(own, inventory(), i));
	}

	private static boolean mayPut(int i, ItemStack stack) {
		return i < MAIN || gearSlot(i).canInsert(stack);
	}

	/** Not if it's cursed to stay on. Something that's only there on this screen can always come off again. */
	private static boolean mayTake(int i) {
		return i < MAIN || !ItemStack.areEqual(virtualInv[i], inventory().getStack(i)) || gearSlot(i).canTakeItems(MinecraftClient.getInstance().player);
	}

	private static int most(Cell c, ItemStack stack) {
		return c.box == null && c.i >= MAIN ? Math.min(stack.getMaxCount(), gearSlot(c.i).getMaxItemCount(stack)) : stack.getMaxCount();
	}

	/** Where this would be worn, or -1. */
	private static int wornAt(ItemStack stack) {
		for (int i = HEAD; i >= MAIN; i--) if (mayPut(i, stack)) return i;
		return -1;
	}

	/** Put on (or into the offhand) whatever is under the mouse, and what was there goes where that came from. */
	private static void wear(boolean offhand) {
		Cell c = mouseCell();
		if (c == null || !cursor.isEmpty() || bundleView != null || locked(c)) return;
		ItemStack item = grid(c)[c.i];
		if (item.isEmpty()) return;
		int to = offhand ? OFFHAND : wornAt(item);
		if (to < 0) {
			note = tr("not_worn");
			return;
		}
		boolean off = c.box == null && c.i == to;
		if (!mayTake(to) || c.box == null && !mayTake(c.i)) {
			note = tr("cursed");
			return;
		}
		ItemStack old = virtualInv[to];
		if (!off && BoxGrab.isBox(old)) {
			note = tr("no_room");
			return;
		}
		pushUndo();
		ItemStack spare;
		if (off) {
			virtualInv[to] = ItemStack.EMPTY;
			spare = old;
		} else {
			int n = Math.min(item.getCount(), most(new Cell(null, to), item));
			virtualInv[to] = item.copyWithCount(n);
			grid(c)[c.i] = n < item.getCount() ? item.copyWithCount(item.getCount() - n) : ItemStack.EMPTY;
			spare = old;
			if (grid(c)[c.i].isEmpty() && !old.isEmpty() && (c.box != null || mayPut(c.i, old) && old.getCount() <= most(c, old))) {
				grid(c)[c.i] = old;
				spare = ItemStack.EMPTY;
				pinIt(c);
			}
		}
		if (!spare.isEmpty() && insertInto(virtualInv, spare.copy(), TO_YOU) > 0) {
			stepBack();
			note = tr("no_room");
			return;
		}
		note = "";
		derive();
	}

	/** What has to come off before anything goes into a box. */
	private static java.util.Set<Integer> takeOff() {
		java.util.Set<Integer> out = new java.util.LinkedHashSet<>();
		for (int i = MAIN; i < YOURS; i++) for (Entry e : entries) if (e.store[i] > 0) out.add(i);
		return out;
	}

	/** Your main inventory with those things taken off into it: all of them, or only as much as goes into a box. Null if they don't fit. */
	private static ItemStack[] undressed(boolean all) {
		ItemStack[] slots = BoxSim.copyOf(inventory());
		for (int i : takeOff()) {
			ItemStack s = inventory().getStack(i);
			int n = 0;
			for (Entry e : entries) n += e.store[i];
			if (!s.isEmpty() && BoxSim.insert(slots, s.copyWithCount(all ? s.getCount() : Math.min(n, s.getCount()))) > 0) return null;
		}
		return slots;
	}

	private static boolean lockedInBox(Entry e, int index) {
		return e.loose && BoxGrab.isBox(e.contents.get(index));
	}

	/** How many of an inventory stack aren't already going into some other box. */
	private static int storable(int index) {
		ItemStack s = inventory().getStack(index);
		if (s.isEmpty() || BoxGrab.isBox(s) || !mayTake(index)) return 0;
		int n = s.getCount();
		for (Entry e : entries) if (e != entry()) n -= e.store[index];
		return Math.max(0, n);
	}

	private static List<BoxGrab.Request> buildRequests() {
		List<BoxGrab.Request> list = new ArrayList<>();
		BoxGrab.Request looseLast = null;
		List<BoxGrab.Request> later = new ArrayList<>();
		for (Entry e : entries) {
			if (!e.planned()) continue;
			List<ItemStack> kinds = depositsOf(e);
			BoxGrab.Request r = new BoxGrab.Request(e.loose ? -1 : e.slotId, e.inInventory, e.invIndex, e.box, new ArrayList<>(e.contents), e.want.clone(),
					container, containerSlots, fromInventoryScreen, new ArrayList<>(kinds), e.tidy, e.loose, bundlePicks(e), e.tidy ? Map.of() : e.pinsNeeded());
			// Sorting the container moves the boxes in it, so that goes last. Otherwise loose items first: they risk nothing.
			// What came out of another box can only go in once that box has been done.
			if (e.loose && e.tidy) looseLast = r;
			else if (!e.extra.isEmpty()) later.add(r);
			else if (e.loose) list.add(0, r);
			else list.add(r);
		}
		list.addAll(later);
		if (looseLast != null) list.add(looseLast);
		return list;
	}

	/** What goes into this box, by kind. */
	private static List<ItemStack> depositsOf(Entry e) {
		Map<String, ItemStack> kinds = new LinkedHashMap<>();
		for (int i = 0; i < e.store.length; i++) {
			if (e.store[i] <= 0) continue;
			ItemStack s = inventory().getStack(i);
			if (s.isEmpty()) continue;
			String key = kind(s);
			ItemStack have = kinds.get(key);
			if (have == null) kinds.put(key, s.copyWithCount(e.store[i]));
			else have.setCount(have.getCount() + e.store[i]);
		}
		for (ItemStack x : e.extra) {
			ItemStack have = kinds.get(kind(x));
			if (have == null) kinds.put(kind(x), x.copy());
			else have.setCount(have.getCount() + x.getCount());
		}
		return new ArrayList<>(kinds.values());
	}

	// ---- The two grids, as storage of their own ----

	/**
	 * Keeps the grids and the numbers in step. A kit, a typed amount or the wheel only changes numbers: that much is moved
	 * across on screen, and whatever you'd arranged by hand stays as it is.
	 */
	private static void sync() {
		if (rebuild || virtualInv.length != YOURS) {
			fromScratch();
			return;
		}
		boolean changed = false;
		for (Entry e : entries) changed |= !Arrays.equals(e.want, e.wantShown) || !Arrays.equals(e.store, e.storeShown) || !sameBundles(e);
		if (changed) follow();
	}

	private static boolean sameBundles(Entry e) {
		java.util.Set<Integer> all = new java.util.HashSet<>(e.bundles.keySet());
		all.addAll(e.bundlesShown.keySet());
		for (int slot : all) {
			int[] now = e.bundles.containsKey(slot) ? e.bundles.get(slot).want : null, was = e.bundlesShown.get(slot);
			for (int i = 0; i < Math.max(now == null ? 0 : now.length, was == null ? 0 : was.length); i++) if ((now == null ? 0 : now[i]) != (was == null ? 0 : was[i])) return false;
		}
		return true;
	}

	private static Map<Integer, int[]> bundleWants(Entry e) {
		Map<Integer, int[]> out = new HashMap<>();
		e.bundles.forEach((slot, inner) -> out.put(slot, inner.want.clone()));
		return out;
	}

	private static void shown() {
		for (Entry e : entries) {
			e.wantShown = e.want.clone();
			e.storeShown = e.store.clone();
			e.bundlesShown = bundleWants(e);
		}
	}

	private static void fromScratch() {
		testRebuilds = ++rebuilds + (cursor.isEmpty() ? "" : " while holding " + cursor);
		rebuild = false;
		cursor = ItemStack.EMPTY;
		carrying = false;
		undo.clear();
		live = liveInventory();
		for (Entry e : entries) {
			e.extra.clear();
			e.pins.clear();
			e.slots = BoxSim.boxAfter(e.contents, e.want, depositsOf(e));
		}
		invPins.clear();
		ItemStack[] start = undressed(false);
		virtualInv = Arrays.copyOf(BoxSim.inventoryAfter(start == null ? BoxSim.copyOf(inventory()) : start, buildRequests()), YOURS);
		for (int i = MAIN; i < YOURS; i++) {
			ItemStack s = live[i];
			int gone = 0;
			for (Entry e : entries) gone += e.store[i];
			virtualInv[i] = gone >= s.getCount() ? ItemStack.EMPTY : s.copyWithCount(s.getCount() - gone);
		}
		shown();
	}

	/** So many of something on its way across. {@code cell}: where it would best go. */
	private static final class Move {
		final Entry box, bundle;
		final int cell;
		final boolean toYou;
		final ItemStack kind;
		int n;

		Move(Entry box, Entry bundle, int cell, boolean toYou, ItemStack kind, int n) {
			this.box = box;
			this.bundle = bundle;
			this.cell = cell;
			this.toYou = toYou;
			this.kind = kind;
			this.n = n;
		}
	}

	/** The numbers have changed: moves the difference, and no more than fits. */
	private static void follow() {
		pushUndo();
		List<Move> moves = new ArrayList<>();
		for (Entry e : entries) {
			for (int i = 0; i < e.want.length; i++) {
				int d = e.want[i] - e.wantShown[i];
				ItemStack kind = e.contents.get(i);
				if (d > 0) moves.add(new Move(e, null, -1, true, kind, remove(e.slots, kind, d, i)));
				else if (d < 0) moves.add(new Move(e, null, i, false, kind, remove(virtualInv, kind, -d, -1)));
			}
			for (int i = 0; i < YOURS; i++) {
				int d = e.store[i] - e.storeShown[i];
				ItemStack kind = inventory().getStack(i);
				if (d > 0) moves.add(new Move(e, null, -1, false, kind, remove(virtualInv, kind, d, i)));
				else if (d < 0) moves.add(new Move(e, null, i, true, kind, remove(e.slots, kind, -d, -1)));
			}
			java.util.Set<Integer> slots = new java.util.LinkedHashSet<>(e.bundles.keySet());
			slots.addAll(e.bundlesShown.keySet());
			for (int slot : slots) {
				Entry inner = e.bundles.get(slot);
				int[] was = e.bundlesShown.get(slot);
				BundleContentsComponent c = e.contents.get(slot).get(DataComponentTypes.BUNDLE_CONTENTS);
				if (c == null) continue;
				int i = 0;
				for (ItemStack kind : c.iterate()) {
					int d = (inner == null ? 0 : inner.want[i]) - (was == null ? 0 : was[i]);
					if (d > 0) moves.add(new Move(e, inner, i, true, kind.copy(), d));
					else if (d < 0) remove(virtualInv, kind, -d, -1);
					i++;
				}
			}
		}
		for (Move m : moves) {
			if (m.n <= 0) continue;
			ItemStack[] to = m.toYou ? virtualInv : m.box.slots;
			int[] order = m.toYou ? TO_YOU : upTo(to.length);
			int left = m.n;
			// Back where it came from, if that's what this is.
			if (m.cell >= 0 && m.bundle == null && (to[m.cell].isEmpty() || same(to[m.cell], m.kind))) {
				int max = m.toYou ? most(new Cell(null, m.cell), m.kind) : m.kind.getMaxCount();
				int put = Math.max(0, Math.min(left, max - to[m.cell].getCount()));
				if (put > 0) to[m.cell] = m.kind.copyWithCount(to[m.cell].getCount() + put);
				left -= put;
			}
			if (left > 0) left = insertInto(to, m.kind.copyWithCount(left), order);
			if (left <= 0) continue;
			note = tr(m.toYou ? "no_room" : "no_room_box");
			if (m.bundle != null) m.bundle.want[m.cell] -= left;
			else if (m.toYou) insertInto(m.box.slots, m.kind.copyWithCount(left), upTo(m.box.slots.length));
			else insertInto(virtualInv, m.kind.copyWithCount(left), TO_YOU);
		}
		derive();
	}

	private static final int[] TO_YOU = new int[MAIN];

	static {
		// As the game does: the main inventory, then the hotbar.
		for (int n = 0; n < MAIN; n++) TO_YOU[n] = (n + 9) % MAIN;
	}

	private static int[] upTo(int n) {
		int[] order = new int[n];
		for (int i = 0; i < n; i++) order[i] = i;
		return order;
	}

	/** Takes this many out, from one slot first if there's any there. Returns how many there were to take. */
	private static int remove(ItemStack[] slots, ItemStack kind, int n, int first) {
		int left = n;
		for (int step = first >= 0 ? -1 : 0; step < slots.length && left > 0; step++) {
			int i = step < 0 ? first : step;
			if (!same(slots[i], kind)) continue;
			int take = Math.min(left, slots[i].getCount());
			slots[i] = slots[i].getCount() > take ? slots[i].copyWithCount(slots[i].getCount() - take) : ItemStack.EMPTY;
			left -= take;
		}
		return n - left;
	}

	/** Works out what has to happen from how you've left the grids. */
	private static void derive() {
		int[] used = new int[YOURS];
		for (Entry e : entries) {
			Arrays.fill(e.want, 0);
			Arrays.fill(e.store, 0);
			e.extra.clear();
			Map<String, ItemStack> kinds = new LinkedHashMap<>();
			Map<String, Integer> gained = new LinkedHashMap<>();
			for (int i = 0; i < e.contents.size(); i++) {
				ItemStack was = e.contents.get(i), now = e.slots[i];
				boolean alike = !was.isEmpty() && !now.isEmpty() && same(was, now);
				int kept = alike ? Math.min(was.getCount(), now.getCount()) : 0;
				e.want[i] = was.getCount() - kept;
				if (now.getCount() > kept) {
					kinds.putIfAbsent(kind(now), now);
					gained.merge(kind(now), now.getCount() - kept, Integer::sum);
				}
			}
			for (Map.Entry<String, Integer> g : gained.entrySet()) {
				ItemStack kind = kinds.get(g.getKey());
				int amount = g.getValue();
				// Moved around inside this box: nothing has to leave it.
				for (int i = e.contents.size() - 1; i >= 0 && amount > 0; i--) {
					if (e.want[i] <= 0 || !same(e.contents.get(i), kind)) continue;
					int back = Math.min(amount, e.want[i]);
					e.want[i] -= back;
					amount -= back;
				}
				// From your own stacks, those that have gone down first; whatever's left is from another box.
				for (int pass = 0; pass < 2 && amount > 0; pass++) {
					for (int i = 0; i < (pass == 0 ? YOURS : MAIN) && amount > 0; i++) {
						ItemStack mine = inventory().getStack(i);
						if (mine.isEmpty() || !same(mine, kind)) continue;
						boolean wentDown = !same(virtualInv[i], mine) || virtualInv[i].getCount() < mine.getCount();
						if (pass == 0 && !wentDown) continue;
						int take = Math.min(amount, mine.getCount() - used[i]);
						if (take <= 0) continue;
						e.store[i] += take;
						used[i] += take;
						amount -= take;
					}
				}
				if (amount > 0) e.extra.add(kind.copyWithCount(amount));
			}
		}
		shown();
	}

	private static void pushUndo() {
		Map<Entry, ItemStack[]> slots = new HashMap<>();
		Map<Entry, java.util.Set<Integer>> pins = new HashMap<>();
		Map<Entry, Map<Integer, int[]>> bundles = new HashMap<>();
		for (Entry e : entries) {
			bundles.put(e, e.bundlesShown);
			slots.put(e, copyAll(e.slots));
			pins.put(e, new java.util.HashSet<>(e.pins));
		}
		undo.push(new Undo(slots, pins, bundles, copyAll(virtualInv), new java.util.HashSet<>(invPins), cursor.copy()));
		while (undo.size() > 64) undo.removeLast();
	}

	private static ItemStack[] copyAll(ItemStack[] from) {
		ItemStack[] to = new ItemStack[from.length];
		for (int i = 0; i < from.length; i++) to[i] = from[i].copy();
		return to;
	}

	private static void stepBack() {
		Undo u = undo.poll();
		if (u == null) return;
		for (Entry e : entries) {
			ItemStack[] slots = u.slots().get(e);
			if (slots == null) continue;
			e.slots = slots;
			e.pins.clear();
			e.pins.addAll(u.pins().get(e));
			Entry open = bundleView != null && e == top() ? bundleView : null;
			e.bundles.values().removeIf(inner -> inner != open);
			if (open != null) Arrays.fill(open.want, 0);
			u.bundles().get(e).forEach((slot, want) -> bundleEntry(e, slot).want = want.clone());
		}
		virtualInv = u.inv();
		invPins.clear();
		invPins.addAll(u.invPins());
		cursor = u.cursor();
		carrying = false;
		if (cursor.isEmpty()) derive();
	}

	/** Put back what you're holding: exactly as it was before you picked it up. */
	private static void returnCursor() {
		while (!cursor.isEmpty() && !undo.isEmpty()) stepBack();
		cursor = ItemStack.EMPTY;
		carrying = false;
	}

	private static ItemStack[] grid(Cell c) {
		return c.box != null ? c.box.slots : virtualInv;
	}

	/** Boxes stay where they are: they aren't items here, but the cards. */
	private static boolean locked(Cell c) {
		return BoxGrab.isBox(grid(c)[c.i]);
	}

	private static void pinIt(Cell c) {
		if (c.box != null) c.box.pins.add(c.i);
		else invPins.add(c.i);
	}

	private static int insertInto(ItemStack[] slots, ItemStack item, int[] order) {
		int left = item.getCount(), max = item.getMaxCount();
		for (int s : order) {
			if (left <= 0) return 0;
			if (slots[s].isEmpty() || !same(slots[s], item) || slots[s].getCount() >= max) continue;
			int moved = Math.min(left, max - slots[s].getCount());
			slots[s].increment(moved);
			left -= moved;
		}
		for (int s : order) {
			if (left <= 0) return 0;
			if (!slots[s].isEmpty()) continue;
			int moved = Math.min(left, max);
			slots[s] = item.copyWithCount(moved);
			left -= moved;
		}
		return left;
	}

	/** Shift-click: straight across. Out of a box, armour goes on if there's nothing there yet. */
	private static void quickMove(Cell c) {
		ItemStack[] from = grid(c);
		ItemStack item = from[c.i];
		if (item.isEmpty() || c.box == null && !mayTake(c.i)) return;
		int left = item.getCount();
		if (c.box != null) {
			int worn = item.getMaxCount() == 1 ? wornAt(item) : -1;
			if (worn >= 0 && virtualInv[worn].isEmpty()) {
				virtualInv[worn] = item.copyWithCount(1);
				left--;
			}
			if (left > 0) left = insertInto(virtualInv, item.copyWithCount(left), TO_YOU);
		} else {
			left = insertInto(top().slots, item.copy(), upTo(top().slots.length));
		}
		from[c.i] = left <= 0 ? ItemStack.EMPTY : item.copyWithCount(left);
	}

	/** Left: take it all, swap, or put it all down. Right: take half, or put one down. As in any chest. */
	private static void place(Cell c, int button) {
		ItemStack[] slots = grid(c);
		ItemStack here = slots[c.i];
		if (locked(c)) return;
		if (c.box == null && !mayPut(c.i, cursor)) {
			note = tr("not_there");
			return;
		}
		int max = most(c, cursor);
		if (button == GLFW.GLFW_MOUSE_BUTTON_RIGHT) {
			if (here.isEmpty()) {
				slots[c.i] = cursor.copyWithCount(1);
			} else if (same(here, cursor) && here.getCount() < max) {
				here.increment(1);
			} else {
				return;
			}
			cursor.decrement(1);
			if (cursor.getCount() <= 0) cursor = ItemStack.EMPTY;
		} else if (here.isEmpty() || same(here, cursor)) {
			int moved = Math.min(cursor.getCount(), max - here.getCount());
			if (moved <= 0) return;
			slots[c.i] = cursor.copyWithCount(here.getCount() + moved);
			cursor = cursor.getCount() > moved ? cursor.copyWithCount(cursor.getCount() - moved) : ItemStack.EMPTY;
		} else {
			if (cursor.getCount() > max) return;
			if (c.box == null && !mayTake(c.i)) {
				note = tr("cursed");
				return;
			}
			slots[c.i] = cursor;
			cursor = here;
		}
		note = "";
		pinIt(c);
		if (cursor.isEmpty()) derive();
	}

	private static void shiftPaint(double x, double y) {
		Cell c = cellAt(x, y);
		if (c == null || bundleView != null || (c.box != null) != shiftPaintBox || locked(c) || grid(c)[c.i].isEmpty()) return;
		if (c.box != null && !matches(grid(c)[c.i])) return;
		quickMove(c);
		derive();
	}

	private static List<BoxGrab.BundlePick> bundlePicks(Entry e) {
		List<BoxGrab.BundlePick> picks = new ArrayList<>();
		for (Map.Entry<Integer, Entry> b : e.bundles.entrySet()) {
			Entry inner = b.getValue();
			for (int i = 0; i < inner.want.length; i++) {
				if (inner.want[i] <= 0) continue;
				// Two stacks of the same thing in a bundle count as one pick for that much.
				BoxGrab.BundlePick merged = null;
				for (BoxGrab.BundlePick p : picks) {
					if (p.slot() == b.getKey() && same(p.item(), inner.contents.get(i))) merged = p;
				}
				if (merged != null) picks.remove(merged);
				picks.add(new BoxGrab.BundlePick(b.getKey(), inner.contents.get(i).copyWithCount(1), inner.want[i] + (merged == null ? 0 : merged.amount())));
			}
		}
		return picks;
	}

	private static int nearestPlayerDistance(MinecraftClient client) {
		if (testNearby >= 0) return testNearby;
		ClientPlayerEntity me = client.player;
		double best = Double.MAX_VALUE;
		for (AbstractClientPlayerEntity other : client.world.getPlayers()) {
			if (other != me) best = Math.min(best, other.squaredDistanceTo(me));
		}
		return best == Double.MAX_VALUE ? -1 : (int) Math.round(Math.sqrt(best));
	}

	/** Why the plan can't go right now, or null. */
	static Text problem() {
		MinecraftClient client = MinecraftClient.getInstance();
		ClientPlayerEntity p = client.player;
		if (p == null) return Text.empty();
		List<BoxGrab.Request> plan = buildRequests();
		boolean anyBox = plan.stream().anyMatch(r -> !r.loose());
		if (client.interactionManager != null && (!client.interactionManager.getCurrentGameMode().isSurvivalLike()
				|| client.interactionManager.getCurrentGameMode().isBlockBreakingRestricted()) && anyBox) {
			return Text.translatable("hoardeye.picker.survival_only");
		}
		if (!p.currentScreenHandler.getCursorStack().isEmpty()) return Text.translatable("hoardeye.picker.cursor");
		if (!cursor.isEmpty()) return Text.translatable("hoardeye.picker.holding");
		if (anyBox && !hasSpot) return Text.translatable("hoardeye.grab.why." + BoxPlace.why().name().toLowerCase(Locale.ROOT));
		ItemStack[] start = undressed(true);
		String sim = start == null ? "hoardeye.picker.no_room" : BoxSim.simulate(start, plan);
		if (sim != null) return Text.translatable(sim);
		if (anyBox && ModConfig.INSTANCE.boxPickerGuard) {
			int near = nearestPlayerDistance(client);
			if (near >= 0 && near <= GUARD_RADIUS) return Text.translatable("hoardeye.picker.guard", near);
		}
		return null;
	}

	/** Everyone close enough to see, nearest first. */
	private static List<String> nearbyPlayers(MinecraftClient client) {
		ClientPlayerEntity me = client.player;
		List<AbstractClientPlayerEntity> others = new ArrayList<>(client.world.getPlayers());
		others.remove(me);
		others.sort(Comparator.comparingDouble(o -> o.squaredDistanceTo(me)));
		List<String> out = new ArrayList<>();
		for (AbstractClientPlayerEntity other : others) {
			out.add(other.getName().getString() + " " + Math.round(Math.sqrt(other.squaredDistanceTo(me))) + "m");
		}
		return out;
	}

	/** The world moves on while you decide: drop what's gone, and keep the numbers true. */
	private static boolean refresh(ClientPlayerEntity p) {
		if (screen == null || p.currentScreenHandler != screen.getScreenHandler()) return false;
		ScreenHandler h = p.currentScreenHandler;
		boolean currentGone = false;
		for (int i = entries.size() - 1; i >= 0; i--) {
			Entry e = entries.get(i);
			if (e.loose) {
				for (int s = 0; s < e.contents.size(); s++) {
					ItemStack now = h.slots.get(s).getStack(), was = e.contents.get(s);
					if (ItemStack.areEqual(now, was)) continue;
					if (e.want[s] == 0 && !e.bundles.containsKey(s) && e.slots.length > s && ItemStack.areEqual(e.slots[s], was)) {
						e.slots[s] = now.copy();
						for (Undo u : undo) if (u.slots().containsKey(e)) u.slots().get(e)[s] = now.copy();
					} else {
						rebuild = true;
					}
					e.want[s] = same(now, was) ? Math.min(e.want[s], now.getCount()) : 0;
					e.contents.set(s, now.copy());
					foundFor = null;
					// What was planned from inside a bundle isn't true any more.
					Entry dropped = e.bundles.remove(s);
					if (dropped != null && dropped == bundleView) bundleView = null;
				}
				continue;
			}
			if (e.slotId >= h.slots.size() || !ItemStack.areEqual(h.slots.get(e.slotId).getStack(), e.box)) {
				if (i == current) currentGone = true;
				if (i == current) bundleView = null;
				entries.remove(i);
				rebuild = true;
				if (i < current) current--;
			}
		}
		if (currentGone) {
			p.sendMessage(Text.translatable("hoardeye.picker.box_changed").formatted(Formatting.YELLOW), true);
			current = Math.max(0, Math.min(current, entries.size() - 1));
			selected = -1;
		}
		if (entries.stream().noneMatch(e -> !e.loose)) return false;
		for (int i = 0; i < live.length; i++) {
			ItemStack now = p.getInventory().getStack(i);
			if (ItemStack.areEqual(now, live[i])) continue;
			// Something you picked up, or a tool wearing: it only shows, unless it's in a slot you'd planned something for.
			if (virtualInv.length == YOURS && ItemStack.areEqual(virtualInv[i], live[i])) {
				virtualInv[i] = now.copy();
				for (Undo u : undo) if (ItemStack.areEqual(u.inv()[i], live[i])) u.inv()[i] = now.copy();
			} else {
				rebuild = true;
			}
			live[i] = now.copy();
		}
		for (Entry e : entries) {
			for (int i = 0; i < e.store.length; i++) e.store[i] = Math.min(e.store[i], p.getInventory().getStack(i).getCount());
		}
		return true;
	}

	// ---- Drawing ----

	public static void render(HandledScreen<?> on, DrawContext context, int mouseX, int mouseY) {
		if (screen != on) return;
		MinecraftClient client = MinecraftClient.getInstance();
		if (client.player == null) {
			close();
			return;
		}
		if (!refresh(client.player)) {
			boolean wasOpen = client.player.currentScreenHandler == on.getScreenHandler();
			cancel();
			if (wasOpen) client.player.sendMessage(Text.translatable("hoardeye.picker.box_changed").formatted(Formatting.YELLOW), true);
			return;
		}
		TextRenderer font = client.textRenderer;
		long began = System.nanoTime();
		sync();
		findAll();
		context.createNewRootLayer();
		layout(on.width, on.height);
		context.fill(0, 0, on.width, on.height, 0x90000000);
		context.getMatrices().pushMatrix();
		context.getMatrices().scale(fit, fit);
		// Straight from the mouse: at a smaller scale than the GUI's, its whole numbers are too coarse.
		int realX = (int) mouseX(client), realY = (int) mouseY(client);
		if (System.currentTimeMillis() >= checkAt) checkSpot(client);
		if (draggingSpeed) setSpeedFromMouse(realX);
		if (draggingBar) setScrollFromMouse(mouseY(client));
		if (!typed.isEmpty() && System.currentTimeMillis() - typedAt > TYPE_WINDOW_MS) typed = "";

		hits.clear();
		if (shiftPainting) shiftPaint(realX, realY);
		int inBundle = confirming ? -1 : bundleCellAt(realX, realY);
		paintOver(inBundle);
		// Everything behind a box on top is only there to be seen.
		mouseX = confirming ? -9999 : realX;
		mouseY = confirming ? -9999 : realY;
		Cell hovered = cellAt(mouseX, mouseY);

		drawField(context, font, "SEARCH", gridX, top, gridW, focus == Focus.SEARCH, search, tr("search"));
		drawCards(context, font, hovered, mouseX, mouseY);
		drawSide(client, context, font, hovered, mouseX, mouseY);
		if (bundleView != null) drawBundle(context, font, inBundle, mouseX, mouseY);

		if (confirming) {
			hits.clear();
			drawConfirm(client, context, font, realX, realY);
		} else if (!cursor.isEmpty()) {
			context.createNewRootLayer();
			context.drawItem(cursor, realX - 8, realY - 8);
			context.drawStackOverlay(font, cursor, realX - 8, realY - 8);
		}
		context.getMatrices().popMatrix();
		// At the GUI's own scale, which is what keeps a tooltip on the screen.
		if (!confirming && cursor.isEmpty()) drawTooltips(client, context, font, (int) (mouseX * fit), (int) (mouseY * fit), hovered, inBundle, tabAt(mouseX, mouseY));
		testFrames++;
		testDrawTime += System.nanoTime() - began;
	}

	private static double mouseX(MinecraftClient client) {
		return client.mouse.getScaledX(client.getWindow()) / fit;
	}

	private static double mouseY(MinecraftClient client) {
		return client.mouse.getScaledY(client.getWindow()) / fit;
	}

	private static Cell mouseCell() {
		MinecraftClient client = MinecraftClient.getInstance();
		return cellAt(mouseX(client), mouseY(client));
	}

	private static void panel(DrawContext context, int x, int y, int w, int h) {
		context.fill(x, y, x + w, y + h, BG);
		context.drawStrokedRectangle(x, y, w, h, EDGE);
	}

	private static void button(DrawContext context, TextRenderer font, String id, int x, int y, int w, int h, String label, boolean enabled, boolean primary, int mouseX, int mouseY) {
		hits.add(new Hit(id, x, y, w, h));
		boolean hover = mouseX >= x && mouseX < x + w && mouseY >= y && mouseY < y + h;
		int bg, edge, color;
		if (primary) {
			bg = enabled ? (hover ? 0xFF1E8FB0 : 0xFF14708C) : 0xFF23232E;
			edge = enabled ? EDGE : 0xFF44444F;
			color = enabled ? 0xFFFFFFFF : 0xFF777780;
		} else {
			bg = hover && enabled ? 0xFF3C3C50 : 0xFF2A2A38;
			edge = 0xFF55555F;
			color = enabled ? TEXT : 0xFF777780;
		}
		context.fill(x, y, x + w, y + h, bg);
		context.drawStrokedRectangle(x, y, w, h, edge);
		String fitted = font.trimToWidth(label, w - 2);
		context.drawCenteredTextWithShadow(font, fitted, x + w / 2, y + (h - 8) / 2, color);
	}

	private static String tr(String key, Object... args) {
		return Text.translatable("hoardeye.picker." + key, args).getString();
	}

	/** The number on the end of a card's own buttons, like ALL3; -1 for any other. */
	private static int numberOf(String id) {
		int at = id.length();
		while (at > 0 && Character.isDigit(id.charAt(at - 1))) at--;
		return at == id.length() ? -1 : Integer.parseInt(id.substring(at));
	}

	private static void drawCards(DrawContext context, TextRenderer font, Cell hovered, int mouseX, int mouseY) {
		boolean over = overGrid(mouseX, mouseY);
		int firstHit = hits.size();
		context.enableScissor(gridX - 1, gridY, gridX + gridW + 1, gridY + gridH);
		beginCards(context);
		// What the search doesn't find is dimmed in one go at the end: a layer for each slot would be slow.
		List<int[]> dim = new ArrayList<>();
		int overX = over ? (int) Math.floor(cardsX(mouseX)) : -9999, overY = over ? (int) Math.floor(cardsY(mouseY)) : -9999;
		for (int n = 0; n < entries.size(); n++) {
			Entry e = entries.get(n);
			int x = cardX(e), y = cardY(e), h = e.height();
			if (y + h <= 0 || y > viewH) continue;
			boolean on = n == current;
			context.fill(x, y, x + CARD_W, y + h, BG);
			context.fill(x + 1, y + 1, x + CARD_W - 1, y + CARD_HEAD - 1, on ? 0xFF2F3A4A : SECTION);
			context.drawStrokedRectangle(x, y, CARD_W, h, on ? EDGE : 0xFF44444F);
			hits.add(new Hit("TAB" + n, x, y, CARD_W, CARD_HEAD));
			int sortW = font.getWidth(tr("tidy")) + 6, allW = font.getWidth(tr("all")) + 6, right = x + CARD_W - 2;
			button(context, font, "TIDY" + n, right - sortW, y + 2, sortW, 10, (e.tidy ? "§b" : "") + tr("tidy"), true, false, overX, overY);
			button(context, font, "ALL" + n, right - sortW - allW - 1, y + 2, allW, 10, tr("all"), true, false, overX, overY);
			int textX = x + 4, room = right - sortW - allW - 5 - textX;
			if (!e.loose) {
				context.getMatrices().pushMatrix();
				context.getMatrices().translate(x + 3, y + 2);
				context.getMatrices().scale(0.56f, 0.56f);
				context.drawItem(e.box, 0, 0);
				context.getMatrices().popMatrix();
				textX += 10;
				room -= 10;
			}
			String name = e.loose ? tr("in_container") : e.box.getName().getString() + (e.inInventory ? tr("on_you") : "");
			context.drawTextWithShadow(font, font.trimToWidth(name, room), textX, y + 3, e.planned() ? 0xFF80E8FF : on ? TEXT : MUTED);
			for (int i = 0; i < e.contents.size(); i++) {
				int cx = cellX(e, i), cy = cellY(e, i);
				if (cy + CELL <= 0 || cy > viewH) continue;
				boolean typing = on && i == selected && !selectedIsInventory && !typed.isEmpty() && bundleView == null;
				Entry inner = e.bundles.get(i);
				String count = inner != null && inner.picked() > 0 ? "§b" + inner.picked() : null;
				drawSlot(context, font, e.slots[i], count, count != null || !ItemStack.areEqual(e.slots[i], e.contents.get(i)), hovered != null && hovered.box == e && hovered.i == i, cx, cy, CELL - 1, typing);
				if (!search.isEmpty() && !e.slots[i].isEmpty() && !matches(e.slots[i])) dim.add(new int[]{cx, cy, CELL - 1});
			}
		}
		if (!dim.isEmpty()) {
			context.createNewRootLayer();
			for (int[] d : dim) context.fill(d[0], d[1], d[0] + d[2], d[1] + d[2], DIM);
		}
		context.getMatrices().popMatrix();
		context.disableScissor();
		placeHits(firstHit);
		if (maxScroll > 0) {
			int x = gridX + gridW + 2, knob = knobH(), at = gridY + (gridH - knob) * scrollY / maxScroll;
			boolean on = draggingBar || mouseX >= x && mouseX < x + BAR_W - 1 && mouseY >= gridY && mouseY < gridY + gridH;
			context.fill(x, gridY, x + BAR_W - 2, gridY + gridH, SECTION);
			context.fill(x, at, x + BAR_W - 2, at + knob, on ? 0xFFFFFFFF : EDGE);
			hits.add(new Hit("BAR", x, gridY, BAR_W - 1, gridH));
		}
	}

	private static void beginCards(DrawContext context) {
		context.getMatrices().pushMatrix();
		context.getMatrices().translate(gridX, gridY);
		context.getMatrices().scale(zoom, zoom);
	}

	/** Buttons drawn among the cards, from there on: to the panel's coordinates, and only as much of them as shows. */
	private static void placeHits(int from) {
		List<Hit> drawn = new ArrayList<>(hits.subList(from, hits.size()));
		hits.subList(from, hits.size()).clear();
		for (Hit h : drawn) {
			int x = gridX + Math.round(h.x * zoom), y = gridY + Math.round(h.y * zoom);
			int right = Math.min(gridX + gridW, gridX + Math.round((h.x + h.w) * zoom)), bottom = Math.min(gridY + gridH, gridY + Math.round((h.y + h.h) * zoom));
			y = Math.max(gridY, y);
			if (right > x && bottom > y) hits.add(new Hit(h.id, x, y, right - x, bottom - y));
		}
	}

	/** What's in a bundle, over the boxes until you go back. */
	private static void drawBundle(DrawContext context, TextRenderer font, int hovered, int mouseX, int mouseY) {
		context.createNewRootLayer();
		context.fill(gridX - 1, gridY, gridX + gridW + 1, gridY + gridH, 0xA0000000);
		int firstHit = hits.size();
		boolean over = overGrid(mouseX, mouseY);
		mouseX = over ? (int) Math.floor(cardsX(mouseX)) : -9999;
		mouseY = over ? (int) Math.floor(cardsY(mouseY)) : -9999;
		beginCards(context);
		int x = bundleX(), y = bundleY();
		panel(context, x, y, CARD_W, bundleRows() * CELL + 20);
		button(context, font, "BACK", x + 3, y + 3, 30, 12, tr("back"), true, false, mouseX, mouseY);
		int w = font.getWidth(tr("whole_bundle")) + 8;
		button(context, font, "WHOLE", x + 35, y + 3, w, 12, tr("whole_bundle"), true, false, mouseX, mouseY);
		context.drawTextWithShadow(font, font.trimToWidth(top().contents.get(bundleSlot).getName().getString(), CARD_W - w - 42), x + w + 39, y + 5, TITLE);
		for (int i = 0; i < bundleView.contents.size(); i++) {
			ItemStack stack = bundleView.contents.get(i);
			int want = bundleView.want[i];
			drawSlot(context, font, stack, want > 0 && want != stack.getCount() ? "§b" + want : null, want > 0, i == hovered, bundleCellX(i), bundleCellY(i), CELL - 1, i == selected && !selectedIsInventory);
		}
		context.getMatrices().popMatrix();
		placeHits(firstHit);
	}

	/** You, and everything you can do: always there, always in the same place. */
	private static void drawSide(MinecraftClient client, DrawContext context, TextRenderer font, Cell hovered, int mouseX, int mouseY) {
		panel(context, side, top, SIDE_W, bodyH);
		int x = side + SIDE_PAD, w = SIDE_IN;
		List<int[]> dim = new ArrayList<>();
		for (int i = 0; i < YOURS; i++) {
			boolean typing = i == selected && selectedIsInventory && !typed.isEmpty(), over = hovered != null && hovered.box == null && hovered.i == i;
			drawSlot(context, font, virtualInv[i], null, !ItemStack.areEqual(virtualInv[i], live[i]), over, invX(i), invY(i), INV_CELL - 1, typing);
			if (i >= MAIN && virtualInv[i].isEmpty()) context.drawGuiTexture(RenderPipelines.GUI_TEXTURED, EMPTY_GEAR[i - MAIN], invX(i) + 1, invY(i) + 1, 16, 16);
			if (!search.isEmpty() && !virtualInv[i].isEmpty() && !matches(virtualInv[i])) dim.add(new int[]{invX(i), invY(i)});
		}
		int free = 0;
		for (int i = 0; i < MAIN; i++) if (virtualInv[i].isEmpty()) free++;
		context.drawTextWithShadow(font, tr("free", free), x + 5 * INV_CELL + 10, top + 10, free == 0 ? WARN : MUTED);
		if (!dim.isEmpty()) {
			context.createNewRootLayer();
			for (int[] d : dim) context.fill(d[0], d[1], d[0] + INV_CELL - 1, d[1] + INV_CELL - 1, DIM);
		}

		String into = top().loose ? tr("in_container") : top().box.getName().getString();
		context.drawTextWithShadow(font, font.trimToWidth(tr("into", into), w), x, top + 110, MUTED);
		int fourth = (w - 6) / 4, y = top + 121;
		button(context, font, "NONE", x, y, fourth, 13, tr("none"), true, false, mouseX, mouseY);
		button(context, font, "TOPUP", x + fourth + 2, y, fourth, 13, tr("topup"), true, false, mouseX, mouseY);
		button(context, font, "MATCH", x + (fourth + 2) * 2, y, fourth, 13, tr("match"), true, false, mouseX, mouseY);
		button(context, font, "STOREALL", x + (fourth + 2) * 3, y, fourth, 13, tr("storeall"), true, false, mouseX, mouseY);

		context.drawTextWithShadow(font, tr("kits"), x, top + 140, MUTED);
		if (focus == Focus.KIT_NAME) drawField(context, font, "KITFIELD", x + 24, top + 137, w - 24, true, kitName, tr("kit_name"));
		else button(context, font, "SAVE", x + w - 34, top + 137, 34, 12, tr("save"), planHasPicks(), false, mouseX, mouseY);
		drawKitChips(context, font, x, top + 151, w, mouseX, mouseY);

		drawPlan(context, font, x, top + PLAN_Y, w, bodyH - PLAN_Y - FOOT_H);
		drawFoot(client, context, font, x, top + bodyH - FOOT_H, w, hovered, mouseX, mouseY);
	}

	private static final Identifier[] EMPTY_GEAR = {Identifier.ofVanilla("container/slot/boots"), Identifier.ofVanilla("container/slot/leggings"),
			Identifier.ofVanilla("container/slot/chestplate"), Identifier.ofVanilla("container/slot/helmet"), Identifier.ofVanilla("container/slot/shield")};

	/** What Confirm will do, kept up to date as you go. */
	private static void drawPlan(DrawContext context, TextRenderer font, int x, int y, int w, int h) {
		context.fill(x, y, x + w, y + h - 2, SECTION);
		context.drawTextWithShadow(font, font.trimToWidth(hasPlan() ? goLabel() : tr("no_changes"), w - 6), x + 3, y + 3, hasPlan() ? TITLE : MUTED);
		List<net.minecraft.text.OrderedText> wrapped = new ArrayList<>();
		for (Text t : planText()) wrapped.addAll(font.wrapLines(t, w - 6));
		int room = (h - 16) / 10;
		planLines = wrapped.size();
		planOffset = Math.max(0, Math.min(planOffset, planLines - room));
		boolean more = planLines - planOffset > room;
		for (int n = 0; n < Math.min(room, planLines - planOffset); n++) {
			if (more && n == room - 1) context.drawTextWithShadow(font, tr("confirm_more", planLines - planOffset - n), x + 3, y + 14 + n * 10, MUTED);
			else context.drawTextWithShadow(font, wrapped.get(planOffset + n), x + 3, y + 14 + n * 10, TEXT);
		}
	}

	private static void drawFoot(MinecraftClient client, DrawContext context, TextRenderer font, int x, int y, int w, Cell hovered, int mouseX, int mouseY) {
		ModConfig c = ModConfig.INSTANCE;
		boolean instant = c.boxPickerInstant;
		String speed = instant ? tr("speed_instant") : tr("speed", String.format(Locale.ROOT, "%.2g", c.boxPickerSpeed / 100.0));
		context.drawTextWithShadow(font, font.trimToWidth(speed, w), x, y, instant ? WARN : MUTED);
		hits.add(new Hit("SPEED", x, y + 9, w, 8));
		context.fill(x, y + 12, x + w, y + 14, 0xFF44444F);
		int knob = x + (int) Math.round((c.boxPickerSpeed - 50) / 450.0 * (w - 4));
		context.fill(knob, y + 10, knob + 4, y + 16, instant ? 0xFF777780 : EDGE);
		int third = (w - 4) / 3;
		button(context, font, "INSTANT", x, y + 20, third, 13, (instant ? "§e" : "") + tr("instant"), true, false, mouseX, mouseY);
		button(context, font, "GUARD", x + third + 2, y + 20, third, 13, (c.boxPickerGuard ? "§a" : "") + tr("guard_btn"), true, false, mouseX, mouseY);
		button(context, font, "ASK", x + (third + 2) * 2, y + 20, third, 13, (c.boxPickerAskFirst ? "§a" : "") + tr("ask"), true, false, mouseX, mouseY);
		List<String> near = nearbyPlayers(client);
		String players = near.isEmpty() ? tr("nobody") : tr("players", near.size(), String.join(", ", near));
		context.drawTextWithShadow(font, font.trimToWidth(players, w), x, y + 37, near.isEmpty() ? MUTED : WARN);
		if (canGo()) context.drawTextWithShadow(font, font.trimToWidth(eta(client), w), x, y + 48, GOOD);
		drawHint(context, font, x, y + (canGo() ? 59 : 53), w, hovered, hitAt(mouseX, mouseY));
		int by = y + FOOT_H - BUTTON_H - 5;
		button(context, font, "CANCEL", x, by, 42, BUTTON_H, tr("cancel"), true, false, mouseX, mouseY);
		button(context, font, "UNDO", x + 44, by, 34, BUTTON_H, tr("undo"), !undo.isEmpty(), false, mouseX, mouseY);
		button(context, font, "TAKE", x + 80, by, w - 80, BUTTON_H, tr("confirm_go"), canGo(), true, mouseX, mouseY);
	}

	private static String eta(MinecraftClient client) {
		return tr("eta", String.format(Locale.ROOT, "%.1f", BoxGrab.estimateTicks(client.player, buildRequests()) / 20.0));
	}

	private static ItemStack selectedStack() {
		if (selected < 0) return ItemStack.EMPTY;
		if (selectedIsInventory) return inventory().getStack(selected);
		return bundleView == null && selected < top().slots.length && selected < top().contents.size() ? top().contents.get(selected) : selected < entry().contents.size() ? entry().contents.get(selected) : ItemStack.EMPTY;
	}

	private static int selectedAmount() {
		return selectedIsInventory ? top().store[selected] : entry().want[selected];
	}

	private static int selectedMax() {
		return selectedIsInventory ? storable(selected) : selectedStack().getCount();
	}

	private static void addPicks(Entry e, Map<String, ItemStack> got, Map<String, Integer> gotN) {
		for (int i = 0; i < e.want.length; i++) {
			if (e.want[i] <= 0) continue;
			String key = kind(e.contents.get(i));
			got.putIfAbsent(key, e.contents.get(i));
			gotN.merge(key, e.want[i], Integer::sum);
		}
	}

	/** The thing most worth knowing right now: a problem first, then what you're doing, then how. */
	private static void drawHint(DrawContext context, TextRenderer font, int x, int y, int w, Cell hovered, Hit hit) {
		String text;
		int color = MUTED;
		Text problem = problem();
		if (!note.equals(noteSeen)) {
			noteSeen = note;
			noteAt = System.currentTimeMillis();
		}
		if (focus != Focus.NONE) {
			text = tr("hint_typing");
		} else if (!typed.isEmpty() && selected >= 0 && !selectedStack().isEmpty()) {
			text = tr("typing_amount", selectedAmount(), selectedMax(), selectedStack().getName().getString());
			color = 0xFF80E8FF;
		} else if (hit != null && hasHint(hit.id())) {
			text = tr("hint." + hintKey(hit.id()));
		} else if (!note.isEmpty() && (System.currentTimeMillis() - noteAt < 4000 || problem == null)) {
			text = note;
			color = WARN;
		} else if (problem != null && !problem.getString().isEmpty() && hasPlan() && cursor.isEmpty()) {
			text = problem.getString();
			color = BAD;
		} else if (bundleView != null) {
			text = tr("hint_bundle");
		} else if (hovered != null && isFullBundle(grid(hovered)[hovered.i])) {
			text = tr("hint_bundle_cell");
		} else if (hovered != null) {
			text = tr("hint_box");
		} else {
			text = tr("hint");
		}
		List<net.minecraft.text.OrderedText> lines = font.wrapLines(Text.literal(text), w);
		for (int n = 0; n < Math.min(2, lines.size()); n++) context.drawTextWithShadow(font, lines.get(n), x, y + n * 10, color);
	}

	private static String hintKey(String id) {
		String name = numberOf(id) >= 0 ? id.substring(0, id.length() - String.valueOf(numberOf(id)).length()) : id;
		return name.toLowerCase(Locale.ROOT);
	}

	private static boolean hasHint(String id) {
		return List.of("tab", "kit", "all", "none", "tidy", "instant", "guard", "ask", "topup", "match", "storeall", "save", "last", "speed", "take", "cancel", "undo").contains(hintKey(id));
	}

	private static String goLabel() {
		int take = 0, store = 0, sort = 0;
		for (Entry e : entries) {
			take += e.picked();
			store += e.stored();
			sort += e.tidy ? 1 : 0;
		}
		if (take > 0 && store > 0) return tr("go_both", take, store);
		if (take > 0) return take == 1 ? tr("take_one") : tr("take", take);
		if (store > 0) return tr("go_store", store);
		if (sort > 0) return tr("go_sort");
		if (hasPlan()) return tr("go_move");
		return tr("nothing");
	}

	private static boolean canGo() {
		return cursor.isEmpty() && hasPlan() && problem() == null;
	}

	private static boolean hasPlan() {
		return !buildRequests().isEmpty() || !inventoryPins().isEmpty();
	}

	/** The inventory slots that have to end up holding something other than they do now. */
	private static Map<Integer, ItemStack> inventoryPins() {
		Map<Integer, ItemStack> out = new LinkedHashMap<>();
		if (virtualInv.length == 0) return out;
		for (int i : invPins) {
			if (i < MAIN && !ItemStack.areEqual(virtualInv[i], inventory().getStack(i))) out.put(i, virtualInv[i].copy());
		}
		for (int i = MAIN; i < YOURS; i++) if (!ItemStack.areEqual(virtualInv[i], inventory().getStack(i))) out.put(i, virtualInv[i].copy());
		return out;
	}

	private static void drawField(DrawContext context, TextRenderer font, String id, int x, int y, int w, boolean focused, String value, String placeholder) {
		hits.add(new Hit(id, x, y, w, 13));
		context.fill(x, y, x + w, y + 13, SECTION);
		context.drawStrokedRectangle(x, y, w, 13, focused ? EDGE : 0xFF55555F);
		if (value.isEmpty() && !focused) context.drawTextWithShadow(font, font.trimToWidth(placeholder, w - 6), x + 3, y + 3, MUTED);
		else {
			String shown = font.trimToWidth(value, w - 10, true);
			context.drawTextWithShadow(font, shown + (focused && System.currentTimeMillis() / 500 % 2 == 0 ? "_" : ""), x + 3, y + 3, TEXT);
		}
	}

	/** A slot as you've arranged it. Moved things look like themselves, and only a thin outline says it's not done yet. */
	private static void drawSlot(DrawContext context, TextRenderer font, ItemStack stack, String count, boolean changed, boolean hovered, int x, int y, int size, boolean typing) {
		context.fill(x, y, x + size, y + size, changed ? PICKED_BG : hovered && !stack.isEmpty() ? CELL_HOVER : CELL_BG);
		if (typing) context.drawStrokedRectangle(x, y, size, size, TITLE);
		else if (changed) context.drawStrokedRectangle(x, y, size, size, EDGE);
		else if (hovered) context.drawStrokedRectangle(x, y, size, size, 0xFFFFFFFF);
		if (stack.isEmpty()) return;
		context.drawItem(stack, x + 1, y + 1);
		if (count != null) context.drawStackOverlay(font, stack, x + 1, y + 1, count);
		else context.drawStackOverlay(font, stack, x + 1, y + 1);
	}

	/** The box whose card has its title under the mouse, or -1. */
	private static int tabAt(double x, double y) {
		Hit hit = hitAt(x, y);
		return hit != null && hintKey(hit.id()).equals("tab") ? numberOf(hit.id()) : -1;
	}

	private static String listOf(Map<String, ItemStack> kinds, Map<String, Integer> totals) {
		List<String> parts = new ArrayList<>();
		kinds.forEach((key, stack) -> parts.add(totals.get(key) + " " + stack.getName().getString()));
		return String.join(", ", parts);
	}

	/** What's about to happen, box by box, in the order it'll happen. */
	private static List<Text> planText() {
		List<Text> lines = new ArrayList<>();
		for (int i : takeOff()) lines.add(Text.translatable("hoardeye.picker.plan_off", inventory().getStack(i).getName()).formatted(Formatting.LIGHT_PURPLE));
		for (Entry e : entriesInPlanOrder()) {
			lines.add(e.loose ? Text.literal(tr("loose")).formatted(Formatting.WHITE, Formatting.BOLD) : e.box.getName().copy().formatted(Formatting.WHITE, Formatting.BOLD));
			Map<String, ItemStack> got = new LinkedHashMap<>(), put = new LinkedHashMap<>();
			Map<String, Integer> gotN = new LinkedHashMap<>(), putN = new LinkedHashMap<>();
			addPicks(e, got, gotN);
			for (Entry b : e.bundles.values()) addPicks(b, got, gotN);
			for (ItemStack d : depositsOf(e)) {
				put.putIfAbsent(kind(d), d);
				putN.merge(kind(d), d.getCount(), Integer::sum);
			}
			if (!got.isEmpty()) lines.add(Text.translatable("hoardeye.picker.confirm_take", listOf(got, gotN)).formatted(Formatting.GREEN));
			if (!put.isEmpty()) lines.add(Text.translatable("hoardeye.picker.confirm_put", listOf(put, putN)).formatted(Formatting.GOLD));
			if (e.tidy) lines.add(Text.translatable("hoardeye.picker.confirm_sort").formatted(Formatting.AQUA));
			else if (got.isEmpty() && put.isEmpty()) lines.add(Text.translatable("hoardeye.picker.plan_move").formatted(Formatting.AQUA));
		}
		boolean arrange = false;
		for (Map.Entry<Integer, ItemStack> pin : inventoryPins().entrySet()) {
			int i = pin.getKey();
			ItemStack s = pin.getValue();
			if (i < MAIN) arrange = true;
			else if (!s.isEmpty()) lines.add(Text.translatable(i == OFFHAND ? "hoardeye.picker.plan_offhand" : "hoardeye.picker.plan_wear", s.getName()).formatted(Formatting.LIGHT_PURPLE));
			else if (!takeOff().contains(i)) lines.add(Text.translatable("hoardeye.picker.plan_off", inventory().getStack(i).getName()).formatted(Formatting.LIGHT_PURPLE));
		}
		if (arrange) lines.add(Text.translatable("hoardeye.picker.confirm_arrange").formatted(Formatting.AQUA));
		return lines;
	}

	/** Asked for with the Ask button: one more look before it starts. */
	private static void drawConfirm(MinecraftClient client, DrawContext context, TextRenderer font, int mouseX, int mouseY) {
		context.createNewRootLayer();
		int w = 220, h = Math.min(bodyH - 10, 220), screenW = (int) (context.getScaledWindowWidth() / fit), screenH = (int) (context.getScaledWindowHeight() / fit);
		int x = (screenW - w) / 2, y = (screenH - h) / 2, textW = w - 20;
		context.fill(0, 0, screenW + 1, screenH + 1, 0x80000000);
		panel(context, x, y, w, h);
		context.drawTextWithShadow(font, tr("confirm_title"), x + 10, y + 8, TITLE);
		List<Text> lines = planText();
		int buttonY = y + h - BUTTON_H - 8, footY = buttonY - 24, room = (footY - (y + 22)) / 10, line = 0, drawn = 0;
		List<net.minecraft.text.OrderedText> wrapped = new ArrayList<>();
		for (Text t : lines) wrapped.addAll(font.wrapLines(t, textW));
		for (net.minecraft.text.OrderedText t : wrapped) {
			if (line == room - 1 && wrapped.size() > room) {
				context.drawTextWithShadow(font, tr("confirm_more", wrapped.size() - drawn), x + 10, y + 22 + line * 10, MUTED);
				break;
			}
			context.drawTextWithShadow(font, t, x + 10, y + 22 + line * 10, TEXT);
			line++;
			drawn++;
		}
		Text problem = problem();
		// Even Instant waits for the server at every step, so there's always a real estimate to show.
		String time = problem != null ? font.trimToWidth(problem.getString(), textW) : eta(client);
		context.drawTextWithShadow(font, time, x + 10, footY, problem != null ? BAD : GOOD);
		context.drawTextWithShadow(font, font.trimToWidth(tr("confirm_keys"), textW), x + 10, footY + 11, MUTED);
		int half = (w - 24) / 2;
		button(context, font, "CONFIRM_BACK", x + 10, buttonY, half, BUTTON_H, tr("confirm_back"), true, false, mouseX, mouseY);
		button(context, font, "CONFIRM_GO", x + 14 + half, buttonY, half, BUTTON_H, tr("confirm_go"), canGo(), true, mouseX, mouseY);
	}

	/** The entries in the plan, in the order it runs them. */
	private static List<Entry> entriesInPlanOrder() {
		List<Entry> order = new ArrayList<>();
		for (BoxGrab.Request r : buildRequests()) {
			for (Entry e : entries) {
				if ((r.loose() ? e.loose : !e.loose && e.slotId == r.sourceSlot())) order.add(e);
			}
		}
		return order;
	}

	private static void drawKitChips(DrawContext context, TextRenderer font, int x, int y, int w, int mouseX, int mouseY) {
		List<BoxKits.Kit> kits = BoxKits.kits();
		int cx = x, row = 0, skipped = 0;
		if (!BoxKits.last().isEmpty()) {
			int cw = font.getWidth(tr("last")) + 8;
			button(context, font, "LAST", cx, y, cw, 12, tr("last"), true, false, mouseX, mouseY);
			cx += cw + 2;
		}
		if (kits.isEmpty() && BoxKits.last().isEmpty()) {
			context.drawTextWithShadow(font, tr("no_kits"), x, y + 2, MUTED);
			return;
		}
		for (int n = 0; n < kits.size(); n++) {
			if (skipped < kitOffset) {
				skipped++;
				continue;
			}
			String name = font.trimToWidth(kits.get(n).name, 60);
			boolean armed = kits.get(n).name.equals(armedDelete);
			String label = armed ? tr("kit_sure") : name;
			int cw = font.getWidth(label) + 8;
			if (cx + cw > x + w) {
				if (++row > 1) break;
				cx = x;
			}
			button(context, font, "KIT" + n, cx, y + row * 13, cw, 12, (armed ? "§c" : "") + label, true, false, mouseX, mouseY);
			cx += cw + 2;
		}
	}

	private static void drawTooltips(MinecraftClient client, DrawContext context, TextRenderer font, int mouseX, int mouseY, Cell c, int inBundle, int tab) {
		ItemStack stack = ItemStack.EMPTY;
		List<Text> extra = new ArrayList<>();
		if (inBundle >= 0) {
			stack = bundleView.contents.get(inBundle);
			if (bundleView.want[inBundle] > 0) extra.add(Text.translatable("hoardeye.picker.taking", bundleView.want[inBundle], stack.getCount()).formatted(Formatting.AQUA));
			addTotals(extra, stack);
		} else if (c != null) {
			stack = grid(c)[c.i];
			if (BoxGrab.isBox(stack)) {
				if (c.box != null || c.i < MAIN) extra.add(Text.translatable("hoardeye.picker.open_tab").formatted(Formatting.GRAY));
			} else if (!stack.isEmpty()) {
				if (isFullBundle(stack) && c.box != null) extra.add(Text.translatable("hoardeye.picker.hint_bundle_cell").formatted(Formatting.GRAY));
				addTotals(extra, stack);
				if (wornAt(stack) >= 0) extra.add(Text.translatable("hoardeye.picker.key_wear").formatted(Formatting.DARK_GRAY));
				extra.add(Text.translatable("hoardeye.picker.key_offhand", client.options.swapHandsKey.getBoundKeyLocalizedText()).formatted(Formatting.DARK_GRAY));
			}
		}
		if (!stack.isEmpty()) {
			List<Text> lines = new ArrayList<>(Screen.getTooltipFromItem(client, stack));
			lines.addAll(extra);
			context.drawTooltip(font, lines, stack.getTooltipData(), mouseX, mouseY);
			context.drawDeferredElements();
			return;
		}
		if (tab >= 0) {
			Entry e = entries.get(tab);
			List<Text> lines = new ArrayList<>();
			lines.add(e.loose ? Text.literal(tr("loose")) : e.box.getName());
			lines.add(Text.translatable("hoardeye.picker.tab_stacks", (int) Arrays.stream(e.slots).filter(s -> !s.isEmpty()).count(), e.slots.length).formatted(Formatting.GRAY));
			context.drawTooltip(font, lines, Optional.empty(), mouseX, mouseY);
			context.drawDeferredElements();
		}
	}

	/** How much of this you've got, in the boxes and on you: you can't choose an amount well without knowing. */
	private static void addTotals(List<Text> out, ItemStack stack) {
		int inBoxes = 0, onYou = 0;
		for (Entry e : entries) {
			for (ItemStack s : e.contents) {
				if (same(s, stack)) inBoxes += s.getCount();
				BundleContentsComponent c = s.get(DataComponentTypes.BUNDLE_CONTENTS);
				if (c != null) for (ItemStack inside : c.iterate()) if (same(inside, stack)) inBoxes += inside.getCount();
			}
		}
		for (int i = 0; i < YOURS; i++) if (same(inventory().getStack(i), stack)) onYou += inventory().getStack(i).getCount();
		out.add(Text.translatable("hoardeye.picker.totals", inBoxes, onYou).formatted(Formatting.DARK_GRAY));
	}

	// ---- Search ----

	private static boolean matches(ItemStack stack) {
		if (search.isEmpty()) return true;
		if (stack.isEmpty()) return false;
		String key = stack.getItem() + "|" + stack.getComponentChanges().hashCode();
		String text = searchText.computeIfAbsent(key, k -> {
			StringBuilder all = new StringBuilder(id(stack.getItem()));
			for (Text line : Screen.getTooltipFromItem(MinecraftClient.getInstance(), stack)) all.append(' ').append(line.getString());
			// A bundle matches on what's inside it.
			BundleContentsComponent c = stack.get(DataComponentTypes.BUNDLE_CONTENTS);
			if (c != null) for (ItemStack inside : c.iterate()) all.append(' ').append(id(inside.getItem())).append(' ').append(inside.getName().getString());
			return all.toString().toLowerCase(Locale.ROOT);
		});
		for (String word : search.toLowerCase(Locale.ROOT).trim().split("\\s+")) if (!text.contains(word)) return false;
		return true;
	}

	/** How much of what you're looking for is in each box: worked out again only when it could be different. */
	private static void findAll() {
		if (search.equals(foundFor)) return;
		foundFor = search;
		for (Entry e : entries) {
			e.found = 0;
			for (ItemStack s : e.contents) if (!s.isEmpty() && matches(s)) e.found++;
		}
	}

	// ---- Changing the plan ----

	private static void paintOver(int index) {
		if (!painting || bundleView == null) return;
		if (index >= 0 && index != lastPainted && !entry().contents.get(index).isEmpty() && matches(entry().contents.get(index))) {
			entry().want[index] = paintOn ? entry().contents.get(index).getCount() : 0;
			lastPainted = index;
		}
	}

	static int testBundleWant(int i) {
		return bundleView == null ? -1 : bundleView.want[i];
	}

	static boolean testInBundle() {
		return bundleView != null;
	}

	private static void select(int index, boolean inventorySide) {
		selected = index;
		selectedIsInventory = inventorySide;
		typed = "";
		note = "";
	}

	private static void setAll(boolean on) {
		sync();
		Entry e = entry();
		for (int i = 0; i < e.want.length; i++) {
			ItemStack s = e.contents.get(i);
			if (s.isEmpty() || lockedInBox(e, i)) continue;
			// With a search on, "all" means all of what you can see.
			if (on && !matches(s)) continue;
			e.want[i] = on ? s.getCount() : 0;
			e.bundles.remove(i);
		}
		note = "";
		if (on || e == bundleView) return;
		// Clearing leaves the box as it really is. What was on its way from another box stays with you instead.
		Arrays.fill(e.want, 0);
		Arrays.fill(e.store, 0);
		e.bundles.clear();
		e.tidy = false;
		sync();
		if (e.extra.isEmpty() && e.pinsNeeded().isEmpty()) return;
		for (ItemStack x : e.extra) if (insertInto(virtualInv, x.copy(), TO_YOU) > 0) {
			note = tr("no_room");
			return;
		}
		e.slots = copyAll(e.contents.toArray(ItemStack[]::new));
		e.pins.clear();
		derive();
	}

	private static void changeAmount(int delta) {
		if (selected < 0 || selectedStack().isEmpty()) return;
		int value = Math.max(0, Math.min(selectedMax(), selectedAmount() + delta));
		if (selectedIsInventory) top().store[selected] = value;
		else entry().want[selected] = value;
	}

	/** A typed number is how many you want, whatever the stacks: it fills this one, then others of the same item. */
	private static void applyTyped() {
		if (selected < 0 || selectedStack().isEmpty()) return;
		// Put back what the digits so far did, so 100 then Backspace is exactly as if you'd typed 10.
		for (int n = 0; n < entries.size(); n++) {
			System.arraycopy(typedWantBase[n], 0, entries.get(n).want, 0, typedWantBase[n].length);
			System.arraycopy(typedStoreBase[n], 0, entries.get(n).store, 0, typedStoreBase[n].length);
		}
		long parsed = typed.isEmpty() ? 0 : Math.min(1_000_000, Long.parseLong(typed));
		if (bundleView != null) for (int i = 0; i < bundleView.want.length; i++) if (same(bundleView.contents.get(i), selectedStack())) bundleView.want[i] = 0;
		int left = (int) parsed;
		ItemStack kind = selectedStack();
		if (selectedIsInventory) {
			int take = Math.min(left, storable(selected));
			top().store[selected] = take;
			left -= take;
			for (int i = 0; i < PlayerInventory.MAIN_SIZE && left > 0; i++) {
				if (i == selected || !same(inventory().getStack(i), kind)) continue;
				take = Math.min(left, storable(i));
				top().store[i] = take;
				left -= take;
			}
		} else {
			int take = Math.min(left, kind.getCount());
			entry().want[selected] = take;
			left -= take;
			left = fillFrom(entry(), kind, left, selected);
			for (Entry e : entries) if (e != entry()) left = fillFrom(e, kind, left, -1);
		}
		note = left > 0 && parsed > 0 ? tr("only_have", parsed - left) : "";
	}

	private static int fillFrom(Entry e, ItemStack kind, int left, int skip) {
		for (int i = 0; i < e.want.length && left > 0; i++) {
			if (i == skip || !same(e.contents.get(i), kind)) continue;
			int take = Math.min(left, e.contents.get(i).getCount());
			e.want[i] = take;
			left -= take;
		}
		return left;
	}

	private static void typeDigit(int digit) {
		if (selected < 0 || selectedStack().isEmpty()) return;
		if (typed.isEmpty()) {
			typedWantBase = new int[entries.size()][];
			typedStoreBase = new int[entries.size()][];
			for (int n = 0; n < entries.size(); n++) {
				typedWantBase[n] = entries.get(n).want.clone();
				typedStoreBase[n] = entries.get(n).store.clone();
			}
		}
		if (typed.length() >= 6) return;
		typed += digit;
		typedAt = System.currentTimeMillis();
		applyTyped();
	}

	private static Map<String, Integer> pickTotals() {
		Map<String, Integer> totals = new LinkedHashMap<>();
		for (Entry e : entries) {
			addTotals(e, totals);
			for (Entry b : e.bundles.values()) addTotals(b, totals);
		}
		return totals;
	}

	private static void addTotals(Entry e, Map<String, Integer> totals) {
		for (int i = 0; i < e.want.length; i++) {
			if (e.want[i] > 0) totals.merge(id(e.contents.get(i).getItem()), e.want[i], Integer::sum);
		}
	}

	private static boolean planHasPicks() {
		return !pickTotals().isEmpty();
	}

	/** Sets the plan so you end up carrying these amounts: only what you're short of, loose items first as they risk nothing. */
	private static void applyKit(Map<String, Integer> kit) {
		for (Entry e : entries) {
			Arrays.fill(e.want, 0);
			e.bundles.clear();
		}
		bundleView = null;
		List<String> shortOf = new ArrayList<>();
		for (Map.Entry<String, Integer> item : kit.entrySet()) {
			Identifier itemId = Identifier.tryParse(item.getKey());
			if (itemId == null || !Registries.ITEM.containsId(itemId)) continue;
			Item type = Registries.ITEM.get(itemId);
			int have = 0;
			for (int i = 0; i < YOURS; i++) if (inventory().getStack(i).isOf(type)) have += inventory().getStack(i).getCount();
			int need = item.getValue() - have;
			for (Entry e : entries) {
				for (int i = 0; i < e.want.length && need > 0; i++) {
					if (!e.contents.get(i).isOf(type) || lockedInBox(e, i)) continue;
					int take = Math.min(need, e.contents.get(i).getCount());
					e.want[i] = take;
					need -= take;
				}
			}
			// Then whatever is tucked away inside bundles.
			for (Entry e : entries) {
				for (int i = 0; i < e.want.length && need > 0; i++) {
					if (!isFullBundle(e.contents.get(i))) continue;
					Entry inner = bundleEntry(e, i);
					for (int c = 0; c < inner.want.length && need > 0; c++) {
						if (!inner.contents.get(c).isOf(type)) continue;
						int take = Math.min(need, inner.contents.get(c).getCount());
						inner.want[c] = take;
						need -= take;
					}
					if (inner.picked() == 0) e.bundles.remove(i);
				}
			}
			if (need > 0) shortOf.add(need + " " + new ItemStack(type).getName().getString());
		}
		note = shortOf.isEmpty() ? "" : tr("short", String.join(", ", shortOf));
	}

	/** For each partial stack you carry, whatever would fill it. */
	private static void topUp() {
		List<String> shortOf = new ArrayList<>();
		int added = 0;
		for (int i = 0; i < PlayerInventory.MAIN_SIZE; i++) {
			ItemStack s = virtualInv[i];
			if (s.isEmpty() || s.getCount() >= s.getMaxCount()) continue;
			int need = s.getMaxCount() - s.getCount();
			for (Entry e : entries) {
				for (int c = 0; c < e.want.length && need > 0; c++) {
					if (!same(e.contents.get(c), s)) continue;
					int room = e.contents.get(c).getCount() - e.want[c];
					int take = Math.min(room, need);
					e.want[c] += take;
					need -= take;
					added += take;
				}
			}
		}
		note = added == 0 ? tr("nothing_to_top_up") : "";
	}

	/** Everything you carry outside the hotbar (or including it with Shift) that this box already has some of, or all of it. */
	private static void storeInto(boolean onlyMatching, boolean hotbarToo) {
		sync();
		Entry e = top();
		pushUndo();
		boolean full = false;
		// What's on screen is what goes, so it's right after a Top up or anything else you've done.
		for (int i = hotbarToo ? 0 : 9; i < MAIN; i++) {
			ItemStack s = virtualInv[i];
			if (s.isEmpty() || BoxGrab.isBox(s)) continue;
			if (onlyMatching) {
				boolean has = false;
				for (ItemStack c : e.contents) has |= same(c, s);
				if (!has) continue;
			}
			int left = insertInto(e.slots, s.copy(), upTo(e.slots.length));
			virtualInv[i] = left > 0 ? s.copyWithCount(left) : ItemStack.EMPTY;
			full |= left > 0;
		}
		derive();
		note = full ? tr("no_room_box") : "";
	}

	private static int knobH() {
		return Math.max(16, gridH * viewH / (viewH + maxScroll));
	}

	private static void setScrollFromMouse(double mouseY) {
		if (maxScroll == 0) return;
		double f = (mouseY - gridY - knobH() / 2.0) / (gridH - knobH());
		scrollY = (int) Math.round(Math.max(0, Math.min(1, f)) * maxScroll);
	}

	private static void setSpeedFromMouse(double mouseX) {
		int x = side + SIDE_PAD, w = SIDE_IN;
		double f = Math.max(0, Math.min(1, (mouseX - x) / w));
		ModConfig.INSTANCE.boxPickerSpeed = 50 + (int) Math.round(f * 18) * 25;
	}

	private static void go() {
		if (!canGo()) return;
		if (ModConfig.INSTANCE.boxPickerAskFirst && !confirming) {
			typed = "";
			focus = Focus.NONE;
			confirming = true;
			return;
		}
		MinecraftClient client = MinecraftClient.getInstance();
		List<BoxGrab.Request> plan = buildRequests();
		Map<Integer, ItemStack> pinned = inventoryPins();
		java.util.Set<Integer> off = takeOff();
		BoxKits.setLast(pickTotals());
		ModConfig.save();
		cancel();
		BoxGrab.startQueue(client, plan, pinned, off);
	}

	// ---- Input ----

	private static boolean ours(long window) {
		MinecraftClient client = MinecraftClient.getInstance();
		return screen != null && client.currentScreen == screen && window == client.getWindow().getHandle();
	}

	/** True when the manager took it: everything is, while it's open, so nothing reaches what's behind it. */
	public static boolean rawMouseButton(long window, MouseInput input, int action) {
		if (!ours(window)) return false;
		MinecraftClient client = MinecraftClient.getInstance();
		double x = client.mouse.getScaledX(client.getWindow()) / fit, y = client.mouse.getScaledY(client.getWindow()) / fit;
		if (action == GLFW.GLFW_PRESS) mouseDown(x, y, input.button(), (input.modifiers() & GLFW.GLFW_MOD_SHIFT) != 0, (input.modifiers() & GLFW.GLFW_MOD_CONTROL) != 0);
		else if (action == GLFW.GLFW_RELEASE) mouseUp(x, y);
		return true;
	}

	public static boolean rawMouseScroll(long window, double vertical) {
		if (!ours(window)) return false;
		MinecraftClient client = MinecraftClient.getInstance();
		scroll(client.mouse.getScaledX(client.getWindow()) / fit, client.mouse.getScaledY(client.getWindow()) / fit, vertical, client.isShiftPressed());
		return true;
	}

	public static boolean rawKey(long window, int action, KeyInput input) {
		if (!ours(window)) return false;
		if (action != GLFW.GLFW_RELEASE) key(input, HoardEyeClient.boxKey(), MinecraftClient.getInstance().options.inventoryKey);
		return true;
	}

	private static void mouseDown(double mouseX, double mouseY, int button, boolean shift, boolean ctrl) {
		boolean primary = button == GLFW.GLFW_MOUSE_BUTTON_LEFT;
		Hit hit = hitAt(mouseX, mouseY);
		if (confirming) {
			if (primary && hit != null && hit.id().equals("CONFIRM_GO")) go();
			else if (primary && hit != null && hit.id().equals("CONFIRM_BACK")) confirming = false;
			return;
		}
		if (focus != Focus.NONE && (hit == null || !hit.id().equals(focus == Focus.SEARCH ? "SEARCH" : "KITFIELD"))) {
			focus = Focus.NONE;
		}
		if (hit != null) {
			act(hit.id(), primary, shift, button, mouseX);
			return;
		}
		armedDelete = null;
		if (bundleView != null) {
			int i = bundleCellAt(mouseX, mouseY);
			if (i >= 0) {
				clickBoxCell(i, button, shift, ctrl);
				return;
			}
			closeBundle();
			return;
		}
		Cell c = cellAt(mouseX, mouseY);
		if (c == null) {
			if (!cursor.isEmpty()) returnCursor();
			return;
		}
		if (cursor.isEmpty() && locked(c)) {
			// A box in the grid: click it to go to it.
			for (int n = 0; n < entries.size(); n++) {
				Entry e = entries.get(n);
				if (!e.loose && (c.box != null ? e.slotId == c.i : e.invIndex == c.i)) {
					switchTab(n);
					reveal(e);
				}
			}
			return;
		}
		if (c.box != null) current = entries.indexOf(c.box);
		if (!cursor.isEmpty()) {
			pressX = mouseX;
			pressY = mouseY;
			carrying = false;
			place(c, button);
			return;
		}
		ItemStack here = grid(c)[c.i];
		if (here.isEmpty()) return;
		if (button == GLFW.GLFW_MOUSE_BUTTON_MIDDLE) {
			if (c.box != null && isFullBundle(here) && ItemStack.areEqual(here, c.box.contents.get(c.i))) openBundle(c.i);
			return;
		}
		if (c.box == null && !mayTake(c.i)) {
			note = tr("cursed");
			return;
		}
		if (c.box != null) {
			if (!c.box.contents.get(c.i).isEmpty() && same(c.box.contents.get(c.i), here)) select(c.i, false);
		} else if (ItemStack.areEqual(here, inventory().getStack(c.i))) {
			select(c.i, true);
		}
		note = "";
		pushUndo();
		if (ctrl) {
			ItemStack kind = here.copy();
			ItemStack[] slots = grid(c);
			// What you're wearing only goes if that's what you clicked.
			for (int n = 0; n < (c.box == null && c.i < MAIN ? MAIN : slots.length); n++) if (!slots[n].isEmpty() && same(slots[n], kind)) quickMove(new Cell(c.box, n));
			derive();
			return;
		}
		if (shift) {
			int was = here.getCount();
			quickMove(c);
			if (grid(c)[c.i].getCount() == was) {
				undo.poll();
				note = tr(c.box != null ? "no_room" : "no_room_box");
				return;
			}
			derive();
			shiftPainting = true;
			shiftPaintBox = c.box != null;
			return;
		}
		int amount = button == GLFW.GLFW_MOUSE_BUTTON_RIGHT ? (here.getCount() + 1) / 2 : here.getCount();
		cursor = here.copyWithCount(amount);
		grid(c)[c.i] = here.getCount() > amount ? here.copyWithCount(here.getCount() - amount) : ItemStack.EMPTY;
		carrying = true;
		pressX = mouseX;
		pressY = mouseY;
	}

	/** Inside a bundle: what's in there can't be moved about, only chosen. */
	private static void clickBoxCell(int index, int button, boolean shift, boolean every) {
		Entry e = entry();
		ItemStack stack = e.contents.get(index);
		select(index, false);
		if (button == GLFW.GLFW_MOUSE_BUTTON_LEFT) {
			paintOn = e.want[index] != stack.getCount();
			if (every) {
				for (int i = 0; i < e.want.length; i++) {
					if (same(e.contents.get(i), stack)) e.want[i] = paintOn ? e.contents.get(i).getCount() : 0;
				}
				return;
			}
			e.want[index] = paintOn ? stack.getCount() : 0;
			painting = true;
			lastPainted = index;
		} else if (button == GLFW.GLFW_MOUSE_BUTTON_RIGHT) {
			int half = (stack.getCount() + 1) / 2;
			e.want[index] = e.want[index] == half ? 0 : half;
		} else if (button == GLFW.GLFW_MOUSE_BUTTON_MIDDLE) {
			e.want[index] = Math.min(stack.getCount(), e.want[index] + 1);
		}
	}

	private static void switchTab(int n) {
		if (bundleView != null) closeBundle();
		current = Math.max(0, Math.min(entries.size() - 1, n));
		selected = -1;
		typed = "";
		note = "";
	}

	private static void act(String id, boolean primary, boolean shift, int button, double mouseX) {
		ModConfig c = ModConfig.INSTANCE;
		if (id.startsWith("KIT") && !id.equals("KITFIELD")) {
			BoxKits.Kit kit = BoxKits.kits().get(Integer.parseInt(id.substring(3)));
			if (primary && kit.name.equals(armedDelete)) {
				BoxKits.remove(kit);
				armedDelete = null;
			} else if (!primary) {
				armedDelete = kit.name;
			} else {
				armedDelete = null;
				if (!cursor.isEmpty()) returnCursor();
				applyKit(kit.items);
			}
			return;
		}
		armedDelete = null;
		if (!primary) return;
		int n = numberOf(id);
		if (n >= 0) {
			// One of a card's own buttons. What you're holding stays in your hand if it's only the title.
			if (!hintKey(id).equals("tab") && !cursor.isEmpty()) returnCursor();
			if (n != current || bundleView != null) switchTab(n);
			if (hintKey(id).equals("all")) setAll(!allTaken(top()));
			if (hintKey(id).equals("tidy")) top().tidy = !top().tidy;
			return;
		}
		// These work on the numbers, so nothing can be left in mid-air.
		if (!cursor.isEmpty() && List.of("NONE", "LAST", "TOPUP", "MATCH", "STOREALL").contains(id)) returnCursor();
		if (bundleView != null && List.of("LAST", "TOPUP", "MATCH", "STOREALL").contains(id)) closeBundle();
		switch (id) {
			case "NONE" -> setAll(false);
			case "CANCEL" -> cancel();
			case "UNDO" -> stepBack();
			case "TAKE" -> go();
			case "SEARCH" -> focus = Focus.SEARCH;
			case "KITFIELD" -> focus = Focus.KIT_NAME;
			case "SAVE" -> {
				if (planHasPicks()) {
					kitName = "";
					focus = Focus.KIT_NAME;
				}
			}
			case "LAST" -> applyKit(BoxKits.last());
			case "TOPUP" -> topUp();
			case "MATCH" -> storeInto(true, shift);
			case "STOREALL" -> storeInto(false, shift);
			case "BACK" -> closeBundle();
			case "WHOLE" -> {
				int slot = bundleSlot;
				top().bundles.remove(slot);
				bundleView = null;
				top().want[slot] = top().contents.get(slot).getCount();
				select(-1, false);
			}
			case "ASK" -> c.boxPickerAskFirst = !c.boxPickerAskFirst;
			case "INSTANT" -> c.boxPickerInstant = !c.boxPickerInstant;
			case "GUARD" -> c.boxPickerGuard = !c.boxPickerGuard;
			case "BAR" -> draggingBar = true;
			case "SPEED" -> {
				draggingSpeed = true;
				setSpeedFromMouse(mouseX);
			}
			default -> {}
		}
	}

	/** Whether there's nothing left to take from here: then the All button gives it all back. */
	private static boolean allTaken(Entry e) {
		boolean any = false;
		for (int i = 0; i < e.want.length; i++) {
			ItemStack s = e.contents.get(i);
			if (s.isEmpty() || lockedInBox(e, i) || !matches(s)) continue;
			any = true;
			if (e.want[i] < s.getCount()) return false;
		}
		return any;
	}

	public static void mouseUp(double x, double y) {
		// Let go before the next frame was drawn: the slot it ended on still counts.
		if (shiftPainting) shiftPaint(x, y);
		shiftPainting = false;
		if (carrying) {
			carrying = false;
			// Moved away with the button down: that's a drag, so it comes down here. Otherwise it stays on the mouse, as in any chest.
			if (Math.hypot(x - pressX, y - pressY) > DRAG_START && !cursor.isEmpty()) dropHere(x, y);
		}
		painting = false;
		draggingSpeed = draggingBar = false;
		lastPainted = -1;
	}

	private static void dropHere(double x, double y) {
		int tab = tabAt(x, y);
		if (tab >= 0) {
			switchTab(tab);
			if (insertInto(top().slots, cursor.copy(), upTo(top().slots.length)) > 0) {
				returnCursor();
				note = tr("no_room_box");
				return;
			}
			cursor = ItemStack.EMPTY;
			derive();
			return;
		}
		Cell c = cellAt(x, y);
		if (c == null) {
			returnCursor();
			return;
		}
		if (c.box != null) current = entries.indexOf(c.box);
		place(c, GLFW.GLFW_MOUSE_BUTTON_LEFT);
	}

	/** Scrolling over a stack changes how many; hold Shift to move in tens. Anywhere else over the boxes, it moves them. */
	public static void scroll(double x, double y, double amount, boolean shift) {
		if (amount == 0 || confirming) return;
		int direction = amount > 0 ? 1 : -1, step = (shift ? 10 : 1) * direction;
		if (x >= side && x < side + SIDE_W && y >= top + 137) {
			if (y < top + PLAN_Y) kitOffset = Math.max(0, Math.min(Math.max(0, BoxKits.kits().size() - 1), kitOffset - direction));
			else if (y < top + bodyH - FOOT_H) planOffset = Math.max(0, planOffset - direction);
			return;
		}
		if (bundleView != null) {
			int i = bundleCellAt(x, y);
			if (i < 0) return;
			select(i, false);
			changeAmount(step);
			return;
		}
		Cell c = cellAt(x, y);
		if (cursor.isEmpty() && pointAt(c)) changeAmount(step);
		else if (overGrid(x, y)) scrollY = Math.max(0, Math.min(maxScroll, scrollY - direction * CELL * 2));
	}

	/** Makes this the stack that amounts are about, if it's one they can be about. */
	private static boolean pointAt(Cell c) {
		if (c == null) return false;
		if (c.box == null) {
			if (storable(c.i) <= 0) return false;
		} else {
			ItemStack s = c.box.contents.get(c.i);
			if (s.isEmpty() || lockedInBox(c.box, c.i) || isFullBundle(s)) return false;
			current = entries.indexOf(c.box);
		}
		select(c.i, c.box == null);
		return true;
	}

	public static void key(KeyInput key, KeyBinding pickKey, KeyBinding inventoryKey) {
		int code = key.key();
		boolean ctrl = (key.modifiers() & GLFW.GLFW_MOD_CONTROL) != 0, shift = (key.modifiers() & GLFW.GLFW_MOD_SHIFT) != 0;
		if (confirming) {
			if (key.isEnter() || code == GLFW.GLFW_KEY_KP_ENTER) go();
			else if (key.isEscape() || pickKey.matchesKey(key) || inventoryKey.matchesKey(key)) confirming = false;
			return;
		}
		if (focus != Focus.NONE) {
			keyInField(key, code, ctrl);
			return;
		}
		if (key.isEscape()) {
			if (!cursor.isEmpty()) {
				returnCursor();
				return;
			}
			if (bundleView != null) {
				closeBundle();
				return;
			}
			if (!search.isEmpty()) {
				search = "";
				return;
			}
			close();
			return;
		}
		if (pickKey.matchesKey(key) || inventoryKey.matchesKey(key)) {
			close();
		} else if (key.isEnter() || code == GLFW.GLFW_KEY_KP_ENTER) {
			// The first Enter finishes the number you were typing; it doesn't set anything off by surprise.
			if (!typed.isEmpty()) typed = "";
			else go();
		} else if ((ctrl && code == GLFW.GLFW_KEY_F) || code == GLFW.GLFW_KEY_SLASH) {
			focus = Focus.SEARCH;
		} else if (ctrl && code == GLFW.GLFW_KEY_Z) {
			stepBack();
		} else if (code == GLFW.GLFW_KEY_TAB) {
			switchTab((current + (shift ? entries.size() - 1 : 1)) % entries.size());
			reveal(top());
		} else if (code == GLFW.GLFW_KEY_PAGE_UP || code == GLFW.GLFW_KEY_PAGE_DOWN) {
			scrollY = Math.max(0, Math.min(maxScroll, scrollY + (code == GLFW.GLFW_KEY_PAGE_UP ? -viewH : viewH)));
		} else if (MinecraftClient.getInstance().options.swapHandsKey.matchesKey(key)) {
			wear(true);
		} else if (code == GLFW.GLFW_KEY_W) {
			wear(false);
		} else if (code == GLFW.GLFW_KEY_A || code == GLFW.GLFW_KEY_N) {
			if (!cursor.isEmpty()) returnCursor();
			setAll(code == GLFW.GLFW_KEY_A);
		} else if (code == GLFW.GLFW_KEY_T) {
			top().tidy = !top().tidy;
		} else if (code >= GLFW.GLFW_KEY_0 && code <= GLFW.GLFW_KEY_9) {
			hoverSelect();
			typeDigit(code - GLFW.GLFW_KEY_0);
		} else if (code >= GLFW.GLFW_KEY_KP_0 && code <= GLFW.GLFW_KEY_KP_9) {
			hoverSelect();
			typeDigit(code - GLFW.GLFW_KEY_KP_0);
		} else if (code == GLFW.GLFW_KEY_BACKSPACE && !typed.isEmpty()) {
			typed = typed.substring(0, typed.length() - 1);
			typedAt = System.currentTimeMillis();
			applyTyped();
		}
	}

	/** Typing a number goes to whatever's under the mouse, unless you're already typing one. */
	private static void hoverSelect() {
		if (!typed.isEmpty()) return;
		if (!cursor.isEmpty()) returnCursor();
		MinecraftClient client = MinecraftClient.getInstance();
		if (bundleView != null) {
			int i = bundleCellAt(mouseX(client), mouseY(client));
			if (i >= 0) select(i, false);
		} else if (!pointAt(cellAt(mouseX(client), mouseY(client)))) {
			selected = -1;
		}
	}

	private static void keyInField(KeyInput key, int code, boolean ctrl) {
		String value = focus == Focus.SEARCH ? search : kitName;
		if (key.isEscape()) {
			if (focus == Focus.SEARCH) {
				search = "";
			}
			focus = Focus.NONE;
			return;
		}
		if (key.isEnter() || code == GLFW.GLFW_KEY_KP_ENTER) {
			if (focus == Focus.KIT_NAME && !kitName.isBlank()) BoxKits.add(kitName.trim(), pickTotals());
			focus = Focus.NONE;
			return;
		}
		if (code == GLFW.GLFW_KEY_BACKSPACE && !value.isEmpty()) {
			value = ctrl ? "" : value.substring(0, value.length() - 1);
		}
		if (focus == Focus.SEARCH) search = value;
		else kitName = value;
	}

	/** A character typed. True if one of the text boxes here took it. */
	public static boolean typeChar(String text) {
		if (screen == null || focus == Focus.NONE) return screen != null;
		if (focus == Focus.SEARCH && search.length() < 40) search += text;
		if (focus == Focus.KIT_NAME && kitName.length() < 24) kitName += text;
		return true;
	}

	// ---- For the self-test ----

	static boolean testConfirming() {
		return confirming;
	}

	static ItemStack testInvSlot(int i) {
		return virtualInv[i];
	}

	static ItemStack testBoxSlot(int i) {
		return top().slots[i];
	}

	static ItemStack testCursor() {
		return cursor;
	}

	static int[] testCell(int i) {
		return bundleView != null ? cardPixel(bundleCellX(i) + CELL / 2, bundleCellY(i) + CELL / 2) : testCellIn(current, i);
	}

	static int[] testCellIn(int n, int i) {
		return cardPixel(cellX(entries.get(n), i) + CELL / 2, cellY(entries.get(n), i) + CELL / 2);
	}

	static int[] testInv(int i) {
		return pixel(invX(i) + INV_CELL / 2, invY(i) + INV_CELL / 2);
	}

	/** What the mouse holds and points at, for finding out why a drag came to nothing. */
	static String testState() {
		MinecraftClient client = MinecraftClient.getInstance();
		Cell c = mouseCell();
		return "open " + isOpen() + ", holding " + cursor + ", carrying " + carrying + ", mouse " + (int) client.mouse.getX() + "," + (int) client.mouse.getY()
				+ " over " + (c == null ? "nothing" : (c.box == null ? "you " : "card " + entries.indexOf(c.box) + " slot ") + c.i + " with " + grid(c)[c.i])
				+ ", current " + current + ", undo " + undo.size() + ", rebuilt " + testRebuilds + ", note '" + note + "'";
	}

	/** How often everything had to be worked out afresh, and why the last time. */
	static String testRebuilds = "";
	private static int rebuilds;

	private static int[] cardPixel(int x, int y) {
		return new int[]{(int) ((gridX + x * zoom) * fit), (int) ((gridY + y * zoom) * fit)};
	}

	/** How large a slot in a box is, in the window's own pixels. */
	static float testSlotPixels() {
		return CELL * zoom * fit * MinecraftClient.getInstance().getWindow().getScaleFactor();
	}

	/** How much of the room beside the panel the cards take up, the wider way: 1 is all of it. */
	static float testFilled() {
		int tall = 0;
		for (Entry e : entries) tall = Math.max(tall, e.y + e.height());
		return Math.max(gridW * fit / (screen.width - (SIDE_W + GAP * 3) * fit), tall * zoom * fit / (screen.height - (GAP * 2 + SEARCH_H) * fit));
	}

	static boolean testScrolls() {
		return maxScroll > 0;
	}

	static boolean testShown(int n) {
		Entry e = entries.get(n);
		return cardY(e) >= 0 && cardY(e) + e.height() <= viewH;
	}

	private static int[] pixel(int x, int y) {
		return new int[]{(int) (x * fit), (int) (y * fit)};
	}

	/** Every card in full on screen, none over another or the panel. */
	static boolean testAllShown() {
		if (maxScroll > 0) return false;
		for (Entry a : entries) {
			if (a.y + a.height() > viewH || (a.x + CARD_W) * zoom > gridW + 1) return false;
			for (Entry b : entries) if (a != b && a.x < b.x + CARD_W && b.x < a.x + CARD_W && a.y < b.y + b.height() && b.y < a.y + a.height()) return false;
		}
		return gridX >= 0 && gridX + gridW < side;
	}

	/** Frames drawn so far, and how long they took to put together, in ns. */
	static int testFrames;
	static long testDrawTime;

	static int testTextWidth() {
		return SIDE_IN;
	}

	static float testFit() {
		return fit;
	}

	/** Which card comes first on screen. */
	static int testFirst() {
		for (int n = 0; n < entries.size(); n++) if (entries.get(n).x == 0 && entries.get(n).y == 0) return n;
		return -1;
	}

	/** The whole panel, in real screen pixels. */
	static int[] testPanel() {
		return new int[]{(int) (gridX * fit), (int) (top * fit), (int) ((side + SIDE_W) * fit), (int) ((top + bodyH) * fit)};
	}

	static int[] testButton(String name) {
		// A card's own buttons: those of the one last touched.
		if (name.equals("ALL") || name.equals("TIDY")) name += current;
		for (Hit h : hits) if (h.id().equals(name)) return new int[]{(int) ((h.x() + h.w() / 2) * fit), (int) ((h.y() + h.h() / 2) * fit)};
		throw new IllegalStateException("no button " + name + " on screen");
	}

	static boolean testHasButton(String name) {
		return hits.stream().anyMatch(h -> h.id().equals(name));
	}

	static int testWant(int i) {
		return entry().want[i];
	}

	static int testWantIn(int entryIndex, int i) {
		return entries.get(entryIndex).want[i];
	}

	static int testStore(int i) {
		return top().store[i];
	}

	static int testTabs() {
		return entries.size();
	}

	static int testCurrent() {
		return current;
	}

	static boolean testIsLoose() {
		return entry().loose;
	}

	static boolean testMatches(int i) {
		return matches(entry().contents.get(i));
	}

	static String testGoLabel() {
		return goLabel();
	}

	static String testNote() {
		return note;
	}

	static boolean testHasSpot() {
		return hasSpot;
	}

	static Optional<String> testProblem() {
		Text problem = problem();
		return problem == null ? Optional.empty() : Optional.of(problem.getString());
	}
}

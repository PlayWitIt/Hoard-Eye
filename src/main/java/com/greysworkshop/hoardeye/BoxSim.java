package com.greysworkshop.hoardeye;

import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;

import java.util.List;

/**
 * Works a plan through on paper: copies of the inventory and the boxes, never the real thing. {@link BoxPicker} uses it to
 * show what you'll end up with and to refuse a plan that can't fit; {@link BoxGrab} to choose whether to take or put in
 * first. Nothing here touches the game.
 */
final class BoxSim {
	private BoxSim() {}

	/** Whether the picked items and the box itself all fit in the inventory. */
	static boolean fits(PlayerInventory inv, List<ItemStack> contents, int[] want, int boxInventoryIndex) {
		ItemStack[] slots = new ItemStack[PlayerInventory.MAIN_SIZE];
		for (int i = 0; i < slots.length; i++) slots[i] = i == boxInventoryIndex ? ItemStack.EMPTY : inv.getStack(i).copy();
		for (int i = 0; i < want.length; i++) {
			int left = want[i];
			ItemStack item = contents.get(i);
			if (left <= 0) continue;
			int max = item.getMaxCount();
			for (ItemStack slot : slots) {
				if (left <= 0) break;
				if (slot.isEmpty() || !ItemStack.areItemsAndComponentsEqual(slot, item) || slot.getCount() >= max) continue;
				int moved = Math.min(left, max - slot.getCount());
				slot.increment(moved);
				left -= moved;
			}
			for (int s = 0; s < slots.length && left > 0; s++) {
				if (!slots[s].isEmpty()) continue;
				int moved = Math.min(left, max);
				slots[s] = item.copyWithCount(moved);
				left -= moved;
			}
			if (left > 0) return false;
		}
		// Room left for the box to come back into.
		for (ItemStack slot : slots) if (slot.isEmpty()) return true;
		return false;
	}

	/** Why the plan can't work out, as a translation key, or null. Runs it on a copy of the inventory. */
	static String simulate(PlayerInventory inv, List<BoxGrab.Request> plan) {
		ItemStack[] slots = copyOf(inv);
		for (BoxGrab.Request r : plan) {
			String why = simulateOne(slots, r);
			if (why != null) return why;
		}
		return null;
	}

	static ItemStack[] copyOf(PlayerInventory inv) {
		ItemStack[] slots = new ItemStack[PlayerInventory.MAIN_SIZE];
		for (int i = 0; i < slots.length; i++) slots[i] = inv.getStack(i).copy();
		return slots;
	}

	/** Takes first if that works, otherwise puts things in first, and leaves the result in {@code slots}. */
	private static String simulateOne(ItemStack[] slots, BoxGrab.Request r) {
		ItemStack[] trial = copyAll(slots);
		if (runOrder(trial, r, true)) {
			System.arraycopy(trial, 0, slots, 0, slots.length);
			return null;
		}
		trial = copyAll(slots);
		if (runOrder(trial, r, false)) {
			System.arraycopy(trial, 0, slots, 0, slots.length);
			return null;
		}
		return boxOverflows(r) ? "hoardeye.picker.no_room_box" : "hoardeye.picker.no_room";
	}

	private static boolean boxOverflows(BoxGrab.Request r) {
		ItemStack[] box = r.contents().stream().map(ItemStack::copy).toArray(ItemStack[]::new);
		for (int i = 0; i < box.length; i++) box[i].decrement(r.want()[i]);
		for (ItemStack d : r.deposits()) if (insert(box, d.copy()) > 0) return true;
		return false;
	}

	private static ItemStack[] copyAll(ItemStack[] from) {
		ItemStack[] to = new ItemStack[from.length];
		for (int i = 0; i < to.length; i++) to[i] = from[i].copy();
		return to;
	}

	/** Whether this part of the plan works out in this order, starting from {@code slots}, which it updates. */
	static boolean runOrder(ItemStack[] slots, BoxGrab.Request r, boolean takeFirst) {
		ItemStack[] box = r.contents().stream().map(ItemStack::copy).toArray(ItemStack[]::new);
		int held = -1;
		if (!r.loose()) {
			if (r.sourceIsInventory()) {
				held = r.inventoryIndex();
				slots[held] = ItemStack.EMPTY;
			} else {
				// Coming out of the chest, it needs a place in your inventory before anything else can happen.
				boolean room = false;
				for (ItemStack s : slots) room |= s.isEmpty();
				if (!room) return false;
			}
		}
		if (takeFirst) {
			if (!simTake(slots, box, r) || !simStore(slots, box, r)) return false;
		} else if (!simStore(slots, box, r) || !simTake(slots, box, r)) {
			return false;
		}
		if (r.loose()) return true;
		// And when it's picked up again.
		if (held >= 0) {
			if (!slots[held].isEmpty()) {
				boolean room = false;
				for (ItemStack s : slots) room |= s.isEmpty();
				if (!room) return false;
			}
			if (slots[held].isEmpty()) slots[held] = r.box().copy();
			return true;
		}
		for (ItemStack s : slots) if (s.isEmpty()) return true;
		return false;
	}

	private static boolean simTake(ItemStack[] slots, ItemStack[] box, BoxGrab.Request r) {
		for (int i = 0; i < r.want().length; i++) {
			if (r.want()[i] <= 0) continue;
			if (insert(slots, box[i].copyWithCount(r.want()[i])) > 0) return false;
			box[i].decrement(r.want()[i]);
		}
		for (BoxGrab.BundlePick pick : r.bundlePicks()) if (insert(slots, pick.item().copyWithCount(pick.amount())) > 0) return false;
		return true;
	}

	private static boolean simStore(ItemStack[] slots, ItemStack[] box, BoxGrab.Request r) {
		for (ItemStack d : r.deposits()) {
			if (insert(box, d.copy()) > 0) return false;
			int left = d.getCount();
			for (ItemStack s : slots) {
				if (left <= 0) break;
				if (s.isEmpty() || !ItemStack.areItemsAndComponentsEqual(s, d)) continue;
				int moved = Math.min(left, s.getCount());
				s.decrement(moved);
				left -= moved;
			}
		}
		return true;
	}

	/** Puts a stack into slots as the game would. Returns how many didn't fit. */
	static int insert(ItemStack[] slots, ItemStack item) {
		int left = item.getCount(), max = item.getMaxCount();
		for (ItemStack s : slots) {
			if (left <= 0) return 0;
			if (s.isEmpty() || !ItemStack.areItemsAndComponentsEqual(s, item) || s.getCount() >= max) continue;
			int moved = Math.min(left, max - s.getCount());
			s.increment(moved);
			left -= moved;
		}
		for (int i = 0; i < slots.length && left > 0; i++) {
			if (!slots[i].isEmpty()) continue;
			int moved = Math.min(left, max);
			slots[i] = item.copyWithCount(moved);
			left -= moved;
		}
		return left;
	}

	/** Your inventory as it would be with the plan done: for showing it before anything happens. */
	static ItemStack[] inventoryAfter(PlayerInventory inv, List<BoxGrab.Request> plan) {
		ItemStack[] slots = copyOf(inv);
		for (BoxGrab.Request r : plan) simulateOne(slots, r);
		return slots;
	}

	/** A box's slots with these taken out and those put in. */
	static ItemStack[] boxAfter(List<ItemStack> contents, int[] want, List<ItemStack> deposits) {
		ItemStack[] box = contents.stream().map(ItemStack::copy).toArray(ItemStack[]::new);
		for (int i = 0; i < box.length; i++) box[i].decrement(want[i]);
		for (ItemStack d : deposits) insert(box, d.copy());
		return box;
	}

	/** How many empty slots you'd have with the plan done. */
	static int freeAfter(PlayerInventory inv, List<BoxGrab.Request> plan) {
		ItemStack[] slots = copyOf(inv);
		for (BoxGrab.Request r : plan) simulateOne(slots, r);
		int n = 0;
		for (ItemStack s : slots) if (s.isEmpty()) n++;
		return n;
	}
}

package com.greysworkshop.hoardeye;

import net.minecraft.block.BlockState;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/**
 * The few steps {@link BoxGrab} may have to take: to a dropped box, back to one it was pushed away from, back to the
 * chest. A dropped box can roll off to the far side of a fence, so a straight line isn't enough: this looks at everywhere
 * you could walk to nearby, one block at a time, up by a jump at most, down a short drop at most, and never into anything
 * that hurts. {@link BoxPlace} asks the same thing before a box is set down at all.
 */
final class BoxWalk {
	/** Somewhere to stand, and where you'd come from. */
	record Node(double x, double y, double z, Node from) {
		Vec3d pos() {
			return new Vec3d(x, y, z);
		}
	}

	private static final int RADIUS = 6, MAX_NODES = 400;
	private static final double JUMP = 1.2, STEP = 0.1, MAX_DROP = 3;

	private BoxWalk() {}

	/** Everywhere you could get to, nearest first, as far as the first place that will do. The first is where you are. */
	static List<Node> flood(ClientPlayerEntity p, ClientWorld world, Predicate<Node> enough) {
		List<Node> all = new ArrayList<>();
		Set<Long> seen = new HashSet<>();
		ArrayDeque<Node> open = new ArrayDeque<>();
		Node start = new Node(p.getX(), p.getY(), p.getZ(), null);
		all.add(start);
		if (enough.test(start)) return all;
		seen.add(key(start.x(), start.y(), start.z()));
		open.add(start);
		int cx = p.getBlockX(), cz = p.getBlockZ();
		while (!open.isEmpty() && all.size() < MAX_NODES) {
			Node at = open.poll();
			int bx = (int) Math.floor(at.x()), bz = (int) Math.floor(at.z());
			// The middle of your own block first: from there on it's from middle to middle, clear of corners.
			int[][] ways = at == start ? new int[][]{{0, 0}, {1, 0}, {-1, 0}, {0, 1}, {0, -1}} : new int[][]{{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
			for (int[] way : ways) {
				int nx = bx + way[0], nz = bz + way[1];
				if (Math.abs(nx - cx) > RADIUS || Math.abs(nz - cz) > RADIUS) continue;
				Node next = step(p, world, at, nx + 0.5, nz + 0.5);
				if (next == null || !seen.add(key(next.x(), next.y(), next.z()) * (way[0] == 0 && way[1] == 0 ? 31 : 1))) continue;
				all.add(next);
				if (enough.test(next)) return all;
				open.add(next);
			}
		}
		return all;
	}

	private static long key(double x, double y, double z) {
		return BlockPos.asLong((int) Math.floor(x), (int) Math.floor(y * 4), (int) Math.floor(z));
	}

	/** From here straight to there, if a person could: how high they'd end up standing, or null. */
	private static Node step(ClientPlayerEntity p, ClientWorld world, Node at, double x, double z) {
		double up = 0;
		// Already overlapping something, like a carpet laid over the slab you're on: that isn't what's holding you.
		boolean within = !fits(p, world, at.x(), at.y(), at.z());
		// Rise until the way over is clear: with no more than a jump, and room above your head to do it.
		while (!(fits(p, world, x, at.y() + up, z) && fits(p, world, (x + at.x()) / 2, at.y() + up, (z + at.z()) / 2))) {
			up += STEP;
			if (up > JUMP || !within && !fits(p, world, at.x(), at.y() + up, at.z())) return null;
		}
		double y = at.y() + up, fell = 0;
		while (fits(p, world, x, y - STEP, z)) {
			y -= STEP;
			fell += STEP;
			if (fell > MAX_DROP + JUMP) return null;
		}
		if (hurts(world, x, y, z)) return null;
		return new Node(x, y, z, at);
	}

	private static boolean hurts(ClientWorld world, double x, double y, double z) {
		for (double dy : new double[]{-0.3, 0.1, 1.1}) {
			BlockState s = world.getBlockState(BlockPos.ofFloored(x, y + dy, z));
			if (BoxGrab.hurts(s) || !s.getFluidState().isEmpty() && dy > 1) return true;
		}
		return false;
	}

	private static boolean fits(ClientPlayerEntity p, ClientWorld world, double x, double y, double z) {
		Box me = p.getBoundingBox().offset(x - p.getX(), y - p.getY() + 0.01, z - p.getZ()).contract(0.02, 0, 0.02);
		return world.isSpaceEmpty(p, me);
	}

	/** Whether something lying at {@code item} comes to you when you stand here. */
	static boolean picksUp(Node at, Vec3d item) {
		double up = item.y - at.y();
		return Math.hypot(item.x - at.x(), item.z - at.z()) <= 1.1 && up > -0.7 && up < BoxPlace.ABOVE;
	}

	/** The next place to head for, on the shortest way to somewhere that will do. Null if there isn't one, or you're there. */
	static Vec3d next(ClientPlayerEntity p, ClientWorld world, Predicate<Node> goal) {
		for (Node n : flood(p, world, goal)) {
			if (!goal.test(n)) continue;
			Node to = n;
			while (to.from() != null && to.from().from() != null) to = to.from();
			// Already in the middle, near enough: on to the one after.
			if (to != n && Math.hypot(to.x() - p.getX(), to.z() - p.getZ()) < 0.25) {
				Node after = n;
				while (after.from() != to) after = after.from();
				to = after;
			}
			return to.from() == null ? null : to.pos();
		}
		return null;
	}
}

package com.greysworkshop.hoardeye;

import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.HopperBlock;
import net.minecraft.block.ShapeContext;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.item.ItemPlacementContext;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.util.shape.VoxelShapes;
import net.minecraft.world.RaycastContext;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Where a shulker box can be set down from where you stand. The rule is: if you could place it there by hand and get
 * it back, so can the bot. It doesn't have rules of its own about floors. It looks at every face of every block in
 * reach that the crosshair could really land on, asks the game itself what a click there would do ({@link
 * ItemPlacementContext}, the same thing a real click goes through), and keeps the answers that work: on slabs, stairs,
 * carpets, fences and snow, in grass, against a wall, hanging from the ceiling, on top of a chest.
 *
 * <p>Three things a hand-placed box needs too are checked on top: that the lid has the half block it opens into, that
 * the drop won't burn, fall into the void or be swallowed by a hopper, and that you can get to it.
 */
final class BoxPlace {
	/**
	 * One click that sets the box down in {@code cell}. {@code sneak}: a plain click would use the block instead.
	 * {@code through}: only seen by looking through plants, as when you're stood in tall grass.
	 */
	record Spot(BlockPos cell, BlockHitResult click, boolean sneak, boolean through, double score) {}

	/** The reasons a click was turned down, the one closest to working last. */
	enum Why { NOTHING, BLOCKED, DANGER, DROP, LID }

	/** Good enough to stop looking when the only question is whether there's anywhere at all. */
	private static final double FINE = 2.5;
	/** The furthest the drop may fall below your feet and still be fetched. */
	private static final int MAX_FALL = 3;
	/** How far over your feet a drop is still picked up: your height and half a block. On a slab floor, the top of a fence is 2. */
	static final double ABOVE = 2.1;
	/** How much lower your eyes are when you crouch. */
	private static final double CROUCH_DROP = 0.35;
	/** Blocks around your feet, nearest first. */
	private static final int[][] AROUND = around();

	/** Why the last search came up empty. */
	private static Why why = Why.NOTHING;

	/** Whether the last search came across anything you can see through and reach past, like grass. Without it, looking again is no use. */
	private static boolean plants;
	/** Everywhere you could walk to from here, once something has asked. */
	private static List<BoxWalk.Node> walkable;

	private BoxPlace() {}

	private static int[][] around() {
		List<int[]> all = new ArrayList<>();
		for (int x = -6; x <= 6; x++) for (int y = -5; y <= 7; y++) for (int z = -6; z <= 6; z++) all.add(new int[]{x, y, z});
		all.sort(Comparator.comparingInt(o -> o[0] * o[0] + o[1] * o[1] + o[2] * o[2]));
		return all.toArray(new int[0][]);
	}

	static Why why() {
		return why;
	}

	/** Whether there's anywhere at all: stops at the first good place, so it's cheap enough to ask while you choose. */
	static boolean any(ClientPlayerEntity p, ClientWorld world, ItemStack box) {
		why = Why.NOTHING;
		return !search(p, world, box, Set.of(), false, false, true).isEmpty() || plants && !search(p, world, box, Set.of(), false, true, true).isEmpty();
	}

	/** Every place the box could go, best first, leaving out cells already tried. */
	static List<Spot> find(ClientPlayerEntity p, ClientWorld world, ItemStack box, Collection<BlockPos> tried, boolean crouch) {
		why = Why.NOTHING;
		List<Spot> seen = search(p, world, box, new HashSet<>(tried), crouch, false, false);
		// Stood in tall grass or vines the crosshair can't get past them, but there's nothing really in the way.
		return seen.isEmpty() && plants ? search(p, world, box, new HashSet<>(tried), crouch, true, false) : seen;
	}

	private static List<Spot> search(ClientPlayerEntity p, ClientWorld world, ItemStack box, Set<BlockPos> tried, boolean crouch, boolean through, boolean anyWillDo) {
		Vec3d eye = p.getEyePos();
		double reach = BoxGrab.reach(p);
		BlockPos feet = p.getBlockPos();
		Map<BlockPos, Spot> best = new HashMap<>();
		Set<Long> seen = new HashSet<>();
		boolean grassy = false;
		walkable = null;
		for (int[] o : AROUND) {
			BlockPos pos = feet.add(o[0], o[1], o[2]);
			if (distanceTo(eye, pos) > reach) continue;
			BlockState state = world.getBlockState(pos);
			if (state.isAir() || !nextToRoom(world, pos, state)) continue;
			VoxelShape shape = state.getOutlineShape(world, pos, ShapeContext.of(p));
			if (shape.isEmpty()) continue;
			grassy |= state.getCollisionShape(world, pos).isEmpty();
			boolean into = state.isReplaceable();
			// Stairs and the like are several boxes, each with faces of its own.
			for (Box part : shape.getBoundingBoxes()) {
				Box at = part.offset(pos.getX(), pos.getY(), pos.getZ());
				for (Direction face : Direction.values()) {
					// The box would go in the next cell over, which is taken: no need to look.
					if (!into && !world.getBlockState(pos.offset(face)).isReplaceable()) {
						no(Why.BLOCKED);
						continue;
					}
					for (Vec3d point : pointsOn(at, face, eye)) {
						BlockHitResult hit = look(p, world, eye, point, reach, through);
						if (hit == null || !hit.getBlockPos().equals(pos)) continue;
						// Each face of a block only needs judging once: the box goes to the same cell from anywhere on it.
						if (seen.add(pos.asLong() * 6 + hit.getSide().ordinal())) {
							Spot spot = judge(p, world, box, hit, crouch, through);
							// Crouching brings your eyes down: stood on a slab, below the top of the chest you'd be placing on.
							if (spot != null && spot.sneak() && !p.isInSneakingPose() && from(eye.add(0, -CROUCH_DROP, 0), p, world, box, spot) == null) spot = no(Why.BLOCKED);
							if (spot != null && !tried.contains(spot.cell())) {
								if (anyWillDo && spot.score() <= FINE) return List.of(spot);
								best.merge(spot.cell(), spot, (a, b) -> a.score() <= b.score() ? a : b);
							}
						}
						if (hit.getSide() == face) break;
					}
				}
			}
		}
		plants = grassy;
		List<Spot> list = new ArrayList<>(best.values());
		list.sort(Comparator.comparingDouble(Spot::score));
		return list;
	}

	/** The same place, aimed at again from where your eyes are now (crouching lowers them). Null if it's out of view. */
	static Spot again(ClientPlayerEntity p, ClientWorld world, ItemStack box, Spot was) {
		walkable = null;
		return from(p.getEyePos(), p, world, box, was);
	}

	private static Spot from(Vec3d eye, ClientPlayerEntity p, ClientWorld world, ItemStack box, Spot was) {
		double reach = BoxGrab.reach(p);
		BlockPos pos = was.click().getBlockPos();
		List<Vec3d> points = new ArrayList<>();
		points.add(was.click().getPos());
		for (Box part : world.getBlockState(pos).getOutlineShape(world, pos, ShapeContext.of(p)).getBoundingBoxes()) {
			Box at = part.offset(pos.getX(), pos.getY(), pos.getZ());
			for (Direction face : Direction.values()) points.addAll(pointsOn(at, face, eye));
		}
		for (Vec3d point : points) {
			BlockHitResult hit = look(p, world, eye, point, reach, was.through());
			if (hit == null || !hit.getBlockPos().equals(pos)) continue;
			Spot spot = judge(p, world, box, hit, was.sneak(), was.through());
			if (spot != null && spot.cell().equals(was.cell())) return spot;
		}
		return null;
	}

	/** Still there to be clicked, still clear, a moment later. */
	static boolean still(ClientPlayerEntity p, ClientWorld world, ItemStack box, Spot spot) {
		BlockHitResult hit = look(p, world, p.getEyePos(), spot.click().getPos(), BoxGrab.reach(p), spot.through());
		if (hit == null || !hit.getBlockPos().equals(spot.click().getBlockPos()) || hit.getSide() != spot.click().getSide()) return false;
		walkable = null;
		Spot now = judge(p, world, box, hit, spot.sneak(), spot.through());
		return now != null && now.cell().equals(spot.cell());
	}

	// ---- What the crosshair could land on ----

	private static double distanceTo(Vec3d eye, BlockPos pos) {
		double x = Math.max(0, Math.max(pos.getX() - eye.x, eye.x - pos.getX() - 1));
		double y = Math.max(0, Math.max(pos.getY() - eye.y, eye.y - pos.getY() - 1));
		double z = Math.max(0, Math.max(pos.getZ() - eye.z, eye.z - pos.getZ() - 1));
		return Math.sqrt(x * x + y * y + z * z);
	}

	/** Buried blocks can't be placed against: this skips nearly everything underground. */
	private static boolean nextToRoom(ClientWorld world, BlockPos pos, BlockState state) {
		if (state.isReplaceable()) return true;
		for (Direction d : Direction.values()) if (world.getBlockState(pos.offset(d)).isReplaceable()) return true;
		return false;
	}

	/** Points well inside one face, the middle first; none if that face is turned away from you. */
	private static List<Vec3d> pointsOn(Box b, Direction face, Vec3d eye) {
		int fx = face.getOffsetX(), fy = face.getOffsetY(), fz = face.getOffsetZ();
		Vec3d c = b.getCenter();
		Vec3d middle = new Vec3d(c.x + fx * b.getLengthX() / 2, c.y + fy * b.getLengthY() / 2, c.z + fz * b.getLengthZ() / 2);
		if ((eye.x - middle.x) * fx + (eye.y - middle.y) * fy + (eye.z - middle.z) * fz <= 0.01) return List.of();
		List<Vec3d> points = new ArrayList<>();
		points.add(middle);
		double dx = fx != 0 ? 0 : b.getLengthX() * 0.32, dy = fy != 0 ? 0 : b.getLengthY() * 0.32, dz = fz != 0 ? 0 : b.getLengthZ() * 0.32;
		for (int u = -1; u <= 1; u += 2) {
			for (int v = -1; v <= 1; v += 2) {
				// Two of the three directions lie in the face; the third is zero.
				if (fx != 0) points.add(middle.add(0, dy * u, dz * v));
				else if (fy != 0) points.add(middle.add(dx * u, 0, dz * v));
				else points.add(middle.add(dx * u, dy * v, 0));
			}
		}
		return points;
	}

	/** What a click aimed at this point really hits, exactly as the game works out the crosshair. */
	private static BlockHitResult look(ClientPlayerEntity p, ClientWorld world, Vec3d eye, Vec3d point, double reach, boolean through) {
		Vec3d way = point.subtract(eye);
		double length = way.length();
		if (length > reach || length < 0.01) return null;
		// A little further than the point, so the ray goes through the surface rather than stopping on it.
		Vec3d end = eye.add(way.multiply((length + 0.05) / length));
		BlockHitResult hit = world.raycast(new RaycastContext(eye, end,
				through ? RaycastContext.ShapeType.COLLIDER : RaycastContext.ShapeType.OUTLINE, RaycastContext.FluidHandling.NONE, p));
		return hit.getType() == HitResult.Type.BLOCK && !hit.isInsideBlock() && eye.distanceTo(hit.getPos()) <= reach ? hit : null;
	}

	// ---- Whether a click there would do ----

	private static Spot no(Why reason) {
		if (reason.ordinal() > why.ordinal()) why = reason;
		return null;
	}

	private static Spot judge(ClientPlayerEntity p, ClientWorld world, ItemStack box, BlockHitResult hit, boolean crouch, boolean through) {
		ItemPlacementContext click = new ItemPlacementContext(p, Hand.MAIN_HAND, box, hit);
		if (!click.canPlace()) return no(Why.BLOCKED);
		// The game's own answer: the cell itself for grass or a thin layer of snow, the one next to it otherwise.
		BlockPos cell = click.getBlockPos();
		Direction lidWay = click.getSide();
		if (!world.getWorldBorder().contains(cell) || cell.getY() < world.getBottomY()) return no(Why.BLOCKED);
		// Someone or something is standing in it, you included.
		if (!world.doesNotIntersectEntities(null, VoxelShapes.fullCube().offset(cell.getX(), cell.getY(), cell.getZ()))) return no(Why.BLOCKED);
		if (!p.canInteractWithBlockAt(cell, -0.1)) return no(Why.BLOCKED);
		Box lid = lidRoom(cell, lidWay);
		if (!world.isSpaceEmpty(null, lid)) return no(Why.LID);

		double score = 0;
		if (world.getFluidState(cell).isIn(FluidTags.LAVA)) return no(Why.DANGER);
		boolean wet = !world.getFluidState(cell).isEmpty();
		for (Direction d : Direction.values()) {
			BlockState side = world.getBlockState(cell.offset(d));
			if (destroysItems(side)) return no(Why.DANGER);
			wet |= d != Direction.DOWN && !side.getFluidState().isEmpty();
			// The drop could slide into one before you have it.
			if (side.getBlock() instanceof HopperBlock) score += 4;
		}
		Vec3d land = landing(p, world, cell);
		if (land == null) return null;
		if (!canFetch(p, world, land)) return no(Why.DROP);
		if (thin(world, BlockPos.ofFloored(land.x, land.y - 0.6, land.z))) {
			for (Direction d : Direction.Type.HORIZONTAL) {
				BlockPos beside = cell.offset(d);
				if (!world.getBlockState(beside).getCollisionShape(world, beside).isEmpty()) continue;
				Vec3d off = landing(p, world, beside);
				if (off == null) return null;
				if (!canFetch(p, world, off)) return no(Why.DROP);
			}
			score += 6;
		}

		score += Math.hypot(cell.getX() + 0.5 - p.getX(), cell.getZ() + 0.5 - p.getZ()) + Math.abs(land.y - p.getY()) * 0.75;
		if (!besideYou(p, land)) score += 1;
		if (lidWay != Direction.UP) score += 0.4;
		// The lid would push you.
		if (lid.intersects(p.getBoundingBox())) score += 3;
		// A current could carry the drop off: only if there's nowhere dry.
		if (wet) score += 8;
		BlockPos against = hit.getBlockPos();
		boolean sneak = crouch || usesClicks(world, against, world.getBlockState(against));
		if (sneak) score += 1.5;
		return new Spot(cell, hit, sneak, through, score);
	}

	/** The half block in front of the lid. The game won't open a box unless this is free, so a slab's worth will do. */
	private static Box lidRoom(BlockPos cell, Direction way) {
		double x = cell.getX(), y = cell.getY(), z = cell.getZ(), e = 0.001;
		return switch (way) {
			case UP -> new Box(x + e, y + 1 + e, z + e, x + 1 - e, y + 1.5 - e, z + 1 - e);
			case DOWN -> new Box(x + e, y - 0.5 + e, z + e, x + 1 - e, y - e, z + 1 - e);
			case NORTH -> new Box(x + e, y + e, z - 0.5 + e, x + 1 - e, y + 1 - e, z - e);
			case SOUTH -> new Box(x + e, y + e, z + 1 + e, x + 1 - e, y + 1 - e, z + 1.5 - e);
			case WEST -> new Box(x - 0.5 + e, y + e, z + e, x - e, y + 1 - e, z + 1 - e);
			case EAST -> new Box(x + 1 + e, y + e, z + e, x + 1.5 - e, y + 1 - e, z + 1 - e);
		};
	}

	/** Blocks that do something of their own when right-clicked: crouching places against them instead, as it does by hand. */
	private static boolean usesClicks(ClientWorld world, BlockPos pos, BlockState s) {
		return s.hasBlockEntity() || s.createScreenHandlerFactory(world, pos) != null
				|| s.isIn(BlockTags.TRAPDOORS) || s.isIn(BlockTags.DOORS) || s.isIn(BlockTags.FENCE_GATES) || s.isIn(BlockTags.BUTTONS)
				|| s.isIn(BlockTags.BEDS) || s.isIn(BlockTags.CAULDRONS) || s.isIn(BlockTags.FLOWER_POTS) || s.isIn(BlockTags.CANDLES)
				|| s.isIn(BlockTags.CANDLE_CAKES) || s.isOf(Blocks.CAKE) || s.isOf(Blocks.LEVER) || s.isOf(Blocks.REPEATER)
				|| s.isOf(Blocks.COMPARATOR) || s.isOf(Blocks.REDSTONE_WIRE) || s.isOf(Blocks.NOTE_BLOCK) || s.isOf(Blocks.TNT)
				|| s.isOf(Blocks.COMPOSTER) || s.isOf(Blocks.RESPAWN_ANCHOR) || s.isOf(Blocks.DRAGON_EGG)
				|| s.isOf(Blocks.SWEET_BERRY_BUSH) || s.isOf(Blocks.CAVE_VINES) || s.isOf(Blocks.CAVE_VINES_PLANT);
	}

	// ---- Getting it back ----

	/** Things that would destroy the dropped box, or take it somewhere else. */
	private static boolean destroysItems(BlockState s) {
		return s.getFluidState().isIn(FluidTags.LAVA) || s.isIn(BlockTags.FIRE) || s.isOf(Blocks.CACTUS) || s.isOf(Blocks.LAVA_CAULDRON)
				|| s.isOf(Blocks.NETHER_PORTAL) || s.isOf(Blocks.END_PORTAL) || s.isOf(Blocks.END_GATEWAY);
	}

	/** Where the box comes down once it's broken, or null (with the reason noted) if it would be lost. */
	private static Vec3d landing(ClientPlayerEntity p, ClientWorld world, BlockPos cell) {
		int lowest = p.getBlockY() - MAX_FALL - 1;
		for (BlockPos at = cell.down(); at.getY() >= lowest; at = at.down()) {
			BlockState s = world.getBlockState(at);
			if (destroysItems(s) || s.isOf(Blocks.POWDER_SNOW)) {
				no(Why.DANGER);
				return null;
			}
			if (s.getBlock() instanceof HopperBlock) {
				no(Why.DANGER);
				return null;
			}
			VoxelShape shape = s.getCollisionShape(world, at);
			if (!shape.isEmpty()) return new Vec3d(cell.getX() + 0.5, at.getY() + shape.getMax(Direction.Axis.Y), cell.getZ() + 0.5);
			// It floats.
			if (!s.getFluidState().isEmpty()) return new Vec3d(cell.getX() + 0.5, at.getY() + 0.8, cell.getZ() + 0.5);
		}
		no(Why.DROP);
		return null;
	}

	/** Near enough to jump into your inventory without a step. */
	private static boolean besideYou(ClientPlayerEntity p, Vec3d land) {
		double up = land.y - p.getY();
		return Math.hypot(land.x - p.getX(), land.z - p.getZ()) <= 1.2 && up > -0.7 && up < ABOVE;
	}

	/** Beside you already, or somewhere you can walk to. Where that is gets worked out once for each search. */
	private static boolean canFetch(ClientPlayerEntity p, ClientWorld world, Vec3d land) {
		if (besideYou(p, land)) return true;
		if (walkable == null) walkable = BoxWalk.flood(p, world, n -> false);
		for (BoxWalk.Node n : walkable) if (BoxWalk.picksUp(n, land)) return true;
		return false;
	}

	/** A fence post, a wall, a rod: the drop may well roll off it, to any side. */
	private static boolean thin(ClientWorld world, BlockPos at) {
		VoxelShape shape = world.getBlockState(at).getCollisionShape(world, at);
		if (shape.isEmpty()) return false;
		Box b = shape.getBoundingBox();
		return b.getLengthX() < 0.8 || b.getLengthZ() < 0.8;
	}
}

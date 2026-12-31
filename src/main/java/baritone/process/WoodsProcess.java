/*
 * This file is part of Baritone.
 *
 * Baritone is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Baritone is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with Baritone.  If not, see <https://www.gnu.org/licenses/>.
 */

package baritone.process;

import baritone.Baritone;
import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.goals.GoalComposite;
import baritone.api.pathing.goals.GoalNear;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.api.utils.BlockOptionalMetaLookup;
import baritone.api.utils.Rotation;
import baritone.api.utils.RotationUtils;
import baritone.api.utils.input.Input;
import baritone.pathing.movement.CalculationContext;
import baritone.pathing.movement.MovementHelper;
import baritone.utils.BaritoneProcessHelper;
import baritone.utils.PathingCommandContext;
import baritone.utils.ToolSet;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.*;

/**
 * Cuts down whole trees, one at a time: picks the closest tree base, breaks every log of that tree from the bottom
 * up, collects the drops and moves on to the next tree. While active, only logs are used as scaffolding blocks (so
 * it pillars up the trunk with wood instead of dirt) and parkour is disabled.
 */
public final class WoodsProcess extends BaritoneProcessHelper {

    /**
     * Horizontal radius, in blocks, searched for tree bases around the player
     */
    private static final int SEARCH_RADIUS = 40;
    private static final int SEARCH_DOWN = 12;
    private static final int SEARCH_UP = 24;

    /**
     * Limits of a single tree, measured from its base, so a forest or a wooden build is not flood filled as one tree
     */
    private static final int TREE_MAX_HORIZONTAL = 12;
    private static final int TREE_MAX_HEIGHT = 48;
    private static final int TREE_MAX_LOGS = 400;

    /**
     * Adjacent natural (non player placed) leaves needed for a group of logs to count as a tree, keeps it off houses
     */
    private static final int MIN_NATURAL_LEAVES = 2;

    private static final int PICKUP_TICKS = 200;
    private static final int PICKUP_RADIUS = 8;

    /**
     * Ticks without breaking a log before giving up on the current tree
     */
    private static final int STUCK_TICKS = 600;

    /**
     * Ticks allowed to take the placed scaffolding logs back down
     */
    private static final int CLEANUP_MAX_TICKS = 400;

    private volatile boolean active;
    private BlockOptionalMetaLookup filter; // null means any log
    private int treesWanted; // 0 means no limit
    private int treesDone;

    private BlockPos treeBase;
    private Set<BlockPos> treeLogs; // logs of the current tree that are still standing
    private final Set<BlockPos> blacklist = new HashSet<>();
    private final Set<BlockPos> naturalLogs = new HashSet<>(); // logs that were already in the world when the tree started
    private final Set<BlockPos> placedLogs = new HashSet<>(); // logs we put there ourselves while climbing
    private boolean cleanup;
    private int cleanupTicks;
    private BlockPos pillarSpot; // the air block we are jumping over to fill with a log
    private int noScaffoldTicks;
    private int lastPlacedCount;
    private int ticksWithoutProgress;
    private int lastLogCount;

    private BlockPos pickupCenter;
    private int pickupTicks;

    public WoodsProcess(Baritone baritone) {
        super(baritone);
    }

    /**
     * @param trees  How many trees to cut, 0 for no limit
     * @param filter Which log blocks count, null for any log
     */
    public void woods(int trees, BlockOptionalMetaLookup filter) {
        reset();
        this.filter = filter;
        this.treesWanted = Math.max(0, trees);
        this.active = true;
    }

    @Override
    public boolean isActive() {
        return active;
    }

    @Override
    public void onLostControl() {
        reset();
    }

    private void reset() {
        active = false;
        filter = null;
        treesWanted = 0;
        treesDone = 0;
        treeBase = null;
        treeLogs = null;
        blacklist.clear();
        naturalLogs.clear();
        placedLogs.clear();
        cleanup = false;
        cleanupTicks = 0;
        pillarSpot = null;
        noScaffoldTicks = 0;
        lastPlacedCount = 0;
        pickupCenter = null;
        pickupTicks = 0;
        ticksWithoutProgress = 0;
        lastLogCount = 0;
    }

    @Override
    public String displayName0() {
        return "Woods " + (filter == null ? "any log" : filter) + " (" + treesDone + (treesWanted > 0 ? "/" + treesWanted : "") + " trees)";
    }

    @Override
    public PathingCommand onTick(boolean calcFailed, boolean isSafeToCancel) {
        baritone.getInputOverrideHandler().clearAllKeys();

        if (calcFailed) {
            if (treeLogs != null) {
                logDirect("Unable to reach the rest of the tree at " + treeBase.toShortString() + ", skipping it");
                abandonTree();
            } else {
                pickupTicks = 0; // can't reach the drops, forget about them
            }
        }

        if (treeBase != null) {
            trackPlacedLogs();
        }

        if (treeLogs != null) {
            Level world = ctx.world();
            treeLogs.removeIf(pos -> !isTargetLog(world.getBlockState(pos)));
            if (treeLogs.isEmpty()) {
                finishTree();
            } else if (treeLogs.size() < lastLogCount || placedLogs.size() > lastPlacedCount) {
                lastLogCount = treeLogs.size();
                lastPlacedCount = placedLogs.size();
                ticksWithoutProgress = 0;
            } else if (++ticksWithoutProgress > STUCK_TICKS) {
                logDirect("No progress on the tree at " + treeBase.toShortString() + ", skipping it");
                abandonTree();
            }
        }

        if (treeLogs == null) {
            if (cleanup) {
                PathingCommand cleaning = cleanupStep(isSafeToCancel);
                if (cleaning != null) {
                    return cleaning;
                }
                cleanup = false;
                startPickup();
            }
            if (pickupTicks > 0) {
                pickupTicks--;
                List<BlockPos> drops = dropsNear(pickupCenter);
                if (!drops.isEmpty()) {
                    return path(new GoalComposite(drops.stream().map(GoalBlock::new).toArray(Goal[]::new)));
                }
                pickupTicks = 0;
            }
            if (treesWanted > 0 && treesDone >= treesWanted) {
                logDirect("Done, cut " + treesDone + " tree(s)");
                reset();
                return null;
            }
            if (!findNextTree()) {
                logDirect("No more trees found within " + SEARCH_RADIUS + " blocks (cut " + treesDone + ")");
                reset();
                return null;
            }
        }

        if (isSafeToCancel && ctx.player().onGround()) {
            PathingCommand breaking = breakReachableLog();
            if (breaking != null) {
                return breaking;
            }
        }

        // nothing in reach: if the closest log is high above us and close by, climb up to it with our own logs
        BlockPos nearest = nearestLog();
        if (nearest != null && needsPillar(nearest)) {
            PathingCommand climbing = pillarStep();
            if (climbing != null) {
                return climbing;
            }
            if (treeLogs == null) { // pillarStep gave up on the tree
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
        }

        // otherwise walk to the tree: next to the closest log when it is low, else next to the base
        BlockPos approach = nearest != null && nearest.getY() <= ctx.playerFeet().getY() + 2 ? nearest : treeBase;
        return path(new GoalNear(approach, 2));
    }

    private BlockPos nearestLog() {
        Vec3 eyes = ctx.player().getEyePosition();
        return treeLogs.stream().min(Comparator.comparingDouble(pos -> pos.getCenter().distanceToSqr(eyes))).orElse(null);
    }

    private boolean needsPillar(BlockPos log) {
        BlockPos feet = ctx.playerFeet();
        int dx = log.getX() - feet.getX();
        int dz = log.getZ() - feet.getZ();
        Vec3 eyes = ctx.player().getEyePosition();
        double reach = ctx.playerController().getBlockReachDistance();
        return dx * dx + dz * dz <= 12
                && log.getY() > feet.getY()
                && log.getCenter().distanceToSqr(eyes) > reach * reach;
    }

    /**
     * Our own pillar jumping: look straight down, jump, and once above the block we stood in hold right click until
     * a log is placed there. Doesn't depend on allowPlace nor on the pathfinder.
     */
    private PathingCommand pillarStep() {
        Level world = ctx.world();
        BlockPos feet = ctx.playerFeet();

        if (!hasScaffoldLog()) {
            // the logs we just cut may still be on the ground, give the pickup a moment
            if (++noScaffoldTicks > 100) {
                logDirect("No logs in the hotbar to climb with, skipping the tree at " + treeBase.toShortString());
                abandonTree();
                return null;
            }
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        noScaffoldTicks = 0;

        baritone.getLookBehavior().updateTarget(new Rotation(ctx.player().getYRot(), 90), true);

        if (ctx.player().onGround()) {
            if (pillarSpot == null || world.getBlockState(pillarSpot).is(BlockTags.LOGS)) {
                pillarSpot = feet;
            }
            // leaves or anything else above the head stop the jump, clear it first
            for (int up = 1; up <= 2; up++) {
                BlockPos above = feet.above(up);
                BlockState state = world.getBlockState(above);
                if (!state.getCollisionShape(world, above).isEmpty()) {
                    if (MovementHelper.avoidBreaking(baritone.bsi, above.getX(), above.getY(), above.getZ(), state)) {
                        logDirect("Something unbreakable is blocking the climb, skipping the tree at " + treeBase.toShortString());
                        abandonTree();
                        return null;
                    }
                    PathingCommand breaking = breakBlock(above);
                    if (breaking != null) {
                        return breaking;
                    }
                }
            }
            baritone.getInputOverrideHandler().setInputForceState(Input.JUMP, true);
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        // in the air: as soon as we are over the block we stood in, keep right clicking until it is filled
        if (pillarSpot != null && ctx.player().position().y > pillarSpot.getY() + 1.0
                && world.getBlockState(pillarSpot).canBeReplaced()) {
            hasScaffoldLogSelected();
            baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_RIGHT, true);
        }
        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
    }

    private boolean hasScaffoldLog() {
        return baritone.getInventoryBehavior().throwaway(false, WoodsProcess::isScaffoldItem);
    }

    private void hasScaffoldLogSelected() {
        baritone.getInventoryBehavior().throwaway(true, WoodsProcess::isScaffoldItem);
    }

    /**
     * Picks the best tool for the block ourselves, so it works whatever autoTool / assumeExternalAutoTool are set to
     */
    private void selectBestToolFor(BlockState state) {
        ctx.player().getInventory().selected = new ToolSet(ctx.player()).getBestSlot(state.getBlock(), false);
    }

    private PathingCommand breakBlock(BlockPos pos) {
        BlockState state = ctx.world().getBlockState(pos);
        Optional<Rotation> rot = RotationUtils.reachable(ctx, pos);
        if (!rot.isPresent()) {
            return null;
        }
        baritone.getLookBehavior().updateTarget(rot.get(), true);
        selectBestToolFor(state);
        if (ctx.isLookingAt(pos) || ctx.playerRotations().isReallyCloseTo(rot.get())) {
            baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_LEFT, true);
        }
        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
    }

    private PathingCommand breakReachableLog() {
        BlockPos feet = ctx.playerFeet();
        Vec3 eyes = ctx.player().getEyePosition();
        double reach = ctx.playerController().getBlockReachDistance() + 1;
        List<BlockPos> near = new ArrayList<>();
        for (BlockPos pos : treeLogs) {
            if (pos.getCenter().distanceToSqr(eyes) <= reach * reach) {
                near.add(pos);
            }
        }
        // bottom up, like a player would: base first, then the trunk; logs under our feet last so we don't drop
        near.sort(Comparator
                .comparingInt((BlockPos pos) -> pos.getY() < feet.getY() ? 1 : 0)
                .thenComparingInt(BlockPos::getY)
                .thenComparingDouble(pos -> pos.getCenter().distanceToSqr(eyes)));
        for (BlockPos pos : near) {
            BlockState state = ctx.world().getBlockState(pos);
            if (MovementHelper.avoidBreaking(baritone.bsi, pos.getX(), pos.getY(), pos.getZ(), state)) {
                continue;
            }
            PathingCommand breaking = breakBlock(pos);
            if (breaking != null) {
                return breaking;
            }
        }
        return null;
    }

    private PathingCommand path(Goal goal) {
        CalculationContext context = new CalculationContext(baritone, true);
        // the pathfinder only walks; climbing is done by pillarStep, so it must never plan placing or parkour
        context.hasThrowaway = false;
        context.allowParkour = false;
        context.allowParkourPlace = false;
        context.allowParkourAscend = false;
        return new PathingCommandContext(goal, PathingCommandType.REVALIDATE_GOAL_AND_PATH, context);
    }

    private void finishTree() {
        treesDone++;
        logDirect("Tree " + treesDone + (treesWanted > 0 ? "/" + treesWanted : "") + " done");
        beginCleanup();
    }

    private void abandonTree() {
        blacklist.add(treeBase);
        blacklist.addAll(treeLogs);
        beginCleanup();
    }

    private void beginCleanup() {
        treeLogs = null;
        cleanup = true;
        cleanupTicks = 0;
    }

    /**
     * Remembers every log that shows up near the player and wasn't there when the tree started: those are the
     * scaffolding logs placed while climbing.
     */
    private void trackPlacedLogs() {
        Level world = ctx.world();
        naturalLogs.removeIf(pos -> !world.getBlockState(pos).is(BlockTags.LOGS)); // broken, a log placed there later is ours
        placedLogs.removeIf(pos -> !world.getBlockState(pos).is(BlockTags.LOGS));
        BlockPos feet = ctx.playerFeet();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                for (int dy = -4; dy <= 1; dy++) {
                    pos.set(feet.getX() + dx, feet.getY() + dy, feet.getZ() + dz);
                    if (world.getBlockState(pos).is(BlockTags.LOGS) && !naturalLogs.contains(pos)) {
                        placedLogs.add(pos.immutable());
                    }
                }
            }
        }
    }

    /**
     * Breaks the scaffolding logs from the top down. When standing on top this digs the block under the feet and drops
     * one block onto the next one, instead of jumping off the pillar.
     *
     * @return the command to run this tick, or null when there is nothing left to take down
     */
    private PathingCommand cleanupStep(boolean isSafeToCancel) {
        Level world = ctx.world();
        placedLogs.removeIf(pos -> !world.getBlockState(pos).is(BlockTags.LOGS));
        if (placedLogs.isEmpty() || ++cleanupTicks > CLEANUP_MAX_TICKS) {
            placedLogs.clear();
            return null;
        }
        if (!isSafeToCancel || !ctx.player().onGround()) {
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE); // wait for the landing
        }
        Vec3 eyes = ctx.player().getEyePosition();
        double reach = ctx.playerController().getBlockReachDistance() + 1;
        List<BlockPos> candidates = new ArrayList<>();
        for (BlockPos pos : placedLogs) {
            if (pos.getCenter().distanceToSqr(eyes) <= reach * reach) {
                candidates.add(pos);
            }
        }
        candidates.sort(Comparator
                .comparingInt((BlockPos pos) -> -pos.getY())
                .thenComparingDouble(pos -> pos.getCenter().distanceToSqr(eyes)));
        for (BlockPos pos : candidates) {
            PathingCommand breaking = breakBlock(pos);
            if (breaking != null) {
                return breaking;
            }
        }
        // whatever is left is out of reach, leave it
        placedLogs.clear();
        return null;
    }

    private void snapshotNaturalLogs(Level world, BlockPos base) {
        naturalLogs.clear();
        placedLogs.clear();
        int r = TREE_MAX_HORIZONTAL + 3;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int x = base.getX() - r; x <= base.getX() + r; x++) {
            for (int z = base.getZ() - r; z <= base.getZ() + r; z++) {
                for (int y = base.getY() - 1; y <= base.getY() + TREE_MAX_HEIGHT + 2; y++) {
                    pos.set(x, y, z);
                    if (world.getBlockState(pos).is(BlockTags.LOGS)) {
                        naturalLogs.add(pos.immutable());
                    }
                }
            }
        }
    }

    private void startPickup() {
        pickupCenter = treeBase;
        pickupTicks = PICKUP_TICKS;
        treeBase = null;
        treeLogs = null;
        naturalLogs.clear();
        placedLogs.clear();
    }

    private boolean findNextTree() {
        Level world = ctx.world();
        BlockPos feet = ctx.playerFeet();
        List<BlockPos> bases = new ArrayList<>();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int dx = -SEARCH_RADIUS; dx <= SEARCH_RADIUS; dx++) {
            for (int dz = -SEARCH_RADIUS; dz <= SEARCH_RADIUS; dz++) {
                if (dx * dx + dz * dz > SEARCH_RADIUS * SEARCH_RADIUS) {
                    continue;
                }
                for (int y = feet.getY() - SEARCH_DOWN; y <= feet.getY() + SEARCH_UP; y++) {
                    pos.set(feet.getX() + dx, y, feet.getZ() + dz);
                    if (!isTargetLog(world.getBlockState(pos))) {
                        continue;
                    }
                    BlockState below = world.getBlockState(pos.below());
                    // a base sits on the ground: not on another log, not floating (branches) and not on leaves
                    if (below.isAir() || below.is(BlockTags.LOGS) || below.is(BlockTags.LEAVES)) {
                        continue;
                    }
                    BlockPos base = pos.immutable();
                    if (!blacklist.contains(base)) {
                        bases.add(base);
                    }
                }
            }
        }
        bases.sort(Comparator.comparingDouble(feet::distSqr));
        for (BlockPos base : bases) {
            Set<BlockPos> logs = floodTree(world, base);
            if (logs != null) {
                treeBase = base;
                treeLogs = logs;
                lastLogCount = logs.size();
                ticksWithoutProgress = 0;
                snapshotNaturalLogs(world, base);
                logDirect("Cutting the tree at " + base.toShortString() + " (" + logs.size() + " logs)");
                return true;
            }
            blacklist.add(base);
        }
        return false;
    }

    /**
     * @return Every log connected to the base (diagonals included), or null if it doesn't look like a natural tree
     */
    private Set<BlockPos> floodTree(Level world, BlockPos base) {
        Set<BlockPos> logs = new HashSet<>();
        ArrayDeque<BlockPos> queue = new ArrayDeque<>();
        logs.add(base);
        queue.add(base);
        int naturalLeaves = 0;
        while (!queue.isEmpty()) {
            BlockPos current = queue.poll();
            for (int dx = -1; dx <= 1; dx++) {
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        if (dx == 0 && dy == 0 && dz == 0) {
                            continue;
                        }
                        BlockPos next = current.offset(dx, dy, dz);
                        if (next.getY() < base.getY() || next.getY() > base.getY() + TREE_MAX_HEIGHT
                                || Math.abs(next.getX() - base.getX()) > TREE_MAX_HORIZONTAL
                                || Math.abs(next.getZ() - base.getZ()) > TREE_MAX_HORIZONTAL
                                || logs.contains(next)) {
                            continue;
                        }
                        BlockState state = world.getBlockState(next);
                        if (isTargetLog(state)) {
                            if (logs.size() < TREE_MAX_LOGS) {
                                logs.add(next);
                                queue.add(next);
                            }
                        } else if (Math.abs(dx) + Math.abs(dy) + Math.abs(dz) == 1 && isNaturalLeaves(state)) {
                            naturalLeaves++;
                        }
                    }
                }
            }
        }
        return naturalLeaves >= MIN_NATURAL_LEAVES ? logs : null;
    }

    private List<BlockPos> dropsNear(BlockPos center) {
        List<BlockPos> drops = new ArrayList<>();
        if (center == null) {
            return drops;
        }
        for (Entity entity : ((ClientLevel) ctx.world()).entitiesForRendering()) {
            if (!(entity instanceof ItemEntity) || !isWantedDrop(((ItemEntity) entity).getItem())) {
                continue;
            }
            BlockPos pos = entity.blockPosition();
            int dx = pos.getX() - center.getX();
            int dz = pos.getZ() - center.getZ();
            if (dx * dx + dz * dz <= PICKUP_RADIUS * PICKUP_RADIUS && Math.abs(pos.getY() - center.getY()) <= 6) {
                drops.add(pos);
            }
        }
        return drops;
    }

    private boolean isTargetLog(BlockState state) {
        return filter == null ? state.is(BlockTags.LOGS) : filter.has(state);
    }

    private static boolean isNaturalLeaves(BlockState state) {
        if (state.is(BlockTags.LEAVES)) {
            return state.hasProperty(LeavesBlock.PERSISTENT) && !state.getValue(LeavesBlock.PERSISTENT);
        }
        // crimson and warped fungi
        return state.is(BlockTags.WART_BLOCKS) || state.is(Blocks.SHROOMLIGHT);
    }

    private static boolean isWantedDrop(ItemStack stack) {
        return stack.is(ItemTags.LOGS) || stack.is(ItemTags.SAPLINGS) || stack.is(Items.APPLE) || stack.is(Items.STICK);
    }

    /**
     * While woods is active these are the only blocks used to pillar and bridge, in place of acceptableThrowawayItems
     */
    public static boolean isScaffoldItem(ItemStack stack) {
        return stack.is(ItemTags.LOGS);
    }
}

package net.aulcolonies.integration.fabric;

import net.aulcolonies.village.Village;
import net.aulcolonies.village.Zone;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.entity.BannerBlockEntity;
import net.minecraft.world.level.gamerules.GameRules;

import java.util.Locale;
import java.util.Set;

/** Прямая штольня по именному знамени. Состояние проходки определяется блоками, включая факелы. */
final class MinerWork implements CitizenJob {
    private static final int LENGTH = 24;
    private record Entrance(BlockPos pos, Direction direction) {}
    record Step(BlockPos target, BlockPos stand, boolean light) {}

    private final ConstructionSites sites;
    private final JobSupply supply = new JobSupply();
    private final ToolSupply pickaxe = new ToolSupply(ToolSupply.Kind.MINING_PICKAXE);
    private final WarehouseDelivery delivery = new WarehouseDelivery(
            stack -> !stack.is(ItemTags.VILLAGER_PICKS_UP) && !stack.is(ItemTags.PICKAXES) && !stack.is(Items.TORCH), stack -> 0);
    private final WalkProgress walk = new WalkProgress();
    private boolean fetching;
    private Step step;
    private long retry;

    MinerWork(ConstructionSites sites) { this.sites = sites; }

    private static Direction direction(BannerBlockEntity banner) {
        if (banner.getCustomName() == null) return null;
        return switch (banner.getCustomName().getString().strip().toLowerCase(Locale.ROOT)) {
            case "шахта север", "mine north" -> Direction.NORTH;
            case "шахта юг", "mine south" -> Direction.SOUTH;
            case "шахта запад", "mine west" -> Direction.WEST;
            case "шахта восток", "mine east" -> Direction.EAST;
            default -> null;
        };
    }

    static Step find(ServerLevel level, Village village) {
        var center = village.center();
        int r = Math.min(64, village.radius());
        var entrances = new java.util.ArrayList<Entrance>();
        for (int cx = (center.x() - r) >> 4; cx <= (center.x() + r) >> 4; cx++) {
            for (int cz = (center.z() - r) >> 4; cz <= (center.z() + r) >> 4; cz++) {
                var chunk = level.getChunkSource().getChunkNow(cx, cz);
                if (chunk == null) continue;
                for (var entity : chunk.getBlockEntities().values()) {
                    if (!(entity instanceof BannerBlockEntity banner)) continue;
                    var dir = direction(banner);
                    var pos = banner.getBlockPos();
                    if (dir != null && Math.abs(pos.getX() - center.x()) <= r && Math.abs(pos.getZ() - center.z()) <= r
                            && Math.abs(pos.getY() - center.y()) <= 20
                            && CitizenController.inside(village, pos.getX(), pos.getZ()))
                        entrances.add(new Entrance(pos, dir));
                }
            }
        }
        entrances.sort(java.util.Comparator.comparing(Entrance::pos));
        for (var entry : entrances.stream().limit(8).toList()) {
            var next = next(level, village, entry);
            if (next != null) return next;
        }
        return null;
    }

    private static Step next(ServerLevel level, Village village, Entrance entry) {
        var zones = ZoneBanners.of(level, village);
        for (int i = 1; i <= LENGTH; i++) {
            var feet = entry.pos().relative(entry.direction(), i);
            int x = feet.getX(), z = feet.getZ();
            if (!CitizenController.inside(village, x, z) || !level.isLoaded(feet)
                    || Zone.blocksWork(zones, x, z, x, z)
                    || !level.getBlockState(feet.below()).isFaceSturdy(level, feet.below(), Direction.UP)
                    || !level.getBlockState(feet.above(2)).isFaceSturdy(level, feet.above(2), Direction.DOWN)
                    || level.getBlockState(feet.above(2)).getBlock() instanceof FallingBlock) return null;
            var stand = feet.relative(entry.direction().getOpposite());
            for (var pos : new BlockPos[] {feet.above(), feet}) {
                var state = level.getBlockState(pos);
                if (state.isAir() || (pos.equals(feet) && state.is(Blocks.TORCH))) continue;
                if (state.hasBlockEntity() || ProtectedBlocks.isProtected(level, pos)
                        || !(state.is(Blocks.STONE) || state.is(Blocks.DEEPSLATE) || state.is(Blocks.TUFF)
                        || state.is(Blocks.GRANITE) || state.is(Blocks.DIORITE) || state.is(Blocks.ANDESITE)
                        || state.is(BlockTags.COAL_ORES) || state.is(BlockTags.IRON_ORES) || state.is(BlockTags.COPPER_ORES))) return null;
                for (var side : Direction.values()) {
                    var near = pos.relative(side);
                    if (!level.isLoaded(near) || !level.getFluidState(near).isEmpty()) return null;
                }
                return new Step(pos, stand, false);
            }
            if (i % 6 == 0 && level.getBlockState(feet).isAir()) {
                if (ProtectedBlocks.isProtected(level, feet) || !Blocks.TORCH.defaultBlockState().canSurvive(level, feet)) return null;
                return new Step(feet, stand, true);
            }
        }
        return null;
    }

    public void tick(ServerLevel level, Villager worker, Village village, WarehouseJournal warehouses) {
        long now = level.getGameTime();
        if (CitizenJob.offDuty(level, worker) || now < retry) return;
        if (delivery.target() != null) {
            if (delivery.tick(level, worker, village, warehouses) != WarehouseDelivery.Result.WALKING) {
                delivery.clear();
                retry = now + 40;
            }
            return;
        }
        if (fetching) {
            fetching = pickaxe.tick(level, worker, village, warehouses) == ToolSupply.Result.WALKING;
            return;
        }
        if (supply.walking()) {
            supply.tick(level, worker, village, warehouses);
            return;
        }
        if (step == null) {
            retry = now + 40;
            var next = find(level, village);
            if (delivery.needed(worker, next == null ? 1 : 12)) {
                if (delivery.start(level, worker, village, warehouses, Set.of())) retry = now;
                return;
            }
            if (next == null || !level.getGameRules().get(GameRules.MOB_GRIEFING)) return;
            if (next.light() && worker.getInventory().countItem(Items.TORCH) == 0) {
                if (supply.start(level, worker, village, warehouses, sites, Items.TORCH, 1)) retry = now;
                return;
            }
            if (!next.light() && pickaxe.held(worker).isEmpty()) {
                if (sites.economy() != null) fetching = pickaxe.start(level, worker, village, warehouses,
                        sites.economy().ledger(village.id()), Set.of());
                if (fetching) retry = now;
                return;
            }
            step = next;
            walk.start(level);
            retry = now;
        }
        if (!CitizenJob.close(worker, step.stand(), 1.5)) {
            if (walk.failed(level, worker, step.stand())) {
                release(worker);
                retry = now + 200;
            } else CitizenJob.walk(worker, step.stand(), 0);
            return;
        }
        var current = step;
        step = null;
        retry = now + 20;
        if (!level.getGameRules().get(GameRules.MOB_GRIEFING) || !current.equals(find(level, village))) return;
        var pos = current.target();
        CitizenJob.look(worker, pos);
        if (current.light()) {
            if (worker.getInventory().countItem(Items.TORCH) > 0 && level.setBlockAndUpdate(pos, Blocks.TORCH.defaultBlockState()))
                worker.getInventory().removeItemType(Items.TORCH, 1);
            return;
        }
        var tool = pickaxe.held(worker);
        var state = level.getBlockState(pos);
        if (tool.isEmpty() || !tool.isCorrectToolForDrops(state)) {
            retry = now + 200;
            return;
        }
        var drops = Block.getDrops(state, level, pos, null, worker, tool);
        if (!level.destroyBlock(pos, false, worker)) return;
        ToolSupply.wear(level, worker, tool);
        for (var drop : drops) {
            var rest = worker.getInventory().addItem(drop);
            if (!rest.isEmpty()) Block.popResource(level, worker.blockPosition(), rest);
        }
        worker.swing(InteractionHand.MAIN_HAND);
    }

    public void release(Villager worker) {
        supply.release();
        pickaxe.release();
        delivery.clear();
        fetching = false;
        step = null;
        CitizenJob.super.release(worker);
    }

    public String stage() {
        return fetching ? "TOOL" : supply.walking() ? "SUPPLY" : delivery.target() != null ? "DEPOSIT"
                : step == null ? "SEARCH" : step.light() ? "LIGHT" : "DIG";
    }
}

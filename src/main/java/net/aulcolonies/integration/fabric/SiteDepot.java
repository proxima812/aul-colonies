package net.aulcolonies.integration.fabric;

import net.aulcolonies.economy.ReservationLedger;
import net.aulcolonies.village.Village;
import net.aulcolonies.warehouse.ContainerRegistry;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.shapes.CollisionContext;

/** Подвоз одного свободного сундука. К собственному резерву стройки доступа нет. */
record SiteDepot(ReservationLedger ledger) implements WarehouseWithdrawal.Task {
    static final String ITEM = "minecraft:chest";
    static final String OWNER = "need:site_buffer";

    public String owner() { return OWNER; }
    public String placeholder(String item) { return ""; }
    public boolean accepts(ItemStack stack) { return stack.getComponentsPatch().isEmpty(); }

    static boolean allowed(ServerLevel level, Village village, WarehouseJournal journal) {
        return level.getGameRules().get(GameRules.MOB_GRIEFING) && journal.writable()
                && journal.containers().forVillage(village.id().value()).size() < ContainerRegistry.MAX_PER_VILLAGE
                && journal.containers().containers().size() < ContainerRegistry.MAX_TOTAL;
    }

    /** По четыре варианта у углов. Центр прохода к зданию оставляем свободным. */
    static BlockPos find(ServerLevel level, Village village, WarehouseJournal journal, BuildSite site, ConstructionSites sites) {
        if (!allowed(level, village, journal)) return null;
        var bounds = site.bounds();
        var survey = VillagePlots.survey(level, bounds.min().getX(), bounds.min().getZ(), 1, journal)
                .with(sites.openAreas(site.dimension()));
        for (int offset = 2; offset <= 5; offset++) {
            for (int x : new int[]{bounds.min().getX() - offset, bounds.max().getX() + offset}) {
                for (int z : new int[]{bounds.min().getZ() - offset, bounds.max().getZ() + offset}) {
                    if (Math.abs(x - bounds.min().getX()) > VillagePlots.MARGIN
                            || Math.abs(z - bounds.min().getZ()) > VillagePlots.MARGIN) continue;
                    if (survey.forbidden().stream().anyMatch(box -> x >= box.minX() && x <= box.maxX()
                            && z >= box.minZ() && z <= box.maxZ())) continue;
                    for (int dy = 2; dy >= -2; dy--) {
                        var pos = new BlockPos(x, bounds.min().getY() + dy, z);
                        if (clear(level, village, pos)) return pos;
                    }
                }
            }
        }
        return null;
    }

    private static boolean clear(ServerLevel level, Village village, BlockPos pos) {
        if (!SettlementContainers.inside(village, pos) || !level.isLoaded(pos)) return false;
        var ground = level.getBlockState(pos.below());
        if (!ground.is(Blocks.GRASS_BLOCK) && !ground.is(Blocks.DIRT) && !ground.is(Blocks.STONE)
                && !ground.is(Blocks.SAND) && !ground.is(Blocks.GRAVEL)) return false;
        if (!level.getBlockState(pos).isAir() || !level.getBlockState(pos.above()).isAir()) return false;
        for (var side : Direction.Plane.HORIZONTAL) {
            var neighbor = pos.relative(side);
            if (!level.isLoaded(neighbor) || level.getBlockState(neighbor).is(Blocks.CHEST)) return false;
        }
        return true;
    }

    static boolean place(ServerLevel level, Villager worker, Village village, WarehouseJournal journal, BlockPos pos) {
        var state = Blocks.CHEST.defaultBlockState();
        if (!level.isUnobstructed(state, pos, CollisionContext.empty())) return false;
        var inventory = worker.getInventory();
        for (int i = 0; i < inventory.getContainerSize(); i++) {
            var stack = inventory.getItem(i);
            if (!stack.is(Items.CHEST) || !stack.getComponentsPatch().isEmpty()) continue;
            if (!level.setBlockAndUpdate(pos, state)) return false;
            boolean registered = SettlementContainers.register(level, village, journal, pos).outcome().success();
            if (!registered && level.removeBlock(pos, false)) return false;
            stack.shrink(1);
            inventory.setChanged();
            worker.swing(InteractionHand.MAIN_HAND);
            return registered;
        }
        return false;
    }
}

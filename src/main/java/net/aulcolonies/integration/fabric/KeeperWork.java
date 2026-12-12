package net.aulcolonies.integration.fabric;

import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.village.Village;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.Item;

import java.util.IdentityHashMap;

/** Кладовщик объединяет обычные стопки в пределах одного контейнера, без груза в инвентаре жителя. */
final class KeeperWork implements CitizenJob {
    private final WalkProgress walk = new WalkProgress();
    private WarehouseContainers.Pair target;
    private int cursor;
    private long retry;
    private long nextWalk;

    static boolean canCompact(ServerLevel level, Village village, WarehouseJournal journal) {
        var storage = WarehouseContainers.forVillage(village, journal);
        return find(level, storage, 0) >= 0;
    }

    private static int find(ServerLevel level, WarehouseContainers storage, int start) {
        var pairs = storage.pairs();
        for (int offset = 0; offset < pairs.size(); offset++) {
            int index = (start + offset) % pairs.size();
            var access = storage.open(level, pairs.get(index));
            if (access.status() == WarehouseContainers.Status.AVAILABLE && merge(access.container(), false)) return index;
        }
        return -1;
    }

    /** При поиске только проверяем возможность. При подходе выбираем обе ячейки заново. */
    private static boolean merge(Container chest, boolean apply) {
        var partial = new IdentityHashMap<Item, Integer>();
        for (int slot = 0; slot < chest.getContainerSize(); slot++) {
            var stack = chest.getItem(slot);
            if (stack.isEmpty() || stack.getCount() >= stack.getMaxStackSize() || !stack.getComponentsPatch().isEmpty()) continue;
            var first = partial.putIfAbsent(stack.getItem(), slot);
            if (first == null) continue;
            if (apply) {
                var destination = chest.getItem(first);
                int moved = Math.min(stack.getCount(), destination.getMaxStackSize() - destination.getCount());
                destination.grow(moved);
                stack.shrink(moved);
                chest.setChanged();
            }
            return true;
        }
        return false;
    }

    @Override
    public void tick(ServerLevel level, Villager worker, Village village, WarehouseJournal journal) {
        long now = level.getGameTime();
        if (!journal.writable() || !level.dimension().identifier().toString().equals(village.center().dimension())
                || CitizenJob.offDuty(level, worker)) {
            if (target != null) release(worker);
            return;
        }
        if (now < retry) return;
        if (target == null) {
            retry = now + 100;
            if (!CitizenRoles.pinned(worker)) {
                var stock = WarehouseStock.read(level, village, journal);
                if (stock.unloaded() != 0 || !stock.capacity().low()) return;
            }
            var storage = WarehouseContainers.forVillage(village, journal);
            int index = find(level, storage, cursor);
            if (index < 0) return;
            target = storage.pairs().get(index);
            // Если путь перекрыт, следующий поиск начнётся с другого сундука.
            cursor = index + 1;
            walk.start(level);
            nextWalk = now;
            retry = now;
        }
        var pos = target.left();
        if (!CitizenJob.close(worker, pos, 2.5)) {
            if (level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) == null || walk.failed(level, worker, pos)) {
                release(worker);
                retry = now + 40;
            } else if (now >= nextWalk) {
                CitizenJob.walk(worker, pos, 1);
                nextWalk = now + 10;
            }
            return;
        }
        var storage = WarehouseContainers.forVillage(village, journal);
        if (storage.pairs().contains(target)) {
            var access = storage.open(level, target);
            if (access.status() == WarehouseContainers.Status.AVAILABLE && merge(access.container(), true)) {
                worker.swing(InteractionHand.MAIN_HAND);
            }
        }
        release(worker);
        retry = now + 20;
    }

    @Override
    public void release(Villager worker) {
        target = null;
        CitizenJob.super.release(worker);
    }

    @Override
    public String stage() { return target == null ? "SEARCH" : "COMPACT"; }
}

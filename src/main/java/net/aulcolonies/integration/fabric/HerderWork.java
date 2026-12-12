package net.aulcolonies.integration.fabric;

import net.aulcolonies.village.Village;
import net.aulcolonies.village.Zone;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.gamerules.GameRules;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Set;

/**
 * Держит малое стадо, забирает свободные яйца и сдаёт их на склад. Назначается вручную или планировщиком, когда у деревни
 * есть конюшня; тогда сначала занимается лошадьми ({@link StableWork}, M8).
 */
final class HerderWork implements CitizenJob {
    private final ConstructionSites sites;
    private final StableWork stable;
    private final JobSupply supply = new JobSupply();
    private final WarehouseDelivery delivery = new WarehouseDelivery(stack -> stack.is(Items.EGG), stack -> 0);
    private final WalkProgress walk = new WalkProgress();
    private Entity target;
    private Animal mate;
    private long retry;

    HerderWork(ConstructionSites sites) {
        this.sites = sites;
        this.stable = new StableWork(sites);
    }

    private static Item feed(Animal animal) {
        if (animal.getType() == EntityType.COW) return Items.WHEAT;
        if (animal.getType() == EntityType.PIG) return Items.CARROT;
        if (animal.getType() == EntityType.CHICKEN) return Items.WHEAT_SEEDS;
        return null;
    }

    private static boolean ready(Animal animal) {
        return animal.getAge() == 0 && animal.canFallInLove() && !animal.isInLove();
    }

    private static boolean free(ItemEntity drop) {
        return drop.getItem().is(Items.EGG) && drop.getOwner() == null && !drop.hasPickUpDelay();
    }

    private static boolean allowed(ServerLevel level, Village village, Entity entity) {
        return entity.isAlive() && !entity.isRemoved() && entity.level() == level
                && CitizenController.inside(village, entity.getBlockX(), entity.getBlockZ())
                && !Zone.noCut(ZoneBanners.of(level, village), entity.getBlockX(), entity.getBlockZ());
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
        if (supply.walking()) {
            supply.tick(level, worker, village, warehouses);
            if (!supply.walking()) retry = now + 20;
            return;
        }
        if (!level.getGameRules().get(GameRules.MOB_GRIEFING)) return;
        if (target == null && stable.tick(level, worker, village, warehouses)) return;
        if (target == null) {
            retry = now + 100;
            if (delivery.needed(worker, 1)) {
                if (delivery.start(level, worker, village, warehouses, Set.of())) retry = now;
                return;
            }
            var box = worker.getBoundingBox().inflate(24, 6, 24);
            var drops = new ArrayList<ItemEntity>();
            level.getEntities(EntityTypeTest.forClass(ItemEntity.class), box, e -> free(e) && allowed(level, village, e), drops, 16);
            target = drops.stream().min(Comparator.comparingDouble(e -> worker.distanceToSqr(e))).orElse(null);
            if (target == null) {
                var herd = new ArrayList<Animal>();
                level.getEntities(EntityTypeTest.forClass(Animal.class), box,
                        a -> feed(a) != null && allowed(level, village, a), herd, 48);
                if (herd.size() >= 48) return;
                herd.sort(Comparator.comparingDouble(a -> worker.distanceToSqr(a)));
                for (var a : herd) {
                    if (!ready(a) || herd.stream().filter(b -> b.getType() == a.getType()).count() >= 8) continue;
                    var other = herd.stream().filter(b -> a != b && a.getType() == b.getType()
                            && ready(b) && a.distanceToSqr(b) <= 16).findFirst().orElse(null);
                    if (other == null) continue;
                    int missing = 2 - worker.getInventory().countItem(feed(a));
                    if (missing > 0) {
                        if (!supply.start(level, worker, village, warehouses, sites, feed(a), missing)) continue;
                        retry = now;
                        return;
                    }
                    target = a;
                    mate = other;
                    break;
                }
            }
            if (target == null) return;
            walk.start(level);
            retry = now;
        }
        if (!allowed(level, village, target) || walk.failed(level, worker, target.blockPosition())) {
            release(worker);
            retry = now + 100;
            return;
        }
        if (worker.distanceToSqr(target) > 6.25 || !worker.hasLineOfSight(target)) {
            CitizenJob.walk(worker, target.blockPosition(), 1);
            return;
        }
        if (target instanceof ItemEntity drop && free(drop)) {
            var rest = worker.getInventory().addItem(drop.getItem().copy());
            if (rest.isEmpty()) drop.discard();
            else drop.setItem(rest);
        } else if (target instanceof Animal animal && mate != null && allowed(level, village, mate)
                && ready(animal) && ready(mate) && animal.distanceToSqr(mate) <= 16) {
            if (worker.distanceToSqr(mate) > 6.25 || !worker.hasLineOfSight(mate)) {
                CitizenJob.walk(worker, mate.blockPosition(), 1);
                return;
            }
            var item = feed(animal);
            if (worker.getInventory().countItem(item) >= 2) {
                worker.getInventory().removeItemType(item, 2);
                animal.setInLove(null);
                mate.setInLove(null);
            }
        }
        release(worker);
        retry = now + 40;
    }

    public void release(Villager worker) {
        stable.release(worker);
        supply.release();
        delivery.clear();
        target = null;
        mate = null;
        CitizenJob.super.release(worker);
    }

    /** B5: шаг, который сход не прерывает (груз, захват, путь к чужой деревне). */
    @Override
    public boolean urgent() { return delivery.target() != null; }

    public String stage() {
        if (!stable.stage().isEmpty()) return stable.stage();
        return supply.walking() ? "SUPPLY" : delivery.target() != null ? "DEPOSIT"
                : target == null ? "SEARCH" : mate == null ? "COLLECT" : "FEED";
    }
}

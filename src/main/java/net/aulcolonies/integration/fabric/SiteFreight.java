package net.aulcolonies.integration.fabric;

import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.village.Village;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.npc.villager.Villager;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** Один рейс на открытую стройку. Сохраняются только настоящие предметы и признак внутренней перевозки. */
final class SiteFreight {
    private static final String TAG = "aul_colonies.site_freight";
    private final BuildSite site;
    private final WarehouseWithdrawal withdrawal = new WarehouseWithdrawal();
    private final WarehouseDelivery delivery = new WarehouseDelivery(stack -> !stack.is(ItemTags.VILLAGER_PICKS_UP), stack -> 0);
    private Villager courier;
    private WarehouseContainers.Pair buffer;
    private BlockPos spot;
    private final WalkProgress walk = new WalkProgress();
    private boolean needsChest;
    private long waitingSince = -1;
    private long retry;

    SiteFreight(BuildSite site) { this.site = site; }

    static boolean internal(Villager worker) { return worker.getTags().contains(TAG); }
    static void unmark(Villager worker) { worker.removeTag(TAG); }
    boolean needed() { return courier != null || waitingSince >= 0; }
    long waitingSince() { return waitingSince; }
    String stage() {
        if (spot != null) return withdrawal.target() == null ? "SITE_PLACE_CHEST" : "SITE_FETCH_CHEST";
        return withdrawal.target() == null ? "SITE_DELIVER" : "SITE_FETCH";
    }

    boolean needsChest() { return needsChest; }

    private boolean live(ServerLevel level) {
        return courier != null && courier.isAlive() && level.getEntity(courier.getUUID()) == courier
                && CitizenRoles.belongs(courier, site.village())
                && CitizenRoles.get(courier).orElse(null) == Profession.COURIER;
    }

    Map<String, Integer> inTransit(ServerLevel level) {
        return live(level) && internal(courier) ? BuilderWork.carried(courier) : Map.of();
    }

    private static boolean near(BuildSite.Bounds bounds, BlockPos pos) {
        int dx = Math.max(0, Math.max(bounds.min().getX() - pos.getX(), pos.getX() - bounds.max().getX()));
        int dz = Math.max(0, Math.max(bounds.min().getZ() - pos.getZ(), pos.getZ() - bounds.max().getZ()));
        return (long) dx * dx + (long) dz * dz <= 64 && Math.abs(pos.getY() - bounds.min().getY()) <= 4;
    }

    private record Route(WarehouseContainers.Pair target, Set<BlockPos> sources, Set<BlockPos> skip, TreeMap<String, Long> wants) {}

    /** Ближние контейнеры всех строек исключены из источников, иначе два курьера гоняли бы груз туда и обратно. */
    private Route route(ServerLevel level, Village village, WarehouseJournal journal, List<BuildSite> open) {
        if (!site.open() || !site.loaded(level) || !journal.writable()) return null;
        var wants = new TreeMap<String, Long>();
        for (var entry : site.ledger().reservations()) {
            if (entry.owner().equals(site.owner())) wants.put(entry.itemId(), entry.count());
        }
        if (wants.isEmpty()) return null;
        var storage = WarehouseContainers.forVillage(village, journal);
        var bounds = site.bounds();
        var areas = open.stream().map(BuildSite::bounds).toList();
        var skip = new HashSet<BlockPos>();
        var sources = new HashSet<BlockPos>();
        var offered = new HashSet<String>();
        WarehouseContainers.Pair target = null;
        boolean nearby = false;
        for (var pair : storage.pairs()) {
            boolean local = near(bounds, pair.left()) || near(bounds, pair.right());
            nearby |= local;
            var access = storage.open(level, pair);
            if (access.status() == WarehouseContainers.Status.UNLOADED) return null;
            var chest = access.container();
            if (chest == null) continue;
            boolean protectedSource = areas.stream().anyMatch(area -> near(area, pair.left()) || near(area, pair.right()));
            if (protectedSource) skip.add(pair.left());
            else {
                sources.add(pair.left());
                sources.add(pair.right());
            }
            boolean space = false;
            for (int i = 0; i < chest.getContainerSize(); i++) {
                var stack = chest.getItem(i);
                if (stack.isEmpty()) { space = true; continue; }
                if (stack.is(ItemTags.VILLAGER_PICKS_UP)) continue;
                var item = BuildSite.itemId(stack.getItem());
                if (local) wants.computeIfPresent(item, (key, count) -> count - stack.getCount());
                else if (!protectedSource) offered.add(item);
            }
            if (local && space && (target == null || pair.left().distSqr(site.origin()) < target.left().distSqr(site.origin()))) {
                target = pair;
            }
        }
        wants.entrySet().removeIf(entry -> entry.getValue() <= 0 || !offered.contains(entry.getKey()));
        if (wants.isEmpty()) return null;
        if (target == null) {
            // Не множим сундуки из-за закрытой крышки. Для ремонта и самой стройки склада отдельный буфер не нужен.
            if (nearby || site.repair() || site.blueprint().id().startsWith(VillageDevelopment.WAREHOUSE)
                    || !SiteDepot.allowed(level, village, journal)) return null;
            wants.clear();
            wants.put(SiteDepot.ITEM, 1L);
        }
        return new Route(target, sources, skip, wants);
    }

    /** Обновляется вместе с доской запросов. Перезапуск и выгрузка не оставляют вечного захвата. */
    void refresh(ServerLevel level, Village village, WarehouseJournal journal, List<BuildSite> open, long freeChests) {
        if (live(level)) return;
        if (courier != null) clear();
        var plan = level.getGameTime() < retry ? null : route(level, village, journal, open);
        needsChest = plan != null && plan.target() == null;
        if (plan == null || (needsChest && freeChests <= 0)) waitingSince = -1;
        else if (waitingSince < 0) waitingSince = level.getGameTime();
    }

    boolean start(ServerLevel level, Villager worker, Village village, WarehouseJournal journal, ConstructionSites sites) {
        if (courier != null || waitingSince < 0) return false;
        var plan = route(level, village, journal, sites.open(village.id()));
        waitingSince = -1;
        if (plan == null) return false;
        if (plan.target() == null) {
            spot = SiteDepot.find(level, village, journal, site, sites);
            if (spot == null) return failed(level);
        }
        if (!withdrawal.start(level, worker, village, journal, task(), plan.wants(), plan.skip())) return failed(level);
        courier = worker;
        buffer = plan.target();
        return true;
    }

    /** Возвращает true, пока рейс продолжается. Остаток после отмены или частичной сдачи возвращает курьер. */
    boolean tick(ServerLevel level, Villager worker, Village village, WarehouseJournal journal, ConstructionSites sites) {
        if (courier != worker) return false;
        if (!site.open() || !site.loaded(level) || !journal.writable()) {
            clear();
            return false;
        }
        if (withdrawal.target() != null) {
            var source = withdrawal.target();
            var wants = new TreeMap<String, Long>();
            if (CitizenJob.close(worker, source, 2.5)) {
                var plan = route(level, village, journal, sites.open(village.id()));
                if (plan == null || !java.util.Objects.equals(buffer, plan.target()) || !plan.sources().contains(source)
                        || (spot == null && !worker.addTag(TAG))) return failed(level);
                wants = plan.wants();
            }
            switch (withdrawal.tick(level, worker, village, journal, task(), wants)) {
                case WALKING -> { return true; }
                case TOOK -> {
                    if (spot != null) {
                        needsChest = false;
                        walk.start(level);
                        return true;
                    }
                    delivery.start(level, buffer);
                    site.sync(level, village, journal);
                    return true;
                }
                default -> {
                    unmark(worker);
                    return failed(level);
                }
            }
        }
        if (spot != null) {
            if (!CitizenJob.close(worker, spot, 2.5)) {
                if (!level.isLoaded(spot) || walk.failed(level, worker, spot)) return failed(level);
                CitizenJob.walk(worker, spot, 1);
                return true;
            }
            var plan = route(level, village, journal, sites.open(village.id()));
            if (plan == null || plan.target() != null || !spot.equals(SiteDepot.find(level, village, journal, site, sites))
                    || !SiteDepot.place(level, worker, village, journal, spot)) return failed(level);
            clear();
            return false;
        }
        var result = delivery.tick(level, worker, village, journal);
        if (result == WarehouseDelivery.Result.WALKING) return true;
        if (!delivery.needed(worker, 1)) unmark(worker);
        if (result == WarehouseDelivery.Result.FAILED) retry = level.getGameTime() + 400;
        clear();
        site.sync(level, village, journal);
        return false;
    }

    private WarehouseWithdrawal.Task task() { return spot == null ? site : new SiteDepot(site.ledger()); }

    private boolean failed(ServerLevel level) {
        retry = level.getGameTime() + 400;
        clear();
        return false;
    }

    void release(Villager worker) { if (courier == worker) clear(); }

    void clear() {
        courier = null;
        buffer = null;
        spot = null;
        needsChest = false;
        waitingSince = -1;
        withdrawal.clear();
        delivery.clear();
    }
}

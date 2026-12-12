package net.aulcolonies.integration.fabric;

import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.MigrationRule;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageState;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.WalkTarget;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;

import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Переселение жителей (рост без спавна, {@link MigrationRule}). Раз в {@link #CHECK_TICKS} тиков деревня, где есть свободные
 * кровати и еда, зовёт одного жителя: бездомного поблизости (вне всех территорий) или лишнего из переполненной соседней
 * деревни. Переселенец получает тег с целью и идёт пешком отрезками по {@link #LEG} блоков (только по загруженной
 * местности); на месте он забывает старый дом и рабочее место — ванильный распорядок сам займёт свободную кровать.
 * Отменённое переселение (цель заброшена — поход основания сорван, или путь затянулся) ведёт жителя обратно в его домашнюю
 * деревню тем же тегом (J5).
 */
public final class VillageMigration {
    public static final int CHECK_TICKS = 1200;
    public static final int STEER_TICKS = 100;
    static final String TAG = "aul_colonies.migrant.";
    private static final int LEG = 24;
    private static final int HOMELESS_REACH = 48;
    private static final int DONOR_REACH = 160;
    private static final long GIVE_UP_TICKS = 24000;

    private record Migrant(ServerLevel level, VillageId target, long since) {}

    private final ModBootstrap bootstrap;
    private final Map<UUID, Migrant> migrants = new HashMap<>();
    private int ticks;

    private VillageMigration(ModBootstrap bootstrap) { this.bootstrap = bootstrap; }

    /** Отдельный экземпляр для изолированной сессии (Game Tests): тикается вызовом {@link #tick}. Игра использует {@link #register}. */
    public static VillageMigration create(ModBootstrap bootstrap) {
        return new VillageMigration(java.util.Objects.requireNonNull(bootstrap, "bootstrap"));
    }

    public static void register(ModBootstrap bootstrap) {
        var instances = new IdentityHashMap<MinecraftServer, VillageMigration>();
        ServerLifecycleEvents.SERVER_STARTED.register(server -> instances.put(server, new VillageMigration(bootstrap)));
        ServerLifecycleEvents.SERVER_STOPPED.register(instances::remove);
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            var instance = instances.get(server);
            if (instance != null) instance.tick(server);
        });
    }

    public void tick(MinecraftServer server) {
        ticks++;
        var session = bootstrap.session(server);
        if (session.isEmpty() || !bootstrap.config().general().enabled() || !session.get().citizens().enabled()) return;
        if (ticks % STEER_TICKS == 0) steer(server);
        if (ticks % CHECK_TICKS != CHECK_TICKS / 2) return;
        var development = bootstrap.development(server);
        var economy = bootstrap.economy(server);
        if (development.isEmpty() || economy.isEmpty()) return;
        for (var village : session.get().villages().villages()) {
            if (village.state() != VillageState.ACTIVE) continue;
            var level = CitizenController.level(server, village);
            if (level == null) continue;
            adopt(level, village);
            var plan = development.get().plan(village.id()).filter(last -> last.input().territoryLoaded());
            var mayor = economy.get().governance().report(village.id());
            if (plan.isEmpty() || mayor.isEmpty()) continue;
            int incoming = (int) migrants.values().stream().filter(migrant -> migrant.target().equals(village.id())).count();
            int freeBeds = plan.get().input().freeBeds() - incoming;
            if (!MigrationRule.accepts(freeBeds, mayor.get().input().food(), mayor.get().input().foodNorm())) continue;
            var migrant = homeless(session.get().villages().villages(), level, village);
            if (migrant == null) migrant = donor(session.get().villages().villages(), level, village, development.get());
            if (migrant == null) continue;
            migrant.addTag(TAG + village.id().value());
            migrants.put(migrant.getUUID(), new Migrant(level, village.id(), level.getGameTime()));
            ModConstants.LOGGER.info("[AUL Colonies] Villager {} migrates to village {}", migrant.getUUID(), village.id().value());
        }
    }

    /** Бездомный взрослый житель в {@link #HOMELESS_REACH} блоках от края территории и вне всех территорий. */
    private static Villager homeless(java.util.List<Village> villages, ServerLevel level, Village village) {
        var center = village.center();
        long reach = (long) village.radius() + HOMELESS_REACH;
        var box = new AABB(center.x() - reach, center.y() - 24, center.z() - reach, center.x() + reach + 1, center.y() + 24, center.z() + reach + 1);
        var dimension = level.dimension().identifier().toString();
        for (var villager : level.getEntitiesOfClass(Villager.class, box, villager -> villager.isAlive() && !villager.isBaby())) {
            // Бездомный — без своей кровати: жителя чужого (незарегистрированного) поселения не переманиваем.
            if (migrating(villager) || villager.getBrain().hasMemoryValue(MemoryModuleType.HOME)) continue;
            var point = new VillageLocation(dimension, villager.getBlockX(), villager.getBlockY(), villager.getBlockZ());
            if (villages.stream().noneMatch(other -> other.center().dimension().equals(dimension) && CitizenController.inside(other, point.x(), point.z()))) {
                return villager;
            }
        }
        return null;
    }

    /** Лишний житель переполненной соседней деревни: без закреплённой роли, не мэр, без работы мода или без роли. */
    private static Villager donor(java.util.List<Village> villages, ServerLevel level, Village village, VillageDevelopment development) {
        var dimension = level.dimension().identifier().toString();
        for (var other : villages) {
            if (other.id().equals(village.id()) || other.state() != VillageState.ACTIVE || !other.center().dimension().equals(dimension)) continue;
            long dx = other.center().x() - village.center().x(), dz = other.center().z() - village.center().z();
            if (dx * dx + dz * dz > (long) DONOR_REACH * DONOR_REACH) continue;
            // G17: между враждующими фракциями жители не переселяются.
            if (!net.aulcolonies.governance.Diplomacy.migrates(VillageStates.read(level.getServer()).status(other.id().value(), village.id().value()))) continue;
            var plan = development.plan(other.id()).filter(last -> last.input().territoryLoaded());
            if (plan.isEmpty()) continue;
            var residents = CitizenController.residents(level, other);
            if (!MigrationRule.donates(plan.get().input().freeBeds(), residents.size())) continue;
            for (var villager : residents) {
                if (migrating(villager) || CitizenRoles.pinned(villager) || villager.getTags().contains(VillageGovernance.MAYOR_TAG)) continue;
                var role = CitizenRoles.get(villager).orElse(Profession.UNASSIGNED);
                if (role == Profession.UNASSIGNED) return villager;
            }
        }
        return null;
    }

    /** После рестарта переселенцы с тегом снова ведутся к цели; тег с неизвестной целью снимается. */
    private void adopt(ServerLevel level, Village village) {
        var session = bootstrap.session(level.getServer()).orElseThrow();
        var center = village.center();
        long reach = (long) village.radius() + DONOR_REACH;
        var box = new AABB(center.x() - reach, center.y() - 32, center.z() - reach, center.x() + reach + 1, center.y() + 32, center.z() + reach + 1);
        for (var villager : level.getEntitiesOfClass(Villager.class, box, VillageMigration::migrating)) {
            if (migrants.containsKey(villager.getUUID())) continue;
            for (var tag : java.util.List.copyOf(villager.getTags())) {
                if (!tag.startsWith(TAG)) continue;
                VillageId target;
                try {
                    target = new VillageId(UUID.fromString(tag.substring(TAG.length())));
                } catch (IllegalArgumentException e) {
                    villager.removeTag(tag);
                    continue;
                }
                if (session.villages().find(target).isPresent()) migrants.put(villager.getUUID(), new Migrant(level, target, level.getGameTime()));
                else villager.removeTag(tag);
            }
        }
    }

    static boolean migrating(Villager villager) {
        for (var tag : villager.getTags()) if (tag.startsWith(TAG)) return true;
        return false;
    }

    /**
     * Отменённое переселение (J5): житель вне своей домашней деревни снова получает тег переселения — с целью «домой».
     * Дом, кровать и работа у него не менялись (меняются только на месте), поэтому по прибытии тег просто снимается.
     * Без домашней деревни, при заброшенном доме или если дом и был целью — житель остаётся, где стоит.
     */
    private void home(net.aulcolonies.village.VillageManager villages, ServerLevel level, Villager villager, VillageId cancelled) {
        var home = CitizenRoles.home(villager).filter(id -> !id.equals(cancelled)).flatMap(villages::find)
                .filter(village -> village.state() == VillageState.ACTIVE).orElse(null);
        if (home == null || CitizenController.inside(home, villager.getBlockX(), villager.getBlockZ())) return;
        villager.addTag(TAG + home.id().value());
        migrants.put(villager.getUUID(), new Migrant(level, home.id(), level.getGameTime()));
        ModConstants.LOGGER.info("[AUL Colonies] Villager {} returns home to village {}", villager.getUUID(), home.id().value());
    }

    /** Ведёт переселенцев к цели отрезками; на месте снимает тег и старые дом и работу (при возврате домой — только тег). */
    private void steer(MinecraftServer server) {
        var session = bootstrap.session(server).orElseThrow();
        for (var entry : Map.copyOf(migrants).entrySet()) {
            var migrant = entry.getValue();
            var village = session.villages().find(migrant.target()).orElse(null);
            var entity = migrant.level().getEntity(entry.getKey());
            // Цель заброшена (поход P11/J5 сорван) или путь затянулся — переселение отменяется, и житель идёт домой.
            if (village == null || village.state() == VillageState.ABANDONED || !(entity instanceof Villager villager) || !villager.isAlive()
                    || migrant.level().getGameTime() - migrant.since() > GIVE_UP_TICKS) {
                migrants.remove(entry.getKey());
                if (entity instanceof Villager villager) {
                    villager.removeTag(TAG + migrant.target().value());
                    if (villager.isAlive()) home(session.villages(), migrant.level(), villager, migrant.target());
                }
                continue;
            }
            if (CitizenController.inside(village, villager.getBlockX(), villager.getBlockZ())) {
                villager.removeTag(TAG + migrant.target().value());
                // Возврат домой (J5): дом, кровать и работа не менялись — тег снят, и житель снова в своей деревне.
                if (CitizenRoles.home(villager).filter(village.id()::equals).isPresent()) {
                    migrants.remove(entry.getKey());
                    ModConstants.LOGGER.info("[AUL Colonies] Villager {} returned to village {}", villager.getUUID(), village.id().value());
                    continue;
                }
                // Житель теперь принадлежит новой деревне: её обход назначит ему роль, прежняя его больше не считает.
                CitizenRoles.setHome(villager, village.id());
                // Старые кровать и рабочее место освобождаются (POI), иначе они остались бы занятыми навсегда.
                villager.releasePoi(MemoryModuleType.HOME);
                villager.releasePoi(MemoryModuleType.JOB_SITE);
                villager.releasePoi(MemoryModuleType.POTENTIAL_JOB_SITE);
                villager.releasePoi(MemoryModuleType.MEETING_POINT);
                var brain = villager.getBrain();
                brain.eraseMemory(MemoryModuleType.HOME);
                brain.eraseMemory(MemoryModuleType.JOB_SITE);
                brain.eraseMemory(MemoryModuleType.POTENTIAL_JOB_SITE);
                brain.eraseMemory(MemoryModuleType.MEETING_POINT);
                migrants.remove(entry.getKey());
                ModConstants.LOGGER.info("[AUL Colonies] Villager {} settled in village {}", villager.getUUID(), village.id().value());
                continue;
            }
            if (villager.isSleeping()) continue;
            var center = village.center();
            double dx = center.x() - villager.getX(), dz = center.z() - villager.getZ();
            double length = Math.max(1, Math.sqrt(dx * dx + dz * dz));
            double step = Math.min(LEG, length);
            int x = (int) Math.floor(villager.getX() + dx / length * step), z = (int) Math.floor(villager.getZ() + dz / length * step);
            var chunk = migrant.level().getChunkSource().getChunkNow(x >> 4, z >> 4);
            if (chunk == null) continue;
            var waypoint = new BlockPos(x, chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x & 15, z & 15) + 1, z);
            villager.getBrain().setMemory(MemoryModuleType.WALK_TARGET, new WalkTarget(waypoint, 0.6f, 2));
        }
    }
}

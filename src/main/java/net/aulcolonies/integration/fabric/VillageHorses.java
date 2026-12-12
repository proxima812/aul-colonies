package net.aulcolonies.integration.fabric;

import net.aulcolonies.construction.WoodSpecies;
import net.aulcolonies.village.Village;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityEvent;
import net.minecraft.world.entity.animal.equine.Horse;
import net.minecraft.world.phys.AABB;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Лошади деревни (M8): конюшни по меткам построек ({@link BuildingMarkers}) и стадо по тегам сущностей. Лошадь деревни —
 * ванильная {@link Horse} с тегом {@code aul_colonies.horse.village.<id>}; взрослую животновод приручает от имени деревни
 * (без хозяина-игрока). У каждой лошади деревни есть «дом»
 * ({@link net.minecraft.world.entity.Mob#setHomeTo}) у ближайшей конюшни: ванильная прогулка не уводит её от дома дальше
 * {@link #HOME_RADIUS}, а тег и дом сохраняются вместе с сущностью, поэтому схема сохранений мода не меняется.
 *
 * <p>Для конницы (M9): {@link #saddled} — осёдланные взрослые лошади деревни без всадника. Отбившиеся дальше
 * {@link #MARGIN} (лошадь погибшего всадника) находятся по тегу в {@link #STRAY_MARGIN} блоках вокруг территории
 * ({@link #strays}, только загруженные сущности) и идут к конюшне отрезками ({@link #sendHome}). Серверный поток.
 */
final class VillageHorses {
    static final String STABLE = "aul_colonies:stable";
    /** Предел стада на одну конюшню. */
    static final int PER_STABLE = 4;
    /** Взрослых жителей, с которых план развития строит первую конюшню. */
    static final int STABLE_ADULTS = 8;
    static final int HOME_RADIUS = 12;
    /** Лошади ищутся в территории и в стольких блоках вокруг: так находятся отбившиеся. */
    static final int MARGIN = 24;
    /** Отбившиеся лошади деревни ищутся по тегу и дальше {@link #MARGIN} — в стольких блоках вокруг территории. */
    static final int STRAY_MARGIN = 64;
    /** Шаг пути лошади к конюшне: дальняя цель вне дальности пути лошади не строится. */
    private static final int HOME_STEP = 16;
    static final String TAG = "aul_colonies.horse";
    private static final String VILLAGE = TAG + ".village.";

    private VillageHorses() {}

    /** Чертёж конюшни, в том числе вариант с другой породой дерева. */
    static boolean isStable(String blueprint) {
        return STABLE.equals(blueprint) || WoodSpecies.variant(blueprint).map(variant -> STABLE.equals(variant.base())).orElse(false);
    }

    /** Достроенные конюшни деревни с загруженными метками. */
    static List<BuildingMarkers.Building> stables(ServerLevel level, Village village) {
        return BuildingMarkers.of(level, village).stream().filter(building -> isStable(building.blueprint())).toList();
    }

    /** Предел стада: {@link #PER_STABLE} на конюшню. */
    static int capacity(List<BuildingMarkers.Building> stables) { return stables.size() * PER_STABLE; }

    /** Точка под навесом конюшни 7×5 при любом повороте: метка стоит в меньшем углу площадки. */
    static BlockPos home(BuildingMarkers.Building stable) { return stable.origin().offset(2, 1, 2); }

    static BlockPos nearestHome(List<BuildingMarkers.Building> stables, Entity entity) {
        return stables.stream().map(VillageHorses::home).min(Comparator.comparingDouble(pos -> pos.distToCenterSqr(entity.position())))
                .orElseThrow();
    }

    static boolean member(Horse horse, Village village) {
        return horse.getTags().contains(VILLAGE + village.id().value());
    }

    /** Лошадь помечена какой-либо деревней. */
    static boolean claimed(Horse horse) {
        return horse.getTags().stream().anyMatch(tag -> tag.startsWith(VILLAGE));
    }

    /** Лошадь (и жеребёнок) становится лошадью деревни: тег и дом у конюшни; приручает её затем животновод. */
    static void claim(Horse horse, Village village, BlockPos home) {
        horse.addTag(TAG);
        horse.addTag(VILLAGE + village.id().value());
        horse.setHomeTo(home, HOME_RADIUS);
        horse.setPersistenceRequired();
    }

    /** Приручение от имени деревни, без игрока; сердечки приручения видны клиентам. */
    static void tame(ServerLevel level, Horse horse) {
        if (horse.isTamed()) return;
        horse.setTamed(true);
        level.broadcastEntityEvent(horse, EntityEvent.TAMING_SUCCEEDED);
    }

    /** Всё стадо деревни в территории и в {@link #MARGIN} блоках вокруг (загруженные сущности), по UUID. */
    static List<Horse> herd(ServerLevel level, Village village) {
        String tag = VILLAGE + village.id().value();
        var result = new ArrayList<>(level.getEntitiesOfClass(Horse.class, area(village),
                horse -> horse.isAlive() && horse.getTags().contains(tag)));
        result.sort(Comparator.comparing(Entity::getUUID));
        return result;
    }

    /**
     * Отбившиеся лошади деревни: с её тегом вне {@link #area} и не дальше {@link #STRAY_MARGIN} блоков от края территории
     * (загруженные сущности), по UUID.
     */
    static List<Horse> strays(ServerLevel level, Village village) {
        String tag = VILLAGE + village.id().value();
        var near = area(village, MARGIN);
        var result = new ArrayList<>(level.getEntitiesOfClass(Horse.class, area(village, STRAY_MARGIN),
                horse -> horse.isAlive() && horse.getTags().contains(tag) && !near.contains(horse.position())));
        result.sort(Comparator.comparing(Entity::getUUID));
        return result;
    }

    /** Лошадь идёт к своему «дому» у конюшни отрезками по {@link #HOME_STEP} блоков; без дома — стоит. */
    static void sendHome(Horse horse) {
        if (!horse.hasHome()) return;
        var home = horse.getHomePosition();
        double dx = home.getX() + 0.5 - horse.getX(), dz = home.getZ() + 0.5 - horse.getZ();
        double length = Math.sqrt(dx * dx + dz * dz);
        if (length <= HOME_STEP) {
            horse.getNavigation().moveTo(home.getX() + 0.5, home.getY(), home.getZ() + 0.5, 1.0);
            return;
        }
        double x = horse.getX() + dx / length * HOME_STEP, z = horse.getZ() + dz / length * HOME_STEP;
        horse.getNavigation().moveTo(x, horse.getY(), z, 1.0);
    }

    /** Для конницы (M9): осёдланные приручённые взрослые лошади деревни без всадника и не на поводке, по UUID. */
    static List<Horse> saddled(ServerLevel level, Village village) {
        return herd(level, village).stream().filter(horse -> horse.isTamed() && !horse.isBaby() && horse.isSaddled()
                && !horse.isVehicle() && !horse.isLeashed()).toList();
    }

    static AABB area(Village village) { return area(village, MARGIN); }

    private static AABB area(Village village, int margin) {
        var center = village.center();
        long reach = (long) village.radius() + margin;
        return new AABB(center.x() - reach, center.y() - 32, center.z() - reach, center.x() + reach + 1, center.y() + 32,
                center.z() + reach + 1);
    }
}

package net.aulcolonies.integration.fabric;

import net.aulcolonies.construction.BlueprintTransform;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.phys.AABB;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * Метки построенных домов для ремонта: невидимая сущность {@code minecraft:marker} в точке установки чертежа с тегами
 * поселения, чертежа и преобразования. Хранится вместе с чанком (как метка карьера A32), поэтому схема сохранений мода не
 * меняется. Метку получает только дом, достроенный модом после 2026-12-09.
 */
final class BuildingMarkers {
    static final String TAG = "aul_colonies.building";
    private static final String VILLAGE = TAG + ".village.";
    private static final String BLUEPRINT = TAG + ".blueprint.";
    private static final String TURNS = TAG + ".turns.";
    private static final String MIRROR = TAG + ".mirror";

    record Building(Marker marker, String blueprint, BlockPos origin, BlueprintTransform transform) {}

    private BuildingMarkers() {}

    static void mark(ServerLevel level, VillageId village, String blueprint, BlockPos origin, BlueprintTransform transform) {
        var marker = EntityType.MARKER.create(level, EntitySpawnReason.TRIGGERED);
        if (marker == null) return;
        marker.setPos(origin.getX() + 0.5, origin.getY(), origin.getZ() + 0.5);
        marker.addTag(TAG);
        marker.addTag(VILLAGE + village.value());
        marker.addTag(BLUEPRINT + blueprint);
        marker.addTag(TURNS + transform.turns());
        if (transform.mirror()) marker.addTag(MIRROR);
        level.addFreshEntity(marker);
    }

    /** Постройки поселения с загруженными метками, по UUID метки. Испорченные метки пропускаются. */
    static List<Building> of(ServerLevel level, Village village) {
        var center = village.center();
        long reach = village.radius() + 16L;
        var box = new AABB(center.x() - reach, level.getMinY(), center.z() - reach, center.x() + reach + 1, level.getMaxY(),
                center.z() + reach + 1);
        String villageTag = VILLAGE + village.id().value();
        var result = new ArrayList<Building>();
        var markers = level.getEntities(EntityType.MARKER, box, marker -> marker.getTags().contains(villageTag));
        markers.sort(Comparator.comparing(Entity::getUUID));
        for (var marker : markers) parse(marker).ifPresent(result::add);
        return result;
    }

    private static Optional<Building> parse(Marker marker) {
        String blueprint = null;
        int turns = -1;
        for (var tag : marker.getTags()) {
            if (tag.startsWith(BLUEPRINT)) blueprint = tag.substring(BLUEPRINT.length());
            else if (tag.startsWith(TURNS)) {
                try {
                    turns = Integer.parseInt(tag.substring(TURNS.length()));
                } catch (NumberFormatException ignored) {
                    return Optional.empty();
                }
            }
        }
        if (blueprint == null || turns < 0 || turns > 3) return Optional.empty();
        var transform = new BlueprintTransform(turns, marker.getTags().contains(MIRROR));
        return Optional.of(new Building(marker, blueprint, marker.blockPosition(), transform));
    }
}

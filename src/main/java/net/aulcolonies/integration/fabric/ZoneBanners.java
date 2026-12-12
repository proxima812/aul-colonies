package net.aulcolonies.integration.fabric;

import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.Zone;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.BannerBlockEntity;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Зоны из именных знамён (P4): знамя «Не рубить», «Поле» и т. п. на территории поселения. Обход только загруженных чанков,
 * без загрузки новых; результат поселения кэшируется на {@link #REFRESH_TICKS} тиков игрового времени.
 */
public final class ZoneBanners {
    public static final int REFRESH_TICKS = 200;
    /** Знамя за краем территории тоже действует, если зона задевает её: обход шире на радиус зоны. */
    private static final int MARGIN = Zone.RADIUS;

    private record Cached(long tick, List<Zone> zones) {}

    private static final Map<VillageId, Cached> CACHE = new HashMap<>();

    private ZoneBanners() {}

    /** «Не строить» само по себе не разрешает закладку нового поля. */
    static boolean field(ServerLevel level, Zone zone) {
        if (zone.kind() != Zone.Kind.NO_BUILD) return false;
        var chunk = level.getChunkSource().getChunkNow(zone.x() >> 4, zone.z() >> 4);
        if (chunk == null) return false;
        for (var entity : chunk.getBlockEntities().values()) {
            if (!(entity instanceof BannerBlockEntity banner) || banner.getCustomName() == null) continue;
            var pos = banner.getBlockPos();
            if (pos.getX() != zone.x() || pos.getZ() != zone.z()) continue;
            var name = banner.getCustomName().getString().strip();
            if (name.equalsIgnoreCase("поле") || name.equalsIgnoreCase("field")) return true;
        }
        return false;
    }

    /** Сбрасывает кэш при остановке сервера, чтобы зоны одного мира не попали в другой. */
    public static void register() {
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> CACHE.clear());
    }

    public static List<Zone> of(ServerLevel level, Village village) {
        long now = level.getGameTime();
        var cached = CACHE.get(village.id());
        if (cached != null && now - cached.tick() >= 0 && now - cached.tick() < REFRESH_TICKS) return cached.zones();
        var center = village.center();
        var zones = scan(level, center.x() - village.radius(), center.z() - village.radius(),
                center.x() + village.radius(), center.z() + village.radius());
        CACHE.put(village.id(), new Cached(now, zones));
        return zones;
    }

    /** Все зоны знамён в прямоугольнике (с запасом на радиус зоны); стабильный порядок по координатам. */
    public static List<Zone> scan(ServerLevel level, int minX, int minZ, int maxX, int maxZ) {
        var zones = new ArrayList<Zone>();
        var chunks = level.getChunkSource();
        for (int chunkZ = (minZ - MARGIN) >> 4; chunkZ <= (maxZ + MARGIN) >> 4; chunkZ++) {
            for (int chunkX = (minX - MARGIN) >> 4; chunkX <= (maxX + MARGIN) >> 4; chunkX++) {
                var chunk = chunks.getChunkNow(chunkX, chunkZ);
                if (chunk == null) continue;
                for (var entity : chunk.getBlockEntities().values()) {
                    if (!(entity instanceof BannerBlockEntity banner) || banner.getCustomName() == null) continue;
                    var kind = Zone.parse(banner.getCustomName().getString());
                    if (kind.isEmpty()) continue;
                    var pos = banner.getBlockPos();
                    zones.add(new Zone(kind.get(), pos.getX(), pos.getZ(), Zone.RADIUS));
                }
            }
        }
        zones.sort(Comparator.comparing(Zone::kind).thenComparingInt(Zone::x).thenComparingInt(Zone::z));
        return List.copyOf(zones);
    }
}

package net.aulcolonies.persistence;

import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import net.aulcolonies.warehouse.WarehousePlan;
import net.aulcolonies.worldgen.WarehousePlanner;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

final class WarehousePlanCodec {
    private WarehousePlanCodec() {}
    private static final Codec<Integer> INT = VillageSnapshot.INTEGER;
    private static <E extends Enum<E>> Codec<E> enumeration(Class<E> type) {
        return Codec.STRING.comapFlatMap(value -> {
            try { return DataResult.success(Enum.valueOf(type, value)); }
            catch (IllegalArgumentException e) { return DataResult.error(() -> "Unknown " + type.getSimpleName() + ": " + value); }
        }, Enum::name);
    }
    private static final Codec<WarehousePlanner.Reason> REASON = enumeration(WarehousePlanner.Reason.class);
    private static final Codec<WarehousePlanner.Site> SITE = RecordCodecBuilder.create(i -> i.group(
            INT.fieldOf("x").forGetter(WarehousePlanner.Site::x), INT.fieldOf("floorY").forGetter(WarehousePlanner.Site::floorY),
            INT.fieldOf("z").forGetter(WarehousePlanner.Site::z), INT.fieldOf("turns").forGetter(WarehousePlanner.Site::turns),
            INT.fieldOf("slot").forGetter(WarehousePlanner.Site::slot)).apply(i, WarehousePlanner.Site::new));
    private record Layout(List<WarehousePlanner.Site> sites, WarehousePlanner.Reason reason, Map<WarehousePlanner.Reason, Integer> rejections,
                          int candidates, int heightQueries, int columnQueries) {}
    private static final Codec<WarehousePlanner.Result> LAYOUT = RecordCodecBuilder.<Layout>create(i -> i.group(
            SITE.listOf(0, 3).fieldOf("sites").forGetter(Layout::sites), REASON.fieldOf("reason").forGetter(Layout::reason),
            Codec.unboundedMap(REASON, INT).fieldOf("rejections").forGetter(Layout::rejections),
            INT.fieldOf("candidates").forGetter(Layout::candidates), INT.fieldOf("heightQueries").forGetter(Layout::heightQueries),
            INT.fieldOf("columnQueries").forGetter(Layout::columnQueries)).apply(i, Layout::new)).comapFlatMap(raw -> {
                try { return DataResult.success(new WarehousePlanner.Result(raw.sites, raw.reason, raw.rejections, raw.candidates, raw.heightQueries, raw.columnQueries)); }
                catch (IllegalArgumentException e) { return DataResult.error(e::getMessage); }
            }, plan -> new Layout(plan.sites(), plan.reason(), plan.rejections(), plan.candidates(), plan.heightQueries(), plan.columnQueries()));
    private record Raw(UUID id, String dimension, String structure, int startX, int startZ, int algorithmVersion,
                       int centerX, int centerY, int centerZ, WarehousePlanner.Result layout, List<WarehousePlan.Inspection> inspections, Optional<UUID> villageId) {}
    static final Codec<WarehousePlan> CODEC = RecordCodecBuilder.<Raw>create(i -> i.group(
            VillageSnapshot.UUID_CODEC.fieldOf("id").forGetter(Raw::id), Codec.STRING.fieldOf("dimension").forGetter(Raw::dimension),
            Codec.STRING.fieldOf("structure").forGetter(Raw::structure), INT.fieldOf("startX").forGetter(Raw::startX), INT.fieldOf("startZ").forGetter(Raw::startZ),
            INT.fieldOf("algorithmVersion").forGetter(Raw::algorithmVersion), INT.fieldOf("centerX").forGetter(Raw::centerX),
            INT.fieldOf("centerY").forGetter(Raw::centerY), INT.fieldOf("centerZ").forGetter(Raw::centerZ),
            LAYOUT.fieldOf("layout").forGetter(Raw::layout), enumeration(WarehousePlan.Inspection.class).listOf(0, 3).fieldOf("inspections").forGetter(Raw::inspections),
            VillageSnapshot.UUID_CODEC.optionalFieldOf("villageId").forGetter(Raw::villageId)).apply(i, Raw::new)).comapFlatMap(raw -> {
                try { return DataResult.success(new WarehousePlan(raw.id, raw.dimension, raw.structure, raw.startX, raw.startZ, raw.algorithmVersion,
                        raw.centerX, raw.centerY, raw.centerZ, raw.layout, raw.inspections, raw.villageId)); }
                catch (IllegalArgumentException e) { return DataResult.error(e::getMessage); }
            }, plan -> new Raw(plan.id(), plan.dimension(), plan.structure(), plan.startChunkX(), plan.startChunkZ(), plan.algorithmVersion(),
                    plan.centerX(), plan.centerY(), plan.centerZ(), plan.layout(), plan.inspections(), plan.villageId()));
}

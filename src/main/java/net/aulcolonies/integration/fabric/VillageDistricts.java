package net.aulcolonies.integration.fabric;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.governance.Districts;
import net.aulcolonies.village.Village;
import net.fabricmc.fabric.api.attachment.v1.AttachmentRegistry;
import net.fabricmc.fabric.api.attachment.v1.AttachmentType;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Город и деление на участки в игре (G12). Раз в игровой день {@link VillageGovernance} передаёт жителей территории в
 * {@link #update}: по числу взрослых {@link Districts#count} решает, сколько участков нужно; деление пересчитывается
 * ({@link Districts#divide} по кроватям и меткам построек) только когда это число изменилось. У каждого участка города свои
 * выборы, мэр и заместитель (G13, {@link VillageElections}); приоритеты пока общие для всего поселения.
 *
 * <p><b>Хранение без новой схемы сохранений:</b> {@link Data} — вложение {@code aul_colonies:districts} на чанке центра,
 * рядом с вложениями выборов и членов ({@link VillageElections}, {@link VillageMembers}); сохраняется вместе с чанком.
 * У деревни меньше порога вложения нет — поэтому старые миры и маленькие деревни читаются как «один участок», и деление
 * не меняется после рестарта. Серверный поток.
 */
public final class VillageDistricts {
    /** Деление города: число участков (ступень), взрослых и игровой день при делении, участки. */
    public record Data(int count, int adults, long day, List<Districts.District> districts) {
        static final Codec<Districts.District> DISTRICT = RecordCodecBuilder.create(instance -> instance.group(
                Codec.INT.fieldOf("index").forGetter(Districts.District::index),
                Codec.INT.fieldOf("x").forGetter(Districts.District::x),
                Codec.INT.fieldOf("z").forGetter(Districts.District::z),
                Codec.INT.fieldOf("min_x").forGetter(Districts.District::minX),
                Codec.INT.fieldOf("min_z").forGetter(Districts.District::minZ),
                Codec.INT.fieldOf("max_x").forGetter(Districts.District::maxX),
                Codec.INT.fieldOf("max_z").forGetter(Districts.District::maxZ),
                Codec.INT.fieldOf("beds").forGetter(Districts.District::beds),
                Codec.INT.fieldOf("buildings").forGetter(Districts.District::buildings)).apply(instance, Districts.District::new));
        static final Codec<Data> CODEC = RecordCodecBuilder.create(instance -> instance.group(
                Codec.INT.fieldOf("count").forGetter(Data::count),
                Codec.INT.fieldOf("adults").forGetter(Data::adults),
                Codec.LONG.fieldOf("day").forGetter(Data::day),
                DISTRICT.sizeLimitedListOf(Districts.MAX_DISTRICTS).fieldOf("districts").forGetter(Data::districts))
                .apply(instance, Data::new));

        public Data {
            districts = List.copyOf(districts);
        }

        /** Город — больше одного участка. */
        public boolean city() { return districts.size() > 1; }
    }

    /** Участки и взрослые жители в каждом сейчас (по кровати-дому жителя, без неё — по месту, где он стоит). */
    public record Census(Data data, int[] adults) {}

    public static final AttachmentType<Data> TYPE = AttachmentRegistry.create(
            Identifier.fromNamespaceAndPath(ModConstants.MOD_ID, "districts"), builder -> builder.persistent(Data.CODEC));

    private VillageDistricts() {}

    /** Регистрирует тип вложения до загрузки миров. */
    public static void initialize() {}

    /**
     * Ежедневная проверка (территория загружена): пересчитывает деление, если число участков по числу взрослых изменилось.
     * Город, ставший меньше порога, снова один участок — вложение снимается.
     */
    static void update(ServerLevel level, Village village, List<Villager> all, long today) {
        var chunk = chunk(level, village);
        if (chunk == null) return;
        int adults = (int) all.stream().filter(villager -> !villager.isBaby()).count();
        var stored = valid(chunk.getAttached(TYPE));
        int previous = stored == null ? 1 : stored.count();
        int next = Districts.count(previous, adults);
        if (next == previous) return;
        if (next == 1) {
            chunk.removeAttached(TYPE);
            ModConstants.LOGGER.info("[AUL Colonies] Village {} is no longer a city ({} adults)", village.id().value(), adults);
            return;
        }
        var points = new ArrayList<Districts.Point>();
        for (var bed : VillageDevelopment.bedPositions(level, village)) points.add(new Districts.Point(bed.getX(), bed.getZ(), 1));
        for (var building : BuildingMarkers.of(level, village)) points.add(new Districts.Point(building.origin().getX(), building.origin().getZ(), 0));
        var districts = Districts.divide(next, points);
        if (districts.size() < 2) return; // кроватей и построек не хватает на два участка — проверка повторится завтра
        chunk.setAttached(TYPE, new Data(next, adults, today, districts));
        ModConstants.LOGGER.info("[AUL Colonies] Village {} divided into {} districts ({} adults, {} beds and buildings)",
                village.id().value(), districts.size(), adults, points.size());
    }

    /** Деление поселения; пусто — деревня (один участок) или чанк центра не загружен. */
    public static Optional<Data> read(ServerLevel level, Village village) {
        var chunk = chunk(level, village);
        return chunk == null ? Optional.empty() : Optional.ofNullable(valid(chunk.getAttached(TYPE)));
    }

    /** Деление и взрослые жители участков сейчас; пусто для деревни. Только чтение: чанки не загружаются. */
    public static Optional<Census> census(ServerLevel level, Village village) {
        var data = read(level, village);
        if (data.isEmpty()) return Optional.empty();
        var districts = data.get().districts();
        int[] adults = new int[districts.size()];
        for (var villager : VillageGovernance.villagers(level, village)) {
            if (villager.isBaby()) continue;
            adults[district(level, data.get(), villager) - 1]++;
        }
        return Optional.of(new Census(data.get(), adults));
    }

    /** Номер участка жителя: участок его кровати-дома (память {@code HOME}), без неё — участок, где он стоит. */
    public static int district(ServerLevel level, Data data, Villager villager) {
        var home = villager.getBrain().getMemory(MemoryModuleType.HOME)
                .filter(pos -> pos.dimension().equals(level.dimension())).map(pos -> pos.pos()).orElse(villager.blockPosition());
        return Districts.locate(data.districts(), home.getX(), home.getZ());
    }

    /** Участок с колоколом (G13) — тот, к которому относится центр поселения; его выборы продолжают выборы деревни. */
    public static int bell(Data data, Village village) {
        return Districts.locate(data.districts(), village.center().x(), village.center().z());
    }

    /** Повреждённое деление (нет участков, номера не по порядку) читается как его отсутствие и пересчитывается. */
    private static Data valid(Data data) {
        if (data == null || data.count() < 2 || data.districts().size() < 2) return null;
        for (int index = 0; index < data.districts().size(); index++) {
            if (data.districts().get(index).index() != index + 1) return null;
        }
        return data;
    }

    private static LevelChunk chunk(ServerLevel level, Village village) {
        return level.getChunkSource().getChunkNow(village.center().x() >> 4, village.center().z() >> 4);
    }
}

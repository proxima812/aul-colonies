package net.aulcolonies.persistence;

import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.DynamicOps;
import com.mojang.serialization.codecs.PrimitiveCodec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageManager;
import net.aulcolonies.village.VillageState;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.aulcolonies.warehouse.WarehousePlan;

import java.math.BigDecimal;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Текущий формат 2; формат 1 читается только через явную миграцию. */
public record VillageSnapshot(int schemaVersion, List<Village> villages, List<WarehousePlan> warehousePlans) {
    public static final int SCHEMA_VERSION = 2;
    public VillageSnapshot(int schemaVersion, List<Village> villages) { this(schemaVersion, villages, List.of()); }
    static final Codec<Integer> INTEGER = new PrimitiveCodec<>() {
        @Override public <T> DataResult<Integer> read(DynamicOps<T> ops, T input) {
            return ops.getNumberValue(input).flatMap(number -> {
                try { return DataResult.success(new BigDecimal(number.toString()).intValueExact()); }
                catch (ArithmeticException | NumberFormatException e) { return DataResult.error(() -> "Expected exact int"); }
            });
        }
        @Override public <T> T write(DynamicOps<T> ops, Integer value) { return ops.createInt(value); }
    };
    private static final Codec<Long> LONG = new PrimitiveCodec<>() {
        @Override public <T> DataResult<Long> read(DynamicOps<T> ops, T input) {
            return ops.getNumberValue(input).flatMap(number -> {
                try { return DataResult.success(new BigDecimal(number.toString()).longValueExact()); }
                catch (ArithmeticException | NumberFormatException e) { return DataResult.error(() -> "Expected exact long"); }
            });
        }
        @Override public <T> T write(DynamicOps<T> ops, Long value) { return ops.createLong(value); }
    };
    static final Codec<UUID> UUID_CODEC = Codec.STRING.comapFlatMap(value -> {
        try {
            var uuid = UUID.fromString(value);
            if (!uuid.toString().equalsIgnoreCase(value)) return DataResult.error(() -> "Non-canonical UUID");
            return DataResult.success(uuid);
        } catch (IllegalArgumentException e) { return DataResult.error(() -> "Invalid UUID: " + value); }
    }, UUID::toString);
    private static final Codec<VillageState> STATE = Codec.STRING.comapFlatMap(value -> {
        try { return DataResult.success(VillageState.valueOf(value)); }
        catch (IllegalArgumentException e) { return DataResult.error(() -> "Invalid village state: " + value); }
    }, VillageState::name);
    private static final Codec<VillageLocation> LOCATION = RecordCodecBuilder.<VillageLocation>create(instance -> instance.group(
            Codec.STRING.validate(value -> value.matches("[a-z0-9_.-]+:[a-z0-9/._-]+")
                    ? DataResult.success(value) : DataResult.error(() -> "Invalid dimension ID"))
                    .fieldOf("dimension").forGetter(VillageLocation::dimension),
            INTEGER.fieldOf("x").forGetter(VillageLocation::x),
            INTEGER.fieldOf("y").forGetter(VillageLocation::y),
            INTEGER.fieldOf("z").forGetter(VillageLocation::z)
    ).apply(instance, VillageLocation::new));
    private static final Codec<Set<UUID>> CITIZENS = UUID_CODEC.listOf().comapFlatMap(values -> {
        if (new HashSet<>(values).size() != values.size()) return DataResult.error(() -> "Duplicate citizen UUID");
        return DataResult.success(Set.copyOf(values));
    }, values -> values.stream().sorted().toList());
    private static final Codec<Village> VILLAGE = RecordCodecBuilder.create(instance -> instance.group(
            UUID_CODEC.xmap(VillageId::new, VillageId::value).fieldOf("id").forGetter(Village::id),
            LOCATION.fieldOf("center").forGetter(Village::center),
            INTEGER.validate(value -> value > 0 ? DataResult.success(value) : DataResult.error(() -> "Invalid radius"))
                    .fieldOf("radius").forGetter(Village::radius),
            CITIZENS.optionalFieldOf("citizens", Set.of()).forGetter(Village::citizens),
            STATE.optionalFieldOf("state", VillageState.ACTIVE).forGetter(Village::state),
            LONG.validate(value -> value >= 0 ? DataResult.success(value) : DataResult.error(() -> "Invalid creation tick"))
                    .optionalFieldOf("createdAtGameTick", 0L).forGetter(Village::createdAtGameTick)
    ).apply(instance, Village::new));
    private static final Codec<VillageSnapshot> RAW_CODEC = RecordCodecBuilder.create(instance -> instance.group(
            INTEGER.fieldOf("schemaVersion").forGetter(VillageSnapshot::schemaVersion),
            VILLAGE.listOf().fieldOf("villages").forGetter(VillageSnapshot::villages),
            WarehousePlanCodec.CODEC.listOf(0, WarehouseJournal.MAX_PLANS).fieldOf("warehousePlans").forGetter(VillageSnapshot::warehousePlans)
    ).apply(instance, VillageSnapshot::new));
    public static final Codec<VillageSnapshot> CODEC = RAW_CODEC.validate(snapshot -> validate(snapshot, SCHEMA_VERSION));
    public static final Codec<VillageSnapshot> LEGACY_CODEC = RecordCodecBuilder.<VillageSnapshot>create(instance -> instance.group(
            INTEGER.fieldOf("schemaVersion").forGetter(VillageSnapshot::schemaVersion),
            VILLAGE.listOf().fieldOf("villages").forGetter(VillageSnapshot::villages)
    ).apply(instance, VillageSnapshot::new)).validate(snapshot -> validate(snapshot, 1));

    private static DataResult<VillageSnapshot> validate(VillageSnapshot snapshot, int version) {
        if (snapshot.schemaVersion != version) return DataResult.error(() -> "Unsupported village schema: " + snapshot.schemaVersion);
        if (version == 1 && !snapshot.warehousePlans.isEmpty()) return DataResult.error(() -> "Schema 1 cannot contain warehouse plans");
        var validator = new VillageManager();
        try {
            for (var village : snapshot.villages) validator.register(village);
        } catch (IllegalArgumentException e) { return DataResult.error(e::getMessage); }
        var ids = new HashSet<UUID>();
        var villages = snapshot.villages.stream().map(v -> v.id().value()).collect(java.util.stream.Collectors.toSet());
        var byId = snapshot.villages.stream().collect(java.util.stream.Collectors.toMap(v -> v.id().value(), v -> v));
        for (var plan : snapshot.warehousePlans) {
            if (!ids.add(plan.id())) return DataResult.error(() -> "Duplicate warehouse plan");
            if (plan.villageId().isPresent() && !villages.contains(plan.villageId().orElseThrow())) return DataResult.error(() -> "Unknown linked warehouse village");
            if (plan.villageId().isPresent() && !byId.get(plan.villageId().orElseThrow()).center().dimension().equals(plan.dimension())) return DataResult.error(() -> "Warehouse village dimension mismatch");
        }
        return DataResult.success(snapshot);
    }

    public VillageSnapshot { villages = List.copyOf(villages); warehousePlans = List.copyOf(warehousePlans); }

    public static VillageSnapshot of(VillageManager manager, WarehouseJournal journal) {
        return new VillageSnapshot(SCHEMA_VERSION, manager.villages(), journal.plans());
    }
}

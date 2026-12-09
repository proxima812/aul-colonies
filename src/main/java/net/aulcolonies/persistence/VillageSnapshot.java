package net.aulcolonies.persistence;

import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.DynamicOps;
import com.mojang.serialization.codecs.PrimitiveCodec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import net.aulcolonies.construction.ConstructionJournal;
import net.aulcolonies.economy.EconomyStatistics;
import net.aulcolonies.economy.NeedKind;
import net.aulcolonies.economy.PriorityTable;
import net.aulcolonies.economy.Reservation;
import net.aulcolonies.economy.ReservationJournal;
import net.aulcolonies.economy.ReservationLedger;
import net.aulcolonies.economy.VillagePriorities;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageManager;
import net.aulcolonies.village.VillageState;
import net.aulcolonies.warehouse.ContainerRegistry;
import net.aulcolonies.warehouse.SettlementContainer;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.aulcolonies.warehouse.WarehousePlan;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Текущий формат 6; форматы 1–5 читаются только через явную последовательную миграцию. */
public record VillageSnapshot(int schemaVersion, List<Village> villages, List<WarehousePlan> warehousePlans,
                              List<SettlementContainer> containers, List<ReservationJournal.Saved> reservations,
                              List<ConstructionJournal.Saved> constructions, List<PriorityOverrides> priorities,
                              List<EconomyStatistics.Saved> statistics) {
    public static final int SCHEMA_VERSION = 7;

    /** Переопределения приоритетов категорий одного поселения; значения по умолчанию не хранятся. */
    public record PriorityOverrides(UUID village, Map<NeedKind, Integer> values) {
        public PriorityOverrides {
            java.util.Objects.requireNonNull(village, "village");
            var copy = new EnumMap<NeedKind, Integer>(NeedKind.class);
            copy.putAll(values);
            values = Collections.unmodifiableMap(copy);
        }
    }

    public VillageSnapshot(int schemaVersion, List<Village> villages, List<WarehousePlan> warehousePlans,
                           List<SettlementContainer> containers, List<ReservationJournal.Saved> reservations,
                           List<ConstructionJournal.Saved> constructions) {
        this(schemaVersion, villages, warehousePlans, containers, reservations, constructions, List.of(), List.of());
    }
    public VillageSnapshot(int schemaVersion, List<Village> villages) { this(schemaVersion, villages, List.of()); }
    public VillageSnapshot(int schemaVersion, List<Village> villages, List<WarehousePlan> warehousePlans) {
        this(schemaVersion, villages, warehousePlans, List.of());
    }
    public VillageSnapshot(int schemaVersion, List<Village> villages, List<WarehousePlan> warehousePlans,
                           List<SettlementContainer> containers) {
        this(schemaVersion, villages, warehousePlans, containers, List.of());
    }
    public VillageSnapshot(int schemaVersion, List<Village> villages, List<WarehousePlan> warehousePlans,
                           List<SettlementContainer> containers, List<ReservationJournal.Saved> reservations) {
        this(schemaVersion, villages, warehousePlans, containers, reservations, List.of());
    }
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
    private static final Codec<VillageLocation> BLOCK = RecordCodecBuilder.create(instance -> instance.group(
            INTEGER.fieldOf("x").forGetter(VillageLocation::x),
            INTEGER.fieldOf("y").forGetter(VillageLocation::y),
            INTEGER.fieldOf("z").forGetter(VillageLocation::z)
    ).apply(instance, (x, y, z) -> new VillageLocation("minecraft:overworld", x, y, z)));
    private record RawContainer(UUID village, String dimension, List<VillageLocation> blocks) {}
    static final Codec<SettlementContainer> CONTAINER = RecordCodecBuilder.<RawContainer>create(instance -> instance.group(
            UUID_CODEC.fieldOf("village").forGetter(RawContainer::village),
            Codec.STRING.fieldOf("dimension").forGetter(RawContainer::dimension),
            BLOCK.listOf(1, 2).fieldOf("blocks").forGetter(RawContainer::blocks)
    ).apply(instance, RawContainer::new)).comapFlatMap(raw -> {
        try {
            return DataResult.success(new SettlementContainer(raw.village, raw.blocks.stream()
                    .map(block -> new VillageLocation(raw.dimension, block.x(), block.y(), block.z())).toList()));
        } catch (IllegalArgumentException e) { return DataResult.error(e::getMessage); }
    }, container -> new RawContainer(container.villageId(), container.dimension(), container.blocks()));
    private static final Codec<String> ITEM_ID = Codec.STRING.validate(value -> value.matches("[a-z0-9_.-]+:[a-z0-9/._-]+")
            ? DataResult.success(value) : DataResult.error(() -> "Invalid item ID"));
    private static final Codec<String> OWNER = Codec.STRING.validate(value -> !value.isEmpty()
            && value.length() <= ReservationJournal.MAX_OWNER_LENGTH && ReservationLedger.persistent(value)
            ? DataResult.success(value) : DataResult.error(() -> "Invalid or non-persistent reservation owner"));
    private static final Codec<Long> POSITIVE_LONG = LONG.validate(value -> value > 0
            ? DataResult.success(value) : DataResult.error(() -> "Expected positive long"));
    /** Порядок создания задаётся ID: счётчик монотонный, а записи хранятся по возрастанию ID. */
    private static final Codec<Reservation> RESERVATION = RecordCodecBuilder.create(instance -> instance.group(
            POSITIVE_LONG.fieldOf("id").forGetter(Reservation::id),
            OWNER.fieldOf("owner").forGetter(Reservation::owner),
            INTEGER.fieldOf("priority").forGetter(Reservation::priority),
            ITEM_ID.fieldOf("item").forGetter(Reservation::itemId),
            POSITIVE_LONG.fieldOf("count").forGetter(Reservation::count)
    ).apply(instance, (id, owner, priority, item, count) -> new Reservation(id, owner, item, count, priority)));
    private static final Codec<ReservationJournal.Saved> LEDGER = RecordCodecBuilder.create(instance -> instance.group(
            UUID_CODEC.fieldOf("village").forGetter(ReservationJournal.Saved::village),
            POSITIVE_LONG.fieldOf("nextId").forGetter(ReservationJournal.Saved::nextId),
            RESERVATION.listOf(0, ReservationJournal.MAX_PER_VILLAGE).fieldOf("entries").forGetter(ReservationJournal.Saved::reservations)
    ).apply(instance, ReservationJournal.Saved::new));
    private static final Codec<String> NAMESPACED = Codec.STRING.validate(value -> value.length() <= ConstructionJournal.MAX_ID_LENGTH
            && value.matches("[a-z0-9_.-]+:[a-z0-9/._-]+") ? DataResult.success(value) : DataResult.error(() -> "Invalid namespaced ID"));
    /** Задание открытой стройки; прогресс не хранится — он читается из мира. */
    private static final Codec<ConstructionJournal.Saved> CONSTRUCTION = RecordCodecBuilder.<ConstructionJournal.Saved>create(instance -> instance.group(
            UUID_CODEC.fieldOf("village").forGetter(ConstructionJournal.Saved::village),
            NAMESPACED.fieldOf("dimension").forGetter(ConstructionJournal.Saved::dimension),
            NAMESPACED.fieldOf("blueprint").forGetter(ConstructionJournal.Saved::blueprint),
            INTEGER.fieldOf("x").forGetter(ConstructionJournal.Saved::x),
            INTEGER.fieldOf("y").forGetter(ConstructionJournal.Saved::y),
            INTEGER.fieldOf("z").forGetter(ConstructionJournal.Saved::z),
            INTEGER.validate(value -> value >= 0 && value <= 3 ? DataResult.success(value) : DataResult.error(() -> "Invalid rotation"))
                    .fieldOf("turns").forGetter(ConstructionJournal.Saved::turns),
            Codec.BOOL.fieldOf("mirror").forGetter(ConstructionJournal.Saved::mirror)
    ).apply(instance, ConstructionJournal.Saved::new));
    /** Категория приоритета — имя {@link NeedKind} в нижнем регистре; другое написание и неизвестные категории — ошибка. */
    private static final Codec<NeedKind> PRIORITY_KIND = Codec.STRING.comapFlatMap(value -> {
        for (var kind : NeedKind.values()) {
            if (kind.name().toLowerCase(Locale.ROOT).equals(value)) return DataResult.success(kind);
        }
        return DataResult.error(() -> "Unknown priority category: " + value);
    }, kind -> kind.name().toLowerCase(Locale.ROOT));
    private record RawPriority(NeedKind kind, int priority) {}
    private static final Codec<RawPriority> PRIORITY = RecordCodecBuilder.create(instance -> instance.group(
            PRIORITY_KIND.fieldOf("kind").forGetter(RawPriority::kind),
            INTEGER.validate(value -> value >= PriorityTable.MIN && value <= PriorityTable.MAX
                    ? DataResult.success(value) : DataResult.error(() -> "Priority out of range: " + value))
                    .fieldOf("priority").forGetter(RawPriority::priority)
    ).apply(instance, RawPriority::new));
    private record RawPriorities(UUID village, List<RawPriority> values) {}
    /** Переопределения поселения: категории по порядку {@link NeedKind}, без повторов. */
    private static final Codec<PriorityOverrides> PRIORITIES = RecordCodecBuilder.<RawPriorities>create(instance -> instance.group(
            UUID_CODEC.fieldOf("village").forGetter(RawPriorities::village),
            PRIORITY.listOf(1, NeedKind.values().length).fieldOf("values").forGetter(RawPriorities::values)
    ).apply(instance, RawPriorities::new)).comapFlatMap(raw -> {
        var values = new EnumMap<NeedKind, Integer>(NeedKind.class);
        for (var value : raw.values) {
            if (values.put(value.kind, value.priority) != null) return DataResult.error(() -> "Duplicate priority category: " + value.kind);
        }
        return DataResult.success(new PriorityOverrides(raw.village, values));
    }, saved -> new RawPriorities(saved.village(), saved.values().entrySet().stream()
            .map(entry -> new RawPriority(entry.getKey(), entry.getValue())).toList()));
    private static final Codec<String> STATISTICS_SOURCE = Codec.STRING.validate(value -> EconomyStatistics.validSource(value)
            ? DataResult.success(value) : DataResult.error(() -> "Invalid statistics source"));
    private static final Codec<EconomyStatistics.Entry> STATISTICS_ENTRY = RecordCodecBuilder.create(instance -> instance.group(
            STATISTICS_SOURCE.fieldOf("source").forGetter(EconomyStatistics.Entry::source),
            ITEM_ID.fieldOf("item").forGetter(EconomyStatistics.Entry::item),
            POSITIVE_LONG.fieldOf("count").forGetter(EconomyStatistics.Entry::count)
    ).apply(instance, EconomyStatistics.Entry::new));
    private static final Codec<EconomyStatistics.Day> STATISTICS_DAY = RecordCodecBuilder.create(instance -> instance.group(
            LONG.validate(value -> value >= 0 ? DataResult.success(value) : DataResult.error(() -> "Negative statistics day"))
                    .fieldOf("day").forGetter(EconomyStatistics.Day::day),
            STATISTICS_ENTRY.listOf(0, EconomyStatistics.MAX_ENTRIES_PER_DAY).fieldOf("delivered").forGetter(EconomyStatistics.Day::delivered),
            STATISTICS_ENTRY.listOf(0, EconomyStatistics.MAX_ENTRIES_PER_DAY).fieldOf("withdrawn").forGetter(EconomyStatistics.Day::withdrawn)
    ).apply(instance, EconomyStatistics.Day::new));
    /** Суточная статистика поселения: дни по возрастанию, записи по источнику и предмету. */
    private static final Codec<EconomyStatistics.Saved> STATISTICS = RecordCodecBuilder.create(instance -> instance.group(
            UUID_CODEC.fieldOf("village").forGetter(EconomyStatistics.Saved::village),
            STATISTICS_DAY.listOf(1, EconomyStatistics.DAYS).fieldOf("days").forGetter(EconomyStatistics.Saved::days)
    ).apply(instance, EconomyStatistics.Saved::new));
    private static final Codec<VillageSnapshot> RAW_CODEC = RecordCodecBuilder.create(instance -> instance.group(
            INTEGER.fieldOf("schemaVersion").forGetter(VillageSnapshot::schemaVersion),
            VILLAGE.listOf().fieldOf("villages").forGetter(VillageSnapshot::villages),
            WarehousePlanCodec.CODEC.listOf(0, WarehouseJournal.MAX_PLANS).fieldOf("warehousePlans").forGetter(VillageSnapshot::warehousePlans),
            CONTAINER.listOf(0, ContainerRegistry.MAX_TOTAL).fieldOf("containers").forGetter(VillageSnapshot::containers),
            LEDGER.listOf().fieldOf("reservations").forGetter(VillageSnapshot::reservations),
            CONSTRUCTION.listOf(0, ConstructionJournal.MAX_SITES).fieldOf("constructions").forGetter(VillageSnapshot::constructions),
            PRIORITIES.listOf().fieldOf("priorities").forGetter(VillageSnapshot::priorities),
            STATISTICS.listOf().fieldOf("statistics").forGetter(VillageSnapshot::statistics)
    ).apply(instance, VillageSnapshot::new));
    public static final Codec<VillageSnapshot> CODEC = RAW_CODEC.validate(snapshot -> validate(snapshot, SCHEMA_VERSION));
    /** Формат 6: те же поля, но не больше одной стройки на поселение; только для миграции 6→7 и тестов. */
    public static final Codec<VillageSnapshot> V6_CODEC = RAW_CODEC.validate(snapshot -> validate(snapshot, 6));
    /** Формат 5 без приоритетов и статистики; только для миграции 5→6 и тестов. */
    public static final Codec<VillageSnapshot> V5_CODEC = RecordCodecBuilder.<VillageSnapshot>create(instance -> instance.group(
            INTEGER.fieldOf("schemaVersion").forGetter(VillageSnapshot::schemaVersion),
            VILLAGE.listOf().fieldOf("villages").forGetter(VillageSnapshot::villages),
            WarehousePlanCodec.CODEC.listOf(0, WarehouseJournal.MAX_PLANS).fieldOf("warehousePlans").forGetter(VillageSnapshot::warehousePlans),
            CONTAINER.listOf(0, ContainerRegistry.MAX_TOTAL).fieldOf("containers").forGetter(VillageSnapshot::containers),
            LEDGER.listOf().fieldOf("reservations").forGetter(VillageSnapshot::reservations),
            CONSTRUCTION.listOf(0, ConstructionJournal.MAX_SITES).fieldOf("constructions").forGetter(VillageSnapshot::constructions)
    ).apply(instance, VillageSnapshot::new)).validate(snapshot -> validate(snapshot, 5));
    /** Формат 4 без строек; только для миграции 4→5 и тестов. */
    public static final Codec<VillageSnapshot> V4_CODEC = RecordCodecBuilder.<VillageSnapshot>create(instance -> instance.group(
            INTEGER.fieldOf("schemaVersion").forGetter(VillageSnapshot::schemaVersion),
            VILLAGE.listOf().fieldOf("villages").forGetter(VillageSnapshot::villages),
            WarehousePlanCodec.CODEC.listOf(0, WarehouseJournal.MAX_PLANS).fieldOf("warehousePlans").forGetter(VillageSnapshot::warehousePlans),
            CONTAINER.listOf(0, ContainerRegistry.MAX_TOTAL).fieldOf("containers").forGetter(VillageSnapshot::containers),
            LEDGER.listOf().fieldOf("reservations").forGetter(VillageSnapshot::reservations)
    ).apply(instance, VillageSnapshot::new)).validate(snapshot -> validate(snapshot, 4));
    /** Формат 3 без резервов; только для миграции 3→4 и тестов. */
    public static final Codec<VillageSnapshot> V3_CODEC = RecordCodecBuilder.<VillageSnapshot>create(instance -> instance.group(
            INTEGER.fieldOf("schemaVersion").forGetter(VillageSnapshot::schemaVersion),
            VILLAGE.listOf().fieldOf("villages").forGetter(VillageSnapshot::villages),
            WarehousePlanCodec.CODEC.listOf(0, WarehouseJournal.MAX_PLANS).fieldOf("warehousePlans").forGetter(VillageSnapshot::warehousePlans),
            CONTAINER.listOf(0, ContainerRegistry.MAX_TOTAL).fieldOf("containers").forGetter(VillageSnapshot::containers)
    ).apply(instance, VillageSnapshot::new)).validate(snapshot -> validate(snapshot, 3));
    /** Формат 2 без контейнеров; только для миграции 2→3 и тестов. */
    public static final Codec<VillageSnapshot> V2_CODEC = RecordCodecBuilder.<VillageSnapshot>create(instance -> instance.group(
            INTEGER.fieldOf("schemaVersion").forGetter(VillageSnapshot::schemaVersion),
            VILLAGE.listOf().fieldOf("villages").forGetter(VillageSnapshot::villages),
            WarehousePlanCodec.CODEC.listOf(0, WarehouseJournal.MAX_PLANS).fieldOf("warehousePlans").forGetter(VillageSnapshot::warehousePlans)
    ).apply(instance, VillageSnapshot::new)).validate(snapshot -> validate(snapshot, 2));
    public static final Codec<VillageSnapshot> LEGACY_CODEC = RecordCodecBuilder.<VillageSnapshot>create(instance -> instance.group(
            INTEGER.fieldOf("schemaVersion").forGetter(VillageSnapshot::schemaVersion),
            VILLAGE.listOf().fieldOf("villages").forGetter(VillageSnapshot::villages)
    ).apply(instance, VillageSnapshot::new)).validate(snapshot -> validate(snapshot, 1));

    private static DataResult<VillageSnapshot> validate(VillageSnapshot snapshot, int version) {
        if (snapshot.schemaVersion != version) return DataResult.error(() -> "Unsupported village schema: " + snapshot.schemaVersion);
        if (version == 1 && !snapshot.warehousePlans.isEmpty()) return DataResult.error(() -> "Schema 1 cannot contain warehouse plans");
        if (version < 3 && !snapshot.containers.isEmpty()) return DataResult.error(() -> "Schema " + version + " cannot contain containers");
        if (version < 4 && !snapshot.reservations.isEmpty()) return DataResult.error(() -> "Schema " + version + " cannot contain reservations");
        if (version < 5 && !snapshot.constructions.isEmpty()) return DataResult.error(() -> "Schema " + version + " cannot contain constructions");
        if (version < 6 && !snapshot.priorities.isEmpty()) return DataResult.error(() -> "Schema " + version + " cannot contain priorities");
        if (version < 6 && !snapshot.statistics.isEmpty()) return DataResult.error(() -> "Schema " + version + " cannot contain statistics");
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
        var blocks = new HashSet<VillageLocation>();
        var perVillage = new java.util.HashMap<UUID, Integer>();
        for (var container : snapshot.containers) {
            var owner = byId.get(container.villageId());
            if (owner == null) return DataResult.error(() -> "Unknown container village");
            if (!owner.center().dimension().equals(container.dimension())) return DataResult.error(() -> "Container village dimension mismatch");
            for (var block : container.blocks()) {
                if (!blocks.add(block)) return DataResult.error(() -> "Container block registered twice");
            }
            if (perVillage.merge(container.villageId(), 1, Integer::sum) > ContainerRegistry.MAX_PER_VILLAGE) {
                return DataResult.error(() -> "Too many containers for one village");
            }
        }
        var ledgers = new ReservationJournal();
        for (var saved : snapshot.reservations) {
            if (!villages.contains(saved.village())) return DataResult.error(() -> "Unknown reservation village");
            try { ledgers.restore(saved); }
            catch (IllegalArgumentException e) { return DataResult.error(e::getMessage); }
        }
        var constructions = new ConstructionJournal();
        var constructionVillages = new HashSet<UUID>();
        for (var saved : snapshot.constructions) {
            if (version < 7 && !constructionVillages.add(saved.village())) {
                return DataResult.error(() -> "Schema " + version + " allows one construction per village");
            }
            var owner = byId.get(saved.village());
            if (owner == null) return DataResult.error(() -> "Unknown construction village");
            if (!owner.center().dimension().equals(saved.dimension())) return DataResult.error(() -> "Construction village dimension mismatch");
            try { constructions.restore(saved); }
            catch (IllegalArgumentException e) { return DataResult.error(e::getMessage); }
        }
        // Те же проверки, что при загрузке: дубликаты поселений, пустые наборы и значения по умолчанию — ошибка.
        var priorities = new VillagePriorities();
        for (var saved : snapshot.priorities) {
            if (!villages.contains(saved.village())) return DataResult.error(() -> "Unknown priorities village");
            try { priorities.restore(saved.village(), saved.values()); }
            catch (IllegalArgumentException e) { return DataResult.error(e::getMessage); }
        }
        var statistics = new EconomyStatistics();
        for (var saved : snapshot.statistics) {
            if (!villages.contains(saved.village())) return DataResult.error(() -> "Unknown statistics village");
            try { statistics.restore(saved); }
            catch (IllegalArgumentException e) { return DataResult.error(e::getMessage); }
        }
        return DataResult.success(snapshot);
    }

    public VillageSnapshot {
        villages = List.copyOf(villages); warehousePlans = List.copyOf(warehousePlans); containers = List.copyOf(containers);
        reservations = List.copyOf(reservations); constructions = List.copyOf(constructions);
        priorities = List.copyOf(priorities); statistics = List.copyOf(statistics);
    }

    /** Те же данные под другой версией схемы: шаг последовательной миграции n→n+1. */
    public VillageSnapshot upgradedTo(int version) {
        return new VillageSnapshot(version, villages, warehousePlans, containers, reservations, constructions, priorities, statistics);
    }

    public static VillageSnapshot of(VillageManager manager, WarehouseJournal journal, ReservationJournal reservations,
                                     ConstructionJournal constructions) {
        return of(manager, journal, reservations, constructions, new VillagePriorities());
    }

    /** Статистика берётся из журнала складов: она разделяет с ним защитный режим и признак изменений. */
    public static VillageSnapshot of(VillageManager manager, WarehouseJournal journal, ReservationJournal reservations,
                                     ConstructionJournal constructions, VillagePriorities priorities) {
        var overrides = priorities.overrides().entrySet().stream()
                .map(entry -> new PriorityOverrides(entry.getKey(), entry.getValue())).toList();
        return new VillageSnapshot(SCHEMA_VERSION, manager.villages(), journal.plans(), journal.containers().containers(), reservations.saved(),
                constructions.saved(), overrides, journal.statistics().saved());
    }
}

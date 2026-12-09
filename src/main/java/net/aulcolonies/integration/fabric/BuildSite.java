package net.aulcolonies.integration.fabric;

import net.aulcolonies.construction.BlockTraits;
import net.aulcolonies.construction.BlueprintPlacer;
import net.aulcolonies.construction.BlueprintTransform;
import net.aulcolonies.construction.BuildOrder;
import net.aulcolonies.construction.BuildProgress;
import net.aulcolonies.construction.ResolvedBlueprint;
import net.aulcolonies.economy.MaterialRequest;
import net.aulcolonies.economy.NeedPolicy;
import net.aulcolonies.economy.ReservationLedger;
import net.aulcolonies.economy.TaskReservations;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.BooleanProperty;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Одна стройка поселения в памяти сессии: чертёж, точка, преобразование и резерв материалов {@code task:build:<id>}.
 * Прогресс не хранится — он каждый раз считывается из мира, поэтому повторный запуск продолжает, а не ломает построенное.
 */
final class BuildSite implements WarehouseWithdrawal.Task {
    enum State { ACTIVE, PAUSED, DONE, CANCELLED }

    /** Свойства, которые меняет игра или житель после установки; на них правильность блока не проверяется. */
    private static final List<BooleanProperty> VOLATILE = List.of(BlockStateProperties.OCCUPIED, BlockStateProperties.OPEN,
            BlockStateProperties.POWERED);
    private static final int CLAIM_TIMEOUT = 200;

    private final String id;
    private final VillageId village;
    private final String dimension;
    private final ResolvedBlueprint blueprint;
    private final BlockPos origin;
    private final BlueprintTransform transform;
    private final List<BuildOrder.Step> steps;
    private final VillageEconomy economy;
    /**
     * Ремонт построенного дома: ставятся только блоки, которых нет (на их месте воздух или заменяемое), воздух чертежа не
     * расчищается, а чужой блок на месте стены остаётся — изменения игрока ремонт не трогает.
     */
    private final boolean repair;
    private State state = State.ACTIVE;
    private String reason = "";
    private int cursor;
    private UUID builder;
    private long builderSeen;
    private SortedMap<String, Long> missing = new TreeMap<>();

    BuildSite(VillageId village, String dimension, ResolvedBlueprint blueprint, BlockPos origin, BlueprintTransform transform,
              VillageEconomy economy) {
        this(village, dimension, blueprint, origin, transform, economy, false);
    }

    BuildSite(VillageId village, String dimension, ResolvedBlueprint blueprint, BlockPos origin, BlueprintTransform transform,
              VillageEconomy economy, boolean repair) {
        this.repair = repair;
        this.id = id(village, (repair ? REPAIR_PREFIX : "") + blueprint.id(), origin, transform);
        this.village = village;
        this.dimension = dimension;
        this.blueprint = blueprint;
        this.origin = origin.immutable();
        this.transform = transform;
        this.steps = blueprint.steps(transform);
        this.economy = economy;
    }

    /** Детерминированный ID: та же стройка после рестарта получает того же владельца резерва. */
    static String id(VillageId village, String blueprint, BlockPos origin, BlueprintTransform transform) {
        var key = village.value() + "|" + blueprint + "|" + origin.getX() + "," + origin.getY() + "," + origin.getZ()
                + "|" + transform.turns() + "|" + transform.mirror();
        return UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString();
    }

    /** Приставка ID чертежа в журнале строек для ремонта: формат журнала (схема 5) не меняется. */
    static final String REPAIR_PREFIX = "repair|";

    String id() { return id; }
    boolean repair() { return repair; }
    VillageId village() { return village; }
    String dimension() { return dimension; }
    ResolvedBlueprint blueprint() { return blueprint; }
    BlockPos origin() { return origin; }
    BlueprintTransform transform() { return transform; }
    List<BuildOrder.Step> steps() { return steps; }
    State state() { return state; }
    String reason() { return reason; }
    SortedMap<String, Long> missing() { return missing; }
    @Override public ReservationLedger ledger() { return economy.ledger(village); }
    @Override public String owner() { return "task:build:" + id; }
    boolean open() { return state == State.ACTIVE || state == State.PAUSED; }

    String requestId(String itemId) { return "build/" + id + "/" + itemId; }

    /** Владелец резерва потребности, через которую стройка сообщает о нехватке этого предмета. */
    @Override
    public String placeholder(String itemId) {
        return new MaterialRequest(requestId(itemId), itemId, 1, NeedPolicy.CONSTRUCTION_PRIORITY).toNeed().owner();
    }

    BlockPos pos(BuildOrder.Step step) { return BlueprintPlacer.worldPos(origin, step.target()); }
    BlockState target(BuildOrder.Step step) { return blueprint.state(step.paletteIndex(), transform); }
    BlockTraits traits(BuildOrder.Step step) { return blueprint.traits().get(step.paletteIndex()); }

    /** Клетка уже как в чертеже. Воздушная клетка с жидкостью считается готовой: источник воды житель не убирает. */
    boolean done(ServerLevel level, BuildOrder.Step step) {
        var current = level.getBlockState(pos(step));
        var expected = target(step);
        if (repair && (expected.isAir() || !(current.isAir() || current.canBeReplaced()))) return true;
        if (expected.isAir()) return current.isAir() || (!current.getFluidState().isEmpty() && current.canBeReplaced());
        return matches(current, expected);
    }

    static boolean matches(BlockState current, BlockState expected) {
        if (current == expected) return true;
        if (current.getBlock() != expected.getBlock()) return false;
        var normalized = current;
        for (var property : VOLATILE) {
            if (normalized.hasProperty(property)) normalized = normalized.setValue(property, expected.getValue(property));
        }
        return normalized == expected;
    }

    boolean loaded(ServerLevel level) {
        var bounds = bounds();
        for (int x = bounds.min().getX() >> 4; x <= bounds.max().getX() >> 4; x++) {
            for (int z = bounds.min().getZ() >> 4; z <= bounds.max().getZ() >> 4; z++) {
                if (level.getChunkSource().getChunkNow(x, z) == null) return false;
            }
        }
        return true;
    }

    record Bounds(BlockPos min, BlockPos max) {}

    Bounds bounds() {
        var size = net.aulcolonies.construction.SiteCheck.bounds(blueprint.blueprint(), transform).max();
        return new Bounds(origin, origin.offset(size.x(), size.y(), size.z()));
    }

    /** Первый незавершённый шаг; сначала от последней позиции, затем полный проход — блок могли сломать позади. */
    int next(ServerLevel level) {
        int found = BuildProgress.next(steps, cursor, step -> done(level, step));
        if (found < 0 && cursor > 0) found = BuildProgress.next(steps, 0, step -> done(level, step));
        cursor = Math.max(0, found);
        return found;
    }

    SortedMap<String, Integer> remaining(ServerLevel level) {
        return BuildProgress.remaining(steps, blueprint.traits(), step -> done(level, step));
    }

    int completed(ServerLevel level) { return BuildProgress.completed(steps, step -> done(level, step)); }

    /**
     * Доводит резерв задачи до {@code оставшиеся материалы − что уже несёт строитель} и сообщает экономике нехватку.
     * @return недостающее после резервирования
     */
    SortedMap<String, Long> sync(ServerLevel level, Village village, WarehouseJournal journal, Map<String, Integer> carried) {
        var want = new HashMap<String, Long>();
        remaining(level).forEach((item, count) -> {
            long rest = count - carried.getOrDefault(item, 0);
            if (rest > 0) want.put(item, rest);
        });
        var stock = VillageEconomy.stockById(WarehouseStock.read(level, village, journal));
        missing = new TreeMap<>(TaskReservations.sync(ledger(), owner(), NeedPolicy.CONSTRUCTION_PRIORITY, want, stock, this::placeholder));
        var requests = new ArrayList<MaterialRequest>();
        missing.forEach((item, count) -> requests.add(new MaterialRequest(requestId(item), item, count, NeedPolicy.CONSTRUCTION_PRIORITY)));
        economy.submitConstruction(this.village, requests);
        return missing;
    }

    void activate() {
        if (!open()) return;
        state = State.ACTIVE;
        reason = "";
    }

    void pause(String why) {
        if (!open()) return;
        state = State.PAUSED;
        reason = why;
    }

    /** Завершение или отмена: резерв и запрос материалов снимаются один раз. */
    void close(State result) {
        if (!open()) return;
        state = result;
        reason = "";
        missing = new TreeMap<>();
        ledger().releaseOwner(owner());
        for (var entry : ledger().reservations()) {
            if (entry.owner().equals(placeholder(entry.itemId()))) ledger().release(entry.id());
        }
        economy.submitConstruction(village, List.of());
        builder = null;
    }

    /** Один строитель на стройку; захват освобождается, если владелец не появлялся {@link #CLAIM_TIMEOUT} тиков. */
    boolean claim(Villager villager, long now) {
        if (builder != null && !builder.equals(villager.getUUID()) && now - builderSeen <= CLAIM_TIMEOUT) return false;
        builder = villager.getUUID();
        builderSeen = now;
        return true;
    }

    void unclaim(Villager villager) {
        if (villager.getUUID().equals(builder)) builder = null;
    }

    UUID builder() { return builder; }

    static String itemId(net.minecraft.world.item.Item item) { return BuiltInRegistries.ITEM.getKey(item).toString(); }
}

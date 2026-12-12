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
    /** Строители стройки (R4) и когда каждый был виден; захват истекает через {@link #CLAIM_TIMEOUT} тиков. */
    private final Map<UUID, Long> builders = new java.util.LinkedHashMap<>();
    /** Шаг, который сейчас делает каждый строитель: другие строители берут следующие шаги того же этапа. */
    private final Map<UUID, Integer> held = new java.util.HashMap<>();
    final SiteFreight freight = new SiteFreight(this);
    /** Незавершённых шагов на последней сверке резерва — для спроса на строителей. */
    private int remainingSteps;
    private SortedMap<String, Long> missing = new TreeMap<>();

    BuildSite(VillageId village, String dimension, ResolvedBlueprint blueprint, BlockPos origin, BlueprintTransform transform,
              VillageEconomy economy) {
        this(village, dimension, blueprint, origin, transform, economy, false);
    }

    BuildSite(VillageId village, String dimension, ResolvedBlueprint blueprint, BlockPos origin, BlueprintTransform transform,
              VillageEconomy economy, boolean repair) {
        this.repair = repair;
        this.id = id(village, blueprint.id() + (repair ? REPAIR_SUFFIX : ""), origin, transform);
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

    /** Суффикс ID чертежа в журнале строек для ремонта: формат записи журнала не меняется. */
    static final String REPAIR_SUFFIX = ".repair";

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

    /**
     * Шаг для строителя {@code villager} (R4): первый незавершённый шаг этапа первого незавершённого шага, который не делает
     * другой строитель. Этапы не перескакиваются (опоры раньше навесных блоков); если все шаги этапа заняты, строитель
     * помогает с первым. Пока на стройке больше одного строителя, шаг, на который хватает уже несомого материала, берётся
     * раньше первого свободного: иначе два строителя, забравшие со склада разные предметы, выбирают шаги под предметы друг
     * друга и стройка встаёт (склад пуст, материалы у них в руках). {@code -1} — стройка готова.
     */
    int next(ServerLevel level, Villager villager) {
        int first = next(level);
        if (first < 0) return first;
        var stage = steps.get(first).stage();
        var others = new java.util.HashSet<Integer>();
        held.forEach((id, index) -> { if (!id.equals(villager.getUUID()) && builders.containsKey(id)) others.add(index); });
        var carried = others.isEmpty() ? null : BuilderWork.carried(villager);
        int chosen = first;
        int free = -1;
        for (int index = first; index < steps.size() && steps.get(index).stage() == stage; index++) {
            var step = steps.get(index);
            if (others.contains(index) || done(level, step)) continue;
            if (free < 0) free = index;
            if (carried == null || affordable(step, carried)) {
                chosen = index;
                free = -1;
                break;
            }
        }
        if (free >= 0) chosen = free;
        held.put(villager.getUUID(), chosen);
        return chosen;
    }

    /** Шаг не требует предмета или нужное количество уже в руках у строителя. */
    private boolean affordable(BuildOrder.Step step, Map<String, Integer> carried) {
        var traits = traits(step);
        return traits.count() == 0 || carried.getOrDefault(traits.item(), 0) >= traits.count();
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
     * Учитывает груз всех закреплённых строителей и один рейс курьера. В сундуке у стройки материал
     * снова входит в общий остаток, поэтому после разгрузки резерв восстанавливается.
     * @return недостающее после резервирования
     */
    SortedMap<String, Long> sync(ServerLevel level, Village village, WarehouseJournal journal) {
        var carried = new HashMap<String, Integer>();
        builders.forEach((id, last) -> {
            if (level.getGameTime() - last <= CLAIM_TIMEOUT && level.getEntity(id) instanceof Villager builder && builder.isAlive()) {
                BuilderWork.carried(builder).forEach((item, count) -> carried.merge(item, count, Integer::sum));
            }
        });
        freight.inTransit(level).forEach((item, count) -> carried.merge(item, count, Integer::sum));
        var want = new HashMap<String, Long>();
        remaining(level).forEach((item, count) -> {
            long rest = count - carried.getOrDefault(item, 0);
            if (rest > 0) want.put(item, rest);
        });
        remainingSteps = steps.size() - completed(level);
        var stock = VillageEconomy.stockById(WarehouseStock.read(level, village, journal));
        missing = new TreeMap<>(TaskReservations.sync(ledger(), owner(), NeedPolicy.CONSTRUCTION_PRIORITY, want, stock, this::placeholder));
        var requests = new ArrayList<MaterialRequest>();
        missing.forEach((item, count) -> requests.add(new MaterialRequest(requestId(item), item, count, NeedPolicy.CONSTRUCTION_PRIORITY)));
        economy.submitConstruction(this.village, id, requests);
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
        economy.submitConstruction(village, id, List.of());
        builders.clear();
        held.clear();
        freight.clear();
    }

    /** Строителей на одной стройке не больше этого числа (R4); их число ограничивает и квота профессии. */
    static final int MAX_BUILDERS = 4;
    /** Шагов на одного строителя при расчёте спроса: стройка из 300 шагов просит до трёх строителей. */
    static final int STEPS_PER_BUILDER = 100;

    /** Захват места строителя; захват освобождается, если строитель не появлялся {@link #CLAIM_TIMEOUT} тиков. */
    boolean claim(Villager villager, long now) {
        builders.entrySet().removeIf(entry -> !entry.getKey().equals(villager.getUUID()) && now - entry.getValue() > CLAIM_TIMEOUT);
        held.keySet().retainAll(builders.keySet());
        if (!builders.containsKey(villager.getUUID()) && builders.size() >= MAX_BUILDERS) return false;
        builders.put(villager.getUUID(), now);
        return true;
    }

    void unclaim(Villager villager) {
        builders.remove(villager.getUUID());
        held.remove(villager.getUUID());
    }

    /** Клетки, уже оплаченные игрокам (P7); только память сессии. */
    private final java.util.Set<BlockPos> credited = new java.util.HashSet<>();

    /** {@code true}, если клетку ещё не оплачивали. */
    boolean credit(BlockPos pos) { return credited.add(pos.immutable()); }

    /** Сколько строителей сейчас на стройке (R5: новый строитель идёт туда, где их меньше). */
    int builderCount() { return builders.size(); }

    /** Сколько строителей нужно стройке: один на {@link #STEPS_PER_BUILDER} оставшихся шагов, от одного до {@link #MAX_BUILDERS}. */
    int buildersWanted() {
        return Math.max(1, Math.min(MAX_BUILDERS, Math.ceilDiv(Math.max(1, remainingSteps), STEPS_PER_BUILDER)));
    }

    static String itemId(net.minecraft.world.item.Item item) { return BuiltInRegistries.ITEM.getKey(item).toString(); }
}

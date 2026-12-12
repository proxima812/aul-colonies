package net.aulcolonies.integration.fabric;

import net.aulcolonies.citizen.Profession;
import net.aulcolonies.construction.MinePlanner;
import net.aulcolonies.construction.PlotPlanner;
import net.aulcolonies.construction.QuarryPit;
import net.aulcolonies.economy.ItemSpec;
import net.aulcolonies.economy.WorkOrderSource;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.Zone;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Рабочий цикл каменотёса (A28) по заказам {@code QUARRYMAN}: котлован карьера ({@link QuarryPit}) у края поселения
 * снимается слоями сверху вниз настоящей киркой со склада (износ — единица за блок), каждый блок даёт настоящие drops
 * по таблице лута (камень — булыжник), добытое сдаётся на склад. Без заказов (или в неуправляемом поселении) каменотёс не копает.
 *
 * <p>Место карьера — ровная (перепад верха не больше блока) естественная земля {@link #SIZE}×{@link #SIZE} в кольце
 * вокруг ядра поселения, в загруженных чанках, без жидкостей рядом, вне открытых строек, зон знамён и других карьеров
 * (с зазором {@link #GAP}). Первый карьер выбирает сам каменотёс при первой нужде, следующие открывает план развития
 * (R10, {@link #open}). У поселения может быть несколько карьеров: каждому — своё место каменотёса, номер места задаёт
 * {@link CitizenController} по порядку UUID ({@link #place(int)}). Колонка, у которой рядом с выемкой оказалась вода
 * или лава, дальше не копается: карьер не затапливается. Блоки с block entity, отмеченные как постройка, неразрушимые
 * и не природные не трогаются.
 * При {@code mob_griefing=false} работа стоит. Работает днём. Серверный поток.
 */
final class QuarryWork implements CitizenJob {
    static final int SIZE = 15;
    static final int DEPTH = 8;
    private static final int SEARCH_COOLDOWN = 20;
    private static final int ACTION_TICKS = 15;
    private static final int DEPOSIT_THRESHOLD = 32;
    private static final int RETRY_TICKS = 100;
    private static final int UNREACHABLE_RETRY = 400;
    /** Карьер не ближе этой доли радиуса к центру: ядро деревни с домами не копается. */
    private static final double INNER = 0.5;
    /** Насколько дальше территории может лежать карьер. */
    private static final int OUTER_MARGIN = 16;
    private static final int SITE_STEP = 4;
    /** Зазор между карьером и другими карьерами, стройками и зонами (R10). */
    static final int GAP = 2;
    /** Природные блоки, которые снимает каменотёс; остальное (постройки, дороги, руды тоже — да) решает {@link #natural}. */
    private static final Set<Block> GROUND = Set.of(Blocks.GRASS_BLOCK, Blocks.DIRT, Blocks.COARSE_DIRT, Blocks.PODZOL, Blocks.ROOTED_DIRT,
            Blocks.MYCELIUM, Blocks.STONE, Blocks.GRANITE, Blocks.DIORITE, Blocks.ANDESITE, Blocks.DEEPSLATE, Blocks.TUFF, Blocks.CALCITE,
            Blocks.SAND, Blocks.RED_SAND, Blocks.GRAVEL, Blocks.CLAY, Blocks.SANDSTONE, Blocks.RED_SANDSTONE, Blocks.TERRACOTTA,
            Blocks.SNOW_BLOCK);

    /**
     * Из каких блоков карьера получается заказанное (A30): если таких блоков в оставшейся выемке нет, каменотёс сообщает,
     * что заказ не добыть, и план отдаёт его игроку. Камень даёт булыжник, остальное — само себя.
     */
    private static final Map<String, Set<Block>> SOURCES = Map.of(
            "minecraft:cobblestone", Set.of(Blocks.STONE, Blocks.COBBLESTONE),
            "minecraft:sand", Set.of(Blocks.SAND),
            "minecraft:gravel", Set.of(Blocks.GRAVEL),
            "minecraft:clay_ball", Set.of(Blocks.CLAY),
            // Земля для засыпки ям дороги: блок земли и то, что даёт землю (трава, подзол, мицелий); каменистая земля — свой предмет.
            "minecraft:dirt", Set.of(Blocks.DIRT, Blocks.GRASS_BLOCK, Blocks.PODZOL, Blocks.MYCELIUM));

    /** Карьеры поселений в порядке открытия (R10): кэш меток мира, обновляется обходом мест ({@link #quarries}). */
    private static final Map<VillageId, List<QuarryPit>> SITES = new HashMap<>();
    /** Колонки, которые нельзя копать дальше (вода или лава рядом): поселение → упакованные x/z. */
    private static final Map<VillageId, Set<Long>> BLOCKED = new HashMap<>();

    /** Сбрасывает кэши при остановке сервера, чтобы карьеры одного мира не попали в другой. */
    static void register() {
        net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            SITES.clear();
            BLOCKED.clear();
        });
    }

    private enum Stage { SEARCH, TOOL, WALK, DIG, DEPOSIT, WAIT }

    private final WorkOrderSource orders;
    private Stage stage = Stage.SEARCH;
    private Stage resume = Stage.SEARCH;
    private String reason = "";
    private long retryAt;
    private int timer;
    private BlockPos target;
    private final Set<Item> dug = new HashSet<>();
    /** Номер места каменотёса (R10): индекс карьера поселения в порядке открытия. */
    private int place;
    /** Последний обход выемки упёрся в незагруженный чанк: карьер не выработан, а недоступен. */
    private boolean unloaded;
    private final Map<BlockPos, Long> blacklist = new HashMap<>();
    private final WarehouseDelivery delivery = new WarehouseDelivery(stack -> dug.contains(stack.getItem()), stack -> 0);
    private final WalkProgress walk = new WalkProgress();

    private final ConstructionSites sites;
    /** Настоящая кирка (2026-12-09): без неё каменотёс не копает, каждый блок изнашивает её на единицу. */
    private final ToolSupply pickaxe = new ToolSupply(ToolSupply.Kind.PICKAXE);

    QuarryWork(ConstructionSites sites, WorkOrderSource orders) {
        this.sites = sites;
        this.orders = orders;
    }

    @Override
    public void tick(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses) {
        if (CitizenJob.offDuty(level, villager)) return;
        long now = level.getGameTime();
        blacklist.values().removeIf(until -> until < now);
        switch (stage) {
            case WAIT -> { if (now >= retryAt) { stage = resume; reason = ""; } }
            case SEARCH -> search(level, villager, village, warehouses, now);
            case TOOL -> {
                switch (pickaxe.tick(level, villager, village, warehouses)) {
                    case WALKING -> {}
                    case TOOK -> { stage = Stage.SEARCH; timer = 0; }
                    case MISSING -> waitFor(now, "не удалось взять кирку", Stage.SEARCH);
                }
            }
            case WALK -> walkTo(level, villager, now);
            case DIG -> dig(level, villager, village, warehouses, now);
            case DEPOSIT -> deposit(level, villager, village, warehouses, now);
        }
    }

    private void search(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        if (--timer > 0) return;
        timer = SEARCH_COOLDOWN;
        var open = orders.orders(village.id(), Profession.QUARRYMAN);
        // Груз покрывает заказ или его много: сначала сдать — план снимет или уменьшит заказ по складу.
        boolean covers = open.stream().anyMatch(order -> carried(villager, order.item()) >= order.count());
        if ((covers || delivery.needed(villager, DEPOSIT_THRESHOLD)) && startDeposit(level, villager, village, warehouses)) return;
        if (open.isEmpty()) {
            if (delivery.needed(villager, 1) && startDeposit(level, villager, village, warehouses)) return;
            reason = "нет заказов";
            return;
        }
        if (!level.getGameRules().get(GameRules.MOB_GRIEFING)) {
            waitFor(now, "mob_griefing=false: копать нельзя", Stage.SEARCH);
            return;
        }
        if (pickaxe.held(villager).isEmpty()) {
            var economy = sites.economy();
            if (economy != null && pickaxe.start(level, villager, village, warehouses, economy.ledger(village.id()), blacklist.keySet())) {
                stage = Stage.TOOL;
                return;
            }
            if (delivery.needed(villager, 1) && startDeposit(level, villager, village, warehouses)) return;
            reason = "нет кирки";
            // Без кирки копать нечем: план на время отдаст заказанное игроку и попросит кирку (A30).
            for (var order : open) orders.unavailable(village.id(), order.item(), ToolSupply.Kind.PICKAXE.missing, now);
            return;
        }
        var pits = pits(level, village);
        if (place > 0 && place >= pits.size()) {
            // Свободного карьера для этого места нет: план развития откроет его или планировщик снимет лишнюю роль.
            waitFor(now, "нет свободного карьера", Stage.SEARCH);
            return;
        }
        if (pits.isEmpty() && !markersLoaded(level, village)) {
            waitFor(now, "метки карьеров ещё не загружены", Stage.SEARCH);
            return;
        }
        var pit = place < pits.size() ? pits.get(place) : first(level, village);
        if (pit == null) {
            for (var order : open) orders.unavailable(village.id(), order.item(), "нет места для карьера", now);
            waitFor(now, "нет места для карьера", Stage.SEARCH);
            return;
        }
        // Заказанного нет в оставшейся выемке: план на время отдаст его игроку; копать ради него бесполезно.
        var present = present(level, village, pit);
        boolean useful = false;
        for (var order : open) {
            var sources = order.item().exact() ? SOURCES.get(order.item().id()) : null;
            if (sources == null || present.contains(order.item().id())) useful = true;
            else orders.unavailable(village.id(), order.item(), "в карьере нет", now);
        }
        if (!useful) {
            if (delivery.needed(villager, 1) && startDeposit(level, villager, village, warehouses)) return;
            reason = "в карьере нет заказанного";
            return;
        }
        var next = next(level, village, pit);
        if (next == null && unloaded) {
            waitFor(now, "карьер в незагруженных чанках", Stage.SEARCH);
            return;
        }
        if (next == null) {
            // Карьер выработан: его метка снимается, через игровой день (отметка «не добыть») будет выбран новый.
            unmark(level, village, pit);
            for (var order : open) orders.unavailable(village.id(), order.item(), "карьер выработан", now);
            if (delivery.needed(villager, 1) && startDeposit(level, villager, village, warehouses)) return;
            reason = "карьер выработан";
            return;
        }
        reason = "";
        target = next;
        walk.start(level);
        stage = Stage.WALK;
    }

    /** Следующий блок карьера: слои сверху вниз, в слое — колонки по порядку, в колонке — сверху. */
    private BlockPos next(ServerLevel level, Village village, QuarryPit pit) {
        unloaded = false;
        var blocked = BLOCKED.computeIfAbsent(village.id(), ignored -> new HashSet<>());
        var cursor = new BlockPos.MutableBlockPos();
        for (int k = 0; k < pit.depth(); k++) {
            for (var column : pit.layer(k)) {
                long key = BlockPos.asLong(column.x(), 0, column.z());
                if (blocked.contains(key)) continue;
                for (int y = pit.top(); y >= column.floor(); y--) {
                    cursor.set(column.x(), y, column.z());
                    if (!level.isLoaded(cursor)) { unloaded = true; return null; }
                    var state = level.getBlockState(cursor);
                    if (state.isAir()) continue;
                    var pos = cursor.immutable();
                    if (blacklist.containsKey(pos)) break;
                    if (!state.getFluidState().isEmpty() || nearFluid(level, pos)) {
                        // Вода или лава у выемки: колонку больше не трогаем, иначе карьер затопит.
                        blocked.add(key);
                        break;
                    }
                    if (!natural(level, pos, state)) {
                        blocked.add(key);
                        break;
                    }
                    return pos;
                }
            }
        }
        return null;
    }

    /** Предметы из {@link #SOURCES}, блоки-источники которых остались в выемке (без колонок у воды). */
    private static Set<String> present(ServerLevel level, Village village, QuarryPit pit) {
        var blocked = BLOCKED.getOrDefault(village.id(), Set.of());
        var result = new HashSet<String>();
        var cursor = new BlockPos.MutableBlockPos();
        for (int k = 0; k < pit.depth() && result.size() < SOURCES.size(); k++) {
            for (var column : pit.layer(k)) {
                if (blocked.contains(BlockPos.asLong(column.x(), 0, column.z()))) continue;
                for (int y = pit.top(); y >= column.floor(); y--) {
                    cursor.set(column.x(), y, column.z());
                    if (!level.isLoaded(cursor)) continue;
                    var block = level.getBlockState(cursor).getBlock();
                    SOURCES.forEach((item, sources) -> { if (sources.contains(block)) result.add(item); });
                }
            }
        }
        return result;
    }

    private void walkTo(ServerLevel level, Villager villager, long now) {
        if (target == null) { stage = Stage.SEARCH; return; }
        if (CitizenJob.close(villager, target, 4.0)) {
            timer = ACTION_TICKS;
            stage = Stage.DIG;
            return;
        }
        CitizenJob.walk(villager, target.above(), 2);
        if (walk.failed(level, villager, target)) {
            blacklist.put(target, now + UNREACHABLE_RETRY);
            target = null;
            stage = Stage.SEARCH;
        }
    }

    private void dig(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        var state = level.getBlockState(target);
        if (state.isAir() || !natural(level, target, state) || nearFluid(level, target)) {
            target = null;
            stage = Stage.SEARCH;
            return;
        }
        CitizenJob.look(villager, target);
        if (--timer > 0) return;
        var tool = pickaxe.held(villager);
        if (tool.isEmpty()) {
            target = null;
            stage = Stage.SEARCH;
            return;
        }
        var drops = Block.getDrops(state, level, target, null, villager, tool);
        if (!fits(villager.getInventory(), drops)) {
            if (!startDeposit(level, villager, village, warehouses)) waitFor(now, "инвентарь полон, склад недоступен", Stage.SEARCH);
            return;
        }
        level.destroyBlock(target, false, villager);
        ToolSupply.wear(level, villager, tool);
        for (var drop : drops) {
            dug.add(drop.getItem());
            var rest = villager.getInventory().addItem(drop);
            if (!rest.isEmpty()) Block.popResource(level, villager.blockPosition(), rest);
        }
        villager.swing(InteractionHand.MAIN_HAND);
        target = null;
        stage = Stage.SEARCH;
        timer = 0;
    }

    // --- место карьера ---

    /**
     * Карьеры поселения в порядке открытия: из памяти, иначе по меткам в мире. Метка — невидимая сущность
     * {@code minecraft:marker} в северо-западном углу над карьером с тегами поселения, высоты верха и игрового времени
     * открытия: она хранится вместе с чанком, поэтому начатые карьеры переживают рестарт без новой схемы сохранения (A32).
     */
    private static List<QuarryPit> pits(ServerLevel level, Village village) {
        var pits = SITES.get(village.id());
        return pits != null ? pits : quarries(level, village);
    }

    /** Перечитывает метки карьеров поселения и обновляет кэш; вызывается обходом мест ({@link Workplaces#survey}). */
    static List<QuarryPit> quarries(ServerLevel level, Village village) {
        var pits = marked(level, village);
        SITES.put(village.id(), pits);
        return pits;
    }

    /** Первый карьер поселения выбирает каменотёс сам, как до R10; перед выбором метки перечитываются из мира. */
    private QuarryPit first(ServerLevel level, Village village) {
        var pits = quarries(level, village);
        if (!pits.isEmpty()) return pits.get(0);
        return open(level, village, sites.openAreas(level.dimension().identifier().toString())).orElse(null);
    }

    /**
     * Сущности загружены во всех чанках области меток, где загружены блоки. После рестарта блоки появляются раньше
     * сущностей: без этой проверки метка начатого карьера не видна, и каменотёс открыл бы второй карьер рядом.
     */
    private static boolean markersLoaded(ServerLevel level, Village village) {
        var center = village.center();
        long reach = (long) village.radius() + OUTER_MARGIN + SIZE;
        for (long chunkX = (center.x() - reach) >> 4; chunkX <= (center.x() + reach) >> 4; chunkX++) {
            for (long chunkZ = (center.z() - reach) >> 4; chunkZ <= (center.z() + reach) >> 4; chunkZ++) {
                if (level.getChunkSource().getChunkNow((int) chunkX, (int) chunkZ) == null) continue;
                if (!level.areEntitiesLoaded(net.minecraft.world.level.ChunkPos.asLong((int) chunkX, (int) chunkZ))) return false;
            }
        }
        return true;
    }

    /**
     * Открывает карьер поселения: новое место вне имеющихся карьеров, открытых строек ({@code forbidden}) и зон знамён,
     * с меткой в мире. Пусто — подходящего места нет. Следующие карьеры (R10) открывает план развития.
     */
    static Optional<QuarryPit> open(ServerLevel level, Village village, List<PlotPlanner.Area> forbidden) {
        var pit = select(level, village, forbidden);
        pit.ifPresent(found -> mark(level, village, found));
        return pit;
    }

    static final String MARKER_TAG = "aul_colonies.quarry";
    private static final String VILLAGE_TAG = MARKER_TAG + ".village.";
    private static final String TOP_TAG = MARKER_TAG + ".top.";
    private static final String OPENED_TAG = MARKER_TAG + ".opened.";

    private static List<net.minecraft.world.entity.Marker> markers(ServerLevel level, Village village) {
        var center = village.center();
        long reach = (long) village.radius() + OUTER_MARGIN + SIZE;
        var box = new net.minecraft.world.phys.AABB(center.x() - reach, level.getMinY(), center.z() - reach, center.x() + reach + 1,
                level.getMaxY(), center.z() + reach + 1);
        String villageTag = VILLAGE_TAG + village.id().value();
        return level.getEntities(net.minecraft.world.entity.EntityType.MARKER, box, marker -> marker.getTags().contains(villageTag));
    }

    /**
     * Карьеры по меткам поселения: по времени открытия, затем по UUID метки (у меток до R10 времени нет — они первые).
     * Новый карьер встаёт в конец списка, поэтому номера мест уже работающих каменотёсов не меняются. Метки с одним углом
     * считаются одним карьером; метки в незагруженных чанках не видны до загрузки.
     */
    private static List<QuarryPit> marked(ServerLevel level, Village village) {
        record Found(long opened, java.util.UUID id, QuarryPit pit) {}
        var found = new java.util.ArrayList<Found>();
        for (var marker : markers(level, village)) {
            Integer top = null;
            long opened = 0;
            for (var tag : marker.getTags()) {
                try {
                    if (tag.startsWith(TOP_TAG)) top = Integer.parseInt(tag.substring(TOP_TAG.length()));
                    else if (tag.startsWith(OPENED_TAG)) opened = Long.parseLong(tag.substring(OPENED_TAG.length()));
                } catch (IllegalArgumentException ignored) {
                    // Испорченный тег: метка без верха пропускается, без времени — считается старой.
                }
            }
            if (top == null) continue;
            var pos = marker.blockPosition();
            found.add(new Found(opened, marker.getUUID(), new QuarryPit(pos.getX(), pos.getZ(), top, SIZE, DEPTH)));
        }
        found.sort(java.util.Comparator.comparingLong(Found::opened).thenComparing(Found::id));
        var result = new java.util.ArrayList<QuarryPit>();
        for (var entry : found) {
            if (result.stream().noneMatch(pit -> same(pit, entry.pit()))) result.add(entry.pit());
        }
        return List.copyOf(result);
    }

    private static boolean same(QuarryPit a, QuarryPit b) { return a.x() == b.x() && a.z() == b.z(); }

    private static void mark(ServerLevel level, Village village, QuarryPit pit) {
        var marker = net.minecraft.world.entity.EntityType.MARKER.create(level, net.minecraft.world.entity.EntitySpawnReason.TRIGGERED);
        if (marker == null) return;
        marker.setPos(pit.x() + 0.5, pit.top() + 1, pit.z() + 0.5);
        marker.addTag(MARKER_TAG);
        marker.addTag(VILLAGE_TAG + village.id().value());
        marker.addTag(TOP_TAG + pit.top());
        marker.addTag(OPENED_TAG + level.getGameTime());
        level.addFreshEntity(marker);
        var pits = new java.util.ArrayList<>(pits(level, village));
        if (pits.stream().noneMatch(other -> same(other, pit))) pits.add(pit);
        SITES.put(village.id(), List.copyOf(pits));
    }

    /** Снимает метку выработанного карьера; остальные карьеры поселения остаются. */
    private static void unmark(ServerLevel level, Village village, QuarryPit pit) {
        for (var marker : markers(level, village)) {
            var pos = marker.blockPosition();
            if (pos.getX() == pit.x() && pos.getZ() == pit.z()) marker.discard();
        }
        var pits = new java.util.ArrayList<>(pits(level, village));
        pits.removeIf(other -> same(other, pit));
        SITES.put(village.id(), List.copyOf(pits));
        var blocked = BLOCKED.get(village.id());
        if (blocked != null) blocked.removeIf(key -> pit.contains(BlockPos.getX(key), BlockPos.getZ(key)));
    }

    /**
     * Площади карьеров любых поселений, задевающие прямоугольник, с зазором {@link #GAP}: запреты выбора участка
     * стройки (дом не ляжет на котлован) и выбора нового карьера (R10).
     */
    static List<PlotPlanner.Area> areas(ServerLevel level, int minX, int minZ, int maxX, int maxZ) {
        var box = new net.minecraft.world.phys.AABB(minX - SIZE - GAP, level.getMinY(), minZ - SIZE - GAP, maxX + GAP + 1,
                level.getMaxY(), maxZ + GAP + 1);
        var areas = new java.util.ArrayList<PlotPlanner.Area>();
        for (var marker : level.getEntities(net.minecraft.world.entity.EntityType.MARKER, box, m -> m.getTags().contains(MARKER_TAG))) {
            var pos = marker.blockPosition();
            areas.add(new PlotPlanner.Area(PlotPlanner.Kind.ZONE, pos.getX() - GAP, level.getMinY(), pos.getZ() - GAP,
                    pos.getX() + SIZE - 1 + GAP, level.getMaxY(), pos.getZ() + SIZE - 1 + GAP));
        }
        return areas;
    }

    /**
     * Место карьера: квадрат {@link #SIZE}×{@link #SIZE} в кольце от {@link #INNER} радиуса до радиуса плюс
     * {@link #OUTER_MARGIN}, все колонки загружены, верх — природная земля, перепад верха не больше блока, жидкостей нет
     * на верхних двух уровнях и вокруг. Квадрат с зазором {@link #GAP} не задевает зоны знамён, другие карьеры и
     * {@code forbidden} (открытые стройки), с отступом в блок — лестницу шахтёра (J1). Из подходящих — ближайший к центру,
     * при равенстве — по координатам.
     */
    static Optional<QuarryPit> select(ServerLevel level, Village village, List<PlotPlanner.Area> forbidden) {
        var center = village.center();
        int radius = village.radius();
        long inner = Math.round(radius * INNER);
        long outer = (long) radius + OUTER_MARGIN;
        QuarryPit best = null;
        long bestDistance = Long.MAX_VALUE;
        // Зоны знамён игрока (P4) — не копать.
        var zones = ZoneBanners.of(level, village);
        int fromX = (int) (center.x() - outer), toX = (int) (center.x() + outer);
        int fromZ = (int) (center.z() - outer), toZ = (int) (center.z() + outer);
        var taken = new java.util.ArrayList<>(forbidden);
        taken.addAll(areas(level, fromX, fromZ, toX, toZ));
        // Лестница шахтёра (J1) с отступом в блок: карьер её не подрезает.
        var mine = MinerWork.marked(level, village).orElse(null);
        for (int x = fromX; x <= toX - SIZE; x += SITE_STEP) {
            for (int z = fromZ; z <= toZ - SIZE; z += SITE_STEP) {
                long cx = x + SIZE / 2 - center.x(), cz = z + SIZE / 2 - center.z();
                long distance = cx * cx + cz * cz;
                if (distance < inner * inner || distance > outer * outer || distance >= bestDistance) continue;
                if (Zone.blocksWork(zones, x - GAP, z - GAP, x + SIZE - 1 + GAP, z + SIZE - 1 + GAP)) continue;
                if (overlaps(taken, x, z)) continue;
                if (mine != null && mine.x() <= x + SIZE && mine.x() + MinePlanner.SIZE >= x
                        && mine.z() <= z + SIZE && mine.z() + MinePlanner.SIZE >= z) continue;
                var pit = site(level, x, z);
                if (pit.isEmpty()) continue;
                best = pit.get();
                bestDistance = distance;
            }
        }
        return Optional.ofNullable(best);
    }

    /** Квадрат карьера с углом {@code (x, z)} задевает запретную площадь по XZ (у площадей карьеров зазор уже учтён). */
    private static boolean overlaps(List<PlotPlanner.Area> areas, int x, int z) {
        int x1 = x + SIZE - 1, z1 = z + SIZE - 1;
        for (var area : areas) {
            if (area.minX() <= x1 + GAP && area.maxX() >= x - GAP && area.minZ() <= z1 + GAP && area.maxZ() >= z - GAP) return true;
        }
        return false;
    }

    private static Optional<QuarryPit> site(ServerLevel level, int x, int z) {
        int min = Integer.MAX_VALUE, max = Integer.MIN_VALUE;
        var cursor = new BlockPos.MutableBlockPos();
        for (int dx = -1; dx <= SIZE; dx++) {
            for (int dz = -1; dz <= SIZE; dz++) {
                var chunk = level.getChunkSource().getChunkNow((x + dx) >> 4, (z + dz) >> 4);
                if (chunk == null) return Optional.empty();
                // ChunkAccess.getHeight — Y верхнего блока колонны: это и есть верх карьера.
                int top = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, (x + dx) & 15, (z + dz) & 15);
                var state = chunk.getBlockState(cursor.set(x + dx, top, z + dz));
                if (!state.getFluidState().isEmpty()) return Optional.empty();
                boolean inside = dx >= 0 && dz >= 0 && dx < SIZE && dz < SIZE;
                if (!inside) continue;
                if (!GROUND.contains(state.getBlock()) || ProtectedBlocks.isProtected(level, cursor)) return Optional.empty();
                min = Math.min(min, top);
                max = Math.max(max, top);
                if (max - min > 1) return Optional.empty();
            }
        }
        return Optional.of(new QuarryPit(x, z, max, SIZE, DEPTH));
    }

    /**
     * Природный блок, который можно снять: из списка земли и камня или руда; без block entity, не постройка, разрушимый.
     * Тем же правилом шахтёр копает лестницу ({@link MinerWork}).
     */
    static boolean natural(ServerLevel level, BlockPos pos, BlockState state) {
        if (state.hasBlockEntity() || state.getDestroySpeed(level, pos) < 0 || ProtectedBlocks.isProtected(level, pos)) return false;
        if (GROUND.contains(state.getBlock())) return true;
        if (state.is(BlockTags.COAL_ORES) || state.is(BlockTags.IRON_ORES) || state.is(BlockTags.COPPER_ORES)) return true;
        // Трава, цветы и снег поверх земли снимаются вместе с ней.
        return state.canBeReplaced() && state.getFluidState().isEmpty();
    }

    private static boolean nearFluid(ServerLevel level, BlockPos pos) {
        for (var direction : Direction.values()) {
            var neighbor = pos.relative(direction);
            if (level.isLoaded(neighbor) && !level.getFluidState(neighbor).isEmpty()) return true;
        }
        return false;
    }

    // --- груз ---

    private void deposit(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        var chest = delivery.target();
        switch (delivery.tick(level, villager, village, warehouses)) {
            case WALKING -> {}
            case DELIVERED -> { delivery.clear(); stage = Stage.SEARCH; timer = 0; }
            case FAILED -> {
                delivery.clear();
                if (chest != null) blacklist.put(chest, now + UNREACHABLE_RETRY);
                waitFor(now, "склад полон или недоступен", Stage.SEARCH);
            }
        }
    }

    private boolean startDeposit(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses) {
        if (!delivery.needed(villager, 1) || !delivery.start(level, villager, village, warehouses, blacklist.keySet())) return false;
        CitizenJob.super.release(villager);
        stage = Stage.DEPOSIT;
        return true;
    }

    private long carried(Villager villager, ItemSpec spec) {
        var inventory = villager.getInventory();
        long count = 0;
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            var stack = inventory.getItem(slot);
            if (!stack.isEmpty() && dug.contains(stack.getItem()) && spec.matches(itemId(stack.getItem()), VillageEconomy.CATALOG)) {
                count += stack.getCount();
            }
        }
        return count;
    }

    private static boolean fits(SimpleContainer inventory, List<ItemStack> drops) {
        var copy = new SimpleContainer(inventory.getContainerSize());
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) copy.setItem(slot, inventory.getItem(slot).copy());
        for (var drop : drops) if (!copy.addItem(drop.copy()).isEmpty()) return false;
        return true;
    }

    private void waitFor(long now, String why, Stage after) {
        reason = why;
        retryAt = now + RETRY_TICKS;
        resume = after;
        stage = Stage.WAIT;
    }

    private static String itemId(Item item) { return BuiltInRegistries.ITEM.getKey(item).toString(); }

    /** Номер места каменотёса — индекс карьера поселения (R10); задаёт {@link CitizenController} по порядку UUID. */
    void place(int index) {
        if (index == place) return;
        place = index;
        if (stage == Stage.WALK || stage == Stage.DIG) {
            target = null;
            stage = Stage.SEARCH;
        }
    }

    @Override
    public void release(Villager villager) {
        target = null;
        delivery.clear();
        pickaxe.release();
        stage = Stage.SEARCH;
        CitizenJob.super.release(villager);
    }

    /** B5: шаг, который сход не прерывает (груз, захват, путь к чужой деревне). */
    @Override
    public boolean urgent() { return stage == Stage.DEPOSIT || delivery.target() != null; }

    @Override
    public String stage() {
        if (stage == Stage.WAIT) return "WAIT: " + reason;
        if (stage == Stage.SEARCH && !reason.isEmpty()) return reason;
        return target == null ? stage.name() : stage.name() + " " + target.toShortString();
    }
}

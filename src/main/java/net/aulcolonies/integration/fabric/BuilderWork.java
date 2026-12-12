package net.aulcolonies.integration.fabric;

import net.aulcolonies.economy.TaskReservations;
import net.aulcolonies.village.Village;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.SignBlock;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.entity.SignText;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SequencedMap;

/**
 * Рабочий цикл строителя для стройки, заданной командой: взять материалы со склада своего поселения → дойти до
 * площадки → снять помехи (настоящие drops в инвентарь) и поставить блоки в порядке {@code BuildOrder} по одному
 * за {@link #ACTION_TICKS} тиков → по завершении отнести остаток на склад. Предметы не создаются: каждый блок
 * стоит столько, сколько считает {@code MaterialList}. Нехватка, защищённый блок, недоступная цель и
 * {@code mob_griefing=false} приостанавливают стройку с причиной; проверка повторяется раз в {@link #RETRY_TICKS}.
 * Без стройки строитель вешает колокол дочернего поселения ({@link BellWork}), если он есть на складе, а у центра колокола нет,
 * и прокладывает дорогу к соседней деревне ({@link RoadWork}), если она у деревни есть.
 */
final class BuilderWork implements CitizenJob {
    static final int ACTION_TICKS = 3;
    static final int RETRY_TICKS = 100;
    private static final int UNREACHABLE_RETRY = 400;
    private static final int OBSTRUCTED_LIMIT = 100;
    private static final double REACH = 7.0;
    /** Ключ надписи «Склад» на табличке малого склада; клиент без мода видит запасной русский текст. */
    static final String WAREHOUSE_SIGN = "sign.aul_colonies.warehouse";
    private static final int ROAD_DEPOSIT = 32;
    private static final int STAND_GAP = 2;

    private enum Stage { IDLE, BUILD, FETCH, DEPOSIT, WAIT }

    private final ConstructionSites sites;
    private Stage stage = Stage.IDLE;
    private BuildSite site;
    private int timer;
    private long retryAt;
    private int obstructed;
    private BlockPos walkingTo;
    private final WalkProgress walk = new WalkProgress();
    private final Map<BlockPos, Long> blacklist = new HashMap<>();
    private final WarehouseWithdrawal withdrawal = new WarehouseWithdrawal();
    private final RoadWork road;
    private final BellWork bell;
    private SequencedMap<String, Long> wants = new LinkedHashMap<>();
    /** Сколько каждого предмета строитель оставляет себе при доставке на склад; пусто — отдать всё. */
    private Map<String, Integer> keep = Map.of();
    private final WarehouseDelivery delivery;

    private int roadDirt() { return road.keptDirt(); }

    BuilderWork(ConstructionSites sites) {
        this.sites = sites;
        this.road = new RoadWork(sites);
        this.bell = new BellWork(sites);
        // Колокол для центра остаётся у строителя; земля для ям дороги — тоже, пока нет стройки (со стройкой решает карта keep).
        this.delivery = new WarehouseDelivery(stack -> isCargo(stack) && !bell.keeping(stack),
                stack -> keep.getOrDefault(BuildSite.itemId(stack.getItem()), 0)
                        + (site == null && stack.is(Items.DIRT) ? roadDirt() : 0)
                        + (site == null && stack.is(Items.COBBLESTONE) ? road.keptStone() : 0));
    }

    @Override
    public void tick(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses) {
        if (CitizenJob.offDuty(level, villager)) return;
        long now = level.getGameTime();
        blacklist.values().removeIf(until -> until < now);
        // R5: строитель держится своей стройки, пока она открыта; новый берёт стройку, где строителей меньше.
        var current = site != null && site.open() && sites.contains(site) ? site : sites.active(village.id());
        if (current != null && !current.dimension().equals(level.dimension().identifier().toString())) current = null;
        if (current != site || (site != null && !site.claim(villager, now))) {
            if (site != null) site.unclaim(villager);
            site = null;
            keep = Map.of();
            if (stage != Stage.DEPOSIT) { stopWalking(villager); stage = Stage.IDLE; }
            if (current != null && current.claim(villager, now)) {
                road.stop(villager);
                bell.stop(villager);
                site = current;
                if (stage != Stage.DEPOSIT) stage = Stage.BUILD;
                // Новый строитель (или та же стройка после рестарта): резерв учитывает то, что уже у него в руках.
                if (site.loaded(level)) site.sync(level, village, warehouses);
            }
        }
        switch (stage) {
            case IDLE -> idle(level, villager, village, warehouses, now);
            case BUILD -> build(level, villager, village, warehouses, now);
            case WAIT -> { if (now >= retryAt) stage = Stage.BUILD; }
            case FETCH -> fetch(level, villager, village, warehouses, now);
            case DEPOSIT -> deposit(level, villager, village, warehouses, now);
        }
    }

    /** Без стройки строитель относит груз на склад, а затем прокладывает дорогу, если она у деревни есть. */
    private void idle(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        if (site != null) { stage = Stage.BUILD; return; }
        // Колокол дочернего поселения (P11): если на складе есть колокол, а у центра его нет, строитель идёт ставить.
        if (bell.tick(level, villager, village, warehouses)) { road.stop(villager); return; }
        // На дороге drops (снежки, семена) копятся до порога: поход на склад ради каждого был бы дольше самой работы.
        if (now >= retryAt && delivery.needed(villager, road.active() ? ROAD_DEPOSIT : 1)) {
            if (startDeposit(level, villager, village, warehouses)) { road.stop(villager); return; }
            retryAt = now + RETRY_TICKS;
        }
        road.tick(level, villager, village, warehouses);
    }

    private void build(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        if (site == null) { stage = Stage.IDLE; return; }
        if (!site.loaded(level)) { wait(villager, now, "площадка не загружена"); return; }
        int index = site.next(level, villager);
        if (index < 0) { finish(level, villager, village, warehouses); return; }
        if (!level.getGameRules().get(GameRules.MOB_GRIEFING)) {
            wait(villager, now, "mob_griefing=false: строитель не меняет блоки");
            return;
        }
        var step = site.steps().get(index);
        var pos = site.pos(step);
        var expected = site.target(step);
        var current = level.getBlockState(pos);
        boolean needsBreak = !current.isAir() && (expected.isAir() || !current.canBeReplaced());
        if (needsBreak) {
            breakBlock(level, villager, village, warehouses, now, pos, current);
            return;
        }
        var traits = site.traits(step);
        if (traits.count() > 0 && carried(villager).getOrDefault(traits.item(), 0) < traits.count()) {
            startFetch(level, villager, village, warehouses, now, index, traits.item());
            return;
        }
        if (!inReach(villager, pos)) { approach(level, villager, now, pos); return; }
        if (!level.isUnobstructed(expected, pos, CollisionContext.empty())) {
            // Клетку занимает существо (часто сам строитель): отходим на внешнюю сторону площадки и ждём.
            if (++obstructed > OBSTRUCTED_LIMIT) {
                // Строитель, оказавшийся на крыше или внутри стен, сам не выйдет: ставим его на кольцо.
                if (!leaveSite(level, villager, pos)) site.pause("клетка " + format(pos) + " занята существом");
                else obstructed = 0;
            }
            walkTo(villager, stand(level, pos));
            return;
        }
        obstructed = 0;
        CitizenJob.look(villager, pos);
        if (timer > 0) { timer--; return; }
        timer = ACTION_TICKS;
        if (!level.setBlock(pos, expected, Block.UPDATE_CLIENTS)) return;
        // Регистрируем только одиночный сундук, только что установленный самим строителем.
        // Уже стоящий сундук игрока никогда не забираем по совпадению с чертежом.
        boolean warehouse = VillageDevelopment.isWarehouse(site.blueprint().id());
        if (expected.is(Blocks.CHEST) && expected.getValue(ChestBlock.TYPE) == ChestType.SINGLE && warehouse) {
            var result = SettlementContainers.register(level, village, warehouses, pos);
            if (!result.outcome().success()) {
                // Если откат не удался и сундук остался в мире, его стоимость всё равно списывается.
                if (!level.setBlock(pos, current, Block.UPDATE_CLIENTS) && level.getBlockState(pos).is(Blocks.CHEST)) {
                    remove(villager, traits.item(), traits.count());
                }
                wait(villager, now, "не удалось зарегистрировать складской сундук: " + result.outcome());
                return;
            }
        }
        // Табличка склада подписывается сразу: текст не входит в состояние блока, поэтому чертёж его не хранит.
        if (warehouse && expected.getBlock() instanceof SignBlock && level.getBlockEntity(pos) instanceof SignBlockEntity sign) {
            sign.setText(new SignText().setMessage(1, Component.translatableWithFallback(WAREHOUSE_SIGN, "Склад")), true);
            sign.setWaxed(true);
        }
        if (traits.count() > 0) remove(villager, traits.item(), traits.count());
        // Брёвна построек отмечаются так же, как поставленные игроком: лесоруб их не рубит.
        if (ProtectedBlocks.protects(expected)) ProtectedBlocks.mark(level, pos);
        level.gameEvent(GameEvent.BLOCK_PLACE, pos, GameEvent.Context.of(villager, expected));
        var sound = expected.getSoundType();
        level.playSound(null, pos, sound.getPlaceSound(), SoundSource.BLOCKS, (sound.getVolume() + 1.0f) / 2.0f, sound.getPitch() * 0.8f);
        villager.swing(InteractionHand.MAIN_HAND);
        site.activate();
    }

    private void breakBlock(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now,
                            BlockPos pos, BlockState current) {
        if (ProtectedBlocks.isProtected(level, pos) || current.hasBlockEntity() || current.getDestroySpeed(level, pos) < 0) {
            wait(villager, now, "защищённый блок " + BuiltInRegistries.BLOCK.getKey(current.getBlock()) + " в " + format(pos));
            return;
        }
        var drops = Block.getDrops(current, level, pos, null, villager, ItemStack.EMPTY);
        if (!fits(villager.getInventory(), drops)) {
            keep = needs(level, villager);
            if (!startDeposit(level, villager, village, warehouses)) wait(villager, now, "инвентарь полон, склад недоступен");
            return;
        }
        if (!inReach(villager, pos)) { approach(level, villager, now, pos); return; }
        CitizenJob.look(villager, pos);
        if (timer > 0) { timer--; return; }
        timer = ACTION_TICKS;
        level.destroyBlock(pos, false, villager);
        for (var drop : drops) {
            var rest = villager.getInventory().addItem(drop);
            // Место проверено заранее; на случай расхождения остаток не пропадает, а ложится рядом.
            if (!rest.isEmpty()) Block.popResource(level, villager.blockPosition(), rest);
        }
        villager.swing(InteractionHand.MAIN_HAND);
        site.activate();
    }

    private void startFetch(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now,
                            int index, String item) {
        var remaining = site.remaining(level);
        var carried = carried(villager);
        wants = new LinkedHashMap<>();
        var steps = site.steps();
        // Сначала то, что нужно ближайшим шагам: при нехватке места в инвентаре важнее текущий блок.
        for (int i = index; i < steps.size(); i++) addWant(site.traits(steps.get(i)).item(), remaining, carried);
        for (var name : remaining.keySet()) addWant(name, remaining, carried);
        if (!obtainable(level, village, warehouses, item)) {
            // Текущий блок поставить нечем: стройка ждёт, а не ходит за материалами для следующих шагов.
            var missing = site.sync(level, village, warehouses);
            if (missing.isEmpty()) missing = new java.util.TreeMap<>(Map.of(item, (long) remaining.getOrDefault(item, 0)));
            wait(villager, now, "не хватает: " + describe(missing));
            return;
        }
        if (!hasRoom(villager.getInventory(), item)) {
            // Нужный предмет есть на складе, но его некуда положить: относим всё, кроме него, и берём заново позже.
            keep = Map.of(item, remaining.getOrDefault(item, 0));
            if (!startDeposit(level, villager, village, warehouses)) wait(villager, now, "инвентарь полон, склад недоступен");
            return;
        }
        if (withdrawal.start(level, villager, village, warehouses, site, wants, blacklist.keySet())) {
            site.activate();
            stage = Stage.FETCH;
            return;
        }
        site.sync(level, village, warehouses);
        wait(villager, now, "склад с материалами недоступен");
    }

    /** На складе есть хотя бы один такой предмет, не занятый чужими резервами. */
    private boolean obtainable(ServerLevel level, Village village, WarehouseJournal warehouses, String item) {
        var stock = VillageEconomy.stockById(WarehouseStock.read(level, village, warehouses));
        long others = TaskReservations.reservedByOthers(site.ledger(), site.owner(), site.placeholder(item), item);
        return stock.getOrDefault(item, 0L) > others;
    }

    private void addWant(String item, Map<String, Integer> remaining, Map<String, Integer> carried) {
        if (item == null || wants.containsKey(item)) return;
        long want = remaining.getOrDefault(item, 0) - carried.getOrDefault(item, 0);
        if (want > 0) wants.put(item, want);
    }

    private void fetch(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        if (site == null) { withdrawal.clear(); stage = Stage.IDLE; return; }
        var chest = withdrawal.target();
        switch (withdrawal.tick(level, villager, village, warehouses, site, wants)) {
            case WALKING -> {}
            case TOOK -> {
                site.sync(level, village, warehouses);
                stage = Stage.BUILD;
            }
            case NOTHING -> {
                // Предметы забрали раньше или их некуда положить: эта пара не выбирается до следующей проверки.
                if (chest != null) blacklist.put(chest, now + RETRY_TICKS);
                stage = Stage.BUILD;
            }
            case FAILED -> {
                withdrawal.clear();
                if (chest != null) blacklist.put(chest, now + UNREACHABLE_RETRY);
                stage = Stage.BUILD;
            }
        }
    }

    private void deposit(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        var chest = delivery.target();
        switch (delivery.tick(level, villager, village, warehouses)) {
            case WALKING -> {}
            case DELIVERED -> stage = site != null ? Stage.BUILD : Stage.IDLE;
            case FAILED -> {
                delivery.clear();
                if (chest != null) blacklist.put(chest, now + UNREACHABLE_RETRY);
                retryAt = now + RETRY_TICKS;
                stage = site != null ? Stage.BUILD : Stage.IDLE;
            }
        }
    }

    private boolean startDeposit(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses) {
        if (!delivery.needed(villager, 1) || !delivery.start(level, villager, village, warehouses, blacklist.keySet())) return false;
        stopWalking(villager);
        stage = Stage.DEPOSIT;
        return true;
    }

    /** Все клетки как в чертеже: резерв снимается, остаток материалов и drops уходят на склад. */
    private void finish(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses) {
        sites.finish(level, site);
        site.unclaim(villager);
        site = null;
        keep = Map.of();
        stopWalking(villager);
        stage = Stage.IDLE;
        retryAt = 0;
        startDeposit(level, villager, village, warehouses);
    }

    private void wait(Villager villager, long now, String reason) {
        site.pause(reason);
        stopWalking(villager);
        retryAt = now + RETRY_TICKS;
        stage = Stage.WAIT;
    }

    // --- движение ---

    private void approach(ServerLevel level, Villager villager, long now, BlockPos pos) {
        var stand = stand(level, pos);
        if (!stand.equals(walkingTo)) {
            walkingTo = stand;
            walk.start(level);
        }
        if (walk.failed(level, villager, stand)) {
            walkingTo = null;
            if (leaveSite(level, villager, pos)) return;
            wait(villager, now, "недостижима клетка " + format(pos));
            retryAt = now + UNREACHABLE_RETRY;
            return;
        }
        CitizenJob.walk(villager, stand, 0);
    }

    /**
     * Строитель внутри габаритов стройки выше фундамента не может дойти до кольца: фундамент проходим, и житель, зашедший по
     * нему к дальней стороне, остаётся запертым растущими стенами, а затем «столбом» из прыжков и своих же блоков поднимается
     * на крышу (R4: двое строителей расходятся по сторонам дома). Такого строителя ставим на точку стояния возле цели.
     * @return {@code true}, если строитель был внутри и перенесён
     */
    private boolean leaveSite(ServerLevel level, Villager villager, BlockPos target) {
        var bounds = site.bounds();
        var at = villager.blockPosition();
        if (at.getX() < bounds.min().getX() || at.getX() > bounds.max().getX() || at.getZ() < bounds.min().getZ()
                || at.getZ() > bounds.max().getZ() || at.getY() <= bounds.min().getY()) return false;
        var stand = stand(level, target);
        if (stand.equals(target)) return false;
        stopWalking(villager);
        villager.teleportTo(stand.getX() + 0.5, stand.getY(), stand.getZ() + 0.5);
        return true;
    }

    private void walkTo(Villager villager, BlockPos stand) {
        CitizenJob.walk(villager, stand, 0);
    }

    private void stopWalking(Villager villager) {
        walkingTo = null;
        CitizenJob.super.release(villager);
    }

    private static boolean inReach(Villager villager, BlockPos pos) {
        return villager.getEyePosition().distanceToSqr(Vec3.atCenterOf(pos)) <= REACH * REACH;
    }

    /** Ближайшая к цели точка стояния на кольце вокруг площадки: строитель не стоит в клетках, которые заполняет. */
    private BlockPos stand(ServerLevel level, BlockPos target) {
        var bounds = site.bounds();
        // Кольцо на расстоянии двух блоков: стоящий у самой границы житель задевает крайние клетки своим хитбоксом.
        int minX = bounds.min().getX() - STAND_GAP, maxX = bounds.max().getX() + STAND_GAP;
        int minZ = bounds.min().getZ() - STAND_GAP, maxZ = bounds.max().getZ() + STAND_GAP;
        BlockPos best = null;
        double bestDistance = Double.MAX_VALUE;
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                if (x != minX && x != maxX && z != minZ && z != maxZ) continue;
                double distance = target.distToCenterSqr(x + 0.5, target.getY() + 0.5, z + 0.5);
                if (distance >= bestDistance) continue;
                var floor = standable(level, x, z, bounds.min().getY());
                if (floor == null) continue;
                best = floor;
                bestDistance = distance;
            }
        }
        return best != null ? best : target;
    }

    private static BlockPos standable(ServerLevel level, int x, int z, int baseY) {
        for (int y = baseY + 1; y >= baseY - 3; y--) {
            var pos = new BlockPos(x, y, z);
            if (!level.isLoaded(pos)) return null;
            var below = pos.below();
            if (level.getBlockState(below).isFaceSturdy(level, below, Direction.UP)
                    && level.getBlockState(pos).getCollisionShape(level, pos).isEmpty()
                    && level.getBlockState(pos.above()).getCollisionShape(level, pos.above()).isEmpty()) return pos;
        }
        return null;
    }

    // --- инвентарь ---

    /** Груз строителя — всё, кроме еды и семян, которые ванильный житель собирает для себя, и лопаты для дороги. */
    private static boolean isCargo(ItemStack stack) {
        return !stack.is(ItemTags.VILLAGER_PICKS_UP) && !stack.is(ItemTags.SHOVELS);
    }

    private Map<String, Integer> needs(ServerLevel level, Villager villager) {
        return site == null ? Map.of() : site.remaining(level);
    }

    static Map<String, Integer> carried(Villager villager) {
        var result = new HashMap<String, Integer>();
        var inventory = villager.getInventory();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            var stack = inventory.getItem(slot);
            if (!stack.isEmpty()) result.merge(BuildSite.itemId(stack.getItem()), stack.getCount(), Integer::sum);
        }
        return result;
    }

    private static void remove(Villager villager, String item, int count) {
        var inventory = villager.getInventory();
        int left = count;
        for (int slot = 0; slot < inventory.getContainerSize() && left > 0; slot++) {
            var stack = inventory.getItem(slot);
            if (stack.isEmpty() || !BuildSite.itemId(stack.getItem()).equals(item)) continue;
            int taken = Math.min(left, stack.getCount());
            stack.shrink(taken);
            left -= taken;
        }
        inventory.setChanged();
    }

    private static boolean hasRoom(SimpleContainer inventory, String item) {
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            var stack = inventory.getItem(slot);
            if (stack.isEmpty()) return true;
            if (BuildSite.itemId(stack.getItem()).equals(item) && stack.getCount() < stack.getMaxStackSize()) return true;
        }
        return false;
    }

    /** Поместятся ли все drops в инвентарь, не изменяя его. */
    private static boolean fits(SimpleContainer inventory, List<ItemStack> drops) {
        var copy = new SimpleContainer(inventory.getContainerSize());
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) copy.setItem(slot, inventory.getItem(slot).copy());
        for (var drop : drops) {
            if (!copy.addItem(drop.copy()).isEmpty()) return false;
        }
        return true;
    }

    private static String describe(Map<String, Long> missing) {
        var parts = new java.util.ArrayList<String>();
        missing.forEach((item, count) -> parts.add(item + " ×" + count));
        return String.join(", ", parts);
    }

    private static String format(BlockPos pos) { return pos.getX() + " " + pos.getY() + " " + pos.getZ(); }

    /** Житель больше не работает строителем (смерть, смена роли): стройку может взять другой. */
    @Override
    public void release(Villager villager) {
        CitizenJob.super.release(villager);
        road.stop(villager);
        bell.stop(villager);
        if (site != null) site.unclaim(villager);
    }

    /** B5: шаг, который сход не прерывает (груз, захват, путь к чужой деревне). */
    @Override
    public boolean urgent() { return stage == Stage.FETCH || stage == Stage.DEPOSIT || bell.active(); }

    /** На сходе строитель держит место на своей стройке: иначе захват истёк бы, и груз в руках выпал бы из резерва. */
    @Override
    public void hold(ServerLevel level, Villager villager) {
        if (site != null && site.open()) site.claim(villager, level.getGameTime());
    }

    @Override
    public String stage() { return stage == Stage.IDLE && bell.active() ? "BELL" : stage == Stage.IDLE && road.active() ? "ROAD" : stage.name(); }
}

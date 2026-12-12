package net.aulcolonies.integration.fabric;

import net.aulcolonies.citizen.GolemRule;
import net.aulcolonies.economy.NeedPolicy;
import net.aulcolonies.economy.ReservationLedger;
import net.aulcolonies.economy.TaskReservations;
import net.aulcolonies.village.Village;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.gamerules.GameRules;

import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * Стражник (волна 6, первая обязанность — освещение): днём находит тёмные места территории ({@link LightingSurvey}), берёт
 * со склада факелы под резерв {@code task:light:<UUID>} и ставит их по одному, расходуя настоящий факел из инвентаря.
 * Без факелов на складе ждёт: их изготавливает ремесленник по запросу плана (палка и уголь или древесный уголь).
 * При {@code mob_griefing=false} блоки не ставятся. Когда территория освещена, несённые факелы относит на склад.
 */
final class GuardWork implements CitizenJob {
    static final String OWNER_PREFIX = "task:light:";
    /** Факелов за одну поездку на склад. */
    static final int BATCH = 16;
    static final int SEARCH_LIMIT = 64;
    private static final int SEARCH_COOLDOWN = 40;
    private static final int RETRY_TICKS = 200;
    private static final int UNREACHABLE_RETRY = 1200;
    private static final String NO_PLACEHOLDER = "";
    private static final String TORCH = "minecraft:torch";

    private enum Stage { SEARCH, FETCH, WALK, GOLEM, DEPOSIT, WAIT }
    static final String IRON_BLOCK = "minecraft:iron_block";
    static final String PUMPKIN = "minecraft:carved_pumpkin";

    private record LightTask(ReservationLedger ledger, String owner) implements WarehouseWithdrawal.Task {
        @Override public String placeholder(String itemId) { return NO_PLACEHOLDER; }
    }

    private final ConstructionSites sites;
    private Stage stage = Stage.SEARCH;
    private Stage resume = Stage.SEARCH;
    private String reason = "";
    private long retryAt;
    private int timer;
    private BlockPos target;
    private LightTask task;
    private TreeMap<String, Long> wants = new TreeMap<>();
    private final Map<BlockPos, Long> blacklist = new HashMap<>();
    private final WarehouseWithdrawal withdrawal = new WarehouseWithdrawal();
    private final WarehouseDelivery delivery = new WarehouseDelivery(stack -> stack.is(Items.TORCH), stack -> 0);
    private final WalkProgress walk = new WalkProgress();

    GuardWork(ConstructionSites sites) {
        this.sites = sites;
    }

    @Override
    public void tick(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses) {
        var economy = sites.economy();
        if (economy == null) {
            reason = "экономика сессии не подключена";
            return;
        }
        var ledger = economy.ledger(village.id());
        if (task == null || task.ledger() != ledger) task = new LightTask(ledger, OWNER_PREFIX + villager.getUUID());
        if (CitizenJob.offDuty(level, villager)) return;
        long now = level.getGameTime();
        blacklist.values().removeIf(until -> until < now);
        switch (stage) {
            case WAIT -> { if (now >= retryAt) { stage = resume; reason = ""; } }
            case SEARCH -> search(level, villager, village, warehouses, now);
            case FETCH -> fetch(level, villager, village, warehouses, now);
            case WALK -> walkAndPlace(level, villager, now);
            case GOLEM -> buildGolem(level, villager, village, now);
            case DEPOSIT -> deposit(level, villager, village, warehouses, now);
        }
    }

    private void search(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        if (--timer > 0) return;
        timer = SEARCH_COOLDOWN;
        if (!level.getGameRules().get(GameRules.MOB_GRIEFING)) {
            waitFor(now, "mob_griefing=false: ставить факелы нельзя", Stage.SEARCH);
            return;
        }
        // Голем (вторая обязанность): материалы в руках - к месту сборки; голема не хватает и материалы на складе - за ними.
        if (golems(level, village) > 0) {
            if (carriesGolem(villager)) {
                target = golemSite(level, village, blacklist.keySet());
                if (target == null) {
                    waitFor(now, "нет места для сборки голема у центра", Stage.SEARCH);
                    return;
                }
                walk.start(level);
                stage = Stage.GOLEM;
                return;
            }
            if (warehouses.writable() && fetchGolem(level, villager, village, warehouses)) return;
        }
        var spots = LightingSurvey.darkSpots(level, village, SEARCH_LIMIT).stream().filter(spot -> !blacklist.containsKey(spot)).toList();
        int carried = torches(villager);
        if (spots.isEmpty()) {
            task.ledger().releaseOwner(task.owner());
            if (carried > 0 && delivery.start(level, villager, village, warehouses, blacklist.keySet())) {
                stage = Stage.DEPOSIT;
                return;
            }
            reason = "территория освещена";
            return;
        }
        if (carried > 0) {
            var from = villager.blockPosition();
            target = spots.stream().min(java.util.Comparator.comparingDouble(spot -> spot.distSqr(from))).orElseThrow();
            walk.start(level);
            reason = "";
            stage = Stage.WALK;
            return;
        }
        if (!warehouses.writable()) {
            waitFor(now, "журнал складов в защитном режиме", Stage.SEARCH);
            return;
        }
        wants = new TreeMap<>(Map.of(TORCH, (long) Math.min(BATCH, spots.size())));
        var stock = VillageEconomy.stockById(WarehouseStock.read(level, village, warehouses));
        TaskReservations.sync(task.ledger(), task.owner(), NeedPolicy.CONSTRUCTION_PRIORITY, wants, stock, item -> NO_PLACEHOLDER);
        if (withdrawal.start(level, villager, village, warehouses, task, wants, blacklist.keySet())) {
            stage = Stage.FETCH;
            return;
        }
        task.ledger().releaseOwner(task.owner());
        waitFor(now, "нет факелов на складе: тёмных мест " + spots.size(), Stage.SEARCH);
    }

    private void fetch(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        var chest = withdrawal.target();
        switch (withdrawal.tick(level, villager, village, warehouses, task, wants)) {
            case WALKING -> {}
            case TOOK, NOTHING -> {
                if (chest != null && torches(villager) == 0) blacklist.put(chest, now + RETRY_TICKS);
                endFetch();
            }
            case FAILED -> {
                if (chest != null) blacklist.put(chest, now + UNREACHABLE_RETRY);
                endFetch();
            }
        }
    }

    private void endFetch() {
        task.ledger().releaseOwner(task.owner());
        withdrawal.clear();
        stage = Stage.SEARCH;
        timer = 0;
    }

    private void walkAndPlace(ServerLevel level, Villager villager, long now) {
        if (target == null || !LightingSurvey.stillDark(level, target)) {
            target = null;
            stage = Stage.SEARCH;
            timer = 0;
            return;
        }
        if (!CitizenJob.close(villager, target, 2.5)) {
            CitizenJob.walk(villager, target, 1);
            if (walk.failed(level, villager, target)) {
                blacklist.put(target, now + UNREACHABLE_RETRY);
                target = null;
                stage = Stage.SEARCH;
            }
            return;
        }
        if (!take(villager)) {
            target = null;
            stage = Stage.SEARCH;
            return;
        }
        CitizenJob.look(villager, target);
        level.setBlockAndUpdate(target, Blocks.TORCH.defaultBlockState());
        level.playSound(null, target, SoundEvents.WOOD_PLACE, SoundSource.BLOCKS, 1.0f, 1.0f);
        villager.swing(InteractionHand.MAIN_HAND);
        target = null;
        stage = Stage.SEARCH;
        timer = 0;
    }

    /** Сколько големов не хватает поселению ({@link GolemRule}). */
    static int golems(ServerLevel level, Village village) {
        var residents = CitizenController.residents(level, village).size();
        var center = village.center();
        int radius = village.radius();
        var box = new net.minecraft.world.phys.AABB(center.x() - radius, center.y() - 24, center.z() - radius,
                center.x() + radius + 1, center.y() + 24, center.z() + radius + 1);
        int golems = level.getEntitiesOfClass(net.minecraft.world.entity.animal.golem.IronGolem.class, box,
                golem -> golem.isAlive() && CitizenController.inside(village, golem.getBlockX(), golem.getBlockZ())).size();
        return GolemRule.shortfall(residents, golems);
    }

    private boolean carriesGolem(Villager villager) {
        return count(villager, Items.IRON_BLOCK) >= GolemRule.IRON_BLOCKS && count(villager, Items.CARVED_PUMPKIN) >= 1;
    }

    /** Поход на склад за железными блоками и тыквой, если склад отдаёт всё недостающее. */
    private boolean fetchGolem(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses) {
        var need = new TreeMap<String, Long>();
        long iron = GolemRule.IRON_BLOCKS - count(villager, Items.IRON_BLOCK);
        long pumpkin = 1 - count(villager, Items.CARVED_PUMPKIN);
        if (iron > 0) need.put(IRON_BLOCK, iron);
        if (pumpkin > 0) need.put(PUMPKIN, pumpkin);
        var stock = VillageEconomy.stockById(WarehouseStock.read(level, village, warehouses));
        for (var entry : need.entrySet()) {
            long free = stock.getOrDefault(entry.getKey(), 0L)
                    - TaskReservations.reservedByOthers(task.ledger(), task.owner(), NO_PLACEHOLDER, entry.getKey());
            if (free < entry.getValue()) return false;
        }
        wants = need;
        TaskReservations.sync(task.ledger(), task.owner(), NeedPolicy.CONSTRUCTION_PRIORITY, wants, stock, item -> NO_PLACEHOLDER);
        if (withdrawal.start(level, villager, village, warehouses, task, wants, blacklist.keySet())) {
            stage = Stage.FETCH;
            return true;
        }
        task.ledger().releaseOwner(task.owner());
        return false;
    }

    /**
     * Место сборки у центра: природная земля, над ней пустой объём 3x3x3 (голем шире блока), без зон игрока, ближайшее
     * к центру в кольце 4-12 блоков.
     */
    private static BlockPos golemSite(ServerLevel level, Village village, java.util.Set<BlockPos> skip) {
        var center = village.center();
        var zones = ZoneBanners.of(level, village);
        BlockPos best = null;
        long bestDistance = Long.MAX_VALUE;
        for (int dx = -12; dx <= 12; dx += 2) {
            for (int dz = -12; dz <= 12; dz += 2) {
                long distance = (long) dx * dx + (long) dz * dz;
                if (distance < 16 || distance > 144 || distance >= bestDistance) continue;
                int x = center.x() + dx, z = center.z() + dz;
                var chunk = level.getChunkSource().getChunkNow(x >> 4, z >> 4);
                if (chunk == null || net.aulcolonies.village.Zone.blocksWork(zones, x - 1, z - 1, x + 1, z + 1)) continue;
                // ChunkAccess.getHeight — Y верхнего блока колонны, основание голема — на клетку выше.
                int top = chunk.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x & 15, z & 15) + 1;
                var base = new BlockPos(x, top, z);
                if (skip.contains(base)) continue;
                if (!LightingSurvey.natural(level.getBlockState(base.below())) || !clear(level, base)) continue;
                best = base;
                bestDistance = distance;
            }
        }
        return best;
    }

    private static boolean clear(ServerLevel level, BlockPos base) {
        for (int x = -1; x <= 1; x++) for (int y = 0; y <= 2; y++) for (int z = -1; z <= 1; z++) {
            var pos = base.offset(x, y, z);
            if (!level.isLoaded(pos) || !level.getBlockState(pos).isAir()) return false;
        }
        return true;
    }

    /** Ванильная сборка голема: железо буквой Т, сверху тыква; игра сама превращает блоки в голема. */
    private void buildGolem(ServerLevel level, Villager villager, Village village, long now) {
        if (target == null || !clear(level, target) || !carriesGolem(villager)) {
            target = null;
            stage = Stage.SEARCH;
            timer = 0;
            return;
        }
        if (!CitizenJob.close(villager, target, 3.5)) {
            CitizenJob.walk(villager, target.offset(2, 0, 0), 1);
            if (walk.failed(level, villager, target)) {
                blacklist.put(target, now + UNREACHABLE_RETRY);
                target = null;
                stage = Stage.SEARCH;
            }
            return;
        }
        if (!level.getGameRules().get(GameRules.MOB_GRIEFING)) {
            waitFor(now, "mob_griefing=false: собирать голема нельзя", Stage.SEARCH);
            return;
        }
        CitizenJob.look(villager, target);
        var iron = Blocks.IRON_BLOCK.defaultBlockState();
        for (var pos : java.util.List.of(target, target.above().west(), target.above(), target.above().east())) {
            level.setBlockAndUpdate(pos, iron);
        }
        remove(villager, Items.IRON_BLOCK, GolemRule.IRON_BLOCKS);
        remove(villager, Items.CARVED_PUMPKIN, 1);
        level.setBlockAndUpdate(target.above(2), Blocks.CARVED_PUMPKIN.defaultBlockState());
        villager.swing(InteractionHand.MAIN_HAND);
        // Голем деревни, а не игрока: он заступается за жителей и против игроков с дурной репутацией.
        for (var golem : level.getEntitiesOfClass(net.minecraft.world.entity.animal.golem.IronGolem.class,
                new net.minecraft.world.phys.AABB(target).inflate(3), golem -> golem.tickCount < 5)) {
            golem.setPlayerCreated(false);
        }
        target = null;
        stage = Stage.SEARCH;
        timer = 0;
    }

    private static int count(Villager villager, net.minecraft.world.item.Item item) {
        var inventory = villager.getInventory();
        int count = 0;
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            var stack = inventory.getItem(slot);
            if (stack.is(item)) count += stack.getCount();
        }
        return count;
    }

    private static void remove(Villager villager, net.minecraft.world.item.Item item, int amount) {
        var inventory = villager.getInventory();
        int left = amount;
        for (int slot = 0; slot < inventory.getContainerSize() && left > 0; slot++) {
            var stack = inventory.getItem(slot);
            if (!stack.is(item)) continue;
            int taken = Math.min(left, stack.getCount());
            stack.shrink(taken);
            left -= taken;
        }
        inventory.setChanged();
    }

    private void deposit(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        var chest = delivery.target();
        switch (delivery.tick(level, villager, village, warehouses)) {
            case WALKING -> {}
            case DELIVERED -> stage = Stage.SEARCH;
            case FAILED -> {
                delivery.clear();
                if (chest != null) blacklist.put(chest, now + UNREACHABLE_RETRY);
                waitFor(now, "склад не принимает факелы", Stage.SEARCH);
            }
        }
    }

    private void waitFor(long now, String why, Stage after) {
        reason = why;
        retryAt = now + RETRY_TICKS;
        resume = after;
        stage = Stage.WAIT;
    }

    private static int torches(Villager villager) {
        var inventory = villager.getInventory();
        int count = 0;
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            var stack = inventory.getItem(slot);
            if (stack.is(Items.TORCH)) count += stack.getCount();
        }
        return count;
    }

    /** Расходует один настоящий факел из инвентаря. */
    private static boolean take(Villager villager) {
        var inventory = villager.getInventory();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            ItemStack stack = inventory.getItem(slot);
            if (stack.is(Items.TORCH)) {
                stack.shrink(1);
                inventory.setChanged();
                return true;
            }
        }
        return false;
    }

    /** Житель больше не стражник: резерв снимается, факелы сдаст общий шаг смены роли. */
    @Override
    public void release(Villager villager) {
        CitizenJob.super.release(villager);
        withdrawal.clear();
        delivery.clear();
        if (task != null) task.ledger().releaseOwner(task.owner());
        target = null;
        stage = Stage.SEARCH;
    }

    /** B5: шаг, который сход не прерывает (груз, захват, путь к чужой деревне). */
    @Override
    public boolean urgent() { return stage == Stage.FETCH || stage == Stage.GOLEM || stage == Stage.DEPOSIT; }

    @Override
    public String stage() {
        var text = new StringBuilder(stage.name().toLowerCase(java.util.Locale.ROOT));
        if (target != null) text.append(' ').append(target.toShortString());
        if (!reason.isEmpty()) text.append(" (").append(reason).append(')');
        return text.toString();
    }
}

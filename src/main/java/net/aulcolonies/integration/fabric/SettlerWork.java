package net.aulcolonies.integration.fabric;

import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.economy.NeedPolicy;
import net.aulcolonies.economy.ReservationLedger;
import net.aulcolonies.economy.TaskReservations;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageNames;
import net.aulcolonies.village.VillageState;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.WalkTarget;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Переселенец (P11): основатель дочерней деревни. Берёт сундук со склада родной деревни под резервом
 * {@code task:settle:<UUID жителя>}, идёт к центру нового поселения отрезками по {@link #LEG} блоков по загруженной
 * местности, ставит сундук рядом с центром, расходуя предмет из инвентаря, и регистрирует его складом нового поселения.
 * После этого роль снимается, а домашней деревней жителя становится новая.
 *
 * <p>Цель хранится тегом сущности {@link #TAG}{@code <UUID нового поселения>}: после рестарта работа начинается заново
 * с тем же поселением. Если за {@link #GIVE_UP_TICKS} тиков от регистрации поселения сундук не поставлен (или цель
 * исчезла), поселение помечается заброшенным, переселенец возвращается домой, и общий шаг смены роли
 * ({@link RoleHandover}) сдаёт сундук обратно на склад.
 */
final class SettlerWork implements CitizenJob {
    static final String OWNER_PREFIX = "task:settle:";
    /** Цель переселенца: {@code aul_colonies.settle.<UUID нового поселения>}. */
    static final String TAG = "aul_colonies.settle.";
    static final String CHEST = "minecraft:chest";
    /** Два игровых дня на основание. */
    static final long GIVE_UP_TICKS = 48000;
    private static final int LEG = 24;
    private static final int RETRY_TICKS = 200;
    private static final int UNREACHABLE_RETRY = 1200;
    /** Сундук ставится не дальше этого расстояния от центра. */
    private static final int PLACE_REACH = 4;

    private enum Stage { IDLE, FETCH, TRAVEL, PLACE, RETURN, WAIT }

    private record SettleTask(ReservationLedger ledger, String owner) implements WarehouseWithdrawal.Task {
        @Override public String placeholder(String itemId) { return ""; }
    }

    private final ConstructionSites sites;
    private Stage stage = Stage.IDLE;
    private String reason = "";
    private long retryAt;
    private VillageId target;
    private SettleTask task;
    private TreeMap<String, Long> wants = new TreeMap<>();
    private final Map<BlockPos, Long> blacklist = new HashMap<>();
    private final WarehouseWithdrawal withdrawal = new WarehouseWithdrawal();

    SettlerWork(ConstructionSites sites) {
        this.sites = sites;
    }

    /** Новое поселение, которое основывает житель; пусто, если тега нет или он повреждён. */
    static Optional<VillageId> target(Villager villager) {
        for (var tag : villager.getTags()) {
            if (!tag.startsWith(TAG)) continue;
            try {
                return Optional.of(new VillageId(UUID.fromString(tag.substring(TAG.length()))));
            } catch (IllegalArgumentException e) {
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    static boolean settling(Villager villager) {
        for (var tag : villager.getTags()) if (tag.startsWith(TAG)) return true;
        return false;
    }

    @Override
    public void tick(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses) {
        var economy = sites.economy();
        // Реестр своей сессии, а не глобального мода: в изолированной сессии (Game Tests) нового поселения в реестре мода нет.
        var villages = sites.villages();
        if (economy == null || villages == null) { reason = "экономика сессии не подключена"; return; }
        long now = level.getGameTime();
        if (stage != Stage.RETURN) {
            var found = target(villager).flatMap(villages::find).orElse(null);
            if (found == null || found.state() == VillageState.ABANDONED || now - found.createdAtGameTick() > GIVE_UP_TICKS) {
                abandon(level, villager, found, villages);
                return;
            }
            target = found.id();
        }
        if (CitizenJob.offDuty(level, villager)) return;
        blacklist.values().removeIf(until -> until < now);
        var destination = target == null ? null : villages.find(target).orElse(null);
        switch (stage) {
            case WAIT -> { if (now >= retryAt) stage = Stage.IDLE; }
            case IDLE -> idle(level, villager, village, warehouses, economy, now);
            case FETCH -> fetch(level, villager, village, warehouses, now);
            case TRAVEL -> {
                var center = destination.center();
                if (travel(level, villager, center.x(), center.z(), PLACE_REACH)) stage = Stage.PLACE;
            }
            case PLACE -> place(level, villager, destination, warehouses, now);
            case RETURN -> {
                if (CitizenController.inside(village, villager.getBlockX(), villager.getBlockZ())) finish(villager);
                else travel(level, villager, village.center().x(), village.center().z(), 0);
            }
        }
    }

    private void idle(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, VillageEconomy economy, long now) {
        if (carried(villager) > 0) { stage = Stage.TRAVEL; return; }
        if (!warehouses.writable()) { waitFor(now, "журнал складов недоступен"); return; }
        task = new SettleTask(economy.ledger(village.id()), OWNER_PREFIX + villager.getUUID());
        wants = new TreeMap<>(Map.of(CHEST, 1L));
        var stock = VillageEconomy.stockById(WarehouseStock.read(level, village, warehouses));
        var missing = TaskReservations.sync(task.ledger(), task.owner(), NeedPolicy.CONSTRUCTION_PRIORITY, wants, stock, item -> "");
        if (!missing.isEmpty()) {
            task.ledger().releaseOwner(task.owner());
            waitFor(now, "на складе нет свободного сундука");
            return;
        }
        if (!withdrawal.start(level, villager, village, warehouses, task, wants, blacklist.keySet())) {
            task.ledger().releaseOwner(task.owner());
            waitFor(now, "склад не отдаёт сундук");
            return;
        }
        reason = "";
        stage = Stage.FETCH;
    }

    private void fetch(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        var chest = withdrawal.target();
        switch (withdrawal.tick(level, villager, village, warehouses, task, wants)) {
            case WALKING -> {}
            case TOOK, NOTHING -> {
                task.ledger().releaseOwner(task.owner());
                withdrawal.clear();
                if (carried(villager) == 0) { waitFor(now, "сундук забрали раньше"); return; }
                reason = "";
                stage = Stage.TRAVEL;
            }
            case FAILED -> {
                if (chest != null) blacklist.put(chest, now + UNREACHABLE_RETRY);
                task.ledger().releaseOwner(task.owner());
                withdrawal.clear();
                waitFor(now, "склад с сундуком недоступен");
            }
        }
    }

    /** Шаг пути к точке отрезками по {@link #LEG} блоков; {@code true} — житель не дальше {@code arrive} блоков от неё. */
    private boolean travel(ServerLevel level, Villager villager, int x0, int z0, double arrive) {
        double dx = x0 + 0.5 - villager.getX(), dz = z0 + 0.5 - villager.getZ();
        double length = Math.sqrt(dx * dx + dz * dz);
        if (length <= arrive) return true;
        var brain = villager.getBrain();
        if (brain.hasMemoryValue(MemoryModuleType.WALK_TARGET) && level.getGameTime() % 40 != 0) return false;
        double step = Math.min(LEG, length);
        int x = (int) Math.floor(villager.getX() + dx / Math.max(1, length) * step);
        int z = (int) Math.floor(villager.getZ() + dz / Math.max(1, length) * step);
        var chunk = level.getChunkSource().getChunkNow(x >> 4, z >> 4);
        if (chunk == null) { reason = "путь через незагруженную местность"; return false; }
        reason = "";
        brain.setMemory(MemoryModuleType.WALK_TARGET, new WalkTarget(new BlockPos(x, chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x & 15, z & 15) + 1, z), SPEED, 1));
        return false;
    }

    /** Ставит сундук рядом с центром и регистрирует его складом нового поселения. */
    private void place(ServerLevel level, Villager villager, Village destination, WarehouseJournal warehouses, long now) {
        if (carried(villager) == 0) { stage = Stage.IDLE; return; }
        var pos = spot(level, destination);
        if (pos == null) { waitFor(now, "у центра нет места для сундука"); return; }
        CitizenJob.look(villager, pos);
        if (!take(villager)) { stage = Stage.IDLE; return; }
        level.setBlockAndUpdate(pos, Blocks.CHEST.defaultBlockState());
        var registration = SettlementContainers.register(level, destination, warehouses, pos);
        if (!registration.outcome().success()) {
            // Сундук не стал складом: блок снимается, предмет возвращается в инвентарь.
            level.removeBlock(pos, false);
            var rest = villager.getInventory().addItem(new ItemStack(Items.CHEST));
            if (!rest.isEmpty()) villager.spawnAtLocation(level, rest);
            waitFor(now, "склад не зарегистрирован: " + registration.outcome());
            return;
        }
        level.playSound(null, pos, SoundEvents.WOOD_PLACE, SoundSource.BLOCKS, 1.0f, 1.0f);
        villager.swing(InteractionHand.MAIN_HAND);
        villager.removeTag(TAG + destination.id().value());
        CitizenRoles.setHome(villager, destination.id());
        CitizenRoles.setPinned(villager, false);
        CitizenRoles.set(villager, Profession.UNASSIGNED);
        stage = Stage.IDLE;
        ModConstants.LOGGER.info("[AUL Colonies] Settler {} founded village {} with storage at {}", villager.getUUID(), destination.id().value(), pos);
        VillageFounding.announce(level, destination.center(), player -> PlayerText.t(player,
                "Основано поселение " + PlayerText.village(player, destination.id()) + ": переселенец поставил сундук склада. Принесите колокол: положите его на склад поселения или продайте у прилавка.",
                "Settlement " + PlayerText.village(player, destination.id()) + " founded: the settler placed its storage chest. Bring a bell: put it in the settlement storage or sell it at the counter."));
    }

    /** Место для сундука у центра: заменяемый блок на прочной опоре, над ним воздух (крышка должна открываться). */
    private static BlockPos spot(ServerLevel level, Village village) {
        return spot(level, village, pos -> true);
    }

    /** То же место с дополнительным условием на клетку (колокол требует, чтобы блок мог стоять на этой опоре). */
    static BlockPos spot(ServerLevel level, Village village, java.util.function.Predicate<BlockPos> fits) {
        var center = village.center();
        for (int reach = 1; reach <= PLACE_REACH; reach++) {
            for (int dz = -reach; dz <= reach; dz++) for (int dx = -reach; dx <= reach; dx++) {
                if (Math.max(Math.abs(dx), Math.abs(dz)) != reach) continue;
                int x = center.x() + dx, z = center.z() + dz;
                var chunk = level.getChunkSource().getChunkNow(x >> 4, z >> 4);
                if (chunk == null) continue;
                var pos = new BlockPos(x, chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x & 15, z & 15) + 1, z);
                var state = chunk.getBlockState(pos);
                if (!state.canBeReplaced() || !state.getFluidState().isEmpty() || !chunk.getBlockState(pos.above()).isAir()) continue;
                if (!chunk.getBlockState(pos.below()).isFaceSturdy(level, pos.below(), Direction.UP)) continue;
                if (!fits.test(pos)) continue;
                return pos;
            }
        }
        return null;
    }

    /**
     * Основание не состоялось: поселение помечается заброшенным (идущие туда переселенцы поворачивают), цель снимается.
     * С сундуком житель сначала возвращается домой, иначе сразу освобождается.
     */
    private void abandon(ServerLevel level, Villager villager, Village found, net.aulcolonies.village.VillageManager villages) {
        release(villager);
        if (found != null && found.state() != VillageState.ABANDONED && villages.writable()) {
            villages.changeState(found.id(), VillageState.ABANDONED);
            ModConstants.LOGGER.info("[AUL Colonies] Founding of village {} abandoned", found.id().value());
            VillageFounding.announce(level, found.center(), player -> PlayerText.t(player,
                    "Основание поселения " + PlayerText.village(player, found.id()) + " не удалось: переселенцы возвращаются домой.",
                    "Founding of settlement " + PlayerText.village(player, found.id()) + " failed: the settlers return home."));
        }
        for (var tag : java.util.List.copyOf(villager.getTags())) if (tag.startsWith(TAG)) villager.removeTag(tag);
        target = null;
        if (carried(villager) > 0) {
            reason = "основание не удалось, сундук возвращается домой";
            stage = Stage.RETURN;
        } else {
            finish(villager);
        }
    }

    /** Роль снимается; груз (сундук) сдаёт общий шаг смены роли на склад домашней деревни. */
    private void finish(Villager villager) {
        for (var tag : java.util.List.copyOf(villager.getTags())) if (tag.startsWith(TAG)) villager.removeTag(tag);
        CitizenRoles.setPinned(villager, false);
        CitizenRoles.set(villager, Profession.UNASSIGNED);
        stage = Stage.IDLE;
    }

    private void waitFor(long now, String why) {
        reason = why;
        retryAt = now + RETRY_TICKS;
        stage = Stage.WAIT;
    }

    private static int carried(Villager villager) {
        var inventory = villager.getInventory();
        int count = 0;
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            var stack = inventory.getItem(slot);
            if (stack.is(Items.CHEST)) count += stack.getCount();
        }
        return count;
    }

    /** Расходует один настоящий сундук из инвентаря. */
    private static boolean take(Villager villager) {
        var inventory = villager.getInventory();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            ItemStack stack = inventory.getItem(slot);
            if (stack.is(Items.CHEST)) {
                stack.shrink(1);
                inventory.setChanged();
                return true;
            }
        }
        return false;
    }

    @Override
    public void release(Villager villager) {
        CitizenJob.super.release(villager);
        withdrawal.clear();
        if (task != null) task.ledger().releaseOwner(task.owner());
    }

    /** B5: шаг, который сход не прерывает (груз, захват, путь к чужой деревне). */
    @Override
    public boolean urgent() { return stage != Stage.IDLE && stage != Stage.WAIT; }

    @Override
    public String stage() {
        var text = new StringBuilder(stage.name().toLowerCase(java.util.Locale.ROOT));
        if (target != null) text.append(" → ").append(VillageNames.village(target));
        if (!reason.isEmpty()) text.append(" (").append(reason).append(')');
        return text.toString();
    }
}

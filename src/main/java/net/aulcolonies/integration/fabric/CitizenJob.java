package net.aulcolonies.integration.fabric;

import net.aulcolonies.citizen.Profession;
import net.aulcolonies.economy.WorkOrderSource;
import net.aulcolonies.village.Village;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.behavior.BlockPosTracker;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.WalkTarget;
import net.minecraft.world.entity.npc.villager.Villager;

import java.util.Optional;

/** Рабочий цикл одной профессии. Экземпляр принадлежит одному жителю и живёт только в памяти. */
interface CitizenJob {
    float SPEED = 0.6f;
    /** Работа заканчивается к вечеру, чтобы ванильный распорядок отправил жителя спать. */
    long WORK_DAY_END = 11500;

    void tick(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses);

    String stage();

    /**
     * Срочный шаг работы (B5): житель несёт груз на склад или к стройке, держит захват заказа или печи, идёт к чужой
     * деревне. Такого жителя сход не зовёт — он придёт, когда шаг закончится.
     */
    default boolean urgent() { return false; }

    /**
     * Вызывается каждый тик бюджета вместо {@link #tick}, пока житель на сходе (B5): работа стоит с тем же шагом. Работа
     * с захватом, который истекает без подтверждения, продлевает его здесь.
     */
    default void hold(ServerLevel level, Villager villager) {}

    /** Снимает цель ходьбы и взгляда: иначе ванильный SetWalkTargetFromLookTarget снова поведёт к брошенной цели. */
    default void release(Villager villager) {
        villager.getBrain().eraseMemory(MemoryModuleType.WALK_TARGET);
        villager.getBrain().eraseMemory(MemoryModuleType.LOOK_TARGET);
    }

    /** {@code orders} — заказы работ поселений (доска сессии); курьер берёт экономику сессии из {@code sites}. */
    static Optional<CitizenJob> create(Profession profession, ConstructionSites sites, WorkOrderSource orders) {
        return switch (profession) {
            case BUILDER -> Optional.of(new BuilderWork(sites));
            case LUMBERJACK -> Optional.of(new LumberjackWork(sites, orders));
            case FARMER -> Optional.of(new FarmerWork(sites, orders));
            case CRAFTER -> Optional.of(new CraftingWork(sites, orders));
            case COURIER -> Optional.of(new CourierWork(sites));
            case SMELTER -> Optional.of(new SmelterWork(sites, orders));
            case QUARRYMAN -> Optional.of(new QuarryWork(sites, orders));
            case SHEPHERD -> Optional.of(new ShepherdWork(sites, orders));
            case HEALER -> Optional.of(new HealerWork(sites));
            case HERDER -> Optional.of(new HerderWork(sites));
            case KEEPER -> Optional.of(new KeeperWork());
            case MINER -> Optional.of(new MinerWork(sites, orders));
            case GUARD -> Optional.of(new GuardWork(sites));
            case MERCHANT -> Optional.of(new MerchantWork(sites));
            case ALCHEMIST -> Optional.of(new AlchemistWork(sites));
            case SETTLER -> Optional.of(new SettlerWork(sites));
            case SCOUT -> Optional.of(new ScoutWork(sites));
            case WARRIOR -> CitizenCombat.style(profession).map(style -> new CombatWork(sites, style));
            case ARCHER -> CitizenCombat.style(profession).map(style -> new CombatWork(sites, style));
            default -> Optional.empty();
        };
    }

    static boolean offDuty(ServerLevel level, Villager villager) {
        return villager.isSleeping() || villager.isTrading() || level.getDayTime() % 24000 > WORK_DAY_END;
    }

    static void walk(Villager villager, BlockPos pos, int closeEnough) {
        villager.getBrain().setMemory(MemoryModuleType.WALK_TARGET, new WalkTarget(pos, SPEED, closeEnough));
        look(villager, pos);
    }

    static void look(Villager villager, BlockPos pos) {
        villager.getBrain().setMemory(MemoryModuleType.LOOK_TARGET, new BlockPosTracker(pos));
    }

    static boolean close(Villager villager, BlockPos pos, double distance) {
        return villager.distanceToSqr(pos.getX() + 0.5, villager.getY(), pos.getZ() + 0.5) <= distance * distance
                && Math.abs(villager.getY() - pos.getY()) <= 3;
    }
}

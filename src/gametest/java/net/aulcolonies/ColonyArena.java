package net.aulcolonies;

import net.aulcolonies.config.AulConfig;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageState;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.Container;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.properties.BedPart;

import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Приподнятая арена сценариев нескольких деревень ({@code colony_arena}, {@code founding_arena}). Пол — на высоте
 * {@link #FLOOR} внутри структуры: обходы жителей мода смотрят на ±24 блока по высоте от центра поселения, поэтому
 * жители соседних арен (на их полу у нижнего края структуры) не попадают ни в бездомные R9, ни в жители этих поселений,
 * а жители этих арен — в поселения соседних тестов. По краю пола — стена в два блока: жители не уходят с арены, а для
 * поиска дороги это перепад больше одного блока.
 */
final class ColonyArena {
    static final String COLONY = "aul_colonies_test:colony_arena";
    static final String FOUNDING = "aul_colonies_test:founding_arena";
    /** Верхний блок пола (относительный Y). */
    static final int FLOOR = 30;
    /** Высота, на которой стоят жители и блоки на полу. */
    static final int GROUND = FLOOR + 1;

    private ColonyArena() {}

    /** Пол {@code sizeX × sizeZ}: камень под верхним слоем {@code top}; стена из камня высотой 2 по периметру. */
    static void floor(GameTestHelper helper, int sizeX, int sizeZ, Block top) {
        for (int x = 0; x < sizeX; x++) for (int z = 0; z < sizeZ; z++) {
            helper.setBlock(new BlockPos(x, FLOOR - 1, z), Blocks.STONE);
            boolean edge = x == 0 || z == 0 || x == sizeX - 1 || z == sizeZ - 1;
            helper.setBlock(new BlockPos(x, FLOOR, z), edge ? Blocks.STONE : top);
            if (edge) {
                helper.setBlock(new BlockPos(x, GROUND, z), Blocks.STONE);
                helper.setBlock(new BlockPos(x, GROUND + 1, z), Blocks.STONE);
            }
        }
    }

    /** Поселение тестовой сессии с центром в относительной точке {@code (x, GROUND, z)}. */
    static Village village(GameTestHelper helper, int x, int z, int radius) {
        var center = helper.absolutePos(new BlockPos(x, GROUND, z));
        return new Village(VillageId.create(), new VillageLocation(helper.getLevel().dimension().identifier().toString(),
                center.getX(), center.getY(), center.getZ()), radius, Set.of(), VillageState.ACTIVE, helper.getLevel().getGameTime());
    }

    /** Взрослый житель без профессии; без ИИ он стоит на месте и не занимает кровать сам. */
    static Villager villager(GameTestHelper helper, int x, int z, boolean ai) {
        var villager = helper.spawn(EntityType.VILLAGER, new BlockPos(x, GROUND, z));
        villager.setNoAi(!ai);
        villager.setPersistenceRequired();
        return villager;
    }

    /** Ванильная кровать: изножье в {@code (x, z)}, изголовье южнее; возвращает абсолютную точку изголовья (POI HOME). */
    static BlockPos bed(GameTestHelper helper, int x, int z) {
        var level = helper.getLevel();
        var foot = helper.absolutePos(new BlockPos(x, GROUND, z));
        var state = Blocks.RED_BED.defaultBlockState().setValue(BedBlock.FACING, Direction.SOUTH);
        level.setBlockAndUpdate(foot, state.setValue(BedBlock.PART, BedPart.FOOT));
        level.setBlockAndUpdate(foot.south(), state.setValue(BedBlock.PART, BedPart.HEAD));
        return foot.south();
    }

    /** Конфиг по умолчанию без квот ролей: планировщик рабочей силы никому не даёт роль сам. */
    static AulConfig noQuotas() {
        var defaults = AulConfig.defaults();
        return new AulConfig(AulConfig.SCHEMA_VERSION, defaults.general(), defaults.villages(),
                new AulConfig.Citizens(true, 20, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0), defaults.economy(), defaults.construction(),
                defaults.worldGeneration(), defaults.simulation());
    }

    /**
     * Работники мода и ванильный распорядок ходят только днём: если сценарий длиной {@code ticks} упрётся в вечер общего
     * мира, время переводится на утро (только назад, как в {@code HousingCycleGameTest}).
     */
    static void daylight(GameTestHelper helper, int ticks) {
        var level = helper.getLevel();
        if (level.getDayTime() % 24000 > 11500 - ticks - 300) level.setDayTime(1000);
    }

    static Map<String, Long> contents(Container container) {
        var result = new TreeMap<String, Long>();
        for (int slot = 0; slot < container.getContainerSize(); slot++) {
            var stack = container.getItem(slot);
            if (!stack.isEmpty()) result.merge(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(), (long) stack.getCount(), Long::sum);
        }
        return result;
    }

    /** Предметы на земле арены. */
    static Map<String, Long> dropped(GameTestHelper helper) {
        var result = new TreeMap<String, Long>();
        for (var drop : helper.getLevel().getEntitiesOfClass(ItemEntity.class, helper.getBounds().inflate(2))) {
            var stack = drop.getItem();
            result.merge(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(), (long) stack.getCount(), Long::sum);
        }
        return result;
    }

    /**
     * Убирает жителей арены вместе с их тегами-пассажирами в конце сценария. Тестовые пакеты идут по очереди в одном мире:
     * житель прошлого сценария на той же высоте стал бы «бездомным» для переселения R9 следующего.
     */
    static void release(GameTestHelper helper) {
        for (var villager : helper.getLevel().getEntitiesOfClass(Villager.class, helper.getBounds().inflate(1))) {
            villager.getPassengers().forEach(net.minecraft.world.entity.Entity::discard);
            villager.discard();
        }
    }

    /** Для succeedWhen: любое исключение, кроме проверок Game Test, становится проверкой, а не падением тика сервера. */
    static void checked(GameTestHelper helper, Runnable body) {
        try {
            body.run();
        } catch (net.minecraft.gametest.framework.GameTestException e) {
            throw e;
        } catch (Throwable e) {
            helper.fail("Unexpected " + e);
        }
    }

    /** Исключения проверок и обычные исключения валят тест сразу; ошибки JVM превращаются в провал теста, а не сервера. */
    static void guard(GameTestHelper helper, Runnable body) {
        try {
            body.run();
        } catch (RuntimeException e) {
            throw e;
        } catch (Throwable e) {
            helper.fail("Unexpected " + e);
        }
    }
}

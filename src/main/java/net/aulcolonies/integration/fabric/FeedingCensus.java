package net.aulcolonies.integration.fabric;

import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.FeedingRule;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.mixin.VillagerAccessor;
import net.aulcolonies.village.Village;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Перепись поселения для правила кормления ({@link FeedingRule}): кто из жителей может получить еду и сколько свободных
 * кроватей у поселения. Читает только загруженные чанки и сущности; пока территория загружена не полностью, переписи нет
 * (кровати посчитать нельзя, и курьер не кормит).
 *
 * <ul>
 *   <li>Жители для кормления — все жители территории, кроме курьеров (их инвентарь занят грузом для других) и жителей без
 *       ИИ (ванильное размножение идёт в их мозге). Дети и ждущие после рождения тоже попадают в перепись: правило само
 *       не даёт им еду ({@link FeedingRule.Resident#eligible()}).</li>
 *   <li>Сытость — {@code Villager.foodLevel} через {@link VillagerAccessor} (только чтение), еда размножения — предметы
 *       {@link FeedingRule#FOOD_POINTS} в инвентаре, свободные клетки — пустые клетки инвентаря из 8.</li>
 *   <li>Свободные кровати — меньшее из двух чисел: ванильные кровати территории (POI {@code HOME} на блоке кровати)
 *       минус все жители территории вместе с детьми и курьерами, и кровати, которые ещё никто не занял (у POI есть
 *       свободный билет). Первое учитывает жителей, которые займут кровать позже, второе — кровати, занятые жителями
 *       со стороны. Ребёнку при рождении нужна именно незанятая кровать ({@code VillagerMakeLove.takeVacantBed}).</li>
 * </ul>
 */
final class FeedingCensus {
    /** Предел жителей в одной переписи, как у обхода жителей. */
    private static final int MAX_VILLAGERS = 512;

    /**
     * @param residents кого правило может кормить, по возрастанию UUID
     * @param beds ванильные кровати территории
     * @param vacant кровати территории, которые никто не занял
     * @param villagers все жители территории, включая детей и курьеров
     * @param courierBread хлеб в инвентарях курьеров территории: уже взят для кормления
     */
    record Census(List<FeedingRule.Resident> residents, int beds, int vacant, int villagers, long courierBread) {
        Census {
            residents = List.copyOf(residents);
        }

        /** Свободные кровати для правила: может быть отрицательным, когда жителей больше, чем кроватей. */
        int freeBeds() { return Math.min(beds - villagers, vacant); }

        Optional<FeedingRule.Resident> resident(UUID id) {
            var key = id.toString();
            return residents.stream().filter(resident -> resident.id().equals(key)).findFirst();
        }
    }

    private FeedingCensus() {}

    /** Перепись поселения; пусто, если центр или часть территории не загружены. */
    static Optional<Census> take(ServerLevel level, Village village) {
        if (!CitizenController.centerLoaded(level, village) || !VillageDevelopment.territoryLoaded(level, village)) return Optional.empty();
        var center = village.center();
        int radius = village.radius();
        var all = new ArrayList<Villager>();
        level.getEntities(EntityTypeTest.forClass(Villager.class),
                new AABB(center.x() - radius, center.y() - 24, center.z() - radius, center.x() + radius + 1, center.y() + 24, center.z() + radius + 1),
                villager -> villager.isAlive() && CitizenController.inside(village, villager.getBlockX(), villager.getBlockZ()),
                all, MAX_VILLAGERS);
        var residents = new TreeMap<String, FeedingRule.Resident>();
        long courierBread = 0;
        for (var villager : all) {
            if (CitizenRoles.get(villager).orElse(null) == Profession.COURIER) {
                courierBread += villager.getInventory().countItem(Items.BREAD);
                continue;
            }
            if (villager.isNoAi()) continue;
            var resident = resident(villager);
            residents.put(resident.id(), resident);
        }
        int beds = 0;
        int vacant = 0;
        for (int chunkZ = (center.z() - radius) >> 4; chunkZ <= (center.z() + radius) >> 4; chunkZ++) {
            for (int chunkX = (center.x() - radius) >> 4; chunkX <= (center.x() + radius) >> 4; chunkX++) {
                var chunk = level.getChunkSource().getChunkNow(chunkX, chunkZ);
                var records = level.getPoiManager().getInChunk(type -> type.is(PoiTypes.HOME), new ChunkPos(chunkX, chunkZ),
                                PoiManager.Occupancy.ANY)
                        .filter(record -> CitizenController.inside(village, record.getPos().getX(), record.getPos().getZ())
                                && chunk.getBlockState(record.getPos()).is(BlockTags.BEDS))
                        .toList();
                beds += records.size();
                vacant += (int) records.stream().filter(record -> record.hasSpace()).count();
            }
        }
        return Optional.of(new Census(List.copyOf(residents.values()), beds, vacant, all.size(), courierBread));
    }

    /** Житель для правила кормления по его текущему состоянию. */
    static FeedingRule.Resident resident(Villager villager) {
        var inventory = villager.getInventory();
        return new FeedingRule.Resident(villager.getUUID().toString(), !villager.isBaby(), villager.getAge() > 0,
                ((VillagerAccessor) villager).aulColonies$foodLevel(), food(inventory), freeSlots(inventory));
    }

    /** Еда размножения в контейнере: ID предмета → число. */
    static TreeMap<String, Integer> food(SimpleContainer inventory) {
        var result = new TreeMap<String, Integer>();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            var stack = inventory.getItem(slot);
            if (stack.isEmpty()) continue;
            var id = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
            if (FeedingRule.FOOD_POINTS.containsKey(id)) result.merge(id, stack.getCount(), Integer::sum);
        }
        return result;
    }

    static int freeSlots(SimpleContainer inventory) {
        int free = 0;
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) if (inventory.getItem(slot).isEmpty()) free++;
        return free;
    }
}

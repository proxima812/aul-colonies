package net.aulcolonies.integration.fabric;

import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.construction.BlueprintLibrary;
import net.aulcolonies.construction.HousingRule;
import net.aulcolonies.construction.PlotPlanner;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageState;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.level.ChunkPos;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * План развития поселения в мире: раз в {@link #INTERVAL_TICKS} тиков применяет {@link HousingRule} к каждому активному
 * поселению и при решении {@code BUILD} выбирает участок ({@link VillagePlots}) и начинает стройку {@link #BLUEPRINT}.
 * Нужду в доме передаёт {@link CitizenController#housingNeeded} как спрос на строителя: строителя назначает планировщик
 * рабочей силы, стройка начинается на следующей проверке.
 * Читает только загруженные чанки и сущности; принудительной загрузки нет. Последнее решение хранится в памяти для
 * {@code /aul village plan}; сами решения не сохраняются — после рестарта они вычисляются заново.
 */
public final class VillageDevelopment {
    public static final int INTERVAL_TICKS = 1200;
    public static final String BLUEPRINT = "aul_colonies:small_cottage";

    /** Последнее решение: игровой тик, вход правила, решение и пояснение (результат выбора участка или старта). */
    public record Plan(long gameTick, HousingRule.Input input, HousingRule.Decision decision, String detail) {}

    private final Map<VillageId, Plan> plans = new LinkedHashMap<>();
    private long ticks;
    private int intervalTicks = INTERVAL_TICKS;

    public Optional<Plan> plan(VillageId village) { return Optional.ofNullable(plans.get(village)); }

    /**
     * Тестовый параметр: проверка раз в {@code ticks} тиков вместо {@link #INTERVAL_TICKS}, чтобы Game Test полного
     * цикла не ждал по минуте между решениями. Мод его не вызывает: в игре интервал всегда {@link #INTERVAL_TICKS}.
     */
    public void intervalForTests(int ticks) {
        if (ticks < 1 || ticks > INTERVAL_TICKS) throw new IllegalArgumentException("Interval must be 1.." + INTERVAL_TICKS);
        intervalTicks = ticks;
    }

    public void tick(MinecraftServer server, ServerSession session, VillageEconomy economy) {
        if (++ticks % intervalTicks != 0) return;
        if (!session.citizens().enabled() || !session.villages().writable() || !session.warehouses().writable()) return;
        for (var village : session.villages().villages()) {
            if (village.state() == VillageState.ACTIVE) evaluate(server, session, economy, village);
            else session.citizens().housingNeeded(village.id(), false);
        }
    }

    /** Одно применение правила к поселению; при {@code BUILD} пытается начать стройку. */
    public Plan evaluate(MinecraftServer server, ServerSession session, VillageEconomy economy, Village village) {
        var level = server.getLevel(ResourceKey.create(Registries.DIMENSION, Identifier.parse(village.center().dimension())));
        var constructions = session.citizens().constructions();
        boolean siteOpen = constructions.status(level, village.id()).filter(status ->
                status.state() == ConstructionSites.State.ACTIVE || status.state() == ConstructionSites.State.PAUSED).isPresent();
        boolean loaded = level != null && territoryLoaded(level, village);
        var residents = level == null ? java.util.List.<net.minecraft.world.entity.npc.villager.Villager>of() : CitizenController.residents(level, village);
        boolean builder = residents.stream().anyMatch(villager -> CitizenRoles.get(villager).orElse(null) == Profession.BUILDER);
        var input = new HousingRule.Input(siteOpen, builder, loaded, residents.size(), loaded ? beds(level, village) : 0);
        var decision = HousingRule.decide(input);
        // Спрос на строителя держится, пока не хватает кроватей: и до стройки, и пока она идёт.
        session.citizens().housingNeeded(village.id(), HousingRule.needsHousing(input));
        String detail = switch (decision) {
            case BUILD -> build(server, level, session, economy, village);
            case NO_BUILDER -> session.config().citizens().buildersPerVillage() == 0
                    ? "квота строителей citizens.buildersPerVillage = 0: дом не будет начат"
                    : "строителя назначит планировщик рабочей силы; стройка начнётся на следующей проверке";
            default -> "";
        };
        var plan = new Plan(level == null ? 0 : level.getGameTime(), input, decision, detail);
        plans.put(village.id(), plan);
        return plan;
    }

    private static String build(MinecraftServer server, ServerLevel level, ServerSession session, VillageEconomy economy, Village village) {
        var library = BlueprintLibrary.load(server.getResourceManager());
        var blueprint = library.blueprints().get(BLUEPRINT);
        if (blueprint == null) return "чертёж " + BLUEPRINT + " недоступен";
        var center = village.center();
        var survey = VillagePlots.survey(level, center.x(), center.z(), village.radius(), session.warehouses())
                .with(session.citizens().constructions().openAreas(center.dimension()));
        var result = VillagePlots.select(level, blueprint, center.x(), center.z(), village.radius(), survey, PlotPlanner.Settings.DEFAULT).result();
        if (result.plot().isEmpty()) {
            return "участок не найден" + (result.exhausted() ? " (бюджет исчерпан)" : "") + ", отказы " + new TreeMap<>(result.rejections());
        }
        var plot = result.plot().orElseThrow();
        var started = session.citizens().constructions().start(level, village, blueprint, new BlockPos(plot.x(), plot.y(), plot.z()),
                plot.transform(), economy, session.warehouses());
        String where = "участок " + plot.x() + " " + plot.y() + " " + plot.z() + ", поворот " + plot.transform().turns() * 90
                + (plot.transform().mirror() ? " с отражением" : "");
        if (started.started()) {
            ModConstants.LOGGER.info("[AUL Colonies] Village {} started housing: {}; {}", village.id().value(), where, started.message());
        }
        return where + ": " + started.message();
    }

    /** Все чанки квадрата территории загружены — иначе кровати посчитать нельзя. */
    private static boolean territoryLoaded(ServerLevel level, Village village) {
        var center = village.center();
        int radius = village.radius();
        for (int chunkZ = (center.z() - radius) >> 4; chunkZ <= (center.z() + radius) >> 4; chunkZ++) {
            for (int chunkX = (center.x() - radius) >> 4; chunkX <= (center.x() + radius) >> 4; chunkX++) {
                if (level.getChunkSource().getChunkNow(chunkX, chunkZ) == null) return false;
            }
        }
        return true;
    }

    /** Ванильные кровати (POI HOME на блоке кровати) внутри круга территории; вызывается только для загруженной территории. */
    private static int beds(ServerLevel level, Village village) {
        var center = village.center();
        int radius = village.radius();
        int count = 0;
        for (int chunkZ = (center.z() - radius) >> 4; chunkZ <= (center.z() + radius) >> 4; chunkZ++) {
            for (int chunkX = (center.x() - radius) >> 4; chunkX <= (center.x() + radius) >> 4; chunkX++) {
                var chunk = level.getChunkSource().getChunkNow(chunkX, chunkZ);
                count += (int) level.getPoiManager().getInChunk(type -> type.is(PoiTypes.HOME), new ChunkPos(chunkX, chunkZ), PoiManager.Occupancy.ANY)
                        .map(record -> record.getPos())
                        .filter(pos -> CitizenController.inside(village, pos.getX(), pos.getZ()) && chunk.getBlockState(pos).is(BlockTags.BEDS))
                        .count();
            }
        }
        return count;
    }
}

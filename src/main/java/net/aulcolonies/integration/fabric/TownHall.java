package net.aulcolonies.integration.fabric;

import net.aulcolonies.construction.BlueprintLibrary;
import net.aulcolonies.construction.BlueprintPlacer;
import net.aulcolonies.construction.BlueprintTransform;
import net.aulcolonies.construction.Cell;
import net.aulcolonies.village.Village;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;

import java.util.Optional;

/**
 * Ратуша поселения (B3): постройка чертежа {@link #BLUEPRINT} (или его варианта с подстановкой породы) с меткой здания
 * {@link BuildingMarkers}. Отдельного сохранения нет: после рестарта ратуша находится по метке, как MineColonies находит
 * свою по зарегистрированной постройке. Колокола в чертеже нет (в выживании он не крафтится), поэтому новая точка сбора
 * {@code meeting} ратушей не создаётся; колокол, повешенный в ней игроком, лежит на территории и при обнаружении
 * относится к этому поселению ({@code VillageManager.findContaining}).
 * <p>
 * Для книги планов (B4) и схода (B5): {@link Site#lectern()} — клетка кафедры, {@link Site#gathering()} — место сбора в зале
 * перед кафедрой, {@link #residence} — резиденция мэра (ратуша, без неё — колокол у центра).
 * Читает только загруженные чанки; серверный поток.
 */
public final class TownHall {
    public static final String BLUEPRINT = "aul_colonies:town_hall";
    /** Взрослых жителей (не nitwit, не переселенцы), с которых деревне нужна ратуша. */
    public static final int MIN_ADULTS = 10;
    /** Кафедру жители не делают (нужны книги, а для них кожа и бумага): она нужна на складе до заказа ратуши. */
    public static final String LECTERN_ITEM = net.aulcolonies.economy.NeedPolicy.LECTERN_ITEM;
    private static final String LECTERN_BLOCK = "minecraft:lectern";
    /** Место сбора — на столько клеток перед кафедрой со стороны читающего. */
    private static final int GATHERING_DISTANCE = 2;

    /** Найденная ратуша: точка установки, преобразование, клетки кафедры и места сбора в мире, ID чертежа метки. */
    public record Site(BlockPos origin, BlueprintTransform transform, BlockPos lectern, BlockPos gathering, String blueprint) {}

    private TownHall() {}

    /** ID чертежа ратуши: сам {@link #BLUEPRINT} или его вариант {@code …town_hall.wood.<из>.<в>}. */
    public static boolean is(String blueprint) {
        return blueprint.equals(BLUEPRINT) || blueprint.startsWith(BLUEPRINT + ".wood.");
    }

    /**
     * У поселения есть метка ратуши (одна ратуша на деревню). Проверяется по метке, а не по {@link #find}: метка с чертежом,
     * которого больше нет в библиотеке, тоже не даёт заказать вторую ратушу.
     */
    public static boolean built(ServerLevel level, Village village) {
        return BuildingMarkers.of(level, village).stream().anyMatch(building -> is(building.blueprint()));
    }

    /**
     * Ратуша поселения по загруженной метке здания (первая по UUID метки). Пусто, если метки нет, её чанк не загружен или
     * чертёж метки недоступен (датапак без ратуши).
     */
    public static Optional<Site> find(ServerLevel level, Village village) {
        for (var building : BuildingMarkers.of(level, village)) {
            if (!is(building.blueprint())) continue;
            var resolved = BlueprintLibrary.load(level.getServer().getResourceManager()).find(building.blueprint());
            if (resolved == null) continue;
            var blueprint = resolved.blueprint();
            var lectern = lectern(blueprint);
            if (lectern == null) continue;
            var transform = building.transform();
            var origin = building.origin();
            var gathering = lectern.cell().offset(lectern.front().getStepX() * GATHERING_DISTANCE, 0,
                    lectern.front().getStepZ() * GATHERING_DISTANCE);
            return Optional.of(new Site(origin, transform, BlueprintPlacer.worldPos(origin, transform.apply(lectern.cell(), blueprint)),
                    BlueprintPlacer.worldPos(origin, transform.apply(gathering, blueprint)), building.blueprint()));
        }
        return Optional.empty();
    }

    /**
     * Резиденция мэра: место сбора в ратуше, а без ратуши — колокол у центра поселения ({@link BellPost#find}). Пусто, если
     * нет ни того ни другого или нужные чанки не загружены.
     */
    public static Optional<Residence> residence(MinecraftServer server, Village village) {
        var level = CitizenController.level(server, village);
        if (level == null) return Optional.empty();
        return find(level, village).map(site -> new Residence(site.gathering(), true))
                .or(() -> BellPost.find(level, village).map(pos -> new Residence(pos, false)));
    }

    /** Резиденция мэра: место в мире и признак ратуши ({@code false} — колокол у центра). */
    public record Residence(BlockPos pos, boolean hall) {}

    private record Lectern(Cell cell, Direction front) {}

    /** Первая кафедра чертежа и сторона читающего (свойство {@code facing}); {@code null} — кафедры нет. */
    private static Lectern lectern(net.aulcolonies.construction.Blueprint blueprint) {
        for (int y = 0; y < blueprint.sizeY(); y++) for (int z = 0; z < blueprint.sizeZ(); z++) for (int x = 0; x < blueprint.sizeX(); x++) {
            var spec = blueprint.blockAt(x, y, z);
            if (!spec.id().equals(LECTERN_BLOCK)) continue;
            var front = Direction.byName(spec.properties().getOrDefault("facing", "north"));
            if (front == null || front.getAxis() == Direction.Axis.Y) front = Direction.NORTH;
            return new Lectern(new Cell(x, y, z), front);
        }
        return null;
    }
}

package net.aulcolonies.integration.fabric;

import com.mojang.serialization.Codec;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.village.SurveyMap;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageState;
import net.aulcolonies.village.VillageTier;
import net.fabricmc.fabric.api.attachment.v1.AttachmentRegistry;
import net.fabricmc.fabric.api.attachment.v1.AttachmentType;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.IntStream;

/**
 * Карта разведчика поселения в мире (J4): осмотр загруженных чанков в {@link SurveyMap}, хранение карты и выбор мест для
 * нового поселения. Только чтение мира: чанки берутся через {@code getChunkNow}, ничего не загружается и не генерируется.
 *
 * <p><b>Хранение без новой схемы сохранений:</b> карта — вложение {@code aul_colonies:survey} на чанке центра поселения, рядом
 * с вложениями выборов и участков ({@link VillageElections}, {@link VillageDistricts}); сохраняется вместе с чанком. Клетка —
 * массив из {@link #CELL_INTS} целых; повреждённая клетка при чтении отбрасывается, остальные читаются. Серверный поток.
 *
 * <p><b>API для похода за новым местом (J5):</b> {@link #best} и {@link #sites} — места по карте в кольце от края своей
 * территории до {@link #RANGE}, без центров у чужих территорий; занятость проверяется по реестру в момент вызова. Место ещё
 * нужно проверить участком под дом ({@link VillagePlots#select}) — карта знает рельеф только по 16 колоннам на чанк.
 */
public final class VillageSurvey {
    /** Дальность разведки от центра поселения в блоках: дальше самого дальнего места основания P11 ({@link VillageFounding#DISTANCES}). */
    public static final int RANGE = 224;
    /** Шаг сетки колонн осмотра в чанке. */
    private static final int SAMPLE_STEP = 4;
    /** Глубже этого под деревьями и травой земля не ищется. */
    private static final int MAX_DESCENT = 48;
    private static final int CELL_INTS = 11;

    static final Codec<SurveyMap> CODEC = Codec.INT_STREAM.sizeLimitedListOf(SurveyMap.MAX_CELLS).xmap(
            arrays -> SurveyMap.of(arrays.stream().map(stream -> decode(stream.toArray())).flatMap(Optional::stream).toList()),
            map -> map.cells().stream().map(cell -> IntStream.of(encode(cell))).toList());

    public static final AttachmentType<SurveyMap> TYPE = AttachmentRegistry.create(
            Identifier.fromNamespaceAndPath(ModConstants.MOD_ID, "survey"), builder -> builder.persistent(CODEC));

    private VillageSurvey() {}

    /** Регистрирует тип вложения до загрузки миров. */
    public static void initialize() {}

    /** Карта поселения; пусто — чанк центра не загружен. Без вложения — пустая карта. */
    public static Optional<SurveyMap> read(ServerLevel level, Village village) {
        var chunk = centerChunk(level, village);
        return chunk == null ? Optional.empty() : Optional.of(chunk.getAttachedOrElse(TYPE, SurveyMap.empty()));
    }

    /** То же по серверу: для команд вне пакета. */
    public static Optional<SurveyMap> read(MinecraftServer server, Village village) {
        var level = CitizenController.level(server, village);
        return level == null ? Optional.empty() : read(level, village);
    }

    /** Записывает карту; {@code false} — чанк центра не загружен. */
    static boolean write(ServerLevel level, Village village, SurveyMap map) {
        var chunk = centerChunk(level, village);
        if (chunk == null) return false;
        if (!map.equals(chunk.getAttached(TYPE))) chunk.setAttached(TYPE, map.isEmpty() ? null : map);
        return true;
    }

    /**
     * Места для нового поселения по карте, лучшие первыми ({@link SurveyMap#sites}): кольцо от края территории с запасом
     * {@link VillageFounding#MARGIN} до {@link #RANGE}, центр не у территории другого поселения из {@code villages}.
     * Пусто — карты нет или чанк центра не загружен.
     */
    public static List<SurveyMap.Site> sites(ServerLevel level, Village village, List<Village> villages, int limit) {
        var map = read(level, village);
        if (map.isEmpty()) return List.of();
        var center = village.center();
        int min = Math.min(RANGE, village.radius() + VillageFounding.MARGIN);
        return map.get().sites(center.x(), center.z(), min, RANGE,
                (x, z) -> VillageFounding.claimed(villages, center.dimension(), x, z), limit);
    }

    /** То же по серверу: для команд вне пакета. */
    public static List<SurveyMap.Site> sites(MinecraftServer server, Village village, List<Village> villages, int limit) {
        var level = CitizenController.level(server, village);
        return level == null ? List.of() : sites(level, village, villages, limit);
    }

    /** Лучшее место для нового поселения (J5); пусто — подходящего места на карте нет. */
    public static Optional<SurveyMap.Site> best(ServerLevel level, Village village, List<Village> villages) {
        return sites(level, village, villages, 1).stream().findFirst();
    }

    /**
     * Нужен ли разведчик: в поселении не меньше жителей, чем у уровня «деревня», чанк центра загружен, и в зоне разведки есть
     * загруженный чанк, который ещё не осмотрен или осмотрен давно.
     */
    static boolean needed(ServerLevel level, Village village, int residents) {
        if (residents < VillageTier.VILLAGE.residents()) return false;
        var map = read(level, village);
        return map.isPresent() && next(level, village, map.get(), village.center().x(), village.center().z(), level.getGameTime(), Set.of()).isPresent();
    }

    /**
     * Следующий чанк для осмотра: загружен, центр в кольце от {@code радиус − 16} до {@link #RANGE} блоков от центра
     * поселения, не осмотрен недавно и не в {@code skip}; ближайший к точке {@code (fromX, fromZ)}, при равенстве — меньший
     * {@code x}, затем {@code z}. Перебор — около тысячи чанков без загрузки.
     */
    static Optional<ChunkPos> next(ServerLevel level, Village village, SurveyMap map, int fromX, int fromZ, long now, Set<Long> skip) {
        var center = village.center();
        int reach = (RANGE >> 4) + 1;
        int centerChunkX = center.x() >> 4, centerChunkZ = center.z() >> 4;
        ChunkPos best = null;
        long bestDistance = Long.MAX_VALUE;
        for (int chunkZ = centerChunkZ - reach; chunkZ <= centerChunkZ + reach; chunkZ++) {
            for (int chunkX = centerChunkX - reach; chunkX <= centerChunkX + reach; chunkX++) {
                if (!inRing(village, chunkX, chunkZ) || map.fresh(chunkX, chunkZ, now) || skip.contains(ChunkPos.asLong(chunkX, chunkZ))) continue;
                if (level.getChunkSource().getChunkNow(chunkX, chunkZ) == null) continue;
                long dx = chunkX * 16L + 8 - fromX, dz = chunkZ * 16L + 8 - fromZ;
                long distance = dx * dx + dz * dz;
                if (distance < bestDistance) {
                    bestDistance = distance;
                    best = new ChunkPos(chunkX, chunkZ);
                }
            }
        }
        return Optional.ofNullable(best);
    }

    /** Центр чанка в зоне разведки: от {@code радиус − 16} (соседи мест у края территории) до {@link #RANGE} блоков. */
    static boolean inRing(Village village, int chunkX, int chunkZ) {
        long dx = chunkX * 16L + 8 - village.center().x(), dz = chunkZ * 16L + 8 - village.center().z();
        long distance = dx * dx + dz * dz;
        long inner = Math.max(0, village.radius() - 16L);
        return distance >= inner * inner && distance <= (long) RANGE * RANGE;
    }

    /**
     * Осмотр загруженного чанка: {@link SurveyMap#SAMPLES} колонн сеткой 4×4. Колонна с жидкостью сверху — вода; иначе житель
     * спускается сквозь брёвна, листву и заменяемые блоки (трава, снег) до земли: лес — если сверху было дерево, песок и
     * камень — по верхнему блоку земли. Чужое поселение — центр чанка внутри территории другого незаброшенного поселения.
     */
    static SurveyMap.Cell survey(LevelChunk chunk, Village own, List<Village> villages, long now) {
        int forest = 0, sand = 0, stone = 0, water = 0;
        int minY = Integer.MAX_VALUE, maxY = Integer.MIN_VALUE, waterY = Integer.MIN_VALUE;
        var pos = new BlockPos.MutableBlockPos();
        var chunkPos = chunk.getPos();
        for (int localZ = SAMPLE_STEP / 2; localZ < 16; localZ += SAMPLE_STEP) {
            for (int localX = SAMPLE_STEP / 2; localX < 16; localX += SAMPLE_STEP) {
                int y = chunk.getHeight(Heightmap.Types.WORLD_SURFACE, localX, localZ);
                pos.set(chunkPos.getBlockX(localX), y, chunkPos.getBlockZ(localZ));
                var state = chunk.getBlockState(pos);
                boolean tree = false;
                for (int step = 0; step < MAX_DESCENT && y > chunk.getMinY() && state.getFluidState().isEmpty()
                        && (state.is(BlockTags.LOGS) || state.is(BlockTags.LEAVES) || state.canBeReplaced()); step++) {
                    tree |= state.is(BlockTags.LOGS) || state.is(BlockTags.LEAVES);
                    pos.setY(--y);
                    state = chunk.getBlockState(pos);
                }
                if (!state.getFluidState().isEmpty()) {
                    water++;
                    waterY = Math.max(waterY, y);
                    continue;
                }
                if (tree) forest++;
                if (state.is(BlockTags.SAND)) sand++;
                else if (state.is(BlockTags.BASE_STONE_OVERWORLD)) stone++;
                minY = Math.min(minY, y);
                maxY = Math.max(maxY, y);
            }
        }
        if (minY > maxY) minY = maxY = waterY;
        int x = chunkPos.getMiddleBlockX(), z = chunkPos.getMiddleBlockZ();
        boolean settlement = villages.stream().anyMatch(other -> !other.id().equals(own.id()) && other.state() != VillageState.ABANDONED
                && other.center().dimension().equals(own.center().dimension()) && CitizenController.inside(other, x, z));
        return new SurveyMap.Cell(chunkPos.x, chunkPos.z, now, forest, sand, stone, water, minY, maxY, settlement);
    }

    private static int[] encode(SurveyMap.Cell cell) {
        return new int[] {cell.chunkX(), cell.chunkZ(), (int) (cell.surveyedAt() >>> 32), (int) cell.surveyedAt(), cell.forest(),
                cell.sand(), cell.stone(), cell.water(), cell.minY(), cell.maxY(), cell.settlement() ? 1 : 0};
    }

    /** Клетка из массива; неверная длина или значения — пусто (клетка отбрасывается, остальная карта читается). */
    private static Optional<SurveyMap.Cell> decode(int[] data) {
        if (data.length != CELL_INTS) return Optional.empty();
        try {
            long surveyedAt = ((long) data[2] << 32) | (data[3] & 0xFFFFFFFFL);
            return Optional.of(new SurveyMap.Cell(data[0], data[1], surveyedAt, data[4], data[5], data[6], data[7], data[8], data[9], data[10] != 0));
        } catch (IllegalArgumentException e) {
            ModConstants.LOGGER.warn("[AUL Colonies] Dropping damaged survey cell {}: {}", Arrays.toString(data), e.getMessage());
            return Optional.empty();
        }
    }

    private static LevelChunk centerChunk(ServerLevel level, Village village) {
        return level.getChunkSource().getChunkNow(village.center().x() >> 4, village.center().z() >> 4);
    }
}

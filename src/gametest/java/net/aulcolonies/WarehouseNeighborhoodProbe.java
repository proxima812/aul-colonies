package net.aulcolonies;

import net.aulcolonies.core.ModConstants;
import net.aulcolonies.worldgen.GlassWarehousePiece;
import net.aulcolonies.worldgen.WarehousePlanPiece;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderSet;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.StringTag;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.PoolElementStructurePiece;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.pools.StructureTemplatePool;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Test-mod only. Фаза route: в новом мире со складами для пяти типов деревень проверяет путь жителя
 * ванильной навигацией от прохода внутри склада до дороги и сохраняет блоки соседних ванильных кусков.
 * Фаза control: тот же seed без складов, сравнение тех же позиций. Только одноразовые миры в build/run.
 */
public final class WarehouseNeighborhoodProbe implements ModInitializer {
    private static final List<String> TYPES = List.of("plains", "desert", "savanna", "taiga", "snowy");
    /** Ванильные куски ближе этого расстояния по горизонтали к складу сравниваются с контрольным миром. */
    private static final int NEIGHBOR_RADIUS = 16;
    /** Вертикальный запас сравнения: дороги TERRAIN_MATCHING лежат на фактическом рельефе, а не в рамке куска. */
    private static final int VERTICAL_MARGIN = 6;
    /** Дальность поиска участка дороги от крыльца. */
    private static final int ROAD_SEARCH = 24;
    private static final int LOAD_MARGIN = 40;
    private boolean ran;

    @Override public void onInitialize() {
        String phase = System.getProperty("aul.warehouseNeighborProbe");
        if (phase == null) return;
        if (!List.of("route", "control", "repeat").contains(phase)) throw new IllegalArgumentException("Unknown neighbor probe phase");
        Path dump = Path.of(System.getProperty("aul.warehouseNeighborDump"));
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (ran) return;
            ran = true;
            var level = server.overworld();
            boolean allPassed = true;
            try {
                var config = AulColoniesMod.bootstrap().config();
                boolean enabled = config.general().enabled() && config.worldGeneration().glassWarehouses();
                if (enabled == phase.equals("control")) throw new AssertionError("route/repeat require warehouses, control requires them disabled");
                CompoundTag saved = phase.equals("route") ? new CompoundTag() : NbtIo.readCompressed(dump, NbtAccounter.create(512L * 1024 * 1024));
                if (!phase.equals("route") && saved.getLongOr("seed", 0) != level.getSeed()) throw new AssertionError("Comparison seed differs from route seed");
                saved.putLong("seed", level.getSeed());
                for (var type : TYPES) {
                    var forced = new ArrayList<ChunkPos>();
                    try {
                        boolean passed = phase.equals("route") ? route(level, type, saved, forced) : compare(level, type, saved, forced, phase.equals("repeat"));
                        allPassed &= passed;
                    } catch (Exception | AssertionError e) {
                        allPassed = false;
                        ModConstants.LOGGER.error("AUL_NEIGHBOR_TYPE_FAILED phase={} type={}", phase, type, e);
                    } finally {
                        for (var chunk : forced) level.setChunkForced(chunk.x, chunk.z, false);
                    }
                }
                if (phase.equals("route")) {
                    Files.createDirectories(dump.toAbsolutePath().getParent());
                    NbtIo.writeCompressed(saved, dump);
                }
                if (allPassed) ModConstants.LOGGER.info("AUL_NEIGHBOR_PROBE_PASS phase={} seed={}", phase, level.getSeed());
                else ModConstants.LOGGER.error("AUL_NEIGHBOR_PROBE_FAILED phase={} seed={}", phase, level.getSeed());
            } catch (Exception | AssertionError e) {
                ModConstants.LOGGER.error("AUL_NEIGHBOR_PROBE_FAILED " + phase, e);
            } finally {
                server.saveEverything(false, true, true);
                server.halt(false);
            }
        });
    }

    private static boolean route(ServerLevel level, String type, CompoundTag saved, List<ChunkPos> forced) {
        var start = locateStart(level, type, forced);
        if (start == null) { ModConstants.LOGGER.warn("AUL_NEIGHBOR_SKIP type={} reason=not-located", type); return true; }
        var markers = start.getPieces().stream().filter(WarehousePlanPiece.class::isInstance).map(WarehousePlanPiece.class::cast).toList();
        var warehouses = start.getPieces().stream().filter(GlassWarehousePiece.class::isInstance).map(GlassWarehousePiece.class::cast).toList();
        var vanilla = start.getPieces().stream().filter(piece -> !(piece instanceof WarehousePlanPiece) && !(piece instanceof GlassWarehousePiece)).toList();
        var reason = markers.size() == 1 ? markers.getFirst().result().reason().name() : "markers=" + markers.size();
        ModConstants.LOGGER.info("AUL_NEIGHBOR_START type={} chunk={} vanillaPieces={} warehouses={} plan={}",
                type, start.getChunkPos(), vanilla.size(), warehouses.size(), reason);
        var entry = new CompoundTag();
        entry.putInt("chunkX", start.getChunkPos().x);
        entry.putInt("chunkZ", start.getChunkPos().z);
        entry.putInt("vanillaPieces", vanilla.size());
        var boxes = new ListTag();
        for (var piece : warehouses) boxes.add(boxTag(withFoundation(piece.getBoundingBox())));
        entry.put("warehouses", boxes);
        saved.put(type, entry);
        if (warehouses.size() != 3) {
            ModConstants.LOGGER.error("AUL_NEIGHBOR_ROUTE_FAILED type={} reason=expected-three-warehouses plan={}", type, reason);
            return false;
        }
        boolean passed = true;
        var compared = neighbors(vanilla, warehouses.stream().map(piece -> withFoundation(piece.getBoundingBox())).toList());
        load(level, warehouses.stream().map(piece -> piece.getBoundingBox().inflatedBy(LOAD_MARGIN, 0, LOAD_MARGIN)).toList(), forced);
        load(level, compared.stream().map(StructurePiece::getBoundingBox).toList(), forced);
        // Тот же порядок загрузки чанков повторяется в сравнительных мирах.
        entry.putLongArray("loadOrder", forced.stream().mapToLong(ChunkPos::toLong).toArray());

        // (б) Геометрия: объём склада с фундаментом не заходит в ванильные куски и держит отступ 2 по горизонтали.
        for (var warehouse : warehouses) {
            var volume = withFoundation(warehouse.getBoundingBox());
            int nearestHouse = Integer.MAX_VALUE, nearestRoad = Integer.MAX_VALUE;
            for (var piece : vanilla) {
                var box = piece.getBoundingBox();
                if (volume.inflatedBy(2, 0, 2).intersects(box.minX(), box.minZ(), box.maxX(), box.maxZ())) {
                    passed = false;
                    ModConstants.LOGGER.error("AUL_NEIGHBOR_OVERLAP_FAILED type={} slot={} warehouse={} piece={} box={}",
                            type, warehouse.slot(), volume, describe(piece), box);
                }
                int gap = gapXZ(volume, box);
                if (isRoad(piece)) nearestRoad = Math.min(nearestRoad, gap); else nearestHouse = Math.min(nearestHouse, gap);
            }
            ModConstants.LOGGER.info("AUL_NEIGHBOR_GAP type={} slot={} origin={} turns={} nearestRigidGap={} nearestRoadGap={}",
                    type, warehouse.slot(), warehouse.origin(), warehouse.turns(), nearestHouse, nearestRoad);
            passed &= routeToRoad(level, type, warehouse, vanilla, warehouses);
        }

        // Снимок блоков соседних ванильных кусков для сравнения с миром без складов.
        var positions = comparedPositions(compared);
        var palette = new ArrayList<String>();
        var paletteIds = new HashMap<String, Integer>();
        var states = new int[positions.length];
        for (int i = 0; i < positions.length; i++) {
            var state = level.getBlockState(BlockPos.of(positions[i])).toString();
            states[i] = paletteIds.computeIfAbsent(state, key -> { palette.add(key); return palette.size() - 1; });
        }
        var paletteTag = new ListTag();
        palette.forEach(state -> paletteTag.add(StringTag.valueOf(state)));
        var comparedBoxes = new ListTag();
        for (var piece : compared) comparedBoxes.add(boxTag(piece.getBoundingBox()));
        entry.put("comparedBoxes", comparedBoxes);
        entry.putLongArray("positions", positions);
        entry.putIntArray("states", states);
        entry.put("palette", paletteTag);
        ModConstants.LOGGER.info("AUL_NEIGHBOR_SNAPSHOT type={} comparedPieces={} positions={}", type, compared.size(), positions.length);
        return passed;
    }

    /**
     * control: тот же seed без складов; repeat: второй свежий мир со складами для оценки шума генерации.
     * Природные блоки (рельеф, руда, растительность) отделяются от блоков построек и дорог.
     */
    private static boolean compare(ServerLevel level, String type, CompoundTag saved, List<ChunkPos> forced, boolean expectWarehouses) {
        var entry = saved.getCompound(type).orElse(null);
        if (entry == null) { ModConstants.LOGGER.warn("AUL_NEIGHBOR_SKIP type={} reason=no-route-data", type); return true; }
        var start = locateStart(level, type, forced);
        if (start == null) throw new AssertionError("Comparison world did not locate the route village");
        if (start.getChunkPos().x != entry.getIntOr("chunkX", 0) || start.getChunkPos().z != entry.getIntOr("chunkZ", 0)) {
            throw new AssertionError("Comparison village start differs: " + start.getChunkPos());
        }
        var warehouses = entry.getListOrEmpty("warehouses").stream().map(tag -> box((CompoundTag) tag)).toList();
        var actual = start.getPieces().stream().filter(GlassWarehousePiece.class::isInstance).map(piece -> withFoundation(piece.getBoundingBox())).toList();
        if (!actual.equals(expectWarehouses ? warehouses : List.of())) throw new AssertionError("Unexpected warehouse pieces: " + actual);
        var vanilla = start.getPieces().stream().filter(piece -> !(piece instanceof WarehousePlanPiece) && !(piece instanceof GlassWarehousePiece)).toList();
        if (vanilla.size() != entry.getIntOr("vanillaPieces", -1)) throw new AssertionError("Vanilla piece count differs");
        var positionsTag = entry.getLongArray("positions");
        if (positionsTag.isEmpty()) { ModConstants.LOGGER.warn("AUL_NEIGHBOR_SKIP type={} reason=no-snapshot", type); return true; }
        var comparedBoxes = entry.getListOrEmpty("comparedBoxes").stream().map(tag -> box(((CompoundTag) tag))).toList();
        if (!vanilla.stream().map(StructurePiece::getBoundingBox).toList().containsAll(comparedBoxes)) throw new AssertionError("Compared vanilla pieces differ");
        for (long packed : entry.getLongArray("loadOrder").orElseThrow()) {
            var chunk = new ChunkPos(packed);
            if (forced.contains(chunk)) continue;
            level.setChunkForced(chunk.x, chunk.z, true); forced.add(chunk);
            level.getChunk(chunk.x, chunk.z);
        }
        long[] positions = positionsTag.get();
        int[] states = entry.getIntArray("states").orElseThrow();
        var palette = entry.getListOrEmpty("palette").stream().map(tag -> tag.asString().orElseThrow()).toList();
        int differences = 0, structural = 0, maxStructuralDistance = -1;
        var kinds = new TreeMap<String, Integer>();
        var structuralKinds = new TreeMap<String, Integer>();
        var examples = new ArrayList<String>();
        for (int i = 0; i < positions.length; i++) {
            var position = BlockPos.of(positions[i]);
            var reference = palette.get(states[i]);
            var here = level.getBlockState(position).toString();
            if (reference.equals(here)) continue;
            differences++;
            int distance = warehouses.stream().mapToInt(box -> gapXZ(box, new BoundingBox(position))).min().orElse(-1);
            var kind = shortName(here) + "->" + shortName(reference);
            kinds.merge(kind, 1, Integer::sum);
            if (natural(here) && natural(reference)) continue;
            structural++;
            maxStructuralDistance = Math.max(maxStructuralDistance, distance);
            structuralKinds.merge(kind, 1, Integer::sum);
            if (examples.size() < 40) examples.add(position.toShortString() + " d=" + distance
                    + (comparedBoxes.stream().anyMatch(box -> box.isInside(position)) ? " inPiece " : " margin ") + kind);
        }
        ModConstants.LOGGER.info("AUL_NEIGHBOR_COMPARE type={} mode={} positions={} differences={} structural={} maxStructuralDistance={} structuralKinds={}",
                type, expectWarehouses ? "repeat" : "control", positions.length, differences, structural, maxStructuralDistance, structuralKinds);
        ModConstants.LOGGER.info("AUL_NEIGHBOR_ALL_KINDS type={} {}", type, kinds);
        for (var example : examples) ModConstants.LOGGER.info("AUL_NEIGHBOR_DIFF type={} {}", type, example);
        if (structural != 0) ModConstants.LOGGER.error("AUL_NEIGHBOR_DAMAGE_FAILED type={} structural={}", type, structural);
        return structural == 0;
    }

    /** (а) Ванильный pathfinder жителя от центрального прохода склада до клетки над материалом ванильной улицы. */
    private static boolean routeToRoad(ServerLevel level, String type, GlassWarehousePiece warehouse,
                                       List<StructurePiece> vanilla, List<GlassWarehousePiece> warehouses) {
        var porch = warehouse.worldPosition(3, 1, -1);
        var rigid = vanilla.stream().filter(piece -> !isRoad(piece)).map(StructurePiece::getBoundingBox).toList();
        var ours = warehouses.stream().map(piece -> withFoundation(piece.getBoundingBox())).toList();
        Set<BlockPos> targets = new LinkedHashSet<>();
        for (var road : vanilla.stream().filter(WarehouseNeighborhoodProbe::isRoad).map(StructurePiece::getBoundingBox).toList()) {
            for (int x = Math.max(road.minX(), porch.getX() - ROAD_SEARCH); x <= Math.min(road.maxX(), porch.getX() + ROAD_SEARCH); x++) {
                for (int z = Math.max(road.minZ(), porch.getZ() - ROAD_SEARCH); z <= Math.min(road.maxZ(), porch.getZ() + ROAD_SEARCH); z++) {
                    int fx = x, fz = z;
                    if (rigid.stream().anyMatch(box -> box.intersects(fx, fz, fx, fz)) || ours.stream().anyMatch(box -> box.intersects(fx, fz, fx, fz))) continue;
                    var feet = new BlockPos(x, level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z), z);
                    if (level.getBlockState(feet.below()).is(Blocks.SNOW)) feet = feet.below();
                    if (isRoadSurface(level.getBlockState(feet.below()))) targets.add(feet);
                }
            }
        }
        if (targets.isEmpty()) {
            ModConstants.LOGGER.error("AUL_NEIGHBOR_ROUTE_FAILED type={} slot={} reason=no-road-within-{}", type, warehouse.slot(), ROAD_SEARCH);
            return false;
        }
        var walker = new Villager(EntityType.VILLAGER, level);
        var inside = warehouse.worldPosition(3, 1, 3);
        walker.snapTo(inside.getX() + 0.5, inside.getY(), inside.getZ() + 0.5);
        walker.setOnGround(true);
        var path = walker.getNavigation().createPath(targets, 0);
        if (path != null && path.canReach() && targets.contains(path.getEndNode().asBlockPos())
                && isRoadSurface(level.getBlockState(path.getEndNode().asBlockPos().below()))) {
            var end = path.getEndNode().asBlockPos();
            ModConstants.LOGGER.info("AUL_NEIGHBOR_ROUTE_OK type={} slot={} from={} porch={} roadTarget={} roadBlock={} nodes={} roadCandidates={}",
                    type, warehouse.slot(), inside.toShortString(), porch.toShortString(), end.toShortString(),
                    shortName(level.getBlockState(end.below()).toString()), path.getNodeCount(), targets.size());
            return true;
        }
        var nearest = targets.stream().min(java.util.Comparator.comparingDouble(target -> target.distSqr(porch))).orElseThrow();
        var profile = new StringBuilder();
        int steps = Math.max(Math.abs(nearest.getX() - porch.getX()), Math.abs(nearest.getZ() - porch.getZ()));
        for (int step = 0; step <= steps; step++) {
            int x = (int) Math.round(porch.getX() + (nearest.getX() - porch.getX()) * (double) step / Math.max(1, steps));
            int z = (int) Math.round(porch.getZ() + (nearest.getZ() - porch.getZ()) * (double) step / Math.max(1, steps));
            int y = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
            profile.append(' ').append(x).append(',').append(y).append(',').append(z).append(':')
                    .append(shortName(level.getBlockState(new BlockPos(x, y - 1, z)).toString())).append('/')
                    .append(shortName(level.getBlockState(new BlockPos(x, y, z)).toString()));
        }
        ModConstants.LOGGER.error("AUL_NEIGHBOR_ROUTE_FAILED type={} slot={} from={} porch={} nearestRoad={} pathEnd={} profile={}",
                type, warehouse.slot(), inside.toShortString(), porch.toShortString(), nearest.toShortString(),
                path == null ? "null" : path.getEndNode().asBlockPos().toShortString(), profile);
        return false;
    }

    private static StructureStart locateStart(ServerLevel level, String type, List<ChunkPos> forced) {
        var key = ResourceKey.create(Registries.STRUCTURE, Identifier.withDefaultNamespace("village_" + type));
        var structure = level.registryAccess().lookupOrThrow(Registries.STRUCTURE).getOrThrow(key);
        var found = level.getChunkSource().getGenerator().findNearestMapStructure(level, HolderSet.direct(List.of(structure)), BlockPos.ZERO, 200, false);
        if (found == null) return null;
        var chunkPos = new ChunkPos(found.getFirst());
        level.setChunkForced(chunkPos.x, chunkPos.z, true); forced.add(chunkPos);
        var starts = level.getChunk(chunkPos.x, chunkPos.z).getAllStarts().entrySet().stream()
                .filter(e -> e.getValue().isValid() && e.getKey() == structure.value()).map(Map.Entry::getValue).toList();
        if (starts.size() != 1) throw new AssertionError("Expected one " + type + " start at " + chunkPos + ", got " + starts.size());
        return starts.getFirst();
    }

    private static List<StructurePiece> neighbors(List<StructurePiece> vanilla, List<BoundingBox> warehouses) {
        return vanilla.stream().filter(piece -> warehouses.stream().anyMatch(box -> gapXZ(box, piece.getBoundingBox()) <= NEIGHBOR_RADIUS)).toList();
    }

    private static long[] comparedPositions(List<StructurePiece> compared) {
        var positions = new LinkedHashSet<Long>();
        for (var piece : compared) {
            var box = piece.getBoundingBox();
            for (int y = box.minY() - VERTICAL_MARGIN; y <= box.maxY() + VERTICAL_MARGIN; y++)
                for (int z = box.minZ(); z <= box.maxZ(); z++)
                    for (int x = box.minX(); x <= box.maxX(); x++) positions.add(BlockPos.asLong(x, y, z));
        }
        return positions.stream().mapToLong(Long::longValue).toArray();
    }

    private static void load(ServerLevel level, List<BoundingBox> boxes, List<ChunkPos> forced) {
        for (var box : boxes) box.intersectingChunks().forEach(chunk -> {
            if (forced.contains(chunk)) return;
            level.setChunkForced(chunk.x, chunk.z, true); forced.add(chunk);
            level.getChunk(chunk.x, chunk.z);
        });
    }

    /** Фундамент склада опускается до 8 блоков ниже пола; рамка куска его не включает. */
    private static BoundingBox withFoundation(BoundingBox box) {
        return new BoundingBox(box.minX(), box.minY() - 8, box.minZ(), box.maxX(), box.maxY(), box.maxZ());
    }

    private static boolean isRoad(StructurePiece piece) {
        return piece instanceof PoolElementStructurePiece pool && pool.getElement().getProjection() == StructureTemplatePool.Projection.TERRAIN_MATCHING;
    }

    /** Рельеф, руда и растительность; всё прочее считается блоком постройки, дороги или поля. */
    private static boolean natural(String state) {
        var id = shortName(state).replaceFirst("\\[.*", "");
        return id.equals("air") || id.equals("cave_air") || id.equals("water") || id.equals("lava") || id.endsWith("_ore")
                || id.endsWith("_leaves") || id.endsWith("_log") || id.endsWith("_wood") || id.endsWith("_grass") || id.endsWith("fern")
                || id.endsWith("_bush") || id.equals("bush") || id.endsWith("_mushroom") || id.endsWith("_tulip")
                || List.of("stone", "deepslate", "granite", "diorite", "andesite", "tuff", "calcite", "dirt", "coarse_dirt", "rooted_dirt",
                        "podzol", "grass_block", "sand", "red_sand", "sandstone", "gravel", "clay", "snow", "snow_block", "powder_snow",
                        "ice", "packed_ice", "cactus", "cactus_flower", "sugar_cane", "dandelion", "poppy", "azure_bluet", "oxeye_daisy",
                        "cornflower", "allium", "lily_of_the_valley", "blue_orchid", "sunflower", "lilac", "rose_bush", "peony",
                        "pumpkin", "melon", "moss_block", "moss_carpet", "pink_petals", "wildflowers", "leaf_litter", "seagrass",
                        "tall_seagrass", "lily_pad", "kelp", "kelp_plant", "vine", "glow_lichen", "spruce_sapling", "dripstone_block",
                        "pointed_dripstone", "mud", "bedrock").contains(id);
    }

    /** Материалы ванильных шаблонов улиц 1.21.11 и их процессоров (настил над водой и льдом). */
    private static boolean isRoadSurface(BlockState state) {
        return state.is(Blocks.DIRT_PATH) || state.is(Blocks.SMOOTH_SANDSTONE) || state.is(Blocks.OAK_PLANKS)
                || state.is(Blocks.ACACIA_PLANKS) || state.is(Blocks.SPRUCE_PLANKS);
    }

    private static String describe(StructurePiece piece) {
        return piece instanceof PoolElementStructurePiece pool ? pool.getElement().toString() : piece.getClass().getSimpleName();
    }

    private static int gapXZ(BoundingBox a, BoundingBox b) {
        int dx = Math.max(0, Math.max(a.minX() - b.maxX(), b.minX() - a.maxX()));
        int dz = Math.max(0, Math.max(a.minZ() - b.maxZ(), b.minZ() - a.maxZ()));
        return Math.max(dx, dz);
    }

    private static String shortName(String state) {
        return state.startsWith("Block{") ? state.substring(6).replace("minecraft:", "").replaceFirst("}", "") : state;
    }

    private static CompoundTag boxTag(BoundingBox box) {
        var tag = new CompoundTag();
        tag.putIntArray("b", new int[]{box.minX(), box.minY(), box.minZ(), box.maxX(), box.maxY(), box.maxZ()});
        return tag;
    }

    private static BoundingBox box(CompoundTag tag) {
        int[] b = tag.getIntArray("b").orElseThrow();
        return new BoundingBox(b[0], b[1], b[2], b[3], b[4], b[5]);
    }
}

package net.aulcolonies;

import net.aulcolonies.core.ModConstants;
import net.aulcolonies.worldgen.GlassWarehousePiece;
import net.aulcolonies.worldgen.WarehousePlanPiece;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;

import java.util.ArrayList;
import java.util.List;

/**
 * Осмотр складов естественных деревень после отключения адаптации рельефа (коммит dcc69d0).
 * Для seed 12345 и 20261207 и пяти типов деревень: снимок фасада с крыльцом, опорой и рельефом,
 * плюс программные проверки входа, висящего фундамента и пути жителя до дороги.
 * Результаты пишутся в лог (AUL_TERRAIN_*). Тест падает, если вход перекрыт, столбец фундамента висит
 * или нет пути жителя до дороги; уступ перед крыльцом (AUL_TERRAIN_FRONT_BANK) только отмечается.
 */
public final class WarehouseTerrainClientGameTest implements FabricClientGameTest {
    private static final List<String> SEEDS = List.of("12345", "20261207");
    private static final List<String> TYPES = List.of("plains", "desert", "savanna", "taiga", "snowy");
    private static final int SHOT_TIMEOUT = 6000;

    @Override public void runTest(ClientGameTestContext context) {
        var failures = new ArrayList<String>();
        context.runOnClient(client -> {
            client.options.hideGui = true;
            client.options.renderDistance().set(8);
            client.options.simulationDistance().set(8);
        });
        for (var seed : SEEDS) {
            try (var world = context.worldBuilder().setUseConsistentSettings(false).adjustSettings(settings -> {
                settings.setSeed(seed);
                settings.setGenerateStructures(true);
            }).create()) {
                // Полное ожидание всех чанков дальности прорисовки на нормальном мире под нагрузкой не завершалось;
                // для снимка ждём только чанки вокруг склада и пустую очередь компиляции секций.
                context.waitTicks(20);
                for (var type : TYPES) {
                    List<Shot> shots = world.getServer().computeOnServer(server -> inspect(server.overworld(), seed, type, failures));
                    for (var shot : shots) {
                        world.getServer().runOnServer(server -> {
                            var level = server.overworld();
                            level.setDayTime(6000);
                            level.setWeatherParameters(24000, 0, false, false);
                            var player = server.getPlayerList().getPlayers().getFirst();
                            player.setGameMode(GameType.SPECTATOR);
                            player.setNoGravity(true);
                            player.connection.teleport(shot.x, shot.y, shot.z, shot.yaw, shot.pitch);
                        });
                        context.waitFor(client -> nearbyChunksPresent(client, shot), SHOT_TIMEOUT);
                        world.getClientWorld().waitForChunksRender(false, SHOT_TIMEOUT);
                        context.waitTicks(40);
                        context.takeScreenshot(shot.name);
                        ModConstants.LOGGER.info("AUL_TERRAIN_SHOT {}", shot.name);
                    }
                }
            }
        }
        if (!failures.isEmpty()) throw new AssertionError("Warehouse terrain defects: " + failures);
    }

    private static List<Shot> inspect(ServerLevel level, String seed, String type, List<String> failures) {
        var forced = new ArrayList<ChunkPos>();
        var shots = new ArrayList<Shot>();
        try {
            var start = WarehouseNeighborhoodProbe.locateStart(level, type, forced);
            if (start == null) { ModConstants.LOGGER.warn("AUL_TERRAIN_SKIP seed={} type={} reason=not-located", seed, type); return shots; }
            var warehouses = start.getPieces().stream().filter(GlassWarehousePiece.class::isInstance).map(GlassWarehousePiece.class::cast).toList();
            var vanilla = start.getPieces().stream().filter(piece -> !(piece instanceof WarehousePlanPiece) && !(piece instanceof GlassWarehousePiece)).toList();
            ModConstants.LOGGER.info("AUL_TERRAIN_START seed={} type={} chunk={} warehouses={}", seed, type, start.getChunkPos(), warehouses.size());
            for (var warehouse : warehouses) {
                warehouse.getBoundingBox().inflatedBy(24, 0, 24).intersectingChunks().forEach(chunk -> {
                    if (forced.contains(chunk)) return;
                    level.setChunkForced(chunk.x, chunk.z, true); forced.add(chunk);
                    level.getChunk(chunk.x, chunk.z);
                });
            }
            for (var warehouse : warehouses) {
                var id = "seed=" + seed + " type=" + type + " slot=" + warehouse.slot() + " origin=" + warehouse.origin().toShortString()
                        + " turns=" + warehouse.turns();
                var entrance = entranceBlockers(level, warehouse);
                var hanging = hangingColumns(level, warehouse);
                var front = frontStep(level, warehouse);
                var buried = buriedWallCells(level, warehouse);
                var column = frontColumn(level, warehouse);
                boolean route = WarehouseNeighborhoodProbe.routeToRoad(level, type, warehouse, vanilla, warehouses);
                ModConstants.LOGGER.info("AUL_TERRAIN_WAREHOUSE {} entranceBlockers={} hangingColumns={} frontStep={} frontColumn={} buriedWallCells={} route={}",
                        id, entrance, hanging, front, column, buried, route);
                if (!entrance.isEmpty()) failures.add(id + " entrance " + entrance);
                if (!hanging.isEmpty()) failures.add(id + " hanging " + hanging);
                if (!route) failures.add(id + " no route to road");
                // Уступ из естественного грунта выше шага перед всем крыльцом: путь идёт в обход, вход выглядит засыпанным.
                if (frontBank(level, warehouse)) ModConstants.LOGGER.warn("AUL_TERRAIN_FRONT_BANK {} frontStep={}", id, front);
                shots.add(camera(level, warehouse, "wh-" + seed + "-" + type + "-" + warehouse.slot()));
            }
        } catch (Exception | AssertionError e) {
            ModConstants.LOGGER.error("AUL_TERRAIN_FAILED seed={} type={}", seed, type, e);
            failures.add("seed=" + seed + " type=" + type + " " + e);
        } finally {
            for (var chunk : forced) level.setChunkForced(chunk.x, chunk.z, false);
        }
        return shots;
    }

    /** Проём двери и три клетки крыльца по высоте 1..3 должны оставаться проходимыми. */
    private static List<String> entranceBlockers(ServerLevel level, GlassWarehousePiece warehouse) {
        var blockers = new ArrayList<String>();
        for (int y = 1; y <= 2; y++) check(level, warehouse.worldPosition(3, y, 0), blockers);
        for (int x = 2; x <= 4; x++) for (int y = 1; y <= 3; y++) check(level, warehouse.worldPosition(x, y, -1), blockers);
        return blockers;
    }

    private static void check(ServerLevel level, BlockPos position, List<String> blockers) {
        var state = level.getBlockState(position);
        if (!state.getCollisionShape(level, position).isEmpty()) blockers.add(position.toShortString() + ":" + name(state));
    }

    /**
     * Столбец пола (7×7 и крыльцо) висит, если под последним блоком фундамента (не глубже 8) воздух
     * или заменяемый блок без жидкости. Фундамент на воде отмечается отдельно и дефектом не считается.
     */
    private static List<String> hangingColumns(ServerLevel level, GlassWarehousePiece warehouse) {
        var hanging = new ArrayList<String>();
        var foundation = warehouse.palette().foundation();
        var cells = new ArrayList<int[]>();
        for (int x = 0; x < 7; x++) for (int z = 0; z < 7; z++) cells.add(new int[]{x, z});
        for (int x = 2; x <= 4; x++) cells.add(new int[]{x, -1});
        for (var cell : cells) {
            int depth = 1;
            while (depth <= 8 && level.getBlockState(warehouse.worldPosition(cell[0], -depth, cell[1])).is(foundation.getBlock())) depth++;
            var below = warehouse.worldPosition(cell[0], -depth, cell[1]);
            var state = level.getBlockState(below);
            if (state.isAir() || (state.canBeReplaced() && state.getFluidState().isEmpty())) {
                hanging.add(below.toShortString() + ":" + name(state));
            }
        }
        return hanging;
    }

    /** Перепад от пола крыльца до поверхности перед ним (локальный z=-2) для x=2..4. */
    private static String frontStep(ServerLevel level, GlassWarehousePiece warehouse) {
        var steps = new ArrayList<Integer>();
        for (int x = 2; x <= 4; x++) {
            var position = warehouse.worldPosition(x, 0, -2);
            int surface = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, position.getX(), position.getZ()) - 1;
            steps.add(surface - warehouse.origin().getY());
        }
        return steps.toString();
    }

    /** Сколько клеток стен (y=1..3) снаружи примыкает к твёрдому грунту: стекло врезано в склон. */
    private static int buriedWallCells(ServerLevel level, GlassWarehousePiece warehouse) {
        int buried = 0;
        for (int i = 0; i < 7; i++) for (int y = 1; y <= 3; y++) {
            buried += solid(level, warehouse.worldPosition(-1, y, i)) + solid(level, warehouse.worldPosition(7, y, i))
                    + solid(level, warehouse.worldPosition(i, y, 7));
            if (i < 2 || i > 4) buried += solid(level, warehouse.worldPosition(i, y, -1));
        }
        return buried;
    }

    private static int solid(ServerLevel level, BlockPos position) {
        var state = level.getBlockState(position);
        return state.isSolidRender() && state.getFluidState().isEmpty() ? 1 : 0;
    }

    /**
     * Ракурс на вход: перебираются позиции спереди-слева, спереди-справа и прямо перед крыльцом на разной
     * высоте. Берётся первая, где камера в воздухе (не в листве) и луч до проёма двери не перекрыт ничем,
     * кроме самого склада. Иначе — первая позиция, и в лог пишется occluded.
     */
    private static Shot camera(ServerLevel level, GlassWarehousePiece warehouse, String name) {
        var door = Vec3.atCenterOf(warehouse.worldPosition(3, 1, 0));
        var box = AABB.of(warehouse.getBoundingBox()).inflate(1);
        int[][] candidates = {{-3, -8}, {9, -8}, {3, -9}, {-2, -5}, {8, -5}, {3, -6}, {3, -4}};
        Shot fallback = null;
        for (var candidate : candidates) {
            var column = warehouse.worldPosition(candidate[0], 0, candidate[1]);
            int terrain = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, column.getX(), column.getZ());
            for (int lift = 4; lift <= 8; lift += 2) {
                double eyeY = Math.max(warehouse.origin().getY() + lift, terrain + 2) + 0.5;
                var eye = new Vec3(column.getX() + 0.5, eyeY, column.getZ() + 0.5);
                var shot = shot(name, eye, door);
                if (fallback == null) fallback = shot;
                if (!clearAt(level, BlockPos.containing(eye)) || !clearAt(level, BlockPos.containing(eye).below())) continue;
                var hit = level.clip(new ClipContext(eye, door, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, CollisionContext.empty()));
                if (hit.getType() == HitResult.Type.MISS || box.contains(hit.getLocation())) return shot;
            }
        }
        ModConstants.LOGGER.warn("AUL_TERRAIN_CAMERA {} occluded", name);
        return fallback;
    }

    private static boolean clearAt(ServerLevel level, BlockPos position) {
        var state = level.getBlockState(position);
        return state.getCollisionShape(level, position).isEmpty() && !state.is(BlockTags.LEAVES);
    }

    private static Shot shot(String name, Vec3 eye, Vec3 target) {
        double dx = target.x - eye.x, dy = target.y - eye.y, dz = target.z - eye.z;
        float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        float pitch = (float) -Math.toDegrees(Math.atan2(dy, Math.sqrt(dx * dx + dz * dz)));
        return new Shot(name, eye.x, eye.y - 1.62, eye.z, yaw, pitch, (int) Math.floor(target.x) >> 4, (int) Math.floor(target.z) >> 4);
    }

    private static boolean frontBank(ServerLevel level, GlassWarehousePiece warehouse) {
        for (int x = 2; x <= 4; x++) {
            var position = warehouse.worldPosition(x, 0, -2);
            if (level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, position.getX(), position.getZ()) - 1 - warehouse.origin().getY() < 2) return false;
        }
        return true;
    }

    /** Блоки перед крыльцом (локальный z=-2, x=3) от пола до высоты 3: что именно поднимает рельеф у входа. */
    private static String frontColumn(ServerLevel level, GlassWarehousePiece warehouse) {
        var blocks = new ArrayList<String>();
        for (int y = 0; y <= 3; y++) blocks.add(name(level.getBlockState(warehouse.worldPosition(3, y, -2))));
        return blocks.toString();
    }

    private static String name(BlockState state) {
        return BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath();
    }

    private static boolean nearbyChunksPresent(Minecraft client, Shot shot) {
        if (client.level == null) return false;
        for (int x = shot.chunkX - 1; x <= shot.chunkX + 1; x++) {
            for (int z = shot.chunkZ - 1; z <= shot.chunkZ + 1; z++) if (!client.level.getChunkSource().hasChunk(x, z)) return false;
        }
        return true;
    }

    private record Shot(String name, double x, double y, double z, float yaw, float pitch, int chunkX, int chunkZ) {}
}

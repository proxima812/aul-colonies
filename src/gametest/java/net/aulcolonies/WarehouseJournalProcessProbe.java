package net.aulcolonies;

import net.aulcolonies.core.ModConstants;
import net.aulcolonies.worldgen.GlassWarehousePiece;
import net.aulcolonies.worldgen.WarehouseGeometry;
import net.aulcolonies.warehouse.WarehousePlan;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.commands.CommandSource;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;

import java.nio.file.Path;
import java.util.*;

/** Реальный read-only monitor, ручная порча/починка только одноразового тестового мира и две JVM. */
public final class WarehouseJournalProcessProbe implements ModInitializer {
    private int tick, stage, started;
    private boolean finished;
    private boolean seenUnlinked;
    private UUID id;
    private List<GlassWarehousePiece> pieces;
    private final Set<ChunkPos> forced = new LinkedHashSet<>();
    @Override public void onInitialize() {
        String phase = System.getProperty("aul.warehouseJournalProbe");
        if (phase == null) return;
        if (!phase.equals("journal") && !phase.equals("journal-reload")) throw new IllegalArgumentException("Unknown journal phase");
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (finished) return;
            tick++;
            var level = server.overworld();
            var session = AulColoniesMod.bootstrap().session(server).orElseThrow();
            try {
                if (tick == 1) {
                    var oracle = NbtIo.readCompressed(Path.of("warehouse-probe-oracle.nbt"), NbtAccounter.create(1_048_576));
                    id = UUID.fromString(oracle.getCompound("plan").orElseThrow().getString("planId").orElseThrow());
                    require(session.persistenceAvailable(), "Persistence must be available");
                    if (phase.equals("journal-reload")) {
                        var saved = session.warehouses().find(id).orElseThrow();
                        require(saved.inspections().stream().allMatch(i -> i == WarehousePlan.Inspection.VERIFIED), "Verified inspection state must survive JVM restart");
                        require(saved.villageId().isPresent(), "Village association must survive JVM restart");
                        require(!session.warehouseMonitor().status(server, saved).equals("READY"), "Saved VERIFIED must not claim current READY before native revalidation");
                    }
                    var target = new ChunkPos(new BlockPos(oracle.getInt("x").orElseThrow(), 0, oracle.getInt("z").orElseThrow()));
                    force(level, target);
                    if (phase.equals("journal")) for (int x = target.x - 3; x <= target.x + 3; x++) for (int z = target.z - 3; z <= target.z + 3; z++) force(level, new ChunkPos(x, z));
                    pieces = level.getChunk(target.x, target.z).getAllStarts().values().stream().flatMap(s -> s.getPieces().stream())
                            .filter(GlassWarehousePiece.class::isInstance).map(GlassWarehousePiece.class::cast).sorted(Comparator.comparingInt(GlassWarehousePiece::slot)).toList();
                    require(pieces.size() == 3, "Native start must still contain exactly three warehouses");
                    forcePieces(level, phase.equals("journal-reload"));
                    for (var piece : pieces) for (int x = 2; x <= 4; x++) for (int y = 1; y <= 3; y++) {
                        var pos = piece.worldPosition(x, y, -1);
                        if (!level.getBlockState(pos).isAir()) ModConstants.LOGGER.info("AUL_WAREHOUSE_PORCH_OBSTRUCTION slot={} pos={} state={}", piece.slot(), pos, level.getBlockState(pos));
                    }
                }
                var found = session.warehouses().find(id);
                if (found.isPresent()) {
                    var plan = found.orElseThrow();
                    if (plan.villageId().isEmpty()) seenUnlinked = true;
                    String status = session.warehouseMonitor().status(server, plan);
                    if (stage == 0 && status.equals("READY") && plan.villageId().isPresent()) {
                        require(session.villages().find(new net.aulcolonies.village.VillageId(plan.villageId().orElseThrow())).isPresent(), "Association must reference a real detected village");
                        require(plan.layout().sites().size() == 3 && plan.inspections().stream().allMatch(i -> i == WarehousePlan.Inspection.VERIFIED), "Actual monitor must verify all three slots");
                        checkItems(level);
                        var output = new Output();
                        var source = server.createCommandSourceStack().withSource(output);
                        var dispatcher = server.getCommands().getDispatcher();
                        require(dispatcher.execute("aul warehouses", source) == 1, "List command must succeed");
                        require(dispatcher.execute("aul warehouses detail " + id, source) == 1, "Detail command must succeed");
                        require(output.lines.stream().anyMatch(line -> line.contains("READY")) && output.lines.stream().filter(line -> line.startsWith("Склад ")).count() == 3, "Commands must show verified status and three slots");
                        output.lines.clear();
                        require(dispatcher.execute("aul warehouses stock " + plan.villageId().orElseThrow(), source) == 1
                                && output.lines.size() == 2 && output.lines.getFirst().contains("пар доступно=12")
                                && output.lines.getFirst().contains("выгружено=0") && output.lines.contains("minecraft:stick = 7"),
                                "Stock command must report seven existing sticks across twelve generated pairs");
                        ModConstants.LOGGER.info("AUL_WAREHOUSE_STOCK_PASS phase={} {}", phase, output.lines);
                        require(dispatcher.execute("aul warehouses 2147483647", source) == 0, "Huge page must fail safely");
                        require(dispatcher.execute("aul warehouses detail bad-id", source) == 0, "Bad UUID must fail safely");
                        boolean denied = false;
                        try { dispatcher.execute("aul warehouses", source.withPermission(PermissionSet.NO_PERMISSIONS)); }
                        catch (com.mojang.brigadier.exceptions.CommandSyntaxException expected) { denied = true; }
                        require(denied, "Unprivileged source must be denied");
                        if (phase.equals("journal-reload")) { finished = true; }
                        else {
                            level.setBlock(pieces.getFirst().worldPosition(0, 4, 0), Blocks.AIR.defaultBlockState(), 3);
                            stage = 1; started = tick;
                        }
                    } else if (stage == 1 && status.equals("DAMAGED")) {
                        require(level.getBlockState(pieces.getFirst().worldPosition(0, 4, 0)).isAir(), "Monitor must not repair player edits");
                        checkItems(level);
                        ModConstants.LOGGER.info("AUL_WAREHOUSE_JOURNAL_DAMAGED id={} detail={}", id, session.warehouseMonitor().slotStatus(server, plan, 0));
                        level.setBlock(pieces.getFirst().worldPosition(0, 4, 0), Blocks.GLASS.defaultBlockState(), 3);
                        stage = 2; started = tick;
                    } else if (stage == 2 && status.equals("READY")) {
                        release(level); stage = 3; started = tick;
                    } else if (stage == 3 && pieces.stream().anyMatch(piece -> piece.getBoundingBox().intersectingChunks()
                            .anyMatch(chunk -> level.getChunkSource().getChunkNow(chunk.x, chunk.z) == null))) {
                        require(status.equals("UNAVAILABLE"), "Actually unavailable slot must not claim READY: " + status);
                        ModConstants.LOGGER.info("AUL_WAREHOUSE_JOURNAL_UNAVAILABLE id={} tick={}", id, tick);
                        forcePieces(level, true); stage = 4; started = tick;
                    } else if (stage == 4 && status.equals("READY")) {
                        checkItems(level); finished = true;
                    }
                    if (tick == 20 || tick % 200 == 0) ModConstants.LOGGER.info("AUL_WAREHOUSE_JOURNAL_WAIT stage={} status={} tick={} slots={}", stage, status, tick,
                            plan.layout().sites().stream().map(site -> session.warehouseMonitor().slotStatus(server, plan, site.slot())).toList());
                }
                if (tick - started > 1000 || tick > 3000) throw new AssertionError("Journal scenario timed out at stage " + stage + "; plan=" + found);
                if (finished) {
                    server.saveEverything(false, true, true);
                    ModConstants.LOGGER.info("AUL_WAREHOUSE_JOURNAL_PASS phase={} id={} tick={} sticks=7 village={} observedUnlinked={}", phase, id, tick,
                            session.warehouses().find(id).orElseThrow().villageId(), seenUnlinked);
                }
            } catch (Exception | AssertionError e) {
                ModConstants.LOGGER.error("AUL_WAREHOUSE_JOURNAL_FAILED " + phase, e); finished = true;
            } finally {
                if (finished) { release(level); server.saveEverything(false, true, true); server.halt(false); }
            }
        });
    }
    private void force(ServerLevel level, ChunkPos chunk) {
        level.setChunkForced(chunk.x, chunk.z, true); forced.add(chunk); level.getChunk(chunk.x, chunk.z);
    }
    private void forcePieces(ServerLevel level, boolean reverse) {
        var chunks = new ArrayList<>(pieces.stream().flatMap(p -> p.getBoundingBox().intersectingChunks()).distinct().toList());
        if (reverse) Collections.reverse(chunks);
        for (var chunk : chunks) force(level, chunk);
    }
    private void release(ServerLevel level) {
        for (var chunk : forced) level.setChunkForced(chunk.x, chunk.z, false);
        forced.clear();
    }
    private void checkItems(ServerLevel level) {
        int sticks = 0, containers = 0;
        for (var piece : pieces) for (var socket : WarehouseGeometry.chests(0)) if (socket.left()) {
            var pos = piece.worldPosition(socket.cell().x(), 1, socket.cell().z());
            var container = ChestBlock.getContainer((ChestBlock) Blocks.CHEST, level.getBlockState(pos), level, pos, false);
            require(container != null && container.getContainerSize() == 54, "All twelve double chests must remain accessible"); containers++;
            for (int i = 0; i < container.getContainerSize(); i++) {
                var stack = container.getItem(i);
                require(stack.isEmpty() || stack.is(Items.STICK), "No free loot or replacement items");
                sticks += stack.getCount();
            }
        }
        require(containers == 12 && sticks == 7, "Item/container conservation failed: " + containers + "/" + sticks);
    }
    private static void require(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
    private static final class Output implements CommandSource {
        final List<String> lines = new ArrayList<>();
        @Override public void sendSystemMessage(Component message) { lines.add(message.getString()); }
        @Override public boolean acceptsSuccess() { return true; }
        @Override public boolean acceptsFailure() { return true; }
        @Override public boolean shouldInformAdmins() { return false; }
    }
}

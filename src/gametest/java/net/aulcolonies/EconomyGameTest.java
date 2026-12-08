package net.aulcolonies;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.aulcolonies.command.AulCommands;
import net.aulcolonies.config.AulConfig;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.economy.MaterialRequest;
import net.aulcolonies.economy.NeedKind;
import net.aulcolonies.economy.TaskReservations;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageState;
import net.aulcolonies.warehouse.WarehousePlan;
import net.aulcolonies.worldgen.WarehousePlanner;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Потребности и сверка резервов задач считаются по настоящим сундукам и жителям; фикстуры живут в отдельном bootstrap.
 * Радиус 8 удерживает подсчёт жителей внутри арены 48x48, чтобы соседние тесты не влияли на число.
 */
public final class EconomyGameTest {
    @GameTest(structure = "aul_colonies_test:worker_arena")
    public void needsCommandReportsRealStockWithoutReservingAndReconcilesTasks(GameTestHelper helper) throws CommandSyntaxException {
        var level = helper.getLevel();
        var server = level.getServer();
        var bootstrap = new ModBootstrap(AulConfig.defaults(), "1.0", "1.21.11", ignored -> new ServerSession(AulConfig.defaults()));
        var dispatcher = new CommandDispatcher<CommandSourceStack>();
        AulCommands.register(dispatcher, bootstrap);
        var output = new CapturedOutput();
        var home = helper.absolutePos(new BlockPos(8, 1, 8));
        var console = server.createCommandSourceStack().withSource(output).withLevel(level)
                .withPosition(Vec3.atCenterOf(home)).withPermission(LevelBasedPermissionSet.GAMEMASTER);
        helper.assertTrue(dispatcher.execute("aul village needs", console) == 0, "Missing session must fail safely");

        var left = placeHalf(helper, home.offset(1, 1, 1), ChestType.LEFT);
        var right = placeHalf(helper, home.offset(1, 1, 2), ChestType.RIGHT);
        left.setItem(0, new ItemStack(Items.BREAD, 5));
        left.setItem(1, new ItemStack(Items.ROTTEN_FLESH, 30));
        right.setItem(0, new ItemStack(Items.OAK_LOG, 20));
        for (int i = 0; i < 2; i++) {
            var villager = helper.spawn(EntityType.VILLAGER, new BlockPos(4 + i, 1, 4));
            villager.setNoAi(true);
        }
        var id = VillageId.create();
        var dimension = level.dimension().identifier().toString();
        bootstrap.start(server);
        try {
            helper.assertTrue(dispatcher.execute("aul village needs", console) == 0, "No village in dimension must fail");
            var session = bootstrap.session(server).orElseThrow();
            session.villages().register(new Village(id, new VillageLocation(dimension, home.getX(), home.getY(), home.getZ()),
                    8, Set.of(), VillageState.ACTIVE, 0));
            session.warehouses().importPlan(plan(id, dimension, home));
            int loaded = level.getChunkSource().getLoadedChunksCount();
            var ledger = bootstrap.economy(server).orElseThrow().ledger(id);

            output.messages.clear();
            helper.assertTrue(dispatcher.execute("aul village needs", console) == 1, "Needs command must succeed");
            helper.assertTrue(output.messages.getFirst().contains("жителей=2") && output.messages.getFirst().contains("пар доступно=1"),
                    "Header must report real residents and the owned pair: " + output.messages);
            helper.assertTrue(output.messages.contains("FOOD food [приоритет 300] (еда): нужно 8, на складе 5, не хватает 3"),
                    "Food must count real bread and ignore rotten flesh: " + output.messages);
            helper.assertTrue(output.messages.contains("WOOD wood [приоритет 200] (брёвна): нужно 24, на складе 20, не хватает 4"),
                    "Wood must count real logs: " + output.messages);
            helper.assertTrue(output.messages.stream().anyMatch(line -> line.startsWith("нормы еды и брёвен — цели производства")),
                    "The report must explain that norms are not reservations: " + output.messages);
            helper.assertTrue(ledger.reservations().isEmpty(), "Norms must not reserve anything: " + ledger.reservations());
            helper.assertTrue(level.getChunkSource().getLoadedChunksCount() == loaded, "Needs must not load chunks");
            helper.assertTrue(left.getItem(0).getCount() == 5 && right.getItem(0).getCount() == 20, "The report must not move items");

            // Норма брёвен больше не держит запас: задача получает все брёвна, чужих резервов нет.
            var stock = Map.of("minecraft:oak_log", 20L);
            helper.assertTrue(ledger.reserve("task:test", 100, "minecraft:oak_log", 20, stock) == 20
                            && TaskReservations.reservedByOthers(ledger, "task:test", "need:construction/test", "minecraft:oak_log") == 0,
                    "A task must reserve every log despite the wood norm: " + ledger.reservations());
            // Игрок забрал 12 брёвен: резерв задачи урезается до фактического остатка, а не уходит в минус.
            right.setItem(0, new ItemStack(Items.OAK_LOG, 8));
            output.messages.clear();
            helper.assertTrue(dispatcher.execute("aul village needs", console) == 1, "Repeated command must succeed");
            helper.assertTrue(output.messages.contains("сверка: task:test minecraft:oak_log 20 -> 8"),
                    "Stock loss must be reconciled: " + output.messages);
            helper.assertTrue(output.messages.contains("WOOD wood [приоритет 200] (брёвна): нужно 24, на складе 0, не хватает 24"),
                    "Logs reserved by a task are not free for the norm: " + output.messages);
            helper.assertTrue(ledger.reserved("minecraft:oak_log") == 8, "Reservation must equal real stock");
            ledger.releaseOwner("task:test");

            // Нехватка стройки покрывается раньше нормы, приоритет — категории поселения, а не самого запроса.
            bootstrap.economy(server).orElseThrow().submitConstruction(id,
                    List.of(new MaterialRequest("test/bread", "minecraft:bread", 4, 400)));
            output.messages.clear();
            helper.assertTrue(dispatcher.execute("aul village needs", console) == 1, "Construction request must succeed");
            helper.assertTrue(output.messages.contains("CONSTRUCTION construction/test/bread [приоритет 100] (minecraft:bread): нужно 4, на складе 4, не хватает 0")
                            && output.messages.contains("FOOD food [приоритет 300] (еда): нужно 8, на складе 1, не хватает 7"),
                    "Construction is covered before the food norm: " + output.messages);
            helper.assertTrue(ledger.reserved("minecraft:bread") == 0, "Needs must not reserve bread");
            session.priorities().set(id, NeedKind.CONSTRUCTION, 400);
            output.messages.clear();
            helper.assertTrue(dispatcher.execute("aul village needs", console) == 1
                    && output.messages.contains("CONSTRUCTION construction/test/bread [приоритет 400] (minecraft:bread): нужно 4, на складе 4, не хватает 0"),
                    "Village priorities must apply: " + output.messages);

            // Источник вне территории получает ближайшее поселение того же измерения.
            output.messages.clear();
            helper.assertTrue(dispatcher.execute("aul village needs", console.withPosition(Vec3.atCenterOf(home.offset(200, 0, 0)))) == 1
                    && output.messages.getFirst().contains(id.value().toString()), "Nearest village must be used outside territory");
            helper.assertTrue(!dispatcher.getRoot().getChild("aul").getChild("village")
                    .canUse(console.withPermission(LevelBasedPermissionSet.MODERATOR)), "Needs require permission level 2");
        } finally {
            bootstrap.stop(server);
        }
        helper.assertTrue(bootstrap.economy(server).isEmpty(), "Stopping the session must drop in-memory reservations");
        helper.succeed();
    }

    private static ChestBlockEntity placeHalf(GameTestHelper helper, BlockPos pos, ChestType type) {
        var level = helper.getLevel();
        level.setBlock(pos, Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.EAST)
                .setValue(ChestBlock.TYPE, type), Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
        return (ChestBlockEntity) level.getBlockEntity(pos);
    }

    private static WarehousePlan plan(VillageId owner, String dimension, BlockPos origin) {
        var structure = "minecraft:village_plains";
        int chunkX = origin.getX() >> 4;
        int chunkZ = origin.getZ() >> 4;
        // План обязан содержать три площадки; сундуки стоят только в первой паре первой площадки.
        var sites = List.of(new WarehousePlanner.Site(origin.getX(), origin.getY(), origin.getZ(), 0, 0),
                new WarehousePlanner.Site(origin.getX() + 16, origin.getY(), origin.getZ(), 0, 1),
                new WarehousePlanner.Site(origin.getX(), origin.getY(), origin.getZ() + 32, 0, 2));
        return new WarehousePlan(WarehousePlan.keyId(dimension, structure, chunkX, chunkZ), dimension, structure,
                chunkX, chunkZ, 1, origin.getX(), origin.getY(), origin.getZ(),
                new WarehousePlanner.Result(sites, WarehousePlanner.Reason.READY, Map.of(), 3, 0, 0),
                List.of(WarehousePlan.Inspection.VERIFIED, WarehousePlan.Inspection.UNCHECKED, WarehousePlan.Inspection.UNCHECKED),
                Optional.of(owner.value()));
    }

    private static final class CapturedOutput implements CommandSource {
        private final List<String> messages = new ArrayList<>();

        @Override public void sendSystemMessage(Component component) { messages.add(component.getString()); }
        @Override public boolean acceptsSuccess() { return true; }
        @Override public boolean acceptsFailure() { return true; }
        @Override public boolean shouldInformAdmins() { return false; }
    }
}

package net.aulcolonies;

import com.mojang.brigadier.CommandDispatcher;
import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.command.AulCommands;
import net.aulcolonies.config.AulConfig;
import net.aulcolonies.construction.BlueprintLibrary;
import net.aulcolonies.construction.HousingRule;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.integration.fabric.ConstructionSites;
import net.aulcolonies.integration.fabric.SettlementContainers;
import net.aulcolonies.integration.fabric.VillageDevelopment;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageState;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.properties.BedPart;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * План развития на настоящем мире: правило жилья считает настоящих жителей и ванильные кровати (POI HOME),
 * без строителя ничего не начинает, с ним выбирает участок и начинает дом, при свободной кровати ждёт.
 */
public final class VillageDevelopmentGameTest {
    private static final String ARENA = "aul_colonies_test:worker_arena";
    private static final String COTTAGE = "aul_colonies:small_cottage";

    @GameTest(structure = ARENA, maxTicks = 60, skyAccess = true)
    public void housingRuleStartsCottageOnlyWithBuilderAndWithoutFreeBeds(GameTestHelper helper) {
        var level = helper.getLevel();
        var server = level.getServer();
        var bootstrap = new ModBootstrap(AulConfig.defaults(), "1.0", "1.21.11", ignored -> new ServerSession(AulConfig.defaults()));
        var dispatcher = new CommandDispatcher<CommandSourceStack>();
        AulCommands.register(dispatcher, bootstrap);
        var output = new CapturedOutput();
        for (int x = 0; x < 32; x++) for (int z = 0; z < 32; z++) {
            helper.setBlock(new BlockPos(x, 0, z), Blocks.STONE);
            helper.setBlock(new BlockPos(x, 1, z), Blocks.STONE);
        }
        var chestPos = new BlockPos(16, 2, 4);
        helper.setBlock(chestPos, Blocks.CHEST);
        var center = helper.absolutePos(new BlockPos(16, 2, 16));
        var console = server.createCommandSourceStack().withSource(output).withLevel(level).withPosition(center.getCenter());
        bootstrap.start(server);
        var stage = new AtomicReference<String>("start");
        var failure = new AtomicReference<Throwable>();
        var village = new Village(VillageId.create(), new VillageLocation(level.dimension().identifier().toString(),
                center.getX(), center.getY(), center.getZ()), 14, Set.of(), VillageState.ACTIVE, 0);
        var session = bootstrap.session(server).orElseThrow();
        var economy = bootstrap.economy(server).orElseThrow();
        var development = bootstrap.development(server).orElseThrow();
        session.villages().register(village);
        helper.assertTrue(SettlementContainers.register(level, village, session.warehouses(), helper.absolutePos(chestPos)).outcome().success(),
                "Chest must be registered");
        var chest = (ChestBlockEntity) level.getBlockEntity(helper.absolutePos(chestPos));
        var cottage = BlueprintLibrary.load(server.getResourceManager()).blueprints().get(COTTAGE);
        int slot = 0;
        for (var entry : cottage.materials().items().entrySet()) {
            var item = BuiltInRegistries.ITEM.getValue(Identifier.parse(entry.getKey()));
            for (int left = entry.getValue(); left > 0; left -= item.getDefaultMaxStackSize()) {
                chest.setItem(slot++, new ItemStack(item, Math.min(left, item.getDefaultMaxStackSize())));
            }
        }

        helper.runAtTickTime(1, () -> step(failure, () -> {
            var plan = development.evaluate(server, session, economy, village);
            helper.assertTrue(plan.decision() == HousingRule.Decision.NO_BUILDER && plan.input().territoryLoaded()
                    && plan.input().residents() == 0 && plan.input().beds() == 0, "Without a builder nothing starts: " + plan);
            helper.assertTrue(session.citizens().constructions().status(level, village.id()).isEmpty(), "No site without a builder");
            var builder = helper.spawn(EntityType.VILLAGER, new BlockPos(16, 2, 28));
            builder.setNoAi(true);
            CitizenRoles.set(builder, Profession.BUILDER);
            var bystander = helper.spawn(EntityType.VILLAGER, new BlockPos(18, 2, 28));
            bystander.setNoAi(true);
        }));
        helper.runAtTickTime(3, () -> step(failure, () -> {
            var plan = development.evaluate(server, session, economy, village);
            helper.assertTrue(plan.decision() == HousingRule.Decision.BUILD && plan.input().residents() == 2 && plan.input().beds() == 0
                    && plan.detail().contains("начата"), "Builder and no beds must start a cottage: " + plan);
            var status = session.citizens().constructions().status(level, village.id()).orElseThrow();
            helper.assertTrue(status.state() == ConstructionSites.State.ACTIVE && status.blueprint().equals(VillageDevelopment.BLUEPRINT),
                    "Housing site must be open: " + status);
            // R5: один дом даст 2 кровати при нехватке 3 — план развития пытается начать вторую стройку; при двух открытых ждёт.
            var again = development.evaluate(server, session, economy, village);
            helper.assertTrue(again.decision() == HousingRule.Decision.BUILD, "Second site under R5: " + again);
            var third = development.evaluate(server, session, economy, village);
            boolean twoSites = session.citizens().constructions().statuses(level, village.id()).size() == 2;
            helper.assertTrue(third.decision() == HousingRule.Decision.SITE_OPEN || !twoSites, "Two open sites wait: " + third);
            output.messages.clear();
            helper.assertTrue(execute(dispatcher, "aul village plan", console) == 1 && output.messages.getLast().contains("жителей 2, кроватей 0"),
                    "Plan command: " + output.messages);
            helper.assertTrue(session.citizens().constructions().cancel(village.id()).isPresent(), "Cancel the started site");
            // Три кровати на 2 жителя: свободная кровать есть, дом не нужен.
            for (int x : List.of(12, 14, 20)) {
                var foot = helper.absolutePos(new BlockPos(x, 2, 22));
                level.setBlockAndUpdate(foot, Blocks.RED_BED.defaultBlockState().setValue(BedBlock.FACING, Direction.SOUTH).setValue(BedBlock.PART, BedPart.FOOT));
                level.setBlockAndUpdate(foot.south(), Blocks.RED_BED.defaultBlockState().setValue(BedBlock.FACING, Direction.SOUTH).setValue(BedBlock.PART, BedPart.HEAD));
            }
        }));
        helper.runAtTickTime(6, () -> step(failure, () -> {
            var plan = development.evaluate(server, session, economy, village);
            helper.assertTrue(plan.decision() == HousingRule.Decision.ENOUGH_BEDS && plan.input().beds() == 3 && plan.input().freeBeds() == 1,
                    "A free bed means no new house: " + plan);
            helper.assertTrue(session.citizens().constructions().status(level, village.id()).orElseThrow().state() == ConstructionSites.State.CANCELLED,
                    "No new site with a free bed");
            stage.set("done");
        }));
        helper.runAtTickTime(8, () -> {
            bootstrap.stop(server);
            if (failure.get() != null) helper.fail("Scenario failed: " + failure.get());
            helper.assertTrue(stage.get().equals("done"), "Scenario did not finish: " + stage.get());
            helper.succeed();
        });
    }

    private static int execute(CommandDispatcher<CommandSourceStack> dispatcher, String command, CommandSourceStack source) {
        try { return dispatcher.execute(command, source); }
        catch (com.mojang.brigadier.exceptions.CommandSyntaxException e) { throw new AssertionError(command, e); }
    }

    private static void step(AtomicReference<Throwable> failure, Runnable body) {
        if (failure.get() != null) return;
        try { body.run(); } catch (Throwable e) { failure.set(e); }
    }

    private static final class CapturedOutput implements CommandSource {
        private final List<String> messages = new ArrayList<>();
        @Override public void sendSystemMessage(Component message) { messages.add(message.getString()); }
        @Override public boolean acceptsSuccess() { return true; }
        @Override public boolean acceptsFailure() { return true; }
        @Override public boolean shouldInformAdmins() { return false; }
    }
}

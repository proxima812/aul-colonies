package net.aulcolonies;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.config.AulConfig;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageState;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.ConversionParams;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.entity.EntityTypeTest;

import java.util.List;
import java.util.Set;

/** Приёмка ролей: команда, имя из бирки, единственный тег и отсутствие брошенных тегов. */
public final class RoleTagGameTest {
    private static final String ARENA = "aul_colonies_test:worker_arena";
    private static final String NAME = "Боб Лесной";

    @GameTest(structure = ARENA, maxTicks = 40)
    public void commandRoleChangesKeepNameTagAndOneLabel(GameTestHelper helper) {
        floor(helper);
        var villager = spawn(helper, 2, 3);
        applyNameTag(helper, villager);
        // Многократная смена по кругу всех ролей и повтор той же роли.
        for (int round = 0; round < 3; round++) {
            for (var profession : Profession.values()) {
                helper.assertTrue(run(helper, "aul citizen role " + villager.getUUID() + " " + profession.id()) == 1,
                        "Command must assign " + profession);
                assertLabel(helper, villager, profession);
            }
        }
        helper.assertTrue(run(helper, "aul citizen role " + villager.getUUID() + " lumberjack") == 1, "Final role");
        helper.assertTrue(run(helper, "aul citizen role " + villager.getUUID() + " lumberjack") == 1, "Same role again");
        assertLabel(helper, villager, Profession.LUMBERJACK);

        // Неизвестная роль и переведённое название вместо ID отклоняются без изменений.
        helper.assertTrue(run(helper, "aul citizen role " + villager.getUUID() + " wizard") == 0, "Unknown role must fail");
        helper.assertTrue(run(helper, "aul citizen role " + villager.getUUID() + " Lumberjack") == 0, "Name instead of ID must fail");
        assertLabel(helper, villager, Profession.LUMBERJACK);

        // Без прав уровня 2 команда недоступна.
        boolean denied = false;
        try {
            helper.getLevel().getServer().getCommands().getDispatcher().execute("aul citizen role " + villager.getUUID() + " farmer",
                    source(helper).withPermission(PermissionSet.NO_PERMISSIONS));
        } catch (CommandSyntaxException expected) {
            denied = true;
        }
        helper.assertTrue(denied, "Unprivileged source must not change roles");
        assertLabel(helper, villager, Profession.LUMBERJACK);

        // Детёныш и не-житель не получают роль и тег.
        var baby = spawn(helper, 4, 3);
        baby.setAge(-24000);
        var pig = helper.spawn(EntityType.PIG, arenaPos(5, 1, 3));
        helper.assertTrue(run(helper, "aul citizen role " + baby.getUUID() + " farmer") == 0, "Baby must be rejected");
        helper.assertTrue(run(helper, "aul citizen role " + pig.getUUID() + " farmer") == 0, "Pig must be rejected");
        helper.assertTrue(CitizenRoles.get(baby).isEmpty() && baby.getPassengers().isEmpty(), "Baby must stay without label");
        helper.assertTrue(CitizenRoles.get(pig).isEmpty() && pig.getPassengers().isEmpty(), "Pig must stay without label");
        helper.assertTrue(markers(helper) == 1, "Only one label may exist in the arena, got " + markers(helper));
        helper.succeed();
    }

    @GameTest(structure = ARENA, maxTicks = 300)
    public void automaticScanKeepsNameRespectsCommandRoleAndRepairsLabel(GameTestHelper helper) {
        floor(helper);
        var villager = spawn(helper, 2, 3);
        applyNameTag(helper, villager);
        var session = session(helper);
        var server = helper.getLevel().getServer();
        for (int tick = 1; tick <= 280; tick++) {
            int now = tick;
            helper.runAtTickTime(tick, () -> {
                session.citizens().tick(server);
                if (now == 60) {
                    assertLabel(helper, villager, Profession.LUMBERJACK);
                    helper.assertTrue(session.citizens().workers() == 1, "Automatic lumberjack must be registered");
                    helper.assertTrue(run(helper, "aul citizen role " + villager.getUUID() + " builder") == 1, "Command role");
                }
                if (now == 140) {
                    // Тег, потерявший связь с жителем, удаляется, а житель получает новый тег.
                    assertLabel(helper, villager, Profession.BUILDER);
                    villager.getPassengers().getFirst().stopRiding();
                }
            });
        }
        helper.runAtTickTime(285, () -> {
            assertLabel(helper, villager, Profession.BUILDER);
            // Лесоруб снят, вместо него зарегистрирован строитель; без стройки он простаивает.
            helper.assertTrue(session.citizens().workers() == 1
                            && session.citizens().jobStage(villager.getUUID()).orElse("").equals("IDLE"),
                    "Old lumberjack must be released and an idle builder registered: " + session.citizens().jobStage(villager.getUUID()));
            helper.succeed();
        });
    }

    @GameTest(structure = ARENA, maxTicks = 120)
    public void renamedVillagerOutsideVillageUpdatesLabel(GameTestHelper helper) {
        floor(helper);
        // Настоящая сессия мода: тег отслеживается через ENTITY_LOAD без поселения рядом.
        helper.assertTrue(AulColoniesMod.bootstrap().session(helper.getLevel().getServer()).isPresent(), "Mod session must run");
        var villager = spawn(helper, 2, 3);
        helper.assertTrue(run(helper, "aul citizen role " + villager.getUUID() + " farmer") == 1, "Command role");
        assertLabel(helper, villager, Profession.FARMER, null);
        applyNameTag(helper, villager);
        helper.runAtTickTime(60, () -> {
            assertLabel(helper, villager, Profession.FARMER, NAME);
            villager.setCustomName(null);
        });
        helper.runAtTickTime(110, () -> {
            assertLabel(helper, villager, Profession.FARMER, null);
            helper.succeed();
        });
    }

    @GameTest(structure = ARENA, maxTicks = 60)
    public void labelDoesNotOutliveDeadVillager(GameTestHelper helper) {
        floor(helper);
        var villager = spawn(helper, 2, 3);
        applyNameTag(helper, villager);
        helper.assertTrue(run(helper, "aul citizen role " + villager.getUUID() + " farmer") == 1, "Command role");
        helper.assertTrue(run(helper, "kill " + villager.getUUID()) == 1, "Kill command");
        helper.runAtTickTime(40, () -> {
            helper.assertTrue(!villager.isAlive(), "Villager must be dead");
            helper.assertTrue(markers(helper) == 0, "Label must be removed with the villager, got " + markers(helper));
            helper.succeed();
        });
    }

    @GameTest(structure = ARENA, maxTicks = 40)
    public void labelDoesNotMoveToConvertedMob(GameTestHelper helper) {
        floor(helper);
        // Без поселения: здесь нет периодической очистки, тег должен исчезнуть сразу при конверсии.
        var witchSource = spawn(helper, 2, 3);
        var zombieSource = spawn(helper, 5, 3);
        helper.assertTrue(run(helper, "aul citizen role " + witchSource.getUUID() + " lumberjack") == 1, "Role");
        helper.assertTrue(run(helper, "aul citizen role " + zombieSource.getUUID() + " farmer") == 1, "Role");
        // Те же преобразования, что делают удар молнии и убийство зомби.
        Mob witch = witchSource.convertTo(EntityType.WITCH, ConversionParams.single(witchSource, false, false), mob -> {});
        Mob zombie = zombieSource.convertTo(EntityType.ZOMBIE_VILLAGER, ConversionParams.single(zombieSource, true, true), mob -> {});
        helper.assertTrue(witch != null && zombie != null, "Conversions must happen");
        helper.runAtTickTime(5, () -> {
            for (Mob converted : List.of(witch, zombie)) {
                helper.assertTrue(converted.getPassengers().stream().noneMatch(RoleTagGameTest::isMarker),
                        converted.getType() + " must not carry a citizen role label");
            }
            helper.assertTrue(markers(helper) == 0, "Converted villagers must leave no labels, got " + markers(helper));
            helper.succeed();
        });
    }

    static void assertLabel(GameTestHelper helper, Villager villager, Profession expected) {
        assertLabel(helper, villager, expected, villager.hasCustomName() ? NAME : null);
    }

    static void assertLabel(GameTestHelper helper, Villager villager, Profession expected, String expectedName) {
        helper.assertTrue(CitizenRoles.get(villager).orElse(null) == expected, "Expected role " + expected + ", got " + CitizenRoles.get(villager));
        long roleTags = villager.getTags().stream().filter(tag -> tag.startsWith(CitizenRoles.ROLE_TAG_PREFIX)).count();
        helper.assertTrue(roleTags == 1, "Exactly one stored role ID expected, got " + villager.getTags());
        helper.assertTrue(villager.getTags().contains(CitizenRoles.ROLE_TAG_PREFIX + expected.id()), "Role ID must be stored, not a translation");
        var labels = villager.getPassengers().stream().filter(RoleTagGameTest::isMarker).toList();
        helper.assertTrue(labels.size() == 1 && villager.getPassengers().size() == 1,
                "Exactly one label passenger expected, got " + villager.getPassengers());
        helper.assertTrue(markers(helper) == 1, "No leaked labels expected, got " + markers(helper));
        var text = ((Display.TextDisplay) labels.getFirst()).getText();
        // У именованного жителя роль — последняя часть после копии имени.
        var role = villager.hasCustomName() ? text.getSiblings().getLast() : text;
        helper.assertTrue(containsKey(role, expected.translationKey()), "Label must be translatable " + expected.translationKey() + ": " + text);
        var color = role.getStyle().getColor();
        helper.assertTrue(color != null && color.getValue() == expected.color(), "Label color must come from the role: " + color);
        helper.assertTrue(role.getString().equals("[" + expected.englishName() + "]"), "Server fallback text: " + role.getString());
        if (expectedName == null) {
            helper.assertTrue(!villager.hasCustomName() && text.getString().equals(role.getString()), "Unnamed label has only the role: " + text.getString());
        } else {
            helper.assertTrue(villager.hasCustomName() && expectedName.equals(villager.getCustomName().getString()),
                    "Custom name must be kept: " + villager.getCustomName());
            // Клиент скрывает имя жителя с пассажиром, поэтому имя обязано быть первой строкой тега.
            helper.assertTrue(text.getString().equals(expectedName + "\n" + role.getString()), "Label must show the name: " + text.getString());
        }
    }

    private static boolean containsKey(Component component, String key) {
        if (component.getContents() instanceof TranslatableContents translatable && translatable.getKey().equals(key)) return true;
        return component.getSiblings().stream().anyMatch(sibling -> containsKey(sibling, key));
    }

    static boolean isMarker(Entity entity) {
        return entity instanceof Display.TextDisplay && entity.getTags().contains(CitizenRoles.DISPLAY_MARKER);
    }

    private static int markers(GameTestHelper helper) {
        return helper.getLevel().getEntities(EntityTypeTest.forClass(Display.TextDisplay.class), helper.getBounds().inflate(1),
                RoleTagGameTest::isMarker).size();
    }

    private static void applyNameTag(GameTestHelper helper, Villager villager) {
        var player = helper.makeMockPlayer(GameType.SURVIVAL);
        var tag = new ItemStack(Items.NAME_TAG);
        tag.set(DataComponents.CUSTOM_NAME, Component.literal(NAME));
        player.setItemInHand(InteractionHand.MAIN_HAND, tag);
        tag.interactLivingEntity(player, villager, InteractionHand.MAIN_HAND);
        helper.assertTrue(villager.hasCustomName() && NAME.equals(villager.getCustomName().getString()), "Name tag must name the villager");
    }

    private static Villager spawn(GameTestHelper helper, int x, int z) {
        var villager = helper.spawn(EntityType.VILLAGER, arenaPos(x, 1, z));
        villager.setNoAi(true);
        return villager;
    }

    private static int run(GameTestHelper helper, String command) {
        try {
            return helper.getLevel().getServer().getCommands().getDispatcher().execute(command, source(helper));
        } catch (CommandSyntaxException e) {
            throw new AssertionError("Command failed to parse: " + command, e);
        }
    }

    private static net.minecraft.commands.CommandSourceStack source(GameTestHelper helper) {
        return helper.getLevel().getServer().createCommandSourceStack().withSuppressedOutput();
    }

    private static void floor(GameTestHelper helper) {
        for (int x = 0; x < 8; x++) {
            for (int z = 0; z < 8; z++) helper.setBlock(arenaPos(x, 0, z), Blocks.STONE);
        }
    }

    private static ServerSession session(GameTestHelper helper) {
        var defaults = AulConfig.defaults();
        var session = new ServerSession(new AulConfig(1, defaults.general(), defaults.villages(),
                new AulConfig.Citizens(true, 4, 1, 0), defaults.economy(), defaults.construction()));
        var center = helper.absolutePos(arenaPos(2, 1, 3));
        session.villages().register(new Village(VillageId.create(), new VillageLocation(helper.getLevel().dimension().identifier().toString(),
                center.getX(), center.getY(), center.getZ()), 9, Set.of(), VillageState.ACTIVE, 0));
        return session;
    }

    private static BlockPos arenaPos(int x, int y, int z) {
        return new BlockPos(20 + x, y, 20 + z);
    }
}

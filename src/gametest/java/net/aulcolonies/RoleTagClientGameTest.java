package net.aulcolonies;

import net.aulcolonies.citizen.Profession;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.world.TestWorldSave;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.block.Blocks;

import java.util.ArrayList;
import java.util.Map;
import java.util.TreeMap;

/**
 * Настоящий клиент: один и тот же серверный тег читается на английском и русском языке клиента.
 * Русский включается до повторного входа в мир: клиентский кэш TextDisplay не перерисовывается
 * при смене языка внутри открытого мира (см. VILLAGE_CORE_RUNTIME_REPORT.md).
 */
public final class RoleTagClientGameTest implements FabricClientGameTest {
    private static final String NAME = "Боб Лесной";

    @Override
    public void runTest(ClientGameTestContext context) {
        TestWorldSave save;
        try (var world = context.worldBuilder().create()) {
            world.getServer().runOnServer(server -> {
                var level = server.overworld();
                var player = server.getPlayerList().getPlayers().getFirst();
                int floor = player.blockPosition().getY() - 1;
                for (int x = -3; x <= 3; x++) {
                    for (int z = 2; z <= 6; z++) level.setBlockAndUpdate(new BlockPos(x, floor, z), Blocks.STONE.defaultBlockState());
                }
                var operator = player.createCommandSourceStack().withPermission(PermissionSet.ALL_PERMISSIONS).withSuppressedOutput();
                spawn(server, level, -1.5, floor + 1, 4.5, true, "lumberjack", operator);
                spawn(server, level, 1.5, floor + 1, 4.5, false, "farmer", operator);
                player.setNoGravity(true);
                player.connection.teleport(0.5, floor + 1.5, 0.5, 0, 10);
            });
            // Без hideGui клиент рисует и имя из бирки, иначе наложение имени и тега не видно.
            context.runOnClient(client -> client.options.hideGui = false);
            switchLanguage(context, "en_us");
            world.getClientWorld().waitForChunksRender();
            context.waitFor(client -> labels(client).size() == 2);
            verifyLanguage(context, "en_us", Map.of("[Lumberjack]", Profession.LUMBERJACK, "[Farmer]", Profession.FARMER));
            save = world.getWorldSave();
        }
        // Второй клиентский язык: игрок входит в тот же сохранённый мир уже с ru_ru.
        try {
            switchLanguage(context, "ru_ru");
            try (var reopened = save.open()) {
                reopened.getClientWorld().waitForChunksRender();
                context.waitFor(client -> labels(client).size() == 2);
                verifyLanguage(context, "ru_ru", Map.of("[Лесоруб]", Profession.LUMBERJACK, "[Фермер]", Profession.FARMER));
            }
        } finally {
            switchLanguage(context, "en_us");
        }
    }

    private static void spawn(net.minecraft.server.MinecraftServer server, net.minecraft.server.level.ServerLevel level,
                              double x, int y, double z, boolean named, String role,
                              net.minecraft.commands.CommandSourceStack operator) {
        var villager = EntityType.VILLAGER.create(level, EntitySpawnReason.COMMAND);
        villager.snapTo(x, y, z, 180, 0);
        villager.setYBodyRot(180);
        villager.setYHeadRot(180);
        villager.setNoAi(true);
        if (named) {
            villager.setCustomName(Component.literal(NAME));
            villager.setCustomNameVisible(true);
        }
        require(level.addFreshEntity(villager), "Villager must spawn");
        try {
            require(server.getCommands().getDispatcher().execute("aul citizen role " + villager.getUUID() + " " + role, operator) == 1,
                    "Role command must succeed");
        } catch (com.mojang.brigadier.exceptions.CommandSyntaxException e) {
            throw new AssertionError("Role command must parse", e);
        }
    }

    private static void verifyLanguage(ClientGameTestContext context, String language, Map<String, Profession> expected) {
        var seen = context.computeOnClient(client -> {
            var result = new TreeMap<String, Integer>();
            for (var label : labels(client)) {
                var text = label.getText();
                var vehicle = (Villager) label.getVehicle();
                var role = vehicle.hasCustomName() ? text.getSiblings().getLast() : text;
                var color = role.getStyle().getColor();
                result.put(role.getString(), color == null ? -1 : color.getValue());
                if (vehicle.hasCustomName()) {
                    require(vehicle.getCustomName().getString().equals(NAME), "Client must see the original custom name");
                    require(text.getString().equals(NAME + "\n" + expectedFor(expected, Profession.LUMBERJACK)),
                            "Named lumberjack label must show the name above the role: " + text.getString());
                }
            }
            return result;
        });
        var wanted = new TreeMap<String, Integer>();
        expected.forEach((text, profession) -> wanted.put(text, profession.color()));
        require(seen.equals(wanted), "Client " + language + " expected " + wanted + ", saw " + seen);
        context.waitTicks(10);
        context.takeScreenshot("role-tags-" + language);
    }

    private static String expectedFor(Map<String, Profession> expected, Profession profession) {
        return expected.entrySet().stream().filter(entry -> entry.getValue() == profession).findFirst().orElseThrow().getKey();
    }

    private static void switchLanguage(ClientGameTestContext context, String language) {
        var reload = context.computeOnClient(client -> {
            client.options.languageCode = language;
            client.getLanguageManager().setSelected(language);
            return client.reloadResourcePacks();
        });
        context.waitFor(client -> reload.isDone() && client.getOverlay() == null);
        require(context.computeOnClient(client -> client.getLanguageManager().getSelected()).equals(language), "Language must switch");
    }

    private static java.util.List<Display.TextDisplay> labels(Minecraft client) {
        var labels = new ArrayList<Display.TextDisplay>();
        if (client.level == null) return labels;
        for (var entity : client.level.entitiesForRendering()) {
            if (entity instanceof Display.TextDisplay display && display.getVehicle() instanceof Villager) labels.add(display);
        }
        return labels;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}

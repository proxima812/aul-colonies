package net.aulcolonies;

import net.aulcolonies.construction.BlueprintLibrary;
import net.aulcolonies.construction.BlueprintPlacer;
import net.aulcolonies.construction.BlueprintTransform;
import net.aulcolonies.core.ModConstants;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.commands.CommandSource;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.Blocks;

import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Чертёж из структурного блока ({@code StructureBlueprints}, {@code /aul blueprint import}): дом {@code small_cottage}
 * поставлен в мир и снят в структуру тем же {@code StructureTemplate.fillFromWorld}, что у структурного блока. Команда
 * пишет чертёж в папку чертежей сервера, библиотека загружает его: те же размеры, материалы и кровати, что у исходного.
 * Отказы: неизвестная структура — «не найдена»; структура с водой — «не подходит для чертежа»; файл не появляется.
 * Созданные структуры и файлы удаляются в конце.
 */
public final class BlueprintImportGameTest {
    private static final String COTTAGE = "aul_colonies:small_cottage";

    @GameTest(structure = ColonyArena.COLONY, maxTicks = 40)
    public void importedStructureBecomesTheSameBlueprintAndBadStructuresAreRefused(GameTestHelper helper) {
        var level = helper.getLevel();
        var server = level.getServer();
        helper.runAtTickTime(5, () -> ColonyArena.checked(helper, () -> {
            var directory = BlueprintLibrary.serverDirectory();
            helper.assertTrue(directory.isPresent(), "The server blueprint folder is set");
            var suffix = UUID.randomUUID().toString().substring(0, 8);
            var hut = Identifier.parse("aul_colonies_test:hut_" + suffix);
            var wet = Identifier.parse("aul_colonies_test:wet_" + suffix);
            var hutFile = directory.get().resolve("aul_colonies_test").resolve("hut_" + suffix + ".json");
            var wetFile = directory.get().resolve("aul_colonies_test").resolve("wet_" + suffix + ".json");
            var manager = server.getStructureManager();
            try {
                var original = BlueprintLibrary.load(server.getResourceManager()).blueprints().get(COTTAGE);
                helper.assertTrue(original != null, "The cottage blueprint is loaded");
                var origin = helper.absolutePos(new BlockPos(20, ColonyArena.GROUND, 20));
                BlueprintPlacer.place(level, origin, original, BlueprintTransform.IDENTITY);
                var size = new Vec3i(original.blueprint().sizeX(), original.blueprint().sizeY(), original.blueprint().sizeZ());
                var template = manager.getOrCreate(hut);
                template.fillFromWorld(level, origin, size, false, List.of(Blocks.STRUCTURE_VOID));

                var reply = command(server, "aul blueprint import " + hut);
                helper.assertTrue(reply.result() == 1 && Files.isRegularFile(hutFile), "Import succeeds and writes the file: " + reply + ", file " + hutFile);
                var imported = BlueprintLibrary.load(server.getResourceManager()).blueprints().get(hut.toString());
                helper.assertTrue(imported != null, "The library loads the imported blueprint: " + reply);
                helper.assertTrue(imported.blueprint().sizeX() == size.getX() && imported.blueprint().sizeY() == size.getY() && imported.blueprint().sizeZ() == size.getZ(),
                        "Same size: " + imported.blueprint().sizeX() + "×" + imported.blueprint().sizeY() + "×" + imported.blueprint().sizeZ());
                helper.assertTrue(imported.materials().equals(original.materials()), "Same materials: " + imported.materials() + " vs " + original.materials());
                helper.assertTrue(reply.lines().stream().anyMatch(line -> line.contains(hut.toString())), "The reply names the blueprint: " + reply);

                var unknown = command(server, "aul blueprint import aul_colonies_test:missing_" + suffix);
                helper.assertTrue(unknown.result() == 0 && unknown.lines().stream().anyMatch(line -> line.contains("не найдена")), "Unknown structure: " + unknown);

                helper.setBlock(new BlockPos(5, ColonyArena.GROUND, 5), Blocks.STONE);
                helper.setBlock(new BlockPos(6, ColonyArena.GROUND, 5), Blocks.WATER);
                var water = manager.getOrCreate(wet);
                water.fillFromWorld(level, helper.absolutePos(new BlockPos(5, ColonyArena.GROUND, 5)), new Vec3i(2, 1, 1), false, List.of(Blocks.STRUCTURE_VOID));
                var refused = command(server, "aul blueprint import " + wet);
                helper.assertTrue(refused.result() == 0 && refused.lines().stream().anyMatch(line -> line.contains("не подходит для чертежа"))
                        && !Files.exists(wetFile), "A structure with water is refused and not written: " + refused);
                ModConstants.LOGGER.info("[AUL Colonies test] Blueprint import: '{}'; unknown '{}'; water '{}'", reply.lines(), unknown.lines(), refused.lines());
            } finally {
                manager.remove(hut);
                manager.remove(wet);
                try {
                    Files.deleteIfExists(hutFile);
                    Files.deleteIfExists(wetFile);
                } catch (IOException e) {
                    ModConstants.LOGGER.warn("[AUL Colonies test] Could not delete imported blueprint files", e);
                }
                BlueprintLibrary.invalidate();
            }
            helper.succeed();
        }));
    }

    private record Reply(int result, List<String> lines) {}

    /** Команда от консоли сервера (уровень 4) с перехватом ответа. */
    private static Reply command(net.minecraft.server.MinecraftServer server, String command) {
        var lines = new ArrayList<String>();
        var capture = new CommandSource() {
            @Override public void sendSystemMessage(Component message) { lines.add(message.getString()); }
            @Override public boolean acceptsSuccess() { return true; }
            @Override public boolean acceptsFailure() { return true; }
            @Override public boolean shouldInformAdmins() { return false; }
        };
        int result;
        try {
            result = server.getCommands().getDispatcher().execute(command, server.createCommandSourceStack().withSource(capture));
        } catch (com.mojang.brigadier.exceptions.CommandSyntaxException e) {
            lines.add("syntax: " + e.getMessage());
            result = -1;
        }
        return new Reply(result, lines);
    }
}

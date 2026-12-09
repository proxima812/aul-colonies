package net.aulcolonies.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.aulcolonies.construction.BlueprintFormatException;
import net.aulcolonies.construction.BlueprintLibrary;
import net.aulcolonies.integration.fabric.StructureBlueprints;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.IdentifierArgument;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.permissions.Permissions;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;

/**
 * {@code /aul blueprint list} — чертежи библиотеки (датапаки и папка сервера) и ошибки разбора;
 * {@code /aul blueprint import <структура> [чертёж]} — структура структурного блока (сохранённая в мире или из датапака)
 * превращается в чертёж и пишется в {@code config/aul_colonies/blueprints/<namespace>/<путь>.json}. Уровень 2.
 */
final class BlueprintCommands {
    private BlueprintCommands() {}

    static LiteralArgumentBuilder<CommandSourceStack> node() {
        return Commands.literal("blueprint")
                .requires(source -> source.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER))
                .then(Commands.literal("list").executes(context -> list(context.getSource())))
                .then(Commands.literal("import").then(Commands.argument("structure", IdentifierArgument.id())
                        .executes(context -> importStructure(context.getSource(), IdentifierArgument.getId(context, "structure"), null))
                        .then(Commands.argument("blueprint", IdentifierArgument.id())
                                .executes(context -> importStructure(context.getSource(), IdentifierArgument.getId(context, "structure"),
                                        IdentifierArgument.getId(context, "blueprint"))))));
    }

    private static int list(CommandSourceStack source) {
        var library = BlueprintLibrary.load(source.getServer().getResourceManager());
        source.sendSuccess(() -> Component.literal("AUL Colonies: чертежей " + library.blueprints().size() + ", ошибок " + library.errors().size()
                + BlueprintLibrary.serverDirectory().map(dir -> " | папка сервера: " + dir).orElse("")), false);
        for (var line : StructureBlueprints.describe(library.blueprints())) source.sendSuccess(() -> Component.literal(line), false);
        library.errors().forEach((id, error) -> source.sendSuccess(() -> Component.literal("ошибка " + id + ": " + error), false));
        return Command.SINGLE_SUCCESS;
    }

    private static int importStructure(CommandSourceStack source, Identifier structure, Identifier target) {
        var id = target == null ? structure : target;
        var directory = BlueprintLibrary.serverDirectory();
        if (directory.isEmpty()) {
            source.sendFailure(Component.literal("AUL Colonies: папка чертежей сервера не задана."));
            return 0;
        }
        var template = source.getServer().getStructureManager().get(structure);
        if (template.isEmpty()) {
            source.sendFailure(Component.literal("AUL Colonies: структура " + structure + " не найдена (сохраните её структурным блоком)."));
            return 0;
        }
        String json;
        try {
            json = StructureBlueprints.toJson(template.get(), "imported from structure " + structure);
            var resolved = StructureBlueprints.validate(id.toString(), json);
            // Блоки без предмета (вода, лава, огонь) строитель не поставит: стройка по такому чертежу не начнётся.
            if (!resolved.materials().unobtainable().isEmpty()) {
                throw new BlueprintFormatException("блоки без предмета " + resolved.materials().unobtainable() + " — строитель их не поставит");
            }
        } catch (BlueprintFormatException exception) {
            source.sendFailure(Component.literal("AUL Colonies: структура не подходит для чертежа: " + exception.getMessage()));
            return 0;
        }
        var root = directory.get().toAbsolutePath().normalize();
        var file = root.resolve(id.getNamespace()).resolve(id.getPath() + ".json").normalize();
        if (!file.startsWith(root) || id.getPath().contains("..")) {
            source.sendFailure(Component.literal("AUL Colonies: недопустимый ID чертежа " + id + "."));
            return 0;
        }
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, json, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        } catch (IOException exception) {
            source.sendFailure(Component.literal("AUL Colonies: не удалось записать " + file + ": " + exception.getMessage()));
            return 0;
        }
        BlueprintLibrary.invalidate();
        var library = BlueprintLibrary.load(source.getServer().getResourceManager());
        var loaded = library.blueprints().get(id.toString());
        String note = loaded == null ? "не загружен: " + library.errors().getOrDefault(id.toString(), "ID занят чертежом датапака")
                : String.join("", StructureBlueprints.describe(java.util.Map.of(id.toString(), loaded)));
        source.sendSuccess(() -> Component.literal("AUL Colonies: чертёж сохранён в " + file + " | " + note), true);
        return Command.SINGLE_SUCCESS;
    }
}

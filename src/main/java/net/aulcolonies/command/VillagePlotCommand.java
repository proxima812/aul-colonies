package net.aulcolonies.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.aulcolonies.construction.BlueprintLibrary;
import net.aulcolonies.construction.PlotPlanner;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.integration.fabric.VillagePlots;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageLocation;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.commands.arguments.IdentifierArgument;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.Mth;

import java.util.Comparator;
import java.util.stream.Collectors;

/** {@code /aul village plot [чертёж]}: выбор и объяснение участка под чертёж; блоки не ставятся, выбор не сохраняется. Открытые стройки — запреты. */
final class VillagePlotCommand {
    static final String DEFAULT_BLUEPRINT = "aul_colonies:small_cottage";

    private VillagePlotCommand() {}

    static LiteralArgumentBuilder<CommandSourceStack> node(ModBootstrap bootstrap) {
        return Commands.literal("plot")
                .executes(context -> run(context.getSource(), bootstrap, DEFAULT_BLUEPRINT))
                .then(Commands.argument("blueprint", IdentifierArgument.id())
                        .suggests((context, builder) -> SharedSuggestionProvider.suggest(
                                BlueprintLibrary.load(context.getSource().getServer().getResourceManager()).blueprints().keySet(), builder))
                        .executes(context -> run(context.getSource(), bootstrap, IdentifierArgument.getId(context, "blueprint").toString())));
    }

    private static int run(CommandSourceStack source, ModBootstrap bootstrap, String id) {
        var session = bootstrap.session(source.getServer());
        if (session.isEmpty()) { source.sendFailure(Component.literal("AUL Colonies: серверная сессия ещё не запущена.")); return 0; }
        var active = session.orElseThrow();
        if (!active.villages().writable() || !active.warehouses().writable()) {
            source.sendFailure(Component.literal("AUL Colonies: реестр недоступен — защитный режим сохранений; см. /aul status."));
            return 0;
        }
        var library = BlueprintLibrary.load(source.getServer().getResourceManager());
        var blueprint = library.blueprints().get(id);
        if (blueprint == null) {
            var error = library.errors().get(id);
            source.sendFailure(Component.literal("AUL Colonies: чертёж " + id + (error == null ? " не найден; доступны: "
                    + String.join(", ", library.blueprints().keySet()) : " не загружен: " + error)));
            return 0;
        }
        var found = locate(source, active);
        if (found.isEmpty()) { source.sendFailure(Component.literal("AUL Colonies: в этом измерении нет зарегистрированных поселений.")); return 0; }
        var village = found.orElseThrow();
        var level = source.getServer().getLevel(ResourceKey.create(Registries.DIMENSION, Identifier.parse(village.center().dimension())));
        if (level == null) { source.sendFailure(Component.literal("AUL Colonies: измерение поселения недоступно.")); return 0; }
        var center = village.center();
        var surveyed = VillagePlots.survey(level, center.x(), center.z(), village.radius(), active.warehouses())
                .with(active.citizens().constructions().openAreas(center.dimension()));
        var selection = VillagePlots.select(level, blueprint, center.x(), center.z(), village.radius(), surveyed, PlotPlanner.Settings.DEFAULT);
        var result = selection.result();
        var survey = selection.survey();
        String stats = " | кандидатов=" + result.candidates() + ", колонн=" + result.columns() + ", SiteCheck=" + result.siteChecks()
                + " | структур=" + survey.structureStarts() + " (недоступных стартов " + survey.unknownStarts() + ")"
                + ", запретов=" + survey.forbidden().size() + ", чанков загружено/нет=" + survey.loadedChunks() + "/" + survey.unloadedChunks();
        if (result.plot().isEmpty()) {
            source.sendFailure(Component.literal("AUL Colonies: участок для " + id + " в поселении " + village.id().value()
                    + " не найден" + (result.exhausted() ? " (бюджет исчерпан)" : "") + "; отказы: " + reasons(result) + stats));
            return 0;
        }
        var plot = result.plot().orElseThrow();
        var report = selection.report().orElseThrow();
        var entrance = plot.entrance().map(cell -> cell.x() + " " + cell.y() + " " + cell.z()).orElse("неизвестен");
        String road = plot.roadSteps() >= 0 ? "улица в " + plot.roadSteps() + " бл. по прямой от входа"
                : result.roadsKnown() ? "запасной вариант: прохода к улице по прямой в пределах "
                + PlotPlanner.Settings.DEFAULT.roadReach() + " бл. нет" : "дорог в загруженной территории не найдено";
        source.sendSuccess(() -> Component.literal("AUL Colonies: участок для " + id + " в поселении " + village.id().value()
                + ": " + plot.x() + " " + plot.y() + " " + plot.z() + " (северо-западный нижний угол), поворот " + plot.transform().turns() * 90
                + "°, отражение " + (plot.transform().mirror() ? "да" : "нет") + ", размер " + plot.sizeX() + "x" + plot.sizeY() + "x" + plot.sizeZ()
                + " | вход " + entrance + ", " + road + " | перепад " + plot.heightDelta()
                + ", до центра " + Math.round(Math.sqrt(plot.distanceSquared())) + " бл., расчистить блоков " + report.obstructions().size()
                + " | отклонено: " + reasons(result) + stats + " | выбор не сохраняется; начать стройку здесь: /aul build auto"), false);
        return Command.SINGLE_SUCCESS;
    }

    /** Поселение, где стоит источник команды, иначе ближайшее в его измерении. */
    static java.util.Optional<Village> locate(CommandSourceStack source, net.aulcolonies.core.ServerSession session) {
        var dimension = source.getLevel().dimension().identifier().toString();
        var position = source.getPosition();
        var point = new VillageLocation(dimension, Mth.floor(position.x), Mth.floor(position.y), Mth.floor(position.z));
        return session.villages().findContaining(point).or(() -> session.villages().villages().stream()
                .filter(village -> village.center().dimension().equals(dimension))
                .min(Comparator.comparingLong((Village village) -> distanceSquared(village.center(), point))
                        .thenComparing(village -> village.id().value())));
    }

    static String reasons(PlotPlanner.Result result) {
        if (result.rejections().isEmpty()) return "нет";
        return result.rejections().entrySet().stream().sorted(java.util.Map.Entry.comparingByKey())
                .map(entry -> entry.getKey() + "=" + entry.getValue()).collect(Collectors.joining(", "));
    }

    private static long distanceSquared(VillageLocation center, VillageLocation point) {
        long dx = (long) center.x() - point.x(), dz = (long) center.z() - point.z();
        if (Math.abs(dx) > 2_000_000_000L || Math.abs(dz) > 2_000_000_000L) return Long.MAX_VALUE;
        return dx * dx + dz * dz;
    }
}

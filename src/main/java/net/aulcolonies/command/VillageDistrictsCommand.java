package net.aulcolonies.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.governance.Districts;
import net.aulcolonies.integration.fabric.VillageDistricts;
import net.aulcolonies.village.VillageId;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.UuidArgument;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.network.chat.Component;

import java.util.UUID;

/**
 * {@code /aul village districts [UUID]} (G12): город ли поселение и его участки — номер, опорная точка, границы, кровати и
 * постройки при делении, взрослые жители сейчас (без UUID — где стоит источник, иначе ближайшее поселение).
 */
final class VillageDistrictsCommand {
    private VillageDistrictsCommand() {}

    static LiteralArgumentBuilder<CommandSourceStack> node(ModBootstrap bootstrap) {
        return Commands.literal("districts")
                .executes(context -> run(context.getSource(), bootstrap, null))
                .then(Commands.argument("village", UuidArgument.uuid())
                        .executes(context -> run(context.getSource(), bootstrap, UuidArgument.getUuid(context, "village"))));
    }

    private static int run(CommandSourceStack source, ModBootstrap bootstrap, UUID id) {
        var session = bootstrap.session(source.getServer());
        if (session.isEmpty()) {
            source.sendFailure(Component.literal("AUL Colonies: серверная сессия ещё не запущена."));
            return 0;
        }
        var village = id == null ? VillagePlotCommand.locate(source, session.get()) : session.get().villages().find(new VillageId(id));
        if (village.isEmpty()) {
            source.sendFailure(Component.literal(id == null ? "AUL Colonies: в этом измерении нет зарегистрированных поселений."
                    : "AUL Colonies: неизвестное поселение."));
            return 0;
        }
        var uuid = village.get().id().value();
        var level = source.getServer().getLevel(ResourceKey.create(Registries.DIMENSION, Identifier.parse(village.get().center().dimension())));
        if (level == null) {
            source.sendFailure(Component.literal("AUL Colonies: измерение поселения недоступно."));
            return 0;
        }
        var census = VillageDistricts.census(level, village.get());
        if (census.isEmpty()) {
            source.sendSuccess(() -> Component.literal("AUL Colonies: поселение " + uuid + " — деревня, один участок. Город — от "
                    + Districts.CITY_ADULTS + " взрослых жителей (проверка раз в игровой день при загруженной территории; "
                    + "деление не видно, пока чанк центра не загружен)."), false);
            return Command.SINGLE_SUCCESS;
        }
        var data = census.get().data();
        source.sendSuccess(() -> Component.literal("AUL Colonies: город " + uuid + " — участков " + data.districts().size()
                + " (ступень " + data.count() + "), разделён в день " + data.day() + " при " + data.adults() + " взрослых; "
                + "следующий пересчёт — при переходе порога (" + Districts.MAX_RESIDENTS + " взрослых на участок; меньше "
                + Districts.CITY_ADULTS + " — снова деревня, с запасом " + Districts.SHRINK_MARGIN + "). На управление деление пока не влияет."), false);
        for (var district : data.districts()) {
            int adults = census.get().adults()[district.index() - 1];
            source.sendSuccess(() -> Component.literal("участок " + district.index() + ": центр " + district.x() + ", " + district.z()
                    + " | границы " + district.minX() + ".." + district.maxX() + ", " + district.minZ() + ".." + district.maxZ()
                    + " | при делении кроватей " + district.beds() + ", построек " + district.buildings()
                    + " | взрослых сейчас " + adults), false);
        }
        return Command.SINGLE_SUCCESS;
    }
}

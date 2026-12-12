package net.aulcolonies.integration.fabric;

import net.aulcolonies.command.AulCommands;
import net.aulcolonies.core.ModBootstrap;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.aulcolonies.citizen.CitizenRoles;
import net.minecraft.world.entity.Display;
import net.minecraft.server.level.FullChunkStatus;

public final class FabricEventHandlers {
    private FabricEventHandlers() {}

    public static void register(ModBootstrap bootstrap) {
        ServerLifecycleEvents.SERVER_STARTED.register(bootstrap::start);
        ServerLifecycleEvents.SERVER_STOPPED.register(bootstrap::stop);
        ServerChunkEvents.CHUNK_LOAD.register(bootstrap::chunkLoaded);
        ServerChunkEvents.CHUNK_UNLOAD.register(bootstrap::chunkUnloaded);
        // Полная выгрузка приходит позже потери доступности; учитываем обе границы.
        ServerChunkEvents.CHUNK_LEVEL_TYPE_CHANGE.register((level, chunk, previous, current) -> {
            if (current.isOrAfter(FullChunkStatus.FULL)) bootstrap.chunkLoaded(level, chunk);
            else bootstrap.chunkUnloaded(level, chunk);
        });
        ServerTickEvents.END_SERVER_TICK.register(bootstrap::tick);
        VillageSimulationAnchors.register(bootstrap);
        // Сводка поселения для игрока: Shift+ПКМ по колоколу (P1).
        VillageBoard.register(bootstrap);
        // Строка над хотбаром при входе на территорию (P2).
        VillageGreeting.register(bootstrap);
        // Зоны из именных знамён (P4): кэш сбрасывается при остановке сервера.
        ZoneBanners.register();
        // Карьеры поселений (R10): кэш меток сбрасывается при остановке сервера.
        QuarryWork.register();
        // Захваты варочных стоек алхимиков: сбрасываются при остановке сервера.
        AlchemistWork.register();
        // Прилавок склада: Shift+ПКМ пустой рукой по сундуку склада — ванильное окно торговли (P5).
        VillageMarket.register(bootstrap);
        VillageMarket.registerSync();
        // Репутация игрока у каждой деревни (P6).
        VillageReputation.register(bootstrap);
        VillageDiplomacy.register(bootstrap);
        // Переселение жителей в деревни со свободными кроватями и едой.
        VillageMigration.register(bootstrap);
        // Основание дочерних деревень (P11).
        VillageFounding.register(bootstrap);
        // Дом игрока и налог (P8).
        PlayerHousing.register(bootstrap);
        // Сход жителей в ратуше или у колокола (B5).
        VillageAssembly.register(bootstrap);
        // Налог членов деревни (P12).
        VillageTaxes.register(bootstrap);
        // Кредит игроку ресурсами (P13): проценты и просрочка.
        VillageCredit.register(bootstrap);
        // Книга планов на кафедре ратуши (B4).
        TownHallBook.register(bootstrap);
        // Тег профессии не должен пережить жителя.
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> discardRoleLabels(entity));
        // Ванильная конверсия (молния, зомби) пересаживает первого пассажира на новую сущность.
        ServerLivingEntityEvents.MOB_CONVERSION.register((previous, converted, params) -> discardRoleLabels(converted));
        ServerEntityEvents.ENTITY_LOAD.register((entity, level) -> {
            if (entity instanceof Display.TextDisplay text) bootstrap.session(level.getServer()).ifPresent(session -> session.citizens().labelLoaded(level, text));
        });
        ServerEntityEvents.ENTITY_UNLOAD.register((entity, level) -> {
            if (entity instanceof Display.TextDisplay text) bootstrap.session(level.getServer()).ifPresent(session -> session.citizens().labelUnloaded(text));
        });
        // Остальные виды разрушения контейнеров обнаруживаются при следующем обращении.
        PlayerBlockBreakEvents.AFTER.register((world, player, pos, state, blockEntity) -> {
            if (world instanceof ServerLevel level && state.is(Blocks.CHEST)) bootstrap.chestBroken(level, pos);
        });
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                AulCommands.register(dispatcher, bootstrap));
    }

    private static void discardRoleLabels(net.minecraft.world.entity.Entity entity) {
        for (var passenger : java.util.List.copyOf(entity.getPassengers())) {
            if (passenger instanceof Display.TextDisplay text && text.getTags().contains(CitizenRoles.DISPLAY_MARKER)) text.discard();
        }
    }
}

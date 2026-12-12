package net.aulcolonies.integration.fabric;

import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageNames;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.Mth;

import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Строка над хотбаром при входе на территорию поселения (P2): имя, жители, главная нужда и подсказка о сводке у колокола.
 * Раз в {@link #INTERVAL_TICKS} тиков проверяет онлайн-игроков; «где игрок» — только память сессии, вышедшие игроки забываются.
 */
public final class VillageGreeting {
    public static final int INTERVAL_TICKS = 20;

    private final ModBootstrap bootstrap;
    private Map<UUID, VillageId> where = new HashMap<>();
    private int ticks;

    VillageGreeting(ModBootstrap bootstrap) { this.bootstrap = bootstrap; }

    /** Подключает приветствие к жизненному циклу сервера; вызывается один раз в onInitialize. */
    public static void register(ModBootstrap bootstrap) {
        var greetings = new IdentityHashMap<MinecraftServer, VillageGreeting>();
        ServerLifecycleEvents.SERVER_STARTED.register(server -> greetings.put(server, new VillageGreeting(bootstrap)));
        ServerLifecycleEvents.SERVER_STOPPED.register(greetings::remove);
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            var greeting = greetings.get(server);
            if (greeting != null) greeting.tick(server);
        });
    }

    void tick(MinecraftServer server) {
        if (++ticks < INTERVAL_TICKS) return;
        ticks = 0;
        if (!bootstrap.config().general().enabled()) return;
        var session = bootstrap.session(server);
        if (session.isEmpty()) return;
        var next = new HashMap<UUID, VillageId>();
        for (var player : server.getPlayerList().getPlayers()) {
            if (player.isSpectator()) continue;
            var position = player.position();
            var point = new VillageLocation(player.level().dimension().identifier().toString(),
                    Mth.floor(position.x), Mth.floor(position.y), Mth.floor(position.z));
            var village = session.get().villages().findContaining(point);
            if (village.isEmpty()) continue;
            var id = village.get().id();
            next.put(player.getUUID(), id);
            if (!id.equals(where.get(player.getUUID()))) {
                player.displayClientMessage(line(bootstrap, server, id, player), true);
                // G17: член фракции при напряжённости или вражде нарушает границу.
                VillageDiplomacy.entered(player, session.get(), id);
            }
        }
        where = next;
    }

    /** Строка при входе на территорию на языке игрока. */
    public static MutableComponent line(ModBootstrap bootstrap, MinecraftServer server, VillageId id, net.minecraft.server.level.ServerPlayer player) {
        boolean ru = PlayerText.russian(player);
        // G16: имя деревни и фракция её цветом.
        var line = VillageFactions.greeting(player, server, id);
        // G17: отношение фракции игрока к фракции деревни, кроме мира.
        bootstrap.session(server).flatMap(session -> VillageDiplomacy.greeting(player, session, server, id)).ifPresent(line::append);
        var plan = bootstrap.development(server).flatMap(development -> development.plan(id))
                .filter(last -> last.input().territoryLoaded());
        var requests = bootstrap.economy(server).flatMap(economy -> economy.requests().plan(id));
        if (plan.isPresent()) {
            int residents = plan.get().input().residents();
            line.append(Component.literal(" · " + net.aulcolonies.village.VillageTier.of(residents, buildings(bootstrap, server, id)).label(ru)
                    + (ru ? " · жителей " : " · residents ") + residents).withStyle(ChatFormatting.WHITE));
        }
        else requests.ifPresent(snapshot -> line.append(Component.literal((ru ? " · жителей " : " · residents ") + snapshot.population())
                .withStyle(ChatFormatting.WHITE)));
        requests.flatMap(snapshot -> snapshot.plan().player().entrySet().stream().min(VillageBoard.WANTED_ORDER))
                .ifPresent(top -> line.append(Component.literal(ru ? " · нужно: " : " · needs: ").withStyle(ChatFormatting.YELLOW))
                        .append(VillageBoard.item(top.getKey(), ru).copy().withStyle(ChatFormatting.YELLOW)));
        line.append(Component.literal(ru ? " · Shift+ПКМ по колоколу — сводка" : " · sneak + right-click the bell for a summary").withStyle(ChatFormatting.GRAY));
        return line;
    }

    private static int buildings(ModBootstrap bootstrap, MinecraftServer server, VillageId id) {
        var village = bootstrap.session(server).flatMap(session -> session.villages().find(id));
        var level = village.map(found -> CitizenController.level(server, found)).orElse(null);
        return level == null ? 0 : BuildingMarkers.of(level, village.get()).size();
    }
}

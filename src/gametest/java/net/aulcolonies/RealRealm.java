package net.aulcolonies;

import net.aulcolonies.config.AulConfig;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.integration.fabric.VillageDevelopment;
import net.aulcolonies.integration.fabric.VillageEconomy;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.server.MinecraftServer;

import java.util.Map;

/**
 * Подмена сессии настоящего мода на время сценариев игрока. Механики игрока (склад из именного сундука, прилавок, репутация,
 * выплата за стройку, дом и налог) подключены к игре обработчиками, которые обращаются к настоящему
 * {@link AulColoniesMod#bootstrap()}: подменить бутстрап обработчику нельзя. Поэтому сценарии берут для настоящего бутстрапа
 * собственную сессию и экономику (в памяти, без файла мира) и возвращают прежние, когда сценариев не осталось. Подмена видна
 * всему серверу, поэтому такие сценарии идут в своей среде Game Test ({@link #ENVIRONMENT}): среда — отдельный пакет, и
 * сценарии других сред настоящую сессию в это время не используют. Внутри пакета сценарии идут одновременно и делят одну
 * сессию (по числу пользователей), у каждого своё поселение в своей арене. Сторож снимает подмену, если сценарий завис.
 */
final class RealRealm {
    static final String ENVIRONMENT = "aul_colonies_test:real_session";

    record Realm(ServerSession session, VillageEconomy economy) {}

    private static int users;
    private static long deadline;
    private static boolean watchdog;
    private static ModBootstrap mine;
    private static Realm realm;
    private static ServerSession savedSession;
    private static VillageEconomy savedEconomy;
    private static VillageDevelopment savedDevelopment;

    private RealRealm() {}

    /** Занимает подмену; {@code maxTicks} — предел сценария, после него сторож снимет подмену сам. */
    static synchronized Realm acquire(MinecraftServer server, int maxTicks) {
        if (!watchdog) {
            watchdog = true;
            ServerTickEvents.END_SERVER_TICK.register(RealRealm::guard);
        }
        deadline = Math.max(deadline, server.getTickCount() + maxTicks + 100L);
        if (users++ == 0) install(server);
        return realm;
    }

    static synchronized void release(MinecraftServer server) {
        if (users > 0 && --users == 0) uninstall(server);
    }

    private static synchronized void guard(MinecraftServer server) {
        if (users > 0 && server.getTickCount() > deadline) {
            ModConstants.LOGGER.warn("[AUL Colonies test] A real-session scenario did not release the substitute; restoring it");
            users = 0;
            uninstall(server);
        }
    }

    private static void install(MinecraftServer server) {
        var defaults = AulConfig.defaults();
        // Роли жителям назначает только сценарий: квоты профессий 0.
        var config = new AulConfig(1, defaults.general(), defaults.villages(), new AulConfig.Citizens(true, 4, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0),
                defaults.economy(), defaults.construction());
        mine = new ModBootstrap(config, "1.0", "1.21.11", ignored -> new ServerSession(config));
        mine.start(server);
        realm = new Realm(mine.session(server).orElseThrow(), mine.economy(server).orElseThrow());
        var real = AulColoniesMod.bootstrap();
        savedSession = swap(real, "sessions", server, realm.session());
        savedEconomy = swap(real, "economies", server, realm.economy());
        savedDevelopment = swap(real, "developments", server, mine.development(server).orElseThrow());
    }

    private static void uninstall(MinecraftServer server) {
        var real = AulColoniesMod.bootstrap();
        swap(real, "sessions", server, savedSession);
        swap(real, "economies", server, savedEconomy);
        swap(real, "developments", server, savedDevelopment);
        mine.stop(server);
        mine = null;
        realm = null;
        savedSession = null;
        savedEconomy = null;
        savedDevelopment = null;
    }

    @SuppressWarnings("unchecked")
    private static <T> T swap(ModBootstrap bootstrap, String field, MinecraftServer server, T replacement) {
        try {
            var reflected = ModBootstrap.class.getDeclaredField(field);
            reflected.setAccessible(true);
            var map = (Map<MinecraftServer, T>) reflected.get(bootstrap);
            return replacement == null ? map.remove(server) : map.put(server, replacement);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("ModBootstrap." + field + " is not reachable for the test substitute", e);
        }
    }
}

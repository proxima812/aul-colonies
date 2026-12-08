package net.aulcolonies;

import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;

/**
 * Изоляция серверных Game Tests от настоящей сессии мода. Настоящая сессия ({@link AulColoniesMod#bootstrap()}) тикает
 * в тестовом сервере; с автообнаружением она регистрировала бы арены других тестов с колоколом, жителями и кроватями как
 * свои поселения и сама назначала бы там роли, публиковала заказы и начинала дом. Поэтому {@code runGameTest} получает
 * конфиг {@code src/gametest/config/aul_colonies.json} без автообнаружения и новый мир (задачи Gradle
 * {@code copyGameTestConfig} и {@code deleteGameTestWorld}). Остальная настоящая сессия работает: её команды, сохранение и
 * теги ролей проверяют {@code FoundationGameTest}, {@code RoleTagGameTest} и {@code VillageRegistryGameTest}.
 */
public final class GameTestIsolationGameTest {
    @GameTest
    public void realModSessionDoesNotTakeOverTestArenas(GameTestHelper helper) {
        var server = helper.getLevel().getServer();
        var bootstrap = AulColoniesMod.bootstrap();
        var session = bootstrap.session(server).orElseThrow();
        helper.assertTrue(!bootstrap.config().villages().autoDiscovery() && !session.discovery().enabled(),
                "runGameTest must run with villages.autoDiscovery=false: Gradle copies src/gametest/config/aul_colonies.json"
                        + " to build/run/gameTest/config before the run");
        helper.assertTrue(session.villages().villages().isEmpty(),
                "The real session must start in a fresh test world and own no villages: " + session.villages().villages());
        helper.assertTrue(session.persistenceAvailable() && session.citizens().enabled(),
                "Persistence, commands and role labels of the real session stay enabled for the tests that use it");
        helper.succeed();
    }
}

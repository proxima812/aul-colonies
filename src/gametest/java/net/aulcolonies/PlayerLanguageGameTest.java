package net.aulcolonies;

import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.integration.fabric.VillageBoard;
import net.aulcolonies.integration.fabric.VillageGreeting;
import net.aulcolonies.integration.fabric.VillageReputation;
import net.aulcolonies.village.Reputation;
import net.aulcolonies.village.VillageNames;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ParticleStatus;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.player.ChatVisiblity;
import net.minecraft.world.level.block.Blocks;

import java.util.List;

/**
 * Язык сообщений игроку ({@code PlayerText}): мод серверный, поэтому текст выбирается по языку клиента
 * ({@code clientInformation().language()}). Игроки Game Test с языками {@code en_us} и {@code ru_ru} получают сводку у
 * колокола ({@link VillageBoard#lines}), строку при входе на территорию ({@link VillageGreeting#line}) и описание репутации
 * ({@link VillageReputation#describe}) — те же построители, что вызывает игра. Английский текст без кириллицы, имя деревни
 * латиницей в прямых кавычках; русский — с «ёлочками». Смена языка клиента действует на следующее сообщение.
 */
public final class PlayerLanguageGameTest {
    @GameTest(structure = ColonyArena.COLONY, maxTicks = 100, skyAccess = true)
    public void messagesFollowTheClientLanguageAndItsChange(GameTestHelper helper) {
        var level = helper.getLevel();
        var server = level.getServer();
        ColonyArena.floor(helper, 32, 32, Blocks.GRASS_BLOCK);
        var config = ColonyArena.noQuotas();
        var bootstrap = new ModBootstrap(config, "1.0", "1.21.11", ignored -> new ServerSession(config));
        bootstrap.start(server);
        var session = bootstrap.session(server).orElseThrow();
        var village = ColonyArena.village(helper, 16, 16, 12);
        session.villages().register(village);
        helper.runAtTickTime(5, () -> ColonyArena.checked(helper, () -> {
            var name = VillageNames.village(village.id());
            var latin = VillageNames.latin(name);
            helper.assertTrue(cyrillic(name) && !cyrillic(latin), "The village name is Cyrillic, its Latin form is not: " + name + " / " + latin);
            var english = player(helper, "en_us");
            var russian = player(helper, "ru_ru");

            var en = text(VillageBoard.lines(level, bootstrap, session, village, english));
            helper.assertTrue(en.getFirst().equals("\"" + latin + "\""), "English summary names the village in Latin: " + en);
            helper.assertTrue(en.contains("Residents not counted yet") && en.contains("No construction now"), "English summary lines: " + en);
            helper.assertTrue(en.stream().noneMatch(PlayerLanguageGameTest::cyrillic), "No Cyrillic in the English summary: " + en);
            var ru = text(VillageBoard.lines(level, bootstrap, session, village, russian));
            helper.assertTrue(ru.getFirst().equals("«" + name + "»") && ru.contains("Жителей пока не пересчитывали") && ru.contains("Стройки сейчас нет"),
                    "Russian summary: " + ru);

            var greetingEn = VillageGreeting.line(bootstrap, server, village.id(), english).getString();
            helper.assertTrue(greetingEn.startsWith("\"" + latin + "\"") && greetingEn.contains("sneak + right-click the bell") && !cyrillic(greetingEn),
                    "English entry line: " + greetingEn);
            var greetingRu = VillageGreeting.line(bootstrap, server, village.id(), russian).getString();
            helper.assertTrue(greetingRu.startsWith("«" + name + "»") && greetingRu.contains("Shift+ПКМ по колоколу"), "Russian entry line: " + greetingRu);

            VillageReputation.add(english, level, village, 25, "test");
            VillageReputation.add(russian, level, village, 25, "test");
            var standing = Reputation.standing(25);
            helper.assertTrue(VillageReputation.describe(english, village.id()).equals("25 — " + standing.label(false))
                            && !cyrillic(standing.label(false)),
                    "English reputation: " + VillageReputation.describe(english, village.id()));
            helper.assertTrue(VillageReputation.describe(russian, village.id()).equals("25 — " + standing.label(true)),
                    "Russian reputation: " + VillageReputation.describe(russian, village.id()));

            // Игрок сменил язык клиента: следующая сводка — уже на новом языке.
            english.updateOptions(options("ru_ru"));
            var switched = text(VillageBoard.lines(level, bootstrap, session, village, english));
            helper.assertTrue(switched.getFirst().equals("«" + name + "»") && switched.contains("Стройки сейчас нет"), "After switching to Russian: " + switched);
            russian.updateOptions(options("en_gb"));
            var back = VillageGreeting.line(bootstrap, server, village.id(), russian).getString();
            helper.assertTrue(back.startsWith("\"" + latin + "\"") && !cyrillic(back), "Any non-Russian client gets English: " + back);

            ModConstants.LOGGER.info("[AUL Colonies test] Player language: en summary {}, en entry line '{}', reputation '{}'", en, greetingEn,
                    VillageReputation.describe(russian, village.id()));
            bootstrap.stop(server);
            ColonyArena.release(helper);
            helper.succeed();
        }));
    }

    private static ServerPlayer player(GameTestHelper helper, String language) {
        @SuppressWarnings("removal")
        var player = helper.makeMockServerPlayerInLevel();
        player.updateOptions(options(language));
        return player;
    }

    private static ClientInformation options(String language) {
        return new ClientInformation(language, 8, ChatVisiblity.FULL, true, 0, HumanoidArm.RIGHT, false, true, ParticleStatus.ALL);
    }

    private static List<String> text(List<Component> lines) {
        return lines.stream().map(Component::getString).toList();
    }

    private static boolean cyrillic(String text) {
        return text.chars().anyMatch(c -> Character.UnicodeBlock.of(c) == Character.UnicodeBlock.CYRILLIC);
    }
}

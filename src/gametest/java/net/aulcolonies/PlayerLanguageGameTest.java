package net.aulcolonies;

import net.aulcolonies.citizen.Profession;
import net.aulcolonies.construction.BlueprintLibrary;
import net.aulcolonies.construction.BlueprintTransform;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.economy.EconomyStatistics;
import net.aulcolonies.integration.fabric.SettlementContainers;
import net.aulcolonies.integration.fabric.VillageBoard;
import net.aulcolonies.integration.fabric.VillageElections;
import net.aulcolonies.integration.fabric.VillageGreeting;
import net.aulcolonies.integration.fabric.VillageReputation;
import net.aulcolonies.village.Reputation;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageNames;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ParticleStatus;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.player.ChatVisiblity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;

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

    /**
     * Заполненная сводка: три жителя (один назван игроком), одна кровать, склад с хлебом; план запросов и решение мэра
     * посчитаны напрямую. Английская сводка — жители и кровати, уровень, мэр, выборы, нужды деревни — без единого
     * кириллического символа; русская содержит те же строки по-русски.
     */
    @GameTest(structure = ColonyArena.COLONY, maxTicks = 200, skyAccess = true)
    public void filledSummaryIsFullyEnglishForAnEnglishClient(GameTestHelper helper) {
        var level = helper.getLevel();
        var server = level.getServer();
        ColonyArena.floor(helper, 32, 32, Blocks.GRASS_BLOCK);
        ColonyArena.daylight(helper, 200);
        var config = ColonyArena.noQuotas();
        var bootstrap = new ModBootstrap(config, "1.0", "1.21.11", ignored -> new ServerSession(config));
        bootstrap.start(server);
        var session = bootstrap.session(server).orElseThrow();
        var village = ColonyArena.village(helper, 16, 16, 12);
        session.villages().register(village);
        var chunk = level.getChunkSource().getChunkNow(village.center().x() >> 4, village.center().z() >> 4);
        helper.assertTrue(chunk != null, "The centre chunk must be loaded");
        chunk.removeAttached(VillageElections.TYPE);
        var chestPos = new BlockPos(20, ColonyArena.GROUND, 18);
        helper.setBlock(chestPos, Blocks.CHEST);
        helper.assertTrue(SettlementContainers.register(level, village, session.warehouses(), helper.absolutePos(chestPos)).outcome().success(),
                "Chest must be registered");
        ((ChestBlockEntity) level.getBlockEntity(helper.absolutePos(chestPos))).setItem(0, new ItemStack(Items.BREAD, 2));
        ColonyArena.bed(helper, 12, 12);
        var named = ColonyArena.villager(helper, 14, 16, false);
        named.setCustomName(Component.literal("Пётр"));
        ColonyArena.villager(helper, 16, 14, false);
        ColonyArena.villager(helper, 18, 16, false);
        helper.runAtTickTime(5, () -> ColonyArena.checked(helper, () -> {
            // Без bootstrap.tick: обнаружение деревень этой сессии забрало бы жителей соседних сценариев общего прогона.
            var economy = bootstrap.economy(server).orElseThrow();
            helper.assertTrue(economy.requests().evaluate(server, session, economy, village).isPresent(), "The request plan is computed");
            helper.assertTrue(economy.governance().evaluate(level, session, economy, village).isPresent(), "The mayor is appointed");
            var cottage = BlueprintLibrary.load(server.getResourceManager()).blueprints().get("aul_colonies:small_cottage");
            var started = session.citizens().constructions().start(level, village, cottage, helper.absolutePos(new BlockPos(10, ColonyArena.GROUND, 19)),
                    BlueprintTransform.IDENTITY, economy, session.warehouses());
            helper.assertTrue(started.started(), "The cottage starts: " + started.message());
            var english = player(helper, "en_us");
            var russian = player(helper, "ru_ru");
            var en = text(VillageBoard.lines(level, bootstrap, session, village, english));
            var ru = text(VillageBoard.lines(level, bootstrap, session, village, russian));
            helper.assertTrue(en.stream().anyMatch(line -> line.startsWith("Residents ")) && en.stream().anyMatch(line -> line.startsWith("Tier: "))
                            && en.stream().anyMatch(line -> line.startsWith("Construction: small cottage"))
                            && en.stream().anyMatch(line -> line.startsWith("Mayor: ")) && en.stream().anyMatch(line -> line.startsWith("Mayor election "))
                            && en.stream().anyMatch(line -> line.startsWith("The village needs") || line.equals("The village needs nothing from players")),
                    "English summary has residents, tier, mayor, election and needs: " + en);
            helper.assertTrue(en.stream().noneMatch(PlayerLanguageGameTest::cyrillic), "No Cyrillic in the filled English summary: " + en);
            helper.assertTrue(ru.stream().anyMatch(line -> line.startsWith("Жителей ")) && ru.stream().anyMatch(line -> line.startsWith("Уровень: "))
                            && ru.stream().anyMatch(line -> line.startsWith("Стройка: дом"))
                            && ru.stream().anyMatch(line -> line.startsWith("Мэр: ")) && ru.stream().anyMatch(line -> line.startsWith("Выборы мэра ")),
                    "Russian summary: " + ru);
            ModConstants.LOGGER.info("[AUL Colonies test] Filled English summary: {}", en);
            ModConstants.LOGGER.info("[AUL Colonies test] Filled Russian summary: {}", ru);
            chunk.removeAttached(VillageElections.TYPE);
            session.citizens().constructions().cancel(village.id());
            bootstrap.stop(server);
            ColonyArena.release(helper);
            helper.succeed();
        }));
    }

    /**
     * Летопись «вчера добыто» ({@link VillageBoard#chronicle}) на отдельной статистике с заданным «сейчас» — общее время
     * тестового мира не сдвигается. Три самых больших сдачи прошлого дня по убыванию; сдача сегодняшнего дня не входит; в
     * первый день мира и после пустого дня строки нет.
     */
    @GameTest(structure = ColonyArena.COLONY, maxTicks = 20)
    public void chronicleShowsYesterdaysTopDeliveriesInBothLanguages(GameTestHelper helper) {
        var id = VillageId.create();
        var statistics = new EconomyStatistics();
        long day = EconomyStatistics.TICKS_PER_DAY;
        statistics.delivered(id, 100, Profession.LUMBERJACK, "minecraft:oak_log", 12);
        statistics.delivered(id, 200, Profession.FARMER, "minecraft:wheat", 5);
        statistics.delivered(id, 300, Profession.QUARRYMAN, "minecraft:cobblestone", 30);
        statistics.delivered(id, 400, Profession.SHEPHERD, "minecraft:white_wool", 2);
        statistics.delivered(id, day + 50, Profession.QUARRYMAN, "minecraft:cobblestone", 99);
        var en = VillageBoard.chronicle(statistics, id, day + 1000, false).map(Component::getString).orElse("");
        var ru = VillageBoard.chronicle(statistics, id, day + 1000, true).map(Component::getString).orElse("");
        helper.assertTrue(en.equals("Gathered yesterday: Cobblestone ×30, Oak Log ×12, Wheat ×5"), "English chronicle: " + en);
        helper.assertTrue(ru.startsWith("Вчера добыто: ") && ru.endsWith(" ×5") && ru.contains(" ×30, ") && !ru.contains("×99") && !ru.contains("×2"),
                "Russian chronicle: " + ru);
        helper.assertTrue(VillageBoard.chronicle(statistics, id, 1000, false).isEmpty(), "No chronicle on the first day of the world");
        helper.assertTrue(VillageBoard.chronicle(statistics, id, 3 * day, false).isEmpty(), "No chronicle after an empty day");
        ModConstants.LOGGER.info("[AUL Colonies test] Chronicle: '{}' / '{}'", en, ru);
        helper.succeed();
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

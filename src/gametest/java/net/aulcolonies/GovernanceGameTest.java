package net.aulcolonies;

import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.economy.NeedKind;
import net.aulcolonies.economy.PriorityTable;
import net.aulcolonies.governance.Election;
import net.aulcolonies.integration.fabric.VillageElections;
import net.aulcolonies.integration.fabric.VillageGovernance;
import net.aulcolonies.integration.fabric.VillageMembers;
import net.aulcolonies.integration.fabric.VillageReputation;
import net.aulcolonies.governance.Membership;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageState;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Управление деревней в игровом пути: выборы мэра G3 ({@code Election}, {@code VillageElections}, {@code /aul vote},
 * {@code /aul candidate}) и полномочия избранного игрока G4 ({@code MayorCommand}). Обработчики и команды обращаются к
 * настоящему бутстрапу, поэтому сценарии идут в среде {@link RealRealm#ENVIRONMENT} и берут подменённую сессию. Игроки —
 * серверные фейковые игроки Game Test, команды — через диспетчер сервера, как в игре. Игровой день выборов двигается
 * сдвигом начала срока в состоянии выборов на чанке центра ({@code gameTime / 24000} в тестовом мире остаётся одним и
 * тем же днём), а ежедневная проверка вызывается напрямую ({@code VillageGovernance.evaluate}). Жители — без ИИ, с тегом
 * домашней деревни, чтобы соседние сессии их не забирали. Исход выборов задаётся числом голосов игроков: жителей меньше,
 * чем голосов, поэтому победитель известен заранее.
 */
public final class GovernanceGameTest {
    private static final String ARENA = "aul_colonies_test:worker_arena";
    private static final String REALM = RealRealm.ENVIRONMENT;
    private static final String[] NAMES = {"Alpha", "Bravo", "Charlie", "Delta"};

    // --- G3: срок, кандидаты, окно голосования ---

    /**
     * Первая проверка начинает срок 1 и назначает мэра-взрослого (ребёнок мэром не становится). Бюллетень — четыре взрослых
     * жителя; вне окна голосования голос отклоняется; заявка требует репутации 20; в последний день срока голос принимается,
     * повторный меняет прежний, а игрок вне территории деревни голосовать не может.
     */
    @GameTest(structure = ARENA, environment = REALM, maxTicks = 100)
    public void firstCheckStartsTheTermAndVotingOpensOnlyOnTheLastDay(GameTestHelper helper) {
        var scene = new Scene(helper, 100);
        scene.village(24, 24, 16);
        var adults = scene.adults(4);
        var baby = scene.baby("Eve");
        var candidate = scene.player();
        var voter = scene.player();
        var outsider = scene.player();
        scene.stand(outsider, 46, 46);
        scene.at(5, () -> {
            scene.evaluate();
            var data = scene.data();
            helper.assertTrue(data.term() == 1 && data.startDay() == scene.today() && data.streak() == 1 && data.mayor().isEmpty()
                    && data.candidates().isEmpty() && data.votes().isEmpty(), "A fresh first term starts today: " + data);
            var holders = scene.holders();
            helper.assertTrue(holders.size() == 1 && adults.stream().anyMatch(villager -> villager.getUUID().equals(holders.getFirst())) && !holders.contains(baby.getUUID()),
                    "One adult holds the office tag, the child never does: " + holders);
            var names = VillageElections.names(candidate, AulColoniesMod.bootstrap());
            helper.assertTrue(names.size() == 4 && names.containsAll(List.of(NAMES)) && !names.contains("Eve"),
                    "The ballot is the four adults: " + names);
            helper.assertTrue(scene.command(candidate, "aul vote") == 1, "The list is shown at any time");
            scene.member(candidate, voter);

            // Окно закрыто: срок только начался.
            helper.assertTrue(scene.command(voter, "aul vote Alpha") == 0 && scene.data().votes().isEmpty(), "Voting is closed on the first day");

            // Заявка: репутации нет — отказ; с репутацией 25 принята, повтор отклонён.
            helper.assertTrue(scene.command(candidate, "aul candidate") == 0 && scene.data().candidates().isEmpty(), "Reputation 0 cannot stand");
            VillageReputation.add(candidate, scene.level, scene.village, 25, "test");
            helper.assertTrue(scene.command(candidate, "aul candidate") == 1 && scene.data().candidates().size() == 1
                            && scene.data().candidates().getFirst().id().equals(candidate.getUUID()), "Reputation 25 may stand: " + scene.data());
            helper.assertTrue(scene.command(candidate, "aul candidate") == 0 && scene.data().candidates().size() == 1, "A second application is refused");
            var withPlayer = VillageElections.names(candidate, AulColoniesMod.bootstrap());
            helper.assertTrue(withPlayer.size() == 5 && withPlayer.contains(candidate.getName().getString()), "The player joined the ballot: " + withPlayer);

            // Последний день срока: голос принят, повторный голос переносится, посторонний игрок отклонён.
            scene.rewind(6);
            helper.assertTrue(scene.command(voter, "aul vote Bravo") == 1 && scene.vote(voter).equals(Optional.of(scene.id("Bravo"))), "Vote for Bravo counted");
            helper.assertTrue(scene.command(voter, "aul vote Charlie") == 1 && scene.data().votes().size() == 1
                    && scene.vote(voter).equals(Optional.of(scene.id("Charlie"))), "A repeated vote replaces the previous one: " + scene.data().votes());
            helper.assertTrue(scene.command(voter, "aul vote Nobody") == 0 && scene.vote(voter).equals(Optional.of(scene.id("Charlie"))), "Unknown name refused");
            helper.assertTrue(scene.command(outsider, "aul vote Alpha") == 0 && scene.vote(outsider).isEmpty(), "Outside the territory voting is refused");
            helper.assertTrue(scene.command(outsider, "aul candidate") == 0, "Outside the territory standing is refused");
            ModConstants.LOGGER.info("[AUL Colonies test] Elections calendar: term 1 from day {}, ballot {}, vote moved Bravo → Charlie", scene.data().startDay(), withPlayer);
            scene.pass();
        });
    }

    // --- язык ответов команд ---

    /**
     * Ответы команд выборов, мэра и дома на языке клиента: игроку {@code en_us} — без кириллицы, игроку {@code ru_ru} — по-русски.
     * Вывод команды перехватывается подменой источника ({@code CommandSourceStack.withSource}); сущность-игрок та же, поэтому
     * язык берётся из его настроек клиента, как в игре.
     */
    @GameTest(structure = ARENA, environment = REALM, maxTicks = 100)
    public void commandRepliesFollowTheClientLanguage(GameTestHelper helper) {
        var scene = new Scene(helper, 100);
        scene.village(24, 24, 16);
        scene.adults(4);
        var english = new CapturingPlayer(helper.getLevel(), "Ann", "en_us");
        scene.stand(english, 22, 22);
        var russian = new CapturingPlayer(helper.getLevel(), "Boris", "ru_ru");
        scene.stand(russian, 22, 22);
        scene.at(5, () -> {
            scene.evaluate();
            var commands = List.of("aul vote", "aul vote Alpha", "aul candidate", "aul mayor", "aul house info");
            var replies = new ArrayList<String>();
            for (var command : commands) {
                var en = scene.replies(english, command);
                var ru = scene.replies(russian, command);
                helper.assertTrue(!en.isEmpty() && en.stream().noneMatch(GovernanceGameTest::cyrillic), "English reply to /" + command + ": " + en);
                helper.assertTrue(!ru.isEmpty() && ru.stream().anyMatch(GovernanceGameTest::cyrillic), "Russian reply to /" + command + ": " + ru);
                replies.add(command + " → " + en.getFirst());
            }
            ModConstants.LOGGER.info("[AUL Colonies test] English command replies: {}", replies);
            scene.pass();
        });
    }

    /**
     * Итоги выборов рассылаются игрокам на территории на языке их клиента: английскому — без кириллицы, с именем победителя
     * латиницей; русскому — по-русски. Игроки вошли на сервер ({@link CapturingPlayer#joined}), иначе рассылка их не видит.
     */
    @GameTest(structure = ARENA, environment = REALM, maxTicks = 100)
    public void electionResultsAreAnnouncedInTheClientLanguage(GameTestHelper helper) {
        var scene = new Scene(helper, 100);
        scene.village(24, 24, 16);
        var adults = scene.adults(4);
        var voters = new ArrayList<ServerPlayer>();
        for (int i = 0; i < 5; i++) voters.add(scene.player());
        var english = CapturingPlayer.joined(helper.getLevel(), "Ann", "en_us");
        var russian = CapturingPlayer.joined(helper.getLevel(), "Boris", "ru_ru");
        scene.at(5, () -> {
            try {
                scene.stand(english, 22, 22);
                scene.stand(russian, 22, 22);
                scene.evaluate();
                var incumbent = scene.holders().getFirst();
                var chosen = adults.stream().filter(villager -> !villager.getUUID().equals(incumbent)).findFirst().orElseThrow();
                String name = chosen.getCustomName().getString();
                scene.rewind(6);
                scene.member(voters.toArray(ServerPlayer[]::new));
                for (var voter : voters) helper.assertTrue(scene.command(voter, "aul vote " + name) == 1, "Vote for " + name);
                english.take();
                russian.take();
                scene.rewind(7);
                scene.evaluate();
                var en = english.take().stream().filter(line -> line.contains("mayor election")).toList();
                var ru = russian.take().stream().filter(line -> line.contains("выборы мэра")).toList();
                helper.assertTrue(en.size() == 1 && !cyrillic(en.getFirst()) && en.getFirst().contains("Winner: " + name) && en.getFirst().endsWith(" votes"),
                        "English election result: " + en);
                helper.assertTrue(ru.size() == 1 && ru.getFirst().contains("Победил " + name) && ru.getFirst().endsWith(" гол."), "Russian election result: " + ru);
                ModConstants.LOGGER.info("[AUL Colonies test] Election results: '{}' / '{}'", en.getFirst(), ru.getFirst());
            } finally {
                english.leave();
                russian.leave();
            }
            scene.pass();
        });
    }

    private static boolean cyrillic(String text) {
        return text.chars().anyMatch(c -> Character.UnicodeBlock.of(c) == Character.UnicodeBlock.CYRILLIC);
    }

    // --- G3: победа жителя ---

    /**
     * Четыре взрослых жителя, пять игроков голосуют за одного из них (он не мэр): жителей четыре, поэтому он побеждает. После
     * рассвета: срок 2 с началом сегодня, стаж сброшен, заявки и голоса очищены, тег должности только у победителя, мэра-игрока нет.
     */
    @GameTest(structure = ARENA, environment = REALM, maxTicks = 100)
    public void residentChosenByPlayersWinsAndAloneHoldsTheOfficeTag(GameTestHelper helper) {
        var scene = new Scene(helper, 100);
        scene.village(24, 24, 16);
        var adults = scene.adults(4);
        var players = new ArrayList<ServerPlayer>();
        for (int i = 0; i < 5; i++) players.add(scene.player());
        scene.at(5, () -> {
            scene.evaluate();
            var incumbent = scene.holders().getFirst();
            var chosen = adults.stream().filter(villager -> !villager.getUUID().equals(incumbent)).findFirst().orElseThrow();
            String name = chosen.getCustomName().getString();
            scene.rewind(6);
            scene.member(players.toArray(ServerPlayer[]::new));
            for (var player : players) helper.assertTrue(scene.command(player, "aul vote " + name) == 1, "Vote for " + name);
            helper.assertTrue(scene.data().votes().size() == 5, "Five votes: " + scene.data().votes());
            scene.rewind(7);
            scene.evaluate();
            var data = scene.data();
            helper.assertTrue(scene.holders().equals(List.of(chosen.getUUID())), "The chosen resident alone holds the tag: " + scene.holders() + " vs " + chosen.getUUID());
            helper.assertTrue(data.term() == 2 && data.startDay() == scene.today() && data.streak() == 1 && data.mayor().isEmpty()
                    && data.candidates().isEmpty() && data.votes().isEmpty(), "Term 2 starts today, ballot cleared: " + data);
            helper.assertTrue(data.deputy().isPresent() && !data.deputy().get().equals(chosen.getUUID()) && adults.stream().anyMatch(villager -> villager.getUUID().equals(data.deputy().get())),
                    "A resident deputy was named: " + data.deputy());
            helper.assertTrue(VillageElections.playerMayor(scene.level, scene.village).isEmpty(), "No player mayor");
            ModConstants.LOGGER.info("[AUL Colonies test] Resident election: {} wins with 5 player votes against 4 residents, deputy {}", chosen.getUUID(), data.deputy().get());
            scene.pass();
        });
    }

    // --- G3: победа игрока, G4: его полномочия ---

    /**
     * Игрок с репутацией 30 заявляет себя кандидатом, за него голосуют четверо игроков (с его собственным голосом) при трёх
     * взрослых жителях. Победил игрок: он держит должность, тег получает заместитель-житель, решения NPC-мэра принимает
     * заместитель (еда при пустом складе дороже). Затем избранный игрок меняет приоритет еды, посторонний игрок — нет.
     */
    @GameTest(structure = ARENA, environment = REALM, maxTicks = 100)
    public void playerWithReputationWinsAndTheDeputyHoldsTheTagThenGoverns(GameTestHelper helper) {
        var scene = new Scene(helper, 100);
        var village = scene.village(24, 24, 16);
        var adults = scene.adults(3);
        scene.baby("Eve");
        var winner = scene.player();
        var voters = List.of(scene.player(), scene.player(), scene.player());
        scene.at(5, () -> {
            scene.evaluate();
            VillageReputation.add(winner, scene.level, village, 30, "test");
            scene.member(winner);
            scene.member(voters.toArray(ServerPlayer[]::new));
            helper.assertTrue(scene.command(winner, "aul candidate") == 1, "The player stands");
            scene.rewind(6);
            String name = winner.getName().getString();
            helper.assertTrue(scene.command(winner, "aul vote " + name) == 1, "The candidate votes for themselves");
            for (var voter : voters) helper.assertTrue(scene.command(voter, "aul vote " + name) == 1, "Vote for the player");
            scene.rewind(7);
            var report = scene.evaluate().orElseThrow();
            var data = scene.data();
            helper.assertTrue(VillageElections.playerMayor(scene.level, village).equals(Optional.of(winner.getUUID())), "The player is the mayor: " + data);
            helper.assertTrue(data.term() == 2 && data.startDay() == scene.today() && data.candidates().isEmpty() && data.votes().isEmpty(), "Ballot cleared: " + data);
            var deputy = data.deputy().orElseThrow();
            helper.assertTrue(adults.stream().anyMatch(villager -> villager.getUUID().equals(deputy)) && scene.holders().equals(List.of(deputy)),
                    "The resident deputy alone holds the tag: deputy " + deputy + ", holders " + scene.holders());
            helper.assertTrue(report.mayor().equals(deputy) && report.decision().adjustments().getOrDefault(NeedKind.FOOD, 0) > 0,
                    "The deputy decides for the player; empty storage raises food: " + report.decision());

            // G4: избранный игрок управляет приоритетами своей деревни, посторонний — нет.
            var table = scene.realm.session().priorities();
            int fallback = PriorityTable.DEFAULTS.priority(NeedKind.FOOD);
            helper.assertTrue(scene.command(winner, "aul mayor") == 1 && scene.command(winner, "aul mayor priority") == 1 && scene.command(winner, "aul mayor plan") == 1,
                    "The mayor sees the powers, priorities and plan");
            helper.assertTrue(scene.command(voters.get(0), "aul mayor") == 0 && scene.command(voters.get(0), "aul mayor priority") == 0
                    && scene.command(voters.get(0), "aul mayor plan") == 0, "A non-mayor sees nothing");
            helper.assertTrue(scene.command(winner, "aul mayor priority food 800") == 1 && table.table(village.id()).priority(NeedKind.FOOD) == 800, "Mayor sets food to 800");
            helper.assertTrue(scene.command(voters.get(0), "aul mayor priority food 100") == 0 && table.table(village.id()).priority(NeedKind.FOOD) == 800,
                    "A non-mayor cannot change it");
            helper.assertTrue(scene.command(winner, "aul mayor priority reset") == 1 && table.table(village.id()).priority(NeedKind.FOOD) == fallback, "Reset returns the default");
            ModConstants.LOGGER.info("[AUL Colonies test] Player election: player wins 4 votes against 3 residents, deputy {} holds the tag, mayor set food 800 and reset", deputy);
            scene.pass();
        });
    }

    // --- G3: заместитель ---

    /** Мэр-житель погиб посреди срока: на следующей проверке должность занимает заместитель, назначенный на выборах. */
    @GameTest(structure = ARENA, environment = REALM, maxTicks = 100)
    public void deputyTakesTheOfficeWhenTheResidentMayorDies(GameTestHelper helper) {
        var scene = new Scene(helper, 100);
        scene.village(24, 24, 16);
        var adults = scene.adults(4);
        scene.at(5, () -> {
            scene.evaluate();
            scene.rewind(7);
            scene.evaluate();
            var mayorId = scene.holders().getFirst();
            var deputy = scene.data().deputy().orElseThrow();
            helper.assertTrue(!deputy.equals(mayorId), "The deputy is another resident");
            adults.stream().filter(villager -> villager.getUUID().equals(mayorId)).findFirst().orElseThrow().discard();
            scene.evaluate();
            helper.assertTrue(scene.holders().equals(List.of(deputy)), "The deputy took the office: " + scene.holders() + " vs " + deputy);
            helper.assertTrue(scene.data().term() == 2, "Mid-term: no new election, term " + scene.data().term());
            ModConstants.LOGGER.info("[AUL Colonies test] Deputy: mayor {} died mid-term, deputy {} holds the tag", mayorId, deputy);
            scene.pass();
        });
    }

    // --- G4: границы полномочий ---

    /**
     * Две соседние деревни, мэры-игроки у каждой. Мэр меняет приоритет своей деревни и не меняет чужую (ни стоя в ней, ни вне
     * деревень); посторонний игрок и консоль отклоняются; после смены мэра прежний теряет полномочия сразу, новый получает;
     * оператор по-прежнему управляет любой деревней командой {@code /aul village priority}.
     */
    @GameTest(structure = ARENA, environment = REALM, maxTicks = 100)
    public void mayorPlayerGovernsOnlyTheOwnVillage(GameTestHelper helper) {
        var scene = new Scene(helper, 100);
        var first = scene.village(12, 24, 8);
        var second = scene.village(36, 24, 8);
        var one = scene.player();
        var two = scene.player();
        var third = scene.player();
        var table = scene.realm.session().priorities();
        int fallback = PriorityTable.DEFAULTS.priority(NeedKind.FOOD);
        scene.at(5, () -> {
            scene.elect(first, one);
            scene.elect(second, two);
            scene.stand(one, 12, 24);
            scene.stand(two, 36, 24);
            scene.stand(third, 12, 26);
            helper.assertTrue(scene.command(one, "aul mayor") == 1 && scene.command(one, "aul mayor priority") == 1 && scene.command(one, "aul mayor plan") == 1,
                    "The mayor of the first village governs it");
            helper.assertTrue(scene.command(one, "aul mayor priority food 800") == 1 && table.table(first.id()).priority(NeedKind.FOOD) == 800
                    && table.table(second.id()).priority(NeedKind.FOOD) == fallback, "Only the first village changed");
            helper.assertTrue(scene.command(third, "aul mayor") == 0 && scene.command(third, "aul mayor priority food 900") == 0
                    && scene.command(third, "aul mayor priority reset") == 0 && scene.command(third, "aul mayor plan") == 0
                    && table.table(first.id()).priority(NeedKind.FOOD) == 800, "A player who is not the mayor cannot govern");
            // Чужая деревня и пространство вне деревень.
            scene.stand(one, 36, 26);
            helper.assertTrue(scene.command(one, "aul mayor priority food 100") == 0 && scene.command(one, "aul mayor") == 0
                    && table.table(second.id()).priority(NeedKind.FOOD) == fallback && table.table(first.id()).priority(NeedKind.FOOD) == 800,
                    "The mayor of one village cannot govern the neighbour");
            scene.stand(one, 24, 40);
            helper.assertTrue(scene.command(one, "aul mayor priority food 100") == 0 && table.table(first.id()).priority(NeedKind.FOOD) == 800,
                    "Outside every village there is nothing to govern");
            // Мэр второй деревни — только вторая.
            helper.assertTrue(scene.command(two, "aul mayor priority wood 300") == 1 && table.table(second.id()).priority(NeedKind.WOOD) == 300
                    && table.table(first.id()).priority(NeedKind.WOOD) == PriorityTable.DEFAULTS.priority(NeedKind.WOOD), "The second mayor governs the second village");
            // Консоль: команду выполняет игрок.
            var console = scene.server.createCommandSourceStack();
            helper.assertTrue(scene.run(console, "aul mayor priority food 100") == 0 && table.table(first.id()).priority(NeedKind.FOOD) == 800, "The console is refused");
            // Новые выборы: полномочия прежнего мэра исчезают сразу.
            scene.stand(one, 12, 24);
            scene.elect(first, third);
            helper.assertTrue(scene.command(one, "aul mayor priority food 100") == 0 && scene.command(third, "aul mayor priority food 100") == 1
                    && table.table(first.id()).priority(NeedKind.FOOD) == 100, "The new mayor governs, the former one does not");
            // Оператор управляет любой деревней по UUID.
            helper.assertTrue(scene.run(console, "aul village priority food 650 " + second.id().value()) == 1 && table.table(second.id()).priority(NeedKind.FOOD) == 650,
                    "The operator still changes any village");
            ModConstants.LOGGER.info("[AUL Colonies test] Mayor powers: own village changed, neighbour/outside/non-mayor/console refused, operator unaffected");
            scene.pass();
        });
    }

    // --- вспомогательное ---

    private static final class Scene {
        final GameTestHelper helper;
        final ServerLevel level;
        final MinecraftServer server;
        final RealRealm.Realm realm;
        final List<Village> villages = new ArrayList<>();
        final List<Villager> residents = new ArrayList<>();
        Village village;
        private boolean released;

        Scene(GameTestHelper helper, int maxTicks) {
            this.helper = helper;
            this.level = helper.getLevel();
            this.server = level.getServer();
            for (int x = 0; x < 48; x++) {
                for (int z = 0; z < 48; z++) helper.setBlock(new BlockPos(x, 0, z), Blocks.STONE);
            }
            this.realm = RealRealm.acquire(server, maxTicks);
        }

        /** Деревня с центром в относительной точке арены; вложение выборов на её чанке очищено. */
        Village village(int x, int z, int radius) {
            var center = helper.absolutePos(new BlockPos(x, 1, z));
            var created = new Village(VillageId.create(), new VillageLocation(level.dimension().identifier().toString(),
                    center.getX(), center.getY(), center.getZ()), radius, Set.of(), VillageState.ACTIVE, 0);
            realm.session().villages().register(created);
            chunk(created).removeAttached(VillageElections.TYPE);
            villages.add(created);
            if (village == null) village = created;
            return created;
        }

        private LevelChunk chunk(Village target) {
            var chunk = level.getChunkSource().getChunkNow(target.center().x() >> 4, target.center().z() >> 4);
            helper.assertTrue(chunk != null, "The chunk of the village centre must be loaded");
            return chunk;
        }

        /** Взрослые жители без ИИ с именами, домашней деревней и закреплением (планировщик ролей их не трогает). */
        List<Villager> adults(int count) {
            var list = new ArrayList<Villager>();
            for (int i = 0; i < count; i++) list.add(resident(NAMES[i], i, false));
            return list;
        }

        Villager baby(String name) { return resident(name, 5, true); }

        private Villager resident(String name, int index, boolean baby) {
            var villager = helper.spawn(EntityType.VILLAGER, new BlockPos(18 + index * 2, 1, 20));
            villager.setNoAi(true);
            villager.setPersistenceRequired();
            villager.setCustomName(Component.literal(name));
            if (baby) villager.setAge(-24000);
            CitizenRoles.setHome(villager, village.id());
            CitizenRoles.setPinned(villager, true);
            residents.add(villager);
            return villager;
        }

        UUID id(String name) {
            return residents.stream().filter(villager -> villager.getCustomName().getString().equals(name)).findFirst().orElseThrow().getUUID();
        }

        void at(int tick, Runnable step) {
            helper.runAtTickTime(tick, () -> {
                try {
                    step.run();
                } catch (RuntimeException | Error e) {
                    finish();
                    throw e;
                }
            });
        }

        void pass() {
            finish();
            helper.succeed();
        }

        private void finish() {
            if (released) return;
            released = true;
            for (var each : villages) {
                var chunk = level.getChunkSource().getChunkNow(each.center().x() >> 4, each.center().z() >> 4);
                if (chunk != null) chunk.removeAttached(VillageElections.TYPE);
            }
            RealRealm.release(server);
        }

        ServerPlayer player() {
            var player = helper.makeMockServerPlayerInLevel();
            stand(player, 22, 22);
            return player;
        }

        void stand(ServerPlayer player, int x, int z) {
            var abs = helper.absolutePos(new BlockPos(x, 1, z));
            player.setPos(abs.getX() + 0.5, abs.getY(), abs.getZ() + 0.5);
        }

        long today() { return level.getGameTime() / VillageGovernance.DAY_TICKS; }

        Optional<VillageGovernance.Report> evaluate() {
            return realm.economy().governance().evaluate(level, realm.session(), realm.economy(), village);
        }

        VillageElections.Data data() {
            var data = chunk(village).getAttached(VillageElections.TYPE);
            helper.assertTrue(data != null, "The election state must exist");
            return data;
        }

        /** Сдвигает начало срока так, чтобы с него прошло {@code days} игровых дней. */
        void rewind(long days) {
            var data = data();
            chunk(village).setAttached(VillageElections.TYPE, new VillageElections.Data(data.term(), today() - days, data.streak(), data.mayor(),
                    data.deputy(), data.candidates(), data.votes()));
        }

        Optional<UUID> vote(ServerPlayer player) { return Optional.ofNullable(data().votes().get(player.getUUID())); }

        /** Игроки — члены деревни со стажем для кандидатуры (G2), как после {@code /aul village join} днём раньше. */
        void member(ServerPlayer... players) {
            var roster = chunk(village).getAttachedOrElse(VillageMembers.TYPE, Membership.Roster.EMPTY);
            for (var player : players) {
                roster = roster.with(Membership.Member.joined(player.getUUID(), player.getName().getString(), today() - Membership.CANDIDATE_DAYS));
                player.setAttached(VillageMembers.PLAYER, village.id().value());
            }
            chunk(village).setAttached(VillageMembers.TYPE, roster);
        }

        /** Игрок — избранный мэр деревни: как после выборов, состояние на чанке центра. */
        void elect(Village target, ServerPlayer player) {
            chunk(target).setAttached(VillageElections.TYPE, new VillageElections.Data(2, today(), 1,
                    Optional.of(new Election.Player(player.getUUID(), player.getName().getString(), 50)), Optional.empty(), List.of(), Map.of()));
        }

        /** Жители с тегом должности мэра. */
        List<UUID> holders() {
            return residents.stream().filter(villager -> villager.isAlive() && villager.getTags().contains(VillageGovernance.MAYOR_TAG))
                    .map(Villager::getUUID).toList();
        }

        int command(ServerPlayer player, String command) { return run(player.createCommandSourceStack(), command); }

        /** Текст, который команда отправила игроку (ответ команды и прямые сообщения), без отправки в сеть. */
        List<String> replies(CapturingPlayer player, String command) {
            player.take();
            var lines = new ArrayList<String>();
            var capture = new net.minecraft.commands.CommandSource() {
                @Override public void sendSystemMessage(net.minecraft.network.chat.Component message) { lines.add(message.getString()); }
                @Override public boolean acceptsSuccess() { return true; }
                @Override public boolean acceptsFailure() { return true; }
                @Override public boolean shouldInformAdmins() { return false; }
            };
            run(player.createCommandSourceStack().withSource(capture), command);
            lines.addAll(player.take());
            return lines;
        }

        int run(CommandSourceStack source, String command) {
            try {
                return server.getCommands().getDispatcher().execute(command, source);
            } catch (com.mojang.brigadier.exceptions.CommandSyntaxException e) {
                helper.fail("Command failed to run: " + command + ": " + e.getMessage());
                return -1;
            }
        }
    }
}

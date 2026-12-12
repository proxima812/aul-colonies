package net.aulcolonies.integration.fabric;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.governance.Approval;
import net.aulcolonies.governance.Election;
import net.aulcolonies.governance.MayorOffice;
import net.aulcolonies.governance.Membership;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageLocation;
import net.fabricmc.fabric.api.attachment.v1.AttachmentRegistry;
import net.fabricmc.fabric.api.attachment.v1.AttachmentType;
import net.minecraft.ChatFormatting;
import net.minecraft.core.UUIDUtil;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.entity.npc.villager.Villager;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Выборы мэра в игре (G3): срок, расписание, голоса игроков и подсчёт ({@link Election}). Раз в игровой день
 * {@link VillageGovernance} вызывает {@link #advance}: при наступлении дня выборов голоса жителей считаются по правилам
 * {@link Election}, голоса и заявки игроков берутся из хранилища, победитель становится мэром. В остальные дни
 * записывается одобрение мэра ({@link Approval}, G9); одобрение ниже порога три дня подряд отзывает мэра — досрочные
 * выборы на следующий день по тем же правилам, голосование игроков открыто в день отзыва.
 *
 * <p><b>Хранение:</b> {@link Data} лежит во вложении Fabric Data Attachment на чанке центра деревни и сохраняется вместе
 * с чанком — без новой схемы сохранений мода, как у {@link ProtectedBlocks}. Выбрано вместо тегов на
 * {@code minecraft:marker}: голоса и кандидаты — списки UUID с именами, а теги — плоские строки, которые пришлось бы
 * разбирать; вложение даёт типизированный Codec, не создаёт лишнюю сущность и читается без поиска по территории. Чанк центра
 * загружен, когда загружена территория (на неё опирается и {@link VillageGovernance}). Должность жителя-мэра по-прежнему
 * тег {@link VillageGovernance#MAYOR_TAG} на самом жителе.
 *
 * <p>Победил игрок: его UUID и имя в {@link Data#mayor()}, а тег должности получает NPC-заместитель — второй по голосам
 * житель; он принимает решения {@link net.aulcolonies.governance.MayorPolicy} за игрока; сам мэр-игрок управляет приоритетами
 * и смотрит план через {@code /aul mayor} ({@link net.aulcolonies.governance.OfficePowers}, {@link #playerMayor}).
 * Последний игровой день, когда мэр-игрок был на сервере, — {@link Data#seen()} ({@link #presence}); если его нет дольше
 * {@link Election#ABSENCE_DAYS} дней, заместитель — и. о. мэра с приоритетами, которые оставил игрок (G10), а вернувшийся
 * игрок снова управляет сам. Серверный поток.
 */
public final class VillageElections {
    /**
     * Отзыв мэра (G9): в сроке {@code term} одобрение было ниже порога {@link Approval#RECALL_DAYS} дня подряд (последний
     * замер — {@code state}); досрочные выборы — на следующий день после {@code state.day()}.
     */
    public record Recall(int term, Approval.State state) {
        public long electionDay() { return state.day() + 1; }
    }

    /**
     * Состояние выборов деревни: срок, мэр-игрок, заместитель, заявки и голоса игроков следующих выборов, последний замер
     * одобрения мэра и последний отзыв (G9; в мирах до G9 их нет).
     */
    public record Data(int term, long startDay, int streak, Optional<Election.Player> mayor, Optional<UUID> deputy,
                       List<Election.Player> candidates, Map<UUID, UUID> votes, Optional<Approval.State> approval,
                       Optional<Recall> recall, Optional<Long> seen) {
        static final Codec<Election.Player> PLAYER = RecordCodecBuilder.create(instance -> instance.group(
                UUIDUtil.CODEC.fieldOf("id").forGetter(Election.Player::id),
                Codec.STRING.fieldOf("name").forGetter(Election.Player::name),
                Codec.INT.fieldOf("reputation").forGetter(Election.Player::reputation)).apply(instance, Election.Player::new));
        static final Codec<Approval.Survey> SURVEY = RecordCodecBuilder.create(instance -> instance.group(
                Codec.INT.fieldOf("adults").forGetter(Approval.Survey::adults),
                Codec.INT.fieldOf("housed").forGetter(Approval.Survey::housed),
                Codec.BOOL.fieldOf("food").forGetter(Approval.Survey::food),
                Codec.BOOL.fieldOf("queue").forGetter(Approval.Survey::queue)).apply(instance, Approval.Survey::new));
        static final Codec<Approval.State> APPROVAL = RecordCodecBuilder.create(instance -> instance.group(
                Codec.LONG.fieldOf("day").forGetter(Approval.State::day),
                SURVEY.fieldOf("survey").forGetter(Approval.State::survey),
                Codec.INT.fieldOf("percent").forGetter(Approval.State::percent),
                Codec.INT.fieldOf("low_days").forGetter(Approval.State::lowDays)).apply(instance, Approval.State::new));
        static final Codec<Recall> RECALL = RecordCodecBuilder.create(instance -> instance.group(
                Codec.INT.fieldOf("term").forGetter(Recall::term),
                APPROVAL.fieldOf("approval").forGetter(Recall::state)).apply(instance, Recall::new));
        static final Codec<Data> CODEC = RecordCodecBuilder.create(instance -> instance.group(
                Codec.INT.fieldOf("term").forGetter(Data::term),
                Codec.LONG.fieldOf("start_day").forGetter(Data::startDay),
                Codec.INT.fieldOf("streak").forGetter(Data::streak),
                PLAYER.optionalFieldOf("mayor").forGetter(Data::mayor),
                UUIDUtil.CODEC.optionalFieldOf("deputy").forGetter(Data::deputy),
                PLAYER.listOf().fieldOf("candidates").forGetter(Data::candidates),
                Codec.unboundedMap(UUIDUtil.STRING_CODEC, UUIDUtil.CODEC).fieldOf("votes").forGetter(Data::votes),
                APPROVAL.optionalFieldOf("approval").forGetter(Data::approval),
                RECALL.optionalFieldOf("recall").forGetter(Data::recall),
                Codec.LONG.optionalFieldOf("seen").forGetter(Data::seen)).apply(instance, Data::new));

        public Data {
            candidates = List.copyOf(candidates);
            votes = Map.copyOf(votes);
        }

        /** Состояние без замера одобрения и отзыва (как в мирах до G9). */
        public Data(int term, long startDay, int streak, Optional<Election.Player> mayor, Optional<UUID> deputy,
                    List<Election.Player> candidates, Map<UUID, UUID> votes) {
            this(term, startDay, streak, mayor, deputy, candidates, votes, Optional.empty(), Optional.empty());
        }

        /** Состояние без дня последнего присутствия мэра-игрока (как в мирах до G10). */
        public Data(int term, long startDay, int streak, Optional<Election.Player> mayor, Optional<UUID> deputy,
                    List<Election.Player> candidates, Map<UUID, UUID> votes, Optional<Approval.State> approval, Optional<Recall> recall) {
            this(term, startDay, streak, mayor, deputy, candidates, votes, approval, recall, Optional.empty());
        }

        static Data fresh(long day) {
            return new Data(1, day, 1, Optional.empty(), Optional.empty(), List.of(), Map.of());
        }

        Data withCandidates(List<Election.Player> value) { return new Data(term, startDay, streak, mayor, deputy, value, votes, approval, recall, seen); }
        Data withVotes(Map<UUID, UUID> value) { return new Data(term, startDay, streak, mayor, deputy, candidates, value, approval, recall, seen); }
        Data withOffice(int streakValue, Optional<Election.Player> mayorValue, Optional<UUID> deputyValue) {
            return new Data(term, startDay, streakValue, mayorValue, deputyValue, candidates, votes, approval, recall, seen);
        }
        Data withSeen(Optional<Long> value) { return new Data(term, startDay, streak, mayor, deputy, candidates, votes, approval, recall, value); }

        /**
         * Сколько игровых дней мэра-игрока не было на сервере по сохранённому дню присутствия (G10); 0 — мэр-житель или день
         * ещё не записан (мир до G10).
         */
        public long absentDays(long day) {
            return mayor.isPresent() && seen.isPresent() ? Election.absentDays(seen.get(), day) : 0;
        }

        /** Мэра-игрока нет дольше {@link Election#ABSENCE_DAYS} дней: за него действует NPC-заместитель — и. о. (G10). */
        public boolean absent(long day) { return absentDays(day) > Election.ABSENCE_DAYS; }

        /** Отзыв в текущем сроке: досрочные выборы назначены. */
        public Optional<Recall> pendingRecall() { return recall.filter(value -> value.term() == term); }

        /** Текущий срок начался досрочными выборами после отзыва прежнего мэра. */
        public Optional<Recall> recalledBefore() { return recall.filter(value -> value.term() == term - 1); }

        /** Игровой день выборов: обычный ({@link Election#electionDay}) или досрочный после отзыва, если он раньше. */
        public long electionDay() {
            long regular = Election.electionDay(startDay);
            return pendingRecall().map(value -> Math.min(regular, value.electionDay())).orElse(regular);
        }

        /** Выборы пора проводить: наступил день выборов (или он пропущен, пока территория была не загружена). */
        public boolean due(long day) { return day >= electionDay(); }

        /** Окно голосования игроков — игровой день перед выборами (при отзыве — день отзыва). */
        public boolean votingOpen(long day) { return day == electionDay() - 1; }

        /** Через сколько игровых дней откроется окно голосования (0 — открыто или уже пора). */
        public long daysToVoting(long day) { return Math.max(0, electionDay() - 1 - day); }
    }

    /** Результат ежедневной проверки: состояние (пусто, если чанк центра не загружен) и житель, которого стоит оставить мэром. */
    record Outcome(Optional<Data> data, Optional<UUID> preferred) {}

    /** Бюллетень выборов: кандидаты и их имена. */
    private record Ballot(List<Election.Contender> contenders, Map<UUID, String> names, List<Election.Player> players) {}

    public static final AttachmentType<Data> TYPE = AttachmentRegistry.create(
            Identifier.fromNamespaceAndPath(ModConstants.MOD_ID, "election"), builder -> builder.persistent(Data.CODEC));
    static final int MAX_PLAYER_CANDIDATES = 8;
    static final int MAX_PLAYER_VOTES = 512;

    private VillageElections() {}

    /** Регистрирует тип вложения до загрузки миров. */
    public static void initialize() {}

    // ---- Ежедневная проверка (из VillageGovernance) ----

    /**
     * Читает состояние выборов (создаёт при первой проверке: первый срок идёт от сегодняшнего дня), а если наступил день
     * выборов — проводит их. Возвращает состояние и жителя, которого надо оставить мэром (победитель-житель или заместитель
     * при мэре-игроке; иначе — прежний мэр с тегом или заместитель при вакансии).
     */
    static Outcome advance(ServerLevel level, Village village, long today, List<Villager> all, Optional<UUID> tagged, Approval.Survey survey) {
        var chunk = chunk(level, village);
        if (chunk == null) return new Outcome(Optional.empty(), tagged);
        var data = chunk.getAttached(TYPE);
        if (data == null) {
            data = Data.fresh(today);
            chunk.setAttached(TYPE, data);
        }
        if (!data.due(today)) {
            var next = approve(level, village, data, today, survey);
            if (!next.equals(data)) chunk.setAttached(TYPE, next);
            if (next.absent(today) && !next.absent(today - 1)) leftActing(level, village, next, today);
            return new Outcome(Optional.of(next), tagged.or(next::deputy));
        }
        var early = data.pendingRecall().isPresent();
        var residents = residents(all);
        var incumbent = data.mayor().map(Election.Player::id).or(() -> tagged);
        var ballot = ballot(level, village, data, residents, incumbent);
        int nextTerm = data.term() + 1;
        var result = Election.count(village.id().value(), nextTerm, residents, ballot.contenders(), data.votes());
        // Новый срок — новый счёт одобрения: сегодняшний замер без дней ниже порога; отзыв остаётся для объяснения.
        var approval = Optional.of(new Approval.State(today, survey, Approval.percent(survey), 0));
        Data next;
        Optional<UUID> preferred;
        if (result.isEmpty()) {
            next = new Data(nextTerm, today, data.streak(), data.mayor(), data.deputy(), List.of(), Map.of(), approval, data.recall(), data.seen());
            preferred = tagged.or(data::deputy);
        } else {
            var winner = result.get().winner();
            boolean kept = incumbent.filter(winner.candidate()::equals).isPresent();
            var player = winner.player() ? ballot.players().stream().filter(entry -> entry.id().equals(winner.candidate())).findFirst() : Optional.<Election.Player>empty();
            var deputy = result.get().deputy();
            // G10: переизбранный мэр-игрок сохраняет день присутствия; новый отсчитывает отсутствие со дня победы.
            var seen = player.isEmpty() ? Optional.<Long>empty() : kept && data.seen().isPresent() ? data.seen() : Optional.of(today);
            next = new Data(nextTerm, today, kept ? data.streak() + 1 : 1, player, deputy, List.of(), Map.of(), approval, data.recall(), seen);
            preferred = player.isPresent() ? deputy : Optional.of(winner.candidate());
            announce(level, village, result.get(), ballot, nextTerm, early);
            ModConstants.LOGGER.info("[AUL Colonies] Village {} {}election, term {}: {} wins ({} votes), deputy {}", village.id().value(),
                    early ? "early " : "", nextTerm, winner.candidate(), winner.votes(), deputy.map(UUID::toString).orElse("none"));
        }
        chunk.setAttached(TYPE, next);
        return new Outcome(Optional.of(next), preferred);
    }

    /**
     * Замер одобрения за день (G9). Одобрение ниже порога {@link Approval#RECALL_DAYS} дня подряд отзывает мэра: досрочные
     * выборы назначаются на завтра, голосование игроков открыто сегодня, отозванный мэр теряет надбавку за стаж. Если
     * обычные выборы и так завтра, отзыв не нужен.
     */
    private static Data approve(ServerLevel level, Village village, Data data, long today, Approval.Survey survey) {
        var state = Approval.next(data.approval(), today, survey);
        var next = new Data(data.term(), data.startDay(), data.streak(), data.mayor(), data.deputy(), data.candidates(), data.votes(),
                Optional.of(state), data.recall(), data.seen());
        if (data.pendingRecall().isPresent() || !Approval.recall(state) || data.electionDay() <= today + 1) return next;
        next = new Data(data.term(), data.startDay(), 0, data.mayor(), data.deputy(), data.candidates(), data.votes(), Optional.of(state),
                Optional.of(new Recall(data.term(), state)), data.seen());
        ModConstants.LOGGER.info("[AUL Colonies] Village {}: mayor recalled on day {} (approval {}% for {} days), early election on day {}",
                village.id().value(), today, state.percent(), state.lowDays(), today + 1);
        for (var viewer : level.players()) {
            if (!CitizenController.inside(village, viewer.getBlockX(), viewer.getBlockZ())) continue;
            viewer.sendSystemMessage(Component.literal(PlayerText.village(viewer, village.id()) + PlayerText.t(viewer,
                    ": одобрение мэра ниже " + Approval.RECALL_PERCENT + "% " + state.lowDays() + " дня подряд (сейчас " + state.percent()
                            + "%) — мэр отозван. Досрочные выборы на рассвете, голосование открыто: /aul vote.",
                    ": mayor approval has been below " + Approval.RECALL_PERCENT + "% for " + state.lowDays() + " days (now " + state.percent()
                            + "%) — the mayor is recalled. Early election at dawn, voting is open: /aul vote.")).withStyle(ChatFormatting.GOLD));
        }
        return next;
    }

    /** После назначения: запоминает NPC-заместителя при мэре-игроке и сбрасывает стаж, если NPC-мэра заменили посреди срока. */
    static void acting(ServerLevel level, Village village, Optional<UUID> previousTagged, Optional<UUID> npcMayor) {
        var chunk = chunk(level, village);
        var data = chunk == null ? null : chunk.getAttached(TYPE);
        if (data == null) return;
        var updated = data;
        if (data.mayor().isPresent()) {
            if (!npcMayor.equals(data.deputy())) updated = data.withOffice(data.streak(), data.mayor(), npcMayor);
        } else {
            var deputy = data.deputy().filter(value -> !npcMayor.filter(value::equals).isPresent());
            int streak = previousTagged.isPresent() && !previousTagged.equals(npcMayor) ? 1 : data.streak();
            if (streak != data.streak() || !deputy.equals(data.deputy())) updated = data.withOffice(streak, data.mayor(), deputy);
        }
        if (!updated.equals(data)) chunk.setAttached(TYPE, updated);
    }

    // ---- И. о. при отсутствии мэра-игрока (G10) ----

    /**
     * Отмечает присутствие мэра-игрока: если он сейчас на сервере, днём последнего присутствия становится сегодняшний; если
     * дня ещё нет (мир до G10), отсчёт начинается сегодня. Вернувшийся после отсутствия мэр снова распоряжается сам — игроки
     * на территории получают сообщение. Вызывается каждые {@link VillageGovernance#CHECK_TICKS} тиков для деревень с
     * загруженной территорией и из {@code /aul mayor}; чанк центра не загружен — ничего не меняется.
     */
    public static void presence(ServerLevel level, Village village) {
        var chunk = chunk(level, village);
        var data = chunk == null ? null : chunk.getAttached(TYPE);
        if (data == null || data.mayor().isEmpty()) return;
        long today = level.getGameTime() / VillageGovernance.DAY_TICKS;
        var mayor = data.mayor().get();
        boolean online = level.getServer().getPlayerList().getPlayer(mayor.id()) != null;
        if (!online && data.seen().isPresent()) return;
        if (data.seen().filter(day -> day == today).isPresent()) return;
        boolean returned = online && data.absent(today);
        chunk.setAttached(TYPE, data.withSeen(Optional.of(today)));
        if (!returned) return;
        ModConstants.LOGGER.info("[AUL Colonies] Village {}: player mayor {} is back after {} days, the deputy no longer acts",
                village.id().value(), mayor.id(), data.absentDays(today));
        for (var viewer : level.players()) {
            if (!CitizenController.inside(village, viewer.getBlockX(), viewer.getBlockZ())) continue;
            viewer.sendSystemMessage(Component.literal(PlayerText.village(viewer, village.id()) + PlayerText.t(viewer,
                    ": мэр " + mayor.name() + " вернулся и снова управляет деревней (/aul mayor).",
                    ": mayor " + mayor.name() + " is back and governs the village again (/aul mayor).")).withStyle(ChatFormatting.GOLD));
        }
    }

    /**
     * Сколько дней отсутствует мэр-игрок, за которого сейчас действует и. о. (G10): мэр-игрок есть, его нет на сервере и нет
     * дольше {@link Election#ABSENCE_DAYS} дней; иначе 0.
     */
    public static long acting(MinecraftServer server, Data data, long today) {
        if (!data.absent(today)) return 0;
        return server.getPlayerList().getPlayer(data.mayor().get().id()) == null ? data.absentDays(today) : 0;
    }

    /** Мэр-игрок отсутствует уже больше {@link Election#ABSENCE_DAYS} дней: заместитель становится и. о., сообщение на территории. */
    private static void leftActing(ServerLevel level, Village village, Data data, long today) {
        var mayor = data.mayor().get();
        ModConstants.LOGGER.info("[AUL Colonies] Village {}: player mayor {} absent for {} days (last seen on day {}), deputy {} acts",
                village.id().value(), mayor.id(), data.absentDays(today), data.seen().orElse(today), data.deputy().map(UUID::toString).orElse("none"));
        for (var viewer : level.players()) {
            if (!CitizenController.inside(village, viewer.getBlockX(), viewer.getBlockZ())) continue;
            var deputy = data.deputy().map(id -> PlayerText.citizen(viewer, VillageBoard.citizenName(level, id)));
            viewer.sendSystemMessage(Component.literal(PlayerText.village(viewer, village.id()) + PlayerText.t(viewer,
                    ": мэра " + mayor.name() + " нет больше " + Election.ABSENCE_DAYS + " дн."
                            + deputy.map(value -> " — и. о. мэра " + value + ", с приоритетами, которые оставил мэр").orElse("") + ".",
                    ": mayor " + mayor.name() + " has been away for more than " + Election.ABSENCE_DAYS + " days"
                            + deputy.map(value -> " — " + value + " is acting mayor with the priorities the mayor left").orElse("") + "."))
                    .withStyle(ChatFormatting.GOLD));
        }
    }

    /** Текущее состояние выборов деревни для команд вне пакета; пусто, если измерение или чанк центра не загружены. */
    public static Optional<Data> current(MinecraftServer server, Village village) {
        var level = CitizenController.level(server, village);
        return level == null ? Optional.empty() : read(level, village);
    }

    /** Текущее состояние выборов деревни; пусто, если чанк центра не загружен или выборов ещё не было. */
    static Optional<Data> read(ServerLevel level, Village village) {
        var chunk = chunk(level, village);
        return chunk == null ? Optional.empty() : Optional.ofNullable(chunk.getAttached(TYPE));
    }

    /** UUID мэра-игрока деревни (G4); пусто, если мэр — житель, выборов ещё не было или чанк центра не загружен. */
    public static Optional<UUID> playerMayor(ServerLevel level, Village village) {
        return read(level, village).flatMap(Data::mayor).map(Election.Player::id);
    }

    /**
     * Игрок вышел из деревни (G2): снимаются его заявка, его голос и голоса за него; если он мэр-игрок, должность
     * освобождается — NPC-заместитель с тегом должности становится мэром до выборов, игроки на территории получают
     * сообщение. Возвращает, был ли игрок мэром. Чанк центра не загружен — ничего не меняется.
     */
    static boolean resign(ServerLevel level, Village village, UUID player, String name) {
        var chunk = chunk(level, village);
        var data = chunk == null ? null : chunk.getAttached(TYPE);
        if (data == null) return false;
        boolean mayor = data.mayor().filter(entry -> entry.id().equals(player)).isPresent();
        var candidates = data.candidates().stream().filter(entry -> !entry.id().equals(player)).toList();
        var votes = new HashMap<UUID, UUID>();
        data.votes().forEach((voter, target) -> { if (!voter.equals(player) && !target.equals(player)) votes.put(voter, target); });
        var next = new Data(data.term(), data.startDay(), mayor ? 1 : data.streak(), mayor ? Optional.empty() : data.mayor(), data.deputy(),
                candidates, votes, data.approval(), data.recall(), mayor ? Optional.empty() : data.seen());
        if (!next.equals(data)) chunk.setAttached(TYPE, next);
        if (mayor) {
            ModConstants.LOGGER.info("[AUL Colonies] Village {}: player mayor {} left, deputy {} acts", village.id().value(), player,
                    data.deputy().map(UUID::toString).orElse("none"));
            for (var viewer : level.players()) {
                if (!CitizenController.inside(village, viewer.getBlockX(), viewer.getBlockZ())) continue;
                var deputy = data.deputy().map(id -> PlayerText.citizen(viewer, VillageBoard.citizenName(level, id)));
                viewer.sendSystemMessage(Component.literal(PlayerText.village(viewer, village.id()) + PlayerText.t(viewer,
                        ": мэр " + name + " покинул деревню" + deputy.map(value -> "; должность у заместителя " + value).orElse("") + ".",
                        ": mayor " + name + " left the village" + deputy.map(value -> "; the deputy " + value + " takes office").orElse("") + "."))
                        .withStyle(ChatFormatting.GOLD));
            }
        }
        return mayor;
    }

    private static LevelChunk chunk(ServerLevel level, Village village) {
        return level.getChunkSource().getChunkNow(village.center().x() >> 4, village.center().z() >> 4);
    }

    private static List<MayorOffice.Candidate> residents(List<Villager> all) {
        return all.stream().map(villager -> new MayorOffice.Candidate(villager.getUUID(), !villager.isBaby())).toList();
    }

    /** Кандидаты-игроки: заявившие и действующий мэр-игрок; для тех, кто на сервере, репутация и имя свежие. */
    private static Ballot ballot(ServerLevel level, Village village, Data data, List<MayorOffice.Candidate> residents, Optional<UUID> incumbent) {
        var players = new LinkedHashMap<UUID, Election.Player>();
        for (var entry : Stream.concat(data.mayor().stream(), data.candidates().stream()).toList()) {
            var online = level.getServer().getPlayerList().getPlayer(entry.id());
            players.putIfAbsent(entry.id(), online == null ? entry
                    : new Election.Player(entry.id(), online.getName().getString(), VillageReputation.get(online, village.id())));
        }
        var contenders = Election.contenders(village.id().value(), incumbent, data.streak(), residents, players.values());
        var names = new HashMap<UUID, String>();
        for (var contender : contenders) {
            names.put(contender.id(), contender.player() ? players.get(contender.id()).name() : VillageBoard.citizenName(level, contender.id()));
        }
        return new Ballot(contenders, names, List.copyOf(players.values()));
    }

    private static String shown(ServerPlayer viewer, Ballot ballot, UUID id) {
        var name = ballot.names().getOrDefault(id, "?");
        var player = ballot.contenders().stream().anyMatch(contender -> contender.id().equals(id) && contender.player());
        return player ? name : PlayerText.citizen(viewer, name);
    }

    private static void announce(ServerLevel level, Village village, Election.Result result, Ballot ballot, int term, boolean early) {
        var winner = result.winner();
        var deputy = result.deputy();
        for (var viewer : level.players()) {
            if (!CitizenController.inside(village, viewer.getBlockX(), viewer.getBlockZ())) continue;
            boolean ru = PlayerText.russian(viewer);
            var text = new StringBuilder(PlayerText.village(viewer, village.id()))
                    .append(early ? (ru ? ": досрочные выборы мэра, срок " : ": early mayor election, term ") : (ru ? ": выборы мэра, срок " : ": mayor election, term "))
                    .append(term).append(ru ? ". Победил " : ". Winner: ").append(shown(viewer, ballot, winner.candidate()))
                    .append(winner.player() ? (ru ? " (игрок)" : " (player)") : "")
                    .append(" — ").append(winner.votes()).append(ru ? " гол." : " votes");
            if (winner.player() && deputy.isPresent()) {
                text.append(ru ? "; за мэра решает заместитель " : "; the deputy acts for the mayor: ").append(shown(viewer, ballot, deputy.get()));
            }
            viewer.sendSystemMessage(Component.literal(text.toString()).withStyle(ChatFormatting.GOLD));
        }
    }

    // ---- Команды игрока: /aul candidate, /aul vote [имя] ----

    private record Here(ServerLevel level, Village village, LevelChunk chunk, Data data, long today) {}

    /** Деревня, на территории которой стоит игрок, и её состояние выборов; при неудаче игроку уже сказано, почему. */
    private static Here here(ServerPlayer player, ModBootstrap bootstrap) {
        var session = bootstrap.session(player.level().getServer());
        if (session.isEmpty() || !bootstrap.config().general().enabled() || !(player.level() instanceof ServerLevel level)) {
            tell(player, ChatFormatting.RED, "AUL Colonies: серверная сессия ещё не запущена.", "AUL Colonies: the server session has not started yet.");
            return null;
        }
        var village = session.get().villages().findContaining(new VillageLocation(level.dimension().identifier().toString(),
                player.getBlockX(), player.getBlockY(), player.getBlockZ()));
        if (village.isEmpty() || village.get().state() != net.aulcolonies.village.VillageState.ACTIVE) {
            tell(player, ChatFormatting.RED, "Выборы проходят на территории деревни: подойдите к ней.", "Elections are held on village territory: go to a village.");
            return null;
        }
        var chunk = chunk(level, village.get());
        if (chunk == null) {
            tell(player, ChatFormatting.RED, "Деревня ещё не загружена: подойдите ближе к её центру.", "The village is not loaded yet: move closer to its center.");
            return null;
        }
        long today = level.getGameTime() / VillageGovernance.DAY_TICKS;
        var data = chunk.getAttached(TYPE);
        if (data == null) {
            data = Data.fresh(today);
            chunk.setAttached(TYPE, data);
        }
        return new Here(level, village.get(), chunk, data, today);
    }

    private static void tell(ServerPlayer player, ChatFormatting color, String ru, String en) {
        player.sendSystemMessage(Component.literal(PlayerText.t(player, ru, en)).withStyle(color));
    }

    private static Ballot ballot(Here here) {
        var all = VillageGovernance.villagers(here.level(), here.village());
        var incumbent = here.data().mayor().map(Election.Player::id).or(() -> VillageGovernance.holder(all));
        return ballot(here.level(), here.village(), here.data(), residents(all), incumbent);
    }

    /**
     * {@code /aul candidate}: заявить себя кандидатом на ближайших выборах; нужны членство в деревне не меньше
     * {@link Membership#CANDIDATE_DAYS} дн. (G2) и репутация у деревни не ниже порога.
     */
    public static int candidate(ServerPlayer player, ModBootstrap bootstrap) {
        var here = here(player, bootstrap);
        if (here == null) return 0;
        var roster = VillageMembers.read(here.level(), here.village()).orElse(Membership.Roster.EMPTY);
        if (!roster.contains(player.getUUID())) {
            tell(player, ChatFormatting.RED, "Баллотироваться могут члены деревни: вступите командой /aul village join.",
                    "Only village members can stand: join with /aul village join.");
            return 0;
        }
        if (!Membership.canStand(roster, player.getUUID(), here.today())) {
            tell(player, ChatFormatting.RED, "Баллотироваться можно после " + Membership.CANDIDATE_DAYS + " дн. членства в деревне.",
                    "You can stand after " + Membership.CANDIDATE_DAYS + " day(s) of village membership.");
            return 0;
        }
        int reputation = VillageReputation.get(player, here.village().id());
        if (!Election.canStand(reputation)) {
            tell(player, ChatFormatting.RED, "Чтобы баллотироваться, нужна репутация у деревни не ниже " + Election.MIN_PLAYER_REPUTATION
                            + " (у вас " + reputation + "): помогайте деревне.",
                    "You need at least " + Election.MIN_PLAYER_REPUTATION + " reputation with the village to stand (yours: " + reputation + "): help the village.");
            return 0;
        }
        boolean mayor = here.data().mayor().filter(entry -> entry.id().equals(player.getUUID())).isPresent();
        if (mayor || here.data().candidates().stream().anyMatch(entry -> entry.id().equals(player.getUUID()))) {
            tell(player, ChatFormatting.YELLOW, "Вы уже в списке кандидатов.", "You are already on the candidate list.");
            return 0;
        }
        if (here.data().candidates().size() >= MAX_PLAYER_CANDIDATES) {
            tell(player, ChatFormatting.RED, "Список кандидатов-игроков заполнен (" + MAX_PLAYER_CANDIDATES + ").",
                    "The player candidate list is full (" + MAX_PLAYER_CANDIDATES + ").");
            return 0;
        }
        var list = new ArrayList<>(here.data().candidates());
        list.add(new Election.Player(player.getUUID(), player.getName().getString(), reputation));
        here.chunk().setAttached(TYPE, here.data().withCandidates(list));
        long days = here.data().electionDay() - here.today();
        player.sendSystemMessage(Component.literal(PlayerText.village(player, here.village().id()) + PlayerText.t(player,
                ": вы кандидат на выборах мэра (через " + days + " дн.). Голосование — в последний день срока: /aul vote.",
                ": you are a candidate in the mayor election (in " + days + " days). Voting opens on the last day of the term: /aul vote."))
                .withStyle(ChatFormatting.GREEN));
        return 1;
    }

    /** {@code /aul vote [имя]}: без имени — кандидаты и состояние голосования; с именем — отдать голос (один на UUID). */
    public static int vote(ServerPlayer player, ModBootstrap bootstrap, String name) {
        var here = here(player, bootstrap);
        if (here == null) return 0;
        var data = here.data();
        var ballot = ballot(here);
        boolean open = data.votingOpen(here.today());
        if (name == null || name.isBlank()) {
            list(player, here, ballot, open);
            return 1;
        }
        if (!VillageMembers.member(here.level(), here.village(), player.getUUID())) {
            tell(player, ChatFormatting.RED, "Голосуют члены деревни: вступите командой /aul village join.",
                    "Only village members vote: join with /aul village join.");
            return 0;
        }
        if (!open) {
            long days = data.daysToVoting(here.today());
            tell(player, ChatFormatting.YELLOW, "Голосование ещё не открыто: оно идёт в последний день срока (через " + days + " дн.).",
                    "Voting is not open yet: it runs on the last day of the term (in " + days + " days).");
            return 0;
        }
        var target = match(player, ballot, name.trim());
        if (target.isEmpty()) {
            tell(player, ChatFormatting.RED, "Нет такого кандидата (или имя неоднозначно): /aul vote без имени покажет список.",
                    "No such candidate (or the name is ambiguous): /aul vote without a name lists them.");
            return 0;
        }
        var votes = new HashMap<>(data.votes());
        if (!votes.containsKey(player.getUUID()) && votes.size() >= MAX_PLAYER_VOTES) {
            tell(player, ChatFormatting.RED, "Слишком много голосов игроков для одной деревни.", "Too many player votes for one village.");
            return 0;
        }
        var previous = votes.put(player.getUUID(), target.get());
        here.chunk().setAttached(TYPE, data.withVotes(votes));
        var shown = shown(player, ballot, target.get());
        player.sendSystemMessage(Component.literal(PlayerText.village(player, here.village().id()) + PlayerText.t(player,
                previous == null ? ": ваш голос за " + shown + " учтён; его можно изменить до рассвета."
                        : ": ваш голос перенесён на " + shown + ".",
                previous == null ? ": your vote for " + shown + " is counted; you can change it until dawn."
                        : ": your vote moved to " + shown + ".")).withStyle(ChatFormatting.GREEN));
        return 1;
    }

    /** Имена кандидатов для подсказок команды; пусто, если игрок не на территории деревни. */
    public static List<String> names(ServerPlayer player, ModBootstrap bootstrap) {
        var session = bootstrap.session(player.level().getServer());
        if (session.isEmpty() || !(player.level() instanceof ServerLevel level)) return List.of();
        var village = session.get().villages().findContaining(new VillageLocation(level.dimension().identifier().toString(),
                player.getBlockX(), player.getBlockY(), player.getBlockZ()));
        var chunk = village.map(value -> chunk(level, value)).orElse(null);
        var data = chunk == null ? null : chunk.getAttached(TYPE);
        if (data == null) return List.of();
        var ballot = ballot(new Here(level, village.get(), chunk, data, level.getGameTime() / VillageGovernance.DAY_TICKS));
        return ballot.contenders().stream().map(contender -> shown(player, ballot, contender.id())).toList();
    }

    private static Optional<UUID> match(ServerPlayer viewer, Ballot ballot, String input) {
        var lower = input.toLowerCase(Locale.ROOT);
        var exact = ballot.contenders().stream().filter(contender -> {
            var raw = ballot.names().getOrDefault(contender.id(), "");
            return raw.equalsIgnoreCase(input) || shown(viewer, ballot, contender.id()).equalsIgnoreCase(input);
        }).toList();
        if (exact.size() == 1) return Optional.of(exact.getFirst().id());
        if (!exact.isEmpty()) return Optional.empty();
        var prefix = ballot.contenders().stream().filter(contender -> ballot.names().getOrDefault(contender.id(), "").toLowerCase(Locale.ROOT).startsWith(lower)
                || shown(viewer, ballot, contender.id()).toLowerCase(Locale.ROOT).startsWith(lower)).toList();
        return prefix.size() == 1 ? Optional.of(prefix.getFirst().id()) : Optional.empty();
    }

    private static void list(ServerPlayer player, Here here, Ballot ballot, boolean open) {
        var data = here.data();
        boolean ru = PlayerText.russian(player);
        long days = data.electionDay() - here.today();
        player.sendSystemMessage(Component.literal(PlayerText.village(player, here.village().id()) + (ru ? ": срок мэра " : ": mayor term ") + data.term()
                + (data.pendingRecall().isPresent() ? (ru ? ", мэр отозван — досрочные выборы " : ", the mayor is recalled — early election ")
                : (ru ? ", выборы " : ", election ")) + (days <= 0 ? (ru ? "на рассвете" : "at dawn") : (ru ? "через " + days + " дн." : "in " + days + " days"))
                + (open ? (ru ? ". Голосование открыто!" : ". Voting is open!") : (ru ? ". Голосование — в последний день срока."
                : ". Voting runs on the last day of the term."))).withStyle(open ? ChatFormatting.GOLD : ChatFormatting.YELLOW));
        var mine = data.votes().get(player.getUUID());
        if (ballot.contenders().isEmpty()) {
            player.sendSystemMessage(Component.literal(ru ? "Кандидатов пока нет." : "No candidates yet.").withStyle(ChatFormatting.GRAY));
        }
        for (var contender : ballot.contenders()) {
            int playerVotes = (int) data.votes().values().stream().filter(contender.id()::equals).count();
            player.sendSystemMessage(Component.literal("• " + shown(player, ballot, contender.id()) + " — "
                    + (contender.player() ? (ru ? "игрок" : "player") : (ru ? "житель" : "resident"))
                    + (ru ? ", оценка " : ", rating ") + contender.rating() + (ru ? ", голосов игроков " : ", player votes ") + playerVotes
                    + (contender.id().equals(mine) ? (ru ? " ← ваш голос" : " ← your vote") : "")));
        }
        player.sendSystemMessage(Component.literal(ru ? "Голосуют и баллотируются члены деревни (/aul village join). Голосовать: /aul vote <имя>. "
                + "Баллотироваться: /aul candidate (членство от " + Membership.CANDIDATE_DAYS + " дн., репутация у деревни от "
                + Election.MIN_PLAYER_REPUTATION + "). Один голос на игрока; голос равен голосу жителя."
                : "Village members vote and stand (/aul village join). Vote: /aul vote <name>. Stand: /aul candidate (membership "
                + Membership.CANDIDATE_DAYS + "+ day(s), reputation with the village " + Election.MIN_PLAYER_REPUTATION
                + "+). One vote per player, worth one resident's vote.").withStyle(ChatFormatting.GRAY));
    }
}

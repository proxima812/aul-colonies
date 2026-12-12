package net.aulcolonies.integration.fabric;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.governance.Approval;
import net.aulcolonies.governance.Districts;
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
import java.util.OptionalInt;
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
 * игрок снова управляет сам.
 *
 * <p><b>Участки города (G13):</b> у каждого участка ({@link VillageDistricts}) свои выборы, мэр и заместитель — место выборов
 * {@link Seat}. Участок с колоколом (к нему относится центр поселения) продолжает выборы деревни в прежнем вложении
 * {@link #TYPE}; остальные участки — во вложении {@link #CITY} рядом, привязанном к делению (день и число участков): при новом
 * делении их выборы начинаются заново ({@link #redivided}). У деревни (один участок) вложения {@link #CITY} нет, и всё работает
 * как до G13. Голосуют и выдвигаются жители участка (по кровати-дому) и члены деревни, стоящие в участке; у игрока один голос и
 * одна кандидатура на весь город. Серверный поток.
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

    /**
     * Место выборов (G13): {@code district} 0 — деревня целиком (один участок, как до G13), иначе номер участка города;
     * {@code bell} — участок с колоколом (и деревня): его состояние в прежнем вложении {@link #TYPE}; {@code day} и {@code count}
     * — деление города ({@link VillageDistricts.Data}), к которому относится состояние остальных участков.
     */
    public record Seat(int district, boolean bell, long day, int count) {
        public static final Seat VILLAGE = new Seat(0, true, 0, 1);

        /** Участок города, а не деревня целиком. */
        public boolean city() { return district > 0; }
    }

    /** Выборы одного участка города без колокола (G13). */
    public record DistrictTerm(int district, Data data) {
        static final Codec<DistrictTerm> CODEC = RecordCodecBuilder.create(instance -> instance.group(
                Codec.INT.fieldOf("district").forGetter(DistrictTerm::district),
                Data.CODEC.fieldOf("election").forGetter(DistrictTerm::data)).apply(instance, DistrictTerm::new));
    }

    /**
     * Выборы участков города без колокола (G13) и деление, к которому они относятся: день деления и число участков. Деление
     * сменилось — состояние не подходит ({@link #matches}) и снимается.
     */
    public record CityTerms(long day, int count, List<DistrictTerm> terms) {
        static final Codec<CityTerms> CODEC = RecordCodecBuilder.create(instance -> instance.group(
                Codec.LONG.fieldOf("day").forGetter(CityTerms::day),
                Codec.INT.fieldOf("count").forGetter(CityTerms::count),
                DistrictTerm.CODEC.sizeLimitedListOf(Districts.MAX_DISTRICTS).fieldOf("terms").forGetter(CityTerms::terms))
                .apply(instance, CityTerms::new));

        public CityTerms {
            terms = List.copyOf(terms);
        }

        boolean matches(long divisionDay, int divisionCount) { return day == divisionDay && count == divisionCount; }

        Optional<Data> get(int district) {
            return terms.stream().filter(term -> term.district() == district).map(DistrictTerm::data).findFirst();
        }

        CityTerms with(int district, Data data) {
            var list = new ArrayList<DistrictTerm>();
            for (var term : terms) if (term.district() != district) list.add(term);
            list.add(new DistrictTerm(district, data));
            list.sort(java.util.Comparator.comparingInt(DistrictTerm::district));
            return new CityTerms(day, count, list);
        }
    }

    /** Результат ежедневной проверки: состояние (пусто, если чанк центра не загружен) и житель, которого стоит оставить мэром. */
    record Outcome(Optional<Data> data, Optional<UUID> preferred) {}

    /** Бюллетень выборов: кандидаты и их имена. */
    private record Ballot(List<Election.Contender> contenders, Map<UUID, String> names, List<Election.Player> players) {}

    public static final AttachmentType<Data> TYPE = AttachmentRegistry.create(
            Identifier.fromNamespaceAndPath(ModConstants.MOD_ID, "election"), builder -> builder.persistent(Data.CODEC));
    /** Выборы участков города без колокола (G13); у деревни вложения нет. */
    public static final AttachmentType<CityTerms> CITY = AttachmentRegistry.create(
            Identifier.fromNamespaceAndPath(ModConstants.MOD_ID, "district_elections"), builder -> builder.persistent(CityTerms.CODEC));
    static final int MAX_PLAYER_CANDIDATES = 8;
    static final int MAX_PLAYER_VOTES = 512;

    private VillageElections() {}

    /** Регистрирует типы вложений до загрузки миров. */
    public static void initialize() {}

    // ---- Места выборов: деревня или участки города (G13) ----

    /** Места выборов поселения: деревня — одно ({@link Seat#VILLAGE}); город — по участку, по номеру. */
    public static List<Seat> seats(ServerLevel level, Village village) {
        return VillageDistricts.read(level, village).map(division -> seats(division, village)).orElse(List.of(Seat.VILLAGE));
    }

    /** Места выборов города по делению: по участку, по номеру; участок с колоколом отмечен. */
    static List<Seat> seats(VillageDistricts.Data division, Village village) {
        int bell = VillageDistricts.bell(division, village);
        return division.districts().stream().map(district -> new Seat(district.index(), district.index() == bell, division.day(), division.count())).toList();
    }

    /** Место выборов в точке территории: деревня целиком или участок города, к которому относится точка. */
    private static Seat seatAt(ServerLevel level, Village village, int x, int z) {
        var division = VillageDistricts.read(level, village);
        if (division.isEmpty()) return Seat.VILLAGE;
        return seats(division.get(), village).get(Districts.locate(division.get().districts(), x, z) - 1);
    }

    /** Жители места выборов: у деревни — все, у участка — те, чья кровать-дом (без неё — место, где стоят) в участке. */
    static List<Villager> inSeat(ServerLevel level, Village village, Seat seat, List<Villager> all) {
        if (!seat.city()) return all;
        var division = VillageDistricts.read(level, village);
        if (division.isEmpty()) return all;
        return all.stream().filter(villager -> VillageDistricts.district(level, division.get(), villager) == seat.district()).toList();
    }

    /** Состояние выборов места для команд вне пакета; пусто, если измерение или чанк центра не загружены. */
    public static Optional<Data> current(MinecraftServer server, Village village, Seat seat) {
        var level = CitizenController.level(server, village);
        return level == null ? Optional.empty() : read(level, village, seat);
    }

    /** Состояние выборов места; пусто, если чанк центра не загружен или выборов там ещё не было. */
    public static Optional<Data> read(ServerLevel level, Village village, Seat seat) {
        var chunk = chunk(level, village);
        return chunk == null ? Optional.empty() : Optional.ofNullable(get(chunk, seat));
    }

    private static Data get(LevelChunk chunk, Seat seat) {
        if (seat.bell()) return chunk.getAttached(TYPE);
        var city = chunk.getAttached(CITY);
        return city == null || !city.matches(seat.day(), seat.count()) ? null : city.get(seat.district()).orElse(null);
    }

    private static void set(LevelChunk chunk, Seat seat, Data data) {
        if (seat.bell()) {
            chunk.setAttached(TYPE, data);
            return;
        }
        var city = chunk.getAttached(CITY);
        if (city == null || !city.matches(seat.day(), seat.count())) city = new CityTerms(seat.day(), seat.count(), List.of());
        chunk.setAttached(CITY, city.with(seat.district(), data));
    }

    /** Название места для сообщений игроку: имя деревни, у участка города — с номером участка. */
    private static String where(ServerPlayer viewer, Village village, Seat seat) {
        return PlayerText.village(viewer, village.id()) + (seat.city() ? PlayerText.t(viewer, ", участок №", ", district #") + seat.district() : "");
    }

    /** Место выборов для журнала сервера. */
    private static String logged(Village village, Seat seat) {
        return village.id().value() + (seat.city() ? " district " + seat.district() : "");
    }

    /**
     * Деление города изменилось или город снова деревня (G13): выборы участков без колокола от прежнего деления снимаются —
     * при следующей проверке участки начинают первый срок, мэр — житель участка с тегом должности или с наибольшей оценкой.
     * Мэры-игроки этих участков теряют должность; игроки на территории получают сообщение. Участок с колоколом продолжает
     * выборы деревни.
     */
    static void redivided(ServerLevel level, Village village, Optional<VillageDistricts.Data> division) {
        var chunk = chunk(level, village);
        var city = chunk == null ? null : chunk.getAttached(CITY);
        if (city == null || division.filter(value -> city.matches(value.day(), value.count())).isPresent()) return;
        chunk.removeAttached(CITY);
        for (var term : city.terms()) {
            if (term.data().mayor().isEmpty()) continue;
            var mayor = term.data().mayor().get();
            ModConstants.LOGGER.info("[AUL Colonies] Village {}: districts redrawn, player mayor {} of district {} leaves office",
                    village.id().value(), mayor.id(), term.district());
            for (var viewer : level.players()) {
                if (!CitizenController.inside(village, viewer.getBlockX(), viewer.getBlockZ())) continue;
                viewer.sendSystemMessage(Component.literal(PlayerText.village(viewer, village.id()) + PlayerText.t(viewer,
                        ": участки города перекроены — " + mayor.name() + " больше не мэр участка №" + term.district() + "; выборы участков начинаются заново.",
                        ": the city districts were redrawn — " + mayor.name() + " is no longer mayor of district #" + term.district()
                                + "; district elections start over.")).withStyle(ChatFormatting.GOLD));
            }
        }
        ModConstants.LOGGER.info("[AUL Colonies] Village {}: district elections reset ({} districts now)", village.id().value(),
                division.map(value -> value.districts().size()).orElse(1));
    }

    // ---- Ежедневная проверка (из VillageGovernance) ----

    /**
     * Читает состояние выборов (создаёт при первой проверке: первый срок идёт от сегодняшнего дня), а если наступил день
     * выборов — проводит их. Возвращает состояние и жителя, которого надо оставить мэром (победитель-житель или заместитель
     * при мэре-игроке; иначе — прежний мэр с тегом или заместитель при вакансии). {@code seat} — деревня или участок города
     * (G13), {@code all} — его жители, {@code survey} — его показатели одобрения.
     */
    static Outcome advance(ServerLevel level, Village village, Seat seat, long today, List<Villager> all, Optional<UUID> tagged, Approval.Survey survey) {
        var chunk = chunk(level, village);
        if (chunk == null) return new Outcome(Optional.empty(), tagged);
        var data = get(chunk, seat);
        if (data == null) {
            data = Data.fresh(today);
            set(chunk, seat, data);
        }
        if (!data.due(today)) {
            var next = approve(level, village, seat, data, today, survey);
            if (!next.equals(data)) set(chunk, seat, next);
            if (next.absent(today) && !next.absent(today - 1)) leftActing(level, village, seat, next, today);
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
            announce(level, village, seat, result.get(), ballot, nextTerm, early);
            ModConstants.LOGGER.info("[AUL Colonies] Village {} {}election, term {}: {} wins ({} votes), deputy {}", logged(village, seat),
                    early ? "early " : "", nextTerm, winner.candidate(), winner.votes(), deputy.map(UUID::toString).orElse("none"));
        }
        set(chunk, seat, next);
        return new Outcome(Optional.of(next), preferred);
    }

    /**
     * Замер одобрения за день (G9). Одобрение ниже порога {@link Approval#RECALL_DAYS} дня подряд отзывает мэра: досрочные
     * выборы назначаются на завтра, голосование игроков открыто сегодня, отозванный мэр теряет надбавку за стаж. Если
     * обычные выборы и так завтра, отзыв не нужен.
     */
    private static Data approve(ServerLevel level, Village village, Seat seat, Data data, long today, Approval.Survey survey) {
        var state = Approval.next(data.approval(), today, survey);
        var next = new Data(data.term(), data.startDay(), data.streak(), data.mayor(), data.deputy(), data.candidates(), data.votes(),
                Optional.of(state), data.recall(), data.seen());
        if (data.pendingRecall().isPresent() || !Approval.recall(state) || data.electionDay() <= today + 1) return next;
        next = new Data(data.term(), data.startDay(), 0, data.mayor(), data.deputy(), data.candidates(), data.votes(), Optional.of(state),
                Optional.of(new Recall(data.term(), state)), data.seen());
        ModConstants.LOGGER.info("[AUL Colonies] Village {}: mayor recalled on day {} (approval {}% for {} days), early election on day {}",
                logged(village, seat), today, state.percent(), state.lowDays(), today + 1);
        for (var viewer : level.players()) {
            if (!CitizenController.inside(village, viewer.getBlockX(), viewer.getBlockZ())) continue;
            viewer.sendSystemMessage(Component.literal(where(viewer, village, seat) + PlayerText.t(viewer,
                    ": одобрение мэра ниже " + Approval.RECALL_PERCENT + "% " + state.lowDays() + " дня подряд (сейчас " + state.percent()
                            + "%) — мэр отозван. Досрочные выборы на рассвете, голосование открыто: /aul vote.",
                    ": mayor approval has been below " + Approval.RECALL_PERCENT + "% for " + state.lowDays() + " days (now " + state.percent()
                            + "%) — the mayor is recalled. Early election at dawn, voting is open: /aul vote.")).withStyle(ChatFormatting.GOLD));
        }
        return next;
    }

    /** После назначения: запоминает NPC-заместителя при мэре-игроке и сбрасывает стаж, если NPC-мэра заменили посреди срока. */
    static void acting(ServerLevel level, Village village, Seat seat, Optional<UUID> previousTagged, Optional<UUID> npcMayor) {
        var chunk = chunk(level, village);
        var data = chunk == null ? null : get(chunk, seat);
        if (data == null) return;
        var updated = data;
        if (data.mayor().isPresent()) {
            if (!npcMayor.equals(data.deputy())) updated = data.withOffice(data.streak(), data.mayor(), npcMayor);
        } else {
            var deputy = data.deputy().filter(value -> !npcMayor.filter(value::equals).isPresent());
            int streak = previousTagged.isPresent() && !previousTagged.equals(npcMayor) ? 1 : data.streak();
            if (streak != data.streak() || !deputy.equals(data.deputy())) updated = data.withOffice(streak, data.mayor(), deputy);
        }
        if (!updated.equals(data)) set(chunk, seat, updated);
    }

    // ---- И. о. при отсутствии мэра-игрока (G10) ----

    /**
     * Отмечает присутствие мэра-игрока: если он сейчас на сервере, днём последнего присутствия становится сегодняшний; если
     * дня ещё нет (мир до G10), отсчёт начинается сегодня. Вернувшийся после отсутствия мэр снова распоряжается сам — игроки
     * на территории получают сообщение. Вызывается из {@code /aul mayor}; чанк центра не загружен — ничего не меняется. В
     * городе — для мэров-игроков всех участков (G13).
     */
    public static void presence(ServerLevel level, Village village) {
        presence(level, village, id -> -1L);
    }

    /**
     * {@link #presence(ServerLevel, Village)} с днём, когда игрок последний раз был на сервере ({@code lastOnline}, −1 —
     * не был с запуска сервера): присутствие — «появлялся на сервере», а не «был на территории», поэтому мэр, заходивший
     * только вдали от деревни, не становится отсутствующим. Вызывается каждые {@link VillageGovernance#CHECK_TICKS} тиков
     * для деревень с загруженным центром.
     */
    static void presence(ServerLevel level, Village village, java.util.function.ToLongFunction<UUID> lastOnline) {
        var chunk = chunk(level, village);
        if (chunk == null) return;
        for (var seat : seats(level, village)) presence(level, village, chunk, seat, lastOnline);
    }

    private static void presence(ServerLevel level, Village village, LevelChunk chunk, Seat seat, java.util.function.ToLongFunction<UUID> lastOnline) {
        var data = get(chunk, seat);
        if (data == null || data.mayor().isEmpty()) return;
        long today = level.getGameTime() / VillageGovernance.DAY_TICKS;
        var mayor = data.mayor().get();
        boolean online = level.getServer().getPlayerList().getPlayer(mayor.id()) != null;
        long last = online ? today : Math.min(today, lastOnline.applyAsLong(mayor.id()));
        if (last < 0 && data.seen().isPresent()) return;
        long day = last < 0 ? today : last;
        if (data.seen().filter(seen -> seen >= day).isPresent()) return;
        boolean returned = online && data.absent(today);
        set(chunk, seat, data.withSeen(Optional.of(day)));
        if (!returned) return;
        ModConstants.LOGGER.info("[AUL Colonies] Village {}: player mayor {} is back after {} days, the deputy no longer acts",
                logged(village, seat), mayor.id(), data.absentDays(today));
        for (var viewer : level.players()) {
            if (!CitizenController.inside(village, viewer.getBlockX(), viewer.getBlockZ())) continue;
            viewer.sendSystemMessage(Component.literal(where(viewer, village, seat) + PlayerText.t(viewer,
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
    private static void leftActing(ServerLevel level, Village village, Seat seat, Data data, long today) {
        var mayor = data.mayor().get();
        ModConstants.LOGGER.info("[AUL Colonies] Village {}: player mayor {} absent for {} days (last seen on day {}), deputy {} acts",
                logged(village, seat), mayor.id(), data.absentDays(today), data.seen().orElse(today), data.deputy().map(UUID::toString).orElse("none"));
        for (var viewer : level.players()) {
            if (!CitizenController.inside(village, viewer.getBlockX(), viewer.getBlockZ())) continue;
            var deputy = data.deputy().map(id -> PlayerText.citizen(viewer, VillageBoard.citizenName(level, id)));
            viewer.sendSystemMessage(Component.literal(where(viewer, village, seat) + PlayerText.t(viewer,
                    ": мэра " + mayor.name() + " нет больше " + Election.ABSENCE_DAYS + " дн."
                            + deputy.map(value -> " — и. о. мэра " + value + ", с приоритетами, которые оставил мэр").orElse("") + ".",
                    ": mayor " + mayor.name() + " has been away for more than " + Election.ABSENCE_DAYS + " days"
                            + deputy.map(value -> " — " + value + " is acting mayor with the priorities the mayor left").orElse("") + "."))
                    .withStyle(ChatFormatting.GOLD));
        }
    }

    /**
     * Текущее состояние выборов деревни (в городе — участка с колоколом) для команд вне пакета; пусто, если измерение или чанк
     * центра не загружены.
     */
    public static Optional<Data> current(MinecraftServer server, Village village) {
        var level = CitizenController.level(server, village);
        return level == null ? Optional.empty() : read(level, village);
    }

    /** Текущее состояние выборов деревни (в городе — участка с колоколом); пусто, если чанк центра не загружен или выборов ещё не было. */
    static Optional<Data> read(ServerLevel level, Village village) {
        var chunk = chunk(level, village);
        return chunk == null ? Optional.empty() : Optional.ofNullable(chunk.getAttached(TYPE));
    }

    /**
     * UUID мэра-игрока деревни (G4), в городе — мэра участка с колоколом: его полномочия {@code /aul mayor} действуют на весь
     * город, пока нет совета мэров (G14). Пусто, если мэр — житель, выборов ещё не было или чанк центра не загружен.
     */
    public static Optional<UUID> playerMayor(ServerLevel level, Village village) {
        return read(level, village).flatMap(Data::mayor).map(Election.Player::id);
    }

    /** Номер участка города без колокола, где игрок — мэр (G13); пусто — такого нет или это деревня. */
    public static OptionalInt districtMayor(ServerLevel level, Village village, UUID player) {
        for (var seat : seats(level, village)) {
            if (seat.bell()) continue;
            if (read(level, village, seat).flatMap(Data::mayor).filter(mayor -> mayor.id().equals(player)).isPresent()) {
                return OptionalInt.of(seat.district());
            }
        }
        return OptionalInt.empty();
    }

    /**
     * Игрок вышел из деревни (G2): снимаются его заявка, его голос и голоса за него; если он мэр-игрок, должность
     * освобождается — NPC-заместитель с тегом должности становится мэром до выборов, игроки на территории получают
     * сообщение. В городе — во всех участках (G13). Возвращает, был ли игрок мэром. Чанк центра не загружен — ничего не меняется.
     */
    static boolean resign(ServerLevel level, Village village, UUID player, String name) {
        var chunk = chunk(level, village);
        if (chunk == null) return false;
        boolean mayor = false;
        for (var seat : seats(level, village)) mayor |= resign(level, village, chunk, seat, player, name);
        return mayor;
    }

    private static boolean resign(ServerLevel level, Village village, LevelChunk chunk, Seat seat, UUID player, String name) {
        var data = get(chunk, seat);
        if (data == null) return false;
        boolean mayor = data.mayor().filter(entry -> entry.id().equals(player)).isPresent();
        var candidates = data.candidates().stream().filter(entry -> !entry.id().equals(player)).toList();
        var votes = new HashMap<UUID, UUID>();
        data.votes().forEach((voter, target) -> { if (!voter.equals(player) && !target.equals(player)) votes.put(voter, target); });
        var next = new Data(data.term(), data.startDay(), mayor ? 1 : data.streak(), mayor ? Optional.empty() : data.mayor(), data.deputy(),
                candidates, votes, data.approval(), data.recall(), mayor ? Optional.empty() : data.seen());
        if (!next.equals(data)) set(chunk, seat, next);
        if (mayor) {
            ModConstants.LOGGER.info("[AUL Colonies] Village {}: player mayor {} left, deputy {} acts", logged(village, seat), player,
                    data.deputy().map(UUID::toString).orElse("none"));
            for (var viewer : level.players()) {
                if (!CitizenController.inside(village, viewer.getBlockX(), viewer.getBlockZ())) continue;
                var deputy = data.deputy().map(id -> PlayerText.citizen(viewer, VillageBoard.citizenName(level, id)));
                viewer.sendSystemMessage(Component.literal(where(viewer, village, seat) + PlayerText.t(viewer,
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

    private static void announce(ServerLevel level, Village village, Seat seat, Election.Result result, Ballot ballot, int term, boolean early) {
        var winner = result.winner();
        var deputy = result.deputy();
        for (var viewer : level.players()) {
            if (!CitizenController.inside(village, viewer.getBlockX(), viewer.getBlockZ())) continue;
            boolean ru = PlayerText.russian(viewer);
            var text = new StringBuilder(where(viewer, village, seat))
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

    private record Here(ServerLevel level, Village village, Seat seat, LevelChunk chunk, Data data, long today) {}

    /**
     * Деревня, на территории которой стоит игрок, место выборов (в городе — участок, где он стоит, G13) и его состояние выборов;
     * при неудаче игроку уже сказано, почему.
     */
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
        var seat = seatAt(level, village.get(), player.getBlockX(), player.getBlockZ());
        var data = get(chunk, seat);
        if (data == null) {
            data = Data.fresh(today);
            set(chunk, seat, data);
        }
        return new Here(level, village.get(), seat, chunk, data, today);
    }

    private static void tell(ServerPlayer player, ChatFormatting color, String ru, String en) {
        player.sendSystemMessage(Component.literal(PlayerText.t(player, ru, en)).withStyle(color));
    }

    private static Ballot ballot(Here here) {
        var all = inSeat(here.level(), here.village(), here.seat(), VillageGovernance.villagers(here.level(), here.village()));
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
        var elsewhere = standing(here, player.getUUID());
        if (elsewhere.isPresent()) {
            tell(player, ChatFormatting.RED, "Вы уже кандидат или мэр в участке №" + elsewhere.getAsInt() + ": в городе игрок выдвигается в одном участке.",
                    "You already stand or hold office in district #" + elsewhere.getAsInt() + ": a player stands in one district of a city.");
            return 0;
        }
        if (here.data().candidates().size() >= MAX_PLAYER_CANDIDATES) {
            tell(player, ChatFormatting.RED, "Список кандидатов-игроков заполнен (" + MAX_PLAYER_CANDIDATES + ").",
                    "The player candidate list is full (" + MAX_PLAYER_CANDIDATES + ").");
            return 0;
        }
        var list = new ArrayList<>(here.data().candidates());
        list.add(new Election.Player(player.getUUID(), player.getName().getString(), reputation));
        set(here.chunk(), here.seat(), here.data().withCandidates(list));
        long days = here.data().electionDay() - here.today();
        player.sendSystemMessage(Component.literal(where(player, here.village(), here.seat()) + PlayerText.t(player,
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
        set(here.chunk(), here.seat(), data.withVotes(votes));
        var moved = dropVote(here, player.getUUID());
        var shown = shown(player, ballot, target.get());
        moved.ifPresent(district -> tell(player, ChatFormatting.YELLOW, "Ваш голос в участке №" + district + " снят: в городе у игрока один голос.",
                "Your vote in district #" + district + " is withdrawn: a player has one vote in a city."));
        player.sendSystemMessage(Component.literal(where(player, here.village(), here.seat()) + PlayerText.t(player,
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
        if (chunk == null) return List.of();
        var seat = seatAt(level, village.get(), player.getBlockX(), player.getBlockZ());
        var data = get(chunk, seat);
        if (data == null) return List.of();
        var ballot = ballot(new Here(level, village.get(), seat, chunk, data, level.getGameTime() / VillageGovernance.DAY_TICKS));
        return ballot.contenders().stream().map(contender -> shown(player, ballot, contender.id())).toList();
    }

    /** Другой участок города, где игрок уже кандидат или мэр-игрок (G13); пусто — нет или это деревня. */
    private static OptionalInt standing(Here here, UUID player) {
        if (!here.seat().city()) return OptionalInt.empty();
        for (var seat : seats(here.level(), here.village())) {
            if (seat.district() == here.seat().district()) continue;
            var data = get(here.chunk(), seat);
            if (data == null) continue;
            if (data.mayor().filter(mayor -> mayor.id().equals(player)).isPresent()
                    || data.candidates().stream().anyMatch(entry -> entry.id().equals(player))) return OptionalInt.of(seat.district());
        }
        return OptionalInt.empty();
    }

    /** Снимает голос игрока в других участках города (G13): у игрока один голос на город. Номер участка, где голос снят. */
    private static Optional<Integer> dropVote(Here here, UUID player) {
        if (!here.seat().city()) return Optional.empty();
        Optional<Integer> dropped = Optional.empty();
        for (var seat : seats(here.level(), here.village())) {
            if (seat.district() == here.seat().district()) continue;
            var data = get(here.chunk(), seat);
            if (data == null || !data.votes().containsKey(player)) continue;
            var votes = new HashMap<>(data.votes());
            votes.remove(player);
            set(here.chunk(), seat, data.withVotes(votes));
            dropped = Optional.of(seat.district());
        }
        return dropped;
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
        player.sendSystemMessage(Component.literal(where(player, here.village(), here.seat()) + (ru ? ": срок мэра " : ": mayor term ") + data.term()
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
        if (here.seat().city()) {
            player.sendSystemMessage(Component.literal(ru ? "Это выборы участка №" + here.seat().district() + ": в городе у каждого участка свой мэр. "
                    + "Голосуют жители участка и члены деревни, стоящие в нём; у игрока один голос и одна кандидатура на весь город."
                    : "This is the election of district #" + here.seat().district() + ": each city district has its own mayor. "
                    + "Residents of the district and village members standing in it vote; a player has one vote and one candidacy per city.")
                    .withStyle(ChatFormatting.GRAY));
        }
    }
}
